package org.hydrogen.domain.calendar;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.calendar.CalendarSetupModels.AttendanceCodeRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.CreateGradingPeriodCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.GradingPeriodRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.GradingScaleBandInput;
import org.hydrogen.domain.calendar.CalendarSetupModels.GradingScaleRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.SaveAttendanceCodeCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.SaveGradingScaleCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.UpdateGradingPeriodCommand;
import org.hydrogen.domain.grading.gradebook.GradingScaleRules;
import org.hydrogen.spi.grading.GradeBand;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * District Academic Setup administration for Grading Periods ({@code dbo.grading_periods}),
 * Grading Scales with contiguous band validation ({@code dbo.grading_scales.rules_json}),
 * and Attendance Codes with truancy and safe-delete protection ({@code dbo.attendance_codes}).
 */
public class AcademicSetupService {

    private static final String LOCK_GRADING_PERIODS = "academics:grading-periods";
    private static final String LOCK_GRADING_SCALES = "academics:grading-scales";
    private static final String LOCK_ATTENDANCE_CODES = "academics:attendance-codes";

    private static final BigDecimal ZERO_PCT = new BigDecimal("0.00");
    private static final BigDecimal HUNDRED_PCT = new BigDecimal("100.00");
    private static final BigDecimal MAX_GAP_STEP = new BigDecimal("0.01");
    private static final BigDecimal ZERO_GPA = new BigDecimal("0.000");
    private static final BigDecimal MAX_GPA = new BigDecimal("10.000");

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final CalendarAccessService accessService;
    private final AppLockService appLock;

