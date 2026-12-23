package org.hydrogen.domain.schedulebuilder;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TimeZone;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.AttendanceMarkEntry;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.CreateBlockRequest;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.FlexWinBlock;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.FlexWinOffering;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.FlexWinSignup;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.GenerateOfferingsRequest;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.GenerateOfferingsResult;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.OfferingRosterDetail;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.SignupRequest;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.SignupResult;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.UpdateBlockRequest;
import org.hydrogen.domain.scheduling.SchedulingScopeService.SchoolScope;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Domain service for rotating Flex/WIN intervention and enrichment periods ({@code V093}).
 *
 * <p>Manages:
 * <ul>
 *   <li>Flex/WIN block catalog CRUD scoped by {@code scheduling.flex_win} (or {@code scheduling.edit_master}
 *       / {@code district.settings});</li>
 *   <li>Idempotent dated session offering generation across school rotation days;</li>
 *   <li>Atomic student sign-up &amp; staff mandate assignment enforcing priority order
 *       {@code counselor_mandate > teacher_request > student_choice}, single-slot conflict protection,
 *       and strict {@code max_seats} capacity under {@code UPDLOCK, HOLDLOCK};</li>
 *   <li>Atomic roll-call attendance marking ({@code unmarked}, {@code present}, {@code absent}, {@code tardy}).</li>
 * </ul>
 */
public class FlexWinService {

    private static final TimeZone UTC = TimeZone.getTimeZone("UTC");

    public FlexWinService() {}

    // ---- Scope & Authorization --------------------------------------------------------------------------

