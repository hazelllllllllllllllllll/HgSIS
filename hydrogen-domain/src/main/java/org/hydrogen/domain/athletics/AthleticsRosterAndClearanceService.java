package org.hydrogen.domain.athletics;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;
import static org.hydrogen.domain.athletics.AthleticsModels.*;

import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service for Athletics/Activities Teams &amp; Clubs CRUD, Roster Management, Non-Clinical
 * MHSAA Clearances (April-15 rule), and Stigma-Free Coach/AD Eligibility Sheets ({@code V092}).
 *
 * <p>Privacy &amp; stigma guarantees:
 * <ul>
 *   <li>NEVER queries {@code dbo.health_clinical_notes} or stores clinical diagnoses.</li>
 *   <li>NEVER queries or returns fee dollar balances, waiver amounts, or Tier-3 waiver grounds;
 *       only boolean {@code fee_cleared} is exposed.</li>
 * </ul>
 */
public class AthleticsRosterAndClearanceService {

    private static final int LOCK_SECONDS = 10;
    private static final BigDecimal HUNDRED = new BigDecimal("100.00");
    private static final BigDecimal MAX_GPA = new BigDecimal("5.000");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private final AthleticsAccessService access;
    private final AppLockService locks;
    private final Clock clock;

    public AthleticsRosterAndClearanceService(
            AthleticsAccessService access,
            AppLockService locks,
            Clock clock) {
        this.access = Objects.requireNonNull(access, "access");
        this.locks = locks != null ? locks : new AppLockService();
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    // ---- School Year Helper ----------------------------------------------------------------------------

    public long resolveCurrentSchoolYearId(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (1) id
                        FROM dbo.school_years
                        ORDER BY is_current DESC, starts_on DESC, id DESC
                        """)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("No school years configured."));
    }

    // ---- Teams & Clubs CRUD ----------------------------------------------------------------------------

    public List<ActivityTeamRow> listTeams(
            DataSource ds,
            long actorUserId,
            long schoolId,
            Long schoolYearId,
            String teamType,
            String seasonCode,
            boolean activeOnly) {
        Objects.requireNonNull(ds, "ds");
        access.requireAnyAthleticsAccess(ds, actorUserId, schoolId);

        long effectiveYearId = schoolYearId != null ? schoolYearId : resolveCurrentSchoolYearId(ds);
        StringBuilder sql = new StringBuilder("""
                SELECT t.id, t.school_id, sc.name AS school_name,
                       t.school_year_id, sy.name AS school_year_name,
                       t.team_type, t.season_code, t.name, t.level_code,
                       t.coach_user_id, u.display_name AS coach_name,
                       t.fee_athletic_program_id,
                       t.mhsaa_credit_pct_min, t.min_gpa,
                       t.requires_physical, t.active,
                       COALESCE(rc.active_roster_count, 0) AS active_roster_count,
                       t.created_at, t.updated_at
                FROM dbo.activity_teams AS t
                JOIN dbo.schools AS sc ON sc.id = t.school_id
                JOIN dbo.school_years AS sy ON sy.id = t.school_year_id
                LEFT JOIN dbo.users AS u ON u.id = t.coach_user_id
                LEFT JOIN (
                    SELECT team_id, COUNT(*) AS active_roster_count
                    FROM dbo.activity_roster_members
                    WHERE roster_status COLLATE DATABASE_DEFAULT IN (N'active', N'probation')
                    GROUP BY team_id
                ) AS rc ON rc.team_id = t.id
                WHERE t.school_id = ?
                  AND t.school_year_id = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(schoolId);
        params.add(effectiveYearId);

        if (activeOnly) {
            sql.append(" AND t.active = 1 ");
        }
        if (teamType != null && !teamType.isBlank() && !"all".equalsIgnoreCase(teamType.trim())) {
            String normalized = normalizeAllowed(teamType, VALID_TEAM_TYPES, "Team type");
            sql.append(" AND t.team_type COLLATE DATABASE_DEFAULT = ? ");
            params.add(normalized);
        }
        if (seasonCode != null && !seasonCode.isBlank() && !"all".equalsIgnoreCase(seasonCode.trim())) {
            String normalized = normalizeAllowed(seasonCode, VALID_SEASONS, "Season code");
            sql.append(" AND t.season_code COLLATE DATABASE_DEFAULT = ? ");
            params.add(normalized);
        }
        sql.append(" ORDER BY t.active DESC, t.season_code ASC, t.name ASC, t.level_code ASC, t.id ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(AthleticsRosterAndClearanceService::mapTeamRow)
                .list();
    }

    public Optional<ActivityTeamRow> getTeam(DataSource ds, long actorUserId, long teamId) {
        Objects.requireNonNull(ds, "ds");
        if (teamId <= 0) {
            return Optional.empty();
        }
        Optional<ActivityTeamRow> found = loadTeamById(JdbcClient.create(ds), teamId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        access.requireAnyAthleticsAccess(ds, actorUserId, found.get().schoolId());
        return found;
    }

    public ActivityTeamRow createTeam(DataSource ds, long actorUserId, SaveTeamRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        access.requireManage(ds, actorUserId, req.schoolId());

        long schoolYearId = req.schoolYearId() > 0 ? req.schoolYearId() : resolveCurrentSchoolYearId(ds);
        String teamType = normalizeAllowed(
                req.teamType() == null || req.teamType().isBlank() ? TEAM_TYPE_ATHLETICS : req.teamType(),
                VALID_TEAM_TYPES, "Team type");
        String seasonCode = normalizeAllowed(
                req.seasonCode() == null || req.seasonCode().isBlank() ? SEASON_FALL : req.seasonCode(),
                VALID_SEASONS, "Season code");
        String name = requireNonBlank(req.name(), "Team name", 120);
        String levelCode = normalizeAllowed(
                req.levelCode() == null || req.levelCode().isBlank() ? LEVEL_VARSITY : req.levelCode(),
                VALID_LEVELS, "Level code");
        BigDecimal creditPctMin = validateCreditPctMin(req.mhsaaCreditPctMin());
        BigDecimal minGpa = validateMinGpa(req.minGpa());

        long id = locks.withTransactionLock(ds, teamSchoolLockKey(req.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    validateOptionalFeeProgram(jdbc, req.feeAthleticProgramId(), req.schoolId());
                    Integer dup = jdbc.sql("""
                                    SELECT COUNT(*)
                                    FROM dbo.activity_teams
                                    WHERE school_id = ?
                                      AND school_year_id = ?
                                      AND season_code COLLATE DATABASE_DEFAULT = ?
                                      AND name COLLATE DATABASE_DEFAULT = ?
                                      AND level_code COLLATE DATABASE_DEFAULT = ?
                                    """)
                            .params(req.schoolId(), schoolYearId, seasonCode, name, levelCode)
                            .query(Integer.class)
                            .single();
                    if (dup != null && dup > 0) {
                        throw new IllegalArgumentException(
                                "A team named '" + name + "' (" + levelCode + ", " + seasonCode
                                        + ") already exists for this school year.");
                    }

                    return jdbc.sql("""
                                    SET NOCOUNT ON;
                                    INSERT INTO dbo.activity_teams (
                                        school_id, school_year_id, team_type, season_code, name, level_code,
                                        coach_user_id, fee_athletic_program_id,
                                        mhsaa_credit_pct_min, min_gpa, requires_physical, active
                                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                    """)
                            .params(
                                    req.schoolId(),
                                    schoolYearId,
                                    teamType,
                                    seasonCode,
                                    name,
                                    levelCode,
                                    nullableLong(req.coachUserId()),
                                    nullableLong(req.feeAthleticProgramId()),
                                    creditPctMin,
                                    minGpa,
                                    req.requiresPhysical(),
                                    req.active())
                            .query(Long.class)
                            .single();
                }));

        return loadTeamById(JdbcClient.create(ds), id).orElseThrow();
    }

    public ActivityTeamRow updateTeam(DataSource ds, long actorUserId, long teamId, SaveTeamRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        if (teamId <= 0) {
            throw new IllegalArgumentException("teamId must be positive.");
        }

        ActivityTeamRow existing = loadTeamById(JdbcClient.create(ds), teamId)
                .orElseThrow(() -> new IllegalArgumentException("Activity team not found: " + teamId));
        if (req.schoolId() > 0 && req.schoolId() != existing.schoolId()) {
            throw new IllegalArgumentException("Cannot move an activity team to another school.");
        }
        access.requireManage(ds, actorUserId, existing.schoolId());

        long schoolYearId = req.schoolYearId() > 0 ? req.schoolYearId() : existing.schoolYearId();
        String teamType = normalizeAllowed(
                req.teamType() == null || req.teamType().isBlank() ? existing.teamType() : req.teamType(),
                VALID_TEAM_TYPES, "Team type");
        String seasonCode = normalizeAllowed(
                req.seasonCode() == null || req.seasonCode().isBlank() ? existing.seasonCode() : req.seasonCode(),
                VALID_SEASONS, "Season code");
        String name = requireNonBlank(req.name(), "Team name", 120);
        String levelCode = normalizeAllowed(
                req.levelCode() == null || req.levelCode().isBlank() ? existing.levelCode() : req.levelCode(),
                VALID_LEVELS, "Level code");
        BigDecimal creditPctMin = validateCreditPctMin(req.mhsaaCreditPctMin());
        BigDecimal minGpa = validateMinGpa(req.minGpa());

        locks.withTransactionLock(ds, teamSchoolLockKey(existing.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    validateOptionalFeeProgram(jdbc, req.feeAthleticProgramId(), existing.schoolId());
                    Integer dup = jdbc.sql("""
                                    SELECT COUNT(*)
                                    FROM dbo.activity_teams
                                    WHERE school_id = ?
                                      AND school_year_id = ?
                                      AND season_code COLLATE DATABASE_DEFAULT = ?
                                      AND name COLLATE DATABASE_DEFAULT = ?
                                      AND level_code COLLATE DATABASE_DEFAULT = ?
                                      AND id <> ?
                                    """)
                            .params(existing.schoolId(), schoolYearId, seasonCode, name, levelCode, teamId)
                            .query(Integer.class)
                            .single();
                    if (dup != null && dup > 0) {
                        throw new IllegalArgumentException(
                                "Another team named '" + name + "' (" + levelCode + ", " + seasonCode
                                        + ") already exists for this school year.");
                    }

                    jdbc.sql("""
                                    UPDATE dbo.activity_teams
                                    SET school_year_id = ?,
                                        team_type = ?,
                                        season_code = ?,
                                        name = ?,
                                        level_code = ?,
                                        coach_user_id = ?,
                                        fee_athletic_program_id = ?,
                                        mhsaa_credit_pct_min = ?,
                                        min_gpa = ?,
                                        requires_physical = ?,
                                        active = ?,
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ? AND school_id = ?
                                    """)
                            .params(
                                    schoolYearId,
                                    teamType,
                                    seasonCode,
                                    name,
                                    levelCode,
                                    nullableLong(req.coachUserId()),
                                    nullableLong(req.feeAthleticProgramId()),
                                    creditPctMin,
                                    minGpa,
                                    req.requiresPhysical(),
                                    req.active(),
                                    teamId,
                                    existing.schoolId())
                            .update();
                    return null;
                }));

        return loadTeamById(JdbcClient.create(ds), teamId).orElseThrow();
    }

    public ActivityTeamRow setTeamActive(DataSource ds, long actorUserId, long teamId, boolean active) {
        Objects.requireNonNull(ds, "ds");
        if (teamId <= 0) {
            throw new IllegalArgumentException("teamId must be positive.");
        }
        ActivityTeamRow existing = loadTeamById(JdbcClient.create(ds), teamId)
                .orElseThrow(() -> new IllegalArgumentException("Activity team not found: " + teamId));
        access.requireManage(ds, actorUserId, existing.schoolId());

        locks.withTransactionLock(ds, teamSchoolLockKey(existing.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    jdbc.sql("""
                                    UPDATE dbo.activity_teams
                                    SET active = ?, updated_at = SYSUTCDATETIME()
                                    WHERE id = ? AND school_id = ?
                                    """)
                            .params(active, teamId, existing.schoolId())
                            .update();
                    return null;
                }));

        return loadTeamById(JdbcClient.create(ds), teamId).orElseThrow();
    }

