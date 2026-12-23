package org.hydrogen.domain.attendance;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.ElementaryRollCallAccessDeniedException;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.HomeroomSectionHeader;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.HomeroomSheet;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.HomeroomStudentRow;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.KitchenLunchRollup;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.KitchenRoomRow;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.RoomLunchTotals;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.StudentRollCallEntry;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.SubmitHomeroomRequest;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.SubmitHomeroomResult;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Elementary AM/PM Homeroom Roll-Call + 1-Click Lunch Count &amp; Kitchen Rollup service ({@code V088},
 * Track 10A / T2-04).
 *
 * <p>Enforces:
 * <ul>
 *   <li>Strict teacher section-scope or school/district administrator &amp; clerk reach;</li>
 *   <li>Atomic single-transaction roll-call submission writing {@code dbo.elementary_ampm_marks}, mirroring to
 *       {@code dbo.attendance_records} + {@code dbo.attendance_submissions}, recomputing {@code dbo.daily_attendances}
 *       (AM+PM present &rarr; {@code present}, single present slot &rarr; {@code half_day_present}, zero present slots
 *       &rarr; {@code absent_excused}/{@code absent_unexcused}, preserving {@code clerk_override = 1} and
 *       {@code clerk_locked = 1}), upserting {@code dbo.daily_lunch_counts}, and bridging per-student lunch choices
 *       into {@code V026} {@code dbo.cafeteria_classroom_counts} (gracefully handling days without a published
 *       {@code dbo.cafeteria_menu_cycles} row);</li>
 *   <li>Auto-clearing lunch selections when a student is marked AM Absent and counting them in
 *       {@code excluded_absent_count};</li>
 *   <li>Zero exposure of confidential USDA meal eligibility tiers anywhere.</li>
 * </ul>
 */
public class ElementaryRollCallService {

    public static final String PERM_ELEMENTARY_ROLLCALL = "attendance.elementary_rollcall";
    public static final int DEFAULT_FULL_DAY_MINUTES = 360;
    private static final int MAX_NOTES_LENGTH = 300;
    private static final LocalTime DEFAULT_LUNCH_CUTOFF = LocalTime.of(9, 15);
    private static final Set<String> VALID_LUNCH_CHOICES = Set.of("hot", "cold", "sack", "milk", "home");
    private static final BigDecimal RATIO_FULL = new BigDecimal("1.0000");
    private static final BigDecimal RATIO_HALF = new BigDecimal("0.5000");
    private static final BigDecimal RATIO_ZERO = new BigDecimal("0.0000");

    private final AttendanceAccessService accessService;
    private final AttendanceCodeRepository codeRepository;
    private final AttendanceSettings settings;

    public ElementaryRollCallService(
            AttendanceAccessService accessService,
            AttendanceCodeRepository codeRepository,
            AttendanceSettings settings) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.codeRepository = Objects.requireNonNull(codeRepository, "codeRepository");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /** Today in the district's configured time zone. */
    public LocalDate today() {
        return settings.today();
    }

    /**
     * Loads the combined elementary AM/PM roll-call &amp; lunch count sheet for {@code sectionId} on {@code date},
     * enforcing teacher section scope or school/district clerk/admin reach.
     */
    public HomeroomSheet loadHomeroomSheet(DataSource ds, long actorUserId, long sectionId, LocalDate date) {
        Objects.requireNonNull(ds, "ds");
        LocalDate targetDate = date != null ? date : settings.today();
        SectionAccessContext access = requireSectionAccess(ds, actorUserId, sectionId, targetDate);

        JdbcClient jdbc = JdbcClient.create(ds);
        HomeroomSectionHeader header = loadSectionHeader(jdbc, sectionId, targetDate);
        List<AttendanceCode> selectableCodes = access.clerkOrAdmin()
                ? codeRepository.listActive(ds)
                : codeRepository.listTeacherSelectable(ds);

        List<HomeroomStudentRow> roster = loadRosterRows(jdbc, sectionId, targetDate);

        record SavedLunchMeta(RoomLunchTotals totals, String notes) {}
        Optional<SavedLunchMeta> savedLunch = jdbc.sql("""
                        SELECT hot_count, cold_count, sack_count, milk_count, home_count,
                               excluded_absent_count, notes
                        FROM dbo.daily_lunch_counts
                        WHERE school_id = ?
                          AND section_id = ?
                          AND service_date = ?
                        """)
                .params(header.schoolId(), sectionId, Date.valueOf(targetDate))
                .query((rs, n) -> new SavedLunchMeta(
                        RoomLunchTotals.of(
                                rs.getInt("hot_count"),
                                rs.getInt("cold_count"),
                                rs.getInt("sack_count"),
                                rs.getInt("milk_count"),
                                rs.getInt("home_count"),
                                rs.getInt("excluded_absent_count")),
                        rs.getString("notes")))
                .optional();

        RoomLunchTotals totals = savedLunch.map(SavedLunchMeta::totals)
                .orElseGet(() -> tallyTotalsFromRoster(roster));
        String lunchNotes = savedLunch.map(SavedLunchMeta::notes).orElse(null);

        String defaultSlot = (targetDate.equals(settings.today())
                && !settings.now().isBefore(header.pmRollcallCutoff().minusHours(1))) ? "PM" : "AM";

        return new HomeroomSheet(header, targetDate, defaultSlot, selectableCodes, roster, totals, lunchNotes);
    }

    /**
     * Atomically submits elementary AM/PM attendance marks and 1-click lunch counts for {@code sectionId}
     * on {@code date}, preserving {@code clerk_locked = 1} and {@code daily_attendances.clerk_override = 1},
     * auto-clearing lunch for AM-absent students, mirroring to {@code dbo.attendance_records} and
     * {@code dbo.attendance_submissions}, recomputing {@code dbo.daily_attendances}, upserting
     * {@code dbo.daily_lunch_counts}, and bridging choices into {@code V026} {@code dbo.cafeteria_classroom_counts}.
     */
    public SubmitHomeroomResult submitHomeroomRollCall(
            DataSource ds,
            long actorUserId,
            long sectionId,
            LocalDate date,
            SubmitHomeroomRequest request) {
        Objects.requireNonNull(ds, "ds");
        LocalDate targetDate = date != null ? date : settings.today();
        SectionAccessContext access = requireSectionAccess(ds, actorUserId, sectionId, targetDate);

        String activeSession = normalizeActiveSession(request == null ? null : request.activeSession());
        String cleanNotes = AttendanceDb.clean(request == null ? null : request.notes());
        if (cleanNotes != null && cleanNotes.length() > MAX_NOTES_LENGTH) {
            return SubmitHomeroomResult.failure(
                    sectionId, targetDate, "Lunch notes can be at most " + MAX_NOTES_LENGTH + " characters.");
        }

        Map<Long, StudentRollCallEntry> inputByStudent = new LinkedHashMap<>();
        if (request != null && request.entries() != null) {
            for (StudentRollCallEntry entry : request.entries()) {
                if (entry != null && entry.studentId() > 0) {
                    inputByStudent.put(entry.studentId(), entry);
                }
            }
        }

        Instant now = settings.clock().instant();
        return AttendanceDb.auditedInTransaction(
                ds,
                actorUserId,
                conn -> executeHomeroomSubmission(
                        conn, actorUserId, sectionId, targetDate, access, activeSession, inputByStudent, cleanNotes, now));
    }

