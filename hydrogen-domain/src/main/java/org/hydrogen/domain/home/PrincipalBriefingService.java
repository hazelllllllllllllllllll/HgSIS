package org.hydrogen.domain.home;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.home.BriefingModels.BriefingAccessDeniedException;
import org.hydrogen.domain.home.BriefingModels.BriefingSnapshotSummary;
import org.hydrogen.domain.home.BriefingModels.ChronicMoverItem;
import org.hydrogen.domain.home.BriefingModels.LunchSummary;
import org.hydrogen.domain.home.BriefingModels.NudgeResult;
import org.hydrogen.domain.home.BriefingModels.PrincipalBriefing;
import org.hydrogen.domain.home.BriefingModels.SchoolOption;
import org.hydrogen.domain.home.BriefingModels.SnapshotResult;
import org.hydrogen.domain.home.BriefingModels.SpikeMetric;
import org.hydrogen.domain.home.BriefingModels.UncoveredSubItem;
import org.hydrogen.domain.home.BriefingModels.UnsubmittedSectionItem;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * School-scoped 8:30 AM Principal Morning Briefing command service ({@code V088}, Track 10A / T2-04).
 *
 * <p>Enforces:
 * <ul>
 *   <li>Strict school-level scoping via {@link HomeReachService} and {@code home.briefing_view} /
 *       {@code home.briefing_nudge};</li>
 *   <li>Aggregate-only building clinic and behavior spike counts (NEVER reads {@code dbo.health_clinical_notes}
 *       or clinical text);</li>
 *   <li>Operational-only lunch count summaries (NEVER reads confidential meal eligibility tables);</li>
 *   <li>15-minute cooldown per {@code (school_id, section_id, attendance_date)} on roll-call nudges,
 *       serialized with {@link AppLockService};</li>
 *   <li>Idempotent daily snapshot upserts into {@code dbo.principal_briefing_snapshots} under
 *       {@link ActorContextConnection}.</li>
 * </ul>
 */
@Component
public class PrincipalBriefingService {

    public static final String PERM_BRIEFING_VIEW = "home.briefing_view";
    public static final String PERM_BRIEFING_NUDGE = "home.briefing_nudge";
    public static final int NUDGE_COOLDOWN_MINUTES = 15;
    private static final long NUDGE_COOLDOWN_SECONDS = NUDGE_COOLDOWN_MINUTES * 60L;
    private static final int LOCK_TIMEOUT_SECONDS = 10;
    private static final int SPIKE_LOOKBACK_DAYS = 14;
    private static final BigDecimal ZERO_2 = new BigDecimal("0.00");
    private static final BigDecimal HALF_DAY = new BigDecimal("0.50");
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final BigDecimal SPIKE_MULTIPLIER = new BigDecimal("1.50");
    private static final BigDecimal SPIKE_MIN_DELTA = new BigDecimal("2.00");
    private static final LocalTime DEFAULT_LUNCH_CUTOFF = LocalTime.of(9, 15);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HomeReachService reaches;
    private final AppLockService locks;
    private final Clock clock;

    @Autowired
    public PrincipalBriefingService(
            HomeReachService reaches,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        this(reaches, new AppLockService(), Clock.system(ZoneId.of(timeZone)));
    }

    public PrincipalBriefingService(HomeReachService reaches, Clock clock) {
        this(reaches, new AppLockService(), clock);
    }

    public PrincipalBriefingService(HomeReachService reaches, AppLockService locks, Clock clock) {
        this.reaches = Objects.requireNonNull(reaches, "reaches");
        this.locks = Objects.requireNonNull(locks, "locks");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Today in the district's configured time zone. */
    public LocalDate today() {
        return LocalDate.now(clock);
    }

    /**
     * Loads the live school-scoped Principal Morning Briefing for {@code schoolId} (or the actor's first
     * permitted active school when {@code schoolId} is null) on {@code date} (defaulting to today).
     */
    public PrincipalBriefing loadBriefing(DataSource ds, long actorUserId, Long schoolId, LocalDate date) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            throw new BriefingAccessDeniedException("Signed-in user is required to view the Principal Morning Briefing.");
        }
        HomeReach reach = reaches.reachOf(ds, actorUserId);
        PermissionScope viewScope = reach.permissionScope(PERM_BRIEFING_VIEW);
        if (viewScope.isEmpty()) {
            throw new BriefingAccessDeniedException("You do not have permission to view the Principal Morning Briefing.");
        }
        if (schoolId != null && !viewScope.covers(schoolId)) {
            throw new BriefingAccessDeniedException("School " + schoolId + " is outside your briefing scope.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        List<SchoolOption> availableSchools = loadAvailableSchools(jdbc, viewScope);
        if (availableSchools.isEmpty()) {
            throw new BriefingAccessDeniedException("No active schools are within your briefing scope.");
        }

        SchoolOption selectedSchool;
        if (schoolId != null) {
            selectedSchool = availableSchools.stream()
                    .filter(s -> s.schoolId() == schoolId)
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Active school not found: " + schoolId));
        } else {
            selectedSchool = availableSchools.getFirst();
        }

        LocalDate targetDate = date != null ? date : LocalDate.now(clock);
        Instant now = clock.instant();
        LocalDate localToday = LocalDate.now(clock);
        LocalTime localNow = LocalTime.now(clock);

        SchoolYearSpan schoolYear = resolveSchoolYear(jdbc, targetDate);

        AttendanceRollupData attendanceData = loadAttendanceRollup(
                jdbc, selectedSchool, schoolYear.id(), targetDate, localToday, localNow, now);
        List<UncoveredSubItem> uncoveredSubs = loadUncoveredSubstitutes(jdbc, selectedSchool.schoolId(), targetDate);
        List<ChronicMoverItem> chronicMovers = loadOvernightChronicMovers(
                jdbc, reach, selectedSchool.schoolId(), schoolYear, targetDate);
        int baselineDays = countInstructionalDaysInLookback(
                jdbc, selectedSchool.schoolId(), schoolYear.id(), targetDate, SPIKE_LOOKBACK_DAYS);
        SpikeMetric clinicSpikes = loadClinicSpikes(jdbc, selectedSchool.schoolId(), targetDate, baselineDays);
        SpikeMetric behaviorSpikes = loadBehaviorSpikes(jdbc, selectedSchool.schoolId(), targetDate, baselineDays);
        LunchSummary lunchSummary = loadLunchSummary(
                jdbc, selectedSchool, schoolYear.id(), targetDate, localToday, localNow);
        BriefingSnapshotSummary latestSnapshot = loadLatestSnapshot(jdbc, selectedSchool.schoolId(), targetDate)
                .orElse(null);

        boolean canNudge = reach.hasPermissionAt(PERM_BRIEFING_NUDGE, selectedSchool.schoolId());

        return new PrincipalBriefing(
                selectedSchool,
                availableSchools,
                targetDate,
                now,
                canNudge,
                true,
                attendanceData.expectedSections(),
                attendanceData.submittedSections(),
                attendanceData.unsubmitted(),
                uncoveredSubs,
                chronicMovers,
                clinicSpikes,
                behaviorSpikes,
                lunchSummary,
                latestSnapshot);
    }

    /**
     * Logs a 1-click roll-call submission reminder in {@code dbo.briefing_rollcall_nudges}, enforcing
     * {@code home.briefing_nudge}, school scope, section membership, and a 15-minute cooldown per
     * {@code (school_id, section_id, attendance_date)}.
     */
    public NudgeResult nudgeUnsubmittedSection(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long sectionId,
            LocalDate date,
            String channel) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            throw new BriefingAccessDeniedException("Signed-in user is required to send roll-call nudges.");
        }
        if (schoolId <= 0 || sectionId <= 0) {
            throw new IllegalArgumentException("Valid schoolId and sectionId are required.");
        }
        HomeReach reach = reaches.reachOf(ds, actorUserId);
        if (!reach.hasPermissionAt(PERM_BRIEFING_NUDGE, schoolId)) {
            throw new BriefingAccessDeniedException(
                    "You do not have permission to nudge unsubmitted roll-calls at school " + schoolId + ".");
        }

