package org.hydrogen.domain.counseling;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.text.Normalizer;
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
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.counseling.CounselingAccessService.DeskAccess;
import static org.hydrogen.domain.counseling.CounselingModels.*;
import org.hydrogen.domain.counseling.CounselingModels.*;
import org.hydrogen.spi.counseling.CounselingCompliancePack;
import org.hydrogen.spi.counseling.CounselingCompliancePack.CareerPathwaySpec;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.grading.GraduationAuditInput.CurriculumOverride;
import org.hydrogen.spi.grading.TranscriptEntry;
import org.hydrogen.state.mi.counseling.MichiganCounselingPack;
import org.hydrogen.state.mi.grading.MichiganMmcAudit;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deterministic two-layer counselor caseload engine ({@code dbo.counselor_caseload_rules} +
 * {@code dbo.student_counselor_assignments}), dry-run balance preview, prior-year rollover,
 * and Phase 1 Caseload Workbench loader.
 */
public class CounselingCaseloadService {

    private static final int LOCK_TIMEOUT_SECONDS = 10;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final MichiganMmcAudit MMC_AUDIT = new MichiganMmcAudit();

    private final CounselingAccessService access;
    private final AppLockService locks;
    private final CounselingCompliancePack counselingPack;

    public CounselingCaseloadService(
            CounselingAccessService access,
            AppLockService locks,
            CounselingCompliancePack counselingPack) {
        this.access = Objects.requireNonNull(access, "access");
        this.locks = Objects.requireNonNull(locks, "locks");
        this.counselingPack = Objects.requireNonNull(counselingPack, "counselingPack");
    }

    // ---- Assignable counselors & school-year helpers ----------------------------------------------------

    public List<StaffOption> listAssignableCounselors(DataSource ds, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        String sql = """
                SELECT DISTINCT u.id, u.display_name, u.email
                FROM dbo.users AS u
                JOIN dbo.user_role_assignments AS ura ON ura.user_id = u.id
                JOIN dbo.roles AS r ON r.id = ura.role_id
                WHERE u.status = N'active'
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND (r.role_key = N'counselor' OR r.reach = N'caseload')
                  AND (? IS NULL OR ura.school_id IS NULL OR ura.school_id = ?)
                ORDER BY u.display_name, u.id
                """;
        return JdbcClient.create(ds)
                .sql(sql)
                .params(new SqlParameterValue(Types.BIGINT, schoolId), new SqlParameterValue(Types.BIGINT, schoolId))
                .query((rs, n) -> new StaffOption(
                        rs.getLong("id"),
                        rs.getString("display_name"),
                        rs.getString("email")))
                .list();
    }

