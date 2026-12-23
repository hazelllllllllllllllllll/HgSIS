package org.hydrogen.domain.conferences;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.lock.AppLockService.LockNotAcquiredException;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConferenceAccessDeniedException;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConferenceConflictException;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConferenceNotFoundException;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConferenceValidationException;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConflictKind;
import org.hydrogen.domain.conferences.ConferenceModels.BookSlotRequest;
import org.hydrogen.domain.conferences.ConferenceModels.BookingView;
import org.hydrogen.domain.conferences.ConferenceModels.ConferenceAccess;
import org.hydrogen.domain.conferences.ConferenceModels.InterpreterQueueItem;
import org.hydrogen.domain.conferences.ConferenceModels.PortalChildSchedule;
import org.hydrogen.domain.conferences.ConferenceModels.PortalConferenceScheduleView;
import org.hydrogen.domain.conferences.ConferenceModels.PortalEventSummary;
import org.hydrogen.domain.conferences.ConferenceModels.PortalGuardianProfile;
import org.hydrogen.domain.conferences.ConferenceModels.PortalSlotOption;
import org.hydrogen.domain.conferences.ConferenceModels.PortalTeacherOption;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachDestinationNormalizer;
import org.hydrogen.domain.portals.PortalAccessService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Concurrency-safe conference booking engine, sibling overlap guard, EL interpreter queue workflow,
 * teacher check-in desk, Outreach reminder scheduler, and privacy-safe family portal schedule loader
 * ({@code V086}).
 *
 * <p><b>Lock ordering invariant:</b> Every booking and cancellation transaction acquires SQL Server
 * application locks via {@link AppLockService} in strict deterministic order:
 * <ol>
 *   <li>{@code conference:guardian:{guardianId}}</li>
 *   <li>{@code conference:slot:{slotId}}</li>
 * </ol>
 * Because no transaction ever locks a second guardian, concurrent same-slot races across families and
 * concurrent sibling-overlap races within a family are both serialized cleanly and deadlock-free, backstopped
 * by filtered unique indexes {@code ux_conference_bookings_active_slot} and
 * {@code ux_conference_bookings_active_student_slot}.
 */
public class ConferenceBookingService {

    private static final int LOCK_TIMEOUT_SECONDS = 10;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final DateTimeFormatter REMINDER_DATE_TIME =
            DateTimeFormatter.ofPattern("EEE, MMM d, yyyy 'at' h:mm a z", Locale.US);

    private final ConferenceAccessService accessService;
    private final AppLockService locks;
    private final Clock clock;
    private final ZoneId districtZone;

    public ConferenceBookingService(ConferenceAccessService accessService, AppLockService locks) {
        this(accessService, locks, Clock.system(PortalAccessService.DISTRICT_ZONE), PortalAccessService.DISTRICT_ZONE);
    }

    public ConferenceBookingService(
            ConferenceAccessService accessService,
            AppLockService locks,
            Clock clock,
            ZoneId districtZone) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.locks = Objects.requireNonNull(locks, "locks");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    public ZoneId districtZone() {
        return districtZone;
    }

    // ---- Booking & Cancellation (AppLockService-Serialized) ------------------------------------------------

    /**
     * Books a conference slot for an authenticated guardian's FERPA-eligible linked child.
     *
     * <p>Enforces slot uniqueness, active student-teacher assignment, sibling time-overlap with
     * {@code min_sibling_buffer_minutes}, auto-inheritance of {@code dbo.guardians.interpreter_needed}
     * and {@code preferred_language} (guardian-overrideable), and schedules a targeted Outreach reminder.
     */
    public BookingView bookSlot(DataSource ds, long guardianUserId, BookSlotRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        if (request.slotId() <= 0 || request.studentId() <= 0) {
            throw new ConferenceValidationException("Valid slotId and studentId are required.");
        }
        PortalGuardianProfile guardian = accessService.requireGuardianForStudent(ds, guardianUserId, request.studentId());
        return bookSlotLocked(ds, guardianUserId, guardian.guardianId(), request);
    }

    /**
     * Staff-assisted booking on behalf of an actively linked guardian (requires {@code conferences.manage}
     * on the slot's school). Applies the exact same deterministic lock ordering and sibling overlap guard.
     */
    public BookingView bookSlotAsStaff(
            DataSource ds, long staffUserId, long guardianId, BookSlotRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        if (request.slotId() <= 0 || request.studentId() <= 0 || guardianId <= 0) {
            throw new ConferenceValidationException("Valid slotId, studentId, and guardianId are required.");
        }
        Long slotSchoolId = JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.conference_teacher_slots WHERE id = ?")
                .param(request.slotId())
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new ConferenceNotFoundException("Conference slot " + request.slotId() + " not found."));
        accessService.requireManageAccess(ds, staffUserId, slotSchoolId);