    public AcademicSetupService(CalendarAccessService accessService, AppLockService appLock) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.appLock = appLock != null ? appLock : new AppLockService();
    }

    // ---- Grading Periods ------------------------------------------------------------------------------------

    public List<GradingPeriodRecord> listGradingPeriods(DataSource ds, Long schoolYearId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        StringBuilder sql = new StringBuilder("""
                SELECT gp.id, gp.school_year_id, sy.name AS school_year_name,
                       gp.school_id, s.name AS school_name,
                       gp.term_id, t.name AS term_name,
                       gp.code, gp.name, gp.starts_on, gp.ends_on, gp.grades_due_at,
                       gp.status, gp.posted_at, gp.posted_by_user_id,
                       gp.unlocked_at, gp.unlocked_by_user_id, gp.unlock_reason, gp.updated_at
                FROM dbo.grading_periods AS gp
                JOIN dbo.school_years AS sy ON sy.id = gp.school_year_id
                LEFT JOIN dbo.schools AS s ON s.id = gp.school_id
                LEFT JOIN dbo.terms AS t ON t.id = gp.term_id
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        if (schoolYearId != null) {
            sql.append(" AND gp.school_year_id = ?");
            params.add(schoolYearId);
        }
        if (schoolId != null) {
            sql.append(" AND (gp.school_id IS NULL OR gp.school_id = ?)");
            params.add(schoolId);
        }
        sql.append(" ORDER BY sy.starts_on DESC, gp.starts_on ASC, gp.id ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapGradingPeriod(rs))
                .list();
    }

    public Optional<GradingPeriodRecord> findGradingPeriod(DataSource ds, long periodId) {
        Objects.requireNonNull(ds, "ds");
        return findGradingPeriodOpt(JdbcClient.create(ds), periodId);
    }

    public GradingPeriodRecord createGradingPeriod(
            DataSource ds, long actorUserId, CreateGradingPeriodCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requireGradingSetupManage(ds, actorUserId, cmd.schoolId());

        String code = CalendarSetupModels.requireNonBlank(cmd.code(), "Grading period code").toUpperCase(Locale.ROOT);
        if (code.length() > 20) {
            throw new CalendarValidationException("Grading period code must be 20 characters or fewer.");
        }
        String name = CalendarSetupModels.requireNonBlank(cmd.name(), "Grading period name");
        if (name.length() > 100) {
            throw new CalendarValidationException("Grading period name must be 100 characters or fewer.");
        }
        LocalDate startsOn = CalendarSetupModels.requireNotNull(cmd.startsOn(), "Open date");
        LocalDate endsOn = CalendarSetupModels.requireNotNull(cmd.endsOn(), "End date");
        if (endsOn.isBefore(startsOn)) {
            throw new CalendarValidationException("Grading period end date must be on or after open date.");
        }

        return withLockAndActor(ds, LOCK_GRADING_PERIODS, actorUserId, jdbc -> {
            requireSchoolYearExists(jdbc, cmd.schoolYearId());
            if (cmd.schoolId() != null) {
                requireSchoolExists(jdbc, cmd.schoolId());
            }
            if (cmd.termId() != null) {
                requireTermMatchesYear(jdbc, cmd.termId(), cmd.schoolYearId());
            }
            if (gradingPeriodCodeExists(jdbc, cmd.schoolYearId(), cmd.schoolId(), code, null)) {
                throw new CalendarConflictException("Grading period code '" + code + "' already exists for this scope.");
            }
            long id = jdbc.sql("""
                            INSERT INTO dbo.grading_periods
                                (school_year_id, school_id, term_id, code, name, starts_on, ends_on, grades_due_at, status)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, N'open');
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                    .params(cmd.schoolYearId(), cmd.schoolId(), cmd.termId(), code, name,
                            Date.valueOf(startsOn), Date.valueOf(endsOn), toTimestamp(cmd.gradesDueAt()))
                    .query(Long.class)
                    .single();
            return requireGradingPeriod(jdbc, id);
        });
    }

    public GradingPeriodRecord updateGradingPeriod(
            DataSource ds, long actorUserId, UpdateGradingPeriodCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");

        GradingPeriodRecord existing = requireGradingPeriod(JdbcClient.create(ds), cmd.id());
        accessService.requireGradingSetupManage(ds, actorUserId, existing.schoolId());

        String code = CalendarSetupModels.requireNonBlank(cmd.code(), "Grading period code").toUpperCase(Locale.ROOT);
        if (code.length() > 20) {
            throw new CalendarValidationException("Grading period code must be 20 characters or fewer.");
        }
        String name = CalendarSetupModels.requireNonBlank(cmd.name(), "Grading period name");
        if (name.length() > 100) {
            throw new CalendarValidationException("Grading period name must be 100 characters or fewer.");
        }
        LocalDate startsOn = CalendarSetupModels.requireNotNull(cmd.startsOn(), "Open date");
        LocalDate endsOn = CalendarSetupModels.requireNotNull(cmd.endsOn(), "End date");
        if (endsOn.isBefore(startsOn)) {
            throw new CalendarValidationException("Grading period end date must be on or after open date.");
        }

        return withLockAndActor(ds, LOCK_GRADING_PERIODS, actorUserId, jdbc -> {
            if (cmd.termId() != null) {
                requireTermMatchesYear(jdbc, cmd.termId(), existing.schoolYearId());
            }
            if (gradingPeriodCodeExists(jdbc, existing.schoolYearId(), existing.schoolId(), code, cmd.id())) {
                throw new CalendarConflictException("Grading period code '" + code + "' already exists for this scope.");
            }
            jdbc.sql("""
                            UPDATE dbo.grading_periods
                            SET term_id = ?, code = ?, name = ?, starts_on = ?, ends_on = ?,
                                grades_due_at = ?, updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                    .params(cmd.termId(), code, name, Date.valueOf(startsOn), Date.valueOf(endsOn),
                            toTimestamp(cmd.gradesDueAt()), cmd.id())
                    .update();
            return requireGradingPeriod(jdbc, cmd.id());
        });
    }

    public GradingPeriodRecord postGradingPeriod(DataSource ds, long actorUserId, long periodId) {
        Objects.requireNonNull(ds, "ds");
        GradingPeriodRecord existing = requireGradingPeriod(JdbcClient.create(ds), periodId);
        accessService.requireGradingSetupManage(ds, actorUserId, existing.schoolId());
        if (!"open".equals(existing.status())) {
            throw new CalendarValidationException(
                    "Only open grading periods can be posted (current status: " + existing.status() + ").");
        }
        return withLockAndActor(ds, LOCK_GRADING_PERIODS, actorUserId, jdbc -> {
            jdbc.sql("""
                            UPDATE dbo.grading_periods
                            SET status = N'posted',
                                posted_at = SYSUTCDATETIME(),
                                posted_by_user_id = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                    .params(actorUserId, periodId)
                    .update();
            return requireGradingPeriod(jdbc, periodId);
        });
    }

    public GradingPeriodRecord lockGradingPeriod(DataSource ds, long actorUserId, long periodId) {
        Objects.requireNonNull(ds, "ds");
        GradingPeriodRecord existing = requireGradingPeriod(JdbcClient.create(ds), periodId);
        accessService.requireGradingSetupManage(ds, actorUserId, existing.schoolId());
        if ("locked".equals(existing.status())) {
            return existing;
        }
        return withLockAndActor(ds, LOCK_GRADING_PERIODS, actorUserId, jdbc -> {
            jdbc.sql("""
                            UPDATE dbo.grading_periods
                            SET status = N'locked',
                                posted_at = COALESCE(posted_at, SYSUTCDATETIME()),
                                posted_by_user_id = COALESCE(posted_by_user_id, ?),
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                    .params(actorUserId, periodId)
                    .update();
            return requireGradingPeriod(jdbc, periodId);
        });
    }

    public GradingPeriodRecord unlockGradingPeriod(
            DataSource ds, long actorUserId, long periodId, String unlockReason) {
        Objects.requireNonNull(ds, "ds");
        GradingPeriodRecord existing = requireGradingPeriod(JdbcClient.create(ds), periodId);
        accessService.requireGradingSetupManage(ds, actorUserId, existing.schoolId());
        if ("open".equals(existing.status())) {
            throw new CalendarValidationException("Grading period '" + existing.name() + "' is already open.");
        }
        String reason = CalendarSetupModels.requireNonBlank(unlockReason, "Unlock reason");
        if (reason.length() > 500) {
            throw new CalendarValidationException("Unlock reason must be 500 characters or fewer.");
        }
        return withLockAndActor(ds, LOCK_GRADING_PERIODS, actorUserId, jdbc -> {
            jdbc.sql("""
                            UPDATE dbo.grading_periods
                            SET status = N'open',
                                unlocked_at = SYSUTCDATETIME(),
                                unlocked_by_user_id = ?,
                                unlock_reason = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                    .params(actorUserId, reason, periodId)
                    .update();
            return requireGradingPeriod(jdbc, periodId);
        });
    }

    public void deleteGradingPeriod(DataSource ds, long actorUserId, long periodId) {
        Objects.requireNonNull(ds, "ds");
        GradingPeriodRecord existing = requireGradingPeriod(JdbcClient.create(ds), periodId);
        accessService.requireGradingSetupManage(ds, actorUserId, existing.schoolId());

        withLockAndActor(ds, LOCK_GRADING_PERIODS, actorUserId, jdbc -> {
            int assignments = count(jdbc, "SELECT COUNT(*) FROM dbo.assignments WHERE grading_period_id = ?", periodId);
            int termMarks = count(jdbc, "SELECT COUNT(*) FROM dbo.term_marks WHERE grading_period_id = ?", periodId);
            int spedReports = count(jdbc, "SELECT COUNT(*) FROM dbo.sped_goal_progress_reports WHERE grading_period_id = ?", periodId);
            if (assignments > 0 || termMarks > 0 || spedReports > 0) {
                throw new CalendarConflictException(
                        "Grading period '" + existing.name() + "' cannot be deleted while referenced by "
                                + assignments + " assignment(s), " + termMarks + " term mark(s), or "
                                + spedReports + " IEP progress report(s).");
            }
            try {
                int deleted = jdbc.sql("DELETE FROM dbo.grading_periods WHERE id = ?").param(periodId).update();
                if (deleted == 0) {
                    throw new CalendarNotFoundException("Grading period " + periodId + " not found.");
                }
            } catch (DataAccessException ex) {
                if (CalendarSetupService.isSqlError(ex, 547)) {
                    throw new CalendarConflictException(
                            "Grading period '" + existing.name() + "' is still referenced by gradebook or report card records.");
                }
                throw ex;
            }
            return null;
        });
    }

    // ---- Grading Scales & Contiguous Band Validation --------------------------------------------------------

    public List<GradingScaleRecord> listGradingScales(DataSource ds, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        StringBuilder sql = new StringBuilder("""
                SELECT gs.id, gs.school_id, s.name AS school_name, gs.name,
                       gs.is_default, gs.scale_type, gs.rules_json, gs.updated_at
                FROM dbo.grading_scales AS gs
                LEFT JOIN dbo.schools AS s ON s.id = gs.school_id
                """);
        List<Object> params = new ArrayList<>();
        if (schoolId != null) {
            sql.append(" WHERE gs.school_id IS NULL OR gs.school_id = ?");
            params.add(schoolId);
        }
        sql.append(" ORDER BY gs.is_default DESC, CASE WHEN gs.school_id IS NULL THEN 0 ELSE 1 END, gs.name ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapGradingScale(rs))
                .list();
    }

    public Optional<GradingScaleRecord> findGradingScale(DataSource ds, long scaleId) {
        Objects.requireNonNull(ds, "ds");
        return findGradingScaleOpt(JdbcClient.create(ds), scaleId);
    }

    public GradingScaleRecord createGradingScale(
            DataSource ds, long actorUserId, SaveGradingScaleCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requireGradingSetupManage(ds, actorUserId, cmd.schoolId());

        String name = CalendarSetupModels.requireNonBlank(cmd.name(), "Scale name");
        if (name.length() > 100) {
            throw new CalendarValidationException("Scale name must be 100 characters or fewer.");
        }
        String scaleType = normalizeScaleType(cmd.scaleType());
        String rulesJson = validateAndSerializeBands(scaleType, cmd.bands());

        return withLockAndActor(ds, LOCK_GRADING_SCALES, actorUserId, jdbc -> {
            if (cmd.schoolId() != null) {
                requireSchoolExists(jdbc, cmd.schoolId());
            }
            if (gradingScaleNameExists(jdbc, cmd.schoolId(), name, null)) {
                throw new CalendarConflictException("A grading scale named '" + name + "' already exists for this scope.");
            }
            if (cmd.isDefault()) {
                clearDefaultScaleForScope(jdbc, cmd.schoolId(), null);
            }
            long id = jdbc.sql("""
                            INSERT INTO dbo.grading_scales (school_id, name, is_default, scale_type, rules_json)
                            VALUES (?, ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                    .params(cmd.schoolId(), name, cmd.isDefault(), scaleType, rulesJson)
                    .query(Long.class)
                    .single();
            return requireGradingScale(jdbc, id);
        });
    }

    public GradingScaleRecord updateGradingScale(
            DataSource ds, long actorUserId, SaveGradingScaleCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        long id = CalendarSetupModels.requireNotNull(cmd.id(), "Grading scale ID");

        GradingScaleRecord existing = requireGradingScale(JdbcClient.create(ds), id);
        accessService.requireGradingSetupManage(ds, actorUserId, existing.schoolId());

        String name = CalendarSetupModels.requireNonBlank(cmd.name(), "Scale name");
        if (name.length() > 100) {
            throw new CalendarValidationException("Scale name must be 100 characters or fewer.");
        }
        String scaleType = normalizeScaleType(cmd.scaleType());
        String rulesJson = validateAndSerializeBands(scaleType, cmd.bands());

        return withLockAndActor(ds, LOCK_GRADING_SCALES, actorUserId, jdbc -> {
            if (gradingScaleNameExists(jdbc, existing.schoolId(), name, id)) {
                throw new CalendarConflictException("A grading scale named '" + name + "' already exists for this scope.");
            }
            if (cmd.isDefault()) {
                clearDefaultScaleForScope(jdbc, existing.schoolId(), id);
            }
            jdbc.sql("""
                            UPDATE dbo.grading_scales
                            SET name = ?, is_default = ?, scale_type = ?, rules_json = ?, updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                    .params(name, cmd.isDefault(), scaleType, rulesJson, id)
                    .update();
            return requireGradingScale(jdbc, id);
        });
    }

    public GradingScaleRecord setDefaultGradingScale(DataSource ds, long actorUserId, long scaleId) {
        Objects.requireNonNull(ds, "ds");
        GradingScaleRecord existing = requireGradingScale(JdbcClient.create(ds), scaleId);
        accessService.requireGradingSetupManage(ds, actorUserId, existing.schoolId());

        return withLockAndActor(ds, LOCK_GRADING_SCALES, actorUserId, jdbc -> {
            clearDefaultScaleForScope(jdbc, existing.schoolId(), scaleId);
            jdbc.sql("""
                            UPDATE dbo.grading_scales
                            SET is_default = 1, updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                    .param(scaleId)
                    .update();
            return requireGradingScale(jdbc, scaleId);
        });
    }

    /**
     * Validates band completeness and contiguity across {@code [0.00, 100.00]} with zero gaps or overlaps,
     * and serializes a canonical top-level JSON array compatible with both {@link GradingScaleRules} and
     * {@code GradingScaleLoader}.
     */
    public static String validateAndSerializeBands(String scaleType, List<GradingScaleBandInput> rawBands) {
        String normalizedType = normalizeScaleType(scaleType);
        int minRequired = "standards".equals(normalizedType) ? 1 : 2;
        if (rawBands == null || rawBands.size() < minRequired) {
            throw new CalendarValidationException(
                    "At least " + minRequired + " grade band(s) are required for a " + normalizedType + " scale.");
        }

        record NormalizedBand(
                String letter,
                BigDecimal minPercent,
                BigDecimal maxPercent,
                BigDecimal gpaPoints,
                BigDecimal honorsGpaPoints,
                BigDecimal apGpaPoints,
                boolean earnsCredit) {}

        List<NormalizedBand> normalized = new ArrayList<>(rawBands.size());
        Set<String> seenLetters = new LinkedHashSet<>();

        for (int i = 0; i < rawBands.size(); i++) {
            GradingScaleBandInput b = rawBands.get(i);
            if (b == null) {
                throw new CalendarValidationException("Band row " + (i + 1) + " is missing.");
            }
            String letter = CalendarSetupModels.requireNonBlank(b.letter(), "Band " + (i + 1) + " letter")
                    .toUpperCase(Locale.ROOT);
            if (letter.length() > 16) {
                throw new CalendarValidationException("Letter mark '" + letter + "' must be 16 characters or fewer.");
            }
            if (!seenLetters.add(letter)) {
                throw new CalendarValidationException("Duplicate grade band letter '" + letter + "'.");
            }
            BigDecimal minPct = CalendarSetupModels.requireNotNull(b.minPercent(), "Band '" + letter + "' minimum %")
                    .setScale(2, RoundingMode.HALF_UP);
            if (minPct.compareTo(ZERO_PCT) < 0 || minPct.compareTo(HUNDRED_PCT) > 0) {
                throw new CalendarValidationException(
                        "Band '" + letter + "' minimum percentage must be between 0.00 and 100.00.");
            }
            BigDecimal maxPct = b.maxPercent() == null ? null : b.maxPercent().setScale(2, RoundingMode.HALF_UP);
            if (maxPct != null) {
                if (maxPct.compareTo(ZERO_PCT) < 0 || maxPct.compareTo(HUNDRED_PCT) > 0) {
                    throw new CalendarValidationException(
                            "Band '" + letter + "' maximum percentage must be between 0.00 and 100.00.");
                }
                if (maxPct.compareTo(minPct) < 0) {
                    throw new CalendarValidationException(
                            "Band '" + letter + "' maximum (" + maxPct.toPlainString()
                                    + "%) cannot be less than minimum (" + minPct.toPlainString() + "%).");
                }
            }
            BigDecimal gpa = CalendarSetupModels.requireNotNull(b.gpaPoints(), "Band '" + letter + "' GPA points")
                    .setScale(3, RoundingMode.HALF_UP);
            BigDecimal honors = (b.honorsGpaPoints() != null ? b.honorsGpaPoints() : gpa)
                    .setScale(3, RoundingMode.HALF_UP);
            BigDecimal ap = (b.apGpaPoints() != null ? b.apGpaPoints() : honors)
                    .setScale(3, RoundingMode.HALF_UP);
            validateGpaRange(letter, "GPA", gpa);
            validateGpaRange(letter, "Honors GPA", honors);
            validateGpaRange(letter, "AP GPA", ap);

            normalized.add(new NormalizedBand(letter, minPct, maxPct, gpa, honors, ap, b.earnsCredit()));
        }

        // Sort strictly descending by minPercent; check for duplicate thresholds and explicit maxPercent contiguity.
        normalized.sort(Comparator.comparing(NormalizedBand::minPercent, Comparator.reverseOrder()));

        NormalizedBand highest = normalized.getFirst();
        if (highest.maxPercent() != null && highest.maxPercent().compareTo(HUNDRED_PCT) < 0) {
            throw new CalendarValidationException(
                    "Top band '" + highest.letter() + "' must reach 100.00% (currently ends at "
                            + highest.maxPercent().toPlainString() + "%).");
        }

        for (int i = 0; i < normalized.size() - 1; i++) {
            NormalizedBand upper = normalized.get(i);
            NormalizedBand lower = normalized.get(i + 1);
            int cmp = upper.minPercent().compareTo(lower.minPercent());
            if (cmp <= 0) {
                throw new CalendarValidationException(
                        "Overlap detected between " + upper.letter() + " (" + upper.minPercent().toPlainString()
                                + "%) and " + lower.letter() + " (" + lower.minPercent().toPlainString() + "%).");
            }
            if (lower.maxPercent() != null) {
                if (lower.maxPercent().compareTo(upper.minPercent()) >= 0) {
                    throw new CalendarValidationException(
                            "Overlap detected between " + upper.letter() + " (" + upper.minPercent().toPlainString()
                                    + "%) and " + lower.letter() + " (" + lower.maxPercent().toPlainString() + "%).");
                }
                BigDecimal gap = upper.minPercent().subtract(lower.maxPercent());
                if (gap.compareTo(MAX_GAP_STEP) > 0) {
                    throw new CalendarValidationException(
                            "Gap detected between " + upper.letter() + " (" + upper.minPercent().toPlainString()
                                    + "%) and " + lower.letter() + " (" + lower.maxPercent().toPlainString() + "%).");
                }
            }
        }

        NormalizedBand lowest = normalized.getLast();
        if (lowest.minPercent().compareTo(ZERO_PCT) != 0) {
            throw new CalendarValidationException(
                    "Lowest band '" + lowest.letter() + "' must start at 0.00% to cover the full 0.00%-100.00% range.");
        }

        List<Map<String, Object>> payload = new ArrayList<>(normalized.size());
        for (NormalizedBand b : normalized) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("letter", b.letter());
            item.put("minPercent", b.minPercent());
            item.put("gpaPoints", b.gpaPoints());
            item.put("honorsGpaPoints", b.honorsGpaPoints());
            item.put("apGpaPoints", b.apGpaPoints());
            item.put("earnsCredit", b.earnsCredit());
            payload.add(item);
        }
        return JSON.writeValueAsString(payload);
    }

    // ---- Attendance Codes -----------------------------------------------------------------------------------

    public List<AttendanceCodeRecord> listAttendanceCodes(DataSource ds, boolean includeInactive) {
        Objects.requireNonNull(ds, "ds");
        String sql = """
                SELECT id, code, label, category, counts_as_present, counts_for_count_day,
                       counts_toward_truancy, is_default_present, requires_note,
                       teacher_selectable, sort_order, active, updated_at
                FROM dbo.attendance_codes
                """ + (includeInactive ? "" : " WHERE active = 1") + " ORDER BY sort_order ASC, id ASC";
        return JdbcClient.create(ds)
                .sql(sql)
                .query((rs, n) -> mapAttendanceCode(rs))
                .list();
    }

    public Optional<AttendanceCodeRecord> findAttendanceCode(DataSource ds, long id) {
        Objects.requireNonNull(ds, "ds");
        return findAttendanceCodeOpt(JdbcClient.create(ds), id);
    }

    public AttendanceCodeRecord createAttendanceCode(
            DataSource ds, long actorUserId, SaveAttendanceCodeCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requireAttendanceCodesManage(ds, actorUserId);

        ValidatedCode valid = validateAttendanceCode(cmd);

        return withLockAndActor(ds, LOCK_ATTENDANCE_CODES, actorUserId, jdbc -> {
            int dup = count(jdbc, "SELECT COUNT(*) FROM dbo.attendance_codes WHERE code = ?", valid.code());
            if (dup > 0) {
                throw new CalendarConflictException("Attendance code '" + valid.code() + "' already exists.");
            }
            if (valid.defaultPresent() && valid.active()) {
                jdbc.sql("UPDATE dbo.attendance_codes SET is_default_present = 0, updated_at = SYSUTCDATETIME() WHERE is_default_present = 1")
                        .update();
            }
            long id = jdbc.sql("""
                            INSERT INTO dbo.attendance_codes
                                (code, label, category, counts_as_present, counts_for_count_day,
                                 counts_toward_truancy, is_default_present, requires_note,
                                 teacher_selectable, sort_order, active)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                    .params(valid.code(), valid.label(), valid.category(),
                            valid.countsAsPresent(), valid.countsForCountDay(), valid.countsTowardTruancy(),
                            valid.defaultPresent(), valid.requiresNote(), valid.teacherSelectable(),
                            valid.sortOrder(), valid.active())
                    .query(Long.class)
                    .single();
            return requireAttendanceCode(jdbc, id);
        });
    }

    public AttendanceCodeRecord updateAttendanceCode(
            DataSource ds, long actorUserId, SaveAttendanceCodeCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requireAttendanceCodesManage(ds, actorUserId);
        long id = CalendarSetupModels.requireNotNull(cmd.id(), "Attendance code ID");

        ValidatedCode valid = validateAttendanceCode(cmd);

        return withLockAndActor(ds, LOCK_ATTENDANCE_CODES, actorUserId, jdbc -> {
            requireAttendanceCode(jdbc, id);
            Integer dup = jdbc.sql("SELECT COUNT(*) FROM dbo.attendance_codes WHERE code = ? AND id <> ?")
                    .params(valid.code(), id)
                    .query(Integer.class)
                    .single();
            if (dup != null && dup > 0) {
                throw new CalendarConflictException("Attendance code '" + valid.code() + "' already exists.");
            }
            if (valid.defaultPresent() && valid.active()) {
                jdbc.sql("""
                                UPDATE dbo.attendance_codes
                                SET is_default_present = 0, updated_at = SYSUTCDATETIME()
                                WHERE is_default_present = 1 AND id <> ?
                                """)
                        .param(id)
                        .update();
            }
            jdbc.sql("""
                            UPDATE dbo.attendance_codes
                            SET code = ?, label = ?, category = ?, counts_as_present = ?,
                                counts_for_count_day = ?, counts_toward_truancy = ?,
                                is_default_present = ?, requires_note = ?, teacher_selectable = ?,
                                sort_order = ?, active = ?, updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                    .params(valid.code(), valid.label(), valid.category(),
                            valid.countsAsPresent(), valid.countsForCountDay(), valid.countsTowardTruancy(),
                            valid.defaultPresent(), valid.requiresNote(), valid.teacherSelectable(),
                            valid.sortOrder(), valid.active(), id)
                    .update();
            return requireAttendanceCode(jdbc, id);
        });
    }

    public AttendanceCodeRecord toggleAttendanceCodeActive(
            DataSource ds, long actorUserId, long id, boolean active) {
        Objects.requireNonNull(ds, "ds");
        accessService.requireAttendanceCodesManage(ds, actorUserId);

        return withLockAndActor(ds, LOCK_ATTENDANCE_CODES, actorUserId, jdbc -> {
            AttendanceCodeRecord existing = requireAttendanceCode(jdbc, id);
            if (!active && existing.defaultPresent()) {
                throw new CalendarValidationException(
                        "Cannot deactivate the default present code ('" + existing.code()
                                + "'). Assign another default present code first.");
            }
            if (active && existing.defaultPresent()) {
                jdbc.sql("""
                                UPDATE dbo.attendance_codes
                                SET is_default_present = 0, updated_at = SYSUTCDATETIME()
                                WHERE is_default_present = 1 AND id <> ?
                                """)
                        .param(id)
                        .update();
            }
            jdbc.sql("UPDATE dbo.attendance_codes SET active = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")
                    .params(active, id)
                    .update();
            return requireAttendanceCode(jdbc, id);
        });
    }

    public void deleteAttendanceCode(DataSource ds, long actorUserId, long id) {
        Objects.requireNonNull(ds, "ds");
        accessService.requireAttendanceCodesManage(ds, actorUserId);

        withLockAndActor(ds, LOCK_ATTENDANCE_CODES, actorUserId, jdbc -> {
            AttendanceCodeRecord existing = requireAttendanceCode(jdbc, id);
            if (existing.defaultPresent()) {
                throw new CalendarConflictException(
                        "Default present code '" + existing.code() + "' cannot be deleted. Reassign the default first.");
            }
            int records = count(jdbc, "SELECT COUNT(*) FROM dbo.attendance_records WHERE attendance_code_id = ?", id);
            int dailyOverrides = count(jdbc, "SELECT COUNT(*) FROM dbo.daily_attendances WHERE override_code_id = ?", id);
            int excuses = count(jdbc, "SELECT COUNT(*) FROM dbo.absence_excuses WHERE applied_attendance_code_id = ?", id);
            if (records > 0 || dailyOverrides > 0 || excuses > 0) {
                throw new CalendarConflictException(
                        "Attendance code '" + existing.code() + "' is referenced by historical attendance records ("
                                + records + " period marks, " + dailyOverrides + " daily overrides, "
                                + excuses + " excuses) and cannot be deleted. Deactivate it instead.");
            }
            try {
                int deleted = jdbc.sql("DELETE FROM dbo.attendance_codes WHERE id = ?").param(id).update();
                if (deleted == 0) {
                    throw new CalendarNotFoundException("Attendance code " + id + " not found.");
                }
            } catch (DataAccessException ex) {
                if (CalendarSetupService.isSqlError(ex, 547)) {
                    throw new CalendarConflictException(
                            "Attendance code '" + existing.code() + "' is still referenced and cannot be deleted. Deactivate it instead.");
                }
                throw ex;
            }
            return null;
        });
    }

    // ---- Internal Helpers -----------------------------------------------------------------------------------

    private record ValidatedCode(
            String code,
            String label,
            String category,
            boolean countsAsPresent,
            boolean countsForCountDay,
            boolean countsTowardTruancy,
            boolean defaultPresent,
            boolean requiresNote,
            boolean teacherSelectable,
            int sortOrder,
            boolean active) {}

    private static ValidatedCode validateAttendanceCode(SaveAttendanceCodeCommand cmd) {
        String code = CalendarSetupModels.requireNonBlank(cmd.code(), "Attendance code").toUpperCase(Locale.ROOT);
        if (code.length() > 16) {
            throw new CalendarValidationException("Attendance code must be 16 characters or fewer.");
        }
        String label = CalendarSetupModels.requireNonBlank(cmd.label(), "Label");
        if (label.length() > 64) {
            throw new CalendarValidationException("Attendance code label must be 64 characters or fewer.");
        }
        String category = CalendarSetupModels.requireNonBlank(cmd.category(), "Category").toLowerCase(Locale.ROOT);
        if (!CalendarSetupModels.VALID_ATTENDANCE_CATEGORIES.contains(category)) {
            throw new CalendarValidationException("Unsupported attendance category '" + category + "'.");
        }
        if (cmd.defaultPresent() && (!"present".equals(category) || !cmd.countsAsPresent())) {
            throw new CalendarValidationException(
                    "Default present code must have category 'present' and count as present.");
        }
        return new ValidatedCode(
                code, label, category,
                cmd.countsAsPresent(), cmd.countsForCountDay(), cmd.countsTowardTruancy(),
                cmd.defaultPresent(), cmd.requiresNote(), cmd.teacherSelectable(),
                cmd.sortOrder(), cmd.active());
    }

    private static void validateGpaRange(String letter, String field, BigDecimal value) {
        if (value.compareTo(ZERO_GPA) < 0 || value.compareTo(MAX_GPA) > 0) {
            throw new CalendarValidationException(
                    "Band '" + letter + "' " + field + " must be between 0.000 and 10.000.");
        }
    }

    private static String normalizeScaleType(String raw) {
        String cleaned = CalendarSetupModels.trimToNull(raw);
        String normalized = cleaned == null ? "letter" : cleaned.toLowerCase(Locale.ROOT);
        if (!CalendarSetupModels.VALID_SCALE_TYPES.contains(normalized)) {
            throw new CalendarValidationException("Unsupported grading scale type '" + normalized + "'.");
        }
        return normalized;
    }

    private void clearDefaultScaleForScope(JdbcClient jdbc, Long schoolId, Long excludeId) {
        if (schoolId == null) {
            if (excludeId == null) {
                jdbc.sql("UPDATE dbo.grading_scales SET is_default = 0, updated_at = SYSUTCDATETIME() WHERE school_id IS NULL AND is_default = 1")
                        .update();
            } else {
                jdbc.sql("UPDATE dbo.grading_scales SET is_default = 0, updated_at = SYSUTCDATETIME() WHERE school_id IS NULL AND is_default = 1 AND id <> ?")
                        .param(excludeId)
                        .update();
            }
        } else if (excludeId == null) {
            jdbc.sql("UPDATE dbo.grading_scales SET is_default = 0, updated_at = SYSUTCDATETIME() WHERE school_id = ? AND is_default = 1")
                    .param(schoolId)
                    .update();
        } else {
            jdbc.sql("UPDATE dbo.grading_scales SET is_default = 0, updated_at = SYSUTCDATETIME() WHERE school_id = ? AND is_default = 1 AND id <> ?")
                    .params(schoolId, excludeId)
                    .update();
        }
    }

    private boolean gradingScaleNameExists(JdbcClient jdbc, Long schoolId, String name, Long excludeId) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM dbo.grading_scales WHERE name = ?");
        List<Object> params = new ArrayList<>();
        params.add(name);
        if (schoolId == null) {
            sql.append(" AND school_id IS NULL");
        } else {
            sql.append(" AND school_id = ?");
            params.add(schoolId);
        }
        if (excludeId != null) {
            sql.append(" AND id <> ?");
            params.add(excludeId);
        }
        Integer c = jdbc.sql(sql.toString()).params(params).query(Integer.class).single();
        return c != null && c > 0;
    }

    private boolean gradingPeriodCodeExists(
            JdbcClient jdbc, long schoolYearId, Long schoolId, String code, Long excludeId) {
        StringBuilder sql = new StringBuilder(
                "SELECT COUNT(*) FROM dbo.grading_periods WHERE school_year_id = ? AND code = ?");
        List<Object> params = new ArrayList<>();
        params.add(schoolYearId);
        params.add(code);
        if (schoolId == null) {
            sql.append(" AND school_id IS NULL");
        } else {
            sql.append(" AND school_id = ?");
            params.add(schoolId);
        }
        if (excludeId != null) {
            sql.append(" AND id <> ?");
            params.add(excludeId);
        }
        Integer c = jdbc.sql(sql.toString()).params(params).query(Integer.class).single();
        return c != null && c > 0;
    }

    private void requireSchoolYearExists(JdbcClient jdbc, long schoolYearId) {
        if (count(jdbc, "SELECT COUNT(*) FROM dbo.school_years WHERE id = ?", schoolYearId) == 0) {
            throw new CalendarNotFoundException("School year " + schoolYearId + " not found.");
        }
    }

    private void requireSchoolExists(JdbcClient jdbc, long schoolId) {
        if (count(jdbc, "SELECT COUNT(*) FROM dbo.schools WHERE id = ?", schoolId) == 0) {
            throw new CalendarNotFoundException("School " + schoolId + " not found.");
        }
    }

    private void requireTermMatchesYear(JdbcClient jdbc, long termId, long schoolYearId) {
        Long termYearId = jdbc.sql("SELECT school_year_id FROM dbo.terms WHERE id = ?")
                .param(termId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new CalendarNotFoundException("Term " + termId + " not found."));
        if (termYearId != schoolYearId) {
            throw new CalendarValidationException("Selected term does not belong to the chosen school year.");
        }
    }

    private Optional<GradingPeriodRecord> findGradingPeriodOpt(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                        SELECT gp.id, gp.school_year_id, sy.name AS school_year_name,
                               gp.school_id, s.name AS school_name,
                               gp.term_id, t.name AS term_name,
                               gp.code, gp.name, gp.starts_on, gp.ends_on, gp.grades_due_at,
                               gp.status, gp.posted_at, gp.posted_by_user_id,
                               gp.unlocked_at, gp.unlocked_by_user_id, gp.unlock_reason, gp.updated_at
                        FROM dbo.grading_periods AS gp
                        JOIN dbo.school_years AS sy ON sy.id = gp.school_year_id
                        LEFT JOIN dbo.schools AS s ON s.id = gp.school_id
                        LEFT JOIN dbo.terms AS t ON t.id = gp.term_id
                        WHERE gp.id = ?
                        """)
                .param(id)
                .query((rs, n) -> mapGradingPeriod(rs))
                .optional();
    }

    private GradingPeriodRecord requireGradingPeriod(JdbcClient jdbc, long id) {
        return findGradingPeriodOpt(jdbc, id)
                .orElseThrow(() -> new CalendarNotFoundException("Grading period " + id + " not found."));
    }

    private Optional<GradingScaleRecord> findGradingScaleOpt(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                        SELECT gs.id, gs.school_id, s.name AS school_name, gs.name,
                               gs.is_default, gs.scale_type, gs.rules_json, gs.updated_at
                        FROM dbo.grading_scales AS gs
                        LEFT JOIN dbo.schools AS s ON s.id = gs.school_id
                        WHERE gs.id = ?
                        """)
                .param(id)
                .query((rs, n) -> mapGradingScale(rs))
                .optional();
    }

    private GradingScaleRecord requireGradingScale(JdbcClient jdbc, long id) {
        return findGradingScaleOpt(jdbc, id)
                .orElseThrow(() -> new CalendarNotFoundException("Grading scale " + id + " not found."));
    }

    private Optional<AttendanceCodeRecord> findAttendanceCodeOpt(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                        SELECT id, code, label, category, counts_as_present, counts_for_count_day,
                               counts_toward_truancy, is_default_present, requires_note,
                               teacher_selectable, sort_order, active, updated_at
                        FROM dbo.attendance_codes
                        WHERE id = ?
                        """)
                .param(id)
                .query((rs, n) -> mapAttendanceCode(rs))
                .optional();
    }

    private AttendanceCodeRecord requireAttendanceCode(JdbcClient jdbc, long id) {
        return findAttendanceCodeOpt(jdbc, id)
                .orElseThrow(() -> new CalendarNotFoundException("Attendance code " + id + " not found."));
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

    private static int count(JdbcClient jdbc, String sql, Object param) {
        Integer n = jdbc.sql(sql).param(param).query(Integer.class).single();
        return n == null ? 0 : n;
    }

    private static Timestamp toTimestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static GradingPeriodRecord mapGradingPeriod(java.sql.ResultSet rs) throws SQLException {
        long sidRaw = rs.getLong("school_id");
        Long schoolId = rs.wasNull() ? null : sidRaw;
        long tidRaw = rs.getLong("term_id");
        Long termId = rs.wasNull() ? null : tidRaw;
        long postedByRaw = rs.getLong("posted_by_user_id");
        Long postedBy = rs.wasNull() ? null : postedByRaw;
        long unlockedByRaw = rs.getLong("unlocked_by_user_id");
        Long unlockedBy = rs.wasNull() ? null : unlockedByRaw;
        return new GradingPeriodRecord(
                rs.getLong("id"),
                rs.getLong("school_year_id"),
                rs.getString("school_year_name"),
                schoolId,
                rs.getString("school_name"),
                termId,
                rs.getString("term_name"),
                rs.getString("code"),
                rs.getString("name"),
                rs.getDate("starts_on").toLocalDate(),
                rs.getDate("ends_on").toLocalDate(),
                toInstant(rs.getTimestamp("grades_due_at")),
                rs.getString("status"),
                toInstant(rs.getTimestamp("posted_at")),
                postedBy,
                toInstant(rs.getTimestamp("unlocked_at")),
                unlockedBy,
                rs.getString("unlock_reason"),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static GradingScaleRecord mapGradingScale(java.sql.ResultSet rs) throws SQLException {
        long sidRaw = rs.getLong("school_id");
        Long schoolId = rs.wasNull() ? null : sidRaw;
        String rulesJson = rs.getString("rules_json");
        List<GradeBand> bands = GradingScaleRules.parseRulesJson(rulesJson);
        return new GradingScaleRecord(
                rs.getLong("id"),
                schoolId,
                rs.getString("school_name"),
                rs.getString("name"),
                rs.getBoolean("is_default"),
                rs.getString("scale_type"),
                rulesJson,
                bands,
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static AttendanceCodeRecord mapAttendanceCode(java.sql.ResultSet rs) throws SQLException {
        return new AttendanceCodeRecord(
                rs.getLong("id"),
                rs.getString("code"),
                rs.getString("label"),
                rs.getString("category"),
                rs.getBoolean("counts_as_present"),
                rs.getBoolean("counts_for_count_day"),
                rs.getBoolean("counts_toward_truancy"),
                rs.getBoolean("is_default_present"),
                rs.getBoolean("requires_note"),
                rs.getBoolean("teacher_selectable"),
                rs.getInt("sort_order"),
                rs.getBoolean("active"),
                toInstant(rs.getTimestamp("updated_at")));
    }
}
