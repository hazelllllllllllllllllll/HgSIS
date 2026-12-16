package org.hydrogen.domain.visitors;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.portals.GuardianPortalFlags;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.domain.visitors.VisitorAccessService.DeskAccess;
import org.hydrogen.domain.visitors.VisitorModels.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Front Desk domain service: live-screened visitor check-in, one-click check-out, the "who is in the building"
 * roster for emergency accountability, the watchlist, and student late-arrival / early-dismissal sign-in / sign-out
 * that bridges into {@code dbo.attendance_records}.
 *
 * <p>All writes run in audited transactions (the actor is recorded by the {@code dbo.record_changes} triggers).
 * Scope violations throw {@link SecurityException}; invalid input throws {@link IllegalArgumentException}.
 */
public class VisitorService {

    private static final DateTimeFormatter BADGE_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<Object>> LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final VisitorAccessService access;

    public VisitorService(VisitorAccessService access) {
        this.access = Objects.requireNonNull(access, "access");
    }

    public record DeskView(
            DeskAccess access,
            DeskMetrics metrics,
            List<VisitorRow> inBuilding,
            List<VisitorRow> flagged,
            List<StudentLogRow> studentLogs,
            List<WatchlistRow> watchlist) {}

    // ---- Desk ---------------------------------------------------------------------------------------------

    public DeskView deskView(DataSource ds, long actorUserId) {
        return deskView(ds, actorUserId, SchedulingClock.today());
    }

    public DeskView deskView(DataSource ds, long actorUserId, LocalDate today) {
        DeskAccess desk = requireView(ds, actorUserId);
        List<VisitorRow> roster = queryVisitors(ds, desk, "(ve.checked_out_at IS NULL AND ve.screening_status IN "
                + "(N'cleared', N'false_positive_cleared'))", List.of(), "ORDER BY ve.checked_in_at, ve.id");
        List<VisitorRow> flagged = queryVisitors(ds, desk, "(ve.checked_out_at IS NULL AND ve.screening_status IN "
                + "(N'flagged_watchlist', N'flagged_custody'))", List.of(), "ORDER BY ve.checked_in_at, ve.id");
        List<StudentLogRow> logs = studentLogsFor(ds, desk, today);
        int late = 0;
        int early = 0;
        for (StudentLogRow row : logs) {
            if ("late_arrival".equals(row.direction())) {
                late++;
            } else if ("early_dismissal".equals(row.direction())) {
                early++;
            }
        }
        DeskMetrics metrics = new DeskMetrics(roster.size(), flagged.size(), late, early);
        List<WatchlistRow> watchlist = desk.canManageWatchlist() ? queryWatchlist(ds, desk) : List.of();
        return new DeskView(desk, metrics, roster, flagged, logs, watchlist);
    }

    /** "Who is in the building": every cleared visitor not yet checked out, for the schools the user can see. */
    public List<VisitorRow> activeRoster(DataSource ds, long actorUserId) {
        DeskAccess desk = requireView(ds, actorUserId);
        return queryVisitors(ds, desk, "(ve.checked_out_at IS NULL AND ve.screening_status IN "
                + "(N'cleared', N'false_positive_cleared'))", List.of(), "ORDER BY ve.checked_in_at, ve.id");
    }

    public Optional<VisitorRow> findVisitor(DataSource ds, long actorUserId, long entryId) {
        DeskAccess desk = requireView(ds, actorUserId);
        List<VisitorRow> rows = queryVisitors(ds, desk, "ve.id = ?", List.of(entryId), "");
        return rows.stream().findFirst();
    }

    /** The visitor entry for a printable badge. Empty when the entry does not exist or has no badge issued. */
    public Optional<VisitorRow> badgeFor(DataSource ds, long actorUserId, long entryId) {
        DeskAccess desk = requireView(ds, actorUserId);
        Long schoolId = JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.visitor_entries WHERE id = ?")
                .param(entryId)
                .query(Long.class)
                .optional()
                .orElse(null);
        if (schoolId == null) {
            return Optional.empty();
        }
        if (!desk.canViewSchool(schoolId)) {
            throw new SecurityException("Visitor is outside your assigned school scope");
        }
        return findVisitor(ds, actorUserId, entryId).filter(v -> v.badgeCode() != null);
    }

    // ---- Visitor check-in with live screening -------------------------------------------------------------

