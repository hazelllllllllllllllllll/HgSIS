package org.hydrogen.domain.pbis;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;
import static org.hydrogen.domain.pbis.PbisModels.*;

import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.pbis.PbisModels.*;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Daily PBIS Check-In / Check-Out (CICO) tracker service ({@code V091}):
 * <ul>
 *   <li>Daily CICO check-in/check-out CRUD with structured {@code period_scores_json};</li>
 *   <li>Exact {@code DECIMAL(5,2)} {@code goal_met} calculation against {@code daily_goal_pct}
 *       (default {@code 80.00});</li>
 *   <li>Optional validated link to {@code V030} {@code dbo.mtss_intervention_plans}
 *       ({@code domain = N'behavior_cico'});</li>
 *   <li>10-day CICO trend rollup with exact {@code DECIMAL(5,2)} average percentage and goal-met rate.</li>
 * </ul>
 */
public class PbisCicoService {

    private static final int LOCK_SECONDS = 10;
    private static final BigDecimal ZERO_GOAL = new BigDecimal("0.00");
    private static final BigDecimal MAX_GOAL = new BigDecimal("100.00");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final PbisAccessService access;
    private final AppLockService locks;
    private final Clock clock;

    public PbisCicoService(PbisAccessService access, AppLockService locks, Clock clock) {
        this.access = Objects.requireNonNull(access, "access");
        this.locks = locks != null ? locks : new AppLockService();
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    // ---- Daily Check-In / Check-Out CRUD -------------------------------------------------------------------

    public CicoCheckinRow saveDailyCheckin(
            DataSource ds, long actorUserId, SaveCicoCheckinRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        access.requireAward(ds, actorUserId, req.schoolId());

        if (req.schoolYearId() <= 0) {
            throw new IllegalArgumentException("schoolYearId must be positive.");
        }
        if (req.studentId() <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }
        if (req.checkinDate() == null) {
            throw new IllegalArgumentException("checkinDate is required.");
        }

        BigDecimal goalPct = normalizeGoalPct(req.dailyGoalPct());
        List<CicoPeriodScore> cleanScores = validatePeriodScores(req.periodScores());
        int pointsEarned = 0;
        int pointsPossible = 0;
        for (CicoPeriodScore score : cleanScores) {
            pointsEarned += score.pointsEarned();
            pointsPossible += score.pointsPossible();
        }
        boolean goalMet = PbisModels.isCicoGoalMet(pointsEarned, pointsPossible, goalPct);
        String periodScoresJson = serializePeriodScores(cleanScores);
        String notes = trimToNull(req.notes(), 500);

        final int totalEarned = pointsEarned;
        final int totalPossible = pointsPossible;

        long id = locks.withTransactionLock(
                ds, cicoLockKey(req.studentId(), req.checkinDate()), LOCK_SECONDS, jdbc ->
                        runAudited(ds, actorUserId, () -> {
                            requireStudentAtSchool(jdbc, req.studentId(), req.schoolId(), req.schoolYearId());
                            if (req.mtssPlanId() != null) {
                                requireBehaviorCicoPlan(jdbc, req.mtssPlanId(), req.studentId(), req.schoolId());
                            }

                            Long existingId = jdbc.sql("""
                                            SELECT id
                                            FROM dbo.pbis_cico_checkins WITH (UPDLOCK, HOLDLOCK)
                                            WHERE student_id = ? AND checkin_date = ?
                                            """)
                                    .params(req.studentId(), Date.valueOf(req.checkinDate()))
                                    .query(Long.class)
                                    .optional()
                                    .orElse(null);

                            Timestamp morningTs = toUtcTimestamp(req.morningCheckedInAt());
                            Timestamp afternoonTs = toUtcTimestamp(req.afternoonCheckedOutAt());

                            if (existingId != null) {
                                jdbc.sql("""
                                                UPDATE dbo.pbis_cico_checkins
                                                SET school_id = ?,
                                                    school_year_id = ?,
                                                    mtss_plan_id = ?,
                                                    daily_goal_pct = ?,
                                                    morning_checked_in_at = ?,
                                                    afternoon_checked_out_at = ?,
                                                    period_scores_json = ?,
                                                    points_earned = ?,
                                                    points_possible = ?,
                                                    goal_met = ?,
                                                    guardian_signed_on = ?,
                                                    notes = ?,
                                                    recorded_by_user_id = ?,
                                                    updated_at = SYSUTCDATETIME()
                                                WHERE id = ?
                                                """)
                                        .params(req.schoolId(), req.schoolYearId(), nullableLong(req.mtssPlanId()),
                                                goalPct, nullableTimestamp(morningTs), nullableTimestamp(afternoonTs),
                                                periodScoresJson, totalEarned, totalPossible, goalMet,
                                                nullableDate(req.guardianSignedOn()), nullableText(notes),
                                                actorUserId, existingId)
                                        .update();
                                return existingId;
                            }

                            return jdbc.sql("""
                                            SET NOCOUNT ON;
                                            INSERT INTO dbo.pbis_cico_checkins (
                                                student_id, school_id, school_year_id, mtss_plan_id,
                                                checkin_date, daily_goal_pct,
                                                morning_checked_in_at, afternoon_checked_out_at,
                                                period_scores_json, points_earned, points_possible,
                                                goal_met, guardian_signed_on, notes, recorded_by_user_id
                                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                            """)
                                    .params(req.studentId(), req.schoolId(), req.schoolYearId(),
                                            nullableLong(req.mtssPlanId()), Date.valueOf(req.checkinDate()), goalPct,
                                            nullableTimestamp(morningTs), nullableTimestamp(afternoonTs),
                                            periodScoresJson, totalEarned, totalPossible, goalMet,
                                            nullableDate(req.guardianSignedOn()), nullableText(notes), actorUserId)
                                    .query(Long.class)
                                    .single();
                        }));

        return loadCheckinById(JdbcClient.create(ds), id).orElseThrow();
    }

    public CicoCheckinRow recordMorningCheckin(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long schoolYearId,
            long studentId,
            LocalDate checkinDate,
            Long mtssPlanId,
            BigDecimal dailyGoalPct) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);
        LocalDate effectiveDate = checkinDate != null ? checkinDate : LocalDate.now(clock);
        Optional<CicoCheckinRow> existing = getDailyCheckin(ds, actorUserId, schoolId, studentId, effectiveDate);

