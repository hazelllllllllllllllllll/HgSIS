package org.hydrogen.domain.counseling;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hydrogen.domain.counseling.CounselingAccessService.DeskAccess;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.home.TodoSeverity;
import org.hydrogen.spi.counseling.CounselingCompliancePack;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.grading.GraduationAuditInput.CurriculumOverride;
import org.hydrogen.spi.grading.TranscriptEntry;
import org.hydrogen.state.mi.counseling.MichiganCounselingPack;
import org.hydrogen.state.mi.grading.MichiganMmcAudit;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Evaluates Phase 1 Counseling Smart Home To-Dos ({@code V030}), gated fail-closed on
 * {@code dbo.district_modules('counseling') = 1}, the signed-in person's {@code todos.counseling_*}
 * permissions, and either caseload reach (via {@code sis_internal.student_in_counselor_caseload}) or
 * building enrollment reach:
 * <ol>
 *   <li>{@code counseling_edp_missing} ({@code todos.counseling_edp_missing}): Grade 7-12 students missing an
 *       EDP or annual review for the current school year ({@code WARNING} after Nov 1, {@code CRITICAL} after Mar 1);</li>
 *   <li>{@code counseling_credit_recovery_risk} ({@code todos.counseling_credit_recovery_risk}): Grade 9-12 students
 *       with {@link MichiganMmcAudit} {@code action_needed} or unrecovered core failures ({@code CRITICAL} for Grade 12);</li>
 *   <li>{@code counseling_referral_pending} ({@code todos.counseling_credit_recovery_risk} or {@code sped.desk}):
 *       open 504 / IEP referral handoffs unreviewed for more than 5 days.</li>
 * </ol>
 *
 * <p>Returns {@link TodoItem} records containing counts and links ONLY — never student names.
 */
public final class CounselingTodoProvider {

    public static final String PERM_EDP_MISSING = "todos.counseling_edp_missing";
    public static final String PERM_CREDIT_RECOVERY_RISK = "todos.counseling_credit_recovery_risk";
    public static final String PERM_EWS_HIGH_RISK = "todos.counseling_ews_high_risk";
    public static final String PERM_MTSS_OVERDUE = "todos.counseling_mtss_progress_overdue";

    public static final String RULE_EDP_MISSING = "counseling_edp_missing";
    public static final String RULE_CREDIT_RECOVERY_RISK = "counseling_credit_recovery_risk";
    public static final String RULE_REFERRAL_PENDING = "counseling_referral_pending";
    public static final String RULE_EWS_HIGH_RISK = "counseling_ews_high_risk";
    public static final String RULE_MTSS_PROGRESS_OVERDUE = "counseling_mtss_progress_overdue";

    private static final Set<String> RULE_IDS = Set.of(
            RULE_EDP_MISSING,
            RULE_CREDIT_RECOVERY_RISK,
            RULE_REFERRAL_PENDING,
            RULE_EWS_HIGH_RISK,
            RULE_MTSS_PROGRESS_OVERDUE);

    private static final Set<String> HS_GRADES = Set.of("09", "10", "11", "12");
    private static final MichiganMmcAudit MMC_AUDIT = new MichiganMmcAudit();

    private final CounselingAccessService access;
    private final CounselingCompliancePack counselingPack;

    public CounselingTodoProvider(CounselingAccessService access, CounselingCompliancePack counselingPack) {
        this.access = Objects.requireNonNull(access, "access");
        this.counselingPack = Objects.requireNonNull(counselingPack, "counselingPack");
    }

    public static boolean hasRule(String ruleId) {
        return ruleId != null && RULE_IDS.contains(ruleId);
    }

