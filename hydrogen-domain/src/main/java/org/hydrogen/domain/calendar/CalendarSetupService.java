package org.hydrogen.domain.calendar;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.calendar.CalendarSetupModels.BuildingInstructionalCompliance;
import org.hydrogen.domain.calendar.CalendarSetupModels.CalendarDayRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.ComplianceStatus;
import org.hydrogen.domain.calendar.CalendarSetupModels.CreateSchoolYearCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.CreateTermCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.DistrictCalendarPolicy;
import org.hydrogen.domain.calendar.CalendarSetupModels.GenerateCalendarCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.GenerateCalendarResult;
import org.hydrogen.domain.calendar.CalendarSetupModels.MarkSnowDaysCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.SchoolOption;
import org.hydrogen.domain.calendar.CalendarSetupModels.SchoolYearRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.TermRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.UpdateCalendarPolicyCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.UpdateSchoolYearCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.UpdateTermCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.UpsertCalendarDayCommand;
import org.hydrogen.domain.roles.RowVersions;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * District Calendar, School Years, Terms, Michigan Statutory Policy, Snow-Day / Waiver Management,
 * and Deterministic 180-Day / 1,098-Hour / 6+3 Forgiven-Day Compliance Calculator ({@code V040}).
 */
public class CalendarSetupService {

    private static final String LOCK_SCHOOL_YEARS = "calendar:school-years";
    private static final String LOCK_POLICY = "calendar:policy";
    private static final String LOCK_DAYS_PREFIX = "calendar:days:";

    private static final BigDecimal ZERO_TWO = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
    private static final BigDecimal HUNDRED = new BigDecimal("100.00");
    private static final BigDecimal MAX_REQUIRED_HOURS = new BigDecimal("5000.00");
    private static final BigDecimal SIXTY = BigDecimal.valueOf(60);

    /** Michigan MCL 380.1284 / MCL 388.1701(3),(4),(10) statutory floors and caps. */
    public static final int STATUTORY_MIN_INSTRUCTIONAL_DAYS = 180;
    public static final BigDecimal STATUTORY_MIN_INSTRUCTIONAL_HOURS = new BigDecimal("1098.00");
    public static final BigDecimal STATUTORY_MIN_DAILY_ATTENDANCE_PCT = new BigDecimal("75.00");
    public static final int STATUTORY_MAX_FORGIVEN_DAYS = 6;
    public static final int STATUTORY_MAX_WAIVER_DAYS = 3;
    public static final int MAX_COUNTED_PD_MINUTES = 2280; // 38 hours per MCL 388.1701(10)
    public static final int MIN_FULL_PD_DAY_MINUTES = 300; // 5 hours minimum for a full PD day
    public static final BigDecimal MIN_PD_TEACHER_ATTENDANCE_PCT = new BigDecimal("75.00");

    private final CalendarAccessService accessService;
    private final AppLockService appLock;
    private final ZoneId districtZone;

