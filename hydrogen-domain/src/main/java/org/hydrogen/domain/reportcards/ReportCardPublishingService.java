package org.hydrogen.domain.reportcards;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.TabularReportDocument;
import org.hydrogen.domain.reportcards.ReportCardModels.*;
import org.hydrogen.domain.standards.StandardsDb;
import org.hydrogen.domain.standards.StandardsModels;
import org.hydrogen.domain.standards.StandardsModels.Scale;
import org.hydrogen.domain.standards.StandardsModels.ScaleLevel;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * K-12 Publish &amp; Snapshot pipeline. For every primary-enrolled student a locale-complete immutable JSON payload
 * is frozen into {@code dbo.report_card_snapshots}: K-5 students get the merged Homeroom + Specials standards card
 * (posted marks, cumulative {@code T1|T2|T3} columns, domain comments), 6-12 students get the traditional card built
 * from {@code term_marks}. English and Spanish render as native zero-egress PDFs (bundled Liberation Sans);
 * Arabic and Bengali render through print-styled UTF-8 HTML ({@code render_format = html_print}) and keep an
 * English fallback PDF. Re-issuing inserts version N+1, links the prior row, and stamps REVISED; portal release is a
 * separate, schedulable timestamp on the run.
 */
public class ReportCardPublishingService {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
    private static final TypeReference<List<Long>> LONGS = new TypeReference<>() {};
    private static final String ACCOMMODATED = "*";

    private final ReportCardAccessService access;
    private final PdfDocumentRenderer pdf;
    private final Clock clock;

    public ReportCardPublishingService(ReportCardAccessService access, Clock clock) {
        this.access = Objects.requireNonNull(access, "access");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.pdf = new PdfDocumentRenderer();
    }

    private record PeriodInfo(long id, String code, String name, long yearId, String yearName, Long schoolId,
            LocalDate startsOn, String status) {}

    private record Ctx(PeriodInfo period, long schoolId, String schoolName, String districtName, List<String> columns,
            LocalDate issued, long templateId, Map<String, String> schoolMessage) {}

    private record StudentRef(long id, String sisId, String first, String last, String grade) {}

    private record Built(String cardKind, Map<String, Object> payload) {}

    // ---- Desk reads --------------------------------------------------------------------------------------

    public List<PeriodOption> listPeriods(DataSource ds, long userId, long schoolId) {
        requireDesk(ds, userId, schoolId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT gp.id, gp.code, gp.name, gp.status, gp.school_year_id
                        FROM dbo.grading_periods gp JOIN dbo.school_years sy ON sy.id = gp.school_year_id
                        WHERE (gp.school_id IS NULL OR gp.school_id = ?)
                        ORDER BY sy.starts_on DESC, gp.starts_on, gp.id
                        """)
                .param(schoolId)
                .query((rs, n) -> new PeriodOption(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5)))
                .list();
    }

    public List<RunRow> listRuns(DataSource ds, long userId, long schoolId) {
        requireDesk(ds, userId, schoolId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (40) r.id, r.school_id, r.grading_period_id, gp.code, r.run_kind, r.run_label, r.status,
                               r.portal_release_at, r.student_count, r.published_at,
                               (SELECT COUNT(DISTINCT s.id) FROM dbo.report_card_snapshots s
                                  JOIN dbo.report_card_view_receipts v ON v.snapshot_id = s.id
                                 WHERE s.run_id = r.id AND s.superseded_by_snapshot_id IS NULL) AS viewed
                        FROM dbo.report_card_runs r JOIN dbo.grading_periods gp ON gp.id = r.grading_period_id
                        WHERE r.school_id = ? ORDER BY r.created_at DESC, r.id DESC
                        """)
                .param(schoolId)
                .query((rs, n) -> new RunRow(rs.getLong("id"), rs.getLong("school_id"), rs.getLong("grading_period_id"),
                        rs.getString("code"), rs.getString("run_kind"), rs.getString("run_label"), rs.getString("status"),
                        StandardsDb.localDateTime(rs, "portal_release_at"), rs.getInt("student_count"), rs.getInt("viewed"),
                        StandardsDb.localDateTime(rs, "published_at")))
                .list();
    }

    public List<SnapshotRow> listSnapshots(DataSource ds, long userId, long runId) {
        Long schoolId = JdbcClient.create(ds).sql("SELECT school_id FROM dbo.report_card_runs WHERE id = ?")
                .param(runId).query(Long.class).optional().orElse(null);
        if (schoolId == null) {
            throw new IllegalArgumentException("Run " + runId + " not found.");
        }
        requireDesk(ds, userId, schoolId);
        return JdbcClient.create(ds).sql(SNAPSHOT_SELECT + " WHERE s.run_id = ? ORDER BY st.last_name, st.first_name, s.version_number DESC")
                .param(runId).query(ReportCardPublishingService::mapSnapshot).list();
    }