    /**
     * Evaluates the schools where {@code userId} may manage or participate in Flex/WIN blocks, offerings,
     * sign-ups, and attendance roll call.
     */
    public SchoolScope flexWinScope(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return new SchoolScope(false, Set.of());
        }
        List<Long> rows = JdbcClient.create(ds)
                .sql("""
                        SELECT ura.school_id
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND EXISTS (
                              SELECT 1
                              FROM dbo.role_permissions AS rp
                              WHERE rp.role_id = r.id
                                AND rp.permission_key COLLATE DATABASE_DEFAULT IN (
                                    N'scheduling.flex_win',
                                    N'scheduling.edit_master',
                                    N'district.settings'
                                )
                          )
                        """)
                .param(userId)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    return rs.wasNull() ? null : schoolId;
                })
                .list();

        if (rows.isEmpty()) {
            return new SchoolScope(false, Set.of());
        }
        Set<Long> schoolIds = new LinkedHashSet<>();
        for (Long schoolId : rows) {
            if (schoolId == null) {
                return new SchoolScope(true, Set.of());
            }
            schoolIds.add(schoolId);
        }
        return new SchoolScope(false, schoolIds);
    }

    // ---- Flex/WIN Block CRUD ----------------------------------------------------------------------------

    public List<FlexWinBlock> listBlocks(
            DataSource ds, long userId, Long schoolIdFilter, boolean includeInactive) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope access = requireFlexScope(ds, userId);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT b.id, b.school_id, sc.name AS school_name, b.school_year_id,
                       b.bell_period_id, bp.code AS period_code, bp.name AS period_name,
                       b.rotation_day_code, b.title, b.category, b.host_user_id, u.display_name AS host_name,
                       b.room, b.max_seats, b.mandate_priority, b.active, b.created_at, b.updated_at
                FROM dbo.flex_win_blocks AS b
                JOIN dbo.schools AS sc ON sc.id = b.school_id
                JOIN dbo.school_years AS sy ON sy.id = b.school_year_id AND sy.is_current = 1
                JOIN dbo.bell_periods AS bp ON bp.id = b.bell_period_id
                JOIN dbo.users AS u ON u.id = b.host_user_id
                WHERE 1 = 1
                """);
        sql.append(schoolScopeClause("b.school_id", access, params));
        if (!includeInactive) {
            sql.append(" AND b.active = 1");
        }
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            if (!access.allows(schoolIdFilter)) {
                throw new SecurityException("Not authorized to view Flex/WIN blocks for school " + schoolIdFilter);
            }
            sql.append(" AND b.school_id = ?");
            params.add(schoolIdFilter);
        }
        sql.append(" ORDER BY sc.name ASC, bp.sort_order ASC, b.mandate_priority DESC, b.title ASC, b.id ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(FlexWinService::mapBlock)
                .list();
    }

    public long createBlock(DataSource ds, long userId, CreateBlockRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        SchoolScope access = requireFlexScope(ds, userId);
        if (!access.allows(req.schoolId())) {
            throw new SecurityException("Not authorized to create Flex/WIN blocks at school " + req.schoolId());
        }
        String title = requireNonBlank(req.title(), 160, "Block title is required.");
        String category = normalizeCategory(req.category());
        String rotationDay = normalizeDay(req.rotationDayCode());
        String room = trimToNull(req.room(), 40);
        validateMaxSeats(req.maxSeats());
        if (req.hostUserId() <= 0) {
            throw new IllegalArgumentException("Host user is required.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        verifyPeriodBelongsToSchool(jdbc, req.schoolId(), req.bellPeriodId());
        long yearId = currentSchoolYearId(jdbc);

        try {
            return new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.flex_win_blocks (
                            school_id, school_year_id, bell_period_id, rotation_day_code,
                            title, category, host_user_id, room, max_seats, mandate_priority, active
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, req.schoolId());
                    ps.setLong(2, yearId);
                    ps.setLong(3, req.bellPeriodId());
                    setNullableString(ps, 4, rotationDay);
                    ps.setString(5, title);
                    ps.setString(6, category);
                    ps.setLong(7, req.hostUserId());
                    setNullableString(ps, 8, room);
                    ps.setInt(9, req.maxSeats());
                    ps.setBoolean(10, req.mandatePriority());
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create Flex/WIN block", e);
        }
    }

    public FlexWinBlock updateBlock(DataSource ds, long userId, long blockId, UpdateBlockRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        SchoolScope access = requireFlexScope(ds, userId);
        JdbcClient jdbc = JdbcClient.create(ds);

        FlexWinBlock existing = loadBlockById(jdbc, blockId)
                .orElseThrow(() -> new IllegalArgumentException("Flex/WIN block not found: " + blockId));
        if (!access.allows(existing.schoolId())) {
            throw new SecurityException("Not authorized to update Flex/WIN block " + blockId);
        }

        String title = requireNonBlank(req.title(), 160, "Block title is required.");
        String category = normalizeCategory(req.category());
        String rotationDay = normalizeDay(req.rotationDayCode());
        String room = trimToNull(req.room(), 40);
        validateMaxSeats(req.maxSeats());
        if (req.hostUserId() <= 0) {
            throw new IllegalArgumentException("Host user is required.");
        }
        verifyPeriodBelongsToSchool(jdbc, existing.schoolId(), req.bellPeriodId());

        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.flex_win_blocks
                           SET bell_period_id = ?,
                               rotation_day_code = ?,
                               title = ?,
                               category = ?,
                               host_user_id = ?,
                               room = ?,
                               max_seats = ?,
                               mandate_priority = ?,
                               active = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setLong(1, req.bellPeriodId());
                    setNullableString(ps, 2, rotationDay);
                    ps.setString(3, title);
                    ps.setString(4, category);
                    ps.setLong(5, req.hostUserId());
                    setNullableString(ps, 6, room);
                    ps.setInt(7, req.maxSeats());
                    ps.setBoolean(8, req.mandatePriority());
                    ps.setBoolean(9, req.active());
                    ps.setLong(10, blockId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update Flex/WIN block " + blockId, e);
        }

        return loadBlockById(jdbc, blockId)
                .orElseThrow(() -> new IllegalStateException("Updated Flex/WIN block missing: " + blockId));
    }

    public void deactivateBlock(DataSource ds, long userId, long blockId) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope access = requireFlexScope(ds, userId);
        JdbcClient jdbc = JdbcClient.create(ds);

        FlexWinBlock existing = loadBlockById(jdbc, blockId)
                .orElseThrow(() -> new IllegalArgumentException("Flex/WIN block not found: " + blockId));
        if (!access.allows(existing.schoolId())) {
            throw new SecurityException("Not authorized to deactivate Flex/WIN block " + blockId);
        }
        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.flex_win_blocks
                           SET active = 0, updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setLong(1, blockId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to deactivate Flex/WIN block " + blockId, e);
        }
    }

    // ---- Dated Offering Generation & Listing ------------------------------------------------------------

    /**
     * Generates dated {@code dbo.flex_win_offerings} across {@code [fromDate, toDate]} matching active blocks
     * at {@code req.schoolId()} against {@code dbo.rotation_days} (or weekdays for daily blocks when no
     * rotation calendar rows exist). Idempotently skips dates that already have an offering.
     */
    public GenerateOfferingsResult generateOfferings(
            DataSource ds, long userId, GenerateOfferingsRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        SchoolScope access = requireFlexScope(ds, userId);
        if (!access.allows(req.schoolId())) {
            throw new SecurityException("Not authorized to generate Flex/WIN offerings at school " + req.schoolId());
        }
        if (req.fromDate() == null || req.toDate() == null || req.toDate().isBefore(req.fromDate())) {
            throw new IllegalArgumentException("Valid date range (fromDate <= toDate) is required.");
        }
        if (req.fromDate().plusDays(90).isBefore(req.toDate())) {
            throw new IllegalArgumentException("Offering generation range cannot exceed 90 days.");
        }
        if (req.signupOpensAt() != null && req.signupClosesAt() != null
                && req.signupClosesAt().isBefore(req.signupOpensAt())) {
            throw new IllegalArgumentException("Sign-up close time cannot precede open time.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        long yearId = currentSchoolYearId(jdbc);

        record ActiveBlock(long id, String rotationDayCode) {}
        List<ActiveBlock> blocks = jdbc.sql("""
                        SELECT id, rotation_day_code
                        FROM dbo.flex_win_blocks
                        WHERE school_id = ? AND school_year_id = ? AND active = 1
                        ORDER BY id ASC
                        """)
                .params(req.schoolId(), yearId)
                .query((rs, n) -> new ActiveBlock(rs.getLong("id"), normalizeDay(rs.getString("rotation_day_code"))))
                .list();

        if (blocks.isEmpty()) {
            return new GenerateOfferingsResult(0, 0, List.of());
        }

        record CalendarDay(LocalDate date, String dayCode) {}
        List<CalendarDay> calendarDays = jdbc.sql("""
                        SELECT calendar_date, day_code
                        FROM dbo.rotation_days
                        WHERE school_id = ? AND school_year_id = ? AND in_session = 1
                          AND calendar_date >= ? AND calendar_date <= ?
                        ORDER BY calendar_date ASC
                        """)
                .params(req.schoolId(), yearId, Date.valueOf(req.fromDate()), Date.valueOf(req.toDate()))
                .query((rs, n) -> new CalendarDay(
                        rs.getDate("calendar_date").toLocalDate(),
                        normalizeDay(rs.getString("day_code"))))
                .list();

        if (calendarDays.isEmpty()) {
            List<CalendarDay> weekdays = new ArrayList<>();
            for (LocalDate d = req.fromDate(); !d.isAfter(req.toDate()); d = d.plusDays(1)) {
                DayOfWeek dow = d.getDayOfWeek();
                if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY) {
                    weekdays.add(new CalendarDay(d, null));
                }
            }
            calendarDays = weekdays;
        }

        List<CalendarDay> targetDays = calendarDays;
        try {
            return new ActorContextConnection(ds).callAs(userId, conn ->
                    inTransaction(conn, c -> {
                        List<Long> createdIds = new ArrayList<>();
                        int skipped = 0;

                        try (PreparedStatement check = c.prepareStatement("""
                                SELECT 1
                                FROM dbo.flex_win_offerings
                                WHERE flex_win_block_id = ? AND session_date = ?
                                """);
                             PreparedStatement ins = c.prepareStatement("""
                                INSERT INTO dbo.flex_win_offerings (
                                    flex_win_block_id, session_date, signup_opens_at, signup_closes_at, status
                                )
                                VALUES (?, ?, ?, ?, N'open');
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                """)) {
                            for (CalendarDay day : targetDays) {
                                for (ActiveBlock b : blocks) {
                                    if (!blockMatchesDay(b.rotationDayCode(), day.dayCode())) {
                                        continue;
                                    }
                                    check.setLong(1, b.id());
                                    check.setDate(2, Date.valueOf(day.date()));
                                    boolean exists;
                                    try (ResultSet rs = check.executeQuery()) {
                                        exists = rs.next();
                                    }
                                    if (exists) {
                                        skipped++;
                                        continue;
                                    }
                                    ins.setLong(1, b.id());
                                    ins.setDate(2, Date.valueOf(day.date()));
                                    setUtcTimestamp(ins, 3, req.signupOpensAt());
                                    setUtcTimestamp(ins, 4, req.signupClosesAt());
                                    createdIds.add(readInsertedId(ins));
                                }
                            }
                        }
                        return new GenerateOfferingsResult(createdIds.size(), skipped, createdIds);
                    }));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to generate Flex/WIN offerings", e);
        }
    }

    public long createOffering(
            DataSource ds,
            long userId,
            long flexWinBlockId,
            LocalDate sessionDate,
            Instant signupOpensAt,
            Instant signupClosesAt) {
        Objects.requireNonNull(ds, "ds");
        if (sessionDate == null) {
            throw new IllegalArgumentException("Session date is required.");
        }
        if (signupOpensAt != null && signupClosesAt != null && signupClosesAt.isBefore(signupOpensAt)) {
            throw new IllegalArgumentException("Sign-up close time cannot precede open time.");
        }
        SchoolScope access = requireFlexScope(ds, userId);
        FlexWinBlock block = loadBlockById(JdbcClient.create(ds), flexWinBlockId)
                .orElseThrow(() -> new IllegalArgumentException("Flex/WIN block not found: " + flexWinBlockId));
        if (!access.allows(block.schoolId())) {
            throw new SecurityException("Not authorized to create offerings for Flex/WIN block " + flexWinBlockId);
        }

        try {
            return new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.flex_win_offerings (
                            flex_win_block_id, session_date, signup_opens_at, signup_closes_at, status
                        )
                        VALUES (?, ?, ?, ?, N'open');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, flexWinBlockId);
                    ps.setDate(2, Date.valueOf(sessionDate));
                    setUtcTimestamp(ps, 3, signupOpensAt);
                    setUtcTimestamp(ps, 4, signupClosesAt);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            if (e.getErrorCode() == 2601 || e.getErrorCode() == 2627) {
                throw new IllegalArgumentException("An offering already exists for this block on " + sessionDate);
            }
            throw new IllegalStateException("Failed to create Flex/WIN offering", e);
        }
    }

    public List<FlexWinOffering> listOfferings(
            DataSource ds, long userId, Long schoolIdFilter, LocalDate fromDate, LocalDate toDate) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope access = requireFlexScope(ds, userId);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(OFFERING_SELECT_SQL).append(" WHERE 1 = 1 ");
        sql.append(schoolScopeClause("b.school_id", access, params));

        if (schoolIdFilter != null && schoolIdFilter > 0) {
            if (!access.allows(schoolIdFilter)) {
                throw new SecurityException("Not authorized to view Flex/WIN offerings for school " + schoolIdFilter);
            }
            sql.append(" AND b.school_id = ?");
            params.add(schoolIdFilter);
        }
        if (fromDate != null) {
            sql.append(" AND o.session_date >= ?");
            params.add(Date.valueOf(fromDate));
        }
        if (toDate != null) {
            sql.append(" AND o.session_date <= ?");
            params.add(Date.valueOf(toDate));
        }
        sql.append(" ORDER BY o.session_date ASC, bp.sort_order ASC, b.mandate_priority DESC, b.title ASC, o.id ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(FlexWinService::mapOffering)
                .list();
    }

    public void updateOfferingStatus(DataSource ds, long userId, long offeringId, String status) {
        Objects.requireNonNull(ds, "ds");
        String normStatus = normalizeOfferingStatus(status);
        SchoolScope access = requireFlexScope(ds, userId);
        JdbcClient jdbc = JdbcClient.create(ds);

        FlexWinOffering offering = loadOfferingById(jdbc, offeringId)
                .orElseThrow(() -> new IllegalArgumentException("Flex/WIN offering not found: " + offeringId));
        if (!access.allows(offering.schoolId())) {
            throw new SecurityException("Not authorized to update Flex/WIN offering " + offeringId);
        }

        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.flex_win_offerings
                           SET status = ?, updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setString(1, normStatus);
                    ps.setLong(2, offeringId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update Flex/WIN offering status", e);
        }
    }

    // ---- Student Sign-Up & Mandate Assignment -----------------------------------------------------------

    /**
     * Atomically signs up or mandates a student into a Flex/WIN offering under {@code UPDLOCK, HOLDLOCK}.
     *
     * <p>Enforces:
     * <ul>
     *   <li>Priority hierarchy {@code counselor_mandate > teacher_request > student_choice}: higher-priority
     *       assignments can upgrade an existing assignment, move a student out of a conflicting lower-priority
     *       offering on the same {@code (session_date, bell_period_id)}, or displace the most recent unmarked
     *       lower-priority student when the offering is at {@code max_seats};</li>
     *   <li>Strict seat cap: total sign-ups for the offering never exceed {@code max_seats};</li>
     *   <li>Lower-priority requests can never overwrite or displace an equal- or higher-priority assignment.</li>
     * </ul>
     */
    public SignupResult assignStudent(DataSource ds, long userId, SignupRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        SchoolScope access = requireFlexScope(ds, userId);
        String source = normalizeAssignmentSource(req.assignmentSource());
        int newRank = FlexWinModels.assignmentPriorityRank(source);

        try {
            return new ActorContextConnection(ds).callAs(userId, conn ->
                    inTransaction(conn, c -> {
                        // 1. Lock offering & block metadata to serialize concurrent seat capacity checks.
                        long schoolId;
                        long bellPeriodId;
                        LocalDate sessionDate;
                        int maxSeats;
                        String offeringStatus;

                        try (PreparedStatement lock = c.prepareStatement("""
                                SELECT b.school_id, b.bell_period_id, o.session_date, b.max_seats, o.status
                                FROM dbo.flex_win_offerings AS o WITH (UPDLOCK, HOLDLOCK)
                                JOIN dbo.flex_win_blocks AS b WITH (UPDLOCK, HOLDLOCK)
                                  ON b.id = o.flex_win_block_id
                                WHERE o.id = ?
                                """)) {
                            lock.setLong(1, req.offeringId());
                            try (ResultSet rs = lock.executeQuery()) {
                                if (!rs.next()) {
                                    throw new IllegalArgumentException(
                                            "Flex/WIN offering not found: " + req.offeringId());
                                }
                                schoolId = rs.getLong("school_id");
                                bellPeriodId = rs.getLong("bell_period_id");
                                sessionDate = rs.getDate("session_date").toLocalDate();
                                maxSeats = rs.getInt("max_seats");
                                offeringStatus = rs.getString("status");
                            }
                        }

                        if (!access.allows(schoolId)) {
                            throw new SecurityException(
                                    "Not authorized to manage Flex/WIN sign-ups at school " + schoolId);
                        }

                        if (FlexWinModels.OFFERING_CANCELLED.equals(offeringStatus)
                                || FlexWinModels.OFFERING_COMPLETED.equals(offeringStatus)) {
                            throw new IllegalStateException(
                                    "Cannot assign students to a " + offeringStatus + " Flex/WIN offering.");
                        }
                        if (FlexWinModels.OFFERING_LOCKED.equals(offeringStatus)
                                && !FlexWinModels.SOURCE_COUNSELOR_MANDATE.equals(source)) {
                            throw new IllegalStateException(
                                    "Flex/WIN offering is locked; only counselor mandates may modify sign-ups.");
                        }

                        // Verify student belongs to this school (primary enrollment or home school).
                        verifyStudentAtSchool(c, req.studentId(), schoolId);

                        // 2. Check if student is already signed up for THIS offering.
                        try (PreparedStatement checkSame = c.prepareStatement("""
                                SELECT id, assignment_source
                                FROM dbo.flex_win_signups WITH (UPDLOCK, HOLDLOCK)
                                WHERE offering_id = ? AND student_id = ?
                                """)) {
                            checkSame.setLong(1, req.offeringId());
                            checkSame.setLong(2, req.studentId());
                            try (ResultSet rs = checkSame.executeQuery()) {
                                if (rs.next()) {
                                    long existingId = rs.getLong("id");
                                    String existingSource = rs.getString("assignment_source");
                                    int existingRank = FlexWinModels.assignmentPriorityRank(existingSource);
                                    if (newRank < existingRank) {
                                        throw new IllegalStateException(
                                                "Student already has a higher-priority assignment (" + existingSource
                                                        + ") in this Flex/WIN offering.");
                                    }
                                    if (newRank > existingRank) {
                                        try (PreparedStatement upd = c.prepareStatement("""
                                                UPDATE dbo.flex_win_signups
                                                   SET assignment_source = ?
                                                 WHERE id = ?
                                                """)) {
                                            upd.setString(1, source);
                                            upd.setLong(2, existingId);
                                            upd.executeUpdate();
                                        }
                                    }
                                    return new SignupResult(
                                            existingId, req.offeringId(), req.studentId(), source, null, null);
                                }
                            }
                        }

                        // 3. Check if student is already assigned to ANOTHER non-cancelled offering in the same slot.
                        Long movedFromOfferingId = null;
                        try (PreparedStatement checkConflict = c.prepareStatement("""
                                SELECT su.id, su.offering_id, su.assignment_source
                                FROM dbo.flex_win_signups AS su WITH (UPDLOCK, HOLDLOCK)
                                JOIN dbo.flex_win_offerings AS o ON o.id = su.offering_id
                                JOIN dbo.flex_win_blocks AS b ON b.id = o.flex_win_block_id
                                WHERE su.student_id = ?
                                  AND su.offering_id <> ?
                                  AND o.session_date = ?
                                  AND b.bell_period_id = ?
                                  AND o.status COLLATE DATABASE_DEFAULT <> N'cancelled'
                                """)) {
                            checkConflict.setLong(1, req.studentId());
                            checkConflict.setLong(2, req.offeringId());
                            checkConflict.setDate(3, Date.valueOf(sessionDate));
                            checkConflict.setLong(4, bellPeriodId);
                            List<long[]> conflictsToRemove = new ArrayList<>();
                            try (ResultSet rs = checkConflict.executeQuery()) {
                                while (rs.next()) {
                                    long otherSignupId = rs.getLong("id");
                                    long otherOfferingId = rs.getLong("offering_id");
                                    String otherSource = rs.getString("assignment_source");
                                    int otherRank = FlexWinModels.assignmentPriorityRank(otherSource);
                                    if (newRank <= otherRank) {
                                        throw new IllegalStateException(
                                                "Student already has an equal or higher-priority assignment ("
                                                        + otherSource + ") in another offering for this period.");
                                    }
                                    conflictsToRemove.add(new long[] {otherSignupId, otherOfferingId});
                                }
                            }
                            for (long[] pair : conflictsToRemove) {
                                try (PreparedStatement del = c.prepareStatement(
                                        "DELETE FROM dbo.flex_win_signups WHERE id = ?")) {
                                    del.setLong(1, pair[0]);
                                    del.executeUpdate();
                                }
                                movedFromOfferingId = pair[1];
                            }
                        }

                        // 4. Enforce max_seats atomically (with priority displacement of unmarked lower-priority rows).
                        int currentCount;
                        try (PreparedStatement cnt = c.prepareStatement(
                                "SELECT COUNT(*) FROM dbo.flex_win_signups WITH (UPDLOCK, HOLDLOCK) WHERE offering_id = ?")) {
                            cnt.setLong(1, req.offeringId());
                            try (ResultSet rs = cnt.executeQuery()) {
                                rs.next();
                                currentCount = rs.getInt(1);
                            }
                        }

                        Long bumpedStudentId = null;
                        if (currentCount >= maxSeats) {
                            Long victimSignupId = null;
                            Long victimStudentId = null;
                            try (PreparedStatement findVictim = c.prepareStatement("""
                                    SELECT TOP (1) id, student_id, assignment_source
                                    FROM dbo.flex_win_signups WITH (UPDLOCK, HOLDLOCK)
                                    WHERE offering_id = ?
                                      AND attendance_status COLLATE DATABASE_DEFAULT = N'unmarked'
                                      AND (
                                          CASE assignment_source
                                              WHEN N'student_choice' THEN 1
                                              WHEN N'teacher_request' THEN 2
                                              WHEN N'counselor_mandate' THEN 3
                                              ELSE 99
                                          END
                                      ) < ?
                                    ORDER BY (
                                          CASE assignment_source
                                              WHEN N'student_choice' THEN 1
                                              WHEN N'teacher_request' THEN 2
                                              WHEN N'counselor_mandate' THEN 3
                                              ELSE 99
                                          END
                                      ) ASC, created_at DESC, id DESC
                                    """)) {
                                findVictim.setLong(1, req.offeringId());
                                findVictim.setInt(2, newRank);
                                try (ResultSet rs = findVictim.executeQuery()) {
                                    if (rs.next()) {
                                        victimSignupId = rs.getLong("id");
                                        victimStudentId = rs.getLong("student_id");
                                    }
                                }
                            }
                            if (victimSignupId == null) {
                                throw new IllegalStateException(
                                        "Flex/WIN offering is at full seat capacity (" + maxSeats + " seats).");
                            }
                            try (PreparedStatement delVictim = c.prepareStatement(
                                    "DELETE FROM dbo.flex_win_signups WHERE id = ?")) {
                                delVictim.setLong(1, victimSignupId);
                                delVictim.executeUpdate();
                            }
                            bumpedStudentId = victimStudentId;
                        }

                        // 5. Insert signup row via SCOPE_IDENTITY().
                        long signupId;
                        try (PreparedStatement ins = c.prepareStatement("""
                                INSERT INTO dbo.flex_win_signups (
                                    offering_id, student_id, assignment_source, attendance_status
                                )
                                VALUES (?, ?, ?, N'unmarked');
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                """)) {
                            ins.setLong(1, req.offeringId());
                            ins.setLong(2, req.studentId());
                            ins.setString(3, source);
                            signupId = readInsertedId(ins);
                        }

                        return new SignupResult(
                                signupId,
                                req.offeringId(),
                                req.studentId(),
                                source,
                                bumpedStudentId,
                                movedFromOfferingId);
                    }));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to assign student to Flex/WIN offering", e);
        }
    }

    public void removeSignup(DataSource ds, long userId, long offeringId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope access = requireFlexScope(ds, userId);
        FlexWinOffering offering = loadOfferingById(JdbcClient.create(ds), offeringId)
                .orElseThrow(() -> new IllegalArgumentException("Flex/WIN offering not found: " + offeringId));
        if (!access.allows(offering.schoolId())) {
            throw new SecurityException("Not authorized to remove sign-ups at school " + offering.schoolId());
        }

        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM dbo.flex_win_signups WHERE offering_id = ? AND student_id = ?")) {
                    ps.setLong(1, offeringId);
                    ps.setLong(2, studentId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to remove Flex/WIN sign-up", e);
        }
    }

    // ---- Roster & Atomic Roll-Call Attendance -----------------------------------------------------------

    public Optional<OfferingRosterDetail> getOfferingRoster(DataSource ds, long userId, long offeringId) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope access = requireFlexScope(ds, userId);
        JdbcClient jdbc = JdbcClient.create(ds);

        Optional<FlexWinOffering> offeringOpt = loadOfferingById(jdbc, offeringId);
        if (offeringOpt.isEmpty()) {
            return Optional.empty();
        }
        FlexWinOffering offering = offeringOpt.get();
        if (!access.allows(offering.schoolId())) {
            throw new SecurityException("Not authorized to view Flex/WIN roster for offering " + offeringId);
        }

        List<FlexWinSignup> roster = jdbc.sql("""
                        SELECT su.id, su.offering_id, su.student_id, st.sis_id, st.first_name, st.last_name,
                               st.grade_level, su.assignment_source, su.attendance_status,
                               su.marked_by_user_id, mu.display_name AS marked_by_name,
                               su.marked_at, su.created_at
                        FROM dbo.flex_win_signups AS su
                        JOIN dbo.students AS st ON st.id = su.student_id
                        LEFT JOIN dbo.users AS mu ON mu.id = su.marked_by_user_id
                        WHERE su.offering_id = ?
                        ORDER BY st.last_name ASC, st.first_name ASC, su.id ASC
                        """)
                .param(offeringId)
                .query((rs, n) -> {
                    long mId = rs.getLong("marked_by_user_id");
                    Long markedByUserId = rs.wasNull() ? null : mId;
                    return new FlexWinSignup(
                            rs.getLong("id"),
                            rs.getLong("offering_id"),
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getString("grade_level"),
                            rs.getString("assignment_source"),
                            rs.getString("attendance_status"),
                            markedByUserId,
                            rs.getString("marked_by_name"),
                            readUtcInstant(rs, "marked_at"),
                            readUtcInstant(rs, "created_at"));
                })
                .list();

        return Optional.of(new OfferingRosterDetail(offering, roster));
    }

    /**
     * Atomically records roll-call attendance marks ({@code present}, {@code absent}, {@code tardy}, or
     * {@code unmarked}) for students enrolled in {@code offeringId}.
     *
     * @return number of roster rows updated.
     */
    public int markAttendance(
            DataSource ds, long userId, long offeringId, List<AttendanceMarkEntry> marks) {
        Objects.requireNonNull(ds, "ds");
        if (marks == null || marks.isEmpty()) {
            return 0;
        }
        SchoolScope access = requireFlexScope(ds, userId);

        // Deduplicate & validate before touching the database.
        Map<Long, String> normalizedByStudent = new LinkedHashMap<>();
        for (AttendanceMarkEntry entry : marks) {
            if (entry == null || entry.studentId() <= 0) {
                throw new IllegalArgumentException("Valid studentId is required for each attendance mark.");
            }
            normalizedByStudent.put(entry.studentId(), normalizeAttendanceStatus(entry.attendanceStatus()));
        }

        try {
            return new ActorContextConnection(ds).callAs(userId, conn ->
                    inTransaction(conn, c -> {
                        long schoolId;
                        String status;
                        try (PreparedStatement lock = c.prepareStatement("""
                                SELECT b.school_id, o.status
                                FROM dbo.flex_win_offerings AS o WITH (UPDLOCK, HOLDLOCK)
                                JOIN dbo.flex_win_blocks AS b ON b.id = o.flex_win_block_id
                                WHERE o.id = ?
                                """)) {
                            lock.setLong(1, offeringId);
                            try (ResultSet rs = lock.executeQuery()) {
                                if (!rs.next()) {
                                    throw new IllegalArgumentException("Flex/WIN offering not found: " + offeringId);
                                }
                                schoolId = rs.getLong("school_id");
                                status = rs.getString("status");
                            }
                        }

                        if (!access.allows(schoolId)) {
                            throw new SecurityException(
                                    "Not authorized to mark Flex/WIN attendance at school " + schoolId);
                        }
                        if (FlexWinModels.OFFERING_CANCELLED.equals(status)) {
                            throw new IllegalStateException("Cannot mark attendance on a cancelled offering.");
                        }

                        int updated = 0;
                        try (PreparedStatement upd = c.prepareStatement("""
                                UPDATE dbo.flex_win_signups
                                   SET attendance_status = ?,
                                       marked_by_user_id = ?,
                                       marked_at = SYSUTCDATETIME()
                                 WHERE offering_id = ? AND student_id = ?
                                """)) {
                            for (var e : normalizedByStudent.entrySet()) {
                                upd.setString(1, e.getValue());
                                upd.setLong(2, userId);
                                upd.setLong(3, offeringId);
                                upd.setLong(4, e.getKey());
                                updated += upd.executeUpdate();
                            }
                        }

                        try (PreparedStatement touch = c.prepareStatement("""
                                UPDATE dbo.flex_win_offerings
                                   SET updated_at = SYSUTCDATETIME()
                                 WHERE id = ?
                                """)) {
                            touch.setLong(1, offeringId);
                            touch.executeUpdate();
                        }

                        return updated;
                    }));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to mark Flex/WIN attendance for offering " + offeringId, e);
        }
    }

    // ---- Internal SQL & Mapping Helpers -----------------------------------------------------------------

    private static final String OFFERING_SELECT_SQL = """
            SELECT o.id, o.flex_win_block_id, b.school_id, sc.name AS school_name,
                   b.bell_period_id, bp.code AS period_code, bp.name AS period_name,
                   b.rotation_day_code, b.title AS block_title, b.category,
                   b.host_user_id, u.display_name AS host_name, b.room, b.max_seats, b.mandate_priority,
                   o.session_date, o.signup_opens_at, o.signup_closes_at, o.status,
                   ISNULL(cnt.enrolled_count, 0) AS enrolled_count,
                   ISNULL(cnt.mandate_count, 0) AS mandate_count,
                   ISNULL(cnt.present_count, 0) AS present_count,
                   ISNULL(cnt.absent_count, 0) AS absent_count,
                   ISNULL(cnt.tardy_count, 0) AS tardy_count,
                   ISNULL(cnt.unmarked_count, 0) AS unmarked_count
            FROM dbo.flex_win_offerings AS o
            JOIN dbo.flex_win_blocks AS b ON b.id = o.flex_win_block_id
            JOIN dbo.schools AS sc ON sc.id = b.school_id
            JOIN dbo.bell_periods AS bp ON bp.id = b.bell_period_id
            JOIN dbo.users AS u ON u.id = b.host_user_id
            OUTER APPLY (
                SELECT COUNT(*) AS enrolled_count,
                       SUM(CASE WHEN su.assignment_source COLLATE DATABASE_DEFAULT = N'counselor_mandate' THEN 1 ELSE 0 END) AS mandate_count,
                       SUM(CASE WHEN su.attendance_status COLLATE DATABASE_DEFAULT = N'present' THEN 1 ELSE 0 END) AS present_count,
                       SUM(CASE WHEN su.attendance_status COLLATE DATABASE_DEFAULT = N'absent' THEN 1 ELSE 0 END) AS absent_count,
                       SUM(CASE WHEN su.attendance_status COLLATE DATABASE_DEFAULT = N'tardy' THEN 1 ELSE 0 END) AS tardy_count,
                       SUM(CASE WHEN su.attendance_status COLLATE DATABASE_DEFAULT = N'unmarked' THEN 1 ELSE 0 END) AS unmarked_count
                FROM dbo.flex_win_signups AS su
                WHERE su.offering_id = o.id
            ) AS cnt
            """;

    private SchoolScope requireFlexScope(DataSource ds, long userId) {
        SchoolScope s = flexWinScope(ds, userId);
        if (s.isNone()) {
            throw new SecurityException("Not authorized for Flex/WIN scheduling.");
        }
        return s;
    }

    private static Optional<FlexWinBlock> loadBlockById(JdbcClient jdbc, long blockId) {
        return jdbc.sql("""
                        SELECT b.id, b.school_id, sc.name AS school_name, b.school_year_id,
                               b.bell_period_id, bp.code AS period_code, bp.name AS period_name,
                               b.rotation_day_code, b.title, b.category, b.host_user_id, u.display_name AS host_name,
                               b.room, b.max_seats, b.mandate_priority, b.active, b.created_at, b.updated_at
                        FROM dbo.flex_win_blocks AS b
                        JOIN dbo.schools AS sc ON sc.id = b.school_id
                        JOIN dbo.bell_periods AS bp ON bp.id = b.bell_period_id
                        JOIN dbo.users AS u ON u.id = b.host_user_id
                        WHERE b.id = ?
                        """)
                .param(blockId)
                .query(FlexWinService::mapBlock)
                .optional();
    }

    private static Optional<FlexWinOffering> loadOfferingById(JdbcClient jdbc, long offeringId) {
        return jdbc.sql(OFFERING_SELECT_SQL + " WHERE o.id = ?")
                .param(offeringId)
                .query(FlexWinService::mapOffering)
                .optional();
    }

    private static FlexWinBlock mapBlock(ResultSet rs, int rowNum) throws SQLException {
        return new FlexWinBlock(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("school_year_id"),
                rs.getLong("bell_period_id"),
                rs.getString("period_code"),
                rs.getString("period_name"),
                normalizeDay(rs.getString("rotation_day_code")),
                rs.getString("title"),
                rs.getString("category"),
                rs.getLong("host_user_id"),
                rs.getString("host_name"),
                rs.getString("room"),
                rs.getInt("max_seats"),
                rs.getBoolean("mandate_priority"),
                rs.getBoolean("active"),
                readUtcInstant(rs, "created_at"),
                readUtcInstant(rs, "updated_at"));
    }

    private static FlexWinOffering mapOffering(ResultSet rs, int rowNum) throws SQLException {
        return new FlexWinOffering(
                rs.getLong("id"),
                rs.getLong("flex_win_block_id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("bell_period_id"),
                rs.getString("period_code"),
                rs.getString("period_name"),
                normalizeDay(rs.getString("rotation_day_code")),
                rs.getString("block_title"),
                rs.getString("category"),
                rs.getLong("host_user_id"),
                rs.getString("host_name"),
                rs.getString("room"),
                rs.getInt("max_seats"),
                rs.getBoolean("mandate_priority"),
                rs.getDate("session_date").toLocalDate(),
                readUtcInstant(rs, "signup_opens_at"),
                readUtcInstant(rs, "signup_closes_at"),
                rs.getString("status"),
                rs.getInt("enrolled_count"),
                rs.getInt("mandate_count"),
                rs.getInt("present_count"),
                rs.getInt("absent_count"),
                rs.getInt("tardy_count"),
                rs.getInt("unmarked_count"));
    }

    private static void verifyPeriodBelongsToSchool(JdbcClient jdbc, long schoolId, long bellPeriodId) {
        int count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.bell_periods AS bp
                        JOIN dbo.bell_schedules AS bs ON bs.id = bp.bell_schedule_id
                        WHERE bp.id = ? AND bs.school_id = ? AND bs.active = 1
                        """)
                .params(bellPeriodId, schoolId)
                .query(Integer.class)
                .single();
        if (count == 0) {
            throw new IllegalArgumentException(
                    "Bell period " + bellPeriodId + " is not an active period at school " + schoolId);
        }
    }

    private static void verifyStudentAtSchool(Connection conn, long studentId, long schoolId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT 1
                FROM dbo.students AS s
                WHERE s.id = ?
                  AND (
                      s.school_id = ?
                      OR EXISTS (
                          SELECT 1
                          FROM dbo.enrollments AS e
                          WHERE e.student_id = s.id AND e.school_id = ? AND e.end_date IS NULL
                      )
                  )
                """)) {
            ps.setLong(1, studentId);
            ps.setLong(2, schoolId);
            ps.setLong(3, schoolId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException(
                            "Student " + studentId + " is not enrolled at school " + schoolId);
                }
            }
        }
    }

    private static boolean blockMatchesDay(String blockDayCode, String calendarDayCode) {
        if (blockDayCode == null) {
            return true;
        }
        return calendarDayCode != null && blockDayCode.equalsIgnoreCase(calendarDayCode);
    }

    private static long currentSchoolYearId(JdbcClient jdbc) {
        return jdbc.sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, ends_on DESC, id DESC")
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("No school year is configured."));
    }

    private static String schoolScopeClause(String col, SchoolScope s, List<Object> params) {
        if (s.unrestricted()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(" AND ").append(col).append(" IN (");
        int i = 0;
        for (Long id : s.schoolIds()) {
            if (i++ > 0) {
                sb.append(", ");
            }
            sb.append('?');
            params.add(id);
        }
        sb.append(')');
        return sb.toString();
    }

    @FunctionalInterface
    private interface TxCallback<T> {
        T run(Connection conn) throws SQLException;
    }

    private static <T> T inTransaction(Connection conn, TxCallback<T> work) throws SQLException {
        boolean prevAutoCommit = conn.getAutoCommit();
        if (prevAutoCommit) {
            conn.setAutoCommit(false);
        }
        try {
            T result = work.run(conn);
            if (prevAutoCommit) {
                conn.commit();
            }
            return result;
        } catch (Throwable t) {
            if (prevAutoCommit) {
                try {
                    conn.rollback();
                } catch (SQLException rb) {
                    t.addSuppressed(rb);
                }
            }
            if (t instanceof SQLException se) {
                throw se;
            }
            if (t instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(t);
        } finally {
            if (prevAutoCommit) {
                conn.setAutoCommit(true);
            }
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

    private static Calendar utcCalendar() {
        return Calendar.getInstance(UTC);
    }

    private static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column, utcCalendar());
        return ts == null ? null : ts.toInstant();
    }

    private static void setUtcTimestamp(PreparedStatement ps, int idx, Instant instant) throws SQLException {
        if (instant == null) {
            ps.setNull(idx, Types.TIMESTAMP);
        } else {
            ps.setTimestamp(idx, Timestamp.from(instant), utcCalendar());
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, value);
        }
    }

    private static void validateMaxSeats(int maxSeats) {
        if (maxSeats <= 0 || maxSeats > 250) {
            throw new IllegalArgumentException("Max seats must be between 1 and 250.");
        }
    }

    private static String normalizeCategory(String raw) {
        if (raw == null || raw.isBlank()) {
            return FlexWinModels.CATEGORY_INTERVENTION;
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case FlexWinModels.CATEGORY_INTERVENTION,
                    FlexWinModels.CATEGORY_ENRICHMENT,
                    FlexWinModels.CATEGORY_REMEDIATION,
                    FlexWinModels.CATEGORY_ADVISORY -> lower;
            default -> throw new IllegalArgumentException("Unsupported Flex/WIN category: " + raw);
        };
    }

    private static String normalizeOfferingStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Offering status is required.");
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case FlexWinModels.OFFERING_OPEN,
                    FlexWinModels.OFFERING_LOCKED,
                    FlexWinModels.OFFERING_COMPLETED,
                    FlexWinModels.OFFERING_CANCELLED -> lower;
            default -> throw new IllegalArgumentException("Unsupported offering status: " + raw);
        };
    }

    private static String normalizeAssignmentSource(String raw) {
        if (raw == null || raw.isBlank()) {
            return FlexWinModels.SOURCE_STUDENT_CHOICE;
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        FlexWinModels.assignmentPriorityRank(lower);
        return lower;
    }

    private static String normalizeAttendanceStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return FlexWinModels.ATTENDANCE_UNMARKED;
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case FlexWinModels.ATTENDANCE_UNMARKED,
                    FlexWinModels.ATTENDANCE_PRESENT,
                    FlexWinModels.ATTENDANCE_ABSENT,
                    FlexWinModels.ATTENDANCE_TARDY -> lower;
            default -> throw new IllegalArgumentException("Unsupported attendance status: " + raw);
        };
    }

    private static String normalizeDay(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String clean = raw.trim().toUpperCase(Locale.ROOT);
        return clean.length() > 16 ? clean.substring(0, 16) : clean;
    }

    private static String requireNonBlank(String raw, int maxLen, String message) {
        String clean = trimToNull(raw, maxLen);
        if (clean == null) {
            throw new IllegalArgumentException(message);
        }
        return clean;
    }

    private static String trimToNull(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        if (t.isEmpty()) {
            return null;
        }
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }
}