        Instant now = nowUtc();
        Long resolvedPlanId = mtssPlanId != null
                ? mtssPlanId
                : existing.map(CicoCheckinRow::mtssPlanId).orElse(null);
        BigDecimal resolvedGoal = dailyGoalPct != null
                ? dailyGoalPct
                : existing.map(CicoCheckinRow::dailyGoalPct).orElse(DEFAULT_CICO_GOAL_PCT);

        return saveDailyCheckin(
                ds,
                actorUserId,
                new SaveCicoCheckinRequest(
                        schoolId,
                        schoolYearId,
                        studentId,
                        resolvedPlanId,
                        effectiveDate,
                        resolvedGoal,
                        now,
                        existing.map(CicoCheckinRow::afternoonCheckedOutAt).orElse(null),
                        existing.map(CicoCheckinRow::periodScores).orElse(List.of()),
                        existing.map(CicoCheckinRow::guardianSignedOn).orElse(null),
                        existing.map(CicoCheckinRow::notes).orElse(null)));
    }

    public CicoCheckinRow recordAfternoonCheckout(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long schoolYearId,
            long studentId,
            LocalDate checkinDate,
            List<CicoPeriodScore> periodScores,
            BigDecimal dailyGoalPct,
            LocalDate guardianSignedOn,
            String notes) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);
        LocalDate effectiveDate = checkinDate != null ? checkinDate : LocalDate.now(clock);
        Optional<CicoCheckinRow> existing = getDailyCheckin(ds, actorUserId, schoolId, studentId, effectiveDate);

        Instant now = nowUtc();
        return saveDailyCheckin(
                ds,
                actorUserId,
                new SaveCicoCheckinRequest(
                        schoolId,
                        schoolYearId,
                        studentId,
                        existing.map(CicoCheckinRow::mtssPlanId).orElse(null),
                        effectiveDate,
                        dailyGoalPct != null
                                ? dailyGoalPct
                                : existing.map(CicoCheckinRow::dailyGoalPct).orElse(DEFAULT_CICO_GOAL_PCT),
                        existing.map(CicoCheckinRow::morningCheckedInAt).orElse(null),
                        now,
                        periodScores,
                        guardianSignedOn != null
                                ? guardianSignedOn
                                : existing.map(CicoCheckinRow::guardianSignedOn).orElse(null),
                        notes != null ? notes : existing.map(CicoCheckinRow::notes).orElse(null)));
    }

    public Optional<CicoCheckinRow> getDailyCheckin(
            DataSource ds, long actorUserId, long schoolId, long studentId, LocalDate checkinDate) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);
        if (studentId <= 0 || checkinDate == null) {
            return Optional.empty();
        }
        return JdbcClient.create(ds)
                .sql("SELECT " + CICO_COLUMNS + CICO_FROM + """
                        WHERE c.school_id = ?
                          AND c.student_id = ?
                          AND c.checkin_date = ?
                        """)
                .params(schoolId, studentId, Date.valueOf(checkinDate))
                .query(PbisCicoService::mapCheckin)
                .optional();
    }

    public List<CicoCheckinRow> listSchoolCheckinsForDate(
            DataSource ds, long actorUserId, long schoolId, LocalDate checkinDate) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);
        LocalDate effectiveDate = checkinDate != null ? checkinDate : LocalDate.now(clock);

        return JdbcClient.create(ds)
                .sql("SELECT " + CICO_COLUMNS + CICO_FROM + """
                        WHERE c.school_id = ?
                          AND c.checkin_date = ?
                        ORDER BY s.last_name ASC, s.first_name ASC, c.id ASC
                        """)
                .params(schoolId, Date.valueOf(effectiveDate))
                .query(PbisCicoService::mapCheckin)
                .list();
    }

    public List<CicoCheckinRow> listStudentCheckins(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long studentId,
            LocalDate fromDate,
            LocalDate toDate) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);

        StringBuilder sql = new StringBuilder("SELECT ").append(CICO_COLUMNS).append(CICO_FROM)
                .append(" WHERE c.school_id = ? AND c.student_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(schoolId);
        params.add(studentId);
        if (fromDate != null) {
            sql.append(" AND c.checkin_date >= ? ");
            params.add(Date.valueOf(fromDate));
        }
        if (toDate != null) {
            sql.append(" AND c.checkin_date <= ? ");
            params.add(Date.valueOf(toDate));
        }
        sql.append(" ORDER BY c.checkin_date DESC, c.id DESC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(PbisCicoService::mapCheckin)
                .list();
    }

    // ---- V030 behavior_cico MTSS Plan Lookups --------------------------------------------------------------

    public List<CicoMtssPlanSummary> listActiveCicoMtssPlans(
            DataSource ds, long actorUserId, long schoolId, long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);

        return JdbcClient.create(ds)
                .sql("""
                        SELECT
                            p.id AS plan_id,
                            p.student_id,
                            s.last_name COLLATE DATABASE_DEFAULT + N', '
                                + COALESCE(
                                    NULLIF(LTRIM(RTRIM(s.preferred_first_name)) COLLATE DATABASE_DEFAULT, N''),
                                    s.first_name COLLATE DATABASE_DEFAULT) AS student_name,
                            s.sis_id,
                            s.grade_level,
                            p.school_id,
                            p.school_year_id,
                            p.tier,
                            p.status,
                            p.goal_statement,
                            p.target_score,
                            p.starts_on,
                            p.target_end_on
                        FROM dbo.mtss_intervention_plans AS p
                        JOIN dbo.students AS s ON s.id = p.student_id
                        WHERE p.school_id = ?
                          AND p.school_year_id = ?
                          AND p.domain COLLATE DATABASE_DEFAULT = N'behavior_cico'
                          AND p.status COLLATE DATABASE_DEFAULT IN (N'active', N'draft')
                        ORDER BY s.last_name ASC, s.first_name ASC, p.id DESC
                        """)
                .params(schoolId, schoolYearId)
                .query(PbisCicoService::mapMtssPlanSummary)
                .list();
    }

    public Optional<CicoMtssPlanSummary> findActiveCicoMtssPlanForStudent(
            DataSource ds, long actorUserId, long schoolId, long schoolYearId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);

        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (1)
                            p.id AS plan_id,
                            p.student_id,
                            s.last_name COLLATE DATABASE_DEFAULT + N', '
                                + COALESCE(
                                    NULLIF(LTRIM(RTRIM(s.preferred_first_name)) COLLATE DATABASE_DEFAULT, N''),
                                    s.first_name COLLATE DATABASE_DEFAULT) AS student_name,
                            s.sis_id,
                            s.grade_level,
                            p.school_id,
                            p.school_year_id,
                            p.tier,
                            p.status,
                            p.goal_statement,
                            p.target_score,
                            p.starts_on,
                            p.target_end_on
                        FROM dbo.mtss_intervention_plans AS p
                        JOIN dbo.students AS s ON s.id = p.student_id
                        WHERE p.student_id = ?
                          AND p.school_id = ?
                          AND p.school_year_id = ?
                          AND p.domain COLLATE DATABASE_DEFAULT = N'behavior_cico'
                          AND p.status COLLATE DATABASE_DEFAULT IN (N'active', N'draft')
                        ORDER BY CASE WHEN p.status COLLATE DATABASE_DEFAULT = N'active' THEN 0 ELSE 1 END,
                                 p.starts_on DESC, p.id DESC
                        """)
                .params(studentId, schoolId, schoolYearId)
                .query(PbisCicoService::mapMtssPlanSummary)
                .optional();
    }

    // ---- 10-Day CICO Trend Rollup --------------------------------------------------------------------------

    public CicoTenDayTrend getTenDayTrend(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long schoolYearId,
            long studentId,
            LocalDate asOfDate) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);
        LocalDate cutoff = asOfDate != null ? asOfDate : LocalDate.now(clock);

        JdbcClient jdbc = JdbcClient.create(ds);
        record StudentHead(String name, String sisId) {}
        StudentHead student = jdbc.sql("""
                        SELECT
                            s.last_name COLLATE DATABASE_DEFAULT + N', '
                                + COALESCE(
                                    NULLIF(LTRIM(RTRIM(s.preferred_first_name)) COLLATE DATABASE_DEFAULT, N''),
                                    s.first_name COLLATE DATABASE_DEFAULT) AS student_name,
                            s.sis_id
                        FROM dbo.students AS s
                        WHERE s.id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> new StudentHead(rs.getString("student_name"), rs.getString("sis_id")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));

        Long activePlanId = findActiveCicoMtssPlanForStudent(ds, actorUserId, schoolId, schoolYearId, studentId)
                .map(CicoMtssPlanSummary::planId)
                .orElse(null);

        List<CicoTrendDay> descending = jdbc.sql("""
                        SELECT TOP (10)
                            checkin_date,
                            points_earned,
                            points_possible,
                            daily_goal_pct,
                            goal_met,
                            morning_checked_in_at,
                            afternoon_checked_out_at
                        FROM dbo.pbis_cico_checkins
                        WHERE student_id = ?
                          AND school_id = ?
                          AND checkin_date <= ?
                        ORDER BY checkin_date DESC, id DESC
                        """)
                .params(studentId, schoolId, Date.valueOf(cutoff))
                .query((rs, n) -> {
                    LocalDate date = rs.getDate("checkin_date").toLocalDate();
                    int earned = rs.getInt("points_earned");
                    int possible = rs.getInt("points_possible");
                    BigDecimal goal = rs.getBigDecimal("daily_goal_pct").setScale(2, RoundingMode.HALF_UP);
                    boolean met = rs.getBoolean("goal_met");
                    boolean checkedIn = rs.getTimestamp("morning_checked_in_at") != null;
                    boolean checkedOut = rs.getTimestamp("afternoon_checked_out_at") != null;
                    return new CicoTrendDay(
                            date,
                            earned,
                            possible,
                            computeCicoPct(earned, possible),
                            goal,
                            met,
                            checkedIn,
                            checkedOut);
                })
                .list();

        List<CicoTrendDay> chronological = new ArrayList<>(descending);
        Collections.reverse(chronological);

        int daysRecorded = chronological.size();
        int daysGoalMet = 0;
        int scoredDays = 0;
        BigDecimal sumPct = BigDecimal.ZERO;
        for (CicoTrendDay day : chronological) {
            if (day.goalMet()) {
                daysGoalMet++;
            }
            if (day.pointsPossible() > 0) {
                sumPct = sumPct.add(day.achievedPct());
                scoredDays++;
            }
        }

        BigDecimal averagePct = scoredDays == 0
                ? ZERO_PCT
                : sumPct.divide(BigDecimal.valueOf(scoredDays), 2, RoundingMode.HALF_UP);
        BigDecimal goalMetRatePct = daysRecorded == 0
                ? ZERO_PCT
                : BigDecimal.valueOf(daysGoalMet)
                        .multiply(BigDecimal.valueOf(100))
                        .divide(BigDecimal.valueOf(daysRecorded), 2, RoundingMode.HALF_UP);

        return new CicoTenDayTrend(
                studentId,
                student.name(),
                student.sisId(),
                schoolId,
                schoolYearId,
                activePlanId,
                daysRecorded,
                daysGoalMet,
                averagePct,
                goalMetRatePct,
                chronological);
    }

    // ---- Internal Helpers ----------------------------------------------------------------------------------

    private static final String CICO_COLUMNS = """
            c.id,
            c.student_id,
            s.last_name COLLATE DATABASE_DEFAULT + N', '
                + COALESCE(
                    NULLIF(LTRIM(RTRIM(s.preferred_first_name)) COLLATE DATABASE_DEFAULT, N''),
                    s.first_name COLLATE DATABASE_DEFAULT) AS student_name,
            s.sis_id AS student_sis_id,
            s.grade_level,
            c.school_id,
            c.school_year_id,
            c.mtss_plan_id,
            c.checkin_date,
            c.daily_goal_pct,
            c.morning_checked_in_at,
            c.afternoon_checked_out_at,
            c.period_scores_json,
            c.points_earned,
            c.points_possible,
            c.goal_met,
            c.guardian_signed_on,
            c.notes,
            c.recorded_by_user_id,
            u.display_name AS recorded_by_name,
            c.created_at,
            c.updated_at
            """;

    private static final String CICO_FROM = """
            FROM dbo.pbis_cico_checkins AS c
            JOIN dbo.students AS s ON s.id = c.student_id
            JOIN dbo.users AS u ON u.id = c.recorded_by_user_id
            """;

    private static Optional<CicoCheckinRow> loadCheckinById(JdbcClient jdbc, long id) {
        return jdbc.sql("SELECT " + CICO_COLUMNS + CICO_FROM + " WHERE c.id = ?")
                .param(id)
                .query(PbisCicoService::mapCheckin)
                .optional();
    }

    private static CicoCheckinRow mapCheckin(ResultSet rs, int rowNum) throws SQLException {
        long id = rs.getLong("id");
        long studentId = rs.getLong("student_id");
        String studentName = rs.getString("student_name");
        String studentSisId = rs.getString("student_sis_id");
        String gradeLevel = rs.getString("grade_level");
        long schoolId = rs.getLong("school_id");
        long schoolYearId = rs.getLong("school_year_id");
        Long mtssPlanId = readNullableLong(rs, "mtss_plan_id");
        LocalDate checkinDate = rs.getDate("checkin_date").toLocalDate();
        BigDecimal dailyGoalPct = rs.getBigDecimal("daily_goal_pct").setScale(2, RoundingMode.HALF_UP);
        Instant morningAt = fromUtcTimestamp(rs.getTimestamp("morning_checked_in_at"));
        Instant afternoonAt = fromUtcTimestamp(rs.getTimestamp("afternoon_checked_out_at"));
        List<CicoPeriodScore> periodScores = parsePeriodScores(rs.getString("period_scores_json"));
        int pointsEarned = rs.getInt("points_earned");
        int pointsPossible = rs.getInt("points_possible");
        BigDecimal achievedPct = computeCicoPct(pointsEarned, pointsPossible);
        boolean goalMet = rs.getBoolean("goal_met");
        Date guardianDate = rs.getDate("guardian_signed_on");
        LocalDate guardianSignedOn = guardianDate == null ? null : guardianDate.toLocalDate();
        String notes = rs.getString("notes");
        long recordedByUserId = rs.getLong("recorded_by_user_id");
        String recordedByName = rs.getString("recorded_by_name");
        Instant createdAt = fromUtcTimestamp(rs.getTimestamp("created_at"));
        Instant updatedAt = fromUtcTimestamp(rs.getTimestamp("updated_at"));
        return new CicoCheckinRow(
                id, studentId, studentName, studentSisId, gradeLevel,
                schoolId, schoolYearId, mtssPlanId, checkinDate, dailyGoalPct,
                morningAt, afternoonAt, periodScores, pointsEarned, pointsPossible,
                achievedPct, goalMet, guardianSignedOn, notes,
                recordedByUserId, recordedByName, createdAt, updatedAt);
    }

    private static CicoMtssPlanSummary mapMtssPlanSummary(ResultSet rs, int rowNum) throws SQLException {
        long planId = rs.getLong("plan_id");
        long studentId = rs.getLong("student_id");
        String studentName = rs.getString("student_name");
        String sisId = rs.getString("sis_id");
        String gradeLevel = rs.getString("grade_level");
        long schoolId = rs.getLong("school_id");
        long schoolYearId = rs.getLong("school_year_id");
        String tier = rs.getString("tier");
        String status = rs.getString("status");
        String goalStatement = rs.getString("goal_statement");
        BigDecimal targetScore = rs.getBigDecimal("target_score");
        Date startsOnSql = rs.getDate("starts_on");
        Date targetEndOnSql = rs.getDate("target_end_on");
        return new CicoMtssPlanSummary(
                planId, studentId, studentName, sisId, gradeLevel,
                schoolId, schoolYearId, tier, status, goalStatement, targetScore,
                startsOnSql == null ? null : startsOnSql.toLocalDate(),
                targetEndOnSql == null ? null : targetEndOnSql.toLocalDate());
    }

    private static void requireStudentAtSchool(
            JdbcClient jdbc, long studentId, long schoolId, long schoolYearId) {
        Integer found = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.students AS s
                        WHERE s.id = ?
                          AND (
                              s.school_id = ?
                              OR EXISTS (
                                  SELECT 1
                                  FROM dbo.enrollments AS e
                                  WHERE e.student_id = s.id
                                    AND e.school_id = ?
                                    AND (e.school_year_id = ? OR e.end_date IS NULL)
                              )
                          )
                        """)
                .params(studentId, schoolId, schoolId, schoolYearId)
                .query(Integer.class)
                .single();
        if (found == null || found == 0) {
            throw new IllegalArgumentException(
                    "Student " + studentId + " is not enrolled at school " + schoolId + ".");
        }
    }

    private static void requireBehaviorCicoPlan(
            JdbcClient jdbc, long mtssPlanId, long studentId, long schoolId) {
        Integer found = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.mtss_intervention_plans
                        WHERE id = ?
                          AND student_id = ?
                          AND school_id = ?
                          AND domain COLLATE DATABASE_DEFAULT = N'behavior_cico'
                        """)
                .params(mtssPlanId, studentId, schoolId)
                .query(Integer.class)
                .single();
        if (found == null || found == 0) {
            throw new IllegalArgumentException(
                    "MTSS intervention plan " + mtssPlanId
                            + " must belong to this student and school with domain 'behavior_cico'.");
        }
    }

    static List<CicoPeriodScore> parsePeriodScores(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = JSON.readTree(json);
            if (!root.isArray()) {
                return List.of();
            }
            List<CicoPeriodScore> out = new ArrayList<>();
            for (JsonNode item : root) {
                if (!item.isObject()) {
                    continue;
                }
                String label = item.path("period").asString("");
                int earned = item.path("earned").asInt(0);
                int possible = item.path("possible").asInt(0);
                JsonNode noteNode = item.get("note");
                String note = (noteNode != null && !noteNode.isNull() && noteNode.isString())
                        ? trimToNull(noteNode.asString(), 200)
                        : null;
                out.add(new CicoPeriodScore(label, earned, possible, note));
            }
            return List.copyOf(out);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    static String serializePeriodScores(List<CicoPeriodScore> scores) {
        if (scores == null || scores.isEmpty()) {
            return "[]";
        }
        List<Map<String, Object>> payload = new ArrayList<>(scores.size());
        for (CicoPeriodScore score : scores) {
            Map<String, Object> entry = new LinkedHashMap<>(4);
            entry.put("period", score.periodLabel());
            entry.put("earned", score.pointsEarned());
            entry.put("possible", score.pointsPossible());
            if (score.note() != null) {
                entry.put("note", score.note());
            }
            payload.add(entry);
        }
        return JSON.writeValueAsString(payload);
    }

    private static List<CicoPeriodScore> validatePeriodScores(List<CicoPeriodScore> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<CicoPeriodScore> clean = new ArrayList<>(raw.size());
        for (CicoPeriodScore item : raw) {
            if (item == null) {
                continue;
            }
            String label = requireNonBlank(item.periodLabel(), "Period label", 60);
            if (item.pointsPossible() < 0 || item.pointsPossible() > 100) {
                throw new IllegalArgumentException(
                        "Period pointsPossible must be between 0 and 100 for period '" + label + "'.");
            }
            if (item.pointsEarned() < 0 || item.pointsEarned() > item.pointsPossible()) {
                throw new IllegalArgumentException(
                        "Period pointsEarned must be between 0 and pointsPossible for period '" + label + "'.");
            }
            clean.add(new CicoPeriodScore(label, item.pointsEarned(), item.pointsPossible(), trimToNull(item.note(), 200)));
        }
        return List.copyOf(clean);
    }

    private static BigDecimal normalizeGoalPct(BigDecimal dailyGoalPct) {
        BigDecimal pct = (dailyGoalPct == null ? DEFAULT_CICO_GOAL_PCT : dailyGoalPct)
                .setScale(2, RoundingMode.HALF_UP);
        if (pct.compareTo(ZERO_GOAL) < 0 || pct.compareTo(MAX_GOAL) > 0) {
            throw new IllegalArgumentException("dailyGoalPct must be between 0.00 and 100.00.");
        }
        return pct;
    }

    private Instant nowUtc() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    private static String cicoLockKey(long studentId, LocalDate checkinDate) {
        return "pbis:cico:" + studentId + ":" + checkinDate;
    }

    private static Long readNullableLong(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    private static String requireNonBlank(String value, String label, int maxLen) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + " is required.");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLen) {
            throw new IllegalArgumentException(label + " cannot exceed " + maxLen + " characters.");
        }
        return trimmed;
    }

    private static String trimToNull(String value, int maxLen) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    private static Object nullableText(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    private static Object nullableLong(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    private static Object nullableDate(LocalDate value) {
        return value == null ? new SqlParameterValue(Types.DATE, null) : Date.valueOf(value);
    }

    private static Object nullableTimestamp(Timestamp value) {
        return value == null ? new SqlParameterValue(Types.TIMESTAMP, null) : value;
    }

    private static <T> T runAudited(DataSource ds, long actorUserId, Supplier<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new IllegalStateException("Audited CICO transaction failed.", e);
        }
    }
}