    // ---- Team Roster Management ------------------------------------------------------------------------

    public List<RosterMemberRow> listTeamRoster(
            DataSource ds, long actorUserId, long teamId, String rosterStatusFilter) {
        Objects.requireNonNull(ds, "ds");
        if (teamId <= 0) {
            throw new IllegalArgumentException("teamId must be positive.");
        }
        ActivityTeamRow team = loadTeamById(JdbcClient.create(ds), teamId)
                .orElseThrow(() -> new IllegalArgumentException("Activity team not found: " + teamId));
        access.requireAnyAthleticsAccess(ds, actorUserId, team.schoolId());

        JdbcClient jdbc = JdbcClient.create(ds);
        SchoolYearBounds syBounds = loadSchoolYearBounds(jdbc, team.schoolYearId());
        LocalDate today = LocalDate.now(clock);

        StringBuilder sql = new StringBuilder("""
                SELECT rm.id, rm.team_id, rm.student_id,
                       st.sis_id AS student_sis_id,
                       (st.last_name COLLATE DATABASE_DEFAULT + N', ' + st.first_name COLLATE DATABASE_DEFAULT) AS student_name,
                       st.grade_level,
                       rm.roster_status, rm.joined_on, rm.left_on, rm.jersey_number, rm.notes,
                       ac.physical_exam_date, ac.physical_expires_on, ac.concussion_ack_on, ac.parent_consent_on,
                       CASE
                           WHEN t.fee_athletic_program_id IS NOT NULL THEN
                               CASE WHEN pf.student_id IS NOT NULL THEN 0 ELSE 1 END
                           WHEN t.team_type COLLATE DATABASE_DEFAULT = N'athletics' THEN
                               CASE WHEN gf.student_id IS NOT NULL THEN 0 ELSE 1 END
                           ELSE 1
                       END AS fee_cleared,
                       latest_ear.eligibility_status AS latest_eligibility_status,
                       rm.created_at, rm.updated_at
                FROM dbo.activity_roster_members AS rm
                JOIN dbo.activity_teams AS t ON t.id = rm.team_id
                JOIN dbo.students AS st ON st.id = rm.student_id
                LEFT JOIN dbo.athletic_clearances AS ac
                  ON ac.student_id = rm.student_id
                 AND ac.school_year_id = t.school_year_id
                LEFT JOIN (
                    SELECT DISTINCT ae.program_id, ae.student_id
                    FROM dbo.fee_athletic_enrollments AS ae
                    JOIN dbo.fee_student_obligations AS ob ON ob.id = ae.obligation_id
                    WHERE ob.remaining_balance > 0.00
                      AND ob.status COLLATE DATABASE_DEFAULT IN (N'open', N'partially_paid')
                ) AS pf
                  ON pf.program_id = t.fee_athletic_program_id
                 AND pf.student_id = rm.student_id
                LEFT JOIN (
                    SELECT DISTINCT ob.student_id, ob.school_year_id
                    FROM dbo.fee_student_obligations AS ob
                    WHERE ob.fee_category COLLATE DATABASE_DEFAULT = N'athletics'
                      AND ob.remaining_balance > 0.00
                      AND ob.status COLLATE DATABASE_DEFAULT IN (N'open', N'partially_paid')
                ) AS gf
                  ON gf.student_id = rm.student_id
                 AND gf.school_year_id = t.school_year_id
                OUTER APPLY (
                    SELECT TOP (1) ear.eligibility_status
                    FROM dbo.eligibility_audit_rows AS ear
                    JOIN dbo.eligibility_audit_runs AS run ON run.id = ear.audit_run_id
                    WHERE ear.team_id = rm.team_id
                      AND ear.student_id = rm.student_id
                    ORDER BY run.audit_week_of DESC, run.created_at DESC, ear.id DESC
                ) AS latest_ear
                WHERE rm.team_id = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(teamId);

        if (rosterStatusFilter != null && !rosterStatusFilter.isBlank()
                && !"all".equalsIgnoreCase(rosterStatusFilter.trim())) {
            String cleanStatus = normalizeAllowed(rosterStatusFilter, VALID_ROSTER_STATUSES, "Roster status");
            sql.append(" AND rm.roster_status COLLATE DATABASE_DEFAULT = ? ");
            params.add(cleanStatus);
        }
        sql.append(" ORDER BY st.last_name ASC, st.first_name ASC, rm.id ASC");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapRosterMemberRow(rs, syBounds, today))
                .list();
    }

    public RosterMemberRow addRosterMember(DataSource ds, long actorUserId, AddRosterMemberRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        if (req.teamId() <= 0 || req.studentId() <= 0) {
            throw new IllegalArgumentException("teamId and studentId must be positive.");
        }

        ActivityTeamRow team = loadTeamById(JdbcClient.create(ds), req.teamId())
                .orElseThrow(() -> new IllegalArgumentException("Activity team not found: " + req.teamId()));
        access.requireManage(ds, actorUserId, team.schoolId());

        String status = normalizeAllowed(
                req.rosterStatus() == null || req.rosterStatus().isBlank() ? ROSTER_ACTIVE : req.rosterStatus(),
                VALID_ROSTER_STATUSES, "Roster status");
        LocalDate joinedOn = req.joinedOn() != null ? req.joinedOn() : LocalDate.now(clock);
        String jersey = trimToNull(req.jerseyNumber(), 16);
        String notes = trimToNull(req.notes(), 500);

        long id = locks.withTransactionLock(ds, teamRosterLockKey(req.teamId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    requireStudentAtSchool(jdbc, req.studentId(), team.schoolId(), team.schoolYearId());
                    Integer exists = jdbc.sql("""
                                    SELECT COUNT(*)
                                    FROM dbo.activity_roster_members
                                    WHERE team_id = ? AND student_id = ?
                                    """)
                            .params(req.teamId(), req.studentId())
                            .query(Integer.class)
                            .single();
                    if (exists != null && exists > 0) {
                        throw new IllegalArgumentException("Student is already on this team roster.");
                    }

                    return jdbc.sql("""
                                    SET NOCOUNT ON;
                                    INSERT INTO dbo.activity_roster_members (
                                        team_id, student_id, roster_status, joined_on,
                                        jersey_number, notes, added_by_user_id
                                    ) VALUES (?, ?, ?, ?, ?, ?, ?);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                    """)
                            .params(
                                    req.teamId(),
                                    req.studentId(),
                                    status,
                                    Date.valueOf(joinedOn),
                                    nullableText(jersey),
                                    nullableText(notes),
                                    actorUserId)
                            .query(Long.class)
                            .single();
                }));

        return loadRosterMemberById(JdbcClient.create(ds), id, team.schoolYearId()).orElseThrow();
    }

    public RosterMemberRow updateRosterMemberStatus(
            DataSource ds, long actorUserId, long rosterMemberId, UpdateRosterStatusRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        if (rosterMemberId <= 0) {
            throw new IllegalArgumentException("rosterMemberId must be positive.");
        }

        record MemberInfo(long id, long teamId, long schoolId, long schoolYearId, LocalDate joinedOn) {}
        MemberInfo existing = JdbcClient.create(ds)
                .sql("""
                        SELECT rm.id, rm.team_id, t.school_id, t.school_year_id, rm.joined_on
                        FROM dbo.activity_roster_members AS rm
                        JOIN dbo.activity_teams AS t ON t.id = rm.team_id
                        WHERE rm.id = ?
                        """)
                .param(rosterMemberId)
                .query((rs, n) -> new MemberInfo(
                        rs.getLong("id"),
                        rs.getLong("team_id"),
                        rs.getLong("school_id"),
                        rs.getLong("school_year_id"),
                        rs.getDate("joined_on").toLocalDate()))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Roster member not found: " + rosterMemberId));
        access.requireManage(ds, actorUserId, existing.schoolId());

        String status = normalizeAllowed(req.rosterStatus(), VALID_ROSTER_STATUSES, "Roster status");
        LocalDate leftOn = req.leftOn();
        if (leftOn == null && (ROSTER_CUT.equals(status) || ROSTER_WITHDRAWN.equals(status))) {
            leftOn = LocalDate.now(clock);
        }
        if (leftOn != null && leftOn.isBefore(existing.joinedOn())) {
            throw new IllegalArgumentException("leftOn cannot be earlier than joinedOn (" + existing.joinedOn() + ").");
        }
        String jersey = trimToNull(req.jerseyNumber(), 16);
        String notes = trimToNull(req.notes(), 500);

        final LocalDate effectiveLeftOn = leftOn;
        locks.withTransactionLock(ds, teamRosterLockKey(existing.teamId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    jdbc.sql("""
                                    UPDATE dbo.activity_roster_members
                                    SET roster_status = ?,
                                        left_on = ?,
                                        jersey_number = ?,
                                        notes = ?,
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                            .params(
                                    status,
                                    nullableDate(effectiveLeftOn),
                                    nullableText(jersey),
                                    nullableText(notes),
                                    rosterMemberId)
                            .update();
                    return null;
                }));

        return loadRosterMemberById(JdbcClient.create(ds), rosterMemberId, existing.schoolYearId()).orElseThrow();
    }

    // ---- Non-Clinical Athletic Clearances (MHSAA April-15 Rule) ----------------------------------------

    /**
     * Lists non-clinical athletic clearance records for a school and school year, including rostered
     * students who do not yet have a clearance row (derived as {@code missing}).
     *
     * <p>NEVER joins {@code dbo.health_clinical_notes} or returns any clinical diagnosis text.
     */
    public List<AthleticClearanceRow> listClearances(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long schoolYearId,
            String statusFilter,
            LocalDate asOfDate) {
        Objects.requireNonNull(ds, "ds");
        access.requireAnyAthleticsAccess(ds, actorUserId, schoolId);

        long effectiveYearId = schoolYearId > 0 ? schoolYearId : resolveCurrentSchoolYearId(ds);
        LocalDate evalDate = asOfDate != null ? asOfDate : LocalDate.now(clock);
        JdbcClient jdbc = JdbcClient.create(ds);
        SchoolYearBounds syBounds = loadSchoolYearBounds(jdbc, effectiveYearId);

        String filter = (statusFilter == null || statusFilter.isBlank() || "all".equalsIgnoreCase(statusFilter.trim()))
                ? null
                : normalizeAllowed(statusFilter, VALID_CLEARANCE_STATUSES, "Clearance status filter");

        List<AthleticClearanceRow> all = jdbc.sql("""
                        SELECT COALESCE(ac.id, 0) AS id,
                               st.id AS student_id,
                               st.sis_id AS student_sis_id,
                               (st.last_name COLLATE DATABASE_DEFAULT + N', ' + st.first_name COLLATE DATABASE_DEFAULT) AS student_name,
                               st.grade_level,
                               sy.id AS school_year_id,
                               sy.name AS school_year_name,
                               ac.physical_exam_date,
                               ac.physical_expires_on,
                               ac.concussion_ack_on,
                               ac.parent_consent_on,
                               ac.verified_by_user_id,
                               u.display_name AS verified_by_name,
                               ac.verified_at,
                               ac.created_at,
                               ac.updated_at
                        FROM (
                            SELECT DISTINCT rm.student_id
                            FROM dbo.activity_roster_members AS rm
                            JOIN dbo.activity_teams AS t ON t.id = rm.team_id
                            WHERE t.school_id = ?
                              AND t.school_year_id = ?
                              AND rm.roster_status COLLATE DATABASE_DEFAULT IN (N'active', N'probation', N'suspended')
                            UNION
                            SELECT DISTINCT ac2.student_id
                            FROM dbo.athletic_clearances AS ac2
                            JOIN dbo.students AS st2 ON st2.id = ac2.student_id
                            LEFT JOIN dbo.enrollments AS en2
                              ON en2.student_id = st2.id
                             AND en2.school_id = ?
                             AND (en2.school_year_id = ? OR en2.end_date IS NULL)
                            WHERE ac2.school_year_id = ?
                              AND (st2.school_id = ? OR en2.id IS NOT NULL)
                        ) AS stu_pool
                        JOIN dbo.students AS st ON st.id = stu_pool.student_id
                        JOIN dbo.school_years AS sy ON sy.id = ?
                        LEFT JOIN dbo.athletic_clearances AS ac
                          ON ac.student_id = st.id
                         AND ac.school_year_id = sy.id
                        LEFT JOIN dbo.users AS u ON u.id = ac.verified_by_user_id
                        ORDER BY st.last_name ASC, st.first_name ASC, st.id ASC
                        """)
                .params(schoolId, effectiveYearId, schoolId, effectiveYearId, effectiveYearId, schoolId, effectiveYearId)
                .query((rs, n) -> mapClearanceRow(rs, syBounds, evalDate))
                .list();

        if (filter == null) {
            return all;
        }
        return all.stream()
                .filter(row -> filter.equals(row.clearanceStatus()))
                .toList();
    }

    public Optional<AthleticClearanceRow> getStudentClearance(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long studentId,
            long schoolYearId,
            LocalDate asOfDate) {
        Objects.requireNonNull(ds, "ds");
        access.requireAnyAthleticsAccess(ds, actorUserId, schoolId);
        if (studentId <= 0) {
            return Optional.empty();
        }
        long effectiveYearId = schoolYearId > 0 ? schoolYearId : resolveCurrentSchoolYearId(ds);
        LocalDate evalDate = asOfDate != null ? asOfDate : LocalDate.now(clock);
        JdbcClient jdbc = JdbcClient.create(ds);
        SchoolYearBounds syBounds = loadSchoolYearBounds(jdbc, effectiveYearId);

        return jdbc.sql("""
                        SELECT ac.id, ac.student_id, st.sis_id AS student_sis_id,
                               (st.last_name COLLATE DATABASE_DEFAULT + N', ' + st.first_name COLLATE DATABASE_DEFAULT) AS student_name,
                               st.grade_level,
                               ac.school_year_id, sy.name AS school_year_name,
                               ac.physical_exam_date, ac.physical_expires_on,
                               ac.concussion_ack_on, ac.parent_consent_on,
                               ac.verified_by_user_id, u.display_name AS verified_by_name,
                               ac.verified_at, ac.created_at, ac.updated_at
                        FROM dbo.athletic_clearances AS ac
                        JOIN dbo.students AS st ON st.id = ac.student_id
                        JOIN dbo.school_years AS sy ON sy.id = ac.school_year_id
                        LEFT JOIN dbo.users AS u ON u.id = ac.verified_by_user_id
                        WHERE ac.student_id = ?
                          AND ac.school_year_id = ?
                        """)
                .params(studentId, effectiveYearId)
                .query((rs, n) -> mapClearanceRow(rs, syBounds, evalDate))
                .optional();
    }

    /**
     * Records or updates a student's non-clinical MHSAA physical, concussion acknowledgment, and
     * parent consent clearance for a school year, deriving expiration via the MHSAA April-15 rule.
     */
    public AthleticClearanceRow upsertClearance(
            DataSource ds,
            long actorUserId,
            long schoolId,
            UpsertClearanceRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        access.requireVerifyClearances(ds, actorUserId, schoolId);
        if (req.studentId() <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }

        long effectiveYearId = req.schoolYearId() > 0 ? req.schoolYearId() : resolveCurrentSchoolYearId(ds);
        LocalDate today = LocalDate.now(clock);

        long id = locks.withTransactionLock(
                ds, "athletics:clearance:" + req.studentId() + ":" + effectiveYearId, LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    requireStudentAtSchool(jdbc, req.studentId(), schoolId, effectiveYearId);
                    SchoolYearBounds syBounds = loadSchoolYearBounds(jdbc, effectiveYearId);

                    LocalDate computedExpiry = req.physicalExpiresOn() != null
                            ? req.physicalExpiresOn()
                            : computeMhsaaPhysicalExpiration(
                                    req.physicalExamDate(), syBounds.startsOn(), syBounds.endsOn());
                    if (req.physicalExamDate() != null && computedExpiry != null
                            && computedExpiry.isBefore(req.physicalExamDate())) {
                        throw new IllegalArgumentException(
                                "Physical expiration date cannot be earlier than physical exam date.");
                    }

                    String derivedStatus = deriveClearanceStatus(
                            req.physicalExamDate(),
                            computedExpiry,
                            req.concussionAckOn(),
                            req.parentConsentOn(),
                            syBounds.startsOn(),
                            syBounds.endsOn(),
                            today);

                    Optional<Long> existingId = jdbc.sql("""
                                    SELECT id
                                    FROM dbo.athletic_clearances
                                    WHERE student_id = ? AND school_year_id = ?
                                    """)
                            .params(req.studentId(), effectiveYearId)
                            .query(Long.class)
                            .optional();

                    if (existingId.isPresent()) {
                        jdbc.sql("""
                                        UPDATE dbo.athletic_clearances
                                        SET physical_exam_date = ?,
                                            physical_expires_on = ?,
                                            concussion_ack_on = ?,
                                            parent_consent_on = ?,
                                            clearance_status = ?,
                                            verified_by_user_id = ?,
                                            verified_at = SYSUTCDATETIME(),
                                            updated_at = SYSUTCDATETIME()
                                        WHERE id = ?
                                        """)
                                .params(
                                        nullableDate(req.physicalExamDate()),
                                        nullableDate(computedExpiry),
                                        nullableDate(req.concussionAckOn()),
                                        nullableDate(req.parentConsentOn()),
                                        derivedStatus,
                                        actorUserId,
                                        existingId.get())
                                .update();
                        return existingId.get();
                    }

                    return jdbc.sql("""
                                    SET NOCOUNT ON;
                                    INSERT INTO dbo.athletic_clearances (
                                        student_id, school_year_id,
                                        physical_exam_date, physical_expires_on,
                                        concussion_ack_on, parent_consent_on,
                                        clearance_status, verified_by_user_id, verified_at
                                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, SYSUTCDATETIME());
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                    """)
                            .params(
                                    req.studentId(),
                                    effectiveYearId,
                                    nullableDate(req.physicalExamDate()),
                                    nullableDate(computedExpiry),
                                    nullableDate(req.concussionAckOn()),
                                    nullableDate(req.parentConsentOn()),
                                    derivedStatus,
                                    actorUserId)
                            .query(Long.class)
                            .single();
                }));

        JdbcClient jdbc = JdbcClient.create(ds);
        SchoolYearBounds syBounds = loadSchoolYearBounds(jdbc, effectiveYearId);
        return jdbc.sql("""
                        SELECT ac.id, ac.student_id, st.sis_id AS student_sis_id,
                               (st.last_name COLLATE DATABASE_DEFAULT + N', ' + st.first_name COLLATE DATABASE_DEFAULT) AS student_name,
                               st.grade_level,
                               ac.school_year_id, sy.name AS school_year_name,
                               ac.physical_exam_date, ac.physical_expires_on,
                               ac.concussion_ack_on, ac.parent_consent_on,
                               ac.verified_by_user_id, u.display_name AS verified_by_name,
                               ac.verified_at, ac.created_at, ac.updated_at
                        FROM dbo.athletic_clearances AS ac
                        JOIN dbo.students AS st ON st.id = ac.student_id
                        JOIN dbo.school_years AS sy ON sy.id = ac.school_year_id
                        LEFT JOIN dbo.users AS u ON u.id = ac.verified_by_user_id
                        WHERE ac.id = ?
                        """)
                .param(id)
                .query((rs, n) -> mapClearanceRow(rs, syBounds, today))
                .single();
    }

    // ---- Stigma-Free, Non-Clinical Coach & AD Eligibility Sheet ----------------------------------------

    /**
     * Loads the stigma-free, non-clinical Coach &amp; AD Eligibility Sheet for a school (optionally
     * filtered to one team and/or pinned to a specific immutable {@code auditRunId}).
     *
     * <p>NEVER selects or returns clinical note content, fee dollar amounts, or waiver grounds.
     */
    public List<CoachSheetRow> loadCoachEligibilitySheet(
            DataSource ds,
            long actorUserId,
            long schoolId,
            Long teamId,
            Long auditRunId) {
        Objects.requireNonNull(ds, "ds");
        access.requireCoachSheet(ds, actorUserId, schoolId);

        JdbcClient jdbc = JdbcClient.create(ds);
        Long effectiveRunId = auditRunId;
        if (effectiveRunId == null) {
            effectiveRunId = jdbc.sql("""
                            SELECT TOP (1) id
                            FROM dbo.eligibility_audit_runs
                            WHERE school_id = ?
                            ORDER BY audit_week_of DESC, created_at DESC, id DESC
                            """)
                    .param(schoolId)
                    .query(Long.class)
                    .optional()
                    .orElse(null);
        }

        LocalDate today = LocalDate.now(clock);
        Map<Long, SchoolYearBounds> syCache = new LinkedHashMap<>();

        StringBuilder sql = new StringBuilder("""
                SELECT t.id AS team_id, t.name AS team_name, t.team_type, t.level_code, t.season_code,
                       t.school_year_id,
                       rm.student_id, st.sis_id AS student_sis_id,
                       (st.last_name COLLATE DATABASE_DEFAULT + N', ' + st.first_name COLLATE DATABASE_DEFAULT) AS student_name,
                       st.grade_level, rm.roster_status,
                       ac.physical_exam_date, ac.physical_expires_on, ac.concussion_ack_on, ac.parent_consent_on,
                       COALESCE(ear.fee_cleared,
                           CASE
                               WHEN t.fee_athletic_program_id IS NOT NULL THEN
                                   CASE WHEN pf.student_id IS NOT NULL THEN 0 ELSE 1 END
                               WHEN t.team_type COLLATE DATABASE_DEFAULT = N'athletics' THEN
                                   CASE WHEN gf.student_id IS NOT NULL THEN 0 ELSE 1 END
                               ELSE 1
                           END
                       ) AS fee_cleared,
                       ear.eligibility_status,
                       ear.credit_pass_pct,
                       ear.term_gpa,
                       ear.reason_codes_json
                FROM dbo.activity_teams AS t
                JOIN dbo.activity_roster_members AS rm
                  ON rm.team_id = t.id
                 AND rm.roster_status COLLATE DATABASE_DEFAULT IN (N'active', N'probation', N'suspended')
                JOIN dbo.students AS st ON st.id = rm.student_id
                LEFT JOIN dbo.athletic_clearances AS ac
                  ON ac.student_id = rm.student_id
                 AND ac.school_year_id = t.school_year_id
                LEFT JOIN dbo.eligibility_audit_rows AS ear
                  ON ear.audit_run_id = ?
                 AND ear.team_id = t.id
                 AND ear.student_id = rm.student_id
                LEFT JOIN (
                    SELECT DISTINCT ae.program_id, ae.student_id
                    FROM dbo.fee_athletic_enrollments AS ae
                    JOIN dbo.fee_student_obligations AS ob ON ob.id = ae.obligation_id
                    WHERE ob.remaining_balance > 0.00
                      AND ob.status COLLATE DATABASE_DEFAULT IN (N'open', N'partially_paid')
                ) AS pf
                  ON pf.program_id = t.fee_athletic_program_id
                 AND pf.student_id = rm.student_id
                LEFT JOIN (
                    SELECT DISTINCT ob.student_id, ob.school_year_id
                    FROM dbo.fee_student_obligations AS ob
                    WHERE ob.fee_category COLLATE DATABASE_DEFAULT = N'athletics'
                      AND ob.remaining_balance > 0.00
                      AND ob.status COLLATE DATABASE_DEFAULT IN (N'open', N'partially_paid')
                ) AS gf
                  ON gf.student_id = rm.student_id
                 AND gf.school_year_id = t.school_year_id
                WHERE t.school_id = ?
                  AND t.active = 1
                """);
        List<Object> params = new ArrayList<>();
        params.add(nullableLong(effectiveRunId));
        params.add(schoolId);

        if (teamId != null) {
            sql.append(" AND t.id = ? ");
            params.add(teamId);
        }
        sql.append(" ORDER BY t.season_code ASC, t.name ASC, st.last_name ASC, st.first_name ASC");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    long syId = rs.getLong("school_year_id");
                    SchoolYearBounds bounds = syCache.computeIfAbsent(syId, id -> loadSchoolYearBounds(jdbc, id));
                    LocalDate examDate = readLocalDate(rs, "physical_exam_date");
                    LocalDate storedExp = readLocalDate(rs, "physical_expires_on");
                    LocalDate concAck = readLocalDate(rs, "concussion_ack_on");
                    LocalDate parentConsent = readLocalDate(rs, "parent_consent_on");
                    LocalDate effectiveExp = storedExp != null
                            ? storedExp
                            : computeMhsaaPhysicalExpiration(examDate, bounds.startsOn(), bounds.endsOn());
                    String clearanceStatus = deriveClearanceStatus(
                            examDate, effectiveExp, concAck, parentConsent,
                            bounds.startsOn(), bounds.endsOn(), today);
                    String eligStatus = rs.getString("eligibility_status");
                    if (eligStatus == null || eligStatus.isBlank()) {
                        eligStatus = CLEARANCE_CLEARED.equals(clearanceStatus)
                                ? ELIGIBILITY_ELIGIBLE
                                : (CLEARANCE_EXPIRING_SOON.equals(clearanceStatus)
                                        ? ELIGIBILITY_PROBATION
                                        : ELIGIBILITY_INELIGIBLE);
                    }
                    return new CoachSheetRow(
                            rs.getLong("team_id"),
                            rs.getString("team_name"),
                            rs.getString("team_type"),
                            rs.getString("level_code"),
                            rs.getString("season_code"),
                            rs.getLong("student_id"),
                            rs.getString("student_sis_id"),
                            rs.getString("student_name"),
                            rs.getString("grade_level"),
                            rs.getString("roster_status"),
                            clearanceStatus,
                            effectiveExp,
                            rs.getInt("fee_cleared") == 1,
                            eligStatus,
                            rs.getBigDecimal("credit_pass_pct"),
                            rs.getBigDecimal("term_gpa"),
                            parseReasonCodes(rs.getString("reason_codes_json")));
                })
                .list();
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    record SchoolYearBounds(long id, String name, LocalDate startsOn, LocalDate endsOn) {}

    static SchoolYearBounds loadSchoolYearBounds(JdbcClient jdbc, long schoolYearId) {
        return jdbc.sql("""
                        SELECT id, name, starts_on, ends_on
                        FROM dbo.school_years
                        WHERE id = ?
                        """)
                .param(schoolYearId)
                .query((rs, n) -> new SchoolYearBounds(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getDate("starts_on").toLocalDate(),
                        rs.getDate("ends_on").toLocalDate()))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("School year not found: " + schoolYearId));
    }

    private Optional<ActivityTeamRow> loadTeamById(JdbcClient jdbc, long teamId) {
        return jdbc.sql("""
                        SELECT t.id, t.school_id, sc.name AS school_name,
                               t.school_year_id, sy.name AS school_year_name,
                               t.team_type, t.season_code, t.name, t.level_code,
                               t.coach_user_id, u.display_name AS coach_name,
                               t.fee_athletic_program_id,
                               t.mhsaa_credit_pct_min, t.min_gpa,
                               t.requires_physical, t.active,
                               COALESCE(rc.active_roster_count, 0) AS active_roster_count,
                               t.created_at, t.updated_at
                        FROM dbo.activity_teams AS t
                        JOIN dbo.schools AS sc ON sc.id = t.school_id
                        JOIN dbo.school_years AS sy ON sy.id = t.school_year_id
                        LEFT JOIN dbo.users AS u ON u.id = t.coach_user_id
                        LEFT JOIN (
                            SELECT team_id, COUNT(*) AS active_roster_count
                            FROM dbo.activity_roster_members
                            WHERE roster_status COLLATE DATABASE_DEFAULT IN (N'active', N'probation')
                            GROUP BY team_id
                        ) AS rc ON rc.team_id = t.id
                        WHERE t.id = ?
                        """)
                .param(teamId)
                .query(AthleticsRosterAndClearanceService::mapTeamRow)
                .optional();
    }

    private Optional<RosterMemberRow> loadRosterMemberById(JdbcClient jdbc, long rosterMemberId, long schoolYearId) {
        SchoolYearBounds syBounds = loadSchoolYearBounds(jdbc, schoolYearId);
        LocalDate today = LocalDate.now(clock);
        return jdbc.sql("""
                        SELECT rm.id, rm.team_id, rm.student_id,
                               st.sis_id AS student_sis_id,
                               (st.last_name COLLATE DATABASE_DEFAULT + N', ' + st.first_name COLLATE DATABASE_DEFAULT) AS student_name,
                               st.grade_level,
                               rm.roster_status, rm.joined_on, rm.left_on, rm.jersey_number, rm.notes,
                               ac.physical_exam_date, ac.physical_expires_on, ac.concussion_ack_on, ac.parent_consent_on,
                               CASE
                                   WHEN t.fee_athletic_program_id IS NOT NULL THEN
                                       CASE WHEN pf.student_id IS NOT NULL THEN 0 ELSE 1 END
                                   WHEN t.team_type COLLATE DATABASE_DEFAULT = N'athletics' THEN
                                       CASE WHEN gf.student_id IS NOT NULL THEN 0 ELSE 1 END
                                   ELSE 1
                               END AS fee_cleared,
                               latest_ear.eligibility_status AS latest_eligibility_status,
                               rm.created_at, rm.updated_at
                        FROM dbo.activity_roster_members AS rm
                        JOIN dbo.activity_teams AS t ON t.id = rm.team_id
                        JOIN dbo.students AS st ON st.id = rm.student_id
                        LEFT JOIN dbo.athletic_clearances AS ac
                          ON ac.student_id = rm.student_id
                         AND ac.school_year_id = t.school_year_id
                        LEFT JOIN (
                            SELECT DISTINCT ae.program_id, ae.student_id
                            FROM dbo.fee_athletic_enrollments AS ae
                            JOIN dbo.fee_student_obligations AS ob ON ob.id = ae.obligation_id
                            WHERE ob.remaining_balance > 0.00
                              AND ob.status COLLATE DATABASE_DEFAULT IN (N'open', N'partially_paid')
                        ) AS pf
                          ON pf.program_id = t.fee_athletic_program_id
                         AND pf.student_id = rm.student_id
                        LEFT JOIN (
                            SELECT DISTINCT ob.student_id, ob.school_year_id
                            FROM dbo.fee_student_obligations AS ob
                            WHERE ob.fee_category COLLATE DATABASE_DEFAULT = N'athletics'
                              AND ob.remaining_balance > 0.00
                              AND ob.status COLLATE DATABASE_DEFAULT IN (N'open', N'partially_paid')
                        ) AS gf
                          ON gf.student_id = rm.student_id
                         AND gf.school_year_id = t.school_year_id
                        OUTER APPLY (
                            SELECT TOP (1) ear.eligibility_status
                            FROM dbo.eligibility_audit_rows AS ear
                            JOIN dbo.eligibility_audit_runs AS run ON run.id = ear.audit_run_id
                            WHERE ear.team_id = rm.team_id
                              AND ear.student_id = rm.student_id
                            ORDER BY run.audit_week_of DESC, run.created_at DESC, ear.id DESC
                        ) AS latest_ear
                        WHERE rm.id = ?
                        """)
                .param(rosterMemberId)
                .query((rs, n) -> mapRosterMemberRow(rs, syBounds, today))
                .optional();
    }

    private static ActivityTeamRow mapTeamRow(ResultSet rs, int rowNum) throws SQLException {
        Long coachUserId = readNullableLong(rs, "coach_user_id");
        Long feeProgramId = readNullableLong(rs, "fee_athletic_program_id");
        return new ActivityTeamRow(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("school_year_id"),
                rs.getString("school_year_name"),
                rs.getString("team_type"),
                rs.getString("season_code"),
                rs.getString("name"),
                rs.getString("level_code"),
                coachUserId,
                rs.getString("coach_name"),
                feeProgramId,
                rs.getBigDecimal("mhsaa_credit_pct_min"),
                rs.getBigDecimal("min_gpa"),
                rs.getBoolean("requires_physical"),
                rs.getBoolean("active"),
                rs.getInt("active_roster_count"),
                fromUtcTimestamp(rs.getTimestamp("created_at")),
                fromUtcTimestamp(rs.getTimestamp("updated_at")));
    }

    private static RosterMemberRow mapRosterMemberRow(
            ResultSet rs, SchoolYearBounds syBounds, LocalDate evalDate) throws SQLException {
        LocalDate examDate = readLocalDate(rs, "physical_exam_date");
        LocalDate storedExpiry = readLocalDate(rs, "physical_expires_on");
        LocalDate concAck = readLocalDate(rs, "concussion_ack_on");
        LocalDate parentConsent = readLocalDate(rs, "parent_consent_on");
        LocalDate effectiveExpiry = storedExpiry != null
                ? storedExpiry
                : computeMhsaaPhysicalExpiration(examDate, syBounds.startsOn(), syBounds.endsOn());
        String derivedClearance = deriveClearanceStatus(
                examDate, effectiveExpiry, concAck, parentConsent,
                syBounds.startsOn(), syBounds.endsOn(), evalDate);

        return new RosterMemberRow(
                rs.getLong("id"),
                rs.getLong("team_id"),
                rs.getLong("student_id"),
                rs.getString("student_sis_id"),
                rs.getString("student_name"),
                rs.getString("grade_level"),
                rs.getString("roster_status"),
                readLocalDate(rs, "joined_on"),
                readLocalDate(rs, "left_on"),
                rs.getString("jersey_number"),
                rs.getString("notes"),
                derivedClearance,
                effectiveExpiry,
                rs.getInt("fee_cleared") == 1,
                rs.getString("latest_eligibility_status"),
                fromUtcTimestamp(rs.getTimestamp("created_at")),
                fromUtcTimestamp(rs.getTimestamp("updated_at")));
    }

    private static AthleticClearanceRow mapClearanceRow(
            ResultSet rs, SchoolYearBounds syBounds, LocalDate evalDate) throws SQLException {
        LocalDate examDate = readLocalDate(rs, "physical_exam_date");
        LocalDate storedExpiry = readLocalDate(rs, "physical_expires_on");
        LocalDate concAck = readLocalDate(rs, "concussion_ack_on");
        LocalDate parentConsent = readLocalDate(rs, "parent_consent_on");
        LocalDate effectiveExpiry = storedExpiry != null
                ? storedExpiry
                : computeMhsaaPhysicalExpiration(examDate, syBounds.startsOn(), syBounds.endsOn());
        String derivedStatus = deriveClearanceStatus(
                examDate, effectiveExpiry, concAck, parentConsent,
                syBounds.startsOn(), syBounds.endsOn(), evalDate);

        Long verifiedByUserId = readNullableLong(rs, "verified_by_user_id");
        Timestamp verifiedTs = rs.getTimestamp("verified_at");
        Timestamp createdTs = rs.getTimestamp("created_at");
        Timestamp updatedTs = rs.getTimestamp("updated_at");

        return new AthleticClearanceRow(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getString("student_sis_id"),
                rs.getString("student_name"),
                rs.getString("grade_level"),
                rs.getLong("school_year_id"),
                rs.getString("school_year_name"),
                examDate,
                effectiveExpiry,
                concAck,
                parentConsent,
                derivedStatus,
                verifiedByUserId,
                rs.getString("verified_by_name"),
                fromUtcTimestamp(verifiedTs),
                fromUtcTimestamp(createdTs),
                fromUtcTimestamp(updatedTs));
    }

    private static void validateOptionalFeeProgram(JdbcClient jdbc, Long feeAthleticProgramId, long schoolId) {
        if (feeAthleticProgramId == null) {
            return;
        }
        Integer found = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.fee_athletic_programs
                        WHERE id = ? AND school_id = ?
                        """)
                .params(feeAthleticProgramId, schoolId)
                .query(Integer.class)
                .single();
        if (found == null || found == 0) {
            throw new IllegalArgumentException(
                    "Linked fee athletic program " + feeAthleticProgramId + " was not found for school " + schoolId + ".");
        }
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

    static List<String> parseReasonCodes(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = JSON.readValue(json, STRING_LIST);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (JacksonException e) {
            return List.of();
        }
    }

    private static BigDecimal validateCreditPctMin(BigDecimal value) {
        BigDecimal effective = value == null ? DEFAULT_MHSAA_CREDIT_PCT_MIN : value.setScale(2, RoundingMode.HALF_UP);
        if (effective.signum() < 0 || effective.compareTo(HUNDRED) > 0) {
            throw new IllegalArgumentException("mhsaaCreditPctMin must be between 0.00 and 100.00.");
        }
        return effective;
    }

    private static BigDecimal validateMinGpa(BigDecimal value) {
        BigDecimal effective = value == null ? DEFAULT_MIN_GPA : value.setScale(3, RoundingMode.HALF_UP);
        if (effective.signum() < 0 || effective.compareTo(MAX_GPA) > 0) {
            throw new IllegalArgumentException("minGpa must be between 0.000 and 5.000.");
        }
        return effective;
    }

    private static String normalizeAllowed(String raw, java.util.Set<String> allowed, String label) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(label + " is required.");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(normalized)) {
            throw new IllegalArgumentException("Unsupported " + label + ": " + raw);
        }
        return normalized;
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

    private static Long readNullableLong(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    private static LocalDate readLocalDate(ResultSet rs, String column) throws SQLException {
        Date d = rs.getDate(column);
        return d == null ? null : d.toLocalDate();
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

    private static String teamSchoolLockKey(long schoolId) {
        return "athletics:teams:" + schoolId;
    }

    private static String teamRosterLockKey(long teamId) {
        return "athletics:roster:" + teamId;
    }

    private static <T> T runAudited(DataSource ds, long actorUserId, Supplier<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new IllegalStateException("Audited athletics transaction failed.", e);
        }
    }
}
