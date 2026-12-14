package org.hydrogen.domain.counseling;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.counseling.CounselingAccessService.DeskAccess;
import org.hydrogen.domain.counseling.CounselingAccessService.StudentCounselingAccess;
import org.hydrogen.domain.counseling.CounselingPhase2Models.*;
import static org.hydrogen.domain.counseling.CounselingPhase2Models.*;
import org.hydrogen.spi.counseling.CounselingCompliancePack;
import org.hydrogen.spi.counseling.CounselingCompliancePack.EwsEvaluation;
import org.hydrogen.spi.counseling.CounselingCompliancePack.EwsStudentInput;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.grading.GraduationAuditInput.CurriculumOverride;
import org.hydrogen.spi.grading.TranscriptEntry;
import org.hydrogen.state.mi.counseling.MichiganCounselingPack;
import org.hydrogen.state.mi.grading.MichiganMmcAudit;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Deterministic, explainable ABC Early Warning System (EWS) calculation, threshold management,
 * nightly batch refresh ({@link EwsSnapshotRefreshTask}), triage tracking, and full student evidence
 * drill-down over live Attendance ({@code V007}), Discipline ({@code V014}), and Course/MMC ({@code V009}) data.
 */
public class EwsCalculationService {

    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final BigDecimal FAILING_PCT_CUTOFF = new BigDecimal("60.000");
    private static final Set<String> HS_GRADES = Set.of("09", "10", "11", "12");
    private static final Set<String> FAILING_LETTERS = Set.of("F", "E", "NC", "U");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final MichiganMmcAudit MMC_AUDIT = new MichiganMmcAudit();

    private final CounselingAccessService access;
    private final CounselingCaseloadService caseloads;
    private final CounselingCompliancePack counselingPack;

    public EwsCalculationService(
            CounselingAccessService access,
            CounselingCaseloadService caseloads,
            CounselingCompliancePack counselingPack) {
        this.access = Objects.requireNonNull(access, "access");
        this.caseloads = Objects.requireNonNull(caseloads, "caseloads");
        this.counselingPack = Objects.requireNonNull(counselingPack, "counselingPack");
    }

    /** Nightly unattended snapshot refresh runnable (honors module switch and district EWS setting). */
    public static final class EwsSnapshotRefreshTask implements Runnable {

        private final EwsCalculationService service;
        private final DataSource dataSource;
        private volatile int lastRefreshedCount;

        public EwsSnapshotRefreshTask(EwsCalculationService service, DataSource dataSource) {
            this.service = Objects.requireNonNull(service, "service");
            this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        }

        @Override
        public void run() {
            if (!service.access.isModuleEnabled(dataSource)) {
                lastRefreshedCount = 0;
                return;
            }
            boolean enabled = JdbcClient.create(dataSource)
                    .sql("SELECT ews_nightly_refresh_enabled FROM dbo.counseling_district_settings WHERE id = 1")
                    .query(Boolean.class)
                    .optional()
                    .orElse(true);
            if (!enabled) {
                lastRefreshedCount = 0;
                return;
            }
            lastRefreshedCount = service.refreshSchoolSnapshots(dataSource, 0L, null, null);
        }

        public int lastRefreshedCount() {
            return lastRefreshedCount;
        }
    }

    public EwsSnapshotRefreshTask createNightlyRefreshTask(DataSource ds) {
        return new EwsSnapshotRefreshTask(this, ds);
    }

    // ---- Threshold configuration (dbo.counseling_ews_thresholds) ----------------------------------------

    public EwsThresholdConfig loadThresholds(DataSource ds, Long schoolId, Long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        long yearId = resolveSchoolYearId(ds, schoolYearId);
        if (yearId <= 0) {
            return EwsThresholdConfig.defaults(schoolId, -1L);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (schoolId != null) {
            var schoolRow = queryThresholdRow(jdbc, schoolId, yearId);
            if (schoolRow != null) {
                return schoolRow;
            }
        }
        var districtRow = queryThresholdRow(jdbc, null, yearId);
        if (districtRow != null) {
            return districtRow;
        }
        return EwsThresholdConfig.defaults(schoolId, yearId);
    }

    public EwsThresholdConfig saveThresholds(DataSource ds, long actorUserId, SaveEwsThresholdsRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageEws()) {
            throw new SecurityException("Not authorized to configure Early Warning thresholds.");
        }
        if (req.schoolId() == null) {
            if (!desk.districtWide()) {
                throw new SecurityException("District-wide access is required to update district default EWS thresholds.");
            }
        } else if (!desk.allowsSchoolForDesk(req.schoolId())) {
            throw new SecurityException("Not authorized to update EWS thresholds for school " + req.schoolId());
        }

        validateThresholds(req);
        long yearId = resolveSchoolYearId(ds, req.schoolYearId());
        if (yearId <= 0) {
            throw new IllegalArgumentException("No active school year found.");
        }

        Instant now = Instant.now();
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        BigDecimal remHigh = req.behaviorRemovalDaysHigh().setScale(2, RoundingMode.HALF_UP);
        BigDecimal gpaDrop = req.gpaDropThreshold().setScale(3, RoundingMode.HALF_UP);

        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                Long existingId = findThresholdId(conn, req.schoolId(), yearId);
                if (existingId != null) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.counseling_ews_thresholds
                            SET chronic_absence_high_bps = ?,
                                chronic_absence_mod_bps = ?,
                                unexcused_streak_days = ?,
                                tardy_count_20d = ?,
                                behavior_major_high = ?,
                                behavior_removal_days_high = ?,
                                failing_courses_high = ?,
                                failing_courses_mod = ?,
                                gpa_drop_threshold = ?,
                                updated_at = ?
                            WHERE id = ?
                            """)) {
                        ps.setInt(1, req.chronicAbsenceHighBps());
                        ps.setInt(2, req.chronicAbsenceModBps());
                        ps.setInt(3, req.unexcusedStreakDays());
                        ps.setInt(4, req.tardyCount20d());
                        ps.setInt(5, req.behaviorMajorHigh());
                        ps.setBigDecimal(6, remHigh);
                        ps.setInt(7, req.failingCoursesHigh());
                        ps.setInt(8, req.failingCoursesMod());
                        ps.setBigDecimal(9, gpaDrop);
                        ps.setObject(10, nowUtc);
                        ps.setLong(11, existingId);
                        ps.executeUpdate();
                    }
                } else {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.counseling_ews_thresholds (
                                school_id, school_year_id, chronic_absence_high_bps, chronic_absence_mod_bps,
                                unexcused_streak_days, tardy_count_20d, behavior_major_high,
                                behavior_removal_days_high, failing_courses_high, failing_courses_mod,
                                gpa_drop_threshold, updated_at
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)) {
                        if (req.schoolId() == null) {
                            ps.setNull(1, Types.BIGINT);
                        } else {
                            ps.setLong(1, req.schoolId());
                        }
                        ps.setLong(2, yearId);
                        ps.setInt(3, req.chronicAbsenceHighBps());
                        ps.setInt(4, req.chronicAbsenceModBps());
                        ps.setInt(5, req.unexcusedStreakDays());
                        ps.setInt(6, req.tardyCount20d());
                        ps.setInt(7, req.behaviorMajorHigh());
                        ps.setBigDecimal(8, remHigh);
                        ps.setInt(9, req.failingCoursesHigh());
                        ps.setInt(10, req.failingCoursesMod());
                        ps.setBigDecimal(11, gpaDrop);
                        ps.setObject(12, nowUtc);
                        ps.executeUpdate();
                    }
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save Early Warning thresholds", e);
        }
        return loadThresholds(ds, req.schoolId(), yearId);
    }

    // ---- Batch & single-student deterministic ABC calculation -------------------------------------------

    /**
     * Recomputes and upserts {@code dbo.student_ews_snapshots} for all active students in scope.
     * Pass {@code actorUserId <= 0} for unattended system/nightly refresh tasks.
     */
    public int refreshSchoolSnapshots(DataSource ds, long actorUserId, Long schoolId, Long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            return 0;
        }
        boolean systemBatch = actorUserId <= 0;
        DeskAccess desk = null;
        if (!systemBatch) {
            desk = access.deskAccessFor(ds, actorUserId);
            if (!desk.canManageEws()) {
                throw new SecurityException("Not authorized to recalculate Early Warning snapshots.");
            }
            if (schoolId != null && !desk.allowsSchoolForDesk(schoolId)) {
                throw new SecurityException("Not authorized to refresh EWS for school " + schoolId);
            }
        }
        long yearId = resolveSchoolYearId(ds, schoolYearId);
        if (yearId <= 0) {
            return 0;
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT e.student_id, e.school_id,
                       COALESCE(e.grade_level, st.grade_level) COLLATE DATABASE_DEFAULT AS grade_level
                FROM dbo.enrollments AS e
                JOIN dbo.students AS st ON st.id = e.student_id
                WHERE e.is_primary = 1
                  AND e.end_date IS NULL
                  AND e.school_year_id = ?
                  AND st.status = N'active'
                """);
        params.add(yearId);
        if (schoolId != null) {
            sql.append(" AND e.school_id = ? ");
            params.add(schoolId);
        } else if (!systemBatch && desk != null && !desk.districtWide()) {
            Set<Long> schools = desk.visibleSchoolIds();
            if (schools.isEmpty()) {
                return 0;
            }
            sql.append(" AND e.school_id IN (")
                    .append(schools.stream().map(id -> "?").collect(Collectors.joining(",")))
                    .append(") ");
            params.addAll(schools);
        }
        if (!systemBatch && desk != null && desk.hasCaseloadReach() && !desk.hasEnrollmentReach()) {
            sql.append(" AND EXISTS (SELECT 1 FROM sis_internal.student_in_counselor_caseload(e.student_id, ?, e.school_id, e.school_year_id)) ");
            params.add(actorUserId);
        }
        sql.append(" ORDER BY e.school_id, e.student_id ");