        Integer activeLink = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.student_guardians
                        WHERE student_id = ?
                          AND guardian_id = ?
                          AND ended_at IS NULL
                        """)
                .params(request.studentId(), guardianId)
                .query(Integer.class)
                .single();
        if (activeLink == null || activeLink == 0) {
            throw new ConferenceValidationException("Guardian is not actively linked to this student.");
        }
        return bookSlotLocked(ds, staffUserId, guardianId, request);
    }

    /**
     * Cancels a confirmed booking (permitted for the owning guardian, the slot's teacher with
     * {@code conferences.view}, or staff with {@code conferences.manage}), frees the slot immediately,
     * and cancels any pending scheduled Outreach reminder broadcast.
     */
    public BookingView cancelBooking(DataSource ds, long actorUserId, long bookingId) {
        Objects.requireNonNull(ds, "ds");
        if (bookingId <= 0) {
            throw new ConferenceValidationException("bookingId must be positive.");
        }
        if (!accessService.isModuleEnabled(ds)) {
            throw new ConferenceAccessDeniedException("Parent-Teacher Conferences module is not enabled.");
        }

        BookingView existing = loadBookingOrThrow(JdbcClient.create(ds), bookingId);
        authorizeCancellation(ds, actorUserId, existing);

        String guardianLockKey = guardianLockKey(existing.guardianId());
        String slotLockKey = slotLockKey(existing.slotId());
        try {
            locks.withTransactionLock(ds, guardianLockKey, LOCK_TIMEOUT_SECONDS, jdbc1 ->
                    locks.withTransactionLock(ds, slotLockKey, LOCK_TIMEOUT_SECONDS, jdbc2 ->
                            ConferenceSlotService.inAuditedTx(ds, actorUserId, auditedJdbc -> {
                                BookingView locked = loadBookingOrThrow(auditedJdbc, bookingId);
                                if (!"confirmed".equals(locked.status())) {
                                    throw new ConferenceConflictException(
                                            ConflictKind.INVALID_STATE_TRANSITION,
                                            "Conference booking is already cancelled.");
                                }
                                int updated = auditedJdbc.sql("""
                                        UPDATE dbo.conference_bookings
                                           SET status = N'cancelled',
                                               cancelled_at = SYSUTCDATETIME(),
                                               cancelled_by_user_id = ?,
                                               updated_at = SYSUTCDATETIME()
                                         WHERE id = ?
                                           AND status COLLATE DATABASE_DEFAULT = N'confirmed'
                                        """)
                                        .params(actorUserId > 0 ? actorUserId : ConferenceSlotService.nullableBigInt(null), bookingId)
                                        .update();
                                if (updated != 1) {
                                    throw new ConferenceConflictException(
                                            ConflictKind.INVALID_STATE_TRANSITION,
                                            "Conference booking is already cancelled.");
                                }
                                if (locked.reminderBroadcastId() != null) {
                                    auditedJdbc.sql("""
                                            UPDATE dbo.outreach_broadcasts
                                               SET status = N'cancelled',
                                                   updated_at = SYSUTCDATETIME()
                                             WHERE id = ?
                                               AND status COLLATE DATABASE_DEFAULT IN (N'draft', N'scheduled')
                                            """)
                                            .param(locked.reminderBroadcastId())
                                            .update();
                                }
                                return null;
                            })));
        } catch (LockNotAcquiredException e) {
            throw new ConferenceConflictException(
                    ConflictKind.LOCK_CONTENTION,
                    "Conference slot is temporarily busy; please retry cancellation.",
                    e);
        }

        return loadBookingOrThrow(JdbcClient.create(ds), bookingId);
    }

    // ---- Teacher Check-In Desk -----------------------------------------------------------------------------

    /**
     * Updates check-in attendance state ({@code pending}, {@code checked_in}, {@code completed}, {@code no_show})
     * on a confirmed booking (permitted for the slot's teacher or {@code conferences.manage}).
     */
    public BookingView updateCheckinStatus(DataSource ds, long actorUserId, long bookingId, String checkinStatus) {
        Objects.requireNonNull(ds, "ds");
        String target = ConferenceSlotService.requireStatusIn(
                checkinStatus, ConferenceModels.CHECKIN_STATUSES, "Check-in status");
        BookingView existing = loadBookingOrThrow(JdbcClient.create(ds), bookingId);
        accessService.requireTeacherOrManageAccess(ds, actorUserId, existing.schoolId(), existing.teacherUserId());

        if (!existing.isConfirmed()) {
            throw new ConferenceConflictException(
                    ConflictKind.INVALID_STATE_TRANSITION,
                    "Cannot update check-in status on a cancelled booking.");
        }

        Instant checkedInAt = switch (target) {
            case "checked_in" -> clock.instant();
            case "completed" -> existing.checkedInAt() != null ? existing.checkedInAt() : clock.instant();
            default -> null;
        };

        ConferenceSlotService.inAuditedTx(ds, actorUserId, jdbc -> {
            jdbc.sql("""
                    UPDATE dbo.conference_bookings
                       SET checkin_status = ?,
                           checked_in_at = ?,
                           updated_at = SYSUTCDATETIME()
                     WHERE id = ?
                       AND status COLLATE DATABASE_DEFAULT = N'confirmed'
                    """)
                    .params(target, ConferenceSlotService.toUtcTimestampParam(checkedInAt), bookingId)
                    .update();
            return null;
        });

        return loadBookingOrThrow(JdbcClient.create(ds), bookingId);
    }

    // ---- EL Interpreter Queue Workflow ---------------------------------------------------------------------

    /** Lists time-ordered confirmed bookings requesting an interpreter at {@code schoolId}. */
    public List<InterpreterQueueItem> listInterpreterQueue(
            DataSource ds, long actorUserId, long schoolId, Long eventIdFilter) {
        Objects.requireNonNull(ds, "ds");
        accessService.requireInterpreterQueueAccess(ds, actorUserId, schoolId);

        StringBuilder sql = new StringBuilder("""
                SELECT b.id AS booking_id, b.event_id, e.title AS event_title,
                       e.school_id, b.slot_id, s.slot_date, s.starts_at, s.ends_at,
                       s.location_label, s.teacher_user_id, tu.display_name AS teacher_name,
                       b.student_id, st.preferred_first_name, st.first_name AS student_first,
                       st.last_name AS student_last,
                       b.guardian_id, g.first_name AS guardian_first, g.last_name AS guardian_last,
                       b.interpreter_language, b.interpreter_status, b.interpreter_assigned_to,
                       b.meeting_mode, b.checkin_status
                FROM dbo.conference_bookings AS b
                JOIN dbo.conference_events AS e ON e.id = b.event_id
                JOIN dbo.conference_teacher_slots AS s ON s.id = b.slot_id
                JOIN dbo.users AS tu ON tu.id = s.teacher_user_id
                JOIN dbo.students AS st ON st.id = b.student_id
                JOIN dbo.guardians AS g ON g.id = b.guardian_id
                WHERE e.school_id = ?
                  AND b.status COLLATE DATABASE_DEFAULT = N'confirmed'
                  AND b.interpreter_needed = 1
                """);
        List<Object> params = new ArrayList<>();
        params.add(schoolId);
        if (eventIdFilter != null && eventIdFilter > 0) {
            sql.append(" AND b.event_id = ?");
            params.add(eventIdFilter);
        }
        sql.append(" ORDER BY s.starts_at ASC, b.id ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> new InterpreterQueueItem(
                        rs.getLong("booking_id"),
                        rs.getLong("event_id"),
                        rs.getString("event_title"),
                        rs.getLong("school_id"),
                        rs.getLong("slot_id"),
                        rs.getDate("slot_date").toLocalDate(),
                        ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("starts_at")),
                        ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("ends_at")),
                        rs.getString("location_label"),
                        rs.getLong("teacher_user_id"),
                        rs.getString("teacher_name"),
                        rs.getLong("student_id"),
                        ConferenceSlotService.formatStudentName(
                                rs.getString("preferred_first_name"),
                                rs.getString("student_first"),
                                rs.getString("student_last")),
                        rs.getLong("guardian_id"),
                        ConferenceAccessService.formatGuardianName(
                                rs.getString("guardian_first"),
                                rs.getString("guardian_last"),
                                null),
                        rs.getString("interpreter_language"),
                        rs.getString("interpreter_status"),
                        rs.getString("interpreter_assigned_to"),
                        rs.getString("meeting_mode"),
                        rs.getString("checkin_status")))
                .list();
    }

    /** Assigns an interpreter to a requested conference booking ({@code interpreter_status = 'assigned'}). */
    public BookingView assignInterpreter(
            DataSource ds, long actorUserId, long bookingId, String interpreterAssignedTo) {
        String assignee = ConferenceSlotService.requireTrimmed(interpreterAssignedTo, "Interpreter name", 160);
        return updateInterpreterStatus(ds, actorUserId, bookingId, "assigned", assignee);
    }

    /** Confirms an interpreter assignment ({@code interpreter_status = 'confirmed'}). */
    public BookingView confirmInterpreter(
            DataSource ds, long actorUserId, long bookingId, String interpreterAssignedTo) {
        return updateInterpreterStatus(ds, actorUserId, bookingId, "confirmed", interpreterAssignedTo);
    }

    /** Updates interpreter status ({@code requested}, {@code assigned}, {@code confirmed}) and assignee name. */
    public BookingView updateInterpreterStatus(
            DataSource ds, long actorUserId, long bookingId, String interpreterStatus, String interpreterAssignedTo) {
        Objects.requireNonNull(ds, "ds");
        String target = ConferenceSlotService.requireStatusIn(
                interpreterStatus, Set.of("requested", "assigned", "confirmed"), "Interpreter status");
        BookingView existing = loadBookingOrThrow(JdbcClient.create(ds), bookingId);
        accessService.requireInterpreterQueueAccess(ds, actorUserId, existing.schoolId());

        if (!existing.isConfirmed()) {
            throw new ConferenceConflictException(
                    ConflictKind.INVALID_STATE_TRANSITION,
                    "Cannot update interpreter status on a cancelled booking.");
        }
        if (!existing.interpreterNeeded()) {
            throw new ConferenceConflictException(
                    ConflictKind.INVALID_STATE_TRANSITION,
                    "This booking does not request an interpreter.");
        }

        String cleanAssignee = ConferenceSlotService.trimToNull(interpreterAssignedTo, 160);
        String effectiveAssignee = cleanAssignee != null ? cleanAssignee : existing.interpreterAssignedTo();
        if ("requested".equals(target) && cleanAssignee == null) {
            effectiveAssignee = null;
        }
        if (("assigned".equals(target) || "confirmed".equals(target))
                && (effectiveAssignee == null || effectiveAssignee.isBlank())) {
            throw new ConferenceValidationException("An assigned interpreter name is required.");
        }

        final String finalAssignee = effectiveAssignee;
        ConferenceSlotService.inAuditedTx(ds, actorUserId, jdbc -> {
            jdbc.sql("""
                    UPDATE dbo.conference_bookings
                       SET interpreter_status = ?,
                           interpreter_assigned_to = ?,
                           updated_at = SYSUTCDATETIME()
                     WHERE id = ?
                       AND status COLLATE DATABASE_DEFAULT = N'confirmed'
                    """)
                    .params(target, ConferenceSlotService.nullableString(finalAssignee), bookingId)
                    .update();
            return null;
        });

        return loadBookingOrThrow(JdbcClient.create(ds), bookingId);
    }

    // ---- Staff & Family Portal Query Views -----------------------------------------------------------------

    /** Loads a single booking for authorized staff (requires view access on the booking's school). */
    public BookingView getBookingForStaff(DataSource ds, long actorUserId, long bookingId) {
        Objects.requireNonNull(ds, "ds");
        BookingView booking = loadBookingOrThrow(JdbcClient.create(ds), bookingId);
        accessService.requireViewAccess(ds, actorUserId, booking.schoolId());
        return booking;
    }

    /**
     * Loads a single booking strictly for its owning guardian, re-verifying FERPA Age-18 and link access
     * so another family (or a guardian whose child has since turned 18 without waiver) cannot fetch it or
     * export its {@code .ics} payload.
     */
    public BookingView getBookingForGuardian(DataSource ds, long guardianUserId, long bookingId) {
        Objects.requireNonNull(ds, "ds");
        PortalGuardianProfile guardian = accessService.requireGuardianProfile(ds, guardianUserId);
        BookingView booking = loadBookingOrThrow(JdbcClient.create(ds), bookingId);
        if (booking.guardianId() != guardian.guardianId()) {
            throw new ConferenceAccessDeniedException("Not authorized to view this conference booking.");
        }
        accessService.requireGuardianForStudent(ds, guardianUserId, booking.studentId());
        return booking;
    }

    /** Lists all confirmed bookings for an authenticated guardian across their FERPA-eligible linked children. */
    public List<BookingView> listConfirmedBookingsForGuardian(
            DataSource ds, long guardianUserId, Long eventIdFilter) {
        Objects.requireNonNull(ds, "ds");
        PortalGuardianProfile guardian = accessService.requireGuardianProfile(ds, guardianUserId);
        List<Long> eligibleChildren = accessService.listEligibleChildrenForGuardian(ds, guardianUserId);
        if (eligibleChildren.isEmpty()) {
            return List.of();
        }
        return loadConfirmedBookingsForGuardian(JdbcClient.create(ds), guardian.guardianId(), eligibleChildren, eventIdFilter);
    }

    /**
     * Loads the consolidated, privacy-safe family portal conference schedule across all FERPA-allowed
     * linked children, showing zero other-family PII on taken slots and highlighting sibling time overlaps
     * (including {@code min_sibling_buffer_minutes}).
     */
    public PortalConferenceScheduleView loadPortalSchedule(
            DataSource ds, long guardianUserId, Long eventIdFilter) {
        Objects.requireNonNull(ds, "ds");
        PortalGuardianProfile guardian = accessService.requireGuardianProfile(ds, guardianUserId);
        List<Long> eligibleStudentIds = accessService.listEligibleChildrenForGuardian(ds, guardianUserId);
        if (eligibleStudentIds.isEmpty()) {
            return new PortalConferenceScheduleView(guardian, List.of(), List.of(), List.of(), List.of());
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        List<PortalChildSchedule> children = new ArrayList<>();
        Set<Long> relevantSchoolIds = new LinkedHashSet<>();
        Set<Long> relevantTeacherIds = new LinkedHashSet<>();

        for (Long studentId : eligibleStudentIds) {
            Optional<ChildHead> headOpt = loadChildHead(jdbc, studentId, guardian.guardianId());
            if (headOpt.isEmpty()) {
                continue;
            }
            ChildHead head = headOpt.get();
            relevantSchoolIds.add(head.schoolId());

            List<ChildTeacherRow> teacherRows = loadActiveTeachersForStudent(jdbc, studentId);
            Map<Long, TeacherAgg> byTeacher = new LinkedHashMap<>();
            for (ChildTeacherRow tr : teacherRows) {
                relevantSchoolIds.add(tr.sectionSchoolId());
                if (tr.hostSchoolId() != null) {
                    relevantSchoolIds.add(tr.hostSchoolId());
                }
                relevantTeacherIds.add(tr.teacherUserId());
                TeacherAgg agg = byTeacher.computeIfAbsent(
                        tr.teacherUserId(),
                        id -> new TeacherAgg(tr.teacherUserId(), tr.teacherName(), tr.room()));
                if (tr.courseTitle() != null && !tr.courseTitle().isBlank()) {
                    agg.courses.add(tr.courseTitle().trim());
                }
                if (agg.room == null && tr.room() != null && !tr.room().isBlank()) {
                    agg.room = tr.room().trim();
                }
            }

            List<PortalTeacherOption> teachers = byTeacher.values().stream()
                    .map(a -> new PortalTeacherOption(
                            a.teacherUserId,
                            a.teacherName,
                            String.join(", ", a.courses),
                            a.room))
                    .toList();
            children.add(new PortalChildSchedule(
                    head.studentId(),
                    head.studentName(),
                    head.gradeLevel(),
                    head.schoolId(),
                    head.schoolName(),
                    head.relationship(),
                    teachers));
        }

        List<BookingView> confirmedBookings =
                loadConfirmedBookingsForGuardian(jdbc, guardian.guardianId(), eligibleStudentIds, null);

        if (relevantSchoolIds.isEmpty()) {
            return new PortalConferenceScheduleView(guardian, children, List.of(), confirmedBookings, List.of());
        }

        Instant now = clock.instant();
        String schoolPlaceholders = String.join(", ", relevantSchoolIds.stream().map(id -> "?").toList());
        List<PortalEventSummary> events = jdbc.sql("""
                SELECT e.id, e.school_id, sch.name AS school_name, e.title, e.description,
                       e.starts_on, e.ends_on, e.booking_opens_at, e.booking_closes_at,
                       e.min_sibling_buffer_minutes, e.allow_virtual, e.reminder_hours_before, e.status
                FROM dbo.conference_events AS e
                JOIN dbo.schools AS sch ON sch.id = e.school_id
                WHERE e.school_id IN (""" + schoolPlaceholders + """
                )
                  AND e.status COLLATE DATABASE_DEFAULT = N'open'
                ORDER BY e.starts_on ASC, e.id ASC
                """)
                .params(List.copyOf(relevantSchoolIds))
                .query((rs, n) -> {
                    Instant opensAt = ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("booking_opens_at"));
                    Instant closesAt = ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("booking_closes_at"));
                    String status = rs.getString("status");
                    boolean openForBooking = "open".equals(status)
                            && (opensAt == null || !now.isBefore(opensAt))
                            && (closesAt == null || !now.isAfter(closesAt));
                    return new PortalEventSummary(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            rs.getString("title"),
                            rs.getString("description"),
                            rs.getDate("starts_on").toLocalDate(),
                            rs.getDate("ends_on").toLocalDate(),
                            opensAt,
                            closesAt,
                            rs.getInt("min_sibling_buffer_minutes"),
                            rs.getBoolean("allow_virtual"),
                            rs.getInt("reminder_hours_before"),
                            status,
                            openForBooking);
                })
                .list();

        if (events.isEmpty() || relevantTeacherIds.isEmpty()) {
            return new PortalConferenceScheduleView(guardian, children, events, confirmedBookings, List.of());
        }

        Map<Long, PortalEventSummary> eventsById = new LinkedHashMap<>();
        List<Long> targetEventIds = new ArrayList<>();
        for (PortalEventSummary ev : events) {
            eventsById.put(ev.eventId(), ev);
            if (eventIdFilter == null || ev.eventId() == eventIdFilter.longValue()) {
                targetEventIds.add(ev.eventId());
            }
        }
        if (targetEventIds.isEmpty()) {
            return new PortalConferenceScheduleView(guardian, children, events, confirmedBookings, List.of());
        }

        // Preload buffer minutes for every confirmed booking's event to evaluate sibling overlap accurately.
        Map<Long, Integer> eventBuffers = new LinkedHashMap<>();
        for (PortalEventSummary ev : events) {
            eventBuffers.put(ev.eventId(), ev.minSiblingBufferMinutes());
        }
        for (BookingView cb : confirmedBookings) {
            eventBuffers.computeIfAbsent(cb.eventId(), eid ->
                    jdbc.sql("SELECT min_sibling_buffer_minutes FROM dbo.conference_events WHERE id = ?")
                            .param(eid)
                            .query(Integer.class)
                            .optional()
                            .orElse(0));
        }

        // Query ONLY slot fields plus anonymous booking ownership IDs — zero other-family PII is ever queried!
        record RawPortalSlot(
                long slotId,
                long eventId,
                long teacherUserId,
                String teacherName,
                LocalDate slotDate,
                Instant startsAt,
                Instant endsAt,
                String locationLabel,
                String meetingMode,
                String status,
                Long activeBookingId,
                Long activeBookingGuardianId,
                Long activeBookingStudentId) {}

        String eventPlaceholders = String.join(", ", targetEventIds.stream().map(id -> "?").toList());
        String teacherPlaceholders = String.join(", ", relevantTeacherIds.stream().map(id -> "?").toList());
        List<Object> slotParams = new ArrayList<>();
        slotParams.addAll(targetEventIds);
        slotParams.addAll(relevantTeacherIds);

        List<RawPortalSlot> rawSlots = jdbc.sql("""
                SELECT s.id AS slot_id, s.event_id, s.teacher_user_id, u.display_name AS teacher_name,
                       s.slot_date, s.starts_at, s.ends_at, s.location_label, s.meeting_mode, s.status,
                       b.id AS active_booking_id, b.guardian_id AS active_guardian_id, b.student_id AS active_student_id
                FROM dbo.conference_teacher_slots AS s
                JOIN dbo.users AS u ON u.id = s.teacher_user_id
                LEFT JOIN dbo.conference_bookings AS b
                  ON b.slot_id = s.id
                 AND b.status COLLATE DATABASE_DEFAULT = N'confirmed'
                WHERE s.event_id IN (""" + eventPlaceholders + """
                )
                  AND s.teacher_user_id IN (""" + teacherPlaceholders + """
                )
                  AND s.status COLLATE DATABASE_DEFAULT <> N'cancelled'
                ORDER BY s.starts_at ASC, u.display_name ASC, s.id ASC
                """)
                .params(slotParams)
                .query((rs, n) -> new RawPortalSlot(
                        rs.getLong("slot_id"),
                        rs.getLong("event_id"),
                        rs.getLong("teacher_user_id"),
                        rs.getString("teacher_name"),
                        rs.getDate("slot_date").toLocalDate(),
                        ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("starts_at")),
                        ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("ends_at")),
                        rs.getString("location_label"),
                        rs.getString("meeting_mode"),
                        rs.getString("status"),
                        ConferenceSlotService.nullableLong(rs, "active_booking_id"),
                        ConferenceSlotService.nullableLong(rs, "active_guardian_id"),
                        ConferenceSlotService.nullableLong(rs, "active_student_id")))
                .list();

        Set<Long> eligibleSet = Set.copyOf(eligibleStudentIds);
        List<PortalSlotOption> slotOptions = new ArrayList<>(rawSlots.size());
        for (RawPortalSlot raw : rawSlots) {
            PortalEventSummary ev = eventsById.get(raw.eventId());
            boolean virtualAvailable = ev != null && ev.allowVirtual()
                    && ("virtual".equals(raw.meetingMode()) || "hybrid".equals(raw.meetingMode()));
            int slotBufferMinutes = ev == null ? 0 : ev.minSiblingBufferMinutes();

            String availability;
            Long ownBookingId = null;
            Long ownStudentId = null;
            String conflictStudentName = null;

            if (!"open".equals(raw.status())) {
                availability = ConferenceModels.AVAILABILITY_BLOCKED;
            } else if (raw.activeBookingId() != null) {
                if (raw.activeBookingGuardianId() != null
                        && raw.activeBookingGuardianId().longValue() == guardian.guardianId()
                        && raw.activeBookingStudentId() != null
                        && eligibleSet.contains(raw.activeBookingStudentId())) {
                    availability = ConferenceModels.AVAILABILITY_BOOKED_BY_YOU;
                    ownBookingId = raw.activeBookingId();
                    ownStudentId = raw.activeBookingStudentId();
                } else {
                    // Strictly omit ALL other-family details.
                    availability = ConferenceModels.AVAILABILITY_TAKEN;
                }
            } else {
                BookingView overlap = findOverlappingBooking(
                        confirmedBookings, raw.startsAt(), raw.endsAt(), slotBufferMinutes, eventBuffers);
                if (overlap != null) {
                    availability = ConferenceModels.AVAILABILITY_SIBLING_CONFLICT;
                    conflictStudentName = overlap.studentName();
                } else {
                    availability = ConferenceModels.AVAILABILITY_AVAILABLE;
                }
            }

            slotOptions.add(new PortalSlotOption(
                    raw.slotId(),
                    raw.eventId(),
                    raw.teacherUserId(),
                    raw.teacherName(),
                    raw.slotDate(),
                    raw.startsAt(),
                    raw.endsAt(),
                    raw.locationLabel(),
                    raw.meetingMode(),
                    virtualAvailable,
                    availability,
                    ownBookingId,
                    ownStudentId,
                    conflictStudentName));
        }

        return new PortalConferenceScheduleView(guardian, children, events, confirmedBookings, slotOptions);
    }

    // ---- Transactional Booking Core ------------------------------------------------------------------------

    private BookingView bookSlotLocked(
            DataSource ds, long actorUserId, long guardianId, BookSlotRequest request) {
        String guardianLockKey = guardianLockKey(guardianId);
        String slotLockKey = slotLockKey(request.slotId());
        String cleanNotes = ConferenceSlotService.trimToNull(request.guardianNotes(), 1000);
        String languageOverride = ConferenceSlotService.trimToNull(request.interpreterLanguageOverride(), 50);

        long bookingId;
        try {
            bookingId = locks.withTransactionLock(ds, guardianLockKey, LOCK_TIMEOUT_SECONDS, jdbc1 ->
                    locks.withTransactionLock(ds, slotLockKey, LOCK_TIMEOUT_SECONDS, jdbc2 ->
                            ConferenceSlotService.inAuditedTx(ds, actorUserId, auditedJdbc ->
                                    executeBookingInLockedTx(
                                            auditedJdbc,
                                            actorUserId,
                                            guardianId,
                                            request.slotId(),
                                            request.studentId(),
                                            request.meetingMode(),
                                            request.interpreterNeededOverride(),
                                            languageOverride,
                                            cleanNotes))));
        } catch (LockNotAcquiredException e) {
            throw new ConferenceConflictException(
                    ConflictKind.LOCK_CONTENTION,
                    "Conference slot is temporarily busy; please try again.",
                    e);
        } catch (DataIntegrityViolationException e) {
            throw new ConferenceConflictException(
                    ConflictKind.SLOT_ALREADY_BOOKED,
                    "This time slot has already been booked.",
                    e);
        }

        return loadBookingOrThrow(JdbcClient.create(ds), bookingId);
    }

    private long executeBookingInLockedTx(
            JdbcClient jdbc,
            long actorUserId,
            long guardianId,
            long slotId,
            long studentId,
            String requestedMeetingMode,
            Boolean interpreterNeededOverride,
            String languageOverride,
            String cleanNotes) {
        // 1. Load slot and event metadata.
        record SlotEventRow(
                long slotId,
                long eventId,
                long schoolId,
                String eventTitle,
                String eventStatus,
                Instant bookingOpensAt,
                Instant bookingClosesAt,
                int minSiblingBufferMinutes,
                boolean allowVirtual,
                int reminderHoursBefore,
                long teacherUserId,
                String teacherName,
                LocalDate slotDate,
                Instant startsAt,
                Instant endsAt,
                String locationLabel,
                String slotMeetingMode,
                String virtualMeetingUrl,
                String slotStatus) {}

        SlotEventRow slot = jdbc.sql("""
                SELECT s.id AS slot_id, s.event_id, e.school_id, e.title AS event_title,
                       e.status AS event_status, e.booking_opens_at, e.booking_closes_at,
                       e.min_sibling_buffer_minutes, e.allow_virtual, e.reminder_hours_before,
                       s.teacher_user_id, u.display_name AS teacher_name,
                       s.slot_date, s.starts_at, s.ends_at, s.location_label,
                       s.meeting_mode AS slot_meeting_mode, s.virtual_meeting_url, s.status AS slot_status
                FROM dbo.conference_teacher_slots AS s
                JOIN dbo.conference_events AS e ON e.id = s.event_id
                JOIN dbo.users AS u ON u.id = s.teacher_user_id
                WHERE s.id = ?
                """)
                .param(slotId)
                .query((rs, n) -> new SlotEventRow(
                        rs.getLong("slot_id"),
                        rs.getLong("event_id"),
                        rs.getLong("school_id"),
                        rs.getString("event_title"),
                        rs.getString("event_status"),
                        ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("booking_opens_at")),
                        ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("booking_closes_at")),
                        rs.getInt("min_sibling_buffer_minutes"),
                        rs.getBoolean("allow_virtual"),
                        rs.getInt("reminder_hours_before"),
                        rs.getLong("teacher_user_id"),
                        rs.getString("teacher_name"),
                        rs.getDate("slot_date").toLocalDate(),
                        ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("starts_at")),
                        ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("ends_at")),
                        rs.getString("location_label"),
                        rs.getString("slot_meeting_mode"),
                        rs.getString("virtual_meeting_url"),
                        rs.getString("slot_status")))
                .optional()
                .orElseThrow(() -> new ConferenceNotFoundException("Conference slot " + slotId + " not found."));

        Instant now = clock.instant();
        if (!"open".equals(slot.eventStatus())) {
            throw new ConferenceConflictException(
                    ConflictKind.EVENT_NOT_OPEN,
                    "This conference event is not currently open for booking.");
        }
        if ((slot.bookingOpensAt() != null && now.isBefore(slot.bookingOpensAt()))
                || (slot.bookingClosesAt() != null && now.isAfter(slot.bookingClosesAt()))) {
            throw new ConferenceConflictException(
                    ConflictKind.BOOKING_WINDOW_CLOSED,
                    "Conference booking is outside the open scheduling period.");
        }
        if (!"open".equals(slot.slotStatus())) {
            throw new ConferenceConflictException(
                    ConflictKind.SLOT_UNAVAILABLE,
                    "This conference time slot is no longer available.");
        }

        // 2. Verify active student is scheduled with this teacher at the event's school.
        Integer teachesStudent = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.student_schedules AS ss
                JOIN dbo.students AS st
                  ON st.id = ss.student_id
                 AND st.status COLLATE DATABASE_DEFAULT = N'active'
                JOIN dbo.sections AS sec
                  ON sec.id = ss.section_id
                 AND sec.active = 1
                JOIN dbo.section_teachers AS sct
                  ON sct.section_id = sec.id
                 AND sct.active = 1
                WHERE ss.student_id = ?
                  AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                  AND sct.user_id = ?
                  AND (sec.school_id = ? OR sec.host_school_id = ?)
                """)
                .params(studentId, slot.teacherUserId(), slot.schoolId(), slot.schoolId())
                .query(Integer.class)
                .single();
        if (teachesStudent == null || teachesStudent == 0) {
            throw new ConferenceConflictException(
                    ConflictKind.TEACHER_NOT_ASSIGNED_TO_STUDENT,
                    "Selected teacher is not currently on this student's active class schedule.");
        }

        // 3. Validate meeting mode against event & slot settings.
        String effectiveMode = resolveBookingMeetingMode(
                requestedMeetingMode, slot.slotMeetingMode(), slot.allowVirtual());
        String effectiveVirtualUrl = "virtual".equals(effectiveMode) ? slot.virtualMeetingUrl() : null;

        // 4. Enforce single active booking per slot (backstopped by ux_conference_bookings_active_slot).
        Optional<Long> existingSlotBooking = jdbc.sql("""
                SELECT TOP (1) id
                FROM dbo.conference_bookings
                WHERE slot_id = ?
                  AND status COLLATE DATABASE_DEFAULT = N'confirmed'
                """)
                .param(slotId)
                .query(Long.class)
                .optional();
        if (existingSlotBooking.isPresent()) {
            throw new ConferenceConflictException(
                    ConflictKind.SLOT_ALREADY_BOOKED,
                    "This time slot has already been booked.");
        }

        // 5. Enforce sibling & guardian time-overlap guard (including min_sibling_buffer_minutes).
        record ExistingGuardianBooking(
                long bookingId,
                long studentId,
                Instant startsAt,
                Instant endsAt,
                int eventBufferMinutes) {}

        List<ExistingGuardianBooking> existingBookings = jdbc.sql("""
                SELECT b.id AS booking_id, b.student_id, s.starts_at, s.ends_at,
                       e.min_sibling_buffer_minutes
                FROM dbo.conference_bookings AS b
                JOIN dbo.conference_teacher_slots AS s ON s.id = b.slot_id
                JOIN dbo.conference_events AS e ON e.id = b.event_id
                WHERE b.guardian_id = ?
                  AND b.status COLLATE DATABASE_DEFAULT = N'confirmed'
                """)
                .param(guardianId)
                .query((rs, n) -> new ExistingGuardianBooking(
                        rs.getLong("booking_id"),
                        rs.getLong("student_id"),
                        ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("starts_at")),
                        ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("ends_at")),
                        rs.getInt("min_sibling_buffer_minutes")))
                .list();

        for (ExistingGuardianBooking eb : existingBookings) {
            int bufferMinutes = Math.max(slot.minSiblingBufferMinutes(), eb.eventBufferMinutes());
            if (intervalsOverlapWithBuffer(slot.startsAt(), slot.endsAt(), eb.startsAt(), eb.endsAt(), bufferMinutes)) {
                String msg = bufferMinutes > 0
                        ? "This time slot conflicts with another confirmed conference in your family schedule "
                                + "(including the " + bufferMinutes + "-minute transition buffer)."
                        : "This time slot overlaps another confirmed conference in your family schedule.";
                throw new ConferenceConflictException(
                        ConflictKind.SIBLING_TIME_OVERLAP,
                        msg,
                        eb.bookingId(),
                        eb.startsAt(),
                        eb.endsAt());
            }
        }

        // 6. Auto-inherit EL interpreter flag & preferred language from dbo.guardians (overrideable).
        record GuardianContactRow(
                boolean interpreterNeeded,
                String preferredLanguage,
                String email,
                String phoneMobile) {}

        GuardianContactRow guardian = jdbc.sql("""
                SELECT interpreter_needed, preferred_language, email, phone_mobile
                FROM dbo.guardians
                WHERE id = ?
                """)
                .param(guardianId)
                .query((rs, n) -> new GuardianContactRow(
                        rs.getBoolean("interpreter_needed"),
                        ConferenceAccessService.cleanToNull(rs.getString("preferred_language")),
                        ConferenceAccessService.cleanToNull(rs.getString("email")),
                        ConferenceAccessService.cleanToNull(rs.getString("phone_mobile"))))
                .optional()
                .orElseThrow(() -> new ConferenceNotFoundException("Guardian " + guardianId + " not found."));

        boolean interpreterNeeded = interpreterNeededOverride != null
                ? interpreterNeededOverride
                : guardian.interpreterNeeded();
        String interpreterLanguage = null;
        String interpreterStatus = "not_needed";
        if (interpreterNeeded) {
            interpreterLanguage = languageOverride != null ? languageOverride : guardian.preferredLanguage();
            interpreterStatus = "requested";
        }

        // 7. Schedule targeted Outreach reminder when reminder_hours_before > 0 and guardian has a valid destination.
        String studentFirstName = jdbc.sql("""
                SELECT COALESCE(NULLIF(LTRIM(RTRIM(preferred_first_name)), N''), first_name)
                FROM dbo.students
                WHERE id = ?
                """)
                .param(studentId)
                .query(String.class)
                .optional()
                .orElse("your student");

        Long reminderBroadcastId = null;
        if (slot.reminderHoursBefore() > 0) {
            reminderBroadcastId = scheduleReminderBroadcast(
                    jdbc,
                    actorUserId,
                    slot.schoolId(),
                    slot.eventId(),
                    slot.eventTitle(),
                    slotId,
                    studentId,
                    studentFirstName,
                    guardianId,
                    slot.teacherName(),
                    slot.startsAt(),
                    slot.reminderHoursBefore(),
                    effectiveMode,
                    slot.locationLabel(),
                    guardian.email(),
                    guardian.phoneMobile());
        }

        // 8. Insert confirmed booking (NEVER OUTPUT INSERTED on trigger-enabled tables).
        return jdbc.sql("""
                INSERT INTO dbo.conference_bookings (
                    event_id, slot_id, student_id, guardian_id, booked_by_user_id,
                    meeting_mode, virtual_meeting_url,
                    interpreter_needed, interpreter_language, interpreter_status, interpreter_assigned_to,
                    checkin_status, checked_in_at, guardian_notes, reminder_broadcast_id, status
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, N'pending', NULL, ?, ?, N'confirmed');
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                """)
                .params(
                        slot.eventId(),
                        slotId,
                        studentId,
                        guardianId,
                        actorUserId > 0 ? actorUserId : ConferenceSlotService.nullableBigInt(null),
                        effectiveMode,
                        ConferenceSlotService.nullableString(effectiveVirtualUrl),
                        interpreterNeeded,
                        ConferenceSlotService.nullableString(interpreterLanguage),
                        interpreterStatus,
                        ConferenceSlotService.nullableString(cleanNotes),
                        ConferenceSlotService.nullableBigInt(reminderBroadcastId))
                .query(Long.class)
                .single();
    }

    private Long scheduleReminderBroadcast(
            JdbcClient jdbc,
            long actorUserId,
            long schoolId,
            long eventId,
            String eventTitle,
            long slotId,
            long studentId,
            String studentFirstName,
            long guardianId,
            String teacherName,
            Instant startsAt,
            int reminderHoursBefore,
            String meetingMode,
            String locationLabel,
            String rawEmail,
            String rawPhoneMobile) {
        record DeliveryTarget(OutreachChannel channel, String destination) {}
        List<DeliveryTarget> targets = new ArrayList<>();
        OutreachDestinationNormalizer.normalizeEmail(rawEmail)
                .ifPresent(email -> targets.add(new DeliveryTarget(OutreachChannel.EMAIL, email)));
        OutreachDestinationNormalizer.normalizePhone(rawPhoneMobile)
                .ifPresent(phone -> targets.add(new DeliveryTarget(OutreachChannel.SMS, phone)));
        if (targets.isEmpty()) {
            return null;
        }

        Instant scheduledFor = startsAt.minus(Duration.ofHours(reminderHoursBefore));
        String title = truncate("Conference Reminder: " + eventTitle, 200);
        String formattedTime = REMINDER_DATE_TIME.format(startsAt.atZone(districtZone));
        String locationPart = "virtual".equals(meetingMode)
                ? "Virtual Conference"
                : (locationLabel != null && !locationLabel.isBlank() ? "Room " + locationLabel : "In Person");
        String body = "Reminder: Parent-teacher conference for " + studentFirstName
                + " with " + teacherName + " on " + formattedTime
                + " (" + locationPart + ").";

        List<String> channelNames = targets.stream().map(t -> t.channel().dbValue()).toList();
        Map<String, Object> audienceFilter = new LinkedHashMap<>();
        audienceFilter.put("origin", "conference_reminder");
        audienceFilter.put("eventId", eventId);
        audienceFilter.put("slotId", slotId);
        audienceFilter.put("studentId", studentId);
        audienceFilter.put("guardianId", guardianId);

        String channelsJson = JSON.writeValueAsString(channelNames);
        String filterJson = JSON.writeValueAsString(audienceFilter);

        long broadcastId = jdbc.sql("""
                INSERT INTO dbo.outreach_broadcasts (
                    school_id, title, body_text, channels_json, priority,
                    audience_filter_json, status, scheduled_for, sent_at, created_by_user_id, updated_at
                )
                VALUES (?, ?, ?, ?, N'routine', ?, N'scheduled', ?, NULL, ?, SYSUTCDATETIME());
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                """)
                .params(
                        schoolId,
                        title,
                        body,
                        channelsJson,
                        filterJson,
                        ConferenceSlotService.toUtcTimestamp(scheduledFor),
                        actorUserId > 0 ? actorUserId : ConferenceSlotService.nullableBigInt(null))
                .query(Long.class)
                .single();

        for (DeliveryTarget target : targets) {
            jdbc.sql("""
                    INSERT INTO dbo.outreach_deliveries (
                        broadcast_id, student_id, guardian_id, channel,
                        destination_e164_or_email, status, attempt_count, error_code, updated_at
                    )
                    VALUES (?, ?, ?, ?, ?, N'queued', 0, NULL, SYSUTCDATETIME())
                    """)
                    .params(
                            broadcastId,
                            studentId,
                            guardianId,
                            target.channel().dbValue(),
                            target.destination())
                    .update();
        }
        return broadcastId;
    }

    // ---- Overlap, Auth, & Mapping Helpers ------------------------------------------------------------------

    static boolean intervalsOverlapWithBuffer(
            Instant startA, Instant endA, Instant startB, Instant endB, int bufferMinutes) {
        Duration buffer = Duration.ofMinutes(Math.max(0, bufferMinutes));
        Instant expandedStartA = startA.minus(buffer);
        Instant expandedEndA = endA.plus(buffer);
        return startB.isBefore(expandedEndA) && endB.isAfter(expandedStartA);
    }

    private static BookingView findOverlappingBooking(
            List<BookingView> bookings,
            Instant slotStart,
            Instant slotEnd,
            int slotEventBufferMinutes,
            Map<Long, Integer> eventBuffers) {
        for (BookingView b : bookings) {
            int buffer = Math.max(slotEventBufferMinutes, eventBuffers.getOrDefault(b.eventId(), 0));
            if (intervalsOverlapWithBuffer(slotStart, slotEnd, b.startsAt(), b.endsAt(), buffer)) {
                return b;
            }
        }
        return null;
    }

    private void authorizeCancellation(DataSource ds, long actorUserId, BookingView booking) {
        Optional<PortalGuardianProfile> guardianOpt = accessService.resolveGuardianProfile(ds, actorUserId);
        if (guardianOpt.isPresent() && guardianOpt.get().guardianId() == booking.guardianId()) {
            accessService.requireGuardianForStudent(ds, actorUserId, booking.studentId());
            return;
        }
        ConferenceAccess staff = accessService.accessForSchool(ds, actorUserId, booking.schoolId());
        if (staff.canManage() || (staff.canView() && actorUserId == booking.teacherUserId())) {
            return;
        }
        throw new ConferenceAccessDeniedException("Not authorized to cancel this conference booking.");
    }

    private static String resolveBookingMeetingMode(
            String requestedMode, String slotMode, boolean eventAllowsVirtual) {
        String effective;
        if (requestedMode == null || requestedMode.isBlank()) {
            effective = "virtual".equals(slotMode) ? "virtual" : "in_person";
        } else {
            effective = ConferenceSlotService.requireStatusIn(
                    requestedMode, ConferenceModels.BOOKING_MEETING_MODES, "Booking meeting mode");
        }
        if ("virtual".equals(effective)) {
            if (!eventAllowsVirtual || "in_person".equals(slotMode)) {
                throw new ConferenceValidationException("Virtual meeting mode is not available for this time slot.");
            }
        } else if ("virtual".equals(slotMode)) {
            throw new ConferenceValidationException("This time slot is virtual-only.");
        }
        return effective;
    }

    static String guardianLockKey(long guardianId) {
        return "conference:guardian:" + guardianId;
    }

    static String slotLockKey(long slotId) {
        return "conference:slot:" + slotId;
    }

    private static String truncate(String text, int maxLen) {
        if (text == null || text.length() <= maxLen) {
            return text;
        }
        return text.substring(0, maxLen);
    }

    private record ChildHead(
            long studentId,
            String studentName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            String relationship) {}

    private record ChildTeacherRow(
            long teacherUserId,
            String teacherName,
            String courseTitle,
            String room,
            long sectionSchoolId,
            Long hostSchoolId) {}

    private static final class TeacherAgg {
        final long teacherUserId;
        final String teacherName;
        final Set<String> courses = new LinkedHashSet<>();
        String room;

        TeacherAgg(long teacherUserId, String teacherName, String room) {
            this.teacherUserId = teacherUserId;
            this.teacherName = teacherName;
            this.room = ConferenceAccessService.cleanToNull(room);
        }
    }

    private static Optional<ChildHead> loadChildHead(JdbcClient jdbc, long studentId, long guardianId) {
        return jdbc.sql("""
                SELECT s.id AS student_id, s.preferred_first_name, s.first_name, s.last_name,
                       s.grade_level, s.school_id, sch.name AS school_name, sg.relationship
                FROM dbo.students AS s
                JOIN dbo.schools AS sch ON sch.id = s.school_id
                JOIN dbo.student_guardians AS sg
                  ON sg.student_id = s.id
                 AND sg.guardian_id = ?
                 AND sg.ended_at IS NULL
                WHERE s.id = ?
                  AND s.status COLLATE DATABASE_DEFAULT = N'active'
                """)
                .params(guardianId, studentId)
                .query((rs, n) -> new ChildHead(
                        rs.getLong("student_id"),
                        ConferenceSlotService.formatStudentName(
                                rs.getString("preferred_first_name"),
                                rs.getString("first_name"),
                                rs.getString("last_name")),
                        rs.getString("grade_level"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("relationship")))
                .optional();
    }

    private static List<ChildTeacherRow> loadActiveTeachersForStudent(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                SELECT DISTINCT st.user_id AS teacher_user_id,
                       u.display_name AS teacher_name,
                       c.title AS course_title,
                       sec.room,
                       sec.school_id AS section_school_id,
                       sec.host_school_id
                FROM dbo.student_schedules AS ss
                JOIN dbo.sections AS sec ON sec.id = ss.section_id AND sec.active = 1
                JOIN dbo.courses AS c ON c.id = sec.course_id
                JOIN dbo.section_teachers AS st ON st.section_id = sec.id AND st.active = 1
                JOIN dbo.users AS u
                  ON u.id = st.user_id
                 AND u.status COLLATE DATABASE_DEFAULT = N'active'
                WHERE ss.student_id = ?
                  AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                ORDER BY u.display_name ASC, c.title ASC
                """)
                .param(studentId)
                .query((rs, n) -> new ChildTeacherRow(
                        rs.getLong("teacher_user_id"),
                        rs.getString("teacher_name"),
                        rs.getString("course_title"),
                        rs.getString("room"),
                        rs.getLong("section_school_id"),
                        ConferenceSlotService.nullableLong(rs, "host_school_id")))
                .list();
    }

    private static final String BOOKING_SELECT_SQL = """
            SELECT b.id, b.event_id, e.title AS event_title,
                   e.school_id, sch.name AS school_name,
                   b.slot_id, s.teacher_user_id, tu.display_name AS teacher_name,
                   s.slot_date, s.starts_at, s.ends_at, s.location_label,
                   b.student_id, st.preferred_first_name, st.first_name AS student_first,
                   st.last_name AS student_last, st.grade_level AS student_grade_level,
                   b.guardian_id, g.first_name AS guardian_first, g.last_name AS guardian_last,
                   b.booked_by_user_id, b.meeting_mode, b.virtual_meeting_url,
                   b.interpreter_needed, b.interpreter_language, b.interpreter_status,
                   b.interpreter_assigned_to, b.checkin_status, b.checked_in_at,
                   b.guardian_notes, b.reminder_broadcast_id, b.status,
                   b.cancelled_at, b.cancelled_by_user_id, b.created_at, b.updated_at
            FROM dbo.conference_bookings AS b
            JOIN dbo.conference_events AS e ON e.id = b.event_id
            JOIN dbo.schools AS sch ON sch.id = e.school_id
            JOIN dbo.conference_teacher_slots AS s ON s.id = b.slot_id
            JOIN dbo.users AS tu ON tu.id = s.teacher_user_id
            JOIN dbo.students AS st ON st.id = b.student_id
            JOIN dbo.guardians AS g ON g.id = b.guardian_id
            """;

    private static BookingView loadBookingOrThrow(JdbcClient jdbc, long bookingId) {
        return jdbc.sql(BOOKING_SELECT_SQL + " WHERE b.id = ?")
                .param(bookingId)
                .query(ConferenceBookingService::mapBooking)
                .optional()
                .orElseThrow(() -> new ConferenceNotFoundException("Conference booking " + bookingId + " not found."));
    }

    private static List<BookingView> loadConfirmedBookingsForGuardian(
            JdbcClient jdbc, long guardianId, List<Long> eligibleStudentIds, Long eventIdFilter) {
        String placeholders = String.join(", ", eligibleStudentIds.stream().map(id -> "?").toList());
        StringBuilder sql = new StringBuilder(BOOKING_SELECT_SQL);
        List<Object> params = new ArrayList<>();
        sql.append(" WHERE b.guardian_id = ?");
        params.add(guardianId);
        sql.append(" AND b.status COLLATE DATABASE_DEFAULT = N'confirmed'");
        sql.append(" AND b.student_id IN (").append(placeholders).append(")");
        params.addAll(eligibleStudentIds);
        if (eventIdFilter != null && eventIdFilter > 0) {
            sql.append(" AND b.event_id = ?");
            params.add(eventIdFilter);
        }
        sql.append(" ORDER BY s.starts_at ASC, b.id ASC");

        return jdbc.sql(sql.toString())
                .params(params)
                .query(ConferenceBookingService::mapBooking)
                .list();
    }

    private static BookingView mapBooking(ResultSet rs, int rowNum) throws SQLException {
        return new BookingView(
                rs.getLong("id"),
                rs.getLong("event_id"),
                rs.getString("event_title"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("slot_id"),
                rs.getLong("teacher_user_id"),
                rs.getString("teacher_name"),
                rs.getDate("slot_date").toLocalDate(),
                ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("starts_at")),
                ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("ends_at")),
                rs.getString("location_label"),
                rs.getLong("student_id"),
                ConferenceSlotService.formatStudentName(
                        rs.getString("preferred_first_name"),
                        rs.getString("student_first"),
                        rs.getString("student_last")),
                rs.getString("student_grade_level"),
                rs.getLong("guardian_id"),
                ConferenceAccessService.formatGuardianName(
                        rs.getString("guardian_first"),
                        rs.getString("guardian_last"),
                        null),
                ConferenceSlotService.nullableLong(rs, "booked_by_user_id"),
                rs.getString("meeting_mode"),
                rs.getString("virtual_meeting_url"),
                rs.getBoolean("interpreter_needed"),
                rs.getString("interpreter_language"),
                rs.getString("interpreter_status"),
                rs.getString("interpreter_assigned_to"),
                rs.getString("checkin_status"),
                ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("checked_in_at")),
                rs.getString("guardian_notes"),
                ConferenceSlotService.nullableLong(rs, "reminder_broadcast_id"),
                rs.getString("status"),
                ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("cancelled_at")),
                ConferenceSlotService.nullableLong(rs, "cancelled_by_user_id"),
                ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("created_at")),
                ConferenceSlotService.fromUtcTimestamp(rs.getTimestamp("updated_at")));
    }
}