    /** Convenience overload that resolves the current school year and school names automatically. */
    public List<TodoItem> evaluate(DataSource ds, HomeReach reach, LocalDate today) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolYear = jdbc.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class)
                .optional()
                .orElse(-1L);
        if (schoolYear <= 0) {
            return List.of();
        }
        Map<Long, String> schoolNames = new HashMap<>();
        jdbc.sql("SELECT id, name FROM dbo.schools").query((rs, n) -> {
            schoolNames.put(rs.getLong("id"), rs.getString("name"));
            return null;
        }).list();
        return evaluate(ds, reach, schoolYear, today, schoolNames);
    }

    public List<TodoItem> evaluate(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        if (schoolYear <= 0 || !access.isModuleEnabled(ds)) {
            return List.of();
        }
        DeskAccess desk = access.deskAccessFor(ds, reach.userId());
        if (!desk.moduleEnabled()
                || (!desk.hasEnrollmentReach() && !desk.hasCaseloadReach() && !desk.hasInterventionistRoleOnly())) {
            return List.of();
        }
        Map<Long, String> names = schoolNames == null ? Map.of() : schoolNames;
        List<TodoItem> out = new ArrayList<>();
        if (desk.hasEnrollmentReach() || desk.hasCaseloadReach()) {
            out.addAll(evalEdpMissing(ds, reach, desk, schoolYear, today, names));
            out.addAll(evalCreditRecoveryRisk(ds, reach, desk, schoolYear, names));
            out.addAll(evalReferralsPending(ds, reach, desk, schoolYear, today, names));
            out.addAll(evalEwsHighRisk(ds, reach, desk, schoolYear, names));
        }
        out.addAll(evalMtssProgressOverdue(ds, reach, desk, schoolYear, today, names));
        return out;
    }

    public List<TodoItem> evaluateRule(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames, String ruleId) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        if (schoolYear <= 0 || !hasRule(ruleId) || !access.isModuleEnabled(ds)) {
            return List.of();
        }
        DeskAccess desk = access.deskAccessFor(ds, reach.userId());
        if (!desk.moduleEnabled()
                || (!desk.hasEnrollmentReach() && !desk.hasCaseloadReach() && !desk.hasInterventionistRoleOnly())) {
            return List.of();
        }
        Map<Long, String> names = schoolNames == null ? Map.of() : schoolNames;
        return switch (ruleId) {
            case RULE_EDP_MISSING -> (desk.hasEnrollmentReach() || desk.hasCaseloadReach())
                    ? evalEdpMissing(ds, reach, desk, schoolYear, today, names) : List.of();
            case RULE_CREDIT_RECOVERY_RISK -> (desk.hasEnrollmentReach() || desk.hasCaseloadReach())
                    ? evalCreditRecoveryRisk(ds, reach, desk, schoolYear, names) : List.of();
            case RULE_REFERRAL_PENDING -> (desk.hasEnrollmentReach() || desk.hasCaseloadReach())
                    ? evalReferralsPending(ds, reach, desk, schoolYear, today, names) : List.of();
            case RULE_EWS_HIGH_RISK -> (desk.hasEnrollmentReach() || desk.hasCaseloadReach())
                    ? evalEwsHighRisk(ds, reach, desk, schoolYear, names) : List.of();
            case RULE_MTSS_PROGRESS_OVERDUE -> evalMtssProgressOverdue(ds, reach, desk, schoolYear, today, names);
            default -> List.of();
        };
    }

    // ---- Rule 1: Missing or unreviewed Grade 7-12 EDPs --------------------------------------------------

    private List<TodoItem> evalEdpMissing(
            DataSource ds, HomeReach reach, DeskAccess desk, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        if (!reach.hasPermission(PERM_EDP_MISSING)) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Integer yearStart = jdbc.sql("SELECT YEAR(starts_on) FROM dbo.school_years WHERE id = ?")
                .param(schoolYear)
                .query(Integer.class)
                .optional()
                .orElse(today.getYear());

        TodoSeverity severity = TodoSeverity.INFO;
        if (today.isAfter(LocalDate.of(yearStart + 1, 3, 1))) {
            severity = TodoSeverity.CRITICAL;
        } else if (today.isAfter(LocalDate.of(yearStart, 11, 1))) {
            severity = TodoSeverity.WARNING;
        }

        boolean useCaseloadOnly = desk.hasCaseloadReach() && !desk.hasEnrollmentReach();
        Set<String> requiredGrades = counselingPack.requiredEdpGrades();

        List<StuRow> rows = queryScopedEnrolledStudents(jdbc, reach.userId(), desk, schoolYear, useCaseloadOnly);

        Map<Long, Long> countsBySchool = new LinkedHashMap<>();
        for (StuRow r : rows) {
            String g = MichiganCounselingPack.normalizeGrade(r.gradeLevel());
            if (g != null && requiredGrades.contains(g) && !"reviewed_current_year".equals(r.edpStatus())) {
                countsBySchool.merge(r.schoolId(), 1L, Long::sum);
            }
        }
        List<TodoItem> items = new ArrayList<>();
        for (var entry : countsBySchool.entrySet()) {
            long schoolId = entry.getKey();
            long count = entry.getValue();
            String schoolName = schoolNames.getOrDefault(schoolId, "School #" + schoolId);
            items.add(new TodoItem(
                    RULE_EDP_MISSING + ":school:" + schoolId + ":sy:" + schoolYear,
                    RULE_EDP_MISSING,
                    "Grade 7-12 EDP annual review due",
                    count + (count == 1 ? " student needs" : " students need")
                            + " a current-year Educational Development Plan review.",
                    severity,
                    count,
                    "/counseling/edp?schoolId=" + schoolId + "&status=not_started",
                    schoolId,
                    schoolName,
                    false,
                    null,
                    false,
                    true));
        }
        return items;
    }

    // ---- Rule 2: MMC Graduation Pace / Credit Recovery Risk ---------------------------------------------

    private List<TodoItem> evalCreditRecoveryRisk(
            DataSource ds, HomeReach reach, DeskAccess desk, long schoolYear, Map<Long, String> schoolNames) {
        if (!reach.hasPermission(PERM_CREDIT_RECOVERY_RISK)) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        boolean useCaseloadOnly = desk.hasCaseloadReach() && !desk.hasEnrollmentReach();
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT st.id AS student_id, e.school_id, COALESCE(e.grade_level, st.grade_level) AS grade_level
                FROM dbo.enrollments AS e
                JOIN dbo.students AS st ON st.id = e.student_id
                WHERE e.is_primary = 1
                  AND e.end_date IS NULL
                  AND e.school_year_id = ?
                  AND st.status = N'active'
                """);
        params.add(schoolYear);
        appendScopeClause(sql, params, reach.userId(), desk, useCaseloadOnly, "e.student_id", "e.school_id", "e.school_year_id");

        record HsStu(long studentId, long schoolId, String gradeLevel) {}
        List<HsStu> students = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new HsStu(
                        rs.getLong("student_id"),
                        rs.getLong("school_id"),
                        rs.getString("grade_level")))
                .list();

        Map<Long, Long> riskCounts = new LinkedHashMap<>();
        Map<Long, Boolean> seniorAtRisk = new HashMap<>();

        for (HsStu stu : students) {
            String g = MichiganCounselingPack.normalizeGrade(stu.gradeLevel());
            if (g == null || !HS_GRADES.contains(g)) {
                continue;
            }
            GraduationAudit audit = quickAudit(jdbc, stu.studentId(), g);
            if (GraduationAudit.Status.ACTION_NEEDED.equals(audit.status()) || !audit.failedCourses().isEmpty()) {
                riskCounts.merge(stu.schoolId(), 1L, Long::sum);
                if ("12".equals(g)) {
                    seniorAtRisk.put(stu.schoolId(), true);
                }
            }
        }

        List<TodoItem> items = new ArrayList<>();
        for (var entry : riskCounts.entrySet()) {
            long schoolId = entry.getKey();
            long count = entry.getValue();
            boolean hasSenior = seniorAtRisk.getOrDefault(schoolId, false);
            String schoolName = schoolNames.getOrDefault(schoolId, "School #" + schoolId);
            items.add(new TodoItem(
                    RULE_CREDIT_RECOVERY_RISK + ":school:" + schoolId + ":sy:" + schoolYear,
                    RULE_CREDIT_RECOVERY_RISK,
                    "Graduation pace or credit recovery needed",
                    count + (count == 1 ? " high school student is" : " high school students are")
                            + " behind on Michigan Merit Curriculum credits or carrying an unrecovered failure.",
                    hasSenior ? TodoSeverity.CRITICAL : TodoSeverity.WARNING,
                    count,
                    "/counseling?schoolId=" + schoolId + "&focus=mmc_action",
                    schoolId,
                    schoolName,
                    false,
                    null,
                    false,
                    true));
        }
        return items;
    }

    // ---- Rule 3: Pending 504 / IEP Referrals > 5 days ---------------------------------------------------

    private List<TodoItem> evalReferralsPending(
            DataSource ds, HomeReach reach, DeskAccess desk, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        if (!reach.hasPermission(PERM_CREDIT_RECOVERY_RISK) && !reach.hasPermission("sped.desk")) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        boolean useCaseloadOnly = desk.hasCaseloadReach() && !desk.hasEnrollmentReach();
        Timestamp cutoff = Timestamp.from(today.minusDays(5).atStartOfDay().toInstant(ZoneOffset.UTC));

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT r.school_id, COUNT(*) AS cnt
                FROM dbo.counseling_support_referrals AS r
                WHERE r.status IN (N'submitted', N'under_review')
                  AND r.submitted_at <= ?
                """);
        params.add(cutoff);
        appendScopeClause(sql, params, reach.userId(), desk, useCaseloadOnly, "r.student_id", "r.school_id", "r.school_year_id");
        sql.append(" GROUP BY r.school_id");

        record RefCount(long schoolId, long count) {}
        List<RefCount> counts = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new RefCount(rs.getLong("school_id"), rs.getLong("cnt")))
                .list();

        List<TodoItem> items = new ArrayList<>();
        for (RefCount rc : counts) {
            if (rc.count() <= 0) {
                continue;
            }
            String schoolName = schoolNames.getOrDefault(rc.schoolId(), "School #" + rc.schoolId());
            items.add(new TodoItem(
                    RULE_REFERRAL_PENDING + ":school:" + rc.schoolId() + ":sy:" + schoolYear,
                    RULE_REFERRAL_PENDING,
                    "504 or IEP referrals awaiting review",
                    rc.count() + (rc.count() == 1 ? " referral has" : " referrals have")
                            + " been awaiting review for more than 5 days.",
                    TodoSeverity.WARNING,
                    rc.count(),
                    "/counseling/referrals?schoolId=" + rc.schoolId() + "&status=submitted",
                    rc.schoolId(),
                    schoolName,
                    false,
                    null,
                    false,
                    true));
        }
        return items;
    }

    // ---- Rule 4 (Phase 2): Unreviewed EWS High-Risk Students --------------------------------------------

    private List<TodoItem> evalEwsHighRisk(
            DataSource ds, HomeReach reach, DeskAccess desk, long schoolYear, Map<Long, String> schoolNames) {
        if (!reach.hasPermission(PERM_EWS_HIGH_RISK)) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        boolean useCaseloadOnly = desk.hasCaseloadReach() && !desk.hasEnrollmentReach();
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT ew.school_id, COUNT(*) AS cnt
                FROM dbo.student_ews_snapshots AS ew
                JOIN dbo.students AS st ON st.id = ew.student_id
                WHERE ew.school_year_id = ?
                  AND ew.risk_tier = N'high_risk'
                  AND ew.review_status = N'unreviewed'
                  AND st.status = N'active'
                """);
        params.add(schoolYear);
        appendScopeClause(sql, params, reach.userId(), desk, useCaseloadOnly, "ew.student_id", "ew.school_id", "ew.school_year_id");
        sql.append(" GROUP BY ew.school_id");

        record EwsCount(long schoolId, long count) {}
        List<EwsCount> counts = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new EwsCount(rs.getLong("school_id"), rs.getLong("cnt")))
                .list();

        List<TodoItem> items = new ArrayList<>();
        for (EwsCount ec : counts) {
            if (ec.count() <= 0) {
                continue;
            }
            String schoolName = schoolNames.getOrDefault(ec.schoolId(), "School #" + ec.schoolId());
            items.add(new TodoItem(
                    RULE_EWS_HIGH_RISK + ":school:" + ec.schoolId() + ":sy:" + schoolYear,
                    RULE_EWS_HIGH_RISK,
                    "Early Warning high-risk students awaiting review",
                    ec.count() + (ec.count() == 1 ? " student is" : " students are")
                            + " flagged high risk on Early Warning indicators and awaiting triage.",
                    TodoSeverity.CRITICAL,
                    ec.count(),
                    "/counseling/ews?schoolId=" + ec.schoolId() + "&riskTier=high_risk&triage=unreviewed",
                    ec.schoolId(),
                    schoolName,
                    false,
                    null,
                    false,
                    true));
        }
        return items;
    }

    // ---- Rule 5 (Phase 2): Overdue MTSS Progress Checks & 30-Day IRIP Deadlines -------------------------

    private List<TodoItem> evalMtssProgressOverdue(
            DataSource ds, HomeReach reach, DeskAccess desk, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        if (!reach.hasPermission(PERM_MTSS_OVERDUE)) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        int iripDeadlineDays = jdbc.sql("SELECT irip_creation_deadline_days FROM dbo.counseling_district_settings WHERE id = 1")
                .query(Integer.class)
                .optional()
                .orElse(30);

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT mp.school_id, mp.domain, mp.monitoring_cadence_days, mp.starts_on,
                       mp.irip_identified_on, mp.irip_parent_notified_on, lp.last_probe_date
                FROM dbo.mtss_intervention_plans AS mp
                JOIN dbo.students AS st ON st.id = mp.student_id
                OUTER APPLY (
                    SELECT MAX(pp.recorded_on) AS last_probe_date
                    FROM dbo.mtss_progress_points AS pp
                    WHERE pp.plan_id = mp.id AND pp.voided_at IS NULL
                ) AS lp
                WHERE mp.school_year_id = ?
                  AND mp.status = N'active'
                  AND st.status = N'active'
                """);
        params.add(schoolYear);

        if (desk.hasInterventionistRoleOnly()) {
            sql.append("""
                      AND (
                          mp.lead_user_id = ?
                          OR EXISTS (
                              SELECT 1 FROM dbo.mtss_plan_staff AS mps
                              WHERE mps.plan_id = mp.id AND mps.user_id = ? AND mps.active = 1
                          )
                      )
                    """);
            params.add(reach.userId());
            params.add(reach.userId());
        } else {
            boolean useCaseloadOnly = desk.hasCaseloadReach() && !desk.hasEnrollmentReach();
            appendScopeClause(sql, params, reach.userId(), desk, useCaseloadOnly, "mp.student_id", "mp.school_id", "mp.school_year_id");
        }

        record MtssDueRow(
                long schoolId,
                String domain,
                int cadenceDays,
                LocalDate startsOn,
                LocalDate iripIdentifiedOn,
                LocalDate iripParentNotifiedOn,
                LocalDate lastProbeDate) {}

        List<MtssDueRow> rows = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    Date s = rs.getDate("starts_on");
                    Date id = rs.getDate("irip_identified_on");
                    Date not = rs.getDate("irip_parent_notified_on");
                    Date lp = rs.getDate("last_probe_date");
                    return new MtssDueRow(
                            rs.getLong("school_id"),
                            rs.getString("domain"),
                            rs.getInt("monitoring_cadence_days"),
                            s == null ? null : s.toLocalDate(),
                            id == null ? null : id.toLocalDate(),
                            not == null ? null : not.toLocalDate(),
                            lp == null ? null : lp.toLocalDate());
                })
                .list();

        Map<Long, Long> dueCounts = new LinkedHashMap<>();
        Map<Long, Boolean> hasUrgentIrip = new HashMap<>();
        for (MtssDueRow r : rows) {
            LocalDate ref = r.lastProbeDate() != null ? r.lastProbeDate() : r.startsOn();
            boolean probeOverdue = ref != null && ChronoUnit.DAYS.between(ref, today) > r.cadenceDays();
            boolean iripUrgent = "reading_irip".equals(r.domain())
                    && r.iripIdentifiedOn() != null
                    && r.iripParentNotifiedOn() == null
                    && ChronoUnit.DAYS.between(today, r.iripIdentifiedOn().plusDays(iripDeadlineDays)) <= 7L;
            if (probeOverdue || iripUrgent) {
                dueCounts.merge(r.schoolId(), 1L, Long::sum);
                if (iripUrgent) {
                    hasUrgentIrip.put(r.schoolId(), true);
                }
            }
        }

        List<TodoItem> items = new ArrayList<>();
        for (var entry : dueCounts.entrySet()) {
            long schoolId = entry.getKey();
            long count = entry.getValue();
            boolean critical = hasUrgentIrip.getOrDefault(schoolId, false);
            String schoolName = schoolNames.getOrDefault(schoolId, "School #" + schoolId);
            items.add(new TodoItem(
                    RULE_MTSS_PROGRESS_OVERDUE + ":school:" + schoolId + ":sy:" + schoolYear,
                    RULE_MTSS_PROGRESS_OVERDUE,
                    "MTSS progress checks or IRIP deadlines due",
                    count + (count == 1 ? " active intervention plan has" : " active intervention plans have")
                            + " an overdue progress check or approaching 30-day IRIP deadline.",
                    critical ? TodoSeverity.CRITICAL : TodoSeverity.WARNING,
                    count,
                    "/counseling/mtss?schoolId=" + schoolId + "&status=overdue_check",
                    schoolId,
                    schoolName,
                    false,
                    null,
                    false,
                    true));
        }
        return items;
    }

    // ---- Helpers ----------------------------------------------------------------------------------------

    private record StuRow(long schoolId, String gradeLevel, String edpStatus) {}

    private static List<StuRow> queryScopedEnrolledStudents(
            JdbcClient jdbc, long userId, DeskAccess desk, long schoolYear, boolean useCaseloadOnly) {
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT e.school_id, COALESCE(e.grade_level, st.grade_level) AS grade_level, edp.status AS edp_status
                FROM dbo.enrollments AS e
                JOIN dbo.students AS st ON st.id = e.student_id
                LEFT JOIN dbo.student_edps AS edp
                  ON edp.student_id = st.id AND edp.school_year_id = e.school_year_id
                WHERE e.is_primary = 1
                  AND e.end_date IS NULL
                  AND e.school_year_id = ?
                  AND st.status = N'active'
                """);
        params.add(schoolYear);
        appendScopeClause(sql, params, userId, desk, useCaseloadOnly, "e.student_id", "e.school_id", "e.school_year_id");
        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new StuRow(
                        rs.getLong("school_id"),
                        rs.getString("grade_level"),
                        rs.getString("edp_status")))
                .list();
    }

    private static void appendScopeClause(
            StringBuilder sql, List<Object> params, long userId, DeskAccess desk, boolean useCaseloadOnly,
            String studentCol, String schoolCol, String yearCol) {
        if (!desk.districtWide()) {
            Set<Long> schools = desk.visibleSchoolIds();
            if (schools.isEmpty()) {
                sql.append(" AND 1 = 0 ");
                return;
            }
            sql.append(" AND ").append(schoolCol).append(" IN (")
                    .append(schools.stream().map(id -> "?").collect(Collectors.joining(",")))
                    .append(") ");
            params.addAll(schools);
        }
        if (useCaseloadOnly) {
            sql.append(" AND EXISTS (SELECT 1 FROM sis_internal.student_in_counselor_caseload(")
                    .append(studentCol).append(", ?, ").append(schoolCol).append(", ").append(yearCol).append(")) ");
            params.add(userId);
        }
    }

    private static GraduationAudit quickAudit(JdbcClient jdbc, long studentId, String gradeLevel) {
        List<TranscriptEntry> entries = jdbc.sql("""
                        SELECT id, course_code, course_title, letter_grade, subject_area,
                               credits_attempted, credits_earned, retake_excluded
                        FROM dbo.transcript_entries
                        WHERE student_id = ? AND status = N'posted'
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    BigDecimal att = rs.getBigDecimal("credits_attempted");
                    BigDecimal earn = rs.getBigDecimal("credits_earned");
                    boolean excl = rs.getBoolean("retake_excluded");
                    return new TranscriptEntry(
                            rs.getLong("id"),
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("letter_grade"),
                            "standard",
                            true,
                            rs.getString("subject_area"),
                            att == null ? BigDecimal.ZERO : att,
                            earn == null ? BigDecimal.ZERO : earn,
                            true,
                            att == null ? BigDecimal.ZERO : att,
                            BigDecimal.ZERO,
                            BigDecimal.ZERO,
                            excl,
                            excl,
                            null);
                })
                .list();
        List<CurriculumOverride> overrides = jdbc.sql("""
                        SELECT mmc_requirement_area, required_credits
                        FROM dbo.student_personal_curriculum_overrides
                        WHERE student_id = ? AND active = 1
                        """)
                .param(studentId)
                .query((rs, n) -> new CurriculumOverride(
                        rs.getString("mmc_requirement_area"),
                        rs.getBigDecimal("required_credits")))
                .list();
        return MMC_AUDIT.audit(new GraduationAuditInput(
                MichiganMmcAudit.defaultRequirements(), entries, overrides, gradeLevel));
    }
}