    public Readiness readiness(DataSource ds, long userId, long schoolId, long gradingPeriodId) {
        requireDesk(ds, userId, schoolId);
        PeriodInfo period = loadPeriod(JdbcClient.create(ds), gradingPeriodId);
        JdbcClient jdbc = JdbcClient.create(ds);
        int total = 0;
        int posted = 0;
        var rows = jdbc.sql("""
                        SELECT s.id,
                               (SELECT COUNT(*) FROM dbo.standards_term_marks m WHERE m.section_id = s.id
                                   AND m.grading_period_id = ? AND m.status IN (N'posted', N'approved')) AS posted_marks,
                               (SELECT COUNT(*) FROM dbo.standards_term_marks m WHERE m.section_id = s.id
                                   AND m.grading_period_id = ? AND m.status = N'draft') AS draft_marks
                        FROM dbo.sections s
                        JOIN dbo.courses c ON c.id = s.course_id
                        WHERE s.school_id = ? AND s.school_year_id = ? AND s.active = 1
                          AND EXISTS (SELECT 1 FROM dbo.course_standard_domains m WHERE m.course_id = s.course_id AND m.active = 1)
                        """)
                .params(period.id(), period.id(), schoolId, period.yearId())
                .query((rs, n) -> new int[] {rs.getInt("posted_marks"), rs.getInt("draft_marks")})
                .list();
        for (int[] r : rows) {
            total++;
            if (r[0] > 0 && r[1] == 0) {
                posted++;
            }
        }
        Map<String, Integer> languages = new LinkedHashMap<>();
        for (String l : ReportCardModels.LANGUAGES) {
            languages.put(l, 0);
        }
        int k5 = 0;
        int secondary = 0;
        var students = jdbc.sql("""
                        SELECT e.grade_level, pg.preferred_language
                        FROM dbo.enrollments e
                        JOIN dbo.students st ON st.id = e.student_id
                        OUTER APPLY (SELECT TOP 1 g.preferred_language
                                       FROM dbo.student_guardians sg JOIN dbo.guardians g ON g.id = sg.guardian_id
                                      WHERE sg.student_id = st.id AND sg.ended_at IS NULL AND sg.educational_rights = 1
                                      ORDER BY ISNULL(sg.emergency_priority, 99), sg.id) AS pg
                        WHERE e.school_id = ? AND e.school_year_id = ? AND e.is_primary = 1 AND e.end_date IS NULL
                        """)
                .params(schoolId, period.yearId())
                .query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)})
                .list();
        for (String[] s : students) {
            if (StandardsModels.isK5Grade(s[0])) {
                k5++;
            } else {
                secondary++;
            }
            languages.merge(ReportCardModels.normalizeLanguage(s[1]), 1, Integer::sum);
        }
        return new Readiness(total, posted, k5, secondary, languages);
    }

    // ---- Publish -----------------------------------------------------------------------------------------

    public PublishResult publish(DataSource ds, long userId, PublishRequest req) {
        requirePublish(ds, userId, req.schoolId());
        String kind = req.runKind() == null || req.runKind().isBlank() ? "report_card" : req.runKind();
        if (!"report_card".equals(kind)) {
            throw new IllegalArgumentException("Mid-term progress reports arrive in Phase 2; publish a report card run.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        PeriodInfo period = loadPeriod(jdbc, req.gradingPeriodId());
        if (period.schoolId() != null && period.schoolId() != req.schoolId()) {
            throw new IllegalArgumentException("Grading period does not belong to this school.");
        }
        Ctx k5Ctx = context(jdbc, period, req.schoolId(), ReportCardModels.KIND_K5);
        Ctx secondaryCtx = context(jdbc, period, req.schoolId(), ReportCardModels.KIND_SECONDARY);
        long runId = StandardsDb.inTx(ds, userId, conn -> StandardsDb.insertId(conn, """
                INSERT INTO dbo.report_card_runs (school_id, school_year_id, grading_period_id, run_kind, run_label, status,
                    portal_release_at, published_by_user_id)
                VALUES (?, ?, ?, N'report_card', ?, N'publishing', ?, ?)
                """, req.schoolId(), period.yearId(), period.id(), StandardsDb.clean(req.runLabel(), 120),
                req.portalReleaseAt(), userId));

        List<String> warnings = new ArrayList<>();
        int published = 0;
        int skipped = 0;
        boolean standardsOn = access.standardsModuleEnabled(ds);
        for (StudentRef st : primaryStudents(jdbc, req.schoolId(), period.yearId())) {
            try {
                boolean k5 = StandardsModels.isK5Grade(st.grade());
                if (k5 && !standardsOn) {
                    skipped++;
                    warnings.add("Skipped " + st.sisId() + ": standards_grading is disabled.");
                    continue;
                }
                final Ctx ctx = k5 ? k5Ctx : secondaryCtx;
                Built built = build(jdbc, st, ctx, k5, 1, null);
                if (built == null) {
                    skipped++;
                    warnings.add("Skipped " + st.sisId() + ": no posted marks for " + period.code() + ".");
                    continue;
                }
                String lang = resolveLanguage(jdbc, st.id());
                boolean ok = StandardsDb.inTx(ds, userId, conn -> {
                    insertSnapshot(conn, runId, st, ctx, built, lang, 1, null, userId);
                    return true;
                });
                if (ok) {
                    published++;
                }
            } catch (RuntimeException e) {
                if (StandardsDb.isUniqueViolation(e)) {
                    skipped++;
                    warnings.add("Skipped " + st.sisId() + ": already published for " + period.code() + " (re-issue to amend).");
                } else {
                    skipped++;
                    warnings.add("Failed " + st.sisId() + ": " + e.getMessage());
                }
            }
        }
        final int count = published;
        StandardsDb.inTx(ds, userId, conn -> StandardsDb.update(conn, """
                UPDATE dbo.report_card_runs
                   SET status = N'published', student_count = ?, published_at = SYSUTCDATETIME(), updated_at = SYSUTCDATETIME()
                 WHERE id = ?
                """, count, runId));
        return new PublishResult(runId, published, skipped, warnings);
    }

    /** Re-issues the current snapshot as version N+1 (REVISED) from today's posted marks; the prior version stays intact. */
    public long reissue(DataSource ds, long userId, long snapshotId, String amendmentReason) {
        JdbcClient jdbc = JdbcClient.create(ds);
        record Old(long runId, long studentId, long schoolId, long periodId, String cardKind, int version,
                boolean current, String lang) {}
        Old old = jdbc.sql("""
                        SELECT run_id, student_id, school_id, grading_period_id, card_kind, version_number,
                               superseded_by_snapshot_id, language_code
                        FROM dbo.report_card_snapshots WHERE id = ?
                        """)
                .param(snapshotId)
                .query((rs, n) -> {
                    rs.getLong(7);
                    boolean current = rs.wasNull();
                    return new Old(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getString(5),
                            rs.getInt(6), current, rs.getString(8));
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Snapshot " + snapshotId + " not found."));
        long runId = old.runId();
        long studentId = old.studentId();
        long schoolId = old.schoolId();
        long periodId = old.periodId();
        String cardKind = old.cardKind();
        int version = old.version();
        requirePublish(ds, userId, schoolId);
        String reason = StandardsDb.require(amendmentReason, "Amendment reason", 500);
        if (!old.current()) {
            throw new IllegalStateException("Only the current version of a report card can be re-issued.");
        }
        PeriodInfo period = loadPeriod(jdbc, periodId);
        Ctx ctx = context(jdbc, period, schoolId, cardKind);
        StudentRef st = studentRef(jdbc, studentId, schoolId, period.yearId());
        boolean k5 = ReportCardModels.KIND_K5.equals(cardKind);
        Built built = build(jdbc, st, ctx, k5, version + 1, reason);
        if (built == null) {
            throw new IllegalStateException("No posted marks remain to re-issue for this student.");
        }
        String lang = old.lang();
        return StandardsDb.inTx(ds, userId, conn -> {
            long newId = insertSnapshot(conn, runId, st, ctx, built, lang, version + 1, reason, userId);
            StandardsDb.update(conn, "UPDATE dbo.report_card_snapshots SET superseded_by_snapshot_id = ? "
                    + "WHERE id = ? AND superseded_by_snapshot_id IS NULL", newId, snapshotId);
            return newId;
        });
    }

    /** Sets (or, with null, immediately opens) the portal release gate of a run without touching any snapshot. */
    public void setPortalRelease(DataSource ds, long userId, long runId, LocalDateTime releaseAtUtc) {
        Long schoolId = JdbcClient.create(ds).sql("SELECT school_id FROM dbo.report_card_runs WHERE id = ?")
                .param(runId).query(Long.class).optional().orElse(null);
        if (schoolId == null) {
            throw new IllegalArgumentException("Run " + runId + " not found.");
        }
        requirePublish(ds, userId, schoolId);
        StandardsDb.inTx(ds, userId, conn -> releaseAtUtc == null
                ? StandardsDb.update(conn, "UPDATE dbo.report_card_runs SET portal_release_at = SYSUTCDATETIME(), "
                        + "updated_at = SYSUTCDATETIME() WHERE id = ?", runId)
                : StandardsDb.update(conn, "UPDATE dbo.report_card_runs SET portal_release_at = ?, "
                        + "updated_at = SYSUTCDATETIME() WHERE id = ?", releaseAtUtc, runId));
    }

    // ---- Snapshot reads, rendering and receipts ----------------------------------------------------------

    public SnapshotDoc loadSnapshot(DataSource ds, long userId, long snapshotId) {
        SnapshotDoc doc = loadSnapshotUnchecked(ds, snapshotId);
        if (!access.canViewSnapshot(ds, userId, doc.row().studentId(), doc.row().schoolId())) {
            throw new SecurityException("Not authorized to open this report card.");
        }
        return doc;
    }

    /** Loads a snapshot without a staff access check (callers must authorize, e.g. the family portal). */
    public SnapshotDoc loadSnapshotUnchecked(DataSource ds, long snapshotId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        SnapshotRow row = jdbc.sql(SNAPSHOT_SELECT + " WHERE s.id = ?").param(snapshotId)
                .query(ReportCardPublishingService::mapSnapshot).optional()
                .orElseThrow(() -> new IllegalArgumentException("Report card " + snapshotId + " not found."));
        String payload = jdbc.sql("SELECT snapshot_payload_json FROM dbo.report_card_snapshots WHERE id = ?")
                .param(snapshotId).query(String.class).single();
        byte[] bytes = jdbc.sql("SELECT pdf_bytes FROM dbo.report_card_snapshots WHERE id = ?")
                .param(snapshotId).query((rs, n) -> rs.getBytes(1)).single();
        return new SnapshotDoc(row, payload, bytes);
    }

    /** Deterministic print view (HTML/PDF source) of the immutable payload in {@code lang}. */
    public PrintView printView(SnapshotDoc doc, String lang) {
        String language = ReportCardModels.LANGUAGES.contains(lang) ? lang : doc.row().languageCode();
        return viewOf(doc.row().id(), readPayload(doc.payloadJson()), language);
    }

    /** PDF bytes in {@code lang}: stored bytes when the language matches, a deterministic render for en/es, else English. */
    public byte[] pdfBytes(SnapshotDoc doc, String lang) {
        String wanted = ReportCardModels.isPdfLanguage(lang) ? lang : "en";
        if (wanted.equals(doc.row().languageCode()) && "pdf".equals(doc.row().renderFormat())) {
            return doc.pdfBytes();
        }
        return renderPdf(viewOf(doc.row().id(), readPayload(doc.payloadJson()), wanted));
    }

    /** Records a guardian's first/last view of a snapshot (portal and download paths). */
    public void recordFamilyView(DataSource ds, long snapshotId, long guardianId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        int updated = jdbc.sql("""
                        UPDATE dbo.report_card_view_receipts
                           SET last_viewed_at = SYSUTCDATETIME(), view_count = view_count + 1
                         WHERE snapshot_id = ? AND guardian_id = ?
                        """)
                .params(snapshotId, guardianId).update();
        if (updated == 0) {
            jdbc.sql("""
                            INSERT INTO dbo.report_card_view_receipts (snapshot_id, guardian_id, first_viewed_at, last_viewed_at, view_count)
                            VALUES (?, ?, SYSUTCDATETIME(), SYSUTCDATETIME(), 1)
                            """)
                    .params(snapshotId, guardianId).update();
        }
    }

    // ---- Payload building --------------------------------------------------------------------------------

    private Built build(JdbcClient jdbc, StudentRef st, Ctx ctx, boolean k5, int version, String reason) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("schemaVersion", 1);
        payload.put("cardKind", k5 ? ReportCardModels.KIND_K5 : ReportCardModels.KIND_SECONDARY);
        payload.put("version", version);
        payload.put("revised", version > 1);
        payload.put("amendmentReason", reason == null ? "" : reason);
        payload.put("issuedDate", ctx.issued().toString());
        payload.put("district", ctx.districtName());
        payload.put("school", ctx.schoolName());
        payload.put("schoolYear", ctx.period().yearName());
        payload.put("period", Map.of("id", ctx.period().id(), "code", ctx.period().code(), "name", ctx.period().name()));
        payload.put("periodColumns", ctx.columns());
        payload.put("student", Map.of("name", (st.first() + " " + st.last()).strip(), "sisId", nz(st.sisId()), "grade", nz(st.grade())));
        payload.put("homeroomTeacher", homeroomTeacher(jdbc, st.id(), ctx.period().yearId()));
        payload.put("schoolMessage", ctx.schoolMessage());
        boolean any = k5 ? fillK5(jdbc, st, ctx, payload) : fillSecondary(jdbc, st, ctx, payload);
        return any ? new Built((String) payload.get("cardKind"), payload) : null;
    }

    @SuppressWarnings("unchecked")
    private boolean fillK5(JdbcClient jdbc, StudentRef st, Ctx ctx, Map<String, Object> payload) {
        record MarkRow(long domainId, String dCode, String dName, String dKind, long stdId, String sCode, String sLabel,
                String pCode, String mark, boolean acc, long sectionId) {}
        List<MarkRow> rows = jdbc.sql("""
                        SELECT sd.id, sd.code, sd.name_en, sd.domain_kind, rs.id, rs.code, rs.label_en, gp.code,
                               m.proficiency_code, m.accommodated_flag, m.section_id
                        FROM dbo.standards_term_marks m
                        JOIN dbo.reporting_standards rs ON rs.id = m.reporting_standard_id
                        JOIN dbo.standards_domains sd ON sd.id = rs.domain_id
                        JOIN dbo.grading_periods gp ON gp.id = m.grading_period_id
                        WHERE m.student_id = ? AND m.school_year_id = ? AND m.status IN (N'posted', N'approved')
                          AND gp.starts_on <= ?
                        ORDER BY sd.sort_order, sd.id, rs.sort_order, rs.id, gp.starts_on
                        """)
                .params(st.id(), ctx.period().yearId(), ctx.period().startsOn())
                .query((rs, n) -> new MarkRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5),
                        rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9), rs.getBoolean(10), rs.getLong(11)))
                .list();
        if (rows.isEmpty()) {
            return false;
        }
        Set<Long> domainIds = new java.util.LinkedHashSet<>();
        Set<Long> standardIds = new java.util.LinkedHashSet<>();
        rows.forEach(r -> {
            domainIds.add(r.domainId());
            standardIds.add(r.stdId());
        });
        Map<String, Map<String, String>> domainTr = translations(jdbc, "domain", domainIds);
        Map<String, Map<String, String>> standardTr = translations(jdbc, "standard", standardIds);

        Map<Long, Map<String, Object>> domains = new LinkedHashMap<>();
        Map<Long, Map<Long, Map<String, Object>>> standards = new HashMap<>();
        Map<Long, Long> latestSection = new HashMap<>();
        boolean hasAcc = false;
        for (MarkRow r : rows) {
            Map<String, Object> d = domains.computeIfAbsent(r.domainId(), id -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("code", r.dCode());
                m.put("kind", r.dKind());
                m.put("names", names(r.dName(), domainTr.get(Long.toString(r.domainId()))));
                m.put("teacher", "");
                m.put("standards", new ArrayList<Map<String, Object>>());
                m.put("comment", Map.of());
                return m;
            });
            Map<Long, Map<String, Object>> byStd = standards.computeIfAbsent(r.domainId(), id -> new LinkedHashMap<>());
            Map<String, Object> s = byStd.get(r.stdId());
            if (s == null) {
                s = new LinkedHashMap<>();
                s.put("code", r.sCode());
                s.put("labels", names(r.sLabel(), standardTr.get(Long.toString(r.stdId()))));
                s.put("marks", new LinkedHashMap<String, String>());
                s.put("accommodated", new LinkedHashMap<String, Boolean>());
                byStd.put(r.stdId(), s);
                ((List<Map<String, Object>>) d.get("standards")).add(s);
            }
            ((Map<String, String>) s.get("marks")).put(r.pCode(), r.mark());
            ((Map<String, Boolean>) s.get("accommodated")).put(r.pCode(), r.acc());
            hasAcc |= r.acc();
            latestSection.put(r.domainId(), r.sectionId());
        }
        for (Map.Entry<Long, Long> e : latestSection.entrySet()) {
            domains.get(e.getKey()).put("teacher", teacherName(jdbc, e.getValue()));
        }
        // Domain comments for the published period (snippets resolve to the district's translated text).
        Map<Long, String> snippetBody = new HashMap<>();
        Map<String, Map<String, String>> snippetTr = new HashMap<>();
        var comments = jdbc.sql("""
                        SELECT domain_id, free_text_en, snippet_ids_json FROM dbo.standards_domain_comments
                        WHERE student_id = ? AND grading_period_id = ?
                        """)
                .params(st.id(), ctx.period().id())
                .query((rs, n) -> {
                    long d = rs.getLong(1);
                    return new Object[] {rs.wasNull() ? null : d, rs.getString(2), rs.getString(3)};
                })
                .list();
        Set<Long> snippetIds = new java.util.LinkedHashSet<>();
        for (Object[] c : comments) {
            snippetIds.addAll(parseLongs((String) c[2]));
        }
        if (!snippetIds.isEmpty()) {
            jdbc.sql("SELECT id, body FROM dbo.comment_snippets WHERE id IN (" + joinIds(snippetIds) + ")")
                    .query((rs, n) -> {
                        snippetBody.put(rs.getLong(1), rs.getString(2));
                        return null;
                    }).list();
            snippetTr.putAll(translations(jdbc, "comment_snippet", snippetIds));
        }
        for (Object[] c : comments) {
            Map<String, String> text = commentText((String) c[1], parseLongs((String) c[2]), snippetBody, snippetTr);
            if (text.isEmpty()) {
                continue;
            }
            if (c[0] == null) {
                payload.put("generalComment", text);
            } else if (domains.containsKey((Long) c[0])) {
                domains.get((Long) c[0]).put("comment", text);
            }
        }
        payload.putIfAbsent("generalComment", Map.of());
        payload.put("hasAccommodated", hasAcc);
        payload.put("domains", new ArrayList<>(domains.values()));
        return true;
    }

    private boolean fillSecondary(JdbcClient jdbc, StudentRef st, Ctx ctx, Map<String, Object> payload) {
        List<Map<String, Object>> courses = jdbc.sql("""
                        SELECT c.course_code, c.title, tm.letter_grade, tm.percentage, tm.credits_earned
                        FROM dbo.term_marks tm
                        JOIN dbo.sections s ON s.id = tm.section_id
                        JOIN dbo.courses c ON c.id = s.course_id
                        WHERE tm.student_id = ? AND tm.grading_period_id = ? AND tm.status IN (N'posted', N'approved')
                        ORDER BY c.title, c.course_code
                        """)
                .params(st.id(), ctx.period().id())
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("code", rs.getString(1));
                    m.put("title", rs.getString(2));
                    m.put("letter", nz(rs.getString(3)));
                    java.math.BigDecimal pct = rs.getBigDecimal(4);
                    m.put("percentage", pct == null ? "" : pct.setScale(1, java.math.RoundingMode.HALF_UP).toPlainString());
                    java.math.BigDecimal cr = rs.getBigDecimal(5);
                    m.put("credits", cr == null ? "" : cr.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
                    return m;
                })
                .list();
        if (courses.isEmpty()) {
            return false;
        }
        payload.put("courses", courses);
        payload.put("hasAccommodated", false);
        return true;
    }

    private static Map<String, String> commentText(String freeText, List<Long> ids, Map<Long, String> bodies,
            Map<String, Map<String, String>> tr) {
        Map<String, String> out = new LinkedHashMap<>();
        String free = freeText == null ? "" : freeText.strip();
        for (String lang : ReportCardModels.LANGUAGES) {
            StringBuilder sb = new StringBuilder();
            for (Long id : ids) {
                String body = bodies.get(id);
                if (body == null) {
                    continue;
                }
                String t = "en".equals(lang) ? null : (tr.get(Long.toString(id)) == null ? null : tr.get(Long.toString(id)).get(lang));
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(t != null ? t : body);
            }
            if (!free.isEmpty()) {
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(free);
            }
            if (sb.length() > 0) {
                out.put(lang, sb.toString());
            }
        }
        return out;
    }

    private static Map<String, String> names(String en, Map<String, String> tr) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("en", en);
        if (tr != null) {
            m.putAll(tr);
        }
        return m;
    }

    private static Map<String, Map<String, String>> translations(JdbcClient jdbc, String entityType, Set<Long> ids) {
        Map<String, Map<String, String>> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        jdbc.sql("SELECT entity_id, language_code, translated_text FROM dbo.standards_translations "
                        + "WHERE entity_type = ? AND sub_key = N'' AND entity_id IN (" + joinIds(ids) + ")")
                .param(entityType)
                .query((rs, n) -> {
                    out.computeIfAbsent(Long.toString(rs.getLong(1)), k -> new LinkedHashMap<>())
                            .put(rs.getString(2), rs.getString(3));
                    return null;
                }).list();
        return out;
    }

    private static String joinIds(Set<Long> ids) {
        return String.join(",", ids.stream().map(String::valueOf).toList());
    }

    private static List<Long> parseLongs(String json) {
        try {
            return json == null ? List.of() : JSON.readValue(json, LONGS);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    // ---- Rendering ---------------------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private PrintView viewOf(long snapshotId, Map<String, Object> p, String lang) {
        Map<String, String> chrome = ReportCardModels.chromeFor(lang);
        boolean k5 = ReportCardModels.KIND_K5.equals(p.get("cardKind"));
        Map<String, Object> student = (Map<String, Object>) p.get("student");
        Map<String, Object> period = (Map<String, Object>) p.get("period");
        List<String> periodColumns = (List<String>) p.getOrDefault("periodColumns", List.of());
        List<PrintRow> rows = new ArrayList<>();
        List<String> legend = new ArrayList<>();
        List<String> columns;
        if (k5) {
            columns = periodColumns;
            boolean habits = false;
            for (Map<String, Object> d : (List<Map<String, Object>>) p.get("domains")) {
                habits |= "learner_habits".equals(d.get("kind"));
                rows.add(new PrintRow("domain", localized((Map<String, String>) d.get("names"), lang), (String) d.get("teacher"),
                        List.of(), ""));
                for (Map<String, Object> s : (List<Map<String, Object>>) d.get("standards")) {
                    Map<String, String> marks = (Map<String, String>) s.get("marks");
                    Map<String, Boolean> acc = (Map<String, Boolean>) s.get("accommodated");
                    List<String> cells = new ArrayList<>();
                    for (String col : columns) {
                        String m = marks.get(col);
                        cells.add(m == null ? "-" : m + (Boolean.TRUE.equals(acc.get(col)) ? ACCOMMODATED : ""));
                    }
                    rows.add(new PrintRow("standard", localized((Map<String, String>) s.get("labels"), lang), "", cells, ""));
                }
                Map<String, String> comment = (Map<String, String>) d.getOrDefault("comment", Map.of());
                String ct = localized(comment, lang);
                if (!ct.isEmpty()) {
                    rows.add(new PrintRow("comment", chrome.get("comment"), "", List.of(), ct));
                }
            }
            legendLines(StandardsModels.ACADEMIC, lang, legend);
            if (habits) {
                legendLines(StandardsModels.HABITS, lang, legend);
            }
        } else {
            columns = List.of(chrome.get("gradeCol"), chrome.get("percent"), chrome.get("credits"));
            for (Map<String, Object> c : (List<Map<String, Object>>) p.get("courses")) {
                rows.add(new PrintRow("course", c.get("title") + " (" + c.get("code") + ")", "",
                        List.of((String) c.get("letter"), (String) c.get("percentage"), (String) c.get("credits")), ""));
            }
        }
        boolean revised = Boolean.TRUE.equals(p.get("revised"));
        String issued = chrome.get("issued") + ": " + p.get("issuedDate");
        if (revised) {
            issued = chrome.get("revised") + " - " + issued;
        }
        boolean hasAcc = Boolean.TRUE.equals(p.get("hasAccommodated"));
        return new PrintView(snapshotId, lang, "ar".equals(lang), chrome, (String) p.get("district"), (String) p.get("school"),
                (String) student.get("name"), (String) student.get("sisId"), (String) student.get("grade"),
                (String) p.get("schoolYear"), (String) period.get("name"), (String) p.get("homeroomTeacher"), issued,
                revised, ((Number) p.get("version")).intValue(), (String) p.get("cardKind"), columns, rows, legend,
                hasAcc ? chrome.get("accommodated") : "", localized((Map<String, String>) p.getOrDefault("generalComment", Map.of()), lang),
                localized((Map<String, String>) p.getOrDefault("schoolMessage", Map.of()), lang));
    }

    private static void legendLines(Scale scale, String lang, List<String> out) {
        for (ScaleLevel l : scale.levels()) {
            out.add(l.code() + " = " + l.label(lang));
        }
    }

    private static String localized(Map<String, String> byLang, String lang) {
        if (byLang == null || byLang.isEmpty()) {
            return "";
        }
        String v = byLang.get(lang);
        return v != null && !v.isBlank() ? v : nz(byLang.get("en"));
    }

    /** Native PDF for English and Spanish through the shared tabular renderer (bundled Liberation Sans). */
    byte[] renderPdf(PrintView v) {
        try {
            return pdf.renderTabularReport(toDocument(v, false));
        } catch (RuntimeException e) {
            return pdf.renderTabularReport(toDocument(v, true));
        }
    }

    private TabularReportDocument toDocument(PrintView v, boolean asciiOnly) {
        List<String> columns = new ArrayList<>();
        boolean k5 = ReportCardModels.KIND_K5.equals(v.cardKind());
        columns.add(k5 ? v.t("standard") : v.t("course"));
        columns.addAll(v.columns());
        int width = columns.size();
        List<List<String>> rows = new ArrayList<>();
        for (PrintRow r : v.rows()) {
            List<String> cells = new ArrayList<>();
            switch (r.kind()) {
                case "domain" -> cells.add(r.label().toUpperCase(Locale.ROOT)
                        + (r.teacher() == null || r.teacher().isBlank() ? "" : " (" + r.teacher() + ")"));
                case "standard" -> cells.add("   " + r.label());
                case "comment" -> cells.add(r.label() + ": " + r.comment());
                default -> cells.add(r.label());
            }
            cells.addAll(r.marks());
            rows.add(pad(cells, width));
        }
        rows.add(pad(List.of(v.t("legend")), width));
        for (String l : v.legend()) {
            rows.add(pad(List.of("   " + l), width));
        }
        if (!v.accommodatedNote().isBlank()) {
            rows.add(pad(List.of(v.accommodatedNote()), width));
        }
        if (!v.generalComment().isBlank()) {
            rows.add(pad(List.of(v.t("general") + ": " + v.generalComment()), width));
        }
        if (!v.schoolMessage().isBlank()) {
            rows.add(pad(List.of(v.schoolMessage()), width));
        }
        String subtitle = v.t("student") + ": " + v.studentName() + " | " + v.t("grade") + ": " + v.grade() + " | "
                + v.t("year") + ": " + v.schoolYear() + " | " + v.t("period") + ": " + v.period()
                + (v.homeroomTeacher() == null || v.homeroomTeacher().isBlank() ? "" : " | " + v.t("homeroom") + ": " + v.homeroomTeacher())
                + " | " + v.issuedLine();
        String title = v.t("title") + (v.revised() ? " - " + v.t("revised") : "");
        DistrictHeader header = new DistrictHeader(nz(v.districtName()), "", nz(v.schoolName()), "");
        if (asciiOnly) {
            subtitle = ascii(subtitle);
            rows = rows.stream().map(r -> r.stream().map(ReportCardPublishingService::ascii).toList()).toList();
            header = new DistrictHeader(ascii(nz(v.districtName())), "", ascii(nz(v.schoolName())), "");
        }
        return new TabularReportDocument(title, subtitle, Instant.now(), header, columns, rows);
    }

    private static List<String> pad(List<String> cells, int width) {
        List<String> out = new ArrayList<>(cells);
        while (out.size() < width) {
            out.add("");
        }
        return out;
    }

    private static String ascii(String s) {
        String n = Normalizer.normalize(s == null ? "" : s, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        StringBuilder sb = new StringBuilder();
        n.codePoints().forEach(cp -> sb.append(cp >= 32 && cp < 127 ? (char) cp : '?'));
        return sb.toString();
    }

    // ---- Persistence helpers -----------------------------------------------------------------------------

    private long insertSnapshot(Connection conn, long runId, StudentRef st, Ctx ctx, Built built, String lang, int version,
            String reason, long userId) throws java.sql.SQLException {
        Map<String, Object> payload = built.payload();
        payload.put("language", lang);
        String json = JSON.writeValueAsString(payload);
        PrintView english = viewOf(0, payload, "en");
        PrintView primary = ReportCardModels.isPdfLanguage(lang) ? viewOf(0, payload, lang) : english;
        byte[] bytes = renderPdf(primary);
        int pages = Math.max(1, Math.min(32000, (primary.rows().size() + primary.legend().size() + 44) / 40));
        String format = ReportCardModels.isPdfLanguage(lang) ? "pdf" : "html_print";
        return StandardsDb.insertId(conn, """
                INSERT INTO dbo.report_card_snapshots (run_id, student_id, school_id, school_year_id, grading_period_id,
                    card_kind, version_number, amendment_reason, language_code, render_format, issued_date,
                    snapshot_payload_json, pdf_bytes, pdf_sha256, page_count, published_by_user_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, runId, st.id(), ctx.schoolId(), ctx.period().yearId(), ctx.period().id(), built.cardKind(), version,
                reason, lang, format, ctx.issued(), json, bytes, sha256(bytes), pages, userId);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, Object> readPayload(String json) {
        return JSON.readValue(json, MAP);
    }

    private Ctx context(JdbcClient jdbc, PeriodInfo period, long schoolId, String templateKind) {
        var names = jdbc.sql("SELECT sc.name, d.name FROM dbo.schools sc JOIN dbo.districts d ON d.id = sc.district_id WHERE sc.id = ?")
                .param(schoolId).query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)}).optional()
                .orElseThrow(() -> new IllegalArgumentException("School " + schoolId + " not found."));
        List<String> columns = jdbc.sql("""
                        SELECT code FROM dbo.grading_periods
                        WHERE school_year_id = ? AND (school_id IS NULL OR school_id = ?) ORDER BY starts_on, id
                        """)
                .params(period.yearId(), schoolId).query(String.class).list();
        long templateId = 0;
        Map<String, String> message = new LinkedHashMap<>();
        var tpl = jdbc.sql("""
                        SELECT TOP 1 id, school_message_en FROM dbo.report_card_templates
                        WHERE active = 1 AND card_kind = ? AND (school_id = ? OR school_id IS NULL)
                        ORDER BY CASE WHEN school_id IS NULL THEN 1 ELSE 0 END, id
                        """)
                .params(templateKind, schoolId)
                .query((rs, n) -> new Object[] {rs.getLong(1), rs.getString(2)}).optional().orElse(null);
        if (tpl != null) {
            templateId = (Long) tpl[0];
            if (tpl[1] != null && !((String) tpl[1]).isBlank()) {
                message.put("en", (String) tpl[1]);
            }
            jdbc.sql("SELECT language_code, translated_text FROM dbo.standards_translations "
                            + "WHERE entity_type = N'school_message' AND entity_id = ? AND sub_key = N''")
                    .param(templateId).query((rs, n) -> {
                        message.put(rs.getString(1), rs.getString(2));
                        return null;
                    }).list();
        }
        return new Ctx(period, schoolId, names[0], names[1], columns, LocalDate.now(clock.withZone(ZoneOffset.UTC)), templateId, message);
    }

    private static PeriodInfo loadPeriod(JdbcClient jdbc, long periodId) {
        return jdbc.sql("""
                        SELECT gp.id, gp.code, gp.name, gp.school_year_id, sy.name, gp.school_id, gp.starts_on, gp.status
                        FROM dbo.grading_periods gp JOIN dbo.school_years sy ON sy.id = gp.school_year_id WHERE gp.id = ?
                        """)
                .param(periodId)
                .query((rs, n) -> {
                    long school = rs.getLong(6);
                    boolean noSchool = rs.wasNull();
                    return new PeriodInfo(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getString(5),
                            noSchool ? null : school, StandardsDb.localDate(rs, "starts_on"), rs.getString(8));
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Grading period " + periodId + " not found."));
    }

    private static List<StudentRef> primaryStudents(JdbcClient jdbc, long schoolId, long yearId) {
        return jdbc.sql("""
                        SELECT st.id, st.sis_id, st.first_name, st.last_name, e.grade_level
                        FROM dbo.enrollments e JOIN dbo.students st ON st.id = e.student_id
                        WHERE e.school_id = ? AND e.school_year_id = ? AND e.is_primary = 1 AND e.end_date IS NULL
                        ORDER BY st.last_name, st.first_name, st.id
                        """)
                .params(schoolId, yearId)
                .query((rs, n) -> new StudentRef(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)))
                .list();
    }

    private static StudentRef studentRef(JdbcClient jdbc, long studentId, long schoolId, long yearId) {
        return primaryStudents(jdbc, schoolId, yearId).stream().filter(s -> s.id() == studentId).findFirst()
                .orElseGet(() -> jdbc.sql("SELECT id, sis_id, first_name, last_name, grade_level FROM dbo.students WHERE id = ?")
                        .param(studentId)
                        .query((rs, n) -> new StudentRef(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)))
                        .single());
    }

    /** Primary home language from active educational-rights guardians, ordered like the health notices. */
    private static String resolveLanguage(JdbcClient jdbc, long studentId) {
        String raw = jdbc.sql("""
                        SELECT TOP 1 g.preferred_language
                        FROM dbo.student_guardians sg JOIN dbo.guardians g ON g.id = sg.guardian_id
                        WHERE sg.student_id = ? AND sg.ended_at IS NULL AND sg.educational_rights = 1
                        ORDER BY ISNULL(sg.emergency_priority, 99), sg.id
                        """)
                .param(studentId).query(String.class).optional().orElse(null);
        return ReportCardModels.normalizeLanguage(raw);
    }

    private static String homeroomTeacher(JdbcClient jdbc, long studentId, long yearId) {
        return jdbc.sql("""
                        SELECT TOP 1 u.display_name
                        FROM dbo.student_schedules ss
                        JOIN dbo.sections s ON s.id = ss.section_id AND s.school_year_id = ? AND s.active = 1
                        JOIN dbo.section_teachers st ON st.section_id = s.id AND st.active = 1 AND st.teacher_role IN (N'primary', N'co_teacher')
                        JOIN dbo.users u ON u.id = st.user_id
                        LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
                        WHERE ss.student_id = ? AND ss.status = N'active'
                        ORDER BY CASE WHEN s.is_homeroom = 1 OR bp.is_homeroom = 1 THEN 0
                                      WHEN EXISTS (SELECT 1 FROM dbo.course_standard_domains csd
                                                     JOIN dbo.standards_domains d ON d.id = csd.domain_id
                                                    WHERE csd.course_id = s.course_id AND csd.active = 1
                                                      AND d.domain_kind = N'learner_habits') THEN 1 ELSE 2 END, s.id
                        """)
                .params(yearId, studentId).query(String.class).optional().orElse("");
    }

    private static String teacherName(JdbcClient jdbc, long sectionId) {
        return jdbc.sql("""
                        SELECT TOP 1 u.display_name FROM dbo.section_teachers st JOIN dbo.users u ON u.id = st.user_id
                        WHERE st.section_id = ? AND st.teacher_role IN (N'primary', N'co_teacher')
                        ORDER BY st.active DESC, st.id
                        """)
                .param(sectionId).query(String.class).optional().orElse("");
    }

    private void requireDesk(DataSource ds, long userId, long schoolId) {
        DeskAccess a = access.deskAccess(ds, userId);
        if (!a.canDesk() || !a.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized to open the report card desk for school " + schoolId);
        }
    }

    private void requirePublish(DataSource ds, long userId, long schoolId) {
        DeskAccess a = access.deskAccess(ds, userId);
        if (!a.canPublish() || !a.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized to publish report cards for school " + schoolId);
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static final String SNAPSHOT_SELECT = """
            SELECT s.id, s.run_id, s.student_id, st.sis_id, st.first_name, st.last_name, st.grade_level, s.card_kind,
                   s.version_number, s.superseded_by_snapshot_id, s.language_code, s.render_format, s.issued_date,
                   s.page_count, s.school_id,
                   CASE WHEN EXISTS (SELECT 1 FROM dbo.report_card_view_receipts v WHERE v.snapshot_id = s.id) THEN 1 ELSE 0 END AS viewed
            FROM dbo.report_card_snapshots s JOIN dbo.students st ON st.id = s.student_id
            """;

    private static SnapshotRow mapSnapshot(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        rs.getLong("superseded_by_snapshot_id");
        boolean current = rs.wasNull();
        return new SnapshotRow(rs.getLong("id"), rs.getLong("run_id"), rs.getLong("student_id"), rs.getString("sis_id"),
                rs.getString("first_name"), rs.getString("last_name"), rs.getString("grade_level"), rs.getString("card_kind"),
                rs.getInt("version_number"), current, rs.getString("language_code"), rs.getString("render_format"),
                StandardsDb.localDate(rs, "issued_date"), rs.getInt("page_count"), rs.getInt("viewed") == 1,
                rs.getLong("school_id"));
    }

}