    /**
     * Loads the building-wide Kitchen Lunch Rollup for {@code schoolId} on {@code date}:
     * Hot/Cold/Sack/Milk/Home totals, room submission timestamps, and absent exclusions.
     *
     * <p>Strictly operational: NEVER queries or returns confidential USDA meal eligibility tiers.
     */
    public KitchenLunchRollup loadKitchenLunchRollup(DataSource ds, long actorUserId, long schoolId, LocalDate date) {
        Objects.requireNonNull(ds, "ds");
        if (schoolId <= 0) {
            throw new IllegalArgumentException("Valid schoolId is required.");
        }
        requireKitchenRollupAccess(ds, actorUserId, schoolId);

        LocalDate targetDate = date != null ? date : settings.today();
        JdbcClient jdbc = JdbcClient.create(ds);

        String schoolName = jdbc.sql("SELECT name FROM dbo.schools WHERE id = ? AND active = 1")
                .param(schoolId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Active school not found: " + schoolId));

        LocalTime cutoff = jdbc.sql("SELECT lunch_count_cutoff_time FROM dbo.cafeteria_school_settings WHERE school_id = ?")
                .param(schoolId)
                .query((rs, n) -> {
                    Time t = rs.getTime("lunch_count_cutoff_time");
                    return t == null ? DEFAULT_LUNCH_CUTOFF : t.toLocalTime();
                })
                .optional()
                .orElse(DEFAULT_LUNCH_CUTOFF);

        LocalDate localToday = settings.today();
        boolean pastCutoff = targetDate.isBefore(localToday)
                || (targetDate.equals(localToday) && settings.now().isAfter(cutoff));

        long yearId = jdbc.sql("""
                        SELECT TOP (1) id
                        FROM dbo.school_years
                        WHERE starts_on <= ? AND ends_on >= ?
                        ORDER BY is_current DESC, starts_on DESC, id DESC
                        """)
                .params(Date.valueOf(targetDate), Date.valueOf(targetDate))
                .query(Long.class)
                .optional()
                .orElseGet(() -> jdbc.sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC")
                        .query(Long.class)
                        .optional()
                        .orElse(0L));

        List<KitchenRoomRow> rooms = yearId <= 0 ? List.of() : jdbc.sql("""
                        SELECT sec.id AS section_id,
                               COALESCE(
                                   NULLIF(LTRIM(RTRIM(sec.room COLLATE DATABASE_DEFAULT)), N''),
                                   sec.section_number COLLATE DATABASE_DEFAULT) AS room_label,
                               c.title AS course_title,
                               sec.section_number,
                               COALESCE(tu.display_name COLLATE DATABASE_DEFAULT, N'Unassigned') AS teacher_name,
                               (SELECT COUNT(*) FROM dbo.student_schedules ss
                                  JOIN dbo.students st ON st.id = ss.student_id
                                   AND st.status COLLATE DATABASE_DEFAULT = N'active'
                                 WHERE ss.section_id = sec.id
                                   AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                                   AND ss.start_date <= ?
                                   AND (ss.end_date IS NULL OR ss.end_date >= ?)) AS enrolled_count,
                               dlc.id AS lunch_count_id,
                               COALESCE(dlc.hot_count, 0) AS hot_count,
                               COALESCE(dlc.cold_count, 0) AS cold_count,
                               COALESCE(dlc.sack_count, 0) AS sack_count,
                               COALESCE(dlc.milk_count, 0) AS milk_count,
                               COALESCE(dlc.home_count, 0) AS home_count,
                               COALESCE(dlc.excluded_absent_count, 0) AS excluded_absent_count,
                               dlc.notes,
                               su.display_name AS submitted_by_name,
                               dlc.submitted_at,
                               dlc.synced_to_cafeteria_at
                        FROM dbo.sections sec
                        JOIN dbo.courses c ON c.id = sec.course_id
                        LEFT JOIN dbo.bell_periods bp ON bp.id = sec.bell_period_id
                        OUTER APPLY (
                            SELECT TOP (1) st.user_id
                            FROM dbo.section_teachers st
                            WHERE st.section_id = sec.id
                              AND st.active = 1
                              AND (st.starts_on IS NULL OR st.starts_on <= ?)
                              AND (st.ends_on IS NULL OR st.ends_on >= ?)
                            ORDER BY CASE WHEN st.teacher_role COLLATE DATABASE_DEFAULT = N'primary' THEN 0 ELSE 1 END,
                                     st.id ASC
                        ) pt
                        LEFT JOIN dbo.users tu ON tu.id = pt.user_id
                        LEFT JOIN dbo.daily_lunch_counts dlc
                          ON dlc.school_id = sec.school_id
                         AND dlc.section_id = sec.id
                         AND dlc.service_date = ?
                        LEFT JOIN dbo.users su ON su.id = dlc.submitted_by_user_id
                        WHERE sec.school_id = ?
                          AND sec.school_year_id = ?
                          AND sec.active = 1
                          AND sec.takes_attendance = 1
                        ORDER BY CASE WHEN COALESCE(bp.is_homeroom, 0) = 1 THEN 0 ELSE 1 END,
                                 COALESCE(bp.sort_order, 0), sec.room, sec.section_number, sec.id
                        """)
                .params(Date.valueOf(targetDate), Date.valueOf(targetDate),
                        Date.valueOf(targetDate), Date.valueOf(targetDate),
                        Date.valueOf(targetDate), schoolId, yearId)
                .query((rs, n) -> {
                    long secId = rs.getLong("section_id");
                    rs.getLong("lunch_count_id");
                    boolean submitted = !rs.wasNull();
                    RoomLunchTotals roomTotals = RoomLunchTotals.of(
                            rs.getInt("hot_count"),
                            rs.getInt("cold_count"),
                            rs.getInt("sack_count"),
                            rs.getInt("milk_count"),
                            rs.getInt("home_count"),
                            rs.getInt("excluded_absent_count"));
                    return new KitchenRoomRow(
                            secId,
                            rs.getString("room_label"),
                            rs.getString("course_title"),
                            rs.getString("section_number"),
                            rs.getString("teacher_name"),
                            rs.getInt("enrolled_count"),
                            submitted,
                            roomTotals,
                            rs.getString("notes"),
                            rs.getString("submitted_by_name"),
                            fromUtcTimestamp(rs.getTimestamp("submitted_at")),
                            fromUtcTimestamp(rs.getTimestamp("synced_to_cafeteria_at")),
                            "/attendance/elementary/" + secId + "?date=" + targetDate);
                })
                .list();

        int submittedRooms = 0;
        int hot = 0;
        int cold = 0;
        int sack = 0;
        int milk = 0;
        int home = 0;
        int excluded = 0;
        for (KitchenRoomRow r : rooms) {
            if (r.submitted()) {
                submittedRooms++;
            }
            hot += r.totals().hotCount();
            cold += r.totals().coldCount();
            sack += r.totals().sackCount();
            milk += r.totals().milkCount();
            home += r.totals().homeCount();
            excluded += r.totals().excludedAbsentCount();
        }

        return new KitchenLunchRollup(
                schoolId,
                schoolName,
                targetDate,
                cutoff,
                pastCutoff,
                rooms.size(),
                submittedRooms,
                Math.max(0, rooms.size() - submittedRooms),
                RoomLunchTotals.of(hot, cold, sack, milk, home, excluded),
                rooms,
                settings.clock().instant());
    }

    // ---- Atomic Submission Engine ----------------------------------------------------------------------

    private record SectionAccessContext(long schoolId, Long hostSchoolId, boolean clerkOrAdmin) {}

    private record ExistingRosterState(
            long studentId,
            long homeSchoolId,
            Long amCodeId,
            String amLunchChoice,
            boolean amClerkLocked,
            Long pmCodeId,
            boolean pmClerkLocked,
            Long recordCodeId,
            boolean recordClerkLocked,
            boolean dailyClerkOverride,
            String dailyStatus) {}

    private record MenuCycleChoice(long id, String shortCode, String optionLabel) {}

    private SubmitHomeroomResult executeHomeroomSubmission(
            Connection conn,
            long actorUserId,
            long sectionId,
            LocalDate targetDate,
            SectionAccessContext access,
            String activeSession,
            Map<Long, StudentRollCallEntry> inputByStudent,
            String cleanNotes,
            Instant now) throws SQLException {
        Date sqlDate = Date.valueOf(targetDate);
        Timestamp nowTs = toUtcTimestamp(now);

        // 1. Validate section and determine instructional minutes.
        long offeringSchoolId;
        long takenAtSchoolId;
        boolean takesAttendance;
        boolean active;
        int sectionMinutes = DailyAttendanceRollupService.DEFAULT_PERIOD_MINUTES;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT s.school_id,
                       COALESCE(s.host_school_id, s.school_id) AS taken_at_school_id,
                       s.takes_attendance,
                       s.active,
                       bp.instructional_minutes
                FROM dbo.sections s
                LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
                WHERE s.id = ?
                """)) {
            ps.setLong(1, sectionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return SubmitHomeroomResult.failure(sectionId, targetDate, "Section not found.");
                }
                offeringSchoolId = rs.getLong("school_id");
                takenAtSchoolId = rs.getLong("taken_at_school_id");
                takesAttendance = rs.getBoolean("takes_attendance");
                active = rs.getBoolean("active");
                int mins = rs.getInt("instructional_minutes");
                if (!rs.wasNull() && mins > 0) {
                    sectionMinutes = mins;
                }
            }
        }
        if (!active || !takesAttendance) {
            return SubmitHomeroomResult.failure(sectionId, targetDate, "Section is inactive or does not take attendance.");
        }

        // 2. Load active attendance codes.
        Map<String, AttendanceCode> codesByCode = codeRepository.activeByCode(conn);
        Map<Long, AttendanceCode> codesById = new HashMap<>();
        for (AttendanceCode c : codesByCode.values()) {
            codesById.put(c.id(), c);
        }
        AttendanceCode defaultPresent = codesByCode.values().stream()
                .filter(c -> c.defaultPresent() && c.teacherSelectable())
                .findFirst()
                .orElseGet(() -> codesByCode.values().stream()
                        .filter(AttendanceCode::countsAsPresent)
                        .findFirst()
                        .orElse(null));
        if (defaultPresent == null) {
            return SubmitHomeroomResult.failure(sectionId, targetDate, "Default Present attendance code is missing.");
        }

        // 3. Load active roster student IDs and acquire attendance-day locks in ascending student-id order.
        List<Long> rosterStudentIds = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT ss.student_id
                FROM dbo.student_schedules ss
                JOIN dbo.students st ON st.id = ss.student_id
                 AND st.status COLLATE DATABASE_DEFAULT = N'active'
                WHERE ss.section_id = ?
                  AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                  AND ss.start_date <= ?
                  AND (ss.end_date IS NULL OR ss.end_date >= ?)
                ORDER BY ss.student_id ASC
                """)) {
            ps.setLong(1, sectionId);
            ps.setDate(2, sqlDate);
            ps.setDate(3, sqlDate);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rosterStudentIds.add(rs.getLong("student_id"));
                }
            }
        }

        if (!rosterStudentIds.isEmpty()) {
            String lockIdsJson = AttendanceDb.sortedIdsJson(rosterStudentIds);
            try (PreparedStatement lockPs = conn.prepareStatement("SET NOCOUNT ON;\n" + AttendanceDb.LOCK_STUDENT_DAYS)) {
                lockPs.setString(1, lockIdsJson);
                lockPs.setDate(2, sqlDate);
                lockPs.execute();
            }
        }

        // 4. Read current roster marks + locks + daily overrides under lock.
        List<ExistingRosterState> roster = new ArrayList<>(rosterStudentIds.size());
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT ss.student_id,
                       COALESCE(pe.school_id, st.school_id) AS home_school_id,
                       am.attendance_code_id AS am_code_id,
                       am.lunch_choice AS am_lunch_choice,
                       ISNULL(am.clerk_locked, 0) AS am_clerk_locked,
                       pm.attendance_code_id AS pm_code_id,
                       ISNULL(pm.clerk_locked, 0) AS pm_clerk_locked,
                       ar.attendance_code_id AS rec_code_id,
                       ISNULL(ar.clerk_locked, 0) AS rec_clerk_locked,
                       ISNULL(da.clerk_override, 0) AS daily_clerk_override,
                       da.daily_status
                FROM dbo.student_schedules ss
                JOIN dbo.students st ON st.id = ss.student_id
                 AND st.status COLLATE DATABASE_DEFAULT = N'active'
                OUTER APPLY (
                    SELECT TOP (1) e.school_id
                    FROM dbo.enrollments e
                    WHERE e.student_id = st.id
                      AND e.is_primary = 1
                      AND e.start_date <= ?
                      AND (e.end_date IS NULL OR e.end_date >= ?)
                    ORDER BY e.start_date DESC, e.id DESC
                ) pe
                LEFT JOIN dbo.elementary_ampm_marks am
                  ON am.student_id = ss.student_id
                 AND am.section_id = ss.section_id
                 AND am.attendance_date = ?
                 AND am.session_slot COLLATE DATABASE_DEFAULT = N'AM'
                LEFT JOIN dbo.elementary_ampm_marks pm
                  ON pm.student_id = ss.student_id
                 AND pm.section_id = ss.section_id
                 AND pm.attendance_date = ?
                 AND pm.session_slot COLLATE DATABASE_DEFAULT = N'PM'
                LEFT JOIN dbo.attendance_records ar
                  ON ar.student_id = ss.student_id
                 AND ar.section_id = ss.section_id
                 AND ar.attendance_date = ?
                LEFT JOIN dbo.daily_attendances da
                  ON da.student_id = ss.student_id
                 AND da.attendance_date = ?
                WHERE ss.section_id = ?
                  AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                  AND ss.start_date <= ?
                  AND (ss.end_date IS NULL OR ss.end_date >= ?)
                ORDER BY ss.student_id ASC
                """)) {
            ps.setDate(1, sqlDate);
            ps.setDate(2, sqlDate);
            ps.setDate(3, sqlDate);
            ps.setDate(4, sqlDate);
            ps.setDate(5, sqlDate);
            ps.setDate(6, sqlDate);
            ps.setLong(7, sectionId);
            ps.setDate(8, sqlDate);
            ps.setDate(9, sqlDate);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    roster.add(new ExistingRosterState(
                            rs.getLong("student_id"),
                            rs.getLong("home_school_id"),
                            nullableLong(rs, "am_code_id"),
                            rs.getString("am_lunch_choice"),
                            rs.getBoolean("am_clerk_locked"),
                            nullableLong(rs, "pm_code_id"),
                            rs.getBoolean("pm_clerk_locked"),
                            nullableLong(rs, "rec_code_id"),
                            rs.getBoolean("rec_clerk_locked"),
                            rs.getBoolean("daily_clerk_override"),
                            rs.getString("daily_status")));
                }
            }
        }

        // 5. Compute effective AM, PM, and lunch decisions for each student.
        record ComputedStudent(
                long studentId,
                long homeSchoolId,
                AttendanceCode amCode,
                boolean writeAm,
                AttendanceCode pmCode,
                boolean writePm,
                String lunchChoice,
                boolean amAbsent,
                boolean recordLocked,
                boolean dailyOverride) {}

        List<ComputedStudent> computed = new ArrayList<>(roster.size());
        List<Long> skippedLockedStudentIds = new ArrayList<>();
        int hotCount = 0;
        int coldCount = 0;
        int sackCount = 0;
        int milkCount = 0;
        int homeCount = 0;
        int excludedAbsentCount = 0;

        for (ExistingRosterState r : roster) {
            StudentRollCallEntry input = inputByStudent.get(r.studentId());
            AttendanceCode existingAm = r.amCodeId() == null ? null : codesById.get(r.amCodeId());
            AttendanceCode existingPm = r.pmCodeId() == null ? null : codesById.get(r.pmCodeId());

            boolean amLocked = r.amClerkLocked() || r.recordClerkLocked() || r.dailyClerkOverride();
            boolean pmLocked = r.pmClerkLocked() || r.recordClerkLocked() || r.dailyClerkOverride();
            if (amLocked || pmLocked) {
                skippedLockedStudentIds.add(r.studentId());
            }

            // Resolve AM code
            AttendanceCode effectiveAm = existingAm;
            boolean writeAm = false;
            if (!amLocked) {
                String reqAm = input == null ? null : AttendanceDb.clean(input.amCode());
                if (reqAm != null) {
                    AttendanceCode resolved = resolveRequestedCode(reqAm, existingAm, codesByCode, access.clerkOrAdmin());
                    if (resolved == null) {
                        return SubmitHomeroomResult.failure(
                                sectionId, targetDate, "Invalid or restricted AM attendance code: " + reqAm);
                    }
                    effectiveAm = resolved;
                    writeAm = true;
                } else if (("AM".equals(activeSession) || "BOTH".equals(activeSession)) && effectiveAm == null) {
                    effectiveAm = defaultPresent;
                    writeAm = true;
                }
            }

            // Resolve PM code
            AttendanceCode effectivePm = existingPm;
            boolean writePm = false;
            if (!pmLocked) {
                String reqPm = input == null ? null : AttendanceDb.clean(input.pmCode());
                if (reqPm != null) {
                    AttendanceCode resolved = resolveRequestedCode(reqPm, existingPm, codesByCode, access.clerkOrAdmin());
                    if (resolved == null) {
                        return SubmitHomeroomResult.failure(
                                sectionId, targetDate, "Invalid or restricted PM attendance code: " + reqPm);
                    }
                    effectivePm = resolved;
                    writePm = true;
                } else if (("PM".equals(activeSession) || "BOTH".equals(activeSession)) && effectivePm == null) {
                    effectivePm = defaultPresent;
                    writePm = true;
                }
            }

            // Determine AM absence status
            boolean amAbsent = isAbsentCode(effectiveAm)
                    || (effectiveAm == null && r.dailyClerkOverride() && isAbsentDailyStatus(r.dailyStatus()));

            // Resolve lunch choice (auto-clearing whenever AM is absent)
            String effectiveLunch;
            if (amAbsent) {
                effectiveLunch = null;
                excludedAbsentCount++;
                if (effectiveAm != null && !amLocked) {
                    writeAm = true; // Ensure any prior lunch_choice on AM row is cleared in DB.
                }
            } else {
                String rawLunch = input == null ? null : AttendanceDb.clean(input.lunchChoice());
                if (input != null && input.lunchChoice() != null) {
                    if (rawLunch == null) {
                        effectiveLunch = null;
                    } else {
                        String normLunch = rawLunch.toLowerCase(Locale.ROOT);
                        if (!VALID_LUNCH_CHOICES.contains(normLunch)) {
                            return SubmitHomeroomResult.failure(
                                    sectionId, targetDate, "Invalid lunch choice: " + rawLunch);
                        }
                        effectiveLunch = normLunch;
                    }
                    if (effectiveAm != null && !amLocked) {
                        writeAm = true;
                    }
                } else {
                    effectiveLunch = r.amLunchChoice();
                }

                if (effectiveLunch != null) {
                    switch (effectiveLunch) {
                        case "hot" -> hotCount++;
                        case "cold" -> coldCount++;
                        case "sack" -> sackCount++;
                        case "milk" -> milkCount++;
                        case "home" -> homeCount++;
                        default -> { /* validated above */ }
                    }
                }
            }

            computed.add(new ComputedStudent(
                    r.studentId(),
                    r.homeSchoolId(),
                    effectiveAm,
                    writeAm,
                    effectivePm,
                    writePm,
                    effectiveLunch,
                    amAbsent,
                    r.recordClerkLocked(),
                    r.dailyClerkOverride()));
        }

        // 6. Upsert dbo.elementary_ampm_marks (skipping clerk_locked = 1).
        int savedMarksCount = 0;
        try (PreparedStatement ps = conn.prepareStatement("""
                MERGE dbo.elementary_ampm_marks WITH (HOLDLOCK) AS target
                USING (SELECT ? AS student_id, ? AS section_id, ? AS attendance_date, ? AS session_slot) AS src
                   ON target.student_id = src.student_id
                  AND target.section_id = src.section_id
                  AND target.attendance_date = src.attendance_date
                  AND target.session_slot COLLATE DATABASE_DEFAULT = src.session_slot COLLATE DATABASE_DEFAULT
                WHEN MATCHED AND target.clerk_locked = 0 THEN
                    UPDATE SET
                        school_id = ?,
                        attendance_code_id = ?,
                        lunch_choice = ?,
                        recorded_by_user_id = ?,
                        recorded_at = ?
                WHEN NOT MATCHED THEN
                    INSERT (school_id, section_id, student_id, attendance_date, session_slot,
                            attendance_code_id, lunch_choice, clerk_locked, recorded_by_user_id, recorded_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?);
                """)) {
            for (ComputedStudent st : computed) {
                if (st.writeAm() && st.amCode() != null) {
                    bindAmPmMerge(ps, offeringSchoolId, sectionId, st.studentId(), sqlDate, "AM",
                            st.amCode().id(), st.lunchChoice(), actorUserId, nowTs);
                    ps.executeUpdate();
                    savedMarksCount++;
                }
                if (st.writePm() && st.pmCode() != null) {
                    bindAmPmMerge(ps, offeringSchoolId, sectionId, st.studentId(), sqlDate, "PM",
                            st.pmCode().id(), null, actorUserId, nowTs);
                    ps.executeUpdate();
                    savedMarksCount++;
                }
            }
        }

        // 7. Mirror to dbo.attendance_records (skipping clerk_locked = 1).
        String recordSource = access.clerkOrAdmin() ? "clerk" : "teacher";
        try (PreparedStatement ps = conn.prepareStatement("""
                MERGE dbo.attendance_records WITH (HOLDLOCK) AS target
                USING (SELECT ? AS student_id, ? AS section_id, ? AS attendance_date) AS src
                   ON target.student_id = src.student_id
                  AND target.section_id = src.section_id
                  AND target.attendance_date = src.attendance_date
                WHEN MATCHED AND target.clerk_locked = 0 THEN
                    UPDATE SET
                        school_id = ?,
                        attendance_code_id = ?,
                        minutes_present = ?,
                        minutes_possible = ?,
                        source = ?,
                        recorded_by_user_id = ?,
                        recorded_at = ?,
                        updated_at = ?
                WHEN NOT MATCHED THEN
                    INSERT (student_id, section_id, school_id, attendance_date, attendance_code_id,
                            minutes_present, minutes_possible, comment, source, recorded_by_user_id,
                            recorded_at, clerk_locked, locked_by_user_id, locked_at, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, 0, NULL, NULL, ?, ?);
                """)) {
            for (ComputedStudent st : computed) {
                if (st.recordLocked() || st.dailyOverride()) {
                    continue;
                }
                AttendanceCode mirrorCode = pickMirrorCode(activeSession, st.amCode(), st.pmCode());
                if (mirrorCode == null) {
                    continue;
                }
                int minsPresent = mirrorCode.countsAsPresent() ? sectionMinutes : 0;
                ps.setLong(1, st.studentId());
                ps.setLong(2, sectionId);
                ps.setDate(3, sqlDate);
                ps.setLong(4, takenAtSchoolId);
                ps.setLong(5, mirrorCode.id());
                ps.setInt(6, minsPresent);
                ps.setInt(7, sectionMinutes);
                ps.setString(8, recordSource);
                ps.setLong(9, actorUserId);
                ps.setTimestamp(10, nowTs);
                ps.setTimestamp(11, nowTs);
                ps.setLong(12, st.studentId());
                ps.setLong(13, sectionId);
                ps.setLong(14, takenAtSchoolId);
                ps.setDate(15, sqlDate);
                ps.setLong(16, mirrorCode.id());
                ps.setInt(17, minsPresent);
                ps.setInt(18, sectionMinutes);
                ps.setString(19, recordSource);
                ps.setLong(20, actorUserId);
                ps.setTimestamp(21, nowTs);
                ps.setTimestamp(22, nowTs);
                ps.setTimestamp(23, nowTs);
                ps.executeUpdate();
            }
        }

        // 8. Upsert dbo.attendance_submissions and read back its ID (zero OUTPUT INSERTED.id).
        try (PreparedStatement ps = conn.prepareStatement("""
                MERGE dbo.attendance_submissions WITH (HOLDLOCK) AS target
                USING (SELECT ? AS section_id, ? AS attendance_date) AS src
                   ON target.section_id = src.section_id
                  AND target.attendance_date = src.attendance_date
                WHEN MATCHED THEN
                    UPDATE SET
                        submitted_by_user_id = ?,
                        submitted_at = ?,
                        student_count = ?
                WHEN NOT MATCHED THEN
                    INSERT (section_id, attendance_date, submitted_by_user_id, submitted_at, student_count)
                    VALUES (?, ?, ?, ?, ?);
                """)) {
            ps.setLong(1, sectionId);
            ps.setDate(2, sqlDate);
            ps.setLong(3, actorUserId);
            ps.setTimestamp(4, nowTs);
            ps.setInt(5, roster.size());
            ps.setLong(6, sectionId);
            ps.setDate(7, sqlDate);
            ps.setLong(8, actorUserId);
            ps.setTimestamp(9, nowTs);
            ps.setInt(10, roster.size());
            ps.executeUpdate();
        }
        Long submissionId = querySingleLong(
                conn,
                "SELECT id FROM dbo.attendance_submissions WHERE section_id = ? AND attendance_date = ?",
                sectionId, sqlDate);

        // 9. Recompute dbo.daily_attendances using AM/PM elementary rollup semantics (respecting clerk_override = 1).
        int fullDayMinutes = DEFAULT_FULL_DAY_MINUTES;
        int halfDayMinutes = fullDayMinutes / 2;
        int dailyUpdatedCount = 0;
        try (PreparedStatement ps = conn.prepareStatement("""
                MERGE dbo.daily_attendances WITH (HOLDLOCK) AS target
                USING (SELECT ? AS student_id, ? AS attendance_date) AS src
                   ON target.student_id = src.student_id
                  AND target.attendance_date = src.attendance_date
                WHEN MATCHED AND target.clerk_override = 0 THEN
                    UPDATE SET
                        home_school_id = ?,
                        daily_status = ?,
                        minutes_present = ?,
                        minutes_scheduled = ?,
                        attendance_ratio = ?,
                        computed_at = ?,
                        updated_at = ?
                WHEN NOT MATCHED THEN
                    INSERT (student_id, home_school_id, attendance_date, daily_status, minutes_present,
                            minutes_scheduled, attendance_ratio, clerk_override, computed_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?);
                """)) {
            for (ComputedStudent st : computed) {
                if (st.dailyOverride()) {
                    continue;
                }
                if (st.amCode() == null && st.pmCode() == null) {
                    continue;
                }
                int presentSlots = (st.amCode() != null && st.amCode().countsAsPresent() ? 1 : 0)
                        + (st.pmCode() != null && st.pmCode().countsAsPresent() ? 1 : 0);

                String dailyStatus;
                int minutesPresent;
                BigDecimal ratio;
                if (presentSlots == 2) {
                    dailyStatus = "present";
                    minutesPresent = fullDayMinutes;
                    ratio = RATIO_FULL;
                } else if (presentSlots == 1) {
                    dailyStatus = "half_day_present";
                    minutesPresent = halfDayMinutes;
                    ratio = RATIO_HALF;
                } else {
                    boolean allExcused = true;
                    if (st.amCode() != null && !st.amCode().isAbsentExcused()) {
                        allExcused = false;
                    }
                    if (st.pmCode() != null && !st.pmCode().isAbsentExcused()) {
                        allExcused = false;
                    }
                    dailyStatus = allExcused ? "absent_excused" : "absent_unexcused";
                    minutesPresent = 0;
                    ratio = RATIO_ZERO;
                }

                ps.setLong(1, st.studentId());
                ps.setDate(2, sqlDate);
                ps.setLong(3, st.homeSchoolId());
                ps.setString(4, dailyStatus);
                ps.setInt(5, minutesPresent);
                ps.setInt(6, fullDayMinutes);
                ps.setBigDecimal(7, ratio);
                ps.setTimestamp(8, nowTs);
                ps.setTimestamp(9, nowTs);
                ps.setLong(10, st.studentId());
                ps.setLong(11, st.homeSchoolId());
                ps.setDate(12, sqlDate);
                ps.setString(13, dailyStatus);
                ps.setInt(14, minutesPresent);
                ps.setInt(15, fullDayMinutes);
                ps.setBigDecimal(16, ratio);
                ps.setTimestamp(17, nowTs);
                ps.setTimestamp(18, nowTs);
                dailyUpdatedCount += ps.executeUpdate();
            }
        }

        // 10. Sync per-student lunch choices into V026 dbo.cafeteria_classroom_counts (gracefully handling missing menu cycles).
        List<MenuCycleChoice> menuCycles = loadActiveLunchMenuCycles(conn, offeringSchoolId, sqlDate);
        boolean menuCyclesAvailable = !menuCycles.isEmpty();
        int cafeteriaSyncedCount = 0;

        try (PreparedStatement mergePs = conn.prepareStatement("""
                MERGE dbo.cafeteria_classroom_counts WITH (HOLDLOCK) AS target
                USING (SELECT ? AS student_id, ? AS service_date) AS src
                   ON target.student_id = src.student_id
                  AND target.service_date = src.service_date
                WHEN MATCHED THEN
                    UPDATE SET
                        school_id = ?,
                        section_id = ?,
                        choice_type = ?,
                        menu_cycle_id = ?,
                        recorded_by_user_id = ?,
                        recorded_at = ?
                WHEN NOT MATCHED THEN
                    INSERT (school_id, section_id, student_id, service_date,
                            choice_type, menu_cycle_id, recorded_by_user_id, recorded_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?);
                """);
             PreparedStatement deletePs = conn.prepareStatement("""
                DELETE FROM dbo.cafeteria_classroom_counts
                WHERE student_id = ?
                  AND section_id = ?
                  AND service_date = ?
                """)) {
            for (ComputedStudent st : computed) {
                String choice = st.lunchChoice();
                if (choice == null || st.amAbsent()) {
                    deletePs.setLong(1, st.studentId());
                    deletePs.setLong(2, sectionId);
                    deletePs.setDate(3, sqlDate);
                    deletePs.executeUpdate();
                    continue;
                }
                if ("home".equals(choice)) {
                    bindCafeteriaCountMerge(mergePs, offeringSchoolId, sectionId, st.studentId(), sqlDate,
                            "brought_from_home", null, actorUserId, nowTs);
                    mergePs.executeUpdate();
                    cafeteriaSyncedCount++;
                } else {
                    Long cycleId = matchMenuCycleId(choice, menuCycles);
                    if (cycleId != null) {
                        bindCafeteriaCountMerge(mergePs, offeringSchoolId, sectionId, st.studentId(), sqlDate,
                                "menu_option", cycleId, actorUserId, nowTs);
                        mergePs.executeUpdate();
                        cafeteriaSyncedCount++;
                    }
                    // When no active cafeteria_menu_cycles row exists for the school/date, gracefully skip
                    // inserting menu_option into cafeteria_classroom_counts to honor ck_caf_clc_cycle_req.
                }
            }
        }

        Timestamp syncedAtTs = (cafeteriaSyncedCount > 0 || menuCyclesAvailable) ? nowTs : null;

        // 11. Upsert dbo.daily_lunch_counts and read back its ID (zero OUTPUT INSERTED.id).
        try (PreparedStatement ps = conn.prepareStatement("""
                MERGE dbo.daily_lunch_counts WITH (HOLDLOCK) AS target
                USING (SELECT ? AS school_id, ? AS section_id, ? AS service_date) AS src
                   ON target.school_id = src.school_id
                  AND target.section_id = src.section_id
                  AND target.service_date = src.service_date
                WHEN MATCHED THEN
                    UPDATE SET
                        hot_count = ?,
                        cold_count = ?,
                        sack_count = ?,
                        milk_count = ?,
                        home_count = ?,
                        excluded_absent_count = ?,
                        notes = ?,
                        submitted_by_user_id = ?,
                        submitted_at = ?,
                        synced_to_cafeteria_at = COALESCE(?, target.synced_to_cafeteria_at)
                WHEN NOT MATCHED THEN
                    INSERT (school_id, section_id, service_date, hot_count, cold_count, sack_count,
                            milk_count, home_count, excluded_absent_count, notes,
                            submitted_by_user_id, submitted_at, synced_to_cafeteria_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                """)) {
            int i = 1;
            ps.setLong(i++, offeringSchoolId);
            ps.setLong(i++, sectionId);
            ps.setDate(i++, sqlDate);
            ps.setInt(i++, hotCount);
            ps.setInt(i++, coldCount);
            ps.setInt(i++, sackCount);
            ps.setInt(i++, milkCount);
            ps.setInt(i++, homeCount);
            ps.setInt(i++, excludedAbsentCount);
            if (cleanNotes != null) {
                ps.setString(i++, cleanNotes);
            } else {
                ps.setNull(i++, Types.NVARCHAR);
            }
            ps.setLong(i++, actorUserId);
            ps.setTimestamp(i++, nowTs);
            if (syncedAtTs != null) {
                ps.setTimestamp(i++, syncedAtTs);
            } else {
                ps.setNull(i++, Types.TIMESTAMP);
            }
            ps.setLong(i++, offeringSchoolId);
            ps.setLong(i++, sectionId);
            ps.setDate(i++, sqlDate);
            ps.setInt(i++, hotCount);
            ps.setInt(i++, coldCount);
            ps.setInt(i++, sackCount);
            ps.setInt(i++, milkCount);
            ps.setInt(i++, homeCount);
            ps.setInt(i++, excludedAbsentCount);
            if (cleanNotes != null) {
                ps.setString(i++, cleanNotes);
            } else {
                ps.setNull(i++, Types.NVARCHAR);
            }
            ps.setLong(i++, actorUserId);
            ps.setTimestamp(i++, nowTs);
            if (syncedAtTs != null) {
                ps.setTimestamp(i, syncedAtTs);
            } else {
                ps.setNull(i, Types.TIMESTAMP);
            }
            ps.executeUpdate();
        }

        Long dailyLunchCountId = querySingleLong(
                conn,
                "SELECT id FROM dbo.daily_lunch_counts WHERE school_id = ? AND section_id = ? AND service_date = ?",
                offeringSchoolId, sectionId, sqlDate);

        RoomLunchTotals totals = RoomLunchTotals.of(
                hotCount, coldCount, sackCount, milkCount, homeCount, excludedAbsentCount);

        return new SubmitHomeroomResult(
                true,
                sectionId,
                offeringSchoolId,
                targetDate,
                savedMarksCount,
                skippedLockedStudentIds.size(),
                skippedLockedStudentIds,
                dailyUpdatedCount,
                submissionId,
                dailyLunchCountId,
                cafeteriaSyncedCount,
                menuCyclesAvailable,
                totals,
                now,
                null);
    }

    // ---- Authorization & Query Helpers -----------------------------------------------------------------

    private SectionAccessContext requireSectionAccess(
            DataSource ds, long actorUserId, long sectionId, LocalDate onDate) {
        if (actorUserId <= 0) {
            throw new ElementaryRollCallAccessDeniedException("Signed-in user is required.");
        }
        if (sectionId <= 0) {
            throw new IllegalArgumentException("Valid sectionId is required.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        record SecMeta(long schoolId, Long hostSchoolId) {}
        SecMeta sec = jdbc.sql("SELECT school_id, host_school_id FROM dbo.sections WHERE id = ? AND active = 1")
                .param(sectionId)
                .query((rs, n) -> {
                    long host = rs.getLong("host_school_id");
                    return new SecMeta(rs.getLong("school_id"), rs.wasNull() ? null : host);
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Active section not found: " + sectionId));

        // 1. School-wide or district-wide clerk/admin reach covering offering or host school.
        boolean schoolWidePermitted = hasSchoolWideRoleWithPermissions(
                jdbc, actorUserId, sec.schoolId(), sec.hostSchoolId(),
                List.of(PERM_ELEMENTARY_ROLLCALL, AttendanceAccessService.PERM_ATTENDANCE_RECORD_MARKS));
        if (schoolWidePermitted) {
            return new SectionAccessContext(sec.schoolId(), sec.hostSchoolId(), true);
        }

        // 2. Assigned teacher of this exact section with attendance.elementary_rollcall permission.
        boolean assignedTeacher = accessService.isAssignedTeacher(ds, actorUserId, sectionId, onDate);
        if (assignedTeacher && hasAnyPermissionAtSectionSchools(
                jdbc, actorUserId, sec.schoolId(), sec.hostSchoolId(), PERM_ELEMENTARY_ROLLCALL)) {
            return new SectionAccessContext(sec.schoolId(), sec.hostSchoolId(), false);
        }

        throw new ElementaryRollCallAccessDeniedException(
                "You do not have access to elementary roll-call for section " + sectionId + ".");
    }

    private void requireKitchenRollupAccess(DataSource ds, long actorUserId, long schoolId) {
        if (actorUserId <= 0) {
            throw new ElementaryRollCallAccessDeniedException("Signed-in user is required.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        boolean allowed = hasSchoolWideRoleWithPermissions(
                jdbc, actorUserId, schoolId, null,
                List.of(
                        "cafeteria.menus_manage",
                        "cafeteria.desk",
                        "cafeteria.pos_operate",
                        "home.briefing_view",
                        PERM_ELEMENTARY_ROLLCALL,
                        AttendanceAccessService.PERM_ATTENDANCE_DESK_SCHOOL_WIDE,
                        AttendanceAccessService.PERM_ATTENDANCE_RECORD_MARKS));
        if (!allowed) {
            throw new ElementaryRollCallAccessDeniedException(
                    "You do not have permission to view the Kitchen Lunch Rollup for school " + schoolId + ".");
        }
    }

    private static boolean hasSchoolWideRoleWithPermissions(
            JdbcClient jdbc, long userId, long schoolId, Long hostSchoolId, List<String> permissions) {
        String placeholders = String.join(", ", permissions.stream().map(k -> "?").toList());
        List<Object> params = new ArrayList<>();
        params.add(userId);
        params.add(schoolId);
        params.add(hostSchoolId == null ? -1L : hostSchoolId);
        params.addAll(permissions);

        Integer cnt = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.roles r ON r.id = ura.role_id
                        JOIN dbo.users u ON u.id = ura.user_id
                        JOIN dbo.role_permissions rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND r.reach COLLATE DATABASE_DEFAULT IN (N'open_enrollments', N'all_enrollments')
                          AND (ura.school_id IS NULL OR ura.school_id = ? OR ura.school_id = ?)
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (""" + placeholders + ")")
                .params(params)
                .query(Integer.class)
                .single();
        return cnt != null && cnt > 0;
    }

    private static boolean hasAnyPermissionAtSectionSchools(
            JdbcClient jdbc, long userId, long schoolId, Long hostSchoolId, String permissionKey) {
        Integer cnt = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.roles r ON r.id = ura.role_id
                        JOIN dbo.users u ON u.id = ura.user_id
                        JOIN dbo.role_permissions rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND (ura.school_id IS NULL OR ura.school_id = ? OR ura.school_id = ?)
                          AND rp.permission_key COLLATE DATABASE_DEFAULT = ?
                        """)
                .params(userId, schoolId, hostSchoolId == null ? -1L : hostSchoolId, permissionKey)
                .query(Integer.class)
                .single();
        return cnt != null && cnt > 0;
    }

    private HomeroomSectionHeader loadSectionHeader(JdbcClient jdbc, long sectionId, LocalDate targetDate) {
        LocalDate localToday = settings.today();
        LocalTime localNow = settings.now();
        return jdbc.sql("""
                        SELECT s.id AS section_id,
                               s.school_id,
                               sc.name AS school_name,
                               s.host_school_id,
                               c.course_code AS course_code,
                               c.title AS course_title,
                               s.section_number,
                               s.room,
                               sc.attendance_mode,
                               sc.am_rollcall_cutoff,
                               sc.pm_rollcall_cutoff,
                               sc.lunch_count_enabled,
                               COALESCE(cs.classroom_lunch_count_enabled, 0) AS caf_clc_enabled,
                               cs.lunch_count_cutoff_time,
                               sub.id AS submission_id,
                               COALESCE(sub.submitted_by_display_name COLLATE DATABASE_DEFAULT, su.display_name COLLATE DATABASE_DEFAULT) AS submitted_by_name,
                               sub.submitted_at,
                               dlc.submitted_at AS lunch_submitted_at,
                               dlc.synced_to_cafeteria_at
                        FROM dbo.sections s
                        JOIN dbo.schools sc ON sc.id = s.school_id
                        JOIN dbo.courses c ON c.id = s.course_id
                        LEFT JOIN dbo.cafeteria_school_settings cs ON cs.school_id = s.school_id
                        LEFT JOIN dbo.attendance_submissions sub
                          ON sub.section_id = s.id AND sub.attendance_date = ?
                        LEFT JOIN dbo.users su ON su.id = sub.submitted_by_user_id
                        LEFT JOIN dbo.daily_lunch_counts dlc
                          ON dlc.school_id = s.school_id
                         AND dlc.section_id = s.id
                         AND dlc.service_date = ?
                        WHERE s.id = ?
                        """)
                .params(Date.valueOf(targetDate), Date.valueOf(targetDate), sectionId)
                .query((rs, n) -> {
                    long host = rs.getLong("host_school_id");
                    Long hostId = rs.wasNull() ? null : host;
                    Time amCut = rs.getTime("am_rollcall_cutoff");
                    Time pmCut = rs.getTime("pm_rollcall_cutoff");
                    Time lunchCut = rs.getTime("lunch_count_cutoff_time");
                    LocalTime lunchCutoffTime = lunchCut == null ? DEFAULT_LUNCH_CUTOFF : lunchCut.toLocalTime();
                    boolean pastLunchCutoff = targetDate.isBefore(localToday)
                            || (targetDate.equals(localToday) && localNow.isAfter(lunchCutoffTime));
                    rs.getLong("submission_id");
                    boolean submitted = !rs.wasNull();
                    boolean lunchEnabled = rs.getBoolean("lunch_count_enabled") || rs.getBoolean("caf_clc_enabled");
                    return new HomeroomSectionHeader(
                            rs.getLong("section_id"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            hostId,
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("section_number"),
                            rs.getString("room"),
                            rs.getString("attendance_mode"),
                            amCut == null ? LocalTime.of(8, 30) : amCut.toLocalTime(),
                            pmCut == null ? LocalTime.of(13, 0) : pmCut.toLocalTime(),
                            lunchEnabled,
                            lunchCutoffTime,
                            pastLunchCutoff,
                            submitted,
                            rs.getString("submitted_by_name"),
                            fromUtcTimestamp(rs.getTimestamp("submitted_at")),
                            fromUtcTimestamp(rs.getTimestamp("lunch_submitted_at")),
                            fromUtcTimestamp(rs.getTimestamp("synced_to_cafeteria_at")));
                })
                .single();
    }

    private List<HomeroomStudentRow> loadRosterRows(JdbcClient jdbc, long sectionId, LocalDate targetDate) {
        return jdbc.sql("""
                        SELECT st.id AS student_id,
                               st.sis_id,
                               CONCAT(COALESCE(NULLIF(LTRIM(RTRIM(st.preferred_first_name)), N''), st.first_name),
                                      N' ', st.last_name) AS display_name,
                               st.grade_level,
                               ss.seat_number,
                               amc.code AS am_code,
                               amc.category AS am_category,
                               ISNULL(am.clerk_locked, 0) AS am_clerk_locked,
                               pmc.code AS pm_code,
                               pmc.category AS pm_category,
                               ISNULL(pm.clerk_locked, 0) AS pm_clerk_locked,
                               ISNULL(ar.clerk_locked, 0) AS rec_clerk_locked,
                               da.daily_status,
                               ISNULL(da.clerk_override, 0) AS daily_clerk_override,
                               am.lunch_choice
                        FROM dbo.student_schedules ss
                        JOIN dbo.students st ON st.id = ss.student_id
                         AND st.status COLLATE DATABASE_DEFAULT = N'active'
                        LEFT JOIN dbo.elementary_ampm_marks am
                          ON am.student_id = ss.student_id
                         AND am.section_id = ss.section_id
                         AND am.attendance_date = ?
                         AND am.session_slot COLLATE DATABASE_DEFAULT = N'AM'
                        LEFT JOIN dbo.attendance_codes amc ON amc.id = am.attendance_code_id
                        LEFT JOIN dbo.elementary_ampm_marks pm
                          ON pm.student_id = ss.student_id
                         AND pm.section_id = ss.section_id
                         AND pm.attendance_date = ?
                         AND pm.session_slot COLLATE DATABASE_DEFAULT = N'PM'
                        LEFT JOIN dbo.attendance_codes pmc ON pmc.id = pm.attendance_code_id
                        LEFT JOIN dbo.attendance_records ar
                          ON ar.student_id = ss.student_id
                         AND ar.section_id = ss.section_id
                         AND ar.attendance_date = ?
                        LEFT JOIN dbo.daily_attendances da
                          ON da.student_id = ss.student_id
                         AND da.attendance_date = ?
                        WHERE ss.section_id = ?
                          AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                          AND ss.start_date <= ?
                          AND (ss.end_date IS NULL OR ss.end_date >= ?)
                        ORDER BY st.last_name ASC, st.first_name ASC, st.id ASC
                        """)
                .params(Date.valueOf(targetDate), Date.valueOf(targetDate), Date.valueOf(targetDate),
                        Date.valueOf(targetDate), sectionId, Date.valueOf(targetDate), Date.valueOf(targetDate))
                .query((rs, n) -> {
                    String amCat = rs.getString("am_category");
                    boolean amLocked = rs.getBoolean("am_clerk_locked");
                    boolean pmLocked = rs.getBoolean("pm_clerk_locked");
                    boolean recLocked = rs.getBoolean("rec_clerk_locked");
                    boolean dailyOverride = rs.getBoolean("daily_clerk_override");
                    String dailyStatus = rs.getString("daily_status");
                    boolean amAbsent = "absent_unexcused".equalsIgnoreCase(amCat)
                            || "absent_excused".equalsIgnoreCase(amCat)
                            || (amCat == null && dailyOverride && isAbsentDailyStatus(dailyStatus));
                    return new HomeroomStudentRow(
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("display_name"),
                            rs.getString("grade_level"),
                            rs.getString("seat_number"),
                            rs.getString("am_code"),
                            amCat,
                            amLocked,
                            rs.getString("pm_code"),
                            rs.getString("pm_category"),
                            pmLocked,
                            dailyStatus,
                            dailyOverride,
                            amLocked || pmLocked || recLocked || dailyOverride,
                            amAbsent ? null : rs.getString("lunch_choice"),
                            amAbsent);
                })
                .list();
    }

    private static RoomLunchTotals tallyTotalsFromRoster(List<HomeroomStudentRow> roster) {
        int hot = 0;
        int cold = 0;
        int sack = 0;
        int milk = 0;
        int home = 0;
        int excluded = 0;
        for (HomeroomStudentRow row : roster) {
            if (row.amAbsent()) {
                excluded++;
                continue;
            }
            if (row.lunchChoice() == null) {
                continue;
            }
            switch (row.lunchChoice().toLowerCase(Locale.ROOT)) {
                case "hot" -> hot++;
                case "cold" -> cold++;
                case "sack" -> sack++;
                case "milk" -> milk++;
                case "home" -> home++;
                default -> { /* ignore */ }
            }
        }
        return RoomLunchTotals.of(hot, cold, sack, milk, home, excluded);
    }

    private static AttendanceCode resolveRequestedCode(
            String rawCode,
            AttendanceCode existingCode,
            Map<String, AttendanceCode> codesByCode,
            boolean clerkOrAdmin) {
        String norm = rawCode.trim().toUpperCase(Locale.ROOT);
        AttendanceCode resolved = codesByCode.get(norm);
        if (resolved == null) {
            return null;
        }
        if (!clerkOrAdmin && !resolved.teacherSelectable()) {
            if (existingCode != null && existingCode.id() == resolved.id()) {
                return existingCode;
            }
            return null;
        }
        return resolved;
    }

    private static boolean isAbsentCode(AttendanceCode code) {
        return code != null && (code.isAbsentUnexcused() || code.isAbsentExcused());
    }

    private static boolean isAbsentDailyStatus(String dailyStatus) {
        return "absent_unexcused".equalsIgnoreCase(dailyStatus) || "absent_excused".equalsIgnoreCase(dailyStatus);
    }

    private static AttendanceCode pickMirrorCode(
            String activeSession, AttendanceCode amCode, AttendanceCode pmCode) {
        if ("PM".equals(activeSession)) {
            return pmCode != null ? pmCode : amCode;
        }
        if ("BOTH".equals(activeSession)) {
            if (amCode != null && !amCode.countsAsPresent()) {
                return amCode;
            }
            if (pmCode != null && !pmCode.countsAsPresent()) {
                return pmCode;
            }
            return amCode != null ? amCode : pmCode;
        }
        return amCode != null ? amCode : pmCode;
    }

    private static String normalizeActiveSession(String raw) {
        String clean = AttendanceDb.clean(raw);
        if (clean == null) {
            return "AM";
        }
        String upper = clean.toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "AM", "PM", "BOTH" -> upper;
            default -> throw new IllegalArgumentException("activeSession must be AM, PM, or BOTH.");
        };
    }

    private static void bindAmPmMerge(
            PreparedStatement ps,
            long schoolId,
            long sectionId,
            long studentId,
            Date sqlDate,
            String slot,
            long codeId,
            String lunchChoice,
            long actorUserId,
            Timestamp nowTs) throws SQLException {
        ps.setLong(1, studentId);
        ps.setLong(2, sectionId);
        ps.setDate(3, sqlDate);
        ps.setString(4, slot);
        ps.setLong(5, schoolId);
        ps.setLong(6, codeId);
        if (lunchChoice != null) {
            ps.setString(7, lunchChoice);
        } else {
            ps.setNull(7, Types.NVARCHAR);
        }
        ps.setLong(8, actorUserId);
        ps.setTimestamp(9, nowTs);
        ps.setLong(10, schoolId);
        ps.setLong(11, sectionId);
        ps.setLong(12, studentId);
        ps.setDate(13, sqlDate);
        ps.setString(14, slot);
        ps.setLong(15, codeId);
        if (lunchChoice != null) {
            ps.setString(16, lunchChoice);
        } else {
            ps.setNull(16, Types.NVARCHAR);
        }
        ps.setLong(17, actorUserId);
        ps.setTimestamp(18, nowTs);
    }

    private static List<MenuCycleChoice> loadActiveLunchMenuCycles(
            Connection conn, long schoolId, Date sqlDate) throws SQLException {
        List<MenuCycleChoice> cycles = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, short_code, option_label
                FROM dbo.cafeteria_menu_cycles
                WHERE school_id = ?
                  AND service_date = ?
                  AND meal_period COLLATE DATABASE_DEFAULT = N'lunch'
                  AND available_for_classroom_count = 1
                  AND active = 1
                ORDER BY sort_order ASC, id ASC
                """)) {
            ps.setLong(1, schoolId);
            ps.setDate(2, sqlDate);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    cycles.add(new MenuCycleChoice(
                            rs.getLong("id"),
                            rs.getString("short_code"),
                            rs.getString("option_label")));
                }
            }
        }
        return cycles;
    }

    private static Long matchMenuCycleId(String lunchChoice, List<MenuCycleChoice> cycles) {
        if (cycles.isEmpty()) {
            return null;
        }
        String needle = lunchChoice.toLowerCase(Locale.ROOT);
        for (MenuCycleChoice c : cycles) {
            String sc = c.shortCode() == null ? "" : c.shortCode().toLowerCase(Locale.ROOT);
            String lbl = c.optionLabel() == null ? "" : c.optionLabel().toLowerCase(Locale.ROOT);
            if (sc.equals(needle) || sc.contains(needle) || lbl.contains(needle)) {
                return c.id();
            }
            if ("sack".equals(needle) && (sc.contains("bag") || lbl.contains("bag"))) {
                return c.id();
            }
        }
        int fallbackIdx = switch (needle) {
            case "hot" -> 0;
            case "cold" -> Math.min(1, cycles.size() - 1);
            case "sack" -> Math.min(2, cycles.size() - 1);
            case "milk" -> Math.min(3, cycles.size() - 1);
            default -> 0;
        };
        return cycles.get(fallbackIdx).id();
    }

    private static void bindCafeteriaCountMerge(
            PreparedStatement ps,
            long schoolId,
            long sectionId,
            long studentId,
            Date sqlDate,
            String choiceType,
            Long menuCycleId,
            long actorUserId,
            Timestamp nowTs) throws SQLException {
        ps.setLong(1, studentId);
        ps.setDate(2, sqlDate);
        ps.setLong(3, schoolId);
        ps.setLong(4, sectionId);
        ps.setString(5, choiceType);
        if (menuCycleId != null) {
            ps.setLong(6, menuCycleId);
        } else {
            ps.setNull(6, Types.BIGINT);
        }
        ps.setLong(7, actorUserId);
        ps.setTimestamp(8, nowTs);
        ps.setLong(9, schoolId);
        ps.setLong(10, sectionId);
        ps.setLong(11, studentId);
        ps.setDate(12, sqlDate);
        ps.setString(13, choiceType);
        if (menuCycleId != null) {
            ps.setLong(14, menuCycleId);
        } else {
            ps.setNull(14, Types.BIGINT);
        }
        ps.setLong(15, actorUserId);
        ps.setTimestamp(16, nowTs);
    }

    private static Long querySingleLong(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                Object val = params[i];
                if (val instanceof Long l) {
                    ps.setLong(i + 1, l);
                } else if (val instanceof Date d) {
                    ps.setDate(i + 1, d);
                } else {
                    ps.setObject(i + 1, val);
                }
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static Timestamp toUtcTimestamp(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    private static Instant fromUtcTimestamp(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }
}