    public CheckInResult checkInVisitor(DataSource ds, long actorUserId, CheckInRequest req) {
        Objects.requireNonNull(req, "req");
        DeskAccess desk = requireView(ds, actorUserId);
        if (!desk.canViewSchool(req.schoolId())) {
            throw new SecurityException("Not authorized to check visitors in at this school");
        }
        requireCode(VisitorModels.VISITOR_TYPES, req.visitorType(), "visitor type");
        String first = requiredName(req.firstName(), "First name");
        String last = requiredName(req.lastName(), "Last name");
        String organization = optionalText(req.organization(), 200, "Organization");
        String destination = optionalText(req.destination(), 200, "Destination");
        String host = optionalText(req.hostStaffName(), 200, "Host staff name");
        String notes = optionalText(req.notes(), 1000, "Notes");
        requireActiveSchool(ds, req.schoolId());
        if (req.studentId() != null && !studentInSchool(ds, req.studentId(), req.schoolId())) {
            throw new IllegalArgumentException("Student is not enrolled at this school.");
        }
        LocalDate today = SchedulingClock.today();

        Screening screening = screen(ds, req.schoolId(), first, last, req.studentId(), today);
        long entryId = inAuditedTransaction(ds, actorUserId, conn -> {
            String badge = screening.hit() ? null : nextBadgeCode(conn, today);
            String status = screening.hit() ? screening.status() : "cleared";
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.visitor_entries
                        (school_id, badge_code, visitor_type, first_name, last_name, organization, destination,
                         host_staff_name, student_id, screening_status, watchlist_entry_id, checked_in_by_user_id, notes)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, req.schoolId());
                ps.setString(2, badge);
                ps.setString(3, req.visitorType());
                ps.setString(4, first);
                ps.setString(5, last);
                ps.setString(6, organization);
                ps.setString(7, destination);
                ps.setString(8, host);
                setNullableLong(ps, 9, req.studentId());
                ps.setString(10, status);
                setNullableLong(ps, 11, screening.watchlistEntryId());
                ps.setLong(12, actorUserId);
                ps.setString(13, notes);
                return readGeneratedId(ps);
            }
        });
        return loadResult(ds, entryId, screening.hit() ? screening.message() : null);
    }

    /**
     * Resolves a flagged visitor: {@code confirmDeny = false} silently clears a false positive and issues the
     * badge; {@code confirmDeny = true} denies entry and closes the entry out.
     */
    public CheckInResult resolveFlaggedVisitor(
            DataSource ds, long actorUserId, long entryId, boolean confirmDeny, String note) {
        DeskAccess desk = requireView(ds, actorUserId);
        String cleanNote = optionalText(note, 400, "Note");
        record Head(long schoolId, String status, boolean open, String notes) {}
        Head head = JdbcClient.create(ds)
                .sql("SELECT school_id, screening_status, notes, checked_out_at FROM dbo.visitor_entries WHERE id = ?")
                .param(entryId)
                .query((rs, n) -> new Head(
                        rs.getLong("school_id"),
                        rs.getString("screening_status"),
                        rs.getObject("checked_out_at") == null,
                        rs.getString("notes")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Visitor entry not found."));
        if (!desk.canViewSchool(head.schoolId())) {
            throw new SecurityException("Visitor is outside your assigned school scope");
        }
        if (!head.open() || !head.status().startsWith("flagged_")) {
            throw new IllegalArgumentException("Visitor is not awaiting review.");
        }
        String stamp = confirmDeny ? "Entry denied" : "Cleared as false positive";
        String merged = (head.notes() == null || head.notes().isBlank() ? "" : head.notes() + "\n")
                + stamp + (cleanNote == null ? "." : ": " + cleanNote);
        String notes = merged.length() > 1000 ? merged.substring(merged.length() - 1000) : merged;
        LocalDate today = SchedulingClock.today();

        inAuditedTransaction(ds, actorUserId, conn -> {
            int updated;
            if (confirmDeny) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.visitor_entries
                        SET screening_status = N'denied', checked_out_at = SYSUTCDATETIME(),
                            checked_out_by_user_id = ?, notes = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND checked_out_at IS NULL
                          AND screening_status IN (N'flagged_watchlist', N'flagged_custody')
                        """)) {
                    ps.setLong(1, actorUserId);
                    ps.setString(2, notes);
                    ps.setLong(3, entryId);
                    updated = ps.executeUpdate();
                }
            } else {
                String badge = nextBadgeCode(conn, today);
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.visitor_entries
                        SET screening_status = N'false_positive_cleared', badge_code = ?, notes = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND checked_out_at IS NULL
                          AND screening_status IN (N'flagged_watchlist', N'flagged_custody')
                        """)) {
                    ps.setString(1, badge);
                    ps.setString(2, notes);
                    ps.setLong(3, entryId);
                    updated = ps.executeUpdate();
                }
            }
            if (updated == 0) {
                throw new IllegalArgumentException("Visitor is not awaiting review.");
            }
            return null;
        });
        return loadResult(ds, entryId, null);
    }

    /** One-click check-out. */
    public void checkOutVisitor(DataSource ds, long actorUserId, long entryId) {
        DeskAccess desk = requireView(ds, actorUserId);
        Long schoolId = JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.visitor_entries WHERE id = ?")
                .param(entryId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Visitor entry not found."));
        if (!desk.canViewSchool(schoolId)) {
            throw new SecurityException("Visitor is outside your assigned school scope");
        }
        inAuditedTransaction(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.visitor_entries
                    SET checked_out_at = SYSUTCDATETIME(), checked_out_by_user_id = ?, updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND checked_out_at IS NULL
                      AND screening_status IN (N'cleared', N'false_positive_cleared')
                    """)) {
                ps.setLong(1, actorUserId);
                ps.setLong(2, entryId);
                if (ps.executeUpdate() == 0) {
                    throw new IllegalArgumentException("Visitor is not currently signed in.");
                }
            }
            return null;
        });
    }

    // ---- Student late arrival / early dismissal -----------------------------------------------------------

    public StudentLogResult recordStudentSignInOut(DataSource ds, long actorUserId, StudentLogRequest req) {
        Objects.requireNonNull(req, "req");
        DeskAccess desk = requireView(ds, actorUserId);
        if (!desk.canViewSchool(req.schoolId())) {
            throw new SecurityException("Not authorized to record student sign-in / sign-out at this school");
        }
        requireCode(VisitorModels.DIRECTIONS, req.direction(), "direction");
        requireCode(VisitorModels.REASON_CODES, req.reasonCode(), "reason");
        if (!studentInSchool(ds, req.studentId(), req.schoolId())) {
            throw new IllegalArgumentException("Student is not enrolled at this school.");
        }
        boolean early = "early_dismissal".equals(req.direction());
        String overrideNote = optionalText(req.overrideNote(), 500, "Override note");
        String pickupName = optionalText(req.pickupPersonName(), 200, "Pickup person name");
        Long guardianId = null;

        LocalDate logDate = SchedulingClock.today();

        if (early) {
            List<GuardianLink> links = guardianLinks(ds, req.studentId());
            GuardianLink matched = null;
            for (GuardianLink link : links) {
                boolean byId = req.pickupGuardianId() != null && req.pickupGuardianId() == link.guardianId();
                boolean byName = pickupName != null && nameMatches(pickupName, link.firstName(), link.lastName());
                if (byId || byName) {
                    if (link.blocked()) {
                        throw new SecurityException(
                                "Release blocked: this person is flagged no-contact / do-not-release / custody-restricted "
                                        + "for this student. Clerk override is prohibited.");
                    }
                    if (matched == null) {
                        matched = link;
                    }
                }
            }
            if (matched != null) {
                guardianId = matched.guardianId();
                if (pickupName == null) {
                    pickupName = (matched.firstName() + " " + matched.lastName()).trim();
                }
            }
            // Hard-block against active school/district safety watchlist entries BEFORE checking any
            // clerk overrideNote: zero clerk override is permitted for watchlist matches.
            List<String> candidatePhones = matched == null
                    ? List.of()
                    : List.of(
                            matched.phoneMobile() == null ? "" : matched.phoneMobile(),
                            matched.phoneHome() == null ? "" : matched.phoneHome(),
                            matched.phoneWork() == null ? "" : matched.phoneWork());
            Optional<WatchlistHit> watchlistHit = findActiveWatchlistMatch(
                    ds, req.schoolId(), pickupName, candidatePhones, logDate);
            if (watchlistHit.isPresent()) {
                String label = VisitorModels.ALERT_CATEGORIES.getOrDefault(
                        watchlistHit.get().category(), watchlistHit.get().category());
                throw new SecurityException(
                        "Release blocked: pickup person matches an active safety watchlist entry ("
                                + label + "). Clerk override is prohibited.");
            }
            boolean authorized = matched != null;
            if (!authorized && pickupName != null) {
                authorized = emergencyContactCanPickUp(ds, req.studentId(), pickupName);
            }
            if (!authorized && overrideNote == null) {
                throw new IllegalArgumentException("The pickup person is not a guardian or authorized emergency "
                        + "contact on file. Enter an override note to release the student.");
            }
            if (pickupName == null) {
                throw new IllegalArgumentException("Pickup person name is required for an early dismissal.");
            }
        } else {
            pickupName = null;
            overrideNote = null;
        }

        LocalTime when = req.effectiveTime() != null
                ? req.effectiveTime()
                : LocalTime.now(SchedulingClock.districtZone());
        boolean excused = VisitorModels.EXCUSED_REASONS.contains(req.reasonCode());
        String finalPickupName = pickupName;
        Long finalGuardianId = guardianId;
        String finalOverride = overrideNote;

        return inAuditedTransaction(ds, actorUserId, conn -> {
            int marks = bridgeAttendance(conn, actorUserId, req, logDate, when, early, excused);
            boolean synced = marks > 0;
            long logId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_sign_in_out_logs
                        (school_id, student_id, log_date, direction, reason_code, pickup_person_name,
                         pickup_verified_guardian_id, pickup_id_verified, authorized_override_note,
                         attendance_synced, recorded_by_user_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, req.schoolId());
                ps.setLong(2, req.studentId());
                ps.setDate(3, Date.valueOf(logDate));
                ps.setString(4, req.direction());
                ps.setString(5, req.reasonCode());
                ps.setString(6, finalPickupName);
                setNullableLong(ps, 7, finalGuardianId);
                ps.setBoolean(8, early && req.pickupIdVerified());
                ps.setString(9, finalOverride);
                ps.setBoolean(10, synced);
                ps.setLong(11, actorUserId);
                logId = readGeneratedId(ps);
            }
            String message = synced
                    ? "Recorded. " + marks + " attendance mark(s) updated."
                    : "Recorded. No open class schedule or unlocked mark was found, so attendance was not changed.";
            return new StudentLogResult(logId, synced, marks, message);
        });
    }

    /** Writes tardy / excused-early-dismissal marks for the student's classes that day; returns marks written. */
    private int bridgeAttendance(
            Connection conn,
            long actorUserId,
            StudentLogRequest req,
            LocalDate date,
            LocalTime when,
            boolean early,
            boolean excused)
            throws SQLException {
        String codeKey = early ? "E" : (excused ? "TE" : "T");
        long codeId;
        try (PreparedStatement ps =
                conn.prepareStatement("SELECT id FROM dbo.attendance_codes WHERE code = ? AND active = 1")) {
            ps.setString(1, codeKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return 0;
                }
                codeId = rs.getLong(1);
            }
        }

        record Target(long sectionId, long markSchoolId) {}
        List<Target> targets = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT s.id AS section_id, COALESCE(s.host_school_id, s.school_id) AS mark_school_id,
                       bp.starts_at, bp.ends_at
                FROM dbo.student_schedules AS ss
                JOIN dbo.sections AS s ON s.id = ss.section_id
                LEFT JOIN dbo.bell_periods AS bp ON bp.id = s.bell_period_id
                LEFT JOIN dbo.rotation_days AS rd ON rd.school_id = ? AND rd.calendar_date = ?
                WHERE ss.student_id = ?
                  AND ss.status = N'active'
                  AND ss.start_date <= ? AND (ss.end_date IS NULL OR ss.end_date >= ?)
                  AND s.active = 1 AND s.takes_attendance = 1
                  AND (s.school_id = ? OR s.host_school_id = ?)
                  AND (s.rotation_day_code IS NULL OR rd.day_code IS NULL OR s.rotation_day_code = rd.day_code)
                ORDER BY CASE WHEN bp.starts_at IS NULL THEN 1 ELSE 0 END, bp.starts_at, s.id
                """)) {
            ps.setLong(1, req.schoolId());
            ps.setDate(2, Date.valueOf(date));
            ps.setLong(3, req.studentId());
            ps.setDate(4, Date.valueOf(date));
            ps.setDate(5, Date.valueOf(date));
            ps.setLong(6, req.schoolId());
            ps.setLong(7, req.schoolId());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    java.sql.Time ends = rs.getTime("ends_at");
                    boolean include;
                    if (!early) {
                        include = targets.isEmpty();
                    } else {
                        include = ends == null || ends.toLocalTime().isAfter(when);
                    }
                    if (include) {
                        targets.add(new Target(rs.getLong("section_id"), rs.getLong("mark_school_id")));
                    }
                }
            }
        }

        String directionLabel = VisitorModels.DIRECTIONS.get(req.direction());
        String comment = "Front Desk: " + directionLabel + " (" + VisitorModels.REASON_CODES.get(req.reasonCode()) + ")";
        int written = 0;
        for (Target target : targets) {
            Long existingId = null;
            boolean locked = false;
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT id, clerk_locked FROM dbo.attendance_records
                    WHERE student_id = ? AND section_id = ? AND attendance_date = ?
                    """)) {
                ps.setLong(1, req.studentId());
                ps.setLong(2, target.sectionId());
                ps.setDate(3, Date.valueOf(date));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        existingId = rs.getLong(1);
                        locked = rs.getBoolean(2);
                    }
                }
            }
            if (existingId == null) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.attendance_records
                            (student_id, section_id, school_id, attendance_date, attendance_code_id, comment,
                             source, recorded_by_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, N'clerk', ?)
                        """)) {
                    ps.setLong(1, req.studentId());
                    ps.setLong(2, target.sectionId());
                    ps.setLong(3, target.markSchoolId());
                    ps.setDate(4, Date.valueOf(date));
                    ps.setLong(5, codeId);
                    ps.setString(6, comment);
                    ps.setLong(7, actorUserId);
                    ps.executeUpdate();
                    written++;
                }
            } else if (!locked) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.attendance_records
                        SET attendance_code_id = ?, comment = ?, source = N'clerk', recorded_by_user_id = ?,
                            recorded_at = SYSUTCDATETIME(), updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND clerk_locked = 0
                        """)) {
                    ps.setLong(1, codeId);
                    ps.setString(2, comment);
                    ps.setLong(3, actorUserId);
                    ps.setLong(4, existingId);
                    written += ps.executeUpdate();
                }
            }
        }
        return written;
    }

    public List<StudentOption> listSelectableStudents(DataSource ds, long actorUserId) {
        DeskAccess desk = access.accessFor(ds, actorUserId);
        if (!desk.canView()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT TOP 300 st.id, st.sis_id, st.last_name + N', ' + st.first_name AS display_name,
                       st.grade_level, st.school_id
                FROM dbo.students st
                WHERE st.status = N'active'
                """);
        List<Object> params = new ArrayList<>();
        if (!desk.districtWideView()) {
            sql.append(" AND st.school_id IN (").append(placeholders(desk.viewableSchoolIds().size())).append(")");
            params.addAll(desk.viewableSchoolIds());
        }
        sql.append(" ORDER BY st.last_name, st.first_name, st.id");
        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> new StudentOption(
                        rs.getLong("id"),
                        rs.getString("sis_id"),
                        rs.getString("display_name"),
                        rs.getString("grade_level"),
                        rs.getLong("school_id")))
                .list();
    }

    // ---- Watchlist ----------------------------------------------------------------------------------------

    public List<WatchlistRow> listWatchlist(DataSource ds, long actorUserId) {
        DeskAccess desk = access.accessFor(ds, actorUserId);
        if (!desk.canManageWatchlist()) {
            throw new SecurityException("Not authorized to view the watchlist");
        }
        return queryWatchlist(ds, desk);
    }

    public long addWatchlistEntry(DataSource ds, long actorUserId, WatchlistRequest req) {
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.accessFor(ds, actorUserId);
        if (!desk.canManageWatchlist()) {
            throw new SecurityException("Not authorized to manage the watchlist");
        }
        if (req.schoolId() == null ? !desk.canAdminDistrict() : !desk.canAdminSchool(req.schoolId())) {
            throw new SecurityException("Not authorized to manage the watchlist for this scope");
        }
        requireCode(VisitorModels.ALERT_CATEGORIES, req.alertCategory(), "alert category");
        String first = requiredName(req.firstName(), "First name");
        String last = requiredName(req.lastName(), "Last name");
        String notes = optionalText(req.notes(), 1000, "Notes");
        LocalDate today = SchedulingClock.today();
        if (req.birthDate() != null && req.birthDate().isAfter(today)) {
            throw new IllegalArgumentException("Birth date cannot be in the future.");
        }
        LocalDate effective = req.effectiveOn() == null ? today : req.effectiveOn();
        if (req.expiresOn() != null && req.expiresOn().isBefore(effective)) {
            throw new IllegalArgumentException("Expiry date must be on or after the effective date.");
        }
        if (req.schoolId() != null) {
            requireActiveSchool(ds, req.schoolId());
        }
        return inAuditedTransaction(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.visitor_watchlist_entries
                        (school_id, first_name, last_name, birth_date, alert_category, notes, effective_on,
                         expires_on, created_by_user_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                setNullableLong(ps, 1, req.schoolId());
                ps.setString(2, first);
                ps.setString(3, last);
                setNullableDate(ps, 4, req.birthDate());
                ps.setString(5, req.alertCategory());
                ps.setString(6, notes);
                ps.setDate(7, Date.valueOf(effective));
                setNullableDate(ps, 8, req.expiresOn());
                ps.setLong(9, actorUserId);
                return readGeneratedId(ps);
            }
        });
    }

    public void deactivateWatchlistEntry(DataSource ds, long actorUserId, long entryId) {
        DeskAccess desk = access.accessFor(ds, actorUserId);
        if (!desk.canManageWatchlist()) {
            throw new SecurityException("Not authorized to manage the watchlist");
        }
        record Head(Long schoolId) {}
        Head head = JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.visitor_watchlist_entries WHERE id = ?")
                .param(entryId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    return new Head(rs.wasNull() ? null : s);
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Watchlist entry not found."));
        if (head.schoolId() == null ? !desk.canAdminDistrict() : !desk.canAdminSchool(head.schoolId())) {
            throw new SecurityException("Not authorized to manage the watchlist for this scope");
        }
        inAuditedTransaction(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.visitor_watchlist_entries SET active = 0, updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND active = 1
                    """)) {
                ps.setLong(1, entryId);
                ps.executeUpdate();
            }
            return null;
        });
    }

    // ---- Internals ----------------------------------------------------------------------------------------

    private record Screening(boolean hit, String status, Long watchlistEntryId, String message) {}

    private Screening screen(DataSource ds, long schoolId, String first, String last, Long studentId, LocalDate today) {
        JdbcClient jdbc = JdbcClient.create(ds);
        record Hit(long id, String category) {}
        Optional<Hit> watch = jdbc.sql("""
                        SELECT TOP 1 id, alert_category
                        FROM dbo.visitor_watchlist_entries
                        WHERE active = 1
                          AND first_name = ? AND last_name = ?
                          AND (school_id = ? OR school_id IS NULL)
                          AND effective_on <= ?
                          AND (expires_on IS NULL OR expires_on >= ?)
                        ORDER BY CASE alert_category WHEN N'protective_order' THEN 0 WHEN N'no_trespass' THEN 1
                                 WHEN N'custody_restriction' THEN 2 ELSE 3 END, id
                        """)
                .params(first, last, schoolId, Date.valueOf(today), Date.valueOf(today))
                .query((rs, n) -> new Hit(rs.getLong("id"), rs.getString("alert_category")))
                .optional();
        if (watch.isPresent()) {
            String label = VisitorModels.ALERT_CATEGORIES.getOrDefault(watch.get().category(), watch.get().category());
            return new Screening(
                    true,
                    "flagged_watchlist",
                    watch.get().id(),
                    "Watchlist alert (" + label + "). Do not admit. Notify an administrator before proceeding.");
        }
        if (studentId != null) {
            String fullName = (first + " " + last).trim();
            boolean custodyBlocked = guardianLinks(ds, studentId).stream()
                    .anyMatch(link -> link.blocked() && nameMatches(fullName, link.firstName(), link.lastName()));
            if (custodyBlocked) {
                return new Screening(
                        true,
                        "flagged_custody",
                        null,
                        "Custody alert: this person is flagged no-contact / do-not-release / custody-restricted "
                                + "for the selected student. Do not admit. Notify an administrator.");
            }
        }
        return new Screening(false, "cleared", null, null);
    }

    private CheckInResult loadResult(DataSource ds, long entryId, String alertMessage) {
        record Row(String status, String badge) {}
        Row row = JdbcClient.create(ds)
                .sql("SELECT screening_status, badge_code FROM dbo.visitor_entries WHERE id = ?")
                .param(entryId)
                .query((rs, n) -> new Row(rs.getString("screening_status"), rs.getString("badge_code")))
                .single();
        boolean flagged = row.status().startsWith("flagged_");
        return new CheckInResult(entryId, row.status(), row.badge(), flagged, alertMessage);
    }

    private static String nextBadgeCode(Connection conn, LocalDate day) throws SQLException {
        String prefix = "VIS-" + BADGE_DATE.format(day) + "-";
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT ISNULL(MAX(TRY_CAST(SUBSTRING(badge_code, 14, 10) AS INT)), 0) + 1
                FROM dbo.visitor_entries WITH (UPDLOCK, HOLDLOCK)
                WHERE badge_code LIKE ?
                """)) {
            ps.setString(1, prefix + "%");
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return prefix + String.format(Locale.ROOT, "%03d", rs.getInt(1));
            }
        }
    }

    private List<VisitorRow> queryVisitors(
            DataSource ds, DeskAccess desk, String where, List<Object> whereParams, String orderBy) {
        StringBuilder sql = new StringBuilder("""
                SELECT ve.id, ve.school_id, sc.name AS school_name, ve.badge_code, ve.visitor_type,
                       ve.first_name, ve.last_name, ve.organization, ve.destination, ve.host_staff_name,
                       ve.student_id,
                       CASE WHEN st.id IS NULL THEN NULL ELSE st.last_name + N', ' + st.first_name END AS student_name,
                       ve.screening_status,
                       COALESCE(w.alert_category,
                                CASE WHEN ve.screening_status = N'flagged_custody' THEN N'custody_restriction' END) AS alert_category,
                       ve.checked_in_at, ve.checked_out_at, ve.notes
                FROM dbo.visitor_entries AS ve
                JOIN dbo.schools AS sc ON sc.id = ve.school_id
                LEFT JOIN dbo.students AS st ON st.id = ve.student_id
                LEFT JOIN dbo.visitor_watchlist_entries AS w ON w.id = ve.watchlist_entry_id
                WHERE
                """);
        sql.append(where);
        List<Object> params = new ArrayList<>(whereParams);
        if (!desk.districtWideView()) {
            sql.append(" AND ve.school_id IN (").append(placeholders(desk.viewableSchoolIds().size())).append(")");
            params.addAll(desk.viewableSchoolIds());
        }
        sql.append(' ').append(orderBy);
        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> new VisitorRow(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("badge_code"),
                        rs.getString("visitor_type"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("organization"),
                        rs.getString("destination"),
                        rs.getString("host_staff_name"),
                        nullableLong(rs, "student_id"),
                        rs.getString("student_name"),
                        rs.getString("screening_status"),
                        rs.getString("alert_category"),
                        instant(rs, "checked_in_at"),
                        instant(rs, "checked_out_at"),
                        rs.getString("notes")))
                .list();
    }

    private List<StudentLogRow> studentLogsFor(DataSource ds, DeskAccess desk, LocalDate day) {
        StringBuilder sql = new StringBuilder("""
                SELECT l.id, l.school_id, sc.name AS school_name, l.student_id,
                       st.last_name + N', ' + st.first_name AS student_name, st.sis_id,
                       l.log_date, l.direction, l.recorded_at, l.reason_code, l.pickup_person_name,
                       l.pickup_id_verified, l.authorized_override_note, l.attendance_synced
                FROM dbo.student_sign_in_out_logs AS l
                JOIN dbo.schools AS sc ON sc.id = l.school_id
                JOIN dbo.students AS st ON st.id = l.student_id
                WHERE l.log_date = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(Date.valueOf(day));
        if (!desk.districtWideView()) {
            sql.append(" AND l.school_id IN (").append(placeholders(desk.viewableSchoolIds().size())).append(")");
            params.addAll(desk.viewableSchoolIds());
        }
        sql.append(" ORDER BY l.recorded_at DESC, l.id DESC");
        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> new StudentLogRow(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getLong("student_id"),
                        rs.getString("student_name"),
                        rs.getString("sis_id"),
                        rs.getDate("log_date").toLocalDate(),
                        rs.getString("direction"),
                        instant(rs, "recorded_at"),
                        rs.getString("reason_code"),
                        rs.getString("pickup_person_name"),
                        rs.getBoolean("pickup_id_verified"),
                        rs.getString("authorized_override_note"),
                        rs.getBoolean("attendance_synced")))
                .list();
    }

    private List<WatchlistRow> queryWatchlist(DataSource ds, DeskAccess desk) {
        StringBuilder sql = new StringBuilder("""
                SELECT w.id, w.school_id, sc.name AS school_name, w.first_name, w.last_name, w.birth_date,
                       w.alert_category, w.notes, w.effective_on, w.expires_on, w.active
                FROM dbo.visitor_watchlist_entries AS w
                LEFT JOIN dbo.schools AS sc ON sc.id = w.school_id
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        if (!desk.districtWideAdmin()) {
            sql.append(" AND (w.school_id IS NULL OR w.school_id IN (")
                    .append(placeholders(desk.adminSchoolIds().size()))
                    .append("))");
            params.addAll(desk.adminSchoolIds());
        }
        sql.append(" ORDER BY w.active DESC, w.last_name, w.first_name, w.id");
        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    Date birth = rs.getDate("birth_date");
                    Date expires = rs.getDate("expires_on");
                    return new WatchlistRow(
                            rs.getLong("id"),
                            nullableLong(rs, "school_id"),
                            rs.getString("school_name"),
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            birth == null ? null : birth.toLocalDate(),
                            rs.getString("alert_category"),
                            rs.getString("notes"),
                            rs.getDate("effective_on").toLocalDate(),
                            expires == null ? null : expires.toLocalDate(),
                            rs.getBoolean("active"));
                })
                .list();
    }

    private record WatchlistHit(long id, String category) {}

    private record WatchlistCandidate(long id, String firstName, String lastName, String category, String notes) {}

    private record GuardianLink(
            long guardianId,
            String firstName,
            String lastName,
            String phoneMobile,
            String phoneHome,
            String phoneWork,
            boolean blocked,
            boolean pickupAllowed) {}

    /**
     * Shared fail-closed custody / no-contact / do-not-release evaluation using {@link GuardianPortalFlags}
     * and {@link OutreachComplianceGuard}. Fails closed on JSON objects, arrays, and malformed JSON.
     */
    static boolean isCustodyOrReleaseBlocked(String flagsJson) {
        return GuardianPortalFlags.hasCustodyOrReleaseBlock(flagsJson)
                || OutreachComplianceGuard.hasCustodyRestriction(flagsJson);
    }

    private static boolean isPickupAllowedFlag(String flagsJson) {
        if (flagsJson == null || flagsJson.isBlank() || isCustodyOrReleaseBlocked(flagsJson)) {
            return false;
        }
        String trimmed = flagsJson.trim();
        try {
            if (trimmed.startsWith("[")) {
                for (Object item : JSON.readValue(trimmed, LIST_TYPE)) {
                    if (item != null && "pickup_allowed".equalsIgnoreCase(item.toString().trim())) {
                        return true;
                    }
                }
                return false;
            }
            if (trimmed.startsWith("{")) {
                Map<String, Object> map = JSON.readValue(trimmed, MAP_TYPE);
                Object v = map.get("pickup_allowed");
                return Boolean.TRUE.equals(v)
                        || (v instanceof String s && "true".equalsIgnoreCase(s.trim()));
            }
        } catch (RuntimeException ignored) {
            return false;
        }
        return false;
    }

    private Optional<WatchlistHit> findActiveWatchlistMatch(
            DataSource ds,
            long schoolId,
            String pickupName,
            List<String> candidatePhones,
            LocalDate today) {
        if ((pickupName == null || pickupName.isBlank()) && (candidatePhones == null || candidatePhones.isEmpty())) {
            return Optional.empty();
        }
        List<WatchlistCandidate> activeEntries = JdbcClient.create(ds)
                .sql("""
                        SELECT id, first_name, last_name, alert_category, notes
                        FROM dbo.visitor_watchlist_entries
                        WHERE active = 1
                          AND (school_id = ? OR school_id IS NULL)
                          AND effective_on <= ?
                          AND (expires_on IS NULL OR expires_on >= ?)
                        ORDER BY CASE alert_category
                                     WHEN N'protective_order' THEN 0
                                     WHEN N'no_trespass' THEN 1
                                     WHEN N'custody_restriction' THEN 2
                                     ELSE 3
                                 END, id
                        """)
                .params(schoolId, Date.valueOf(today), Date.valueOf(today))
                .query((rs, n) -> new WatchlistCandidate(
                        rs.getLong("id"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("alert_category"),
                        rs.getString("notes")))
                .list();

        List<String> normalizedPhones = new ArrayList<>();
        if (candidatePhones != null) {
            for (String p : candidatePhones) {
                String digits = digitsOnly(p);
                if (digits.length() >= 10) {
                    normalizedPhones.add(digits.substring(digits.length() - 10));
                }
            }
        }
        String pickupDigits = digitsOnly(pickupName);
        if (pickupDigits.length() >= 10) {
            normalizedPhones.add(pickupDigits.substring(pickupDigits.length() - 10));
        }

        for (WatchlistCandidate entry : activeEntries) {
            if (pickupName != null && nameMatches(pickupName, entry.firstName(), entry.lastName())) {
                return Optional.of(new WatchlistHit(entry.id(), entry.category()));
            }
            if (!normalizedPhones.isEmpty() && entry.notes() != null && !entry.notes().isBlank()) {
                String noteDigits = digitsOnly(entry.notes());
                for (String phone10 : normalizedPhones) {
                    if (noteDigits.contains(phone10)) {
                        return Optional.of(new WatchlistHit(entry.id(), entry.category()));
                    }
                }
            }
        }
        return Optional.empty();
    }

    private static String digitsOnly(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch >= '0' && ch <= '9') {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private List<GuardianLink> guardianLinks(DataSource ds, long studentId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT sg.guardian_id, g.first_name, g.last_name,
                               g.phone_mobile, g.phone_home, g.phone_work,
                               sg.flags_json
                        FROM dbo.student_guardians AS sg
                        JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                        WHERE sg.student_id = ? AND sg.ended_at IS NULL
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    String flagsJson = rs.getString("flags_json");
                    boolean blocked = isCustodyOrReleaseBlocked(flagsJson);
                    return new GuardianLink(
                            rs.getLong("guardian_id"),
                            rs.getString("first_name") == null ? "" : rs.getString("first_name"),
                            rs.getString("last_name") == null ? "" : rs.getString("last_name"),
                            rs.getString("phone_mobile"),
                            rs.getString("phone_home"),
                            rs.getString("phone_work"),
                            blocked,
                            !blocked && isPickupAllowedFlag(flagsJson));
                })
                .list();
    }

    private boolean emergencyContactCanPickUp(DataSource ds, long studentId, String pickupName) {
        record Contact(String first, String last) {}
        List<Contact> contacts = JdbcClient.create(ds)
                .sql("SELECT first_name, last_name FROM dbo.emergency_contacts WHERE student_id = ? AND can_pick_up = 1")
                .param(studentId)
                .query((rs, n) -> new Contact(rs.getString("first_name"), rs.getString("last_name")))
                .list();
        return contacts.stream().anyMatch(c -> nameMatches(pickupName, c.first(), c.last()));
    }

    /** Case-insensitive match of "First Last" or "Last, First" against a stored first and last name. */
    static boolean nameMatches(String typed, String first, String last) {
        if (typed == null || first == null || last == null || first.isBlank() || last.isBlank()) {
            return false;
        }
        String t = normalize(typed);
        String f = normalize(first);
        String l = normalize(last);
        return t.equals(f + " " + l) || t.equals(l + ", " + f) || t.equals(l + " " + f);
    }

    private static String normalize(String s) {
        return s.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private boolean studentInSchool(DataSource ds, long studentId, long schoolId) {
        Integer n = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*) FROM dbo.students AS st
                        WHERE st.id = ?
                          AND (st.school_id = ?
                               OR EXISTS (SELECT 1 FROM dbo.enrollments AS e
                                          WHERE e.student_id = st.id AND e.school_id = ? AND e.end_date IS NULL))
                        """)
                .params(studentId, schoolId, schoolId)
                .query(Integer.class)
                .single();
        return n != null && n > 0;
    }

    private void requireActiveSchool(DataSource ds, long schoolId) {
        Integer n = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.schools WHERE id = ? AND active = 1")
                .param(schoolId)
                .query(Integer.class)
                .single();
        if (n == null || n == 0) {
            throw new IllegalArgumentException("School not found.");
        }
    }

    private DeskAccess requireView(DataSource ds, long actorUserId) {
        DeskAccess desk = access.accessFor(ds, actorUserId);
        if (!desk.canView()) {
            throw new SecurityException("Not authorized to use the Front Desk visitor module");
        }
        return desk;
    }

    private static void requireCode(Map<String, String> allowed, String code, String label) {
        if (code == null || !allowed.containsKey(code)) {
            throw new IllegalArgumentException("Invalid " + label + " value.");
        }
    }

    private static String requiredName(String raw, String field) {
        String v = raw == null ? "" : raw.trim();
        if (v.isEmpty() || v.length() > 100) {
            throw new IllegalArgumentException(field + " is required (up to 100 characters).");
        }
        return v;
    }

    private static String optionalText(String raw, int max, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String v = raw.trim();
        if (v.length() > max) {
            throw new IllegalArgumentException(field + " must be at most " + max + " characters.");
        }
        return v;
    }

    private static String placeholders(int count) {
        if (count <= 0) {
            // An empty scope matches nothing instead of producing invalid SQL.
            return "NULL";
        }
        return java.util.stream.IntStream.range(0, count).mapToObj(i -> "?").collect(Collectors.joining(","));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.BIGINT);
        } else {
            ps.setLong(index, value);
        }
    }

    private static void setNullableDate(PreparedStatement ps, int index, LocalDate value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.DATE);
        } else {
            ps.setDate(index, Date.valueOf(value));
        }
    }

    private static long readGeneratedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (!hasResult && ps.getUpdateCount() != -1) {
            hasResult = ps.getMoreResults();
        }
        try (ResultSet rs = ps.getResultSet()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T run(Connection conn) throws SQLException;
    }

    private static <T> T inAuditedTransaction(DataSource ds, long actorUserId, SqlWork<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    T result = work.run(conn);
                    conn.commit();
                    return result;
                } catch (Exception e) {
                    try {
                        conn.rollback();
                    } catch (SQLException ignored) {
                    }
                    if (e instanceof RuntimeException re) {
                        throw re;
                    }
                    if (e instanceof SQLException se) {
                        throw se;
                    }
                    throw new IllegalStateException("Visitor database operation failed", e);
                } finally {
                    try {
                        conn.setAutoCommit(prevAutoCommit);
                    } catch (SQLException ignored) {
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Visitor database connection failed", e);
        }
    }
}
