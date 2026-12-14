package org.hydrogen.domain.standards;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.hydrogen.domain.reportcards.ReportCardModels;
import org.hydrogen.domain.reportcards.ReportCardModels.PrintView;
import org.hydrogen.domain.reportcards.ReportCardModels.SnapshotDoc;
import org.hydrogen.domain.reportcards.ReportCardPublishingService;
import org.hydrogen.domain.standards.StandardsModels.Scale;
import org.hydrogen.domain.standards.StandardsModels.ScaleLevel;
import org.hydrogen.domain.standards.StandardsPhase2Models.PortalDomainMasteryBar;
import org.hydrogen.domain.standards.StandardsPhase2Models.PortalDomainProgressSection;
import org.hydrogen.domain.standards.StandardsPhase2Models.PortalPublishedEvidenceRow;
import org.hydrogen.domain.standards.StandardsPhase2Models.PortalReleasedReportCard;
import org.hydrogen.domain.standards.StandardsPhase2Models.PortalReportCardsWorkspace;
import org.hydrogen.domain.standards.StandardsPhase2Models.PortalStandardProgressRow;
import org.hydrogen.domain.standards.StandardsPhase2Models.PortalStandardsProgressView;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Parent and Student Portal service for Released Report Cards and K-5 Family Standards Mastery Progress Summary.
 *
 * <p><b>Double-gated security contract:</b>
 * <ol>
 *   <li>Every call authorizes the viewer through {@link PortalAccessService#authorizeStudentAccess}, enforcing
 *       guardian linkage, {@code has_portal_access}, {@code can_view_grades}, and the FERPA Age-18 Transfer of
 *       Rights gate (unwaived guardians of 18+ students are blocked; adult students retain access to their own
 *       records).</li>
 *   <li>Released report cards additionally require {@code r.status = N'published'},
 *       {@code s.superseded_by_snapshot_id IS NULL}, and {@code r.portal_release_at <= nowUtc}. Held or
 *       future-scheduled runs are invisible and rejected on direct download/print URLs.</li>
 * </ol>
 *
 * <p>Viewing or downloading a released report card as an authenticated guardian records a read receipt in
 * {@code dbo.report_card_view_receipts}. K-5 standards progress exposes strictly {@code posted}/{@code approved}
 * marks and {@code published_to_portal = 1} evidence items, with neutral accommodation markers only and zero GPA
 * or class rank.
 */
public class PortalStandardsAndReportCardService {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<Long>> LONGS_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    /** Typed security exception carrying the full {@link AccessDecision} (e.g. FERPA Age-18 block). */
    public static final class PortalAccessDeniedException extends SecurityException {
        private final AccessDecision decision;

        public PortalAccessDeniedException(AccessDecision decision, String message) {
            super(message);
            this.decision = Objects.requireNonNull(decision, "decision");
        }

        public AccessDecision decision() {
            return decision;
        }
    }

    /** Loaded, authorized portal report card snapshot plus viewer context. */
    public record PortalSnapshotResult(
            AccessDecision decision,
            String viewerPreferredLanguage,
            SnapshotDoc snapshot) {

        public String resolveLanguage(String requestedLang) {
            if (requestedLang != null && !requestedLang.isBlank()) {
                String normalized = ReportCardModels.normalizeLanguage(requestedLang);
                if (ReportCardModels.LANGUAGES.contains(normalized)) {
                    return normalized;
                }
            }
            if (viewerPreferredLanguage != null && ReportCardModels.LANGUAGES.contains(viewerPreferredLanguage)) {
                return viewerPreferredLanguage;
            }
            return snapshot.row().languageCode();
        }
    }

    private final PortalAccessService portalAccess;
    private final ReportCardPublishingService publishing;
    private final Clock clock;

    public PortalStandardsAndReportCardService(
            PortalAccessService portalAccess,
            ReportCardPublishingService publishing,
            Clock clock) {
        this.portalAccess = Objects.requireNonNull(portalAccess, "portalAccess");
        this.publishing = Objects.requireNonNull(publishing, "publishing");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    private record StudentHeaderRow(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            long schoolId,
            String schoolName) {}

    private record YearRow(long schoolYearId, String yearName) {}

    // ---- Released report cards ---------------------------------------------------------------------------

    /** Lists all released, current report cards for {@code studentId} after enforcing both security gates. */
    public PortalReportCardsWorkspace loadReleasedReportCards(
            DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        AccessDecision decision = authorizePortalGrades(ds, actorUserId, studentId);
        JdbcClient jdbc = JdbcClient.create(ds);
        StudentHeaderRow student = loadStudentHeader(jdbc, studentId);
        String viewerLang = resolveViewerLanguage(jdbc, decision);
        boolean moduleOn = isStandardsModuleEnabled(jdbc);
        boolean k5 = StandardsModels.isK5Grade(student.gradeLevel());
        LocalDateTime nowUtc = nowUtc();

        List<PortalReleasedReportCard> cards = jdbc.sql("""
                        SELECT s.id AS snapshot_id,
                               s.run_id,
                               s.student_id,
                               COALESCE(r.run_label COLLATE DATABASE_DEFAULT, N'') AS run_label,
                               gp.code AS period_code,
                               gp.name AS period_name,
                               s.card_kind,
                               s.version_number,
                               s.issued_date,
                               s.language_code,
                               s.render_format,
                               s.honor_roll_status,
                               s.term_unweighted_gpa,
                               s.term_weighted_gpa,
                               r.portal_release_at,
                               CASE WHEN EXISTS (
                                   SELECT 1 FROM dbo.report_card_view_receipts v WHERE v.snapshot_id = s.id
                               ) THEN 1 ELSE 0 END AS family_viewed
                        FROM dbo.report_card_snapshots s
                        JOIN dbo.report_card_runs r ON r.id = s.run_id
                        JOIN dbo.grading_periods gp ON gp.id = s.grading_period_id
                        WHERE s.student_id = ?
                          AND s.superseded_by_snapshot_id IS NULL
                          AND r.status = N'published'
                          AND r.portal_release_at IS NOT NULL
                          AND r.portal_release_at <= ?
                        ORDER BY s.issued_date DESC, s.id DESC
                        """)
                .params(studentId, nowUtc)
                .query(PortalStandardsAndReportCardService::mapReleasedCard)
                .list();

        return new PortalReportCardsWorkspace(
                student.studentId(),
                student.sisId(),
                student.displayName(),
                student.gradeLevel(),
                student.schoolName(),
                decision.viewerRole(),
                viewerLang,
                decision.adultStudent(),
                moduleOn,
                k5,
                cards);
    }

    /**
     * Authorizes and loads one released report card snapshot for portal PDF download or UTF-8 print viewing.
     * Records a family read receipt in {@code dbo.report_card_view_receipts} whenever an authenticated guardian
     * accesses the snapshot.
     */
    public PortalSnapshotResult loadReleasedSnapshotForPortal(
            DataSource ds, long actorUserId, long studentId, long snapshotId) {
        Objects.requireNonNull(ds, "ds");
        AccessDecision decision = authorizePortalGrades(ds, actorUserId, studentId);
        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDateTime nowUtc = nowUtc();

        Long verifiedId = jdbc.sql("""
                        SELECT s.id
                        FROM dbo.report_card_snapshots s
                        JOIN dbo.report_card_runs r ON r.id = s.run_id
                        WHERE s.id = ?
                          AND s.student_id = ?
                          AND s.superseded_by_snapshot_id IS NULL
                          AND r.status = N'published'
                          AND r.portal_release_at IS NOT NULL
                          AND r.portal_release_at <= ?
                        """)
                .params(snapshotId, studentId, nowUtc)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Report card " + snapshotId + " is not released or not available for this student."));

        SnapshotDoc doc = publishing.loadSnapshotUnchecked(ds, verifiedId);
        if (decision.viewerRole() == ViewerRole.GUARDIAN && decision.guardianId() != null) {
            publishing.recordFamilyView(ds, verifiedId, decision.guardianId());
        }
        String viewerLang = resolveViewerLanguage(jdbc, decision);
        return new PortalSnapshotResult(decision, viewerLang, doc);
    }

    /** Renders deterministic PDF bytes (en/es) from an authorized portal snapshot. */
    public byte[] renderPortalPdf(PortalSnapshotResult result, String requestedLang) {
        String lang = result.resolveLanguage(requestedLang);
        if (!ReportCardModels.isPdfLanguage(lang)) {
            throw new UnsupportedOperationException("Language " + lang + " uses the UTF-8 print view.");
        }
        return publishing.pdfBytes(result.snapshot(), lang);
    }

    /** Renders the deterministic localized UTF-8 print view (en/es/ar/bn) from an authorized portal snapshot. */
    public PrintView renderPortalPrintView(PortalSnapshotResult result, String requestedLang) {
        String lang = result.resolveLanguage(requestedLang);
        return publishing.printView(result.snapshot(), lang);
    }

    // ---- Family standards mastery progress summary -------------------------------------------------------

    /**
     * Loads the K-5 Family Standards Mastery Progress Summary for {@code studentId}:
     * domain-level segmented SVG bar counts, cumulative posted term marks, published-only formative checks,
     * localized domain comments, and scale legend. Never exposes drafts, unpublished evidence, IEP codes, or GPA.
     */
    public PortalStandardsProgressView loadStandardsProgress(
            DataSource ds, long actorUserId, long studentId, String requestedLang) {
        Objects.requireNonNull(ds, "ds");
        AccessDecision decision = authorizePortalGrades(ds, actorUserId, studentId);
        JdbcClient jdbc = JdbcClient.create(ds);
        StudentHeaderRow student = loadStudentHeader(jdbc, studentId);
        boolean moduleOn = isStandardsModuleEnabled(jdbc);
        boolean k5 = StandardsModels.isK5Grade(student.gradeLevel());
        String viewerLang = resolveViewerLanguage(jdbc, decision);
        String lang = (requestedLang != null && !requestedLang.isBlank())
                ? ReportCardModels.normalizeLanguage(requestedLang)
                : viewerLang;
        boolean rtl = "ar".equals(lang);

        YearRow year = resolveSchoolYear(jdbc, studentId);
        String yearName = year == null ? "" : year.yearName();

        if (!moduleOn || !k5 || year == null) {
            return new PortalStandardsProgressView(
                    student.studentId(),
                    student.sisId(),
                    student.displayName(),
                    student.gradeLevel(),
                    student.schoolName(),
                    yearName,
                    decision.viewerRole(),
                    lang,
                    rtl,
                    moduleOn,
                    k5,
                    List.of(),
                    List.of(),
                    List.of(),
                    false,
                    List.of(),
                    "",
                    "");
        }

        List<String> periodColumns = jdbc.sql("""
                        SELECT gp.code
                        FROM dbo.grading_periods gp
                        WHERE gp.school_year_id = ?
                          AND (gp.school_id IS NULL OR gp.school_id = ?)
                        ORDER BY gp.starts_on, gp.id
                        """)
                .params(year.schoolYearId(), student.schoolId())
                .query(String.class)
                .list();

        record MarkRow(
                long domainId,
                String domainCode,
                String domainNameEn,
                String domainKind,
                long standardId,
                String standardCode,
                String standardLabelEn,
                long periodId,
                String periodCode,
                String proficiencyCode,
                boolean accommodated,
                long sectionId) {}

        List<MarkRow> markRows = jdbc.sql("""
                        SELECT sd.id AS domain_id,
                               sd.code AS domain_code,
                               sd.name_en AS domain_name_en,
                               sd.domain_kind,
                               rs.id AS standard_id,
                               rs.code AS standard_code,
                               rs.label_en AS standard_label_en,
                               gp.id AS period_id,
                               gp.code AS period_code,
                               m.proficiency_code,
                               m.accommodated_flag,
                               m.section_id
                        FROM dbo.standards_term_marks m
                        JOIN dbo.reporting_standards rs ON rs.id = m.reporting_standard_id
                        JOIN dbo.standards_domains sd ON sd.id = rs.domain_id
                        JOIN dbo.grading_periods gp ON gp.id = m.grading_period_id
                        WHERE m.student_id = ?
                          AND m.school_year_id = ?
                          AND m.status IN (N'posted', N'approved')
                        ORDER BY sd.sort_order, sd.id, rs.sort_order, rs.id, gp.starts_on, gp.id
                        """)
                .params(studentId, year.schoolYearId())
                .query((rs, n) -> new MarkRow(
                        rs.getLong("domain_id"),
                        rs.getString("domain_code"),
                        rs.getString("domain_name_en"),
                        rs.getString("domain_kind"),
                        rs.getLong("standard_id"),
                        rs.getString("standard_code"),
                        rs.getString("standard_label_en"),
                        rs.getLong("period_id"),
                        rs.getString("period_code"),
                        rs.getString("proficiency_code"),
                        rs.getBoolean("accommodated_flag"),
                        rs.getLong("section_id")))
                .list();

        // Published-only formative checks (published_to_portal = 1 AND active = 1).
        record RawEvidence(
                long evidenceItemId,
                LocalDate evidenceDate,
                String title,
                long domainId,
                String domainNameEn,
                long standardId,
                String standardCode,
                String standardLabelEn,
                String proficiencyCode,
                String note) {}

        List<RawEvidence> rawEvidence = jdbc.sql("""
                        SELECT ei.id AS evidence_item_id,
                               ei.evidence_date,
                               ei.title,
                               sd.id AS domain_id,
                               sd.name_en AS domain_name_en,
                               rs.id AS standard_id,
                               rs.code AS standard_code,
                               rs.label_en AS standard_label_en,
                               sc.proficiency_code,
                               COALESCE(sc.note COLLATE DATABASE_DEFAULT, N'') AS note
                        FROM dbo.standards_evidence_scores sc
                        JOIN dbo.standards_evidence_items ei ON ei.id = sc.evidence_item_id
                        JOIN dbo.sections sec ON sec.id = ei.section_id
                        JOIN dbo.reporting_standards rs ON rs.id = sc.reporting_standard_id
                        JOIN dbo.standards_domains sd ON sd.id = rs.domain_id
                        WHERE sc.student_id = ?
                          AND sec.school_year_id = ?
                          AND ei.active = 1
                          AND ei.published_to_portal = 1
                          AND sc.status_code = N'scored'
                        ORDER BY ei.evidence_date DESC, ei.id DESC, rs.sort_order
                        """)
                .params(studentId, year.schoolYearId())
                .query((rs, n) -> new RawEvidence(
                        rs.getLong("evidence_item_id"),
                        StandardsDb.localDate(rs, "evidence_date"),
                        rs.getString("title"),
                        rs.getLong("domain_id"),
                        rs.getString("domain_name_en"),
                        rs.getLong("standard_id"),
                        rs.getString("standard_code"),
                        rs.getString("standard_label_en"),
                        rs.getString("proficiency_code"),
                        rs.getString("note")))
                .list();

        Set<Long> domainIds = new LinkedHashSet<>();
        Set<Long> standardIds = new LinkedHashSet<>();
        Map<Long, Integer> publishedCountByStandard = new HashMap<>();
        for (MarkRow r : markRows) {
            domainIds.add(r.domainId());
            standardIds.add(r.standardId());
        }
        for (RawEvidence ev : rawEvidence) {
            domainIds.add(ev.domainId());
            standardIds.add(ev.standardId());
            publishedCountByStandard.merge(ev.standardId(), 1, Integer::sum);
        }

        Map<Long, Map<String, String>> domainTr = loadTranslations(jdbc, "domain", domainIds);
        Map<Long, Map<String, String>> standardTr = loadTranslations(jdbc, "standard", standardIds);

        // Organize marks by domain -> standard -> period.
        class StdAcc {
            final long standardId;
            final long domainId;
            final String domainCode;
            final String domainName;
            final String standardCode;
            final String standardLabel;
            final Map<String, String> marks = new LinkedHashMap<>();
            final Map<String, Boolean> acc = new LinkedHashMap<>();
            String latestCode = "NA";
            boolean latestAcc = false;

            StdAcc(long standardId, long domainId, String domainCode, String domainName,
                    String standardCode, String standardLabel) {
                this.standardId = standardId;
                this.domainId = domainId;
                this.domainCode = domainCode;
                this.domainName = domainName;
                this.standardCode = standardCode;
                this.standardLabel = standardLabel;
            }
        }

        class DomAcc {
            final long domainId;
            final String code;
            final String name;
            final String kind;
            long latestSectionId;
            final Map<Long, StdAcc> standards = new LinkedHashMap<>();

            DomAcc(long domainId, String code, String name, String kind) {
                this.domainId = domainId;
                this.code = code;
                this.name = name;
                this.kind = kind;
            }
        }

        Map<Long, DomAcc> domainMap = new LinkedHashMap<>();
        boolean hasAccommodated = false;
        boolean hasHabits = false;
        Long latestPeriodId = null;

        for (MarkRow r : markRows) {
            String domName = localizedText(r.domainNameEn(), domainTr.get(r.domainId()), lang);
            String stdLabel = localizedText(r.standardLabelEn(), standardTr.get(r.standardId()), lang);
            DomAcc dom = domainMap.computeIfAbsent(
                    r.domainId(), id -> new DomAcc(r.domainId(), r.domainCode(), domName, r.domainKind()));
            dom.latestSectionId = r.sectionId();
            hasHabits |= "learner_habits".equals(r.domainKind());
            StdAcc stAcc = dom.standards.computeIfAbsent(
                    r.standardId(),
                    id -> new StdAcc(r.standardId(), r.domainId(), r.domainCode(), domName, r.standardCode(), stdLabel));
            stAcc.marks.put(r.periodCode(), r.proficiencyCode());
            stAcc.acc.put(r.periodCode(), r.accommodated());
            stAcc.latestCode = r.proficiencyCode();
            stAcc.latestAcc = r.accommodated();
            hasAccommodated |= r.accommodated();
            latestPeriodId = r.periodId();
        }

        // Load localized comments for the latest posted grading period.
        Map<Long, String> domainComments = new HashMap<>();
        String generalComment = "";
        if (latestPeriodId != null) {
            record CommentRec(Long domainId, String freeTextEn, String snippetsJson, String translationsJson) {}
            List<CommentRec> commentRows = jdbc.sql("""
                            SELECT domain_id, free_text_en, snippet_ids_json, translations_json
                            FROM dbo.standards_domain_comments
                            WHERE student_id = ? AND grading_period_id = ?
                            ORDER BY id
                            """)
                    .params(studentId, latestPeriodId)
                    .query((rs, n) -> {
                        long d = rs.getLong("domain_id");
                        Long domainIdVal = rs.wasNull() ? null : d;
                        return new CommentRec(
                                domainIdVal,
                                rs.getString("free_text_en"),
                                rs.getString("snippet_ids_json"),
                                rs.getString("translations_json"));
                    })
                    .list();
            Set<Long> snippetIds = new LinkedHashSet<>();
            for (CommentRec c : commentRows) {
                snippetIds.addAll(parseLongList(c.snippetsJson()));
            }
            Map<Long, String> snippetBodies = new HashMap<>();
            Map<Long, Map<String, String>> snippetTr = new HashMap<>();
            if (!snippetIds.isEmpty()) {
                jdbc.sql("SELECT id, body FROM dbo.comment_snippets WHERE id IN (" + joinIds(snippetIds) + ")")
                        .query((rs, n) -> {
                            snippetBodies.put(rs.getLong("id"), rs.getString("body"));
                            return null;
                        })
                        .list();
                snippetTr.putAll(loadTranslations(jdbc, "comment_snippet", snippetIds));
            }
            for (CommentRec c : commentRows) {
                String resolved = buildLocalizedComment(
                        c.freeTextEn(),
                        parseLongList(c.snippetsJson()),
                        c.translationsJson(),
                        snippetBodies,
                        snippetTr,
                        lang);
                if (resolved.isBlank()) {
                    continue;
                }
                if (c.domainId() == null) {
                    generalComment = resolved;
                } else {
                    domainComments.put(c.domainId(), resolved);
                }
            }
        }

        List<PortalDomainProgressSection> sections = new ArrayList<>(domainMap.size());
        for (DomAcc dom : domainMap.values()) {
            Scale scale = StandardsModels.scaleForDomainKind(dom.kind);
            boolean habits = "habits".equals(scale.kind());
            int mCount = 0;
            int pCount = 0;
            int dCount = 0;
            int bCount = 0;
            int nCount = 0;
            List<PortalStandardProgressRow> stdRows = new ArrayList<>(dom.standards.size());

            for (StdAcc stAcc : dom.standards.values()) {
                String code = stAcc.latestCode == null ? "NA" : stAcc.latestCode.strip().toUpperCase(java.util.Locale.ROOT);
                if (habits) {
                    switch (code) {
                        case "C" -> pCount++;
                        case "S" -> dCount++;
                        case "R" -> bCount++;
                        default -> nCount++;
                    }
                } else {
                    switch (code) {
                        case "4" -> mCount++;
                        case "3" -> pCount++;
                        case "2" -> dCount++;
                        case "1" -> bCount++;
                        default -> nCount++;
                    }
                }
                stdRows.add(new PortalStandardProgressRow(
                        stAcc.standardId,
                        stAcc.domainId,
                        stAcc.domainCode,
                        stAcc.domainName,
                        stAcc.standardCode,
                        stAcc.standardLabel,
                        stAcc.marks,
                        stAcc.acc,
                        stAcc.latestCode,
                        stAcc.latestAcc,
                        publishedCountByStandard.getOrDefault(stAcc.standardId, 0)));
            }

            String teacher = dom.latestSectionId > 0 ? loadSectionTeacher(jdbc, dom.latestSectionId) : "";
            PortalDomainMasteryBar bar = PortalDomainMasteryBar.of(
                    dom.domainId,
                    dom.code,
                    dom.name,
                    dom.kind,
                    teacher,
                    scale.kind(),
                    mCount,
                    pCount,
                    dCount,
                    bCount,
                    nCount);
            sections.add(new PortalDomainProgressSection(bar, stdRows, domainComments.getOrDefault(dom.domainId, "")));
        }

        List<PortalPublishedEvidenceRow> publishedEvidence = new ArrayList<>(rawEvidence.size());
        for (RawEvidence ev : rawEvidence) {
            publishedEvidence.add(new PortalPublishedEvidenceRow(
                    ev.evidenceItemId(),
                    ev.evidenceDate(),
                    ev.title(),
                    localizedText(ev.domainNameEn(), domainTr.get(ev.domainId()), lang),
                    ev.standardCode(),
                    localizedText(ev.standardLabelEn(), standardTr.get(ev.standardId()), lang),
                    ev.proficiencyCode(),
                    ev.note()));
        }

        List<String> legend = new ArrayList<>();
        for (ScaleLevel l : StandardsModels.ACADEMIC.levels()) {
            legend.add(l.code() + " = " + l.label(lang));
        }
        if (hasHabits) {
            for (ScaleLevel l : StandardsModels.HABITS.levels()) {
                legend.add(l.code() + " = " + l.label(lang));
            }
        }
        String accKey = hasAccommodated ? ReportCardModels.chromeFor(lang).get("accommodated") : "";

        return new PortalStandardsProgressView(
                student.studentId(),
                student.sisId(),
                student.displayName(),
                student.gradeLevel(),
                student.schoolName(),
                yearName,
                decision.viewerRole(),
                lang,
                rtl,
                true,
                true,
                periodColumns,
                sections,
                publishedEvidence,
                hasAccommodated,
                legend,
                accKey,
                generalComment);
    }

    // ---- Internal helpers --------------------------------------------------------------------------------

    private AccessDecision authorizePortalGrades(DataSource ds, long actorUserId, long studentId) {
        AccessDecision decision = portalAccess.authorizeStudentAccess(ds, actorUserId, studentId);
        if (!decision.allowed()) {
            throw new PortalAccessDeniedException(
                    decision, "Portal access denied (" + decision.status() + ") for student " + studentId + ".");
        }
        if (!decision.canViewGrades()) {
            throw new SecurityException("Grade and report card viewing is disabled on this portal link.");
        }
        return decision;
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static PortalReleasedReportCard mapReleasedCard(ResultSet rs, int rowNum) throws SQLException {
        String cardKind = rs.getString("card_kind");
        boolean k5 = ReportCardModels.KIND_K5.equals(cardKind);
        // Never expose GPA or honor roll on K-5 standards report cards.
        String honorRoll = k5 ? null : rs.getString("honor_roll_status");
        BigDecimal termUnweighted = k5 ? null : rs.getBigDecimal("term_unweighted_gpa");
        BigDecimal termWeighted = k5 ? null : rs.getBigDecimal("term_weighted_gpa");
        return new PortalReleasedReportCard(
                rs.getLong("snapshot_id"),
                rs.getLong("run_id"),
                rs.getLong("student_id"),
                rs.getString("run_label"),
                rs.getString("period_code"),
                rs.getString("period_name"),
                cardKind,
                rs.getInt("version_number"),
                StandardsDb.localDate(rs, "issued_date"),
                rs.getString("language_code"),
                rs.getString("render_format"),
                honorRoll,
                termUnweighted,
                termWeighted,
                StandardsDb.localDateTime(rs, "portal_release_at"),
                rs.getInt("family_viewed") == 1);
    }

    private static StudentHeaderRow loadStudentHeader(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT st.id,
                               st.sis_id,
                               COALESCE(NULLIF(st.preferred_first_name COLLATE DATABASE_DEFAULT, N''),
                                        st.first_name COLLATE DATABASE_DEFAULT)
                                   + N' ' + st.last_name COLLATE DATABASE_DEFAULT AS display_name,
                               COALESCE(e.grade_level COLLATE DATABASE_DEFAULT,
                                        st.grade_level COLLATE DATABASE_DEFAULT, N'') AS grade_level,
                               sc.id AS school_id,
                               sc.name AS school_name
                        FROM dbo.students st
                        OUTER APPLY (
                            SELECT TOP 1 en.school_id, en.grade_level
                            FROM dbo.enrollments en
                            WHERE en.student_id = st.id AND en.is_primary = 1 AND en.end_date IS NULL
                            ORDER BY en.start_date DESC, en.id DESC
                        ) AS e
                        JOIN dbo.schools sc ON sc.id = COALESCE(e.school_id, st.school_id)
                        WHERE st.id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> new StudentHeaderRow(
                        rs.getLong("id"),
                        rs.getString("sis_id"),
                        rs.getString("display_name"),
                        rs.getString("grade_level"),
                        rs.getLong("school_id"),
                        rs.getString("school_name")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student " + studentId + " not found."));
    }

    private static YearRow resolveSchoolYear(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT TOP 1 sy.id, sy.name
                        FROM dbo.school_years sy
                        LEFT JOIN dbo.enrollments e ON e.school_year_id = sy.id
                             AND e.student_id = ?
                             AND e.is_primary = 1
                             AND e.end_date IS NULL
                        ORDER BY CASE WHEN e.id IS NOT NULL THEN 0 ELSE 1 END,
                                 sy.is_current DESC,
                                 sy.starts_on DESC
                        """)
                .param(studentId)
                .query((rs, n) -> new YearRow(rs.getLong("id"), rs.getString("name")))
                .optional()
                .orElse(null);
    }

    private static String resolveViewerLanguage(JdbcClient jdbc, AccessDecision decision) {
        if (decision.viewerRole() == ViewerRole.GUARDIAN && decision.guardianId() != null) {
            String raw = jdbc.sql("SELECT preferred_language FROM dbo.guardians WHERE id = ?")
                    .param(decision.guardianId())
                    .query((rs, n) -> rs.getString(1))
                    .optional()
                    .orElse(null);
            return ReportCardModels.normalizeLanguage(raw);
        }
        return "en";
    }

    private static boolean isStandardsModuleEnabled(JdbcClient jdbc) {
        return jdbc.sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'standards_grading'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    private static String loadSectionTeacher(JdbcClient jdbc, long sectionId) {
        return jdbc.sql("""
                        SELECT TOP 1 u.display_name
                        FROM dbo.section_teachers st
                        JOIN dbo.users u ON u.id = st.user_id
                        WHERE st.section_id = ? AND st.teacher_role IN (N'primary', N'co_teacher')
                        ORDER BY st.active DESC, st.id
                        """)
                .param(sectionId)
                .query(String.class)
                .optional()
                .orElse("");
    }

    private static Map<Long, Map<String, String>> loadTranslations(
            JdbcClient jdbc, String entityType, Set<Long> ids) {
        Map<Long, Map<String, String>> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        jdbc.sql("SELECT entity_id, language_code, translated_text FROM dbo.standards_translations "
                        + "WHERE entity_type = ? AND sub_key = N'' AND entity_id IN (" + joinIds(ids) + ")")
                .param(entityType)
                .query((rs, n) -> {
                    out.computeIfAbsent(rs.getLong("entity_id"), k -> new LinkedHashMap<>())
                            .put(rs.getString("language_code"), rs.getString("translated_text"));
                    return null;
                })
                .list();
        return out;
    }

    private static String localizedText(String english, Map<String, String> translations, String lang) {
        if (!"en".equals(lang) && translations != null) {
            String translated = translations.get(lang);
            if (translated != null && !translated.isBlank()) {
                return translated;
            }
        }
        return english == null ? "" : english;
    }

    @SuppressWarnings("unchecked")
    private static String buildLocalizedComment(
            String freeTextEn,
            List<Long> snippetIds,
            String translationsJson,
            Map<Long, String> snippetBodies,
            Map<Long, Map<String, String>> snippetTr,
            String lang) {
        StringBuilder sb = new StringBuilder();
        for (Long id : snippetIds) {
            String body = snippetBodies.get(id);
            if (body == null || body.isBlank()) {
                continue;
            }
            String text = "en".equals(lang)
                    ? body
                    : localizedText(body, snippetTr.get(id), lang);
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(text);
        }
        String free = freeTextEn == null ? "" : freeTextEn.strip();
        if (!"en".equals(lang) && translationsJson != null && !translationsJson.isBlank()) {
            try {
                Map<String, Object> trMap = JSON.readValue(translationsJson, MAP_TYPE);
                Object langObj = trMap.get(lang);
                if (langObj instanceof Map<?, ?> m) {
                    Object txt = m.get("text");
                    if (txt instanceof String s && !s.isBlank()) {
                        free = s.strip();
                    }
                }
            } catch (RuntimeException ignored) {
                // Fall back to English free text when translation JSON is malformed.
            }
        }
        if (!free.isEmpty()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(free);
        }
        return sb.toString();
    }

    private static List<Long> parseLongList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return JSON.readValue(json, LONGS_TYPE);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static String joinIds(Set<Long> ids) {
        return String.join(",", ids.stream().map(String::valueOf).toList());
    }
}
