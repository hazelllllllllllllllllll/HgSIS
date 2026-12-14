package org.hydrogen.domain.standards;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.standards.StandardsModels.*;
import org.hydrogen.domain.standards.StandardsRollupCalculator.EvidenceScore;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * K-5 hybrid standards gradebook: direct mastery entry ({@code 4/3/2/1/NA} plus the neutral {@code *}
 * accommodated flag, zero evidence required), an optional dated Evidence Log with live suggested marks, domain
 * comments, and posting. A section only ever exposes the domains mapped to its course, so a Specials teacher can
 * neither see nor write homeroom domains and vice versa; only the homeroom teacher (or cover) writes the general
 * narrative. A manual mark is never overwritten by evidence.
 */
public class StandardsGradebookService {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<Long>> LONG_LIST = new TypeReference<>() {};
    private static final int DUE_SOON_DAYS = 5;

    private final StandardsAccessService access;

    public StandardsGradebookService(StandardsAccessService access) {
        this.access = Objects.requireNonNull(access, "access");
    }

    private record MappedDomain(long id, String code, String name, String kind, int sort, String appliesGrade) {}

    private record Rollup(String kind, String method, BigDecimal pct) {}

    // ---- Load --------------------------------------------------------------------------------------------

    public SectionGrid loadSection(
            DataSource ds, long userId, long sectionId, Long periodId, Long domainId, String gradeFilter) {
        if (!access.canViewSection(ds, userId, sectionId)) {
            throw new SecurityException("Not authorized to open the standards gradebook for section " + sectionId);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        SectionHeader header = loadHeader(jdbc, sectionId);
        List<PeriodRow> periods = loadPeriods(jdbc, header);
        PeriodRow period = pickPeriod(periods, periodId);
        List<GridStudent> roster = loadRoster(jdbc, header);
        List<MappedDomain> mapped = loadMapped(jdbc, sectionId);

        List<String> grades = roster.stream().map(GridStudent::gradeLevel).filter(Objects::nonNull).distinct()
                .sorted(Comparator.comparingInt(StandardsGradebookService::gradeOrder)).toList();
        List<String> filters = grades.size() > 1 ? grades : List.of();
        String effectiveGrade = null;
        if (filters.size() > 1) {
            effectiveGrade = gradeFilter != null && filters.contains(gradeFilter) ? gradeFilter : filters.getFirst();
        } else if (grades.size() == 1) {
            effectiveGrade = grades.getFirst();
        }
        String grade = effectiveGrade;
        List<GridStudent> students = filters.size() > 1
                ? roster.stream().filter(s -> Objects.equals(s.gradeLevel(), grade)).toList()
                : roster;

        Map<Long, DomainTab> tabs = new LinkedHashMap<>();
        mapped.stream()
                .filter(m -> m.appliesGrade() == null || grade == null || m.appliesGrade().equalsIgnoreCase(grade))
                .sorted(Comparator.comparingInt(MappedDomain::sort).thenComparing(MappedDomain::code))
                .forEach(m -> tabs.putIfAbsent(m.id(), new DomainTab(m.id(), m.code(), m.name(), m.kind(),
                        countStandards(jdbc, m.id()))));
        List<DomainTab> domainTabs = new ArrayList<>(tabs.values());
        DomainTab selected = domainTabs.stream().filter(t -> domainId != null && t.domainId() == domainId).findFirst()
                .orElse(domainTabs.isEmpty() ? null : domainTabs.getFirst());

        List<GridStandard> standards = selected == null ? List.of() : loadStandards(jdbc, selected.domainId());
        Scale scale = selected == null ? StandardsModels.ACADEMIC : StandardsModels.scaleForDomainKind(selected.kind());
        Map<String, GridCell> cells = new LinkedHashMap<>();
        Map<String, CommentRow> comments = new LinkedHashMap<>();
        if (period != null && selected != null && !standards.isEmpty()) {
            Rollup rollup = rollupFor(jdbc, selected.domainId());
            cells = buildCells(jdbc, sectionId, period.id(), standards, scale, rollup);
            comments = loadComments(jdbc, sectionId, period.id(), selected.domainId());
        } else if (period != null) {
            comments = loadComments(jdbc, sectionId, period.id(), null);
        }
        List<EvidenceRow> evidence = period == null ? List.of() : loadEvidence(jdbc, sectionId, period.id());
        boolean canEdit = period != null && !period.locked() && access.canEditSection(ds, userId, sectionId);
        boolean canGeneral = period != null && !period.locked() && access.canEditGeneralComment(ds, userId, sectionId);
        return new SectionGrid(header, periods, period, domainTabs, selected, filters, effectiveGrade, students, standards,
                cells, comments, evidence, loadSnippets(jdbc, header.schoolId(), userId), scale, canEdit, canGeneral);
    }

    // ---- Marks -------------------------------------------------------------------------------------------

    /** Saves (or clears, for a blank code) direct mastery marks. Returns the number of cells written. */
    public int saveMarks(DataSource ds, long userId, long sectionId, long periodId, List<MarkEntry> entries) {
        if (!access.canEditSection(ds, userId, sectionId)) {
            throw new SecurityException("Not authorized to edit standards marks for section " + sectionId);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        SectionHeader header = loadHeader(jdbc, sectionId);
        PeriodRow period = requireUnlockedPeriod(jdbc, header, periodId);
        Set<Long> roster = new LinkedHashSet<>();
        loadRoster(jdbc, header).forEach(s -> roster.add(s.studentId()));
        Map<Long, Rollup> mappedStandards = mappedStandardRollups(jdbc, sectionId);

        return StandardsDb.inTx(ds, userId, conn -> {
            int written = 0;
            for (MarkEntry e : entries) {
                if (!roster.contains(e.studentId())) {
                    throw new IllegalArgumentException("Student " + e.studentId() + " is not on this section's roster.");
                }
                Rollup rollup = mappedStandards.get(e.standardId());
                if (rollup == null) {
                    throw new SecurityException("Standard " + e.standardId() + " is not mapped to this section.");
                }
                Scale scale = StandardsModels.scaleForDomainKind(rollup.kind());
                String raw = e.code() == null ? "" : e.code().strip();
                if (raw.isEmpty()) {
                    written += StandardsDb.update(conn, """
                            DELETE FROM dbo.standards_term_marks
                            WHERE student_id = ? AND section_id = ? AND grading_period_id = ? AND reporting_standard_id = ?
                            """, e.studentId(), sectionId, period.id(), e.standardId());
                    continue;
                }
                ScaleLevel level = scale.find(raw).orElseThrow(() ->
                        new IllegalArgumentException("'" + raw + "' is not a valid mark for this domain."));
                String suggested = suggest(conn, sectionId, period.id(), e.studentId(), e.standardId(), rollup, scale);
                boolean override = suggested != null && !suggested.equals(level.code());
                BigDecimal rank = level.assessed() ? level.rank() : null;
                int updated = StandardsDb.update(conn, """
                        UPDATE dbo.standards_term_marks
                           SET proficiency_code = ?, numeric_rank = ?, suggested_code = ?, is_override = ?,
                               accommodated_flag = ?, status = N'draft', posted_by_user_id = NULL, posted_at = NULL,
                               updated_at = SYSUTCDATETIME()
                         WHERE student_id = ? AND section_id = ? AND grading_period_id = ? AND reporting_standard_id = ?
                        """, level.code(), rank, suggested, override, e.accommodated(),
                        e.studentId(), sectionId, period.id(), e.standardId());
                if (updated == 0) {
                    StandardsDb.update(conn, """
                            INSERT INTO dbo.standards_term_marks (student_id, section_id, grading_period_id, school_year_id,
                                school_id, reporting_standard_id, proficiency_code, numeric_rank, suggested_code,
                                is_override, accommodated_flag)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """, e.studentId(), sectionId, period.id(), header.schoolYearId(), header.schoolId(),
                            e.standardId(), level.code(), rank, suggested, override, e.accommodated());
                }
                written++;
            }
            return written;
        });
    }

    /** Fills only the empty visible cells of a domain from the evidence suggestion; manual marks are never touched. */
    public int fillEmptyFromSuggested(
            DataSource ds, long userId, long sectionId, long periodId, Long domainId, String gradeFilter) {
        SectionGrid grid = loadSection(ds, userId, sectionId, periodId, domainId, gradeFilter);
        if (!grid.canEdit()) {
            throw new SecurityException("Not authorized to edit standards marks for section " + sectionId);
        }
        List<MarkEntry> fills = new ArrayList<>();
        for (GridStudent s : grid.students()) {
            for (GridStandard st : grid.standards()) {
                GridCell c = grid.cell(s.studentId(), st.standardId());
                if ((c.code() == null || c.code().isBlank()) && c.suggested() != null) {
                    fills.add(new MarkEntry(s.studentId(), st.standardId(), c.suggested(), false));
                }
            }
        }
        return fills.isEmpty() ? 0 : saveMarks(ds, userId, sectionId, periodId, fills);
    }

    /** Moves the section's draft marks to {@code posted}; warns about mapped standards left blank. */
    public PostResult postMarks(DataSource ds, long userId, long sectionId, long periodId) {
        if (!access.canEditSection(ds, userId, sectionId)) {
            throw new SecurityException("Not authorized to post standards marks for section " + sectionId);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        SectionHeader header = loadHeader(jdbc, sectionId);
        PeriodRow period = requireUnlockedPeriod(jdbc, header, periodId);
        int blank = blankCells(jdbc, header, period.id());
        int posted = StandardsDb.inTx(ds, userId, conn -> StandardsDb.update(conn, """
                UPDATE dbo.standards_term_marks
                   SET status = N'posted', posted_by_user_id = ?, posted_at = SYSUTCDATETIME(), updated_at = SYSUTCDATETIME()
                 WHERE section_id = ? AND grading_period_id = ? AND status = N'draft'
                """, userId, sectionId, period.id()));
        return new PostResult(posted, blank);
    }

    // ---- Evidence ----------------------------------------------------------------------------------------

    public long addEvidence(DataSource ds, long userId, EvidenceRequest req) {
        if (!access.canEditSection(ds, userId, req.sectionId())) {
            throw new SecurityException("Not authorized to log evidence for section " + req.sectionId());
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        SectionHeader header = loadHeader(jdbc, req.sectionId());
        PeriodRow period = requireUnlockedPeriod(jdbc, header, req.gradingPeriodId());
        String title = StandardsDb.require(req.title(), "Evidence title", 200);
        if (req.evidenceDate() == null) {
            throw new IllegalArgumentException("Evidence date is required.");
        }
        if (req.standardIds() == null || req.standardIds().isEmpty()) {
            throw new IllegalArgumentException("Tag at least one reporting standard.");
        }
        Map<Long, Rollup> mapped = mappedStandardRollups(jdbc, req.sectionId());
        for (Long sid : req.standardIds()) {
            if (!mapped.containsKey(sid)) {
                throw new SecurityException("Standard " + sid + " is not mapped to this section.");
            }
        }
        Set<Long> roster = new LinkedHashSet<>();
        loadRoster(jdbc, header).forEach(s -> roster.add(s.studentId()));
        return StandardsDb.inTx(ds, userId, conn -> {
            long itemId = StandardsDb.insertId(conn, """
                    INSERT INTO dbo.standards_evidence_items (section_id, grading_period_id, title, evidence_date, notes,
                        published_to_portal, published_at, created_by_user_id)
                    VALUES (?, ?, ?, ?, ?, ?, CASE WHEN ? = 1 THEN SYSUTCDATETIME() ELSE NULL END, ?)
                    """, req.sectionId(), period.id(), title, req.evidenceDate(), StandardsDb.clean(req.notes(), 1000),
                    req.publishedToPortal(), req.publishedToPortal() ? 1 : 0, userId);
            for (Long sid : new LinkedHashSet<>(req.standardIds())) {
                StandardsDb.update(conn, "INSERT INTO dbo.standards_evidence_standards (evidence_item_id, reporting_standard_id) "
                        + "VALUES (?, ?)", itemId, sid);
            }
            for (EvidenceScoreEntry s : req.scores() == null ? List.<EvidenceScoreEntry>of() : req.scores()) {
                if (s.code() == null || s.code().isBlank()) {
                    continue;
                }
                if (!roster.contains(s.studentId()) || !req.standardIds().contains(s.standardId())) {
                    throw new IllegalArgumentException("Evidence score for an unknown student or untagged standard.");
                }
                Scale scale = StandardsModels.scaleForDomainKind(mapped.get(s.standardId()).kind());
                ScaleLevel level = scale.find(s.code()).orElseThrow(() ->
                        new IllegalArgumentException("'" + s.code() + "' is not a valid evidence score."));
                StandardsDb.update(conn, """
                        INSERT INTO dbo.standards_evidence_scores (evidence_item_id, reporting_standard_id, student_id,
                            proficiency_code, numeric_rank, status_code, recorded_by_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """, itemId, s.standardId(), s.studentId(), level.code(), level.assessed() ? level.rank() : null,
                        level.assessed() ? "scored" : "not_assessed", userId);
            }
            return itemId;
        });
    }

    // ---- Comments ----------------------------------------------------------------------------------------

    /** Saves a per-domain comment, or the general homeroom narrative when {@code domainId} is null. */
    public void saveComment(
            DataSource ds, long userId, long sectionId, long periodId, long studentId, Long domainId,
            List<Long> snippetIds, String freeTextEn) {
        boolean allowed = domainId == null
                ? access.canEditGeneralComment(ds, userId, sectionId)
                : access.canEditSection(ds, userId, sectionId);
        if (!allowed) {
            throw new SecurityException(domainId == null
                    ? "Only the homeroom teacher may edit the general comment."
                    : "Not authorized to comment on section " + sectionId);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        SectionHeader header = loadHeader(jdbc, sectionId);
        PeriodRow period = requireUnlockedPeriod(jdbc, header, periodId);
        if (loadRoster(jdbc, header).stream().noneMatch(s -> s.studentId() == studentId)) {
            throw new IllegalArgumentException("Student " + studentId + " is not on this section's roster.");
        }
        if (domainId != null && loadMapped(jdbc, sectionId).stream().noneMatch(m -> m.id() == domainId)) {
            throw new SecurityException("Domain " + domainId + " is not mapped to this section.");
        }
        List<Long> ids = snippetIds == null ? List.of() : snippetIds.stream().filter(Objects::nonNull).distinct().toList();
        String idsJson = JSON.writeValueAsString(ids);
        String text = StandardsDb.clean(freeTextEn, 2000);
        StandardsDb.inTx(ds, userId, conn -> {
            int updated = StandardsDb.update(conn, """
                    UPDATE dbo.standards_domain_comments
                       SET snippet_ids_json = ?, free_text_en = ?, updated_by_user_id = ?, updated_at = SYSUTCDATETIME()
                     WHERE student_id = ? AND section_id = ? AND grading_period_id = ?
                       AND (domain_id = ? OR (domain_id IS NULL AND ? IS NULL))
                    """, idsJson, text, userId, studentId, sectionId, period.id(), domainId, domainId);
            if (updated == 0) {
                StandardsDb.update(conn, """
                        INSERT INTO dbo.standards_domain_comments (student_id, section_id, grading_period_id, domain_id,
                            snippet_ids_json, free_text_en, updated_by_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """, studentId, sectionId, period.id(), domainId, idsJson, text, userId);
            }
            return null;
        });
    }

    // ---- To-Do support -----------------------------------------------------------------------------------

    /** A section whose standards marks are incomplete as the period deadline approaches. */
    public record DueSection(long sectionId, String courseTitle, String periodCode, LocalDate dueOn, int blankCells) {}

    /** Incomplete sections the teacher edits whose open grading period is overdue or due within five days. */
    public List<DueSection> incompleteSectionsDueSoon(DataSource ds, long userId, LocalDate today) {
        if (!access.moduleEnabled(ds) || !access.hasPermission(ds, userId, "todos.standards_marks_due")) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        record Row(long sectionId, long periodId, String title, String code, LocalDate due) {}
        List<Row> rows = jdbc.sql("""
                        SELECT DISTINCT s.id AS section_id, gp.id AS period_id, c.title, gp.code, gp.grades_due_at
                        FROM dbo.section_teachers st
                        JOIN dbo.sections s ON s.id = st.section_id AND s.active = 1
                        JOIN dbo.courses c ON c.id = s.course_id
                        JOIN dbo.grading_periods gp ON gp.school_year_id = s.school_year_id
                             AND (gp.school_id IS NULL OR gp.school_id = s.school_id)
                        WHERE st.user_id = ? AND st.active = 1 AND st.teacher_role <> N'aide'
                          AND gp.status = N'open' AND gp.grades_due_at IS NOT NULL
                          AND CAST(gp.grades_due_at AS DATE) <= ?
                          AND EXISTS (SELECT 1 FROM dbo.course_standard_domains m WHERE m.course_id = s.course_id AND m.active = 1)
                        """)
                .params(userId, java.sql.Date.valueOf(today.plusDays(DUE_SOON_DAYS)))
                .query((rs, n) -> new Row(rs.getLong("section_id"), rs.getLong("period_id"), rs.getString("title"),
                        rs.getString("code"), StandardsDb.localDateTime(rs, "grades_due_at").toLocalDate()))
                .list();
        List<DueSection> out = new ArrayList<>();
        for (Row r : rows) {
            int blank = blankCells(jdbc, loadHeader(jdbc, r.sectionId()), r.periodId());
            if (blank > 0) {
                out.add(new DueSection(r.sectionId(), r.title(), r.code(), r.due(), blank));
            }
        }
        return out;
    }

    // ---- Loading helpers ---------------------------------------------------------------------------------

    private static SectionHeader loadHeader(JdbcClient jdbc, long sectionId) {
        return jdbc.sql("""
                        SELECT s.id, c.course_code, c.title, s.section_number, s.school_id, s.school_year_id, s.is_homeroom
                        FROM dbo.sections s JOIN dbo.courses c ON c.id = s.course_id WHERE s.id = ?
                        """)
                .param(sectionId)
                .query((rs, n) -> new SectionHeader(rs.getLong("id"), rs.getString("course_code"), rs.getString("title"),
                        rs.getString("section_number"), rs.getLong("school_id"), rs.getLong("school_year_id"),
                        rs.getBoolean("is_homeroom")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Section " + sectionId + " not found."));
    }

    private static List<PeriodRow> loadPeriods(JdbcClient jdbc, SectionHeader h) {
        return jdbc.sql("""
                        SELECT id, code, name, status, starts_on, ends_on FROM dbo.grading_periods
                        WHERE school_year_id = ? AND (school_id IS NULL OR school_id = ?)
                        ORDER BY starts_on, id
                        """)
                .params(h.schoolYearId(), h.schoolId())
                .query((rs, n) -> new PeriodRow(rs.getLong("id"), rs.getString("code"), rs.getString("name"),
                        rs.getString("status"), StandardsDb.localDate(rs, "starts_on"), StandardsDb.localDate(rs, "ends_on")))
                .list();
    }

    private static PeriodRow pickPeriod(List<PeriodRow> periods, Long periodId) {
        if (periods.isEmpty()) {
            return null;
        }
        if (periodId != null) {
            Optional<PeriodRow> match = periods.stream().filter(p -> p.id() == periodId).findFirst();
            if (match.isPresent()) {
                return match.get();
            }
        }
        return periods.stream().filter(p -> "open".equals(p.status())).findFirst().orElse(periods.getFirst());
    }

    private static PeriodRow requireUnlockedPeriod(JdbcClient jdbc, SectionHeader h, long periodId) {
        PeriodRow p = loadPeriods(jdbc, h).stream().filter(x -> x.id() == periodId).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Grading period " + periodId + " does not apply to this section."));
        if (p.locked()) {
            throw new IllegalStateException("Grading period " + p.code() + " is locked; ask the front desk to unlock it.");
        }
        return p;
    }

    private static List<GridStudent> loadRoster(JdbcClient jdbc, SectionHeader h) {
        return jdbc.sql("""
                        SELECT st.id, st.sis_id, st.first_name, st.last_name,
                               COALESCE((SELECT TOP 1 e.grade_level FROM dbo.enrollments e
                                          WHERE e.student_id = st.id AND e.school_year_id = ? AND e.end_date IS NULL
                                          ORDER BY e.is_primary DESC, e.id), st.grade_level) AS grade_level
                        FROM dbo.student_schedules ss
                        JOIN dbo.students st ON st.id = ss.student_id
                        WHERE ss.section_id = ? AND ss.status = N'active'
                        ORDER BY st.last_name, st.first_name, st.id
                        """)
                .params(h.schoolYearId(), h.sectionId())
                .query((rs, n) -> new GridStudent(rs.getLong("id"), rs.getString("sis_id"), rs.getString("first_name"),
                        rs.getString("last_name"), rs.getString("grade_level")))
                .list();
    }

    private static List<MappedDomain> loadMapped(JdbcClient jdbc, long sectionId) {
        return jdbc.sql("""
                        SELECT d.id, d.code, d.name_en, d.domain_kind, d.sort_order, csd.applies_to_grade_level
                        FROM dbo.sections s
                        JOIN dbo.course_standard_domains csd ON csd.course_id = s.course_id AND csd.active = 1
                        JOIN dbo.standards_domains d ON d.id = csd.domain_id AND d.active = 1
                        WHERE s.id = ?
                        """)
                .param(sectionId)
                .query((rs, n) -> new MappedDomain(rs.getLong("id"), rs.getString("code"), rs.getString("name_en"),
                        rs.getString("domain_kind"), rs.getInt("sort_order"), rs.getString("applies_to_grade_level")))
                .list();
    }

    private static int countStandards(JdbcClient jdbc, long domainId) {
        Integer n = jdbc.sql("SELECT COUNT(*) FROM dbo.reporting_standards WHERE domain_id = ? AND active = 1")
                .param(domainId).query(Integer.class).single();
        return n == null ? 0 : n;
    }

    private static List<GridStandard> loadStandards(JdbcClient jdbc, long domainId) {
        return jdbc.sql("""
                        SELECT id, domain_id, code, state_ref_code, label_en FROM dbo.reporting_standards
                        WHERE domain_id = ? AND active = 1 ORDER BY sort_order, code
                        """)
                .param(domainId)
                .query((rs, n) -> new GridStandard(rs.getLong("id"), rs.getLong("domain_id"), rs.getString("code"),
                        rs.getString("state_ref_code"), rs.getString("label_en")))
                .list();
    }

    private static Rollup rollupFor(JdbcClient jdbc, long domainId) {
        return jdbc.sql("""
                        SELECT d.domain_kind, f.rollup_method, f.decay_recent_weight_pct
                        FROM dbo.standards_domains d JOIN dbo.standards_frameworks f ON f.id = d.framework_id WHERE d.id = ?
                        """)
                .param(domainId)
                .query((rs, n) -> new Rollup(rs.getString(1), rs.getString(2), rs.getBigDecimal(3)))
                .single();
    }

    /** standardId -> rollup config for every standard in a domain mapped to the section's course. */
    private static Map<Long, Rollup> mappedStandardRollups(JdbcClient jdbc, long sectionId) {
        Map<Long, Rollup> out = new HashMap<>();
        jdbc.sql("""
                        SELECT rs.id, d.domain_kind, f.rollup_method, f.decay_recent_weight_pct
                        FROM dbo.sections s
                        JOIN dbo.course_standard_domains csd ON csd.course_id = s.course_id AND csd.active = 1
                        JOIN dbo.standards_domains d ON d.id = csd.domain_id AND d.active = 1
                        JOIN dbo.standards_frameworks f ON f.id = d.framework_id
                        JOIN dbo.reporting_standards rs ON rs.domain_id = d.id AND rs.active = 1
                        WHERE s.id = ?
                        """)
                .param(sectionId)
                .query((rs, n) -> {
                    out.put(rs.getLong(1), new Rollup(rs.getString(2), rs.getString(3), rs.getBigDecimal(4)));
                    return null;
                })
                .list();
        return out;
    }

    private static Map<String, GridCell> buildCells(
            JdbcClient jdbc, long sectionId, long periodId, List<GridStandard> standards, Scale scale, Rollup rollup) {
        String idList = String.join(",", standards.stream().map(s -> Long.toString(s.standardId())).toList());
        Map<String, GridCell> cells = new LinkedHashMap<>();
        Map<String, List<EvidenceScore>> evidence = new HashMap<>();
        jdbc.sql("""
                        SELECT sc.student_id, sc.reporting_standard_id, sc.id, ei.evidence_date, sc.status_code, sc.numeric_rank
                        FROM dbo.standards_evidence_scores sc
                        JOIN dbo.standards_evidence_items ei ON ei.id = sc.evidence_item_id
                        WHERE ei.section_id = ? AND ei.grading_period_id = ? AND ei.active = 1
                          AND sc.reporting_standard_id IN (""" + idList + ")")
                .params(sectionId, periodId)
                .query((rs, n) -> {
                    evidence.computeIfAbsent(SectionGrid.cellKey(rs.getLong(1), rs.getLong(2)), k -> new ArrayList<>())
                            .add(new EvidenceScore(rs.getLong(3), StandardsDb.localDate(rs, "evidence_date"),
                                    rs.getString(5), rs.getBigDecimal(6)));
                    return null;
                })
                .list();
        Map<String, String> suggested = new HashMap<>();
        Map<String, Integer> counts = new HashMap<>();
        evidence.forEach((key, list) -> {
            StandardsRollupCalculator.suggest(list, rollup.method(), rollup.pct(), scale)
                    .ifPresent(s -> suggested.put(key, s.code()));
            counts.put(key, (int) list.stream().filter(e -> "scored".equals(e.statusCode())).count());
        });
        Map<String, GridCell> marks = new HashMap<>();
        jdbc.sql("""
                        SELECT student_id, reporting_standard_id, proficiency_code, is_override, accommodated_flag, status
                        FROM dbo.standards_term_marks
                        WHERE section_id = ? AND grading_period_id = ? AND reporting_standard_id IN (""" + idList + ")")
                .params(sectionId, periodId)
                .query((rs, n) -> {
                    String key = SectionGrid.cellKey(rs.getLong(1), rs.getLong(2));
                    marks.put(key, new GridCell(rs.getString(3), rs.getBoolean(4), rs.getBoolean(5),
                            suggested.get(key), counts.getOrDefault(key, 0), rs.getString(6)));
                    return null;
                })
                .list();
        cells.putAll(marks);
        for (String key : evidence.keySet()) {
            cells.putIfAbsent(key, new GridCell("", false, false, suggested.get(key), counts.getOrDefault(key, 0), "draft"));
        }
        return cells;
    }

    private static Map<String, CommentRow> loadComments(JdbcClient jdbc, long sectionId, long periodId, Long domainId) {
        Map<String, CommentRow> out = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT student_id, domain_id, free_text_en, snippet_ids_json FROM dbo.standards_domain_comments
                        WHERE section_id = ? AND grading_period_id = ? AND (domain_id IS NULL OR domain_id = ?)
                        """)
                .params(sectionId, periodId, domainId == null ? -1L : domainId)
                .query((rs, n) -> {
                    long d = rs.getLong("domain_id");
                    Long dom = rs.wasNull() ? null : d;
                    out.put(SectionGrid.commentKey(rs.getLong("student_id"), dom),
                            new CommentRow(rs.getString("free_text_en"), parseIds(rs.getString("snippet_ids_json"))));
                    return null;
                })
                .list();
        return out;
    }

    private static List<Long> parseIds(String json) {
        try {
            return json == null ? List.of() : JSON.readValue(json, LONG_LIST);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static List<EvidenceRow> loadEvidence(JdbcClient jdbc, long sectionId, long periodId) {
        return jdbc.sql("""
                        SELECT ei.id, ei.title, ei.evidence_date, ei.notes, ei.published_to_portal,
                               (SELECT COUNT(*) FROM dbo.standards_evidence_standards x WHERE x.evidence_item_id = ei.id) AS std_count,
                               (SELECT COUNT(*) FROM dbo.standards_evidence_scores x WHERE x.evidence_item_id = ei.id) AS score_count
                        FROM dbo.standards_evidence_items ei
                        WHERE ei.section_id = ? AND ei.grading_period_id = ? AND ei.active = 1
                        ORDER BY ei.evidence_date DESC, ei.id DESC
                        """)
                .params(sectionId, periodId)
                .query((rs, n) -> new EvidenceRow(rs.getLong("id"), rs.getString("title"),
                        StandardsDb.localDate(rs, "evidence_date"), rs.getString("notes"), rs.getBoolean("published_to_portal"),
                        rs.getInt("std_count"), rs.getInt("score_count")))
                .list();
    }

    private static List<SnippetOption> loadSnippets(JdbcClient jdbc, long schoolId, long userId) {
        return jdbc.sql("""
                        SELECT TOP (60) id, label, body FROM dbo.comment_snippets
                        WHERE active = 1 AND (school_id IS NULL OR school_id = ?) AND (user_id IS NULL OR user_id = ?)
                        ORDER BY sort_order, label
                        """)
                .params(schoolId, userId)
                .query((rs, n) -> new SnippetOption(rs.getLong("id"), rs.getString("label"), rs.getString("body")))
                .list();
    }

    /** Suggested code for one (student, standard) from the section's evidence, or null. */
    private static String suggest(
            Connection conn, long sectionId, long periodId, long studentId, long standardId, Rollup rollup, Scale scale)
            throws SQLException {
        List<EvidenceScore> scores = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT sc.id, ei.evidence_date, sc.status_code, sc.numeric_rank
                FROM dbo.standards_evidence_scores sc
                JOIN dbo.standards_evidence_items ei ON ei.id = sc.evidence_item_id
                WHERE ei.section_id = ? AND ei.grading_period_id = ? AND ei.active = 1
                  AND sc.student_id = ? AND sc.reporting_standard_id = ?
                """)) {
            StandardsDb.bind(ps, sectionId, periodId, studentId, standardId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    scores.add(new EvidenceScore(rs.getLong(1), StandardsDb.localDate(rs, "evidence_date"),
                            rs.getString(3), rs.getBigDecimal(4)));
                }
            }
        }
        return StandardsRollupCalculator.suggest(scores, rollup.method(), rollup.pct(), scale)
                .map(StandardsRollupCalculator.Suggestion::code).orElse(null);
    }

    /** Mapped standards the roster should have a mark for, minus the marks that exist. */
    private static int blankCells(JdbcClient jdbc, SectionHeader h, long periodId) {
        List<GridStudent> roster = loadRoster(jdbc, h);
        List<MappedDomain> mapped = loadMapped(jdbc, h.sectionId());
        Map<Long, Integer> standardCounts = new HashMap<>();
        for (MappedDomain m : mapped) {
            standardCounts.computeIfAbsent(m.id(), id -> countStandards(jdbc, id));
        }
        int expected = 0;
        for (GridStudent s : roster) {
            Set<Long> seen = new LinkedHashSet<>();
            for (MappedDomain m : mapped) {
                boolean applies = m.appliesGrade() == null || m.appliesGrade().equalsIgnoreCase(s.gradeLevel());
                if (applies && seen.add(m.id())) {
                    expected += standardCounts.get(m.id());
                }
            }
        }
        Integer existing = jdbc.sql("SELECT COUNT(*) FROM dbo.standards_term_marks WHERE section_id = ? AND grading_period_id = ?")
                .params(h.sectionId(), periodId).query(Integer.class).single();
        return Math.max(0, expected - (existing == null ? 0 : existing));
    }

    private static int gradeOrder(String grade) {
        int i = StandardsModels.K5_GRADES.indexOf(grade == null ? "" : grade.toUpperCase(Locale.ROOT));
        return i < 0 ? 99 : i;
    }
}