        String normalizedChannel = normalizeChannel(channel);
        LocalDate targetDate = date != null ? date : LocalDate.now(clock);
        Instant now = clock.instant();
        Timestamp nowTs = toUtcTimestamp(now);

        // Verify section belongs to target school (offering or host) and is active.
        JdbcClient outer = JdbcClient.create(ds);
        record SectionSchoolRow(long offeringSchoolId, Long hostSchoolId, boolean active) {}
        SectionSchoolRow secRow = outer.sql("""
                        SELECT school_id, host_school_id, active
                        FROM dbo.sections
                        WHERE id = ?
                        """)
                .param(sectionId)
                .query((rs, n) -> {
                    long host = rs.getLong("host_school_id");
                    Long hostId = rs.wasNull() ? null : host;
                    return new SectionSchoolRow(rs.getLong("school_id"), hostId, rs.getBoolean("active"));
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Section not found: " + sectionId));

        if (!secRow.active()) {
            throw new IllegalArgumentException("Section is inactive: " + sectionId);
        }
        boolean belongsToSchool = secRow.offeringSchoolId() == schoolId
                || (secRow.hostSchoolId() != null && secRow.hostSchoolId() == schoolId);
        if (!belongsToSchool) {
            throw new BriefingAccessDeniedException("Section " + sectionId + " does not belong to school " + schoolId + ".");
        }

        String lockKey = "briefing:nudge:" + schoolId + ":" + sectionId + ":" + targetDate;
        return locks.withTransactionLock(ds, lockKey, LOCK_TIMEOUT_SECONDS, jdbc -> {
            Integer submitted = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.attendance_submissions
                            WHERE section_id = ?
                              AND attendance_date = ?
                            """)
                    .params(sectionId, Date.valueOf(targetDate))
                    .query(Integer.class)
                    .single();
            if (submitted != null && submitted > 0) {
                return new NudgeResult(
                        false, false, null, schoolId, sectionId, targetDate, null, normalizedChannel,
                        null, 0L, "Attendance has already been submitted for this section.");
            }

            Optional<Instant> lastNudgeOpt = jdbc.sql("""
                            SELECT TOP (1) nudged_at
                            FROM dbo.briefing_rollcall_nudges
                            WHERE school_id = ?
                              AND section_id = ?
                              AND attendance_date = ?
                            ORDER BY nudged_at DESC, id DESC
                            """)
                    .params(schoolId, sectionId, Date.valueOf(targetDate))
                    .query((rs, n) -> fromUtcTimestamp(rs.getTimestamp("nudged_at")))
                    .optional();

            if (lastNudgeOpt.isPresent()) {
                Instant lastNudgedAt = lastNudgeOpt.get();
                long elapsed = Duration.between(lastNudgedAt, now).getSeconds();
                if (elapsed < NUDGE_COOLDOWN_SECONDS) {
                    long remaining = NUDGE_COOLDOWN_SECONDS - Math.max(0L, elapsed);
                    return new NudgeResult(
                            false, true, null, schoolId, sectionId, targetDate, null, normalizedChannel,
                            lastNudgedAt, remaining,
                            "A reminder was already sent for this section within the last 15 minutes.");
                }
            }

            Long targetUserId = jdbc.sql("""
                            SELECT TOP (1) st.user_id
                            FROM dbo.section_teachers st
                            JOIN dbo.users u ON u.id = st.user_id AND u.status COLLATE DATABASE_DEFAULT = N'active'
                            WHERE st.section_id = ?
                              AND st.active = 1
                              AND (st.starts_on IS NULL OR st.starts_on <= ?)
                              AND (st.ends_on IS NULL OR st.ends_on >= ?)
                            ORDER BY CASE WHEN st.teacher_role COLLATE DATABASE_DEFAULT = N'primary' THEN 0 ELSE 1 END,
                                     st.id ASC
                            """)
                    .params(sectionId, Date.valueOf(targetDate), Date.valueOf(targetDate))
                    .query(Long.class)
                    .optional()
                    .orElse(null);

            long nudgeId;
            try {
                nudgeId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.briefing_rollcall_nudges (
                                school_id, section_id, attendance_date, target_user_id,
                                nudged_by_user_id, channel, nudged_at
                            ) VALUES (?, ?, ?, ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                            """)) {
                        ps.setLong(1, schoolId);
                        ps.setLong(2, sectionId);
                        ps.setDate(3, Date.valueOf(targetDate));
                        if (targetUserId != null) {
                            ps.setLong(4, targetUserId);
                        } else {
                            ps.setNull(4, Types.BIGINT);
                        }
                        ps.setLong(5, actorUserId);
                        ps.setString(6, normalizedChannel);
                        ps.setTimestamp(7, nowTs);
                        boolean hasResult = ps.execute();
                        while (!hasResult && ps.getUpdateCount() != -1) {
                            hasResult = ps.getMoreResults();
                        }
                        if (!hasResult) {
                            throw new SQLException("Failed to read inserted nudge id.");
                        }
                        try (ResultSet rs = ps.getResultSet()) {
                            rs.next();
                            return rs.getLong(1);
                        }
                    }
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to record roll-call nudge.", e);
            }

            return new NudgeResult(
                    true, false, nudgeId, schoolId, sectionId, targetDate, targetUserId, normalizedChannel,
                    now, NUDGE_COOLDOWN_SECONDS, "Roll-call reminder sent.");
        });
    }

    /**
     * Idempotently captures or refreshes the daily Principal Morning Briefing snapshot in
     * {@code dbo.principal_briefing_snapshots} for {@code (schoolId, date)}.
     */
    public SnapshotResult captureSnapshot(DataSource ds, long actorUserId, long schoolId, LocalDate date) {
        Objects.requireNonNull(ds, "ds");
        if (schoolId <= 0) {
            throw new IllegalArgumentException("Valid schoolId is required.");
        }
        PrincipalBriefing briefing = loadBriefing(ds, actorUserId, schoolId, date);
        LocalDate targetDate = briefing.briefingDate();
        Instant now = clock.instant();
        Timestamp nowTs = toUtcTimestamp(now);

        // Strictly aggregate-only JSON snapshot payload (zero student PII, zero clinical note text, zero USDA eligibility).
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("schoolId", briefing.school().schoolId());
        payload.put("schoolName", briefing.school().schoolName());
        payload.put("briefingDate", targetDate.toString());
        payload.put("capturedAtUtc", now.toString());
        payload.put("expectedAttendanceSections", briefing.expectedAttendanceSections());
        payload.put("submittedAttendanceSections", briefing.submittedAttendanceSections());
        payload.put("unsubmittedSectionsCount", briefing.unsubmittedSections().size());
        payload.put("uncoveredSubCount", briefing.uncoveredSubs().size());
        payload.put("chronicMoversCount", briefing.chronicMovers().size());
        payload.put("clinicVisitsToday", briefing.clinicSpikes().todayCount());
        payload.put("clinicBaselineDailyAvg", briefing.clinicSpikes().baselineDailyAvg().toPlainString());
        payload.put("behaviorIncidentsToday", briefing.behaviorSpikes().todayCount());
        payload.put("behaviorBaselineDailyAvg", briefing.behaviorSpikes().baselineDailyAvg().toPlainString());
        payload.put("lunchTotalMeals", briefing.lunchSummary().totalMeals());
        payload.put("lunchHotTotal", briefing.lunchSummary().hotTotal());
        payload.put("lunchColdTotal", briefing.lunchSummary().coldTotal());
        payload.put("lunchSackTotal", briefing.lunchSummary().sackTotal());
        payload.put("lunchMilkTotal", briefing.lunchSummary().milkTotal());
        payload.put("lunchHomeTotal", briefing.lunchSummary().homeTotal());
        payload.put("lunchExcludedAbsentCount", briefing.lunchSummary().excludedAbsentCount());
        payload.put("lunchSubmittedRooms", briefing.lunchSummary().submittedRooms());
        String payloadJson = JSON.writeValueAsString(payload);

        int unsubCount = briefing.unsubmittedSections().size();
        int uncoveredSubCount = briefing.uncoveredSubs().size();
        int chronicCount = briefing.chronicMovers().size();
        int clinicToday = briefing.clinicSpikes().todayCount();
        int behaviorToday = briefing.behaviorSpikes().todayCount();
        int lunchMeals = briefing.lunchSummary().totalMeals();

        String lockKey = "briefing:snapshot:" + schoolId + ":" + targetDate;
        return locks.withTransactionLock(ds, lockKey, LOCK_TIMEOUT_SECONDS, jdbc -> {
            Optional<Long> existingId = jdbc.sql("""
                            SELECT id
                            FROM dbo.principal_briefing_snapshots
                            WHERE school_id = ?
                              AND briefing_date = ?
                            """)
                    .params(schoolId, Date.valueOf(targetDate))
                    .query(Long.class)
                    .optional();

            boolean created = existingId.isEmpty();
            long snapshotId;
            try {
                snapshotId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    if (existingId.isPresent()) {
                        long id = existingId.get();
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE dbo.principal_briefing_snapshots
                                SET captured_at = ?,
                                    captured_by_user_id = ?,
                                    unsubmitted_sections_count = ?,
                                    uncovered_sub_count = ?,
                                    chronic_movers_count = ?,
                                    clinic_visits_today = ?,
                                    behavior_incidents_today = ?,
                                    lunch_total_meals = ?,
                                    payload_json = ?
                                WHERE id = ?
                                """)) {
                            ps.setTimestamp(1, nowTs);
                            ps.setLong(2, actorUserId);
                            ps.setInt(3, unsubCount);
                            ps.setInt(4, uncoveredSubCount);
                            ps.setInt(5, chronicCount);
                            ps.setInt(6, clinicToday);
                            ps.setInt(7, behaviorToday);
                            ps.setInt(8, lunchMeals);
                            ps.setString(9, payloadJson);
                            ps.setLong(10, id);
                            ps.executeUpdate();
                        }
                        return id;
                    } else {
                        try (PreparedStatement ps = conn.prepareStatement("""
                                INSERT INTO dbo.principal_briefing_snapshots (
                                    school_id, briefing_date, captured_at, captured_by_user_id,
                                    unsubmitted_sections_count, uncovered_sub_count, chronic_movers_count,
                                    clinic_visits_today, behavior_incidents_today, lunch_total_meals, payload_json
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                                """)) {
                            ps.setLong(1, schoolId);
                            ps.setDate(2, Date.valueOf(targetDate));
                            ps.setTimestamp(3, nowTs);
                            ps.setLong(4, actorUserId);
                            ps.setInt(5, unsubCount);
                            ps.setInt(6, uncoveredSubCount);
                            ps.setInt(7, chronicCount);
                            ps.setInt(8, clinicToday);
                            ps.setInt(9, behaviorToday);
                            ps.setInt(10, lunchMeals);
                            ps.setString(11, payloadJson);
                            boolean hasResult = ps.execute();
                            while (!hasResult && ps.getUpdateCount() != -1) {
                                hasResult = ps.getMoreResults();
                            }
                            if (!hasResult) {
                                throw new SQLException("Failed to read inserted snapshot id.");
                            }
                            try (ResultSet rs = ps.getResultSet()) {
                                rs.next();
                                return rs.getLong(1);
                            }
                        }
                    }
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to capture morning briefing snapshot.", e);
            }

            String actorName = jdbc.sql("SELECT display_name FROM dbo.users WHERE id = ?")
                    .param(actorUserId)
                    .query(String.class)
                    .optional()
                    .orElse("Staff");

            BriefingSnapshotSummary summary = new BriefingSnapshotSummary(
                    snapshotId,
                    schoolId,
                    targetDate,
                    now,
                    actorUserId,
                    actorName,
                    unsubCount,
                    uncoveredSubCount,
                    chronicCount,
                    clinicToday,
                    behaviorToday,
                    lunchMeals);

            return new SnapshotResult(
                    true,
                    created,
                    summary,
                    created ? "Morning briefing snapshot captured." : "Morning briefing snapshot refreshed.");
        });
    }

    // ---- Internal Query Helpers ------------------------------------------------------------------------

    private record SchoolYearSpan(long id, LocalDate startsOn, LocalDate endsOn) {}

    private record AttendanceRollupData(
            int expectedSections,
            int submittedSections,
            List<UnsubmittedSectionItem> unsubmitted) {}

    private record TruancyThresholds(
            BigDecimal tier1,
            BigDecimal tier2,
            BigDecimal tier3,
            BigDecimal chronicPct,
            int minEnrolledDays) {}

    private List<SchoolOption> loadAvailableSchools(JdbcClient jdbc, PermissionScope viewScope) {
        if (viewScope.districtWide()) {
            return jdbc.sql("""
                            SELECT id, name, attendance_mode, am_rollcall_cutoff, pm_rollcall_cutoff, lunch_count_enabled
                            FROM dbo.schools
                            WHERE active = 1
                            ORDER BY name ASC, id ASC
                            """)
                    .query(PrincipalBriefingService::mapSchoolOption)
                    .list();
        }
        return HomeSql.bind(jdbc, """
                        SELECT id, name, attendance_mode, am_rollcall_cutoff, pm_rollcall_cutoff, lunch_count_enabled
                        FROM dbo.schools
                        WHERE active = 1
                          AND id IN (:schoolIds)
                        ORDER BY name ASC, id ASC
                        """, Map.of("schoolIds", HomeSql.idsOrNone(viewScope.schoolIds())))
                .query(PrincipalBriefingService::mapSchoolOption)
                .list();
    }

    private static SchoolOption mapSchoolOption(ResultSet rs, int rowNum) throws SQLException {
        Time am = rs.getTime("am_rollcall_cutoff");
        Time pm = rs.getTime("pm_rollcall_cutoff");
        return new SchoolOption(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getString("attendance_mode"),
                am == null ? LocalTime.of(8, 30) : am.toLocalTime(),
                pm == null ? LocalTime.of(13, 0) : pm.toLocalTime(),
                rs.getBoolean("lunch_count_enabled"));
    }

    private SchoolYearSpan resolveSchoolYear(JdbcClient jdbc, LocalDate targetDate) {
        Optional<SchoolYearSpan> covering = jdbc.sql("""
                        SELECT TOP (1) id, starts_on, ends_on
                        FROM dbo.school_years
                        WHERE starts_on <= ? AND ends_on >= ?
                        ORDER BY is_current DESC, starts_on DESC, id DESC
                        """)
                .params(Date.valueOf(targetDate), Date.valueOf(targetDate))
                .query((rs, n) -> new SchoolYearSpan(
                        rs.getLong("id"),
                        rs.getDate("starts_on").toLocalDate(),
                        rs.getDate("ends_on").toLocalDate()))
                .optional();
        if (covering.isPresent()) {
            return covering.get();
        }
        return jdbc.sql("""
                        SELECT TOP (1) id, starts_on, ends_on
                        FROM dbo.school_years
                        ORDER BY is_current DESC, starts_on DESC, id DESC
                        """)
                .query((rs, n) -> new SchoolYearSpan(
                        rs.getLong("id"),
                        rs.getDate("starts_on").toLocalDate(),
                        rs.getDate("ends_on").toLocalDate()))
                .optional()
                .orElse(new SchoolYearSpan(-1L, targetDate.minusMonths(9), targetDate));
    }

    private AttendanceRollupData loadAttendanceRollup(
            JdbcClient jdbc,
            SchoolOption school,
            long schoolYearId,
            LocalDate targetDate,
            LocalDate localToday,
            LocalTime localNow,
            Instant nowUtc) {
        if (schoolYearId <= 0) {
            return new AttendanceRollupData(0, 0, List.of());
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("today", Date.valueOf(targetDate));
        p.put("weekday", targetDate.getDayOfWeek().getValue() <= 5 ? 1 : 0);
        p.put("sy", schoolYearId);
        p.put("schoolId", school.schoolId());

        int[] totals = HomeSql.bind(jdbc, String.join("\n",
                        HomeSql.DAY_INFO_CTE,
                        "SELECT COUNT(*) AS expected, COALESCE(SUM(x.submitted), 0) AS submitted FROM (",
                        "  SELECT DISTINCT s.id AS sid,",
                        "         CASE WHEN EXISTS (SELECT 1 FROM dbo.attendance_submissions a",
                        "                           WHERE a.section_id = s.id AND a.attendance_date = :today) THEN 1 ELSE 0 END AS submitted",
                        HomeSql.MEETS_TODAY_FROM,
                        "    AND s.takes_attendance = 1",
                        "    AND (s.school_id = :schoolId OR s.host_school_id = :schoolId)",
                        ") x"), p)
                .query((rs, n) -> new int[] {rs.getInt("expected"), rs.getInt("submitted")})
                .single();

        List<UnsubmittedSectionItem> unsubmitted = HomeSql.bind(jdbc, String.join("\n",
                        HomeSql.DAY_INFO_CTE,
                        "SELECT s.id AS sid,",
                        "       s.school_id,",
                        "       c.course_code AS course_code,",
                        "       c.title AS course_title,",
                        "       s.section_number,",
                        "       s.room,",
                        "       MIN(bp.code) AS period_code,",
                        "       MIN(bp.starts_at) AS first_start,",
                        "       (SELECT TOP (1) st.user_id",
                        "          FROM dbo.section_teachers st",
                        "          JOIN dbo.users u ON u.id = st.user_id AND u.status COLLATE DATABASE_DEFAULT = N'active'",
                        "         WHERE st.section_id = s.id AND st.active = 1",
                        "           AND (st.starts_on IS NULL OR st.starts_on <= :today)",
                        "           AND (st.ends_on IS NULL OR st.ends_on >= :today)",
                        "         ORDER BY CASE WHEN st.teacher_role COLLATE DATABASE_DEFAULT = N'primary' THEN 0 ELSE 1 END, st.id ASC) AS primary_teacher_id,",
                        "       (SELECT STRING_AGG(CAST(u.display_name AS NVARCHAR(MAX)) COLLATE DATABASE_DEFAULT, N', ' COLLATE DATABASE_DEFAULT) WITHIN GROUP (ORDER BY u.display_name)",
                        "          FROM dbo.section_teachers st JOIN dbo.users u ON u.id = st.user_id",
                        "         WHERE st.section_id = s.id AND st.active = 1",
                        "           AND (st.starts_on IS NULL OR st.starts_on <= :today)",
                        "           AND (st.ends_on IS NULL OR st.ends_on >= :today)) AS teachers,",
                        "       (SELECT COUNT(*) FROM dbo.student_schedules ss",
                        "          JOIN dbo.students stu ON stu.id = ss.student_id AND stu.status COLLATE DATABASE_DEFAULT = N'active'",
                        "         WHERE ss.section_id = s.id AND ss.status COLLATE DATABASE_DEFAULT = N'active'",
                        "           AND ss.start_date <= :today AND (ss.end_date IS NULL OR ss.end_date >= :today)) AS enrolled_count,",
                        "       (SELECT MAX(n.nudged_at) FROM dbo.briefing_rollcall_nudges n",
                        "         WHERE n.school_id = :schoolId AND n.section_id = s.id AND n.attendance_date = :today) AS last_nudged_at",
                        HomeSql.MEETS_TODAY_FROM,
                        "  AND s.takes_attendance = 1",
                        "  AND (s.school_id = :schoolId OR s.host_school_id = :schoolId)",
                        "  AND NOT EXISTS (SELECT 1 FROM dbo.attendance_submissions sub",
                        "                  WHERE sub.section_id = s.id AND sub.attendance_date = :today)",
                        "GROUP BY s.id, s.school_id, c.course_code, c.title, s.section_number, s.room",
                        "ORDER BY COALESCE(MIN(bp.starts_at), CAST('23:59:59' AS TIME(0))), s.id"), p)
                .query((rs, n) -> {
                    long sid = rs.getLong("sid");
                    long primaryId = rs.getLong("primary_teacher_id");
                    Long primaryTeacherUserId = rs.wasNull() ? null : primaryId;
                    LocalTime startsAt = HomeSql.time(rs.getTime("first_start"));
                    Instant lastNudgedAt = fromUtcTimestamp(rs.getTimestamp("last_nudged_at"));
                    boolean onCooldown = false;
                    long remainingSeconds = 0L;
                    if (lastNudgedAt != null) {
                        long elapsed = Duration.between(lastNudgedAt, nowUtc).getSeconds();
                        if (elapsed < NUDGE_COOLDOWN_SECONDS) {
                            onCooldown = true;
                            remainingSeconds = NUDGE_COOLDOWN_SECONDS - Math.max(0L, elapsed);
                        }
                    }
                    boolean pastCutoff;
                    if (targetDate.isBefore(localToday)) {
                        pastCutoff = true;
                    } else if (targetDate.isAfter(localToday)) {
                        pastCutoff = false;
                    } else if (school.isElementaryAmPm()) {
                        pastCutoff = !localNow.isBefore(school.amRollcallCutoff());
                    } else if (startsAt != null) {
                        pastCutoff = !localNow.isBefore(startsAt);
                    } else {
                        pastCutoff = !localNow.isBefore(school.amRollcallCutoff());
                    }
                    String teachers = rs.getString("teachers");
                    String href = school.isElementaryAmPm()
                            ? "/attendance/elementary/" + sid
                            : "/attendance/sections/" + sid;
                    return new UnsubmittedSectionItem(
                            sid,
                            rs.getLong("school_id"),
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("section_number"),
                            rs.getString("room"),
                            rs.getString("period_code"),
                            startsAt,
                            primaryTeacherUserId,
                            teachers == null || teachers.isBlank() ? "No teacher assigned" : teachers,
                            rs.getInt("enrolled_count"),
                            pastCutoff,
                            lastNudgedAt,
                            onCooldown,
                            remainingSeconds,
                            href);
                })
                .list();

        return new AttendanceRollupData(totals[0], totals[1], unsubmitted);
    }

    private List<UncoveredSubItem> loadUncoveredSubstitutes(JdbcClient jdbc, long schoolId, LocalDate targetDate) {
        return jdbc.sql("""
                        SELECT sa.id AS assignment_id,
                               sa.school_id,
                               sa.absent_teacher_user_id,
                               u.display_name AS absent_teacher_name,
                               sa.coverage_tier,
                               sa.coverage_span,
                               (SELECT COUNT(*) FROM dbo.substitute_assignment_sections sas
                                 WHERE sas.assignment_id = sa.id) AS section_count,
                               (SELECT STRING_AGG(
                                           CAST(CONCAT(c.title, N' (', sec.section_number, N')') AS NVARCHAR(MAX)) COLLATE DATABASE_DEFAULT,
                                           N', ' COLLATE DATABASE_DEFAULT)
                                       WITHIN GROUP (ORDER BY sec.id)
                                  FROM dbo.substitute_assignment_sections sas
                                  JOIN dbo.sections sec ON sec.id = sas.section_id
                                  JOIN dbo.courses c ON c.id = sec.course_id
                                 WHERE sas.assignment_id = sa.id) AS section_summary
                        FROM dbo.substitute_assignments sa
                        JOIN dbo.users u ON u.id = sa.absent_teacher_user_id
                        WHERE sa.school_id = ?
                          AND sa.status COLLATE DATABASE_DEFAULT = N'active'
                          AND sa.starts_on <= ?
                          AND sa.ends_on >= ?
                          AND (
                              sa.coverage_tier COLLATE DATABASE_DEFAULT = N'unfilled'
                              OR (
                                  sa.coverage_tier COLLATE DATABASE_DEFAULT = N'day_pass'
                                  AND NOT EXISTS (
                                      SELECT 1
                                      FROM dbo.substitute_day_passes dp
                                      WHERE dp.assignment_id = sa.id
                                        AND dp.revoked_at IS NULL
                                        AND dp.redeemed_at IS NOT NULL
                                  )
                              )
                          )
                        ORDER BY CASE WHEN sa.coverage_tier COLLATE DATABASE_DEFAULT = N'unfilled' THEN 0 ELSE 1 END,
                                 sa.id ASC
                        """)
                .params(schoolId, Date.valueOf(targetDate), Date.valueOf(targetDate))
                .query((rs, n) -> {
                    String tier = rs.getString("coverage_tier");
                    boolean unfilled = "unfilled".equalsIgnoreCase(tier);
                    String reasonKind = unfilled ? "unfilled" : "unredeemed_day_pass";
                    String statusLabel = unfilled ? "Unfilled absence" : "Day Pass not redeemed";
                    String summary = rs.getString("section_summary");
                    return new UncoveredSubItem(
                            rs.getLong("assignment_id"),
                            rs.getLong("school_id"),
                            rs.getLong("absent_teacher_user_id"),
                            rs.getString("absent_teacher_name"),
                            tier,
                            rs.getString("coverage_span"),
                            reasonKind,
                            statusLabel,
                            rs.getInt("section_count"),
                            summary == null ? "Full schedule" : summary,
                            "/substitutes");
                })
                .list();
    }

    private List<ChronicMoverItem> loadOvernightChronicMovers(
            JdbcClient jdbc,
            HomeReach reach,
            long schoolId,
            SchoolYearSpan schoolYear,
            LocalDate targetDate) {
        if (reach.studentFilter().isNone()) {
            return List.of();
        }
        TruancyThresholds policy = readTruancyPolicy(jdbc);
        LocalDate priorInstDate = findPriorInstructionalDate(jdbc, schoolId, schoolYear.id(), targetDate);
        LocalDate syStart = schoolYear.startsOn().isAfter(targetDate) ? targetDate.minusMonths(9) : schoolYear.startsOn();

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("syId", schoolYear.id());
        params.put("syStart", Date.valueOf(syStart));
        params.put("today", Date.valueOf(targetDate));
        params.put("priorInstDate", Date.valueOf(priorInstDate));
        params.put("schoolId", schoolId);
        String studentPredicate = HomeSql.named(reach.studentFilter(), params);

        String sql = """
                WITH student_latest AS (
                    SELECT da.student_id, MAX(da.attendance_date) AS latest_date
                    FROM dbo.daily_attendances da
                    WHERE da.attendance_date >= :syStart
                      AND da.attendance_date <= :today
                      AND da.daily_status COLLATE DATABASE_DEFAULT <> N'not_in_session'
                    GROUP BY da.student_id
                    HAVING MAX(da.attendance_date) >= :priorInstDate
                )
                SELECT s.id AS student_id,
                       s.sis_id,
                       CONCAT(COALESCE(NULLIF(LTRIM(RTRIM(s.preferred_first_name)), N''), s.first_name),
                              N' ', s.last_name) AS display_name,
                       COALESCE(pe.grade_level, s.grade_level) AS grade_level,
                       COUNT(da.id) AS enrolled_after,
                       COALESCE(SUM(CASE WHEN da.daily_status COLLATE DATABASE_DEFAULT IN (N'absent_unexcused', N'absent_excused') THEN 1 ELSE 0 END), 0) AS abs_full_after,
                       COALESCE(SUM(CASE WHEN da.daily_status COLLATE DATABASE_DEFAULT = N'half_day_present' THEN 1 ELSE 0 END), 0) AS abs_half_after,
                       COALESCE(SUM(CASE WHEN da.daily_status COLLATE DATABASE_DEFAULT = N'absent_unexcused' THEN 1 ELSE 0 END), 0) AS unexc_full_after,
                       COALESCE(SUM(CASE WHEN da.attendance_date < sl.latest_date THEN 1 ELSE 0 END), 0) AS enrolled_before,
                       COALESCE(SUM(CASE WHEN da.attendance_date < sl.latest_date AND da.daily_status COLLATE DATABASE_DEFAULT IN (N'absent_unexcused', N'absent_excused') THEN 1 ELSE 0 END), 0) AS abs_full_before,
                       COALESCE(SUM(CASE WHEN da.attendance_date < sl.latest_date AND da.daily_status COLLATE DATABASE_DEFAULT = N'half_day_present' THEN 1 ELSE 0 END), 0) AS abs_half_before,
                       COALESCE(SUM(CASE WHEN da.attendance_date < sl.latest_date AND da.daily_status COLLATE DATABASE_DEFAULT = N'absent_unexcused' THEN 1 ELSE 0 END), 0) AS unexc_full_before
                FROM student_latest sl
                JOIN dbo.students s ON s.id = sl.student_id
                OUTER APPLY (
                    SELECT TOP (1) e.school_id, e.grade_level
                    FROM dbo.enrollments e
                    WHERE e.student_id = s.id
                      AND e.is_primary = 1
                      AND (e.end_date IS NULL OR e.school_year_id = :syId)
                    ORDER BY CASE WHEN e.end_date IS NULL THEN 0 ELSE 1 END, e.start_date DESC, e.id DESC
                ) pe
                JOIN dbo.daily_attendances da
                  ON da.student_id = s.id
                 AND da.attendance_date >= :syStart
                 AND da.attendance_date <= :today
                 AND da.daily_status COLLATE DATABASE_DEFAULT <> N'not_in_session'
                WHERE s.status COLLATE DATABASE_DEFAULT = N'active'
                  AND COALESCE(pe.school_id, s.school_id) = :schoolId
                  AND\s""" + studentPredicate + " " + """
                GROUP BY s.id, s.sis_id, s.preferred_first_name, s.first_name, s.last_name, pe.grade_level, s.grade_level
                ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC
                """;

        List<ChronicMoverItem> movers = new ArrayList<>();
        HomeSql.bind(jdbc, sql, params).query((rs, n) -> {
            int enrolledAfter = rs.getInt("enrolled_after");
            BigDecimal absentAfter = BigDecimal.valueOf(rs.getInt("abs_full_after"))
                    .add(BigDecimal.valueOf(rs.getInt("abs_half_after")).multiply(HALF_DAY))
                    .setScale(2, RoundingMode.HALF_UP);
            BigDecimal unexcAfter = BigDecimal.valueOf(rs.getInt("unexc_full_after")).setScale(2, RoundingMode.HALF_UP);
            BigDecimal rateAfter = ratePct(absentAfter, enrolledAfter);

            int enrolledBefore = rs.getInt("enrolled_before");
            BigDecimal absentBefore = BigDecimal.valueOf(rs.getInt("abs_full_before"))
                    .add(BigDecimal.valueOf(rs.getInt("abs_half_before")).multiply(HALF_DAY))
                    .setScale(2, RoundingMode.HALF_UP);
            BigDecimal unexcBefore = BigDecimal.valueOf(rs.getInt("unexc_full_before")).setScale(2, RoundingMode.HALF_UP);
            BigDecimal rateBefore = ratePct(absentBefore, enrolledBefore);

            boolean chronicAfter = enrolledAfter >= policy.minEnrolledDays()
                    && rateAfter.compareTo(policy.chronicPct()) >= 0;
            boolean chronicBefore = enrolledBefore >= policy.minEnrolledDays()
                    && rateBefore.compareTo(policy.chronicPct()) >= 0;

            int tierAfter = truancyTierRank(unexcAfter, policy);
            int tierBefore = truancyTierRank(unexcBefore, policy);

            String crossed = null;
            if (chronicAfter && !chronicBefore) {
                crossed = "chronic_pct";
            } else if (tierAfter > tierBefore) {
                crossed = switch (tierAfter) {
                    case 3 -> "tier_3";
                    case 2 -> "tier_2";
                    default -> "tier_1";
                };
            }

            if (crossed != null) {
                long studentId = rs.getLong("student_id");
                movers.add(new ChronicMoverItem(
                        studentId,
                        rs.getString("sis_id"),
                        rs.getString("display_name"),
                        rs.getString("grade_level"),
                        enrolledAfter,
                        rateAfter,
                        rateBefore,
                        unexcAfter,
                        crossed,
                        "/students/" + studentId));
            }
            return null;
        }).list();

        movers.sort(Comparator.comparing(ChronicMoverItem::absenceRatePct).reversed()
                .thenComparing(ChronicMoverItem::displayName));
        return movers;
    }

    private TruancyThresholds readTruancyPolicy(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT tier1_unexcused_days, tier2_unexcused_days, tier3_unexcused_days,
                               chronic_absenteeism_pct, min_enrolled_days
                        FROM dbo.attendance_truancy_policies
                        WHERE id = 1
                        """)
                .query((rs, n) -> new TruancyThresholds(
                        rs.getBigDecimal("tier1_unexcused_days"),
                        rs.getBigDecimal("tier2_unexcused_days"),
                        rs.getBigDecimal("tier3_unexcused_days"),
                        rs.getBigDecimal("chronic_absenteeism_pct"),
                        rs.getInt("min_enrolled_days")))
                .optional()
                .orElse(new TruancyThresholds(
                        new BigDecimal("3.00"),
                        new BigDecimal("5.00"),
                        new BigDecimal("10.00"),
                        new BigDecimal("10.00"),
                        10));
    }

    private static int truancyTierRank(BigDecimal unexcusedDays, TruancyThresholds policy) {
        if (unexcusedDays.compareTo(policy.tier3()) >= 0) {
            return 3;
        }
        if (unexcusedDays.compareTo(policy.tier2()) >= 0) {
            return 2;
        }
        if (unexcusedDays.compareTo(policy.tier1()) >= 0) {
            return 1;
        }
        return 0;
    }

    private static BigDecimal ratePct(BigDecimal absentDays, int enrolledDays) {
        if (enrolledDays <= 0) {
            return ZERO_2;
        }
        return absentDays.multiply(HUNDRED)
                .divide(BigDecimal.valueOf(enrolledDays), 2, RoundingMode.HALF_UP);
    }

    private LocalDate findPriorInstructionalDate(
            JdbcClient jdbc, long schoolId, long schoolYearId, LocalDate targetDate) {
        LocalDate floor = targetDate.minusDays(14);
        Map<LocalDate, String> calMap = loadCalendarDayTypes(jdbc, schoolId, schoolYearId, floor, targetDate.minusDays(1));
        Map<LocalDate, Boolean> rdMap = loadRotationInSession(jdbc, schoolId, floor, targetDate.minusDays(1));

        for (LocalDate d = targetDate.minusDays(1); !d.isBefore(floor); d = d.minusDays(1)) {
            if (isSchoolDay(d, calMap.get(d), rdMap.get(d))) {
                return d;
            }
        }
        return targetDate.minusDays(1);
    }

    private int countInstructionalDaysInLookback(
            JdbcClient jdbc, long schoolId, long schoolYearId, LocalDate targetDate, int lookbackDays) {
        LocalDate start = targetDate.minusDays(lookbackDays);
        LocalDate end = targetDate.minusDays(1);
        Map<LocalDate, String> calMap = loadCalendarDayTypes(jdbc, schoolId, schoolYearId, start, end);
        Map<LocalDate, Boolean> rdMap = loadRotationInSession(jdbc, schoolId, start, end);
        int count = 0;
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            if (isSchoolDay(d, calMap.get(d), rdMap.get(d))) {
                count++;
            }
        }
        return Math.max(1, count);
    }

    private Map<LocalDate, String> loadCalendarDayTypes(
            JdbcClient jdbc, long schoolId, long schoolYearId, LocalDate start, LocalDate end) {
        if (schoolYearId <= 0) {
            return Map.of();
        }
        Map<LocalDate, String> district = new HashMap<>();
        Map<LocalDate, String> school = new HashMap<>();
        jdbc.sql("""
                        SELECT school_id, calendar_date, day_type
                        FROM dbo.calendar_days
                        WHERE school_year_id = ?
                          AND calendar_date >= ?
                          AND calendar_date <= ?
                          AND (school_id IS NULL OR school_id = ?)
                        """)
                .params(schoolYearId, Date.valueOf(start), Date.valueOf(end), schoolId)
                .query((rs, n) -> {
                    rs.getLong("school_id");
                    boolean isDist = rs.wasNull();
                    LocalDate d = rs.getDate("calendar_date").toLocalDate();
                    String type = rs.getString("day_type");
                    if (isDist) {
                        district.put(d, type);
                    } else {
                        school.put(d, type);
                    }
                    return null;
                })
                .list();
        Map<LocalDate, String> merged = new HashMap<>(district);
        merged.putAll(school);
        return merged;
    }

    private Map<LocalDate, Boolean> loadRotationInSession(
            JdbcClient jdbc, long schoolId, LocalDate start, LocalDate end) {
        Map<LocalDate, Boolean> rd = new HashMap<>();
        jdbc.sql("""
                        SELECT calendar_date, in_session
                        FROM dbo.rotation_days
                        WHERE school_id = ?
                          AND calendar_date >= ?
                          AND calendar_date <= ?
                        """)
                .params(schoolId, Date.valueOf(start), Date.valueOf(end))
                .query((rs, n) -> {
                    rd.put(rs.getDate("calendar_date").toLocalDate(), rs.getBoolean("in_session"));
                    return null;
                })
                .list();
        return rd;
    }

    private static boolean isSchoolDay(LocalDate date, String calDayType, Boolean rdInSession) {
        if (rdInSession != null) {
            return rdInSession;
        }
        if (calDayType != null) {
            return "instructional".equalsIgnoreCase(calDayType)
                    || "half_day".equalsIgnoreCase(calDayType)
                    || "count_day".equalsIgnoreCase(calDayType)
                    || "delayed_start".equalsIgnoreCase(calDayType)
                    || "early_release_weather".equalsIgnoreCase(calDayType);
        }
        return date.getDayOfWeek().getValue() <= 5;
    }

    /**
     * Strictly aggregate clinic visit counts from {@code dbo.health_clinic_visits}.
     * NEVER touches {@code dbo.health_clinical_notes} or clinical text.
     */
    private SpikeMetric loadClinicSpikes(
            JdbcClient jdbc, long schoolId, LocalDate targetDate, int baselineDays) {
        LocalDate baseStart = targetDate.minusDays(SPIKE_LOOKBACK_DAYS);
        int[] counts = jdbc.sql("""
                        SELECT
                            COALESCE(SUM(CASE WHEN visit_date = ? THEN 1 ELSE 0 END), 0) AS today_cnt,
                            COALESCE(SUM(CASE WHEN visit_date >= ? AND visit_date < ? THEN 1 ELSE 0 END), 0) AS base_cnt
                        FROM dbo.health_clinic_visits
                        WHERE school_id = ?
                          AND visit_date >= ?
                          AND visit_date <= ?
                        """)
                .params(Date.valueOf(targetDate), Date.valueOf(baseStart), Date.valueOf(targetDate),
                        schoolId, Date.valueOf(baseStart), Date.valueOf(targetDate))
                .query((rs, n) -> new int[] {rs.getInt("today_cnt"), rs.getInt("base_cnt")})
                .single();
        return computeSpikeMetric(counts[0], counts[1], baselineDays);
    }

    /** Strictly aggregate behavior incident counts from {@code dbo.discipline_incidents}. */
    private SpikeMetric loadBehaviorSpikes(
            JdbcClient jdbc, long schoolId, LocalDate targetDate, int baselineDays) {
        LocalDate baseStart = targetDate.minusDays(SPIKE_LOOKBACK_DAYS);
        int[] counts = jdbc.sql("""
                        SELECT
                            COALESCE(SUM(CASE WHEN occurred_on = ? THEN 1 ELSE 0 END), 0) AS today_cnt,
                            COALESCE(SUM(CASE WHEN occurred_on >= ? AND occurred_on < ? THEN 1 ELSE 0 END), 0) AS base_cnt
                        FROM dbo.discipline_incidents
                        WHERE school_id = ?
                          AND occurred_on >= ?
                          AND occurred_on <= ?
                        """)
                .params(Date.valueOf(targetDate), Date.valueOf(baseStart), Date.valueOf(targetDate),
                        schoolId, Date.valueOf(baseStart), Date.valueOf(targetDate))
                .query((rs, n) -> new int[] {rs.getInt("today_cnt"), rs.getInt("base_cnt")})
                .single();
        return computeSpikeMetric(counts[0], counts[1], baselineDays);
    }

    private static SpikeMetric computeSpikeMetric(int todayCount, int baselineTotal, int baselineDays) {
        int denom = Math.max(1, baselineDays);
        BigDecimal avg = BigDecimal.valueOf(baselineTotal)
                .divide(BigDecimal.valueOf(denom), 2, RoundingMode.HALF_UP);
        BigDecimal delta = BigDecimal.valueOf(todayCount)
                .subtract(avg)
                .setScale(2, RoundingMode.HALF_UP);
        boolean spike = false;
        if (todayCount > 0) {
            if (avg.signum() == 0) {
                spike = todayCount >= 3;
            } else {
                BigDecimal threshold = avg.multiply(SPIKE_MULTIPLIER).setScale(2, RoundingMode.HALF_UP);
                spike = BigDecimal.valueOf(todayCount).compareTo(threshold) >= 0
                        && delta.compareTo(SPIKE_MIN_DELTA) >= 0;
            }
        }
        return new SpikeMetric(todayCount, avg, delta, spike, denom);
    }

    private LunchSummary loadLunchSummary(
            JdbcClient jdbc,
            SchoolOption school,
            long schoolYearId,
            LocalDate targetDate,
            LocalDate localToday,
            LocalTime localNow) {
        record CafSettingsRow(boolean clcEnabled, LocalTime cutoff) {}
        CafSettingsRow cafSettings = jdbc.sql("""
                        SELECT classroom_lunch_count_enabled, lunch_count_cutoff_time
                        FROM dbo.cafeteria_school_settings
                        WHERE school_id = ?
                        """)
                .param(school.schoolId())
                .query((rs, n) -> {
                    Time t = rs.getTime("lunch_count_cutoff_time");
                    return new CafSettingsRow(
                            rs.getBoolean("classroom_lunch_count_enabled"),
                            t == null ? DEFAULT_LUNCH_CUTOFF : t.toLocalTime());
                })
                .optional()
                .orElse(new CafSettingsRow(false, DEFAULT_LUNCH_CUTOFF));

        boolean lunchEnabled = school.lunchCountEnabled() || cafSettings.clcEnabled();
        LocalTime cutoff = cafSettings.cutoff();
        boolean pastCutoff = targetDate.isBefore(localToday)
                || (targetDate.equals(localToday) && localNow.isAfter(cutoff));

        int expectedRooms = 0;
        if (schoolYearId > 0) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("today", Date.valueOf(targetDate));
            p.put("weekday", targetDate.getDayOfWeek().getValue() <= 5 ? 1 : 0);
            p.put("sy", schoolYearId);
            p.put("schoolId", school.schoolId());
            Integer rooms = HomeSql.bind(jdbc, String.join("\n",
                            HomeSql.DAY_INFO_CTE,
                            "SELECT COUNT(DISTINCT s.id)",
                            HomeSql.MEETS_TODAY_FROM,
                            "  AND s.takes_attendance = 1",
                            "  AND s.school_id = :schoolId"), p)
                    .query(Integer.class)
                    .single();
            expectedRooms = rooms == null ? 0 : rooms;
        }

        record LunchAgg(int submittedRooms, int hot, int cold, int sack, int milk, int home,
                        int excludedAbsent, Instant lastSubmittedAt) {}
        LunchAgg agg = jdbc.sql("""
                        SELECT COUNT(*) AS rooms_submitted,
                               COALESCE(SUM(hot_count), 0) AS hot_total,
                               COALESCE(SUM(cold_count), 0) AS cold_total,
                               COALESCE(SUM(sack_count), 0) AS sack_total,
                               COALESCE(SUM(milk_count), 0) AS milk_total,
                               COALESCE(SUM(home_count), 0) AS home_total,
                               COALESCE(SUM(excluded_absent_count), 0) AS excluded_total,
                               MAX(submitted_at) AS last_submitted_at
                        FROM dbo.daily_lunch_counts
                        WHERE school_id = ?
                          AND service_date = ?
                        """)
                .params(school.schoolId(), Date.valueOf(targetDate))
                .query((rs, n) -> new LunchAgg(
                        rs.getInt("rooms_submitted"),
                        rs.getInt("hot_total"),
                        rs.getInt("cold_total"),
                        rs.getInt("sack_total"),
                        rs.getInt("milk_total"),
                        rs.getInt("home_total"),
                        rs.getInt("excluded_total"),
                        fromUtcTimestamp(rs.getTimestamp("last_submitted_at"))))
                .single();

        int totalMeals = agg.hot() + agg.cold() + agg.sack();
        String href = "/cafeteria/kitchen-rollup?schoolId=" + school.schoolId() + "&date=" + targetDate;

        return new LunchSummary(
                lunchEnabled,
                cutoff,
                pastCutoff,
                expectedRooms,
                agg.submittedRooms(),
                agg.hot(),
                agg.cold(),
                agg.sack(),
                agg.milk(),
                agg.home(),
                totalMeals,
                agg.excludedAbsent(),
                agg.lastSubmittedAt(),
                href);
    }

    private Optional<BriefingSnapshotSummary> loadLatestSnapshot(
            JdbcClient jdbc, long schoolId, LocalDate targetDate) {
        return jdbc.sql("""
                        SELECT s.id, s.school_id, s.briefing_date, s.captured_at,
                               s.captured_by_user_id, u.display_name AS captured_by_name,
                               s.unsubmitted_sections_count, s.uncovered_sub_count,
                               s.chronic_movers_count, s.clinic_visits_today,
                               s.behavior_incidents_today, s.lunch_total_meals
                        FROM dbo.principal_briefing_snapshots s
                        JOIN dbo.users u ON u.id = s.captured_by_user_id
                        WHERE s.school_id = ?
                          AND s.briefing_date = ?
                        """)
                .params(schoolId, Date.valueOf(targetDate))
                .query((rs, n) -> new BriefingSnapshotSummary(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getDate("briefing_date").toLocalDate(),
                        fromUtcTimestamp(rs.getTimestamp("captured_at")),
                        rs.getLong("captured_by_user_id"),
                        rs.getString("captured_by_name"),
                        rs.getInt("unsubmitted_sections_count"),
                        rs.getInt("uncovered_sub_count"),
                        rs.getInt("chronic_movers_count"),
                        rs.getInt("clinic_visits_today"),
                        rs.getInt("behavior_incidents_today"),
                        rs.getInt("lunch_total_meals")))
                .optional();
    }

    private static String normalizeChannel(String raw) {
        if (raw == null || raw.isBlank()) {
            return "in_app";
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (!"in_app".equals(clean) && !"email".equals(clean)) {
            throw new IllegalArgumentException("Unsupported nudge channel: " + raw + " (expected in_app or email).");
        }
        return clean;
    }

    private static Timestamp toUtcTimestamp(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    private static Instant fromUtcTimestamp(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }
}