    public CalendarSetupService(
            CalendarAccessService accessService, AppLockService appLock, String districtTimeZone) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.appLock = appLock != null ? appLock : new AppLockService();
        String tz = districtTimeZone == null || districtTimeZone.isBlank() ? "America/Detroit" : districtTimeZone.trim();
        this.districtZone = ZoneId.of(tz);
    }

    public ZoneId districtZone() {
        return districtZone;
    }

    public LocalDate todayInDistrict() {
        return LocalDate.now(districtZone);
    }

    // ---- Schools --------------------------------------------------------------------------------------------

    public List<SchoolOption> listActiveSchools(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, name, state_school_code, active
                        FROM dbo.schools
                        WHERE active = 1
                        ORDER BY name ASC, id ASC
                        """)
                .query((rs, n) -> new SchoolOption(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getString("state_school_code"),
                        rs.getBoolean("active")))
                .list();
    }

    // ---- School Years ---------------------------------------------------------------------------------------

    public List<SchoolYearRecord> listSchoolYears(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, name, starts_on, ends_on, is_current, created_at, updated_at
                        FROM dbo.school_years
                        ORDER BY is_current DESC, starts_on DESC, id DESC
                        """)
                .query((rs, n) -> mapSchoolYear(rs))
                .list();
    }

    public Optional<SchoolYearRecord> findSchoolYear(DataSource ds, long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, name, starts_on, ends_on, is_current, created_at, updated_at
                        FROM dbo.school_years
                        WHERE id = ?
                        """)
                .param(schoolYearId)
                .query((rs, n) -> mapSchoolYear(rs))
                .optional();
    }

    public SchoolYearRecord createSchoolYear(DataSource ds, long actorUserId, CreateSchoolYearCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requireDistrictCalendarManage(ds, actorUserId);

        String name = CalendarSetupModels.requireNonBlank(cmd.name(), "School year label");
        if (name.length() > 20) {
            throw new CalendarValidationException("School year label must be 20 characters or fewer.");
        }
        LocalDate startsOn = CalendarSetupModels.requireNotNull(cmd.startsOn(), "Start date");
        LocalDate endsOn = CalendarSetupModels.requireNotNull(cmd.endsOn(), "End date");
        if (!endsOn.isAfter(startsOn)) {
            throw new CalendarValidationException("School year end date must be after start date.");
        }

        return withLockAndActor(ds, LOCK_SCHOOL_YEARS, actorUserId, jdbc -> {
            Integer existing = jdbc.sql("SELECT COUNT(*) FROM dbo.school_years WHERE name = ?")
                    .param(name).query(Integer.class).single();
            if (existing != null && existing > 0) {
                throw new CalendarConflictException("School year '" + name + "' already exists.");
            }
            if (cmd.setCurrent()) {
                jdbc.sql("UPDATE dbo.school_years SET is_current = 0, updated_at = SYSUTCDATETIME() WHERE is_current = 1")
                        .update();
            }
            long id = jdbc.sql("""
                            INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                            VALUES (?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                    .params(name, Date.valueOf(startsOn), Date.valueOf(endsOn), cmd.setCurrent())
                    .query(Long.class)
                    .single();
            return findSchoolYear(jdbc, id);
        });
    }

    public SchoolYearRecord updateSchoolYear(DataSource ds, long actorUserId, UpdateSchoolYearCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requireDistrictCalendarManage(ds, actorUserId);

        String name = CalendarSetupModels.requireNonBlank(cmd.name(), "School year label");
        if (name.length() > 20) {
            throw new CalendarValidationException("School year label must be 20 characters or fewer.");
        }
        LocalDate startsOn = CalendarSetupModels.requireNotNull(cmd.startsOn(), "Start date");
        LocalDate endsOn = CalendarSetupModels.requireNotNull(cmd.endsOn(), "End date");
        if (!endsOn.isAfter(startsOn)) {
            throw new CalendarValidationException("School year end date must be after start date.");
        }

        return withLockAndActor(ds, LOCK_SCHOOL_YEARS, actorUserId, jdbc -> {
            findSchoolYear(jdbc, cmd.id());
            Integer dup = jdbc.sql("SELECT COUNT(*) FROM dbo.school_years WHERE name = ? AND id <> ?")
                    .params(name, cmd.id()).query(Integer.class).single();
            if (dup != null && dup > 0) {
                throw new CalendarConflictException("School year '" + name + "' already exists.");
            }
            jdbc.sql("""
                            UPDATE dbo.school_years
                            SET name = ?, starts_on = ?, ends_on = ?, updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                    .params(name, Date.valueOf(startsOn), Date.valueOf(endsOn), cmd.id())
                    .update();
            return findSchoolYear(jdbc, cmd.id());
        });
    }

    public SchoolYearRecord setCurrentSchoolYear(DataSource ds, long actorUserId, long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requireDistrictCalendarManage(ds, actorUserId);

        return withLockAndActor(ds, LOCK_SCHOOL_YEARS, actorUserId, jdbc -> {
            findSchoolYear(jdbc, schoolYearId);
            jdbc.sql("UPDATE dbo.school_years SET is_current = 0, updated_at = SYSUTCDATETIME() WHERE is_current = 1 AND id <> ?")
                    .param(schoolYearId)
                    .update();
            jdbc.sql("UPDATE dbo.school_years SET is_current = 1, updated_at = SYSUTCDATETIME() WHERE id = ?")
                    .param(schoolYearId)
                    .update();
            return findSchoolYear(jdbc, schoolYearId);
        });
    }

    // ---- Terms ----------------------------------------------------------------------------------------------

    public List<TermRecord> listTerms(DataSource ds, Long schoolYearId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        StringBuilder sql = new StringBuilder("""
                SELECT t.id, t.school_year_id, sy.name AS school_year_name,
                       t.school_id, s.name AS school_name,
                       t.name, t.code, t.term_kind, t.starts_on, t.ends_on, t.is_current,
                       t.created_at, t.updated_at
                FROM dbo.terms AS t
                JOIN dbo.school_years AS sy ON sy.id = t.school_year_id
                LEFT JOIN dbo.schools AS s ON s.id = t.school_id
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        if (schoolYearId != null) {
            sql.append(" AND t.school_year_id = ?");
            params.add(schoolYearId);
        }
        if (schoolId != null) {
            sql.append(" AND (t.school_id IS NULL OR t.school_id = ?)");
            params.add(schoolId);
        }
        sql.append(" ORDER BY sy.starts_on DESC, t.starts_on ASC, t.id ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapTerm(rs))
                .list();
    }

    public TermRecord createTerm(DataSource ds, long actorUserId, CreateTermCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requireCalendarManage(ds, actorUserId, cmd.schoolId());

        String name = CalendarSetupModels.requireNonBlank(cmd.name(), "Term name");
        if (name.length() > 100) {
            throw new CalendarValidationException("Term name must be 100 characters or fewer.");
        }
        String code = CalendarSetupModels.trimToNull(cmd.code());
        if (code != null && code.length() > 20) {
            throw new CalendarValidationException("Term code must be 20 characters or fewer.");
        }
        String termKind = normalizeTermKind(cmd.termKind());
        LocalDate startsOn = CalendarSetupModels.requireNotNull(cmd.startsOn(), "Start date");
        LocalDate endsOn = CalendarSetupModels.requireNotNull(cmd.endsOn(), "End date");
        if (endsOn.isBefore(startsOn)) {
            throw new CalendarValidationException("Term end date must be on or after start date.");
        }

        return withLockAndActor(ds, LOCK_DAYS_PREFIX + cmd.schoolYearId(), actorUserId, jdbc -> {
            SchoolYearRecord sy = findSchoolYear(jdbc, cmd.schoolYearId());
            if (startsOn.isBefore(sy.startsOn()) || endsOn.isAfter(sy.endsOn())) {
                throw new CalendarValidationException(
                        "Term dates (" + startsOn + " to " + endsOn + ") must fall within school year "
                                + sy.name() + " (" + sy.startsOn() + " to " + sy.endsOn() + ").");
            }
            if (cmd.schoolId() != null) {
                requireSchoolExists(jdbc, cmd.schoolId());
            }
            long id = jdbc.sql("""
                            INSERT INTO dbo.terms (school_year_id, school_id, name, code, term_kind, starts_on, ends_on, is_current)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                    .params(cmd.schoolYearId(), cmd.schoolId(), name, code, termKind,
                            Date.valueOf(startsOn), Date.valueOf(endsOn), cmd.current())
                    .query(Long.class)
                    .single();
            return findTerm(jdbc, id);
        });
    }

    public TermRecord updateTerm(DataSource ds, long actorUserId, UpdateTermCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");

        TermRecord existing = findTerm(JdbcClient.create(ds), cmd.id());
        accessService.requireCalendarManage(ds, actorUserId, existing.schoolId());

        String name = CalendarSetupModels.requireNonBlank(cmd.name(), "Term name");
        if (name.length() > 100) {
            throw new CalendarValidationException("Term name must be 100 characters or fewer.");
        }
        String code = CalendarSetupModels.trimToNull(cmd.code());
        if (code != null && code.length() > 20) {
            throw new CalendarValidationException("Term code must be 20 characters or fewer.");
        }
        String termKind = normalizeTermKind(cmd.termKind());
        LocalDate startsOn = CalendarSetupModels.requireNotNull(cmd.startsOn(), "Start date");
        LocalDate endsOn = CalendarSetupModels.requireNotNull(cmd.endsOn(), "End date");
        if (endsOn.isBefore(startsOn)) {
            throw new CalendarValidationException("Term end date must be on or after start date.");
        }

        return withLockAndActor(ds, LOCK_DAYS_PREFIX + existing.schoolYearId(), actorUserId, jdbc -> {
            SchoolYearRecord sy = findSchoolYear(jdbc, existing.schoolYearId());
            if (startsOn.isBefore(sy.startsOn()) || endsOn.isAfter(sy.endsOn())) {
                throw new CalendarValidationException(
                        "Term dates (" + startsOn + " to " + endsOn + ") must fall within school year "
                                + sy.name() + " (" + sy.startsOn() + " to " + sy.endsOn() + ").");
            }
            jdbc.sql("""
                            UPDATE dbo.terms
                            SET name = ?, code = ?, term_kind = ?, starts_on = ?, ends_on = ?, is_current = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                    .params(name, code, termKind, Date.valueOf(startsOn), Date.valueOf(endsOn), cmd.current(), cmd.id())
                    .update();
            return findTerm(jdbc, cmd.id());
        });
    }

    public void deleteTerm(DataSource ds, long actorUserId, long termId) {
        Objects.requireNonNull(ds, "ds");
        TermRecord existing = findTerm(JdbcClient.create(ds), termId);
        accessService.requireCalendarManage(ds, actorUserId, existing.schoolId());

        withLockAndActor(ds, LOCK_DAYS_PREFIX + existing.schoolYearId(), actorUserId, jdbc -> {
            int sections = count(jdbc, "SELECT COUNT(*) FROM dbo.sections WHERE term_id = ?", termId);
            int periods = count(jdbc, "SELECT COUNT(*) FROM dbo.grading_periods WHERE term_id = ?", termId);
            if (sections > 0 || periods > 0) {
                throw new CalendarConflictException(
                        "Term '" + existing.name() + "' cannot be deleted while referenced by "
                                + sections + " section(s) or " + periods + " grading period(s).");
            }
            try {
                int deleted = jdbc.sql("DELETE FROM dbo.terms WHERE id = ?").param(termId).update();
                if (deleted == 0) {
                    throw new CalendarNotFoundException("Term " + termId + " not found.");
                }
            } catch (DataAccessException ex) {
                if (isSqlError(ex, 547)) {
                    throw new CalendarConflictException(
                            "Term '" + existing.name() + "' is still referenced by scheduling or fee records.");
                }
                throw ex;
            }
            return null;
        });
    }

    // ---- District Calendar Policy ---------------------------------------------------------------------------

    public DistrictCalendarPolicy getPolicy(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT required_instructional_days, required_instructional_hours,
                               max_forgiven_days, max_waiver_days, min_daily_attendance_pct,
                               default_full_day_minutes, default_half_day_minutes,
                               updated_by_user_id, row_version, updated_at
                        FROM dbo.district_calendar_policies
                        WHERE id = 1
                        """)
                .query((rs, n) -> mapPolicy(rs))
                .optional()
                .orElseGet(() -> new DistrictCalendarPolicy(
                        180,
                        new BigDecimal("1098.00"),
                        6,
                        3,
                        new BigDecimal("75.00"),
                        375,
                        185,
                        null,
                        "",
                        null));
    }

    public DistrictCalendarPolicy updatePolicy(DataSource ds, long actorUserId, UpdateCalendarPolicyCommand cmd) {
        return updatePolicy(ds, actorUserId, cmd, null);
    }

    /**
     * Updates district calendar compliance policy, enforcing Michigan MCL 380.1284 / MCL 388.1701 statutory
     * floors ({@code >= 180} days, {@code >= 1,098.00} hours, {@code >= 75.00%} daily attendance, {@code <= 6}
     * forgiven weather days, {@code <= 3} MDE waiver days) unless a non-blank {@code mdeWaiverReference} is supplied.
     */
    public DistrictCalendarPolicy updatePolicy(
            DataSource ds, long actorUserId, UpdateCalendarPolicyCommand cmd, String mdeWaiverReference) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requireDistrictCalendarManage(ds, actorUserId);

        boolean hasMdeWaiver = mdeWaiverReference != null && !mdeWaiverReference.isBlank();

        if (cmd.requiredInstructionalDays() < 1 || cmd.requiredInstructionalDays() > 365) {
            throw new CalendarValidationException("Required instructional days must be between 1 and 365.");
        }
        if (!hasMdeWaiver && cmd.requiredInstructionalDays() < STATUTORY_MIN_INSTRUCTIONAL_DAYS) {
            throw new CalendarValidationException(
                    "Michigan MCL 380.1284 requires at least 180 instructional days unless an MDE waiver reference is documented.");
        }
        BigDecimal reqHours = CalendarSetupModels.requireNotNull(cmd.requiredInstructionalHours(), "Required hours")
                .setScale(2, RoundingMode.HALF_UP);
        if (reqHours.signum() < 0 || reqHours.compareTo(MAX_REQUIRED_HOURS) > 0) {
            throw new CalendarValidationException("Required instructional hours must be between 0.00 and 5000.00.");
        }
        if (!hasMdeWaiver && reqHours.compareTo(STATUTORY_MIN_INSTRUCTIONAL_HOURS) < 0) {
            throw new CalendarValidationException(
                    "Michigan MCL 388.1701 requires at least 1,098.00 instructional hours unless an MDE waiver reference is documented.");
        }
        if (cmd.maxForgivenDays() < 0 || cmd.maxForgivenDays() > 30) {
            throw new CalendarValidationException("Maximum forgiven weather days must be between 0 and 30.");
        }
        if (!hasMdeWaiver && cmd.maxForgivenDays() > STATUTORY_MAX_FORGIVEN_DAYS) {
            throw new CalendarValidationException(
                    "Michigan MCL 388.1701(4) caps automatic forgiven weather days at 6 unless an MDE waiver reference is documented.");
        }
        if (cmd.maxWaiverDays() < 0 || cmd.maxWaiverDays() > 30) {
            throw new CalendarValidationException("Maximum MDE waiver days must be between 0 and 30.");
        }
        if (!hasMdeWaiver && cmd.maxWaiverDays() > STATUTORY_MAX_WAIVER_DAYS) {
            throw new CalendarValidationException(
                    "Michigan MCL 388.1701(4) caps additional MDE waiver days at 3 unless an MDE waiver reference is documented.");
        }
        BigDecimal minAtt = CalendarSetupModels.requireNotNull(cmd.minDailyAttendancePct(), "Minimum attendance %")
                .setScale(2, RoundingMode.HALF_UP);
        if (minAtt.signum() < 0 || minAtt.compareTo(HUNDRED) > 0) {
            throw new CalendarValidationException("Minimum daily attendance percentage must be between 0.00 and 100.00.");
        }
        if (!hasMdeWaiver && minAtt.compareTo(STATUTORY_MIN_DAILY_ATTENDANCE_PCT) < 0) {
            throw new CalendarValidationException(
                    "Michigan MCL 388.1701(3) requires at least 75.00% daily attendance unless an MDE waiver reference is documented.");
        }
        if (cmd.defaultFullDayMinutes() < 60 || cmd.defaultFullDayMinutes() > 1440) {
            throw new CalendarValidationException("Default full-day minutes must be between 60 and 1440.");
        }
        if (cmd.defaultHalfDayMinutes() < 30 || cmd.defaultHalfDayMinutes() > 720) {
            throw new CalendarValidationException("Default half-day minutes must be between 30 and 720.");
        }

        byte[] expectedVersion;
        if (cmd.rowVersionHex() == null || cmd.rowVersionHex().isBlank()) {
            throw new CalendarValidationException("Policy version marker is missing. Reload the page and try again.");
        }
        try {
            expectedVersion = RowVersions.fromHex(cmd.rowVersionHex());
        } catch (IllegalArgumentException e) {
            throw new CalendarValidationException("Policy version marker is invalid. Reload the page and try again.");
        }

        return withLockAndActor(ds, LOCK_POLICY, actorUserId, jdbc -> {
            int updated = jdbc.sql("""
                            UPDATE dbo.district_calendar_policies
                            SET required_instructional_days = ?,
                                required_instructional_hours = ?,
                                max_forgiven_days = ?,
                                max_waiver_days = ?,
                                min_daily_attendance_pct = ?,
                                default_full_day_minutes = ?,
                                default_half_day_minutes = ?,
                                updated_by_user_id = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = 1 AND row_version = ?
                            """)
                    .params(cmd.requiredInstructionalDays(),
                            reqHours,
                            cmd.maxForgivenDays(),
                            cmd.maxWaiverDays(),
                            minAtt,
                            cmd.defaultFullDayMinutes(),
                            cmd.defaultHalfDayMinutes(),
                            actorUserId,
                            expectedVersion)
                    .update();
            if (updated == 0) {
                throw new CalendarConflictException(
                        "Calendar policy was updated by another administrator. Reload the page to review the latest values.");
            }
            return getPolicy(ds);
        });
    }

    // ---- Calendar Days (Read, Bulk Generate, Upsert, Snow-Day / Waiver) ------------------------------------

    /**
     * Loads effective calendar days in {@code [fromDate, toDate]} for a school year. When {@code schoolId} is
     * non-null, building-specific overrides supersede district-wide ({@code school_id IS NULL}) rows on the same date.
     */
    public Map<LocalDate, CalendarDayRecord> loadEffectiveCalendarDays(
            DataSource ds, long schoolYearId, Long schoolId, LocalDate fromDate, LocalDate toDate) {
        Objects.requireNonNull(ds, "ds");
        StringBuilder sql = new StringBuilder("""
                SELECT id, school_year_id, school_id, calendar_date, day_type, rotation, label,
                       instructional_minutes, forgiven_reason, waiver_approved_on,
                       attendance_pct_snapshot, updated_at
                FROM dbo.calendar_days
                WHERE school_year_id = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(schoolYearId);
        if (schoolId == null) {
            sql.append(" AND school_id IS NULL");
        } else {
            sql.append(" AND (school_id IS NULL OR school_id = ?)");
            params.add(schoolId);
        }
        if (fromDate != null) {
            sql.append(" AND calendar_date >= ?");
            params.add(Date.valueOf(fromDate));
        }
        if (toDate != null) {
            sql.append(" AND calendar_date <= ?");
            params.add(Date.valueOf(toDate));
        }
        sql.append(" ORDER BY calendar_date ASC, CASE WHEN school_id IS NULL THEN 0 ELSE 1 END ASC");

        List<CalendarDayRecord> rows = JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapCalendarDay(rs))
                .list();

        Map<LocalDate, CalendarDayRecord> effective = new TreeMap<>();
        for (CalendarDayRecord row : rows) {
            effective.put(row.calendarDate(), row);
        }
        return effective;
    }

    public GenerateCalendarResult generateWeekdayCalendarDays(
            DataSource ds, long actorUserId, GenerateCalendarCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requireCalendarManage(ds, actorUserId, cmd.schoolId());

        LocalDate startsOn = CalendarSetupModels.requireNotNull(cmd.startsOn(), "Start date");
        LocalDate endsOn = CalendarSetupModels.requireNotNull(cmd.endsOn(), "End date");
        if (endsOn.isBefore(startsOn)) {
            throw new CalendarValidationException("End date must be on or after start date.");
        }

        return withLockAndActor(ds, LOCK_DAYS_PREFIX + cmd.schoolYearId(), actorUserId, jdbc -> {
            SchoolYearRecord sy = findSchoolYear(jdbc, cmd.schoolYearId());
            if (startsOn.isBefore(sy.startsOn()) || endsOn.isAfter(sy.endsOn())) {
                throw new CalendarValidationException(
                        "Generated dates must fall within school year " + sy.name()
                                + " (" + sy.startsOn() + " to " + sy.endsOn() + ").");
            }
            if (cmd.schoolId() != null) {
                requireSchoolExists(jdbc, cmd.schoolId());
            }
            DistrictCalendarPolicy policy = getPolicy(ds);
            int defaultMins = cmd.defaultFullDayMinutes() != null
                    ? cmd.defaultFullDayMinutes()
                    : policy.defaultFullDayMinutes();
            if (defaultMins < 0 || defaultMins > 1440) {
                throw new CalendarValidationException("Instructional minutes must be between 0 and 1440.");
            }

            Map<LocalDate, CalendarDayRecord> existing = loadScopedDaysInTx(jdbc, cmd.schoolYearId(), cmd.schoolId(), startsOn, endsOn);
            int inserted = 0;
            int updated = 0;
            int skipped = 0;

            for (LocalDate d = startsOn; !d.isAfter(endsOn); d = d.plusDays(1)) {
                DayOfWeek dow = d.getDayOfWeek();
                if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) {
                    continue;
                }
                CalendarDayRecord prev = existing.get(d);
                if (prev == null) {
                    jdbc.sql("""
                                    INSERT INTO dbo.calendar_days
                                        (school_year_id, school_id, calendar_date, day_type, instructional_minutes)
                                    VALUES (?, ?, ?, N'instructional', ?)
                                    """)
                            .params(cmd.schoolYearId(), cmd.schoolId(), Date.valueOf(d), defaultMins)
                            .update();
                    inserted++;
                } else if (cmd.overwriteExisting()
                        && !"forgiven_weather".equals(prev.dayType())
                        && !"forgiven_waiver".equals(prev.dayType())) {
                    jdbc.sql("""
                                    UPDATE dbo.calendar_days
                                    SET day_type = N'instructional',
                                        instructional_minutes = ?,
                                        forgiven_reason = NULL,
                                        waiver_approved_on = NULL,
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                            .params(defaultMins, prev.id())
                            .update();
                    updated++;
                } else {
                    skipped++;
                }
            }
            return new GenerateCalendarResult(inserted, updated, skipped);
        });
    }

    public CalendarDayRecord upsertCalendarDay(DataSource ds, long actorUserId, UpsertCalendarDayCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requireCalendarManage(ds, actorUserId, cmd.schoolId());

        LocalDate date = CalendarSetupModels.requireNotNull(cmd.calendarDate(), "Calendar date");
        String dayType = normalizeDayType(cmd.dayType());
        if ("forgiven_waiver".equals(dayType) && cmd.waiverApprovedOn() == null) {
            throw new CalendarValidationException("MDE waiver approval date is required for forgiven waiver days.");
        }
        LocalDate waiverDate = "forgiven_waiver".equals(dayType) ? cmd.waiverApprovedOn() : null;
        if (cmd.instructionalMinutes() != null && (cmd.instructionalMinutes() < 0 || cmd.instructionalMinutes() > 1440)) {
            throw new CalendarValidationException("Instructional minutes must be between 0 and 1440.");
        }
        BigDecimal attPct = cmd.attendancePctSnapshot() == null
                ? null
                : cmd.attendancePctSnapshot().setScale(2, RoundingMode.HALF_UP);
        if (attPct != null && (attPct.signum() < 0 || attPct.compareTo(HUNDRED) > 0)) {
            throw new CalendarValidationException("Attendance percentage snapshot must be between 0.00 and 100.00.");
        }

        String rotation = CalendarSetupModels.trimToNull(cmd.rotation());
        if (rotation != null && rotation.length() > 10) {
            throw new CalendarValidationException("Rotation code must be 10 characters or fewer.");
        }
        String label = CalendarSetupModels.trimToNull(cmd.label());
        if (label != null && label.length() > 200) {
            throw new CalendarValidationException("Day label must be 200 characters or fewer.");
        }
        String reason = CalendarSetupModels.trimToNull(cmd.forgivenReason());
        if (reason != null && reason.length() > 200) {
            throw new CalendarValidationException("Reason must be 200 characters or fewer.");
        }

        return withLockAndActor(ds, LOCK_DAYS_PREFIX + cmd.schoolYearId(), actorUserId, jdbc -> {
            SchoolYearRecord sy = findSchoolYear(jdbc, cmd.schoolYearId());
            if (date.isBefore(sy.startsOn()) || date.isAfter(sy.endsOn())) {
                throw new CalendarValidationException(
                        "Date " + date + " must fall within school year " + sy.name()
                                + " (" + sy.startsOn() + " to " + sy.endsOn() + ").");
            }
            if (cmd.schoolId() != null) {
                requireSchoolExists(jdbc, cmd.schoolId());
            }
            DistrictCalendarPolicy policy = getPolicy(ds);
            Integer minutes = cmd.instructionalMinutes();
            if (minutes == null) {
                minutes = defaultMinutesForDayType(dayType, policy);
            }
            return upsertSingleDayInTx(
                    jdbc, cmd.schoolYearId(), cmd.schoolId(), date, dayType, rotation, label,
                    minutes, reason, waiverDate, attPct);
        });
    }

    /**
     * Marks one or more dates as {@code forgiven_weather} or {@code forgiven_waiver} atomically inside
     * {@code calendar:days:<schoolYearId>}. Defaults {@code instructional_minutes} to the district's
     * {@code defaultFullDayMinutes} so forgiven closures preserve their scheduled instructional hours per MCL 388.1701.
     */
    public List<CalendarDayRecord> markForgivenWeatherDays(
            DataSource ds, long actorUserId, MarkSnowDaysCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requireCalendarManage(ds, actorUserId, cmd.schoolId());

        if (cmd.dates().isEmpty()) {
            throw new CalendarValidationException("At least one date is required.");
        }
        String dayType = normalizeDayType(cmd.dayType());
        if (!"forgiven_weather".equals(dayType) && !"forgiven_waiver".equals(dayType)) {
            throw new CalendarValidationException(
                    "Forgiven day type must be 'forgiven_weather' or 'forgiven_waiver'.");
        }
        if ("forgiven_waiver".equals(dayType) && cmd.waiverApprovedOn() == null) {
            throw new CalendarValidationException("MDE waiver approval date is required for forgiven waiver days.");
        }
        if (cmd.instructionalMinutes() != null && (cmd.instructionalMinutes() < 0 || cmd.instructionalMinutes() > 1440)) {
            throw new CalendarValidationException("Instructional minutes must be between 0 and 1440.");
        }
        String reason = CalendarSetupModels.trimToNull(cmd.forgivenReason());
        if (reason != null && reason.length() > 200) {
            throw new CalendarValidationException("Forgiven reason must be 200 characters or fewer.");
        }

        Set<LocalDate> uniqueDates = new LinkedHashSet<>(cmd.dates());

        return withLockAndActor(ds, LOCK_DAYS_PREFIX + cmd.schoolYearId(), actorUserId, jdbc -> {
            SchoolYearRecord sy = findSchoolYear(jdbc, cmd.schoolYearId());
            if (cmd.schoolId() != null) {
                requireSchoolExists(jdbc, cmd.schoolId());
            }
            DistrictCalendarPolicy policy = getPolicy(ds);
            int minutes = cmd.instructionalMinutes() != null
                    ? cmd.instructionalMinutes()
                    : policy.defaultFullDayMinutes();
            LocalDate waiverDate = "forgiven_waiver".equals(dayType) ? cmd.waiverApprovedOn() : null;

            List<CalendarDayRecord> saved = new ArrayList<>();
            for (LocalDate d : uniqueDates) {
                if (d == null) {
                    continue;
                }
                if (d.isBefore(sy.startsOn()) || d.isAfter(sy.endsOn())) {
                    throw new CalendarValidationException(
                            "Date " + d + " is outside school year " + sy.name()
                                    + " (" + sy.startsOn() + " to " + sy.endsOn() + ").");
                }
                saved.add(upsertSingleDayInTx(
                        jdbc, cmd.schoolYearId(), cmd.schoolId(), d, dayType, null,
                        reason != null ? reason : ("forgiven_waiver".equals(dayType) ? "MDE waiver closure" : "Snow day"),
                        minutes, reason, waiverDate, null));
            }
            return List.copyOf(saved);
        });
    }

    /**
     * Recomputes {@code attendance_pct_snapshot} on {@code dbo.calendar_days} for a building and date from
     * {@code dbo.daily_attendances} ({@code present + half_day_present + tardy} divided by scheduled rows, exact DECIMAL(5,2)).
     */
    public Optional<BigDecimal> refreshAttendanceSnapshot(
            DataSource ds, long actorUserId, long schoolYearId, long schoolId, LocalDate date) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(date, "date");
        accessService.requireCalendarManage(ds, actorUserId, schoolId);

        return withLockAndActor(ds, LOCK_DAYS_PREFIX + schoolYearId, actorUserId, jdbc -> {
            findSchoolYear(jdbc, schoolYearId);
            requireSchoolExists(jdbc, schoolId);

            record Counts(long total, long attended) {}
            Counts counts = jdbc.sql("""
                            SELECT
                                COUNT(*) AS total_rows,
                                SUM(CASE WHEN daily_status IN (N'present', N'half_day_present', N'tardy') THEN 1 ELSE 0 END) AS attended_rows
                            FROM dbo.daily_attendances
                            WHERE home_school_id = ?
                              AND attendance_date = ?
                              AND daily_status <> N'not_in_session'
                            """)
                    .params(schoolId, Date.valueOf(date))
                    .query((rs, n) -> new Counts(rs.getLong("total_rows"), rs.getLong("attended_rows")))
                    .single();
            if (counts.total() <= 0) {
                return Optional.empty();
            }
            BigDecimal pct = BigDecimal.valueOf(counts.attended())
                    .multiply(HUNDRED)
                    .divide(BigDecimal.valueOf(counts.total()), 2, RoundingMode.HALF_UP);

            Optional<CalendarDayRecord> existing = findScopedDay(jdbc, schoolYearId, schoolId, date);
            if (existing.isPresent()) {
                jdbc.sql("""
                                UPDATE dbo.calendar_days
                                SET attendance_pct_snapshot = ?, updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                        .params(pct, existing.get().id())
                        .update();
            } else {
                DistrictCalendarPolicy policy = getPolicy(ds);
                jdbc.sql("""
                                INSERT INTO dbo.calendar_days
                                    (school_year_id, school_id, calendar_date, day_type, instructional_minutes, attendance_pct_snapshot)
                                VALUES (?, ?, ?, N'instructional', ?, ?)
                                """)
                        .params(schoolYearId, schoolId, Date.valueOf(date), policy.defaultFullDayMinutes(), pct)
                        .update();
            }
            return Optional.of(pct);
        });
    }

    /**
     * System-level rollup hook (invoked automatically by {@code DailyAttendanceRollupTask}) that populates
     * {@code dbo.calendar_days.attendance_pct_snapshot} for every building with rolled-up daily attendance on
     * {@code date}, enabling automatic enforcement of Michigan's 75% daily attendance rule ({@code MCL 388.1701(3)}).
     *
     * @return number of building calendar rows updated or inserted
     */
    public int refreshDistrictAttendanceSnapshots(DataSource ds, LocalDate date) {
        return refreshDistrictAttendanceSnapshotsForDate(ds, date);
    }

    /**
     * Static worker entry point for updating {@code dbo.calendar_days.attendance_pct_snapshot} per school on
     * {@code date} from {@code dbo.daily_attendances}.
     */
    public static int refreshDistrictAttendanceSnapshotsForDate(DataSource ds, LocalDate date) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(date, "date");

        JdbcClient jdbc = JdbcClient.create(ds);
        Date sqlDate = Date.valueOf(date);

        Optional<Long> schoolYearIdOpt = jdbc.sql("""
                        SELECT TOP (1) id
                        FROM dbo.school_years
                        WHERE starts_on <= ? AND ends_on >= ?
                        ORDER BY is_current DESC, id DESC
                        """)
                .params(sqlDate, sqlDate)
                .query(Long.class)
                .optional();
        if (schoolYearIdOpt.isEmpty()) {
            schoolYearIdOpt = jdbc.sql("""
                            SELECT TOP (1) id
                            FROM dbo.school_years
                            WHERE is_current = 1
                            ORDER BY id DESC
                            """)
                    .query(Long.class)
                    .optional();
        }
        if (schoolYearIdOpt.isEmpty()) {
            return 0;
        }
        long schoolYearId = schoolYearIdOpt.get();

        record SchoolCounts(long schoolId, long total, long attended) {}
        List<SchoolCounts> schoolCounts = jdbc.sql("""
                        SELECT home_school_id,
                               COUNT(*) AS total_rows,
                               SUM(CASE WHEN daily_status COLLATE DATABASE_DEFAULT IN (N'present', N'half_day_present', N'tardy')
                                        THEN 1 ELSE 0 END) AS attended_rows
                        FROM dbo.daily_attendances
                        WHERE attendance_date = ?
                          AND daily_status COLLATE DATABASE_DEFAULT <> N'not_in_session'
                        GROUP BY home_school_id
                        """)
                .param(sqlDate)
                .query((rs, n) -> new SchoolCounts(
                        rs.getLong("home_school_id"),
                        rs.getLong("total_rows"),
                        rs.getLong("attended_rows")))
                .list();
        if (schoolCounts.isEmpty()) {
            return 0;
        }

        record DistrictDayDefaults(String dayType, Integer minutes) {}
        Optional<DistrictDayDefaults> districtDefault = jdbc.sql("""
                        SELECT TOP (1) day_type, instructional_minutes
                        FROM dbo.calendar_days
                        WHERE school_year_id = ?
                          AND school_id IS NULL
                          AND calendar_date = ?
                        """)
                .params(schoolYearId, sqlDate)
                .query((rs, n) -> {
                    int mins = rs.getInt("instructional_minutes");
                    return new DistrictDayDefaults(rs.getString("day_type"), rs.wasNull() ? null : mins);
                })
                .optional();

        int defaultFullMinutes = jdbc.sql("SELECT default_full_day_minutes FROM dbo.district_calendar_policies WHERE id = 1")
                .query(Integer.class)
                .optional()
                .orElse(375);

        int updated = 0;
        for (SchoolCounts sc : schoolCounts) {
            if (sc.total() <= 0) {
                continue;
            }
            BigDecimal pct = BigDecimal.valueOf(sc.attended())
                    .multiply(HUNDRED)
                    .divide(BigDecimal.valueOf(sc.total()), 2, RoundingMode.HALF_UP);

            Optional<Long> existingId = jdbc.sql("""
                            SELECT TOP (1) id
                            FROM dbo.calendar_days
                            WHERE school_year_id = ?
                              AND school_id = ?
                              AND calendar_date = ?
                            """)
                    .params(schoolYearId, sc.schoolId(), sqlDate)
                    .query(Long.class)
                    .optional();
            if (existingId.isPresent()) {
                jdbc.sql("""
                                UPDATE dbo.calendar_days
                                SET attendance_pct_snapshot = ?, updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                        .params(pct, existingId.get())
                        .update();
            } else {
                String dayType = districtDefault.map(DistrictDayDefaults::dayType).orElse("instructional");
                int minutes = districtDefault.map(DistrictDayDefaults::minutes).orElse(defaultFullMinutes);
                jdbc.sql("""
                                INSERT INTO dbo.calendar_days
                                    (school_year_id, school_id, calendar_date, day_type, instructional_minutes, attendance_pct_snapshot)
                                VALUES (?, ?, ?, ?, ?, ?)
                                """)
                        .params(schoolYearId, sc.schoolId(), sqlDate, dayType, minutes, pct)
                        .update();
            }
            updated++;
        }
        return updated;
    }

    // ---- Michigan 180-Day / 1,098-Hour / 6+3 Forgiven-Day / 75% Compliance Calculator -----------------------

    public BuildingInstructionalCompliance computeBuildingCompliance(
            DataSource ds, long schoolYearId, long schoolId) {
        return computeBuildingCompliance(ds, schoolYearId, schoolId, todayInDistrict());
    }

    public BuildingInstructionalCompliance computeBuildingCompliance(
            DataSource ds, long schoolYearId, long schoolId, LocalDate asOfDate) {
        Objects.requireNonNull(ds, "ds");
        LocalDate effectiveAsOf = asOfDate != null ? asOfDate : todayInDistrict();
        JdbcClient jdbc = JdbcClient.create(ds);
        String schoolName = jdbc.sql("SELECT name FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new CalendarNotFoundException("School " + schoolId + " not found."));
        DistrictCalendarPolicy policy = getPolicy(ds);
        Map<LocalDate, CalendarDayRecord> effectiveDays =
                loadEffectiveCalendarDays(ds, schoolYearId, schoolId, null, null);
        return calculateCompliance(schoolId, schoolName, schoolYearId, policy, effectiveDays, effectiveAsOf);
    }

    public List<BuildingInstructionalCompliance> computeAllBuildingsCompliance(
            DataSource ds, long schoolYearId) {
        return computeAllBuildingsCompliance(ds, schoolYearId, todayInDistrict());
    }

    public List<BuildingInstructionalCompliance> computeAllBuildingsCompliance(
            DataSource ds, long schoolYearId, LocalDate asOfDate) {
        Objects.requireNonNull(ds, "ds");
        LocalDate effectiveAsOf = asOfDate != null ? asOfDate : todayInDistrict();
        List<SchoolOption> schools = listActiveSchools(ds);
        DistrictCalendarPolicy policy = getPolicy(ds);

        // Fetch all rows for the school year in a single query, then resolve per-building overrides in memory.
        List<CalendarDayRecord> allRows = JdbcClient.create(ds)
                .sql("""
                        SELECT id, school_year_id, school_id, calendar_date, day_type, rotation, label,
                               instructional_minutes, forgiven_reason, waiver_approved_on,
                               attendance_pct_snapshot, updated_at
                        FROM dbo.calendar_days
                        WHERE school_year_id = ?
                        ORDER BY calendar_date ASC
                        """)
                .param(schoolYearId)
                .query((rs, n) -> mapCalendarDay(rs))
                .list();

        Map<LocalDate, CalendarDayRecord> districtDays = new TreeMap<>();
        Map<Long, Map<LocalDate, CalendarDayRecord>> bySchool = new LinkedHashMap<>();
        for (CalendarDayRecord row : allRows) {
            if (row.schoolId() == null) {
                districtDays.put(row.calendarDate(), row);
            } else {
                bySchool.computeIfAbsent(row.schoolId(), k -> new TreeMap<>()).put(row.calendarDate(), row);
            }
        }

        List<BuildingInstructionalCompliance> out = new ArrayList<>(schools.size());
        for (SchoolOption school : schools) {
            Map<LocalDate, CalendarDayRecord> effective = new TreeMap<>(districtDays);
            Map<LocalDate, CalendarDayRecord> overrides = bySchool.get(school.id());
            if (overrides != null) {
                effective.putAll(overrides);
            }
            out.add(calculateCompliance(
                    school.id(), school.name(), schoolYearId, policy, effective, effectiveAsOf));
        }
        return List.copyOf(out);
    }

    /**
     * Pure deterministic Michigan MCL 380.1284 / MCL 388.1701 compliance calculation using exact {@link BigDecimal}.
     */
    public static BuildingInstructionalCompliance calculateCompliance(
            long schoolId,
            String schoolName,
            long schoolYearId,
            DistrictCalendarPolicy policy,
            Map<LocalDate, CalendarDayRecord> effectiveDays,
            LocalDate asOfDate) {
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(effectiveDays, "effectiveDays");
        LocalDate cutoff = Objects.requireNonNull(asOfDate, "asOfDate");

        Map<LocalDate, CalendarDayRecord> sorted = effectiveDays instanceof TreeMap<?, ?>
                ? effectiveDays
                : new TreeMap<>(effectiveDays);

        int scheduledInstructionalDays = 0;
        int completedInstructionalDays = 0;
        int forgivenWeatherDaysUsed = 0;
        int forgivenWeatherCounted = 0;
        int forgivenWeatherDaysExcess = 0;
        int forgivenWaiverDaysUsed = 0;
        int forgivenWaiverCounted = 0;
        int forgivenWaiverDaysExcess = 0;
        int pdCountedDays = 0;
        long pdCountedMinutesUsed = 0L;
        int daysBelowAttendanceThreshold = 0;
        int projectedTotalDays = 0;
        long totalCountableMinutes = 0L;

        for (CalendarDayRecord day : sorted.values()) {
            String type = day.dayType();
            int resolvedMinutes = day.instructionalMinutes() != null
                    ? day.instructionalMinutes()
                    : defaultMinutesForDayType(type, policy);

            switch (type) {
                case "instructional", "half_day", "count_day", "delayed_start", "early_release_weather" -> {
                    scheduledInstructionalDays++;
                    boolean isPastOrToday = !day.calendarDate().isAfter(cutoff);
                    boolean belowThreshold = isPastOrToday
                            && day.attendancePctSnapshot() != null
                            && day.attendancePctSnapshot().compareTo(policy.minDailyAttendancePct()) < 0;
                    if (belowThreshold) {
                        daysBelowAttendanceThreshold++;
                    } else {
                        if (isPastOrToday) {
                            completedInstructionalDays++;
                        }
                        projectedTotalDays++;
                        totalCountableMinutes += resolvedMinutes;
                    }
                }
                case "pd_counted" -> {
                    pdCountedDays++;
                    // MCL 388.1701(10): counted PD is capped at 38 hours (2,280 minutes), requires >= 75%
                    // teacher attendance when recorded, and only counts as a full day when >= 5 hours (300 min).
                    boolean belowTeacherAttendance = day.attendancePctSnapshot() != null
                            && day.attendancePctSnapshot().compareTo(MIN_PD_TEACHER_ATTENDANCE_PCT) < 0;
                    if (belowTeacherAttendance) {
                        daysBelowAttendanceThreshold++;
                    } else if (resolvedMinutes > 0) {
                        long remainingPdCap = Math.max(0L, MAX_COUNTED_PD_MINUTES - pdCountedMinutesUsed);
                        long creditableMinutes = Math.min(resolvedMinutes, remainingPdCap);
                        pdCountedMinutesUsed += creditableMinutes;
                        totalCountableMinutes += creditableMinutes;
                        if (resolvedMinutes >= MIN_FULL_PD_DAY_MINUTES && creditableMinutes >= MIN_FULL_PD_DAY_MINUTES) {
                            projectedTotalDays++;
                        }
                    }
                }
                case "forgiven_weather" -> {
                    forgivenWeatherDaysUsed++;
                    if (forgivenWeatherCounted < policy.maxForgivenDays()) {
                        forgivenWeatherCounted++;
                        projectedTotalDays++;
                        totalCountableMinutes += resolvedMinutes;
                    } else {
                        forgivenWeatherDaysExcess++;
                    }
                }
                case "forgiven_waiver" -> {
                    forgivenWaiverDaysUsed++;
                    if (forgivenWaiverCounted < policy.maxWaiverDays()) {
                        forgivenWaiverCounted++;
                        projectedTotalDays++;
                        totalCountableMinutes += resolvedMinutes;
                    } else {
                        forgivenWaiverDaysExcess++;
                    }
                }
                default -> {
                    // no_school, staff_only: zero countable days and zero countable minutes.
                }
            }
        }

        BigDecimal projectedTotalHours = BigDecimal.valueOf(totalCountableMinutes)
                .divide(SIXTY, 2, RoundingMode.HALF_UP);
        int requiredDays = policy.requiredInstructionalDays();
        BigDecimal requiredHours = policy.requiredInstructionalHours().setScale(2, RoundingMode.HALF_UP);

        int daysDeficit = Math.max(0, requiredDays - projectedTotalDays);
        BigDecimal rawHoursDeficit = requiredHours.subtract(projectedTotalHours);
        BigDecimal hoursDeficit = rawHoursDeficit.signum() > 0
                ? rawHoursDeficit.setScale(2, RoundingMode.HALF_UP)
                : ZERO_TWO;

        ComplianceStatus status;
        if (daysDeficit > 0
                || hoursDeficit.signum() > 0
                || forgivenWeatherDaysExcess > 0
                || forgivenWaiverDaysExcess > 0) {
            status = ComplianceStatus.DEFICIT_ACTION_REQUIRED;
        } else if (daysBelowAttendanceThreshold > 0
                || (policy.maxForgivenDays() > 0 && forgivenWeatherDaysUsed >= Math.max(1, policy.maxForgivenDays() - 1))
                || (policy.maxWaiverDays() > 0 && forgivenWaiverDaysUsed >= policy.maxWaiverDays())) {
            status = ComplianceStatus.WARNING_NEAR_CAP;
        } else {
            status = ComplianceStatus.ON_TRACK;
        }

        return new BuildingInstructionalCompliance(
                schoolId,
                schoolName,
                schoolYearId,
                scheduledInstructionalDays,
                completedInstructionalDays,
                forgivenWeatherDaysUsed,
                policy.maxForgivenDays(),
                forgivenWeatherDaysExcess,
                forgivenWaiverDaysUsed,
                policy.maxWaiverDays(),
                forgivenWaiverDaysExcess,
                pdCountedDays,
                daysBelowAttendanceThreshold,
                projectedTotalDays,
                requiredDays,
                daysDeficit,
                projectedTotalHours,
                requiredHours,
                hoursDeficit,
                status);
    }

    // ---- Internal Helpers -----------------------------------------------------------------------------------

    private static int defaultMinutesForDayType(String dayType, DistrictCalendarPolicy policy) {
        return switch (dayType) {
            case "no_school", "staff_only" -> 0;
            case "half_day" -> policy.defaultHalfDayMinutes();
            default -> policy.defaultFullDayMinutes();
        };
    }

    private CalendarDayRecord upsertSingleDayInTx(
            JdbcClient jdbc,
            long schoolYearId,
            Long schoolId,
            LocalDate date,
            String dayType,
            String rotation,
            String label,
            Integer minutes,
            String forgivenReason,
            LocalDate waiverApprovedOn,
            BigDecimal attendancePctSnapshot) {
        Optional<CalendarDayRecord> existing = findScopedDay(jdbc, schoolYearId, schoolId, date);
        Date sqlDate = Date.valueOf(date);
        Date sqlWaiver = waiverApprovedOn == null ? null : Date.valueOf(waiverApprovedOn);
        if (existing.isPresent()) {
            long id = existing.get().id();
            BigDecimal keepAtt = attendancePctSnapshot != null
                    ? attendancePctSnapshot
                    : existing.get().attendancePctSnapshot();
            jdbc.sql("""
                            UPDATE dbo.calendar_days
                            SET day_type = ?,
                                rotation = ?,
                                label = ?,
                                instructional_minutes = ?,
                                forgiven_reason = ?,
                                waiver_approved_on = ?,
                                attendance_pct_snapshot = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                    .params(dayType, rotation, label, minutes, forgivenReason, sqlWaiver, keepAtt, id)
                    .update();
            return findDayById(jdbc, id);
        }
        long id = jdbc.sql("""
                        INSERT INTO dbo.calendar_days
                            (school_year_id, school_id, calendar_date, day_type, rotation, label,
                             instructional_minutes, forgiven_reason, waiver_approved_on, attendance_pct_snapshot)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .params(schoolYearId, schoolId, sqlDate, dayType, rotation, label,
                        minutes, forgivenReason, sqlWaiver, attendancePctSnapshot)
                .query(Long.class)
                .single();
        return findDayById(jdbc, id);
    }

    private Map<LocalDate, CalendarDayRecord> loadScopedDaysInTx(
            JdbcClient jdbc, long schoolYearId, Long schoolId, LocalDate fromDate, LocalDate toDate) {
        List<CalendarDayRecord> rows = schoolId == null
                ? jdbc.sql("""
                                SELECT id, school_year_id, school_id, calendar_date, day_type, rotation, label,
                                       instructional_minutes, forgiven_reason, waiver_approved_on,
                                       attendance_pct_snapshot, updated_at
                                FROM dbo.calendar_days
                                WHERE school_year_id = ? AND school_id IS NULL
                                  AND calendar_date >= ? AND calendar_date <= ?
                                """)
                        .params(schoolYearId, Date.valueOf(fromDate), Date.valueOf(toDate))
                        .query((rs, n) -> mapCalendarDay(rs))
                        .list()
                : jdbc.sql("""
                                SELECT id, school_year_id, school_id, calendar_date, day_type, rotation, label,
                                       instructional_minutes, forgiven_reason, waiver_approved_on,
                                       attendance_pct_snapshot, updated_at
                                FROM dbo.calendar_days
                                WHERE school_year_id = ? AND school_id = ?
                                  AND calendar_date >= ? AND calendar_date <= ?
                                """)
                        .params(schoolYearId, schoolId, Date.valueOf(fromDate), Date.valueOf(toDate))
                        .query((rs, n) -> mapCalendarDay(rs))
                        .list();
        Map<LocalDate, CalendarDayRecord> map = new LinkedHashMap<>();
        for (CalendarDayRecord r : rows) {
            map.put(r.calendarDate(), r);
        }
        return map;
    }

    private Optional<CalendarDayRecord> findScopedDay(
            JdbcClient jdbc, long schoolYearId, Long schoolId, LocalDate date) {
        if (schoolId == null) {
            return jdbc.sql("""
                            SELECT id, school_year_id, school_id, calendar_date, day_type, rotation, label,
                                   instructional_minutes, forgiven_reason, waiver_approved_on,
                                   attendance_pct_snapshot, updated_at
                            FROM dbo.calendar_days
                            WHERE school_year_id = ? AND school_id IS NULL AND calendar_date = ?
                            """)
                    .params(schoolYearId, Date.valueOf(date))
                    .query((rs, n) -> mapCalendarDay(rs))
                    .optional();
        }
        return jdbc.sql("""
                        SELECT id, school_year_id, school_id, calendar_date, day_type, rotation, label,
                               instructional_minutes, forgiven_reason, waiver_approved_on,
                               attendance_pct_snapshot, updated_at
                        FROM dbo.calendar_days
                        WHERE school_year_id = ? AND school_id = ? AND calendar_date = ?
                        """)
                .params(schoolYearId, schoolId, Date.valueOf(date))
                .query((rs, n) -> mapCalendarDay(rs))
                .optional();
    }

    private CalendarDayRecord findDayById(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                        SELECT id, school_year_id, school_id, calendar_date, day_type, rotation, label,
                               instructional_minutes, forgiven_reason, waiver_approved_on,
                               attendance_pct_snapshot, updated_at
                        FROM dbo.calendar_days
                        WHERE id = ?
                        """)
                .param(id)
                .query((rs, n) -> mapCalendarDay(rs))
                .optional()
                .orElseThrow(() -> new CalendarNotFoundException("Calendar day " + id + " not found."));
    }

    private SchoolYearRecord findSchoolYear(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                        SELECT id, name, starts_on, ends_on, is_current, created_at, updated_at
                        FROM dbo.school_years
                        WHERE id = ?
                        """)
                .param(id)
                .query((rs, n) -> mapSchoolYear(rs))
                .optional()
                .orElseThrow(() -> new CalendarNotFoundException("School year " + id + " not found."));
    }

    private TermRecord findTerm(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                        SELECT t.id, t.school_year_id, sy.name AS school_year_name,
                               t.school_id, s.name AS school_name,
                               t.name, t.code, t.term_kind, t.starts_on, t.ends_on, t.is_current,
                               t.created_at, t.updated_at
                        FROM dbo.terms AS t
                        JOIN dbo.school_years AS sy ON sy.id = t.school_year_id
                        LEFT JOIN dbo.schools AS s ON s.id = t.school_id
                        WHERE t.id = ?
                        """)
                .param(id)
                .query((rs, n) -> mapTerm(rs))
                .optional()
                .orElseThrow(() -> new CalendarNotFoundException("Term " + id + " not found."));
    }

    private void requireSchoolExists(JdbcClient jdbc, long schoolId) {
        int exists = count(jdbc, "SELECT COUNT(*) FROM dbo.schools WHERE id = ?", schoolId);
        if (exists == 0) {
            throw new CalendarNotFoundException("School " + schoolId + " not found.");
        }
    }

    private static int count(JdbcClient jdbc, String sql, Object param) {
        Integer n = jdbc.sql(sql).param(param).query(Integer.class).single();
        return n == null ? 0 : n;
    }

    private static String normalizeDayType(String raw) {
        String cleaned = CalendarSetupModels.requireNonBlank(raw, "Day type").toLowerCase(Locale.ROOT);
        if (!CalendarSetupModels.ALL_DAY_TYPES.contains(cleaned)) {
            throw new CalendarValidationException("Unsupported calendar day type '" + cleaned + "'.");
        }
        return cleaned;
    }

    private static String normalizeTermKind(String raw) {
        String cleaned = CalendarSetupModels.trimToNull(raw);
        String normalized = cleaned == null ? "semester" : cleaned.toLowerCase(Locale.ROOT);
        if (!CalendarSetupModels.VALID_TERM_KINDS.contains(normalized)) {
            throw new CalendarValidationException("Unsupported term kind '" + normalized + "'.");
        }
        return normalized;
    }

    private <T> T withLockAndActor(
            DataSource ds, String lockKey, long actorUserId, Function<JdbcClient, T> work) {
        return appLock.withTransactionLock(ds, lockKey, 5, jdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.apply(jdbc));
            } catch (SQLException ex) {
                throw new IllegalStateException("Audited database operation failed", ex);
            }
        });
    }

    <T> T withTransactionAndActor(DataSource ds, long actorUserId, Function<JdbcClient, T> work) {
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        JdbcClient jdbc = JdbcClient.create(ds);
        return tx.execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.apply(jdbc));
            } catch (SQLException ex) {
                throw new IllegalStateException("Audited database operation failed", ex);
            }
        });
    }

    static boolean isSqlError(Throwable t, int errorCode) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && sqlEx.getErrorCode() == errorCode) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static SchoolYearRecord mapSchoolYear(java.sql.ResultSet rs) throws SQLException {
        return new SchoolYearRecord(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getDate("starts_on").toLocalDate(),
                rs.getDate("ends_on").toLocalDate(),
                rs.getBoolean("is_current"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static TermRecord mapTerm(java.sql.ResultSet rs) throws SQLException {
        long sidRaw = rs.getLong("school_id");
        Long schoolId = rs.wasNull() ? null : sidRaw;
        return new TermRecord(
                rs.getLong("id"),
                rs.getLong("school_year_id"),
                rs.getString("school_year_name"),
                schoolId,
                rs.getString("school_name"),
                rs.getString("name"),
                rs.getString("code"),
                rs.getString("term_kind"),
                rs.getDate("starts_on").toLocalDate(),
                rs.getDate("ends_on").toLocalDate(),
                rs.getBoolean("is_current"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static DistrictCalendarPolicy mapPolicy(java.sql.ResultSet rs) throws SQLException {
        long updatedByRaw = rs.getLong("updated_by_user_id");
        Long updatedBy = rs.wasNull() ? null : updatedByRaw;
        return new DistrictCalendarPolicy(
                rs.getInt("required_instructional_days"),
                rs.getBigDecimal("required_instructional_hours").setScale(2, RoundingMode.HALF_UP),
                rs.getInt("max_forgiven_days"),
                rs.getInt("max_waiver_days"),
                rs.getBigDecimal("min_daily_attendance_pct").setScale(2, RoundingMode.HALF_UP),
                rs.getInt("default_full_day_minutes"),
                rs.getInt("default_half_day_minutes"),
                updatedBy,
                RowVersions.toHex(rs.getBytes("row_version")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static CalendarDayRecord mapCalendarDay(java.sql.ResultSet rs) throws SQLException {
        long sidRaw = rs.getLong("school_id");
        Long schoolId = rs.wasNull() ? null : sidRaw;
        int minsRaw = rs.getInt("instructional_minutes");
        Integer mins = rs.wasNull() ? null : minsRaw;
        Date waiverRaw = rs.getDate("waiver_approved_on");
        LocalDate waiverDate = waiverRaw == null ? null : waiverRaw.toLocalDate();
        BigDecimal attRaw = rs.getBigDecimal("attendance_pct_snapshot");
        BigDecimal attPct = attRaw == null ? null : attRaw.setScale(2, RoundingMode.HALF_UP);
        return new CalendarDayRecord(
                rs.getLong("id"),
                rs.getLong("school_year_id"),
                schoolId,
                rs.getDate("calendar_date").toLocalDate(),
                rs.getString("day_type"),
                rs.getString("rotation"),
                rs.getString("label"),
                mins,
                rs.getString("forgiven_reason"),
                waiverDate,
                attPct,
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