    public long currentSchoolYearId(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class)
                .optional()
                .orElseGet(() -> JdbcClient.create(ds)
                        .sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY starts_on DESC, id DESC")
                        .query(Long.class)
                        .optional()
                        .orElse(-1L));
    }

    public String schoolYearName(DataSource ds, long schoolYearId) {
        return JdbcClient.create(ds)
                .sql("SELECT name FROM dbo.school_years WHERE id = ?")
                .param(schoolYearId)
                .query(String.class)
                .optional()
                .orElse("");
    }

    // ---- Rule Builder CRUD & Prior-Year Rollover --------------------------------------------------------

    public List<CaseloadRule> listRules(DataSource ds, long actorUserId, long schoolId, Long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.allowsSchoolForRules(schoolId)) {
            throw new SecurityException("Not authorized to view caseload rules for school " + schoolId);
        }
        long yearId = schoolYearId != null ? schoolYearId : currentSchoolYearId(ds);
        CaseloadDryRunPreview preview = previewDryRun(ds, actorUserId, schoolId, yearId, null);
        return loadRawRules(ds, schoolId, yearId, preview.countByRuleId());
    }

    public long saveRule(DataSource ds, long actorUserId, SaveRuleRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.allowsSchoolForRules(req.schoolId())) {
            throw new SecurityException("Not authorized to manage caseload rules for school " + req.schoolId());
        }
        long yearId = req.schoolYearId() != null ? req.schoolYearId() : currentSchoolYearId(ds);
        if (yearId <= 0) {
            throw new IllegalArgumentException("No active school year found.");
        }
        if (req.priority() < 1) {
            throw new IllegalArgumentException("Rule priority must be 1 or greater.");
        }
        String ruleName = requireTrimmed(req.ruleName(), "Rule name", 120);
        String gradeCsv = normalizeGradesCsv(req.gradeLevels());
        String start = normalizeBound(req.lastNameStart());
        String end = normalizeBound(req.lastNameEnd());
        if ((start == null) != (end == null)) {
            throw new IllegalArgumentException("Specify both last name start and end bounds, or leave both blank.");
        }
        if (start != null && comparePrefixKey(start, end) > 0) {
            throw new IllegalArgumentException("Last name start bound must come before or equal end bound.");
        }
        String cfKey = normalizeCustomFieldKey(req.customFieldKey());
        String cfVal = blankToNull(req.customFieldValue());
        if ((cfKey == null) != (cfVal == null)) {
            throw new IllegalArgumentException("Specify both custom field key and value, or leave both blank.");
        }

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                if (req.ruleId() != null && req.ruleId() > 0) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.counselor_caseload_rules
                            SET counselor_user_id = ?, rule_name = ?, priority = ?,
                                grade_levels_csv = ?, last_name_start = ?, last_name_end = ?,
                                graduation_cohort_year = ?, custom_field_key = ?, custom_field_value = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ? AND school_id = ? AND school_year_id = ?
                            """)) {
                        ps.setLong(1, req.counselorUserId());
                        ps.setString(2, ruleName);
                        ps.setInt(3, req.priority());
                        setNullableString(ps, 4, gradeCsv);
                        setNullableString(ps, 5, start);
                        setNullableString(ps, 6, end);
                        setNullableInt(ps, 7, req.graduationCohortYear());
                        setNullableString(ps, 8, cfKey);
                        setNullableString(ps, 9, cfVal);
                        ps.setLong(10, req.ruleId());
                        ps.setLong(11, req.schoolId());
                        ps.setLong(12, yearId);
                        int updated = ps.executeUpdate();
                        if (updated == 0) {
                            throw new IllegalArgumentException("Caseload rule not found: " + req.ruleId());
                        }
                        return req.ruleId();
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.counselor_caseload_rules
                            (school_id, school_year_id, counselor_user_id, rule_name, priority,
                             grade_levels_csv, last_name_start, last_name_end,
                             graduation_cohort_year, custom_field_key, custom_field_value, active)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, req.schoolId());
                    ps.setLong(2, yearId);
                    ps.setLong(3, req.counselorUserId());
                    ps.setString(4, ruleName);
                    ps.setInt(5, req.priority());
                    setNullableString(ps, 6, gradeCsv);
                    setNullableString(ps, 7, start);
                    setNullableString(ps, 8, end);
                    setNullableInt(ps, 9, req.graduationCohortYear());
                    setNullableString(ps, 10, cfKey);
                    setNullableString(ps, 11, cfVal);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save caseload rule", e);
        }
    }

    public void deactivateRule(DataSource ds, long actorUserId, long ruleId) {
        Objects.requireNonNull(ds, "ds");
        Long schoolId = JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.counselor_caseload_rules WHERE id = ?")
                .param(ruleId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Caseload rule not found: " + ruleId));
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.allowsSchoolForRules(schoolId)) {
            throw new SecurityException("Not authorized to deactivate caseload rules for school " + schoolId);
        }
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.counselor_caseload_rules
                        SET active = 0, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setLong(1, ruleId);
                    ps.executeUpdate();
                    return null;
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to deactivate caseload rule", e);
        }
    }

    public int copyRulesFromPriorYear(DataSource ds, long actorUserId, long schoolId, Long targetSchoolYearId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.allowsSchoolForRules(schoolId)) {
            throw new SecurityException("Not authorized to copy caseload rules for school " + schoolId);
        }
        long targetYear = targetSchoolYearId != null ? targetSchoolYearId : currentSchoolYearId(ds);
        JdbcClient jdbc = JdbcClient.create(ds);
        Long priorYear = jdbc.sql("""
                        SELECT TOP (1) sy_prev.id
                        FROM dbo.school_years AS sy_prev
                        JOIN dbo.school_years AS sy_cur ON sy_cur.id = ?
                        WHERE sy_prev.starts_on < sy_cur.starts_on
                        ORDER BY sy_prev.starts_on DESC, sy_prev.id DESC
                        """)
                .param(targetYear)
                .query(Long.class)
                .optional()
                .orElse(null);
        if (priorYear == null) {
            return 0;
        }
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.counselor_caseload_rules
                            (school_id, school_year_id, counselor_user_id, rule_name, priority,
                             grade_levels_csv, last_name_start, last_name_end,
                             graduation_cohort_year, custom_field_key, custom_field_value, active)
                        SELECT
                            r.school_id, ?, r.counselor_user_id, r.rule_name, r.priority,
                            r.grade_levels_csv, r.last_name_start, r.last_name_end,
                            r.graduation_cohort_year, r.custom_field_key, r.custom_field_value, 1
                        FROM dbo.counselor_caseload_rules AS r
                        WHERE r.school_id = ?
                          AND r.school_year_id = ?
                          AND r.active = 1
                        """)) {
                    ps.setLong(1, targetYear);
                    ps.setLong(2, schoolId);
                    ps.setLong(3, priorYear);
                    return ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to copy caseload rules from prior school year", e);
        }
    }

    // ---- Live Dry-Run Headcount Preview -----------------------------------------------------------------

    public CaseloadDryRunPreview previewDryRun(
            DataSource ds, long actorUserId, long schoolId, Long schoolYearId, SaveRuleRequest candidate) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.allowsSchoolForRules(schoolId)) {
            throw new SecurityException("Not authorized to preview caseload rules for school " + schoolId);
        }
        long yearId = schoolYearId != null ? schoolYearId : currentSchoolYearId(ds);
        String yearName = schoolYearName(ds, yearId);
        JdbcClient jdbc = JdbcClient.create(ds);

        List<CaseloadRule> activeRules = new ArrayList<>(loadRawRules(ds, schoolId, yearId, Map.of()));
        if (candidate != null) {
            String counselorName = jdbc.sql("SELECT display_name FROM dbo.users WHERE id = ?")
                    .param(candidate.counselorUserId())
                    .query(String.class)
                    .optional()
                    .orElse("Counselor #" + candidate.counselorUserId());
            long candId = candidate.ruleId() != null && candidate.ruleId() > 0 ? candidate.ruleId() : -1L;
            if (candId > 0) {
                activeRules.removeIf(r -> r.id() == candId);
            }
            activeRules.add(new CaseloadRule(
                    candId, schoolId, yearId, candidate.counselorUserId(), counselorName,
                    blankToNull(candidate.ruleName()) == null ? "Preview rule" : candidate.ruleName().trim(),
                    Math.max(1, candidate.priority()),
                    normalizeGradeList(candidate.gradeLevels()),
                    normalizeBound(candidate.lastNameStart()),
                    normalizeBound(candidate.lastNameEnd()),
                    candidate.graduationCohortYear(),
                    normalizeCustomFieldKey(candidate.customFieldKey()),
                    blankToNull(candidate.customFieldValue()),
                    true, 0));
            activeRules.sort(Comparator.comparingInt(CaseloadRule::priority).thenComparingLong(CaseloadRule::id));
        }

        // Load active primary overrides for this school/year.
        LocalDate today = LocalDate.now();
        record OverrideHit(long studentId, long counselorUserId, String counselorName) {}
        Map<Long, OverrideHit> primaryOverrides = new HashMap<>();
        jdbc.sql("""
                        SELECT a.student_id, a.counselor_user_id, u.display_name
                        FROM dbo.student_counselor_assignments AS a
                        JOIN dbo.users AS u ON u.id = a.counselor_user_id
                        WHERE a.school_id = ?
                          AND a.school_year_id = ?
                          AND a.active = 1
                          AND a.is_primary = 1
                          AND a.effective_from <= ?
                          AND (a.effective_to IS NULL OR a.effective_to >= ?)
                        ORDER BY a.effective_from DESC, a.id DESC
                        """)
                .params(schoolId, yearId, Date.valueOf(today), Date.valueOf(today))
                .query((rs, n) -> new OverrideHit(
                        rs.getLong("student_id"),
                        rs.getLong("counselor_user_id"),
                        rs.getString("display_name")))
                .list()
                .forEach(hit -> primaryOverrides.putIfAbsent(hit.studentId(), hit));

        // Load open primary enrolled students at this school/year.
        record EnrolledStudent(
                long studentId, String sisId, String firstName, String lastName,
                String gradeLevel, Integer cohortYear, String customFieldsJson) {}
        List<EnrolledStudent> students = jdbc.sql("""
                        SELECT st.id AS student_id, st.sis_id, st.first_name, st.last_name,
                               COALESCE(e.grade_level, st.grade_level) AS grade_level,
                               st.graduation_cohort_year, st.custom_fields_json
                        FROM dbo.enrollments AS e
                        JOIN dbo.students AS st ON st.id = e.student_id
                        WHERE e.school_id = ?
                          AND e.school_year_id = ?
                          AND e.is_primary = 1
                          AND e.end_date IS NULL
                          AND st.status = N'active'
                        ORDER BY st.last_name, st.first_name, st.id
                        """)
                .params(schoolId, yearId)
                .query((rs, n) -> {
                    int cohort = rs.getInt("graduation_cohort_year");
                    boolean cohortNull = rs.wasNull();
                    return new EnrolledStudent(
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getString("grade_level"),
                            cohortNull ? null : cohort,
                            rs.getString("custom_fields_json"));
                })
                .list();

        class Acc {
            final long userId;
            final String name;
            int ruleCount;
            int overrideCount;

            Acc(long userId, String name) {
                this.userId = userId;
                this.name = name;
            }
        }
        Map<Long, Acc> countsByCounselor = new LinkedHashMap<>();
        for (CaseloadRule r : activeRules) {
            countsByCounselor.computeIfAbsent(r.counselorUserId(), id -> new Acc(id, r.counselorName()));
        }
        Map<Long, Integer> countByRuleId = new HashMap<>();
        List<UnassignedStudent> unassigned = new ArrayList<>();

        for (EnrolledStudent stu : students) {
            OverrideHit ov = primaryOverrides.get(stu.studentId());
            if (ov != null) {
                Acc acc = countsByCounselor.computeIfAbsent(ov.counselorUserId(), id -> new Acc(id, ov.counselorName()));
                acc.overrideCount++;
                continue;
            }
            CaseloadRule winner = matchFirstRule(activeRules, stu.gradeLevel(), stu.lastName(), stu.cohortYear(), stu.customFieldsJson());
            if (winner != null) {
                Acc acc = countsByCounselor.computeIfAbsent(winner.counselorUserId(), id -> new Acc(id, winner.counselorName()));
                acc.ruleCount++;
                countByRuleId.merge(winner.id(), 1, Integer::sum);
            } else {
                unassigned.add(new UnassignedStudent(
                        stu.studentId(),
                        stu.sisId(),
                        stu.lastName() + ", " + stu.firstName(),
                        stu.gradeLevel()));
            }
        }

        List<CounselorHeadcount> headcounts = countsByCounselor.values().stream()
                .map(a -> new CounselorHeadcount(a.userId, a.name, a.ruleCount, a.overrideCount, a.ruleCount + a.overrideCount))
                .sorted(Comparator.comparing(CounselorHeadcount::counselorName))
                .toList();

        return new CaseloadDryRunPreview(
                schoolId, yearId, yearName, students.size(), unassigned.size(),
                headcounts, unassigned, countByRuleId);
    }

    // ---- Explicit Student Counselor Overrides (serialized with sp_getapplock) ---------------------------

    public long assignOverride(DataSource ds, long actorUserId, AssignOverrideRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.allowsSchoolForRules(req.schoolId())) {
            throw new SecurityException("Not authorized to assign counselor overrides for school " + req.schoolId());
        }
        long yearId = req.schoolYearId() != null ? req.schoolYearId() : currentSchoolYearId(ds);
        if (yearId <= 0) {
            throw new IllegalArgumentException("No active school year found.");
        }
        String reason = normalizeReason(req.assignmentReason());
        LocalDate from = req.effectiveFrom() != null ? req.effectiveFrom() : LocalDate.now();
        LocalDate to = req.effectiveTo();
        if (to != null && to.isBefore(from)) {
            throw new IllegalArgumentException("Effective end date cannot be before start date.");
        }
        String notes = blankToNull(req.notes());
        if (notes != null && notes.length() > 500) {
            notes = notes.substring(0, 500);
        }

        String lockKey = "counselor_override:" + req.studentId() + ":" + yearId;
        final String finalNotes = notes;
        return locks.withTransactionLock(ds, lockKey, LOCK_TIMEOUT_SECONDS, jdbc -> {
            jdbc.sql("EXEC sys.sp_set_session_context @key = N'sis_actor_user_id', @value = ?")
                    .param(Long.toString(actorUserId))
                    .update();
            try {
                if (req.primary()) {
                    // Close or deactivate any overlapping active primary override for this student/year.
                    jdbc.sql("""
                                    UPDATE dbo.student_counselor_assignments
                                    SET effective_to = CASE
                                            WHEN effective_from < ? THEN DATEADD(DAY, -1, ?)
                                            ELSE effective_from
                                        END,
                                        active = CASE WHEN effective_from >= ? THEN 0 ELSE active END,
                                        updated_at = SYSUTCDATETIME()
                                    WHERE student_id = ?
                                      AND school_year_id = ?
                                      AND active = 1
                                      AND is_primary = 1
                                      AND (effective_to IS NULL OR effective_to >= ?)
                                    """)
                            .params(Date.valueOf(from), Date.valueOf(from), Date.valueOf(from),
                                    req.studentId(), yearId, Date.valueOf(from))
                            .update();
                }

                Long insertedId = jdbc.sql("""
                                SET NOCOUNT ON;
                                INSERT INTO dbo.student_counselor_assignments
                                    (student_id, school_id, school_year_id, counselor_user_id, is_primary,
                                     assignment_reason, effective_from, effective_to, notes, active, assigned_by_user_id)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?);
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                """)
                        .params(req.studentId(), req.schoolId(), yearId, req.counselorUserId(),
                                req.primary() ? 1 : 0, reason, Date.valueOf(from),
                                new SqlParameterValue(Types.DATE, to != null ? Date.valueOf(to) : null),
                                new SqlParameterValue(Types.NVARCHAR, finalNotes),
                                actorUserId)
                        .query(Long.class)
                        .single();
                return insertedId;
            } finally {
                jdbc.sql("EXEC sys.sp_set_session_context @key = N'sis_actor_user_id', @value = NULL").update();
            }
        });
    }

    public void endOverride(DataSource ds, long actorUserId, long assignmentId, LocalDate endDate) {
        Objects.requireNonNull(ds, "ds");
        Long schoolId = JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.student_counselor_assignments WHERE id = ?")
                .param(assignmentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Counselor override not found: " + assignmentId));
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.allowsSchoolForRules(schoolId)) {
            throw new SecurityException("Not authorized to end counselor overrides for school " + schoolId);
        }
        LocalDate effectiveEnd = endDate != null ? endDate : LocalDate.now();
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.student_counselor_assignments
                        SET effective_to = CASE WHEN effective_from > ? THEN effective_from ELSE ? END,
                            active = 0,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setDate(1, Date.valueOf(effectiveEnd));
                    ps.setDate(2, Date.valueOf(effectiveEnd));
                    ps.setLong(3, assignmentId);
                    ps.executeUpdate();
                    return null;
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to end counselor override", e);
        }
    }

    public List<CaseloadOverride> listOverrides(
            DataSource ds, long actorUserId, Long schoolId, Long schoolYearId, String search) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.canManageCaseloads()) {
            throw new SecurityException("Not authorized to view counselor overrides.");
        }
        if (schoolId != null && !desk.allowsSchoolForRules(schoolId)) {
            throw new SecurityException("Not authorized for school " + schoolId);
        }
        long yearId = schoolYearId != null ? schoolYearId : currentSchoolYearId(ds);
        String q = blankToNull(search);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT a.id, a.student_id, st.sis_id, st.first_name, st.last_name,
                       st.grade_level, a.school_id, a.school_year_id,
                       a.counselor_user_id, u.display_name AS counselor_name,
                       a.is_primary, a.assignment_reason, a.effective_from, a.effective_to,
                       a.notes, a.active
                FROM dbo.student_counselor_assignments AS a
                JOIN dbo.students AS st ON st.id = a.student_id
                JOIN dbo.users AS u ON u.id = a.counselor_user_id
                WHERE a.school_year_id = ?
                  AND a.active = 1
                """);
        params.add(yearId);
        if (schoolId != null) {
            sql.append(" AND a.school_id = ? ");
            params.add(schoolId);
        } else if (!desk.enrollmentDistrictWide()) {
            Set<Long> allowed = desk.enrollmentSchoolIds();
            if (allowed.isEmpty()) {
                return List.of();
            }
            sql.append(" AND a.school_id IN (")
                    .append(allowed.stream().map(id -> "?").collect(Collectors.joining(",")))
                    .append(") ");
            params.addAll(allowed);
        }
        if (q != null) {
            sql.append(" AND (st.last_name LIKE ? OR st.first_name LIKE ? OR st.sis_id LIKE ? OR u.display_name LIKE ?) ");
            String like = "%" + q + "%";
            params.add(like);
            params.add(like);
            params.add(like);
            params.add(like);
        }
        sql.append(" ORDER BY a.effective_from DESC, a.id DESC");
        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    Date from = rs.getDate("effective_from");
                    Date to = rs.getDate("effective_to");
                    return new CaseloadOverride(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("last_name") + ", " + rs.getString("first_name"),
                            rs.getString("grade_level"),
                            rs.getLong("school_id"),
                            rs.getLong("school_year_id"),
                            rs.getLong("counselor_user_id"),
                            rs.getString("counselor_name"),
                            rs.getBoolean("is_primary"),
                            rs.getString("assignment_reason"),
                            from != null ? from.toLocalDate() : null,
                            to != null ? to.toLocalDate() : null,
                            rs.getString("notes"),
                            rs.getBoolean("active"));
                })
                .list();
    }

    // ---- Deterministic Student Counselor Resolution -----------------------------------------------------

    public Optional<ResolvedCounselor> resolveAssignedCounselor(DataSource ds, long studentId, Long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        long yearId = schoolYearId != null ? schoolYearId : currentSchoolYearId(ds);
        LocalDate today = LocalDate.now();

        record EnrRow(long schoolId, long yearId, String gradeLevel, String lastName, Integer cohort, String customFieldsJson) {}
        Optional<EnrRow> enrOpt = jdbc.sql("""
                        SELECT TOP (1) e.school_id, e.school_year_id,
                               COALESCE(e.grade_level, st.grade_level) AS grade_level,
                               st.last_name, st.graduation_cohort_year, st.custom_fields_json
                        FROM dbo.enrollments AS e
                        JOIN dbo.students AS st ON st.id = e.student_id
                        WHERE e.student_id = ?
                          AND e.is_primary = 1
                          AND e.end_date IS NULL
                          AND (? <= 0 OR e.school_year_id = ?)
                        ORDER BY e.start_date DESC, e.id DESC
                        """)
                .params(studentId, yearId, yearId)
                .query((rs, n) -> {
                    int cohort = rs.getInt("graduation_cohort_year");
                    boolean cohortNull = rs.wasNull();
                    return new EnrRow(
                            rs.getLong("school_id"),
                            rs.getLong("school_year_id"),
                            rs.getString("grade_level"),
                            rs.getString("last_name"),
                            cohortNull ? null : cohort,
                            rs.getString("custom_fields_json"));
                })
                .optional();
        if (enrOpt.isEmpty()) {
            return Optional.empty();
        }
        EnrRow enr = enrOpt.get();

        Optional<ResolvedCounselor> override = jdbc.sql("""
                        SELECT TOP (1) a.counselor_user_id, u.display_name, a.assignment_reason
                        FROM dbo.student_counselor_assignments AS a
                        JOIN dbo.users AS u ON u.id = a.counselor_user_id
                        WHERE a.student_id = ?
                          AND a.school_id = ?
                          AND a.school_year_id = ?
                          AND a.active = 1
                          AND a.is_primary = 1
                          AND a.effective_from <= ?
                          AND (a.effective_to IS NULL OR a.effective_to >= ?)
                        ORDER BY a.effective_from DESC, a.id DESC
                        """)
                .params(studentId, enr.schoolId(), enr.yearId(), Date.valueOf(today), Date.valueOf(today))
                .query((rs, n) -> new ResolvedCounselor(
                        rs.getLong("counselor_user_id"),
                        rs.getString("display_name"),
                        "override",
                        rs.getString("assignment_reason")))
                .optional();
        if (override.isPresent()) {
            return override;
        }

        List<CaseloadRule> rules = loadRawRules(ds, enr.schoolId(), enr.yearId(), Map.of());
        CaseloadRule winner = matchFirstRule(rules, enr.gradeLevel(), enr.lastName(), enr.cohort(), enr.customFieldsJson());
        if (winner == null) {
            return Optional.empty();
        }
        return Optional.of(new ResolvedCounselor(
                winner.counselorUserId(), winner.counselorName(), "rule", winner.ruleName()));
    }

    // ---- Phase 1 Caseload Workbench (/counseling) -------------------------------------------------------

    public CaseloadWorkbenchView loadCaseloadWorkbench(
            DataSource ds, long actorUserId, Long schoolId, String focusFilter, String gradeFilter, String search) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.canOpenCaseloadPivot()) {
            throw new SecurityException("Not authorized to open Counseling caseload workbench.");
        }
        if (schoolId != null && !desk.allowsSchoolForDesk(schoolId)) {
            throw new SecurityException("Not authorized for school " + schoolId);
        }
        long yearId = currentSchoolYearId(ds);
        String yearName = schoolYearName(ds, yearId);
        JdbcClient jdbc = JdbcClient.create(ds);

        Map<String, String> pathwayLabels = counselingPack.careerPathways().stream()
                .collect(Collectors.toMap(CareerPathwaySpec::code, CareerPathwaySpec::label, (a, b) -> a));
        Set<String> requiredEdpGrades = counselingPack.requiredEdpGrades();

        // Scope students: if user has caseload reach (and not enrollment reach), use student_in_counselor_caseload;
        // if enrollment reach, list open primary students at visible schools.
        boolean useCaseloadOnly = desk.hasCaseloadReach() && !desk.hasEnrollmentReach();
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT st.id AS student_id, st.sis_id, st.first_name, st.last_name,
                       COALESCE(e.grade_level, st.grade_level) AS grade_level,
                       e.school_id, sc.name AS school_name,
                       edp.status AS edp_status, edp.primary_pathway_code,
                       CASE WHEN EXISTS (
                           SELECT 1 FROM dbo.student_counselor_assignments a
                           WHERE a.student_id = st.id AND a.school_id = e.school_id
                             AND a.school_year_id = e.school_year_id AND a.active = 1
                             AND a.effective_from <= CAST(SYSUTCDATETIME() AS DATE)
                             AND (a.effective_to IS NULL OR a.effective_to >= CAST(SYSUTCDATETIME() AS DATE))
                       ) THEN N'override' ELSE N'rule' END AS assignment_source,
                       CASE WHEN EXISTS (
                           SELECT 1 FROM dbo.mtss_intervention_plans mp
                           WHERE mp.student_id = st.id AND mp.school_year_id = e.school_year_id
                             AND mp.status = N'active'
                       ) THEN 1 ELSE 0 END AS has_active_mtss
                FROM dbo.enrollments AS e
                JOIN dbo.students AS st ON st.id = e.student_id
                JOIN dbo.schools AS sc ON sc.id = e.school_id
                LEFT JOIN dbo.student_edps AS edp
                  ON edp.student_id = st.id AND edp.school_year_id = e.school_year_id
                WHERE e.is_primary = 1
                  AND e.end_date IS NULL
                  AND st.status = N'active'
                  AND (? <= 0 OR e.school_year_id = ?)
                """);
        params.add(yearId);
        params.add(yearId);

        if (schoolId != null) {
            sql.append(" AND e.school_id = ? ");
            params.add(schoolId);
        } else if (!desk.districtWide()) {
            Set<Long> schools = desk.visibleSchoolIds();
            if (schools.isEmpty()) {
                return new CaseloadWorkbenchView(yearId, yearName, "No caseload assigned", 0, 0, 0, 0, 0, List.of());
            }
            sql.append(" AND e.school_id IN (")
                    .append(schools.stream().map(id -> "?").collect(Collectors.joining(",")))
                    .append(") ");
            params.addAll(schools);
        }
        if (useCaseloadOnly) {
            sql.append(" AND EXISTS (SELECT 1 FROM sis_internal.student_in_counselor_caseload(st.id, ?, e.school_id, e.school_year_id)) ");
            params.add(actorUserId);
        }
        sql.append(" ORDER BY st.last_name, st.first_name, st.id");

        record RawStu(
                long studentId, String sisId, String displayName, String gradeLevel,
                long schoolId, String schoolName, String edpStatus, String primaryPathwayCode,
                String assignmentSource, boolean hasActiveMtss) {}

        List<RawStu> rawList = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new RawStu(
                        rs.getLong("student_id"),
                        rs.getString("sis_id"),
                        rs.getString("last_name") + ", " + rs.getString("first_name"),
                        rs.getString("grade_level"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("edp_status"),
                        rs.getString("primary_pathway_code"),
                        rs.getString("assignment_source"),
                        rs.getInt("has_active_mtss") == 1))
                .list();

        int edpNeeded = 0;
        int mmcActionNeeded = 0;
        String q = blankToNull(search);
        String normGradeFilter = MichiganCounselingPack.normalizeGrade(gradeFilter);
        String focus = focusFilter == null ? "all" : focusFilter.trim().toLowerCase(Locale.ROOT);

        List<CaseloadStudentRow> rows = new ArrayList<>();
        for (RawStu stu : rawList) {
            String normGrade = MichiganCounselingPack.normalizeGrade(stu.gradeLevel());
            boolean edpReq = normGrade != null && requiredEdpGrades.contains(normGrade);
            String edpStatus = stu.edpStatus() == null ? "not_started" : stu.edpStatus();
            if (edpReq && !"reviewed_current_year".equals(edpStatus)) {
                edpNeeded++;
            }

            boolean hsGrade = normGrade != null && Set.of("09", "10", "11", "12").contains(normGrade);
            String mmcStatus = null;
            String mmcNote = "";
            if (hsGrade) {
                GraduationAudit audit = quickMmcAudit(jdbc, stu.studentId(), normGrade);
                mmcStatus = audit.status();
                if (GraduationAudit.Status.ACTION_NEEDED.equals(mmcStatus)) {
                    mmcActionNeeded++;
                }
                if (!audit.failedCourses().isEmpty()) {
                    mmcNote = audit.failedCourses().size() + " unrecovered failure";
                } else {
                    mmcNote = audit.totalEarned() + " / " + audit.totalRequired() + " cr";
                }
            }

            String nextStep = deriveNextStep(edpReq, edpStatus, mmcStatus, stu.hasActiveMtss());

            // Apply UI filters AFTER computing top KPI totals so KPI tiles always reflect the full caseload.
            if (normGradeFilter != null && !normGradeFilter.equals(normGrade)) {
                continue;
            }
            if (q != null) {
                String ql = q.toLowerCase(Locale.ROOT);
                boolean hit = stu.displayName().toLowerCase(Locale.ROOT).contains(ql)
                        || (stu.sisId() != null && stu.sisId().toLowerCase(Locale.ROOT).contains(ql));
                if (!hit) {
                    continue;
                }
            }
            boolean focusMatch = switch (focus) {
                case "edp_needed" -> edpReq && !"reviewed_current_year".equals(edpStatus);
                case "mmc_action" -> GraduationAudit.Status.ACTION_NEEDED.equals(mmcStatus)
                        || GraduationAudit.Status.BEHIND.equals(mmcStatus);
                case "active_mtss" -> stu.hasActiveMtss();
                case "overrides" -> "override".equals(stu.assignmentSource());
                default -> true;
            };
            if (!focusMatch) {
                continue;
            }

            String pathwayLabel = stu.primaryPathwayCode() == null
                    ? null : pathwayLabels.getOrDefault(stu.primaryPathwayCode(), stu.primaryPathwayCode());
            rows.add(new CaseloadStudentRow(
                    stu.studentId(),
                    stu.sisId(),
                    stu.displayName(),
                    normGrade == null ? stu.gradeLevel() : normGrade,
                    stu.schoolId(),
                    stu.schoolName(),
                    stu.assignmentSource(),
                    "",
                    edpReq,
                    edpStatus,
                    pathwayLabel,
                    mmcStatus,
                    mmcNote,
                    stu.hasActiveMtss(),
                    nextStep));
        }

        // Count referrals awaiting review and conferences this month for the students in reach.
        int referralsAwaiting = countReferralsAwaiting(jdbc, actorUserId, useCaseloadOnly, schoolId, desk);
        int conferencesMonth = countConferencesThisMonth(jdbc, actorUserId, useCaseloadOnly, schoolId, desk);

        String headline = buildScopeHeadline(jdbc, actorUserId, yearId, yearName, useCaseloadOnly, rawList.size());
        return new CaseloadWorkbenchView(
                yearId, yearName, headline, rawList.size(), edpNeeded, mmcActionNeeded,
                referralsAwaiting, conferencesMonth, rows);
    }

    // ---- Internal matching helpers (exact mirror of sis_internal.student_in_counselor_caseload) ---------

    static CaseloadRule matchFirstRule(
            List<CaseloadRule> sortedActiveRules,
            String rawGrade,
            String lastName,
            Integer cohortYear,
            String customFieldsJson) {
        String normGrade = MichiganCounselingPack.normalizeGrade(rawGrade);
        String cleanLast = lastName == null ? "" : lastName.trim();
        for (CaseloadRule r : sortedActiveRules) {
            if (!r.active()) {
                continue;
            }
            if (!r.gradeLevels().isEmpty() && (normGrade == null || !r.gradeLevels().contains(normGrade))) {
                continue;
            }
            if (r.lastNameStart() != null && r.lastNameEnd() != null) {
                if (!matchesPrefixBounds(cleanLast, r.lastNameStart(), r.lastNameEnd())) {
                    continue;
                }
            }
            if (r.graduationCohortYear() != null && !r.graduationCohortYear().equals(cohortYear)) {
                continue;
            }
            if (r.customFieldKey() != null) {
                String actual = extractJsonField(customFieldsJson, r.customFieldKey());
                if (actual == null || comparePrefixKey(actual, r.customFieldValue()) != 0) {
                    continue;
                }
            }
            return r;
        }
        return null;
    }

    /** Prefix-inclusive accent-insensitive bound comparison mirroring SQL Server Latin1_General_100_CI_AI_SC. */
    public static boolean matchesPrefixBounds(String lastName, String startBound, String endBound) {
        if (lastName == null || lastName.isBlank()) {
            return false;
        }
        String foldedLast = foldAccentCase(lastName.trim());
        String foldedStart = foldAccentCase(startBound.trim());
        String foldedEnd = foldAccentCase(endBound.trim());
        String leftStart = foldedLast.length() >= foldedStart.length()
                ? foldedLast.substring(0, foldedStart.length()) : foldedLast;
        String leftEnd = foldedLast.length() >= foldedEnd.length()
                ? foldedLast.substring(0, foldedEnd.length()) : foldedLast;
        return leftStart.compareTo(foldedStart) >= 0 && leftEnd.compareTo(foldedEnd) <= 0;
    }

    private static int comparePrefixKey(String a, String b) {
        return foldAccentCase(a == null ? "" : a).compareTo(foldAccentCase(b == null ? "" : b));
    }

    private static String foldAccentCase(String value) {
        String decomposed = Normalizer.normalize(value, Normalizer.Form.NFD);
        StringBuilder sb = new StringBuilder(decomposed.length());
        for (int i = 0; i < decomposed.length(); i++) {
            char c = decomposed.charAt(i);
            if (Character.getType(c) != Character.NON_SPACING_MARK) {
                sb.append(Character.toUpperCase(c));
            }
        }
        return sb.toString();
    }

    private static String extractJsonField(String json, String key) {
        if (json == null || json.isBlank() || key == null) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(json);
            if (node == null || !node.isObject() || !node.has(key) || node.get(key).isNull()) {
                return null;
            }
            return node.get(key).asString();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private List<CaseloadRule> loadRawRules(
            DataSource ds, long schoolId, long schoolYearId, Map<Long, Integer> counts) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT r.id, r.school_id, r.school_year_id, r.counselor_user_id,
                               u.display_name AS counselor_name, r.rule_name, r.priority,
                               r.grade_levels_csv, r.last_name_start, r.last_name_end,
                               r.graduation_cohort_year, r.custom_field_key, r.custom_field_value, r.active
                        FROM dbo.counselor_caseload_rules AS r
                        JOIN dbo.users AS u ON u.id = r.counselor_user_id
                        WHERE r.school_id = ?
                          AND r.school_year_id = ?
                          AND r.active = 1
                        ORDER BY r.priority ASC, r.id ASC
                        """)
                .params(schoolId, schoolYearId)
                .query((rs, n) -> {
                    long id = rs.getLong("id");
                    int cohort = rs.getInt("graduation_cohort_year");
                    boolean cohortNull = rs.wasNull();
                    return new CaseloadRule(
                            id,
                            rs.getLong("school_id"),
                            rs.getLong("school_year_id"),
                            rs.getLong("counselor_user_id"),
                            rs.getString("counselor_name"),
                            rs.getString("rule_name"),
                            rs.getInt("priority"),
                            parseGradesCsv(rs.getString("grade_levels_csv")),
                            rs.getString("last_name_start"),
                            rs.getString("last_name_end"),
                            cohortNull ? null : cohort,
                            rs.getString("custom_field_key"),
                            rs.getString("custom_field_value"),
                            rs.getBoolean("active"),
                            counts.getOrDefault(id, 0));
                })
                .list();
    }

    private static GraduationAudit quickMmcAudit(JdbcClient jdbc, long studentId, String gradeLevel) {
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

    private static String deriveNextStep(boolean edpReq, String edpStatus, String mmcStatus, boolean hasMtss) {
        if (GraduationAudit.Status.ACTION_NEEDED.equals(mmcStatus)) {
            return "Review graduation credits";
        }
        if (edpReq && !"reviewed_current_year".equals(edpStatus)) {
            return "not_started".equals(edpStatus) ? "Start Grade 7-12 EDP" : "Complete annual EDP review";
        }
        if (GraduationAudit.Status.BEHIND.equals(mmcStatus)) {
            return "Check MMC course plan";
        }
        if (hasMtss) {
            return "Active MTSS support";
        }
        return "On track";
    }

    private static int countReferralsAwaiting(
            JdbcClient jdbc, long userId, boolean useCaseloadOnly, Long schoolId, DeskAccess desk) {
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT COUNT(*)
                FROM dbo.counseling_support_referrals AS r
                WHERE r.status IN (N'submitted', N'under_review')
                """);
        if (schoolId != null) {
            sql.append(" AND r.school_id = ? ");
            params.add(schoolId);
        } else if (!desk.districtWide()) {
            Set<Long> schools = desk.visibleSchoolIds();
            if (schools.isEmpty()) return 0;
            sql.append(" AND r.school_id IN (")
                    .append(schools.stream().map(id -> "?").collect(Collectors.joining(",")))
                    .append(") ");
            params.addAll(schools);
        }
        if (useCaseloadOnly) {
            sql.append(" AND EXISTS (SELECT 1 FROM sis_internal.student_in_counselor_caseload(r.student_id, ?, r.school_id, r.school_year_id)) ");
            params.add(userId);
        }
        return jdbc.sql(sql.toString()).params(params).query(Integer.class).optional().orElse(0);
    }

    private static int countConferencesThisMonth(
            JdbcClient jdbc, long userId, boolean useCaseloadOnly, Long schoolId, DeskAccess desk) {
        LocalDate firstOfMonth = LocalDate.now().withDayOfMonth(1);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT COUNT(*)
                FROM dbo.counseling_conference_logs AS c
                WHERE c.occurred_on >= ?
                """);
        params.add(Date.valueOf(firstOfMonth));
        if (schoolId != null) {
            sql.append(" AND c.school_id = ? ");
            params.add(schoolId);
        } else if (!desk.districtWide()) {
            Set<Long> schools = desk.visibleSchoolIds();
            if (schools.isEmpty()) return 0;
            sql.append(" AND c.school_id IN (")
                    .append(schools.stream().map(id -> "?").collect(Collectors.joining(",")))
                    .append(") ");
            params.addAll(schools);
        }
        if (useCaseloadOnly) {
            sql.append(" AND EXISTS (SELECT 1 FROM sis_internal.student_in_counselor_caseload(c.student_id, ?, c.school_id, c.school_year_id)) ");
            params.add(userId);
        }
        return jdbc.sql(sql.toString()).params(params).query(Integer.class).optional().orElse(0);
    }

    private static String buildScopeHeadline(
            JdbcClient jdbc, long userId, long yearId, String yearName, boolean useCaseloadOnly, int total) {
        if (!useCaseloadOnly) {
            return yearName + " · Active school caseload (" + total + " students)";
        }
        List<String> ruleLabels = jdbc.sql("""
                        SELECT rule_name, last_name_start, last_name_end
                        FROM dbo.counselor_caseload_rules
                        WHERE counselor_user_id = ? AND school_year_id = ? AND active = 1
                        ORDER BY priority ASC, id ASC
                        """)
                .params(userId, yearId)
                .query((rs, n) -> {
                    String s = rs.getString("last_name_start");
                    String e = rs.getString("last_name_end");
                    return s != null && e != null ? "Last name " + s + "-" + e : rs.getString("rule_name");
                })
                .list();
        String ruleText = ruleLabels.isEmpty() ? "Explicit assignments only" : String.join(", ", ruleLabels);
        return yearName + " · " + ruleText + " · " + total + " students";
    }

    private static String normalizeGradesCsv(List<String> grades) {
        List<String> clean = normalizeGradeList(grades);
        return clean.isEmpty() ? null : "," + String.join(",", clean) + ",";
    }

    private static List<String> normalizeGradeList(List<String> grades) {
        if (grades == null || grades.isEmpty()) {
            return List.of();
        }
        Set<String> set = new LinkedHashSet<>();
        for (String g : grades) {
            String n = MichiganCounselingPack.normalizeGrade(g);
            if (n != null) {
                set.add(n);
            }
        }
        return List.copyOf(set);
    }

    private static List<String> parseGradesCsv(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : csv.split(",")) {
            String t = part.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return List.copyOf(out);
    }

    private static String normalizeBound(String s) {
        String t = blankToNull(s);
        return t == null ? null : t.toUpperCase(Locale.ROOT);
    }

    private static String normalizeCustomFieldKey(String key) {
        String t = blankToNull(key);
        if (t == null) {
            return null;
        }
        String lower = t.toLowerCase(Locale.ROOT);
        if (!lower.matches("[a-z0-9_]+")) {
            throw new IllegalArgumentException("Custom field key may contain only lowercase letters, digits, and underscores.");
        }
        return lower;
    }

    private static String normalizeReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return "manual_override";
        }
        String clean = reason.trim().toLowerCase(Locale.ROOT);
        if (!VALID_ASSIGNMENT_REASONS.contains(clean)) {
            throw new IllegalArgumentException("Unsupported counselor assignment reason: " + reason);
        }
        return clean;
    }

    private static String blankToNull(String s) {
        return (s == null || s.trim().isEmpty()) ? null : s.trim();
    }

    private static String requireTrimmed(String s, String field, int max) {
        String t = blankToNull(s);
        if (t == null) {
            throw new IllegalArgumentException(field + " is required.");
        }
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static void setNullableInt(PreparedStatement ps, int index, Integer value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.INTEGER);
        } else {
            ps.setInt(index, value);
        }
    }

    private static long readInsertedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) {
                        return rs.getLong(1);
                    }
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("INSERT did not return SCOPE_IDENTITY()");
            }
            hasResult = ps.getMoreResults();
        }
    }
}