        record Target(long studentId, long schoolId, String gradeLevel) {}
        List<Target> targets = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new Target(
                        rs.getLong("student_id"),
                        rs.getLong("school_id"),
                        rs.getString("grade_level")))
                .list();

        Map<Long, EwsThresholdConfig> thresholdCache = new LinkedHashMap<>();
        int count = 0;
        for (Target t : targets) {
            EwsThresholdConfig cfg = thresholdCache.computeIfAbsent(
                    t.schoolId(), sid -> loadThresholds(ds, sid, yearId));
            computeAndUpsertInternal(ds, systemBatch ? null : actorUserId, t.studentId(), t.schoolId(), yearId, t.gradeLevel(), cfg);
            count++;
        }
        return count;
    }

    public EwsStudentRiskRow computeAndUpsertStudentSnapshot(
            DataSource ds, long actorUserId, long studentId, Long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId > 0) {
            DeskAccess desk = access.deskAccessFor(ds, actorUserId);
            StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
            if (!desk.moduleEnabled() || !desk.canManageEws() || !sa.canViewTier2()) {
                throw new SecurityException("Not authorized to recalculate EWS for student " + studentId);
            }
        }
        long yearId = resolveSchoolYearId(ds, schoolYearId);
        StudentEnrollContext ctx = requireStudentContext(ds, studentId, yearId);
        EwsThresholdConfig cfg = loadThresholds(ds, ctx.schoolId(), yearId);
        computeAndUpsertInternal(ds, actorUserId > 0 ? actorUserId : null, studentId, ctx.schoolId(), yearId, ctx.gradeLevel(), cfg);
        return loadSnapshotRow(JdbcClient.create(ds), studentId, yearId);
    }

    // ---- EWS Console (/counseling/ews) & Student Evidence Drill-Down ------------------------------------

    public EwsDashboardView loadDashboard(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            String riskTierFilter,
            String driverFilter,
            String triageFilter,
            String gradeFilter,
            String searchQuery) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.canOpenEwsPivot()) {
            throw new SecurityException("Not authorized to view Early Warning System.");
        }
        if (schoolId != null && !desk.hasInterventionistRoleOnly() && !desk.allowsSchoolForDesk(schoolId)) {
            throw new SecurityException("Not authorized to view Early Warning System for school " + schoolId);
        }
        long yearId = resolveSchoolYearId(ds, null);
        String yearName = yearId > 0 ? caseloads.schoolYearName(ds, yearId) : "";
        EwsThresholdConfig activeCfg = loadThresholds(ds, schoolId, yearId);
        if (yearId <= 0) {
            return new EwsDashboardView(-1L, "", 0, 0, 0, 0, 0, 0, null, false, 0L, activeCfg, List.of());
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT ew.student_id, st.sis_id, st.first_name, st.last_name,
                       COALESCE(e.grade_level, st.grade_level) COLLATE DATABASE_DEFAULT AS grade_level,
                       ew.school_id, sc.name AS school_name, ew.school_year_id,
                       ew.risk_tier, ew.attendance_tier, ew.behavior_tier, ew.course_tier,
                       ew.absence_rate_bps, ew.unexcused_streak_days, ew.tardies_20d,
                       ew.major_incident_count, ew.removal_days_ytd, ew.failing_course_count,
                       ew.current_gpa, ew.prior_gpa, ew.mmc_status, ew.indicators_json,
                       ew.review_status, rev.display_name AS reviewed_by_name,
                       ew.reviewed_at, ew.review_note, ew.computed_at
                FROM dbo.student_ews_snapshots AS ew
                JOIN dbo.students AS st ON st.id = ew.student_id
                JOIN dbo.schools AS sc ON sc.id = ew.school_id
                JOIN dbo.enrollments AS e
                  ON e.student_id = ew.student_id
                 AND e.school_id = ew.school_id
                 AND e.school_year_id = ew.school_year_id
                 AND e.is_primary = 1
                 AND e.end_date IS NULL
                LEFT JOIN dbo.users AS rev ON rev.id = ew.reviewed_by_user_id
                WHERE ew.school_year_id = ?
                  AND st.status = N'active'
                """);
        params.add(yearId);

        if (desk.hasInterventionistRoleOnly()) {
            sql.append("""
                      AND EXISTS (
                          SELECT 1
                          FROM dbo.mtss_plan_staff AS mps
                          JOIN dbo.mtss_intervention_plans AS mp ON mp.id = mps.plan_id
                          WHERE mp.student_id = ew.student_id
                            AND mps.user_id = ?
                            AND mps.active = 1
                      )
                    """);
            params.add(actorUserId);
        } else {
            if (schoolId != null) {
                sql.append(" AND ew.school_id = ? ");
                params.add(schoolId);
            } else if (!desk.districtWide()) {
                Set<Long> schools = desk.visibleSchoolIds();
                if (schools.isEmpty()) {
                    return new EwsDashboardView(yearId, yearName, 0, 0, 0, 0, 0, 0, null, false, 0L, activeCfg, List.of());
                }
                sql.append(" AND ew.school_id IN (")
                        .append(schools.stream().map(id -> "?").collect(Collectors.joining(",")))
                        .append(") ");
                params.addAll(schools);
            }
            if (desk.hasCaseloadReach() && !desk.hasEnrollmentReach()) {
                sql.append(" AND EXISTS (SELECT 1 FROM sis_internal.student_in_counselor_caseload(ew.student_id, ?, ew.school_id, ew.school_year_id)) ");
                params.add(actorUserId);
            }
        }

        List<EwsStudentRiskRow> allRows = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapRiskRow(rs))
                .list();

        int high = 0, moderate = 0, watch = 0, onTrack = 0, unreviewedHigh = 0, intervening = 0;
        Instant latestComputed = null;
        for (EwsStudentRiskRow r : allRows) {
            switch (r.riskTier()) {
                case "high_risk" -> {
                    high++;
                    if ("unreviewed".equals(r.reviewStatus())) {
                        unreviewedHigh++;
                    }
                }
                case "moderate" -> moderate++;
                case "watch" -> watch++;
                default -> onTrack++;
            }
            if ("intervening".equals(r.reviewStatus())) {
                intervening++;
            }
            if (r.computedAt() != null && (latestComputed == null || r.computedAt().isAfter(latestComputed))) {
                latestComputed = r.computedAt();
            }
        }

        long staleHours = latestComputed == null ? 0L : Math.max(0L, Duration.between(latestComputed, Instant.now()).toHours());
        boolean staleOver36 = latestComputed != null && staleHours > 36L;

        String normRisk = normalizeFilter(riskTierFilter);
        String normDriver = normalizeFilter(driverFilter);
        String normTriage = normalizeFilter(triageFilter);
        String normGrade = MichiganCounselingPack.normalizeGrade(gradeFilter);
        String normQ = searchQuery == null ? "" : searchQuery.trim().toLowerCase(Locale.ROOT);

        List<EwsStudentRiskRow> filtered = allRows.stream()
                .filter(r -> normRisk.isEmpty() || "all".equals(normRisk) || normRisk.equals(r.riskTier()))
                .filter(r -> matchesDriver(r, normDriver))
                .filter(r -> normTriage.isEmpty() || "all".equals(normTriage) || normTriage.equals(r.reviewStatus()))
                .filter(r -> normGrade == null || normGrade.equals(MichiganCounselingPack.normalizeGrade(r.gradeLevel())))
                .filter(r -> normQ.isEmpty()
                        || (r.displayName() != null && r.displayName().toLowerCase(Locale.ROOT).contains(normQ))
                        || (r.sisId() != null && r.sisId().toLowerCase(Locale.ROOT).contains(normQ)))
                .sorted(Comparator
                        .comparingInt((EwsStudentRiskRow r) -> riskSortRank(r.riskTier())).reversed()
                        .thenComparingInt(EwsStudentRiskRow::absenceRateBps).reversed()
                        .thenComparing(r -> r.displayName() == null ? "" : r.displayName()))
                .toList();

        return new EwsDashboardView(
                yearId, yearName, high, moderate, watch, onTrack, unreviewedHigh, intervening,
                latestComputed, staleOver36, staleHours, activeCfg, filtered);
    }

    public EwsStudentEvidenceView loadStudentEvidence(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canViewTier2() || (!desk.canViewEws() && !desk.canManageEws())) {
            throw new SecurityException("Not authorized to view Early Warning evidence for student " + studentId);
        }
        long yearId = resolveSchoolYearId(ds, null);
        String yearName = yearId > 0 ? caseloads.schoolYearName(ds, yearId) : "";
        StudentEnrollContext ctx = requireStudentContext(ds, studentId, yearId);
        EwsThresholdConfig cfg = loadThresholds(ds, ctx.schoolId(), yearId);

        JdbcClient jdbc = JdbcClient.create(ds);
        EwsStudentRiskRow risk = loadSnapshotRow(jdbc, studentId, yearId);
        if (risk == null) {
            computeAndUpsertInternal(ds, null, studentId, ctx.schoolId(), yearId, ctx.gradeLevel(), cfg);
            risk = loadSnapshotRow(jdbc, studentId, yearId);
        }

        boolean hasIepOr504 = hasActiveIepOr504(jdbc, studentId);
        YearDateRange yw = loadSchoolYearDateRange(jdbc, yearId);
        List<EwsAttendanceAbsenceItem> recentAbsences = queryRecentAbsences(jdbc, studentId, yw);
        List<EwsBehaviorIncidentItem> behaviorIncidents = queryBehaviorIncidents(jdbc, studentId, yearId);
        List<EwsFailingCourseItem> failingCourses = queryFailingCourses(jdbc, studentId, yearId);
        BigDecimal earnedCredits = queryEarnedCredits(jdbc, studentId);
        int activeMtss = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.mtss_intervention_plans
                        WHERE student_id = ? AND status = N'active'
                        """)
                .param(studentId)
                .query(Integer.class)
                .optional()
                .orElse(0);

        return new EwsStudentEvidenceView(
                studentId,
                ctx.sisId(),
                ctx.displayName(),
                ctx.gradeLevel(),
                ctx.schoolId(),
                ctx.schoolName(),
                yearId,
                yearName,
                risk,
                cfg,
                hasIepOr504,
                earnedCredits,
                recentAbsences,
                behaviorIncidents,
                failingCourses,
                activeMtss);
    }

    public void recordTriage(
            DataSource ds, long actorUserId, long studentId, String reviewStatus, String reviewNote) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canViewTier2() || !desk.canManageEws()) {
            throw new SecurityException("Not authorized to record Early Warning triage for student " + studentId);
        }
        String normStatus = reviewStatus == null ? "" : reviewStatus.trim().toLowerCase(Locale.ROOT);
        if (!VALID_REVIEW_STATUSES.contains(normStatus)) {
            throw new IllegalArgumentException("Unsupported triage status: " + reviewStatus);
        }
        String trimmedNote = reviewNote == null ? null : reviewNote.trim();
        if (trimmedNote != null && trimmedNote.length() > 500) {
            trimmedNote = trimmedNote.substring(0, 500);
        }

        long yearId = resolveSchoolYearId(ds, null);
        StudentEnrollContext ctx = requireStudentContext(ds, studentId, yearId);
        JdbcClient jdbc = JdbcClient.create(ds);
        if (loadSnapshotRow(jdbc, studentId, yearId) == null) {
            EwsThresholdConfig cfg = loadThresholds(ds, ctx.schoolId(), yearId);
            computeAndUpsertInternal(ds, actorUserId, studentId, ctx.schoolId(), yearId, ctx.gradeLevel(), cfg);
        }

        final String finalNote = trimmedNote;
        LocalDateTime nowUtc = LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.student_ews_snapshots
                        SET review_status = ?,
                            reviewed_by_user_id = ?,
                            reviewed_at = ?,
                            review_note = ?,
                            updated_at = ?
                        WHERE student_id = ? AND school_year_id = ?
                        """)) {
                    ps.setString(1, normStatus);
                    ps.setLong(2, actorUserId);
                    ps.setObject(3, nowUtc);
                    if (finalNote == null || finalNote.isEmpty()) {
                        ps.setNull(4, Types.NVARCHAR);
                    } else {
                        ps.setString(4, finalNote);
                    }
                    ps.setObject(5, nowUtc);
                    ps.setLong(6, studentId);
                    ps.setLong(7, yearId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record EWS triage review", e);
        }
    }

    // ---- Internal ABC computation & SQL helpers ---------------------------------------------------------

    private void computeAndUpsertInternal(
            DataSource ds,
            Long actorUserId,
            long studentId,
            long schoolId,
            long schoolYearId,
            String rawGradeLevel,
            EwsThresholdConfig cfg) {
        JdbcClient jdbc = JdbcClient.create(ds);
        YearDateRange yw = loadSchoolYearDateRange(jdbc, schoolYearId);

        // A - Attendance from V007 dbo.daily_attendances
        AttendanceMetrics att = computeAttendanceMetrics(jdbc, studentId, yw);

        // B - Behavior from V014 dbo.discipline_incidents / discipline_participants / discipline_actions
        BehaviorMetrics beh = computeBehaviorMetrics(jdbc, studentId, schoolYearId);
        boolean hasIepOr504 = hasActiveIepOr504(jdbc, studentId);

        // C - Course performance & MMC pace from V009 dbo.term_marks / dbo.transcript_entries
        CourseMetrics crs = computeCourseMetrics(jdbc, studentId, schoolYearId, rawGradeLevel);

        EwsStudentInput input = new EwsStudentInput(
                att.absenceRateBps(),
                att.unexcusedStreakDays(),
                att.tardies20d(),
                beh.majorCount(),
                beh.minorCount(),
                beh.removalDaysYtd(),
                hasIepOr504,
                crs.failingCourseCount(),
                crs.currentGpa(),
                crs.priorGpa(),
                crs.mmcStatus(),
                rawGradeLevel,
                crs.earnedCredits());

        EwsEvaluation eval = counselingPack.evaluateEws(input, cfg.toSpiConfig());
        String indicatorsJson = serializeIndicators(beh.minorCount(), eval.mdrProximityWarning(), hasIepOr504, crs.earnedCredits(), eval.reasons());

        LocalDateTime nowUtc = LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);

        ActorContextConnection.ConnectionCallback<Void> upsertWork = conn -> {
                Long existingId = null;
                try (PreparedStatement find = conn.prepareStatement("""
                        SELECT id FROM dbo.student_ews_snapshots
                        WHERE student_id = ? AND school_year_id = ?
                        """)) {
                    find.setLong(1, studentId);
                    find.setLong(2, schoolYearId);
                    try (ResultSet rs = find.executeQuery()) {
                        if (rs.next()) {
                            existingId = rs.getLong(1);
                        }
                    }
                }
                if (existingId != null) {
                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.student_ews_snapshots
                            SET school_id = ?,
                                risk_tier = ?,
                                attendance_tier = ?,
                                behavior_tier = ?,
                                course_tier = ?,
                                absence_rate_bps = ?,
                                unexcused_streak_days = ?,
                                tardies_20d = ?,
                                major_incident_count = ?,
                                removal_days_ytd = ?,
                                failing_course_count = ?,
                                current_gpa = ?,
                                prior_gpa = ?,
                                mmc_status = ?,
                                indicators_json = ?,
                                computed_at = ?,
                                updated_at = ?
                            WHERE id = ?
                            """)) {
                        upd.setLong(1, schoolId);
                        upd.setString(2, eval.riskTier());
                        upd.setString(3, eval.attendanceTier());
                        upd.setString(4, eval.behaviorTier());
                        upd.setString(5, eval.courseTier());
                        upd.setInt(6, att.absenceRateBps());
                        upd.setInt(7, att.unexcusedStreakDays());
                        upd.setInt(8, att.tardies20d());
                        upd.setInt(9, beh.majorCount());
                        upd.setBigDecimal(10, beh.removalDaysYtd());
                        upd.setInt(11, crs.failingCourseCount());
                        setNullableDecimal(upd, 12, crs.currentGpa());
                        setNullableDecimal(upd, 13, crs.priorGpa());
                        setNullableString(upd, 14, crs.mmcStatus());
                        upd.setString(15, indicatorsJson);
                        upd.setObject(16, nowUtc);
                        upd.setObject(17, nowUtc);
                        upd.setLong(18, existingId);
                        upd.executeUpdate();
                    }
                } else {
                    try (PreparedStatement ins = conn.prepareStatement("""
                            INSERT INTO dbo.student_ews_snapshots (
                                student_id, school_id, school_year_id,
                                risk_tier, attendance_tier, behavior_tier, course_tier,
                                absence_rate_bps, unexcused_streak_days, tardies_20d,
                                major_incident_count, removal_days_ytd, failing_course_count,
                                current_gpa, prior_gpa, mmc_status, indicators_json,
                                review_status, computed_at, created_at, updated_at
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'unreviewed', ?, ?, ?)
                            """, Statement.RETURN_GENERATED_KEYS)) {
                        ins.setLong(1, studentId);
                        ins.setLong(2, schoolId);
                        ins.setLong(3, schoolYearId);
                        ins.setString(4, eval.riskTier());
                        ins.setString(5, eval.attendanceTier());
                        ins.setString(6, eval.behaviorTier());
                        ins.setString(7, eval.courseTier());
                        ins.setInt(8, att.absenceRateBps());
                        ins.setInt(9, att.unexcusedStreakDays());
                        ins.setInt(10, att.tardies20d());
                        ins.setInt(11, beh.majorCount());
                        ins.setBigDecimal(12, beh.removalDaysYtd());
                        ins.setInt(13, crs.failingCourseCount());
                        setNullableDecimal(ins, 14, crs.currentGpa());
                        setNullableDecimal(ins, 15, crs.priorGpa());
                        setNullableString(ins, 16, crs.mmcStatus());
                        ins.setString(17, indicatorsJson);
                        ins.setObject(18, nowUtc);
                        ins.setObject(19, nowUtc);
                        ins.setObject(20, nowUtc);
                        ins.executeUpdate();
                    }
                }
                return null;
            };
        try {
            if (actorUserId != null && actorUserId > 0) {
                new ActorContextConnection(ds).callAs(actorUserId, upsertWork);
            } else {
                try (java.sql.Connection conn = ds.getConnection()) {
                    upsertWork.doInConnection(conn);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to upsert EWS snapshot for student " + studentId, e);
        }
    }

    private record YearDateRange(LocalDate startsOn, LocalDate endsOn) {}
    private record AttendanceMetrics(int absenceRateBps, int unexcusedStreakDays, int tardies20d) {}
    private record BehaviorMetrics(int majorCount, int minorCount, BigDecimal removalDaysYtd) {}
    private record CourseMetrics(int failingCourseCount, BigDecimal currentGpa, BigDecimal priorGpa, String mmcStatus, BigDecimal earnedCredits) {}
    private record StudentEnrollContext(long studentId, String sisId, String displayName, String gradeLevel, long schoolId, String schoolName) {}

    private static AttendanceMetrics computeAttendanceMetrics(JdbcClient jdbc, long studentId, YearDateRange yw) {
        List<String> statuses = jdbc.sql("""
                        SELECT daily_status
                        FROM dbo.daily_attendances
                        WHERE student_id = ?
                          AND attendance_date >= ?
                          AND attendance_date <= ?
                          AND daily_status <> N'not_in_session'
                        ORDER BY attendance_date DESC
                        """)
                .params(studentId, yw.startsOn(), yw.endsOn())
                .query(String.class)
                .list();

        int scheduledDays = statuses.size();
        int absentDays = 0;
        for (String st : statuses) {
            if ("absent_excused".equals(st) || "absent_unexcused".equals(st)) {
                absentDays++;
            }
        }
        int bps = 0;
        if (scheduledDays > 0 && absentDays > 0) {
            bps = BigDecimal.valueOf(absentDays)
                    .multiply(BigDecimal.valueOf(10000))
                    .divide(BigDecimal.valueOf(scheduledDays), 0, RoundingMode.HALF_UP)
                    .intValue();
            bps = Math.min(10000, Math.max(0, bps));
        }

        // Max consecutive absent_unexcused streak in the last 15 instructional days.
        int limit15 = Math.min(15, statuses.size());
        int maxStreak = 0;
        int currentStreak = 0;
        for (int i = 0; i < limit15; i++) {
            if ("absent_unexcused".equals(statuses.get(i))) {
                currentStreak++;
                if (currentStreak > maxStreak) {
                    maxStreak = currentStreak;
                }
            } else {
                currentStreak = 0;
            }
        }

        // Count tardies in the last 20 instructional days.
        int limit20 = Math.min(20, statuses.size());
        int tardies = 0;
        for (int i = 0; i < limit20; i++) {
            if ("tardy".equals(statuses.get(i))) {
                tardies++;
            }
        }
        return new AttendanceMetrics(bps, maxStreak, tardies);
    }

    private static BehaviorMetrics computeBehaviorMetrics(JdbcClient jdbc, long studentId, long schoolYearId) {
        record IncCounts(int majorCount, int minorCount) {}
        IncCounts inc = jdbc.sql("""
                        SELECT
                            SUM(CASE WHEN di.severity IN (N'major', N'safety_critical') THEN 1 ELSE 0 END) AS major_cnt,
                            SUM(CASE WHEN di.severity = N'minor' THEN 1 ELSE 0 END) AS minor_cnt
                        FROM dbo.discipline_participants AS dp
                        JOIN dbo.discipline_incidents AS di ON di.id = dp.incident_id
                        WHERE dp.student_id = ?
                          AND dp.role = N'offender'
                          AND di.school_year_id = ?
                        """)
                .params(studentId, schoolYearId)
                .query((rs, n) -> {
                    int maj = rs.getInt("major_cnt");
                    boolean majNull = rs.wasNull();
                    int min = rs.getInt("minor_cnt");
                    boolean minNull = rs.wasNull();
                    return new IncCounts(majNull ? 0 : maj, minNull ? 0 : min);
                })
                .single();

        BigDecimal removalDays = jdbc.sql("""
                        SELECT COALESCE(SUM(da.removal_days), CAST(0.00 AS DECIMAL(5,2)))
                        FROM dbo.discipline_actions AS da
                        JOIN dbo.discipline_incidents AS di ON di.id = da.incident_id
                        WHERE da.student_id = ?
                          AND di.school_year_id = ?
                        """)
                .params(studentId, schoolYearId)
                .query(BigDecimal.class)
                .optional()
                .orElse(ZERO);

        return new BehaviorMetrics(
                inc.majorCount(),
                inc.minorCount(),
                removalDays == null ? ZERO : removalDays.setScale(2, RoundingMode.HALF_UP));
    }

    private static CourseMetrics computeCourseMetrics(
            JdbcClient jdbc, long studentId, long schoolYearId, String rawGradeLevel) {
        // Current failing marks (latest grading period mark per section in this school year).
        record LatestMark(long sectionId, BigDecimal percentage, String letterGrade) {}
        List<LatestMark> latestMarks = jdbc.sql("""
                        SELECT sec_ids.section_id, lm.percentage, lm.letter_grade
                        FROM (
                            SELECT DISTINCT section_id
                            FROM dbo.term_marks
                            WHERE student_id = ? AND school_year_id = ?
                        ) AS sec_ids
                        OUTER APPLY (
                            SELECT TOP (1) tm.percentage, tm.letter_grade
                            FROM dbo.term_marks AS tm
                            JOIN dbo.grading_periods AS gp ON gp.id = tm.grading_period_id
                            WHERE tm.student_id = ?
                              AND tm.school_year_id = ?
                              AND tm.section_id = sec_ids.section_id
                            ORDER BY gp.ends_on DESC, tm.id DESC
                        ) AS lm
                        """)
                .params(studentId, schoolYearId, studentId, schoolYearId)
                .query((rs, n) -> new LatestMark(
                        rs.getLong("section_id"),
                        rs.getBigDecimal("percentage"),
                        rs.getString("letter_grade")))
                .list();

        int failingCount = 0;
        for (LatestMark m : latestMarks) {
            if (isFailingMark(m.percentage(), m.letterGrade())) {
                failingCount++;
            }
        }

        // Unweighted GPA per grading period (most recent vs prior grading period) for GPA drop detection.
        List<BigDecimal> periodGpas = jdbc.sql("""
                        SELECT CAST(AVG(CAST(tm.gpa_points AS DECIMAL(9,4))) AS DECIMAL(6,3)) AS avg_gpa
                        FROM dbo.term_marks AS tm
                        JOIN dbo.grading_periods AS gp ON gp.id = tm.grading_period_id
                        WHERE tm.student_id = ?
                          AND tm.gpa_points IS NOT NULL
                        GROUP BY gp.id, gp.ends_on
                        ORDER BY gp.ends_on DESC, gp.id DESC
                        """)
                .param(studentId)
                .query(BigDecimal.class)
                .list();

        BigDecimal currentGpa = periodGpas.isEmpty() ? null : periodGpas.get(0).setScale(3, RoundingMode.HALF_UP);
        BigDecimal priorGpa = periodGpas.size() >= 2 ? periodGpas.get(1).setScale(3, RoundingMode.HALF_UP) : null;

        // MMC graduation audit for Grades 09-12.
        String normGrade = MichiganCounselingPack.normalizeGrade(rawGradeLevel);
        String mmcStatus = null;
        BigDecimal earnedCredits = null;
        if (normGrade != null && HS_GRADES.contains(normGrade)) {
            GraduationAudit audit = runMmcAudit(jdbc, studentId, normGrade);
            earnedCredits = audit.totalEarned();
            mmcStatus = audit.status();
        }
        return new CourseMetrics(failingCount, currentGpa, priorGpa, mmcStatus, earnedCredits);
    }

    private static boolean isFailingMark(BigDecimal percentage, String letterGrade) {
        if (percentage != null && percentage.compareTo(FAILING_PCT_CUTOFF) < 0) {
            return true;
        }
        if (letterGrade != null && !letterGrade.isBlank()) {
            return FAILING_LETTERS.contains(letterGrade.trim().toUpperCase(Locale.ROOT));
        }
        return false;
    }

    private static boolean hasActiveIepOr504(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.support_plans
                        WHERE student_id = ?
                          AND status = N'active'
                          AND plan_type IN (N'iep', N'plan_504')
                        """)
                .param(studentId)
                .query(Integer.class)
                .optional()
                .orElse(0) > 0;
    }

    private static GraduationAudit runMmcAudit(JdbcClient jdbc, long studentId, String gradeLevel) {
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
                            att == null ? ZERO : att,
                            earn == null ? ZERO : earn,
                            true,
                            att == null ? ZERO : att,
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

    private static BigDecimal queryEarnedCredits(JdbcClient jdbc, long studentId) {
        BigDecimal sum = jdbc.sql("""
                        SELECT COALESCE(SUM(credits_earned), CAST(0.00 AS DECIMAL(9,2)))
                        FROM dbo.transcript_entries
                        WHERE student_id = ? AND status = N'posted' AND retake_excluded = 0
                        """)
                .param(studentId)
                .query(BigDecimal.class)
                .optional()
                .orElse(ZERO);
        return sum == null ? ZERO : sum.setScale(2, RoundingMode.HALF_UP);
    }

    private static List<EwsAttendanceAbsenceItem> queryRecentAbsences(JdbcClient jdbc, long studentId, YearDateRange yw) {
        return jdbc.sql("""
                        SELECT TOP (15) attendance_date, daily_status, attendance_ratio
                        FROM dbo.daily_attendances
                        WHERE student_id = ?
                          AND attendance_date >= ?
                          AND attendance_date <= ?
                          AND daily_status IN (N'absent_unexcused', N'absent_excused', N'tardy')
                        ORDER BY attendance_date DESC
                        """)
                .params(studentId, yw.startsOn(), yw.endsOn())
                .query((rs, n) -> new EwsAttendanceAbsenceItem(
                        rs.getDate("attendance_date").toLocalDate(),
                        rs.getString("daily_status"),
                        rs.getBigDecimal("attendance_ratio")))
                .list();
    }

    private static List<EwsBehaviorIncidentItem> queryBehaviorIncidents(JdbcClient jdbc, long studentId, long schoolYearId) {
        return jdbc.sql("""
                        SELECT di.id AS incident_id, di.incident_number, di.occurred_on,
                               di.behavior_code, di.severity,
                               act.action_type, COALESCE(act.removal_days, CAST(0.00 AS DECIMAL(5,2))) AS removal_days
                        FROM dbo.discipline_participants AS dp
                        JOIN dbo.discipline_incidents AS di ON di.id = dp.incident_id
                        OUTER APPLY (
                            SELECT TOP (1) da.action_type, da.removal_days
                            FROM dbo.discipline_actions AS da
                            WHERE da.incident_id = di.id AND da.student_id = dp.student_id
                            ORDER BY da.removal_days DESC, da.id DESC
                        ) AS act
                        WHERE dp.student_id = ?
                          AND dp.role = N'offender'
                          AND di.school_year_id = ?
                        ORDER BY di.occurred_on DESC, di.id DESC
                        """)
                .params(studentId, schoolYearId)
                .query((rs, n) -> new EwsBehaviorIncidentItem(
                        rs.getLong("incident_id"),
                        rs.getString("incident_number"),
                        rs.getDate("occurred_on").toLocalDate(),
                        rs.getString("behavior_code"),
                        rs.getString("severity"),
                        rs.getString("action_type"),
                        rs.getBigDecimal("removal_days")))
                .list();
    }

    private static List<EwsFailingCourseItem> queryFailingCourses(JdbcClient jdbc, long studentId, long schoolYearId) {
        List<EwsFailingCourseItem> rows = jdbc.sql("""
                        SELECT sec.id AS section_id, c.course_code, c.title AS course_title,
                               COALESCE(tch.teacher_name, N'Unassigned') COLLATE DATABASE_DEFAULT AS teacher_name,
                               lm.percentage, lm.letter_grade
                        FROM (
                            SELECT DISTINCT section_id
                            FROM dbo.term_marks
                            WHERE student_id = ? AND school_year_id = ?
                        ) AS sec_ids
                        JOIN dbo.sections AS sec ON sec.id = sec_ids.section_id
                        JOIN dbo.courses AS c ON c.id = sec.course_id
                        OUTER APPLY (
                            SELECT TOP (1) tm.percentage, tm.letter_grade
                            FROM dbo.term_marks AS tm
                            JOIN dbo.grading_periods AS gp ON gp.id = tm.grading_period_id
                            WHERE tm.student_id = ?
                              AND tm.school_year_id = ?
                              AND tm.section_id = sec.id
                            ORDER BY gp.ends_on DESC, tm.id DESC
                        ) AS lm
                        OUTER APPLY (
                            SELECT TOP (1) u.display_name AS teacher_name
                            FROM dbo.section_teachers AS st
                            JOIN dbo.users AS u ON u.id = st.user_id
                            WHERE st.section_id = sec.id AND st.active = 1
                            ORDER BY CASE WHEN st.teacher_role = N'primary' THEN 0 ELSE 1 END, st.id ASC
                        ) AS tch
                        ORDER BY c.course_code
                        """)
                .params(studentId, schoolYearId, studentId, schoolYearId)
                .query((rs, n) -> new EwsFailingCourseItem(
                        rs.getLong("section_id"),
                        rs.getString("course_code"),
                        rs.getString("course_title"),
                        rs.getString("teacher_name"),
                        rs.getBigDecimal("percentage"),
                        rs.getString("letter_grade")))
                .list();
        return rows.stream().filter(r -> isFailingMark(r.percentage(), r.letterGrade())).toList();
    }

    private static EwsStudentRiskRow loadSnapshotRow(JdbcClient jdbc, long studentId, long schoolYearId) {
        return jdbc.sql("""
                        SELECT ew.student_id, st.sis_id, st.first_name, st.last_name,
                               COALESCE(e.grade_level, st.grade_level) COLLATE DATABASE_DEFAULT AS grade_level,
                               ew.school_id, sc.name AS school_name, ew.school_year_id,
                               ew.risk_tier, ew.attendance_tier, ew.behavior_tier, ew.course_tier,
                               ew.absence_rate_bps, ew.unexcused_streak_days, ew.tardies_20d,
                               ew.major_incident_count, ew.removal_days_ytd, ew.failing_course_count,
                               ew.current_gpa, ew.prior_gpa, ew.mmc_status, ew.indicators_json,
                               ew.review_status, rev.display_name AS reviewed_by_name,
                               ew.reviewed_at, ew.review_note, ew.computed_at
                        FROM dbo.student_ews_snapshots AS ew
                        JOIN dbo.students AS st ON st.id = ew.student_id
                        JOIN dbo.schools AS sc ON sc.id = ew.school_id
                        LEFT JOIN dbo.enrollments AS e
                          ON e.student_id = ew.student_id
                         AND e.school_year_id = ew.school_year_id
                         AND e.is_primary = 1
                         AND e.end_date IS NULL
                        LEFT JOIN dbo.users AS rev ON rev.id = ew.reviewed_by_user_id
                        WHERE ew.student_id = ? AND ew.school_year_id = ?
                        """)
                .params(studentId, schoolYearId)
                .query((rs, n) -> mapRiskRow(rs))
                .optional()
                .orElse(null);
    }

    private static EwsStudentRiskRow mapRiskRow(ResultSet rs) throws SQLException {
        String indicatorsJson = rs.getString("indicators_json");
        int minorCount = 0;
        boolean mdrWarning = false;
        List<String> reasons = new ArrayList<>();
        if (indicatorsJson != null && !indicatorsJson.isBlank()) {
            try {
                JsonNode root = JSON.readTree(indicatorsJson);
                minorCount = root.path("minorIncidentCount").asInt(0);
                mdrWarning = root.path("mdrProximityWarning").asBoolean(false);
                JsonNode rNode = root.path("reasons");
                if (rNode.isArray()) {
                    for (JsonNode item : rNode) {
                        String text = item.asString();
                        if (text != null && !text.isBlank()) {
                            reasons.add(text);
                        }
                    }
                }
            } catch (Exception ignored) {
                // Keep defaults when JSON has no extra keys.
            }
        }
        String first = rs.getString("first_name");
        String last = rs.getString("last_name");
        String displayName = (last == null ? "" : last) + ", " + (first == null ? "" : first);
        Timestamp reviewedTs = rs.getTimestamp("reviewed_at");
        Timestamp computedTs = rs.getTimestamp("computed_at");

        return new EwsStudentRiskRow(
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                displayName,
                rs.getString("grade_level"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("school_year_id"),
                rs.getString("risk_tier"),
                rs.getString("attendance_tier"),
                rs.getString("behavior_tier"),
                rs.getString("course_tier"),
                rs.getInt("absence_rate_bps"),
                rs.getInt("unexcused_streak_days"),
                rs.getInt("tardies_20d"),
                rs.getInt("major_incident_count"),
                minorCount,
                rs.getBigDecimal("removal_days_ytd"),
                mdrWarning,
                rs.getInt("failing_course_count"),
                rs.getBigDecimal("current_gpa"),
                rs.getBigDecimal("prior_gpa"),
                rs.getString("mmc_status"),
                rs.getString("review_status"),
                rs.getString("reviewed_by_name"),
                reviewedTs == null ? null : reviewedTs.toInstant(),
                rs.getString("review_note"),
                computedTs == null ? null : computedTs.toInstant(),
                reasons);
    }

    private static EwsThresholdConfig queryThresholdRow(JdbcClient jdbc, Long schoolId, long schoolYearId) {
        String sql = schoolId == null
                ? """
                  SELECT id, school_id, school_year_id, chronic_absence_high_bps, chronic_absence_mod_bps,
                         unexcused_streak_days, tardy_count_20d, behavior_major_high, behavior_removal_days_high,
                         failing_courses_high, failing_courses_mod, gpa_drop_threshold, updated_at
                  FROM dbo.counseling_ews_thresholds
                  WHERE school_id IS NULL AND school_year_id = ?
                  """
                : """
                  SELECT id, school_id, school_year_id, chronic_absence_high_bps, chronic_absence_mod_bps,
                         unexcused_streak_days, tardy_count_20d, behavior_major_high, behavior_removal_days_high,
                         failing_courses_high, failing_courses_mod, gpa_drop_threshold, updated_at
                  FROM dbo.counseling_ews_thresholds
                  WHERE school_id = ? AND school_year_id = ?
                  """;
        var spec = jdbc.sql(sql);
        spec = schoolId == null ? spec.param(schoolYearId) : spec.params(schoolId, schoolYearId);
        return spec.query((rs, n) -> {
            long sid = rs.getLong("school_id");
            boolean sidNull = rs.wasNull();
            Timestamp upd = rs.getTimestamp("updated_at");
            return new EwsThresholdConfig(
                    rs.getLong("id"),
                    sidNull ? null : sid,
                    rs.getLong("school_year_id"),
                    rs.getInt("chronic_absence_high_bps"),
                    rs.getInt("chronic_absence_mod_bps"),
                    rs.getInt("unexcused_streak_days"),
                    rs.getInt("tardy_count_20d"),
                    rs.getInt("behavior_major_high"),
                    rs.getBigDecimal("behavior_removal_days_high"),
                    rs.getInt("failing_courses_high"),
                    rs.getInt("failing_courses_mod"),
                    rs.getBigDecimal("gpa_drop_threshold"),
                    upd == null ? null : upd.toInstant());
        }).optional().orElse(null);
    }

    private static Long findThresholdId(java.sql.Connection conn, Long schoolId, long schoolYearId) throws SQLException {
        String sql = schoolId == null
                ? "SELECT id FROM dbo.counseling_ews_thresholds WHERE school_id IS NULL AND school_year_id = ?"
                : "SELECT id FROM dbo.counseling_ews_thresholds WHERE school_id = ? AND school_year_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            if (schoolId == null) {
                ps.setLong(1, schoolYearId);
            } else {
                ps.setLong(1, schoolId);
                ps.setLong(2, schoolYearId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private static YearDateRange loadSchoolYearDateRange(JdbcClient jdbc, long schoolYearId) {
        return jdbc.sql("SELECT starts_on, ends_on FROM dbo.school_years WHERE id = ?")
                .param(schoolYearId)
                .query((rs, n) -> new YearDateRange(
                        rs.getDate("starts_on").toLocalDate(),
                        rs.getDate("ends_on").toLocalDate()))
                .optional()
                .orElseGet(() -> new YearDateRange(LocalDate.now().minusMonths(9), LocalDate.now().plusMonths(3)));
    }

    private StudentEnrollContext requireStudentContext(DataSource ds, long studentId, long schoolYearId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT s.id, s.sis_id, s.first_name, s.last_name,
                               COALESCE(e.grade_level, s.grade_level) COLLATE DATABASE_DEFAULT AS grade_level,
                               COALESCE(e.school_id, s.school_id) AS school_id,
                               sc.name AS school_name
                        FROM dbo.students AS s
                        LEFT JOIN dbo.enrollments AS e
                          ON e.student_id = s.id
                         AND e.school_year_id = ?
                         AND e.is_primary = 1
                         AND e.end_date IS NULL
                        JOIN dbo.schools AS sc ON sc.id = COALESCE(e.school_id, s.school_id)
                        WHERE s.id = ?
                        """)
                .params(schoolYearId, studentId)
                .query((rs, n) -> new StudentEnrollContext(
                        rs.getLong("id"),
                        rs.getString("sis_id"),
                        rs.getString("last_name") + ", " + rs.getString("first_name"),
                        rs.getString("grade_level"),
                        rs.getLong("school_id"),
                        rs.getString("school_name")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));
    }

    private long resolveSchoolYearId(DataSource ds, Long schoolYearId) {
        return schoolYearId != null && schoolYearId > 0 ? schoolYearId : caseloads.currentSchoolYearId(ds);
    }

    private static void validateThresholds(SaveEwsThresholdsRequest req) {
        if (req.chronicAbsenceHighBps() < 100 || req.chronicAbsenceHighBps() > 10000) {
            throw new IllegalArgumentException("High chronic absence threshold must be between 1.0% and 100.0%.");
        }
        if (req.chronicAbsenceModBps() < 50 || req.chronicAbsenceModBps() > req.chronicAbsenceHighBps()) {
            throw new IllegalArgumentException("Moderate chronic absence threshold must be between 0.5% and the high threshold.");
        }
        if (req.unexcusedStreakDays() < 1 || req.unexcusedStreakDays() > 60) {
            throw new IllegalArgumentException("Unexcused streak days must be between 1 and 60.");
        }
        if (req.tardyCount20d() < 1 || req.tardyCount20d() > 60) {
            throw new IllegalArgumentException("20-day tardy threshold must be between 1 and 60.");
        }
        if (req.behaviorMajorHigh() < 1 || req.behaviorMajorHigh() > 50) {
            throw new IllegalArgumentException("Major incident high threshold must be between 1 and 50.");
        }
        if (req.behaviorRemovalDaysHigh() == null || req.behaviorRemovalDaysHigh().compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("Removal days high threshold must be non-negative.");
        }
        if (req.failingCoursesHigh() < 1 || req.failingCoursesHigh() > 20) {
            throw new IllegalArgumentException("Failing courses high threshold must be between 1 and 20.");
        }
        if (req.failingCoursesMod() < 1 || req.failingCoursesMod() > req.failingCoursesHigh()) {
            throw new IllegalArgumentException("Failing courses moderate threshold must be between 1 and the high threshold.");
        }
        if (req.gpaDropThreshold() == null || req.gpaDropThreshold().compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("GPA drop threshold must be non-negative.");
        }
    }

    private static String serializeIndicators(
            int minorCount, boolean mdrWarning, boolean hasIepOr504, BigDecimal earnedCredits, List<String> reasons) {
        ObjectNode node = JSON.createObjectNode();
        node.put("minorIncidentCount", minorCount);
        node.put("mdrProximityWarning", mdrWarning);
        node.put("hasActiveIepOr504", hasIepOr504);
        if (earnedCredits != null) {
            node.put("earnedCredits", earnedCredits.setScale(2, RoundingMode.HALF_UP).toPlainString());
        }
        ArrayNode arr = node.putArray("reasons");
        for (String r : reasons) {
            arr.add(r);
        }
        return JSON.writeValueAsString(node);
    }

    private static boolean matchesDriver(EwsStudentRiskRow r, String driver) {
        if (driver.isEmpty() || "all".equals(driver)) {
            return true;
        }
        return switch (driver) {
            case "attendance" -> !"on_track".equals(r.attendanceTier());
            case "behavior" -> !"on_track".equals(r.behaviorTier()) || r.mdrProximityWarning();
            case "course" -> !"on_track".equals(r.courseTier());
            default -> true;
        };
    }

    private static int riskSortRank(String tier) {
        return switch (tier == null ? "" : tier) {
            case "high_risk" -> 3;
            case "moderate" -> 2;
            case "watch" -> 1;
            default -> 0;
        };
    }

    private static String normalizeFilter(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }

    private static void setNullableDecimal(PreparedStatement ps, int index, BigDecimal val) throws SQLException {
        if (val == null) {
            ps.setNull(index, Types.DECIMAL);
        } else {
            ps.setBigDecimal(index, val);
        }
    }

    private static void setNullableString(PreparedStatement ps, int index, String val) throws SQLException {
        if (val == null || val.isBlank()) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, val);
        }
    }
}
