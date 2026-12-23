package org.hydrogen.domain.conferences;

import java.net.URI;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConferenceConflictException;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConferenceNotFoundException;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConferenceValidationException;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConflictKind;
import org.hydrogen.domain.conferences.ConferenceModels.BreakInterval;
import org.hydrogen.domain.conferences.ConferenceModels.BulkSlotGenerateRequest;
import org.hydrogen.domain.conferences.ConferenceModels.BulkSlotGenerateResult;
import org.hydrogen.domain.conferences.ConferenceModels.ConferenceEvent;
import org.hydrogen.domain.conferences.ConferenceModels.CreateEventRequest;
import org.hydrogen.domain.conferences.ConferenceModels.TeacherOption;
import org.hydrogen.domain.conferences.ConferenceModels.TeacherSlotView;
import org.hydrogen.domain.conferences.ConferenceModels.UpdateEventRequest;
import org.hydrogen.domain.portals.PortalAccessService;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Manages school conference events ({@code dbo.conference_events}) and teacher time slots
 * ({@code dbo.conference_teacher_slots}) including bulk recurring slot generation with lunch/dinner
 * break exclusions, {@code https://} virtual meeting URL validation, and block/unblock controls.
 */
public class ConferenceSlotService {

    private static final int MAX_GENERATED_SLOTS_PER_BATCH = 500;

    private final ConferenceAccessService accessService;
    private final Clock clock;
    private final ZoneId districtZone;

    public ConferenceSlotService(ConferenceAccessService accessService) {
        this(accessService, Clock.system(PortalAccessService.DISTRICT_ZONE), PortalAccessService.DISTRICT_ZONE);
    }

    public ConferenceSlotService(ConferenceAccessService accessService, Clock clock, ZoneId districtZone) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    public ZoneId districtZone() {
        return districtZone;
    }

    public Clock clock() {
        return clock;
    }

    // ---- Conference Event CRUD & Lifecycle -----------------------------------------------------------------

    /** Creates a new conference event at the target school (requires {@code conferences.manage}). */
    public ConferenceEvent createEvent(DataSource ds, long actorUserId, CreateEventRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        if (request.schoolId() <= 0) {
            throw new ConferenceValidationException("schoolId must be positive.");
        }
        if (request.schoolYearId() <= 0) {
            throw new ConferenceValidationException("schoolYearId must be positive.");
        }
        accessService.requireManageAccess(ds, actorUserId, request.schoolId());

        String title = requireTrimmed(request.title(), "Event title", 200);
        String description = trimToNull(request.description(), 2000);
        LocalDate startsOn = requireNonNullDate(request.startsOn(), "Event start date");
        LocalDate endsOn = requireNonNullDate(request.endsOn(), "Event end date");
        if (endsOn.isBefore(startsOn)) {
            throw new ConferenceValidationException("Event end date cannot be before start date.");
        }
        validateBookingBounds(request.bookingOpensAt(), request.bookingClosesAt());

        int defaultSlotMinutes = request.defaultSlotMinutes() == null ? 15 : request.defaultSlotMinutes();
        validateRange(defaultSlotMinutes, 5, 120, "Default slot minutes");

        int minSiblingBuffer = request.minSiblingBufferMinutes() == null ? 0 : request.minSiblingBufferMinutes();
        validateRange(minSiblingBuffer, 0, 120, "Minimum sibling buffer minutes");

        boolean allowVirtual = request.allowVirtual() == null || request.allowVirtual();

        int reminderHours = request.reminderHoursBefore() == null ? 24 : request.reminderHoursBefore();
        validateRange(reminderHours, 0, 168, "Reminder hours before");

        String initialStatus = request.initialStatus() == null || request.initialStatus().isBlank()
                ? "draft"
                : request.initialStatus().trim().toLowerCase(Locale.ROOT);
        if (!"draft".equals(initialStatus) && !"open".equals(initialStatus)) {
            throw new ConferenceValidationException("Initial event status must be 'draft' or 'open'.");
        }

        long eventId = inAuditedTx(ds, actorUserId, jdbc -> {
            requireExists(jdbc, "SELECT COUNT(*) FROM dbo.schools WHERE id = ? AND active = 1",
                    request.schoolId(), "Active school not found.");
            requireExists(jdbc, "SELECT COUNT(*) FROM dbo.school_years WHERE id = ?",
                    request.schoolYearId(), "School year not found.");
            if (request.termId() != null) {
                requireExists(jdbc, "SELECT COUNT(*) FROM dbo.terms WHERE id = ? AND school_year_id = ?",
                        request.termId(), request.schoolYearId(), "Term not found for school year.");
            }
            return jdbc.sql("""
                    INSERT INTO dbo.conference_events (
                        school_id, school_year_id, term_id, title, description,
                        starts_on, ends_on, booking_opens_at, booking_closes_at,
                        default_slot_minutes, min_sibling_buffer_minutes, allow_virtual,
                        reminder_hours_before, status, created_by_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                    """)
                    .params(
                            request.schoolId(),
                            request.schoolYearId(),
                            nullableBigInt(request.termId()),
                            title,
                            nullableString(description),
                            Date.valueOf(startsOn),
                            Date.valueOf(endsOn),
                            toUtcTimestampParam(request.bookingOpensAt()),
                            toUtcTimestampParam(request.bookingClosesAt()),
                            defaultSlotMinutes,
                            minSiblingBuffer,
                            allowVirtual,
                            reminderHours,
                            initialStatus,
                            actorUserId > 0 ? actorUserId : nullableBigInt(null))
                    .query(Long.class)
                    .single();
        });

        return loadEventOrThrow(JdbcClient.create(ds), eventId);
    }

    /** Updates mutable fields on an existing non-cancelled conference event (requires {@code conferences.manage}). */
    public ConferenceEvent updateEvent(DataSource ds, long actorUserId, long eventId, UpdateEventRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        ConferenceEvent existing = loadEventOrThrow(JdbcClient.create(ds), eventId);
        accessService.requireManageAccess(ds, actorUserId, existing.schoolId());

        if ("cancelled".equals(existing.status())) {
            throw new ConferenceConflictException(
                    ConflictKind.INVALID_STATE_TRANSITION,
                    "Cancelled conference events cannot be modified.");
        }

        String title = request.title() == null ? existing.title() : requireTrimmed(request.title(), "Event title", 200);
        String description = request.description() == null
                ? existing.description()
                : trimToNull(request.description(), 2000);
        LocalDate startsOn = request.startsOn() == null ? existing.startsOn() : request.startsOn();
        LocalDate endsOn = request.endsOn() == null ? existing.endsOn() : request.endsOn();
        if (endsOn.isBefore(startsOn)) {
            throw new ConferenceValidationException("Event end date cannot be before start date.");
        }
        Instant opensAt = request.bookingOpensAt() != null ? request.bookingOpensAt() : existing.bookingOpensAt();
        Instant closesAt = request.bookingClosesAt() != null ? request.bookingClosesAt() : existing.bookingClosesAt();
        validateBookingBounds(opensAt, closesAt);

        int defaultSlotMinutes = request.defaultSlotMinutes() == null
                ? existing.defaultSlotMinutes()
                : request.defaultSlotMinutes();
        validateRange(defaultSlotMinutes, 5, 120, "Default slot minutes");

        int minSiblingBuffer = request.minSiblingBufferMinutes() == null
                ? existing.minSiblingBufferMinutes()
                : request.minSiblingBufferMinutes();
        validateRange(minSiblingBuffer, 0, 120, "Minimum sibling buffer minutes");

        boolean allowVirtual = request.allowVirtual() == null ? existing.allowVirtual() : request.allowVirtual();

        int reminderHours = request.reminderHoursBefore() == null
                ? existing.reminderHoursBefore()
                : request.reminderHoursBefore();
        validateRange(reminderHours, 0, 168, "Reminder hours before");

        inAuditedTx(ds, actorUserId, jdbc -> {
            jdbc.sql("""
                    UPDATE dbo.conference_events
                       SET title = ?,
                           description = ?,
                           starts_on = ?,
                           ends_on = ?,
                           booking_opens_at = ?,
                           booking_closes_at = ?,
                           default_slot_minutes = ?,
                           min_sibling_buffer_minutes = ?,
                           allow_virtual = ?,
                           reminder_hours_before = ?,
                           updated_at = SYSUTCDATETIME()
                     WHERE id = ?
                    """)
                    .params(
                            title,
                            nullableString(description),
                            Date.valueOf(startsOn),
                            Date.valueOf(endsOn),
                            toUtcTimestampParam(opensAt),
                            toUtcTimestampParam(closesAt),
                            defaultSlotMinutes,
                            minSiblingBuffer,
                            allowVirtual,
                            reminderHours,
                            eventId)
                    .update();
            return null;
        });

        return loadEventOrThrow(JdbcClient.create(ds), eventId);
    }

    /**
     * Transitions event status ({@code draft}, {@code open}, {@code closed}, {@code cancelled}).
     * {@code cancelled} is terminal.
     */
    public ConferenceEvent transitionEventStatus(DataSource ds, long actorUserId, long eventId, String newStatus) {
        Objects.requireNonNull(ds, "ds");
        String target = requireStatusIn(newStatus, ConferenceModels.EVENT_STATUSES, "Event status");
        ConferenceEvent existing = loadEventOrThrow(JdbcClient.create(ds), eventId);
        accessService.requireManageAccess(ds, actorUserId, existing.schoolId());

        if (target.equals(existing.status())) {
            return existing;
        }
        if ("cancelled".equals(existing.status())) {
            throw new ConferenceConflictException(
                    ConflictKind.INVALID_STATE_TRANSITION,
                    "A cancelled conference event cannot transition to '" + target + "'.");
        }

        inAuditedTx(ds, actorUserId, jdbc -> {
            jdbc.sql("""
                    UPDATE dbo.conference_events
                       SET status = ?,
                           updated_at = SYSUTCDATETIME()
                     WHERE id = ?
                    """)
                    .params(target, eventId)
                    .update();
            return null;
        });

        return loadEventOrThrow(JdbcClient.create(ds), eventId);
    }

    /** Loads a single conference event with live slot/booking/interpreter counts. */
    public ConferenceEvent getEvent(DataSource ds, long actorUserId, long eventId) {
        Objects.requireNonNull(ds, "ds");
        ConferenceEvent event = loadEventOrThrow(JdbcClient.create(ds), eventId);
        accessService.requireViewAccess(ds, actorUserId, event.schoolId());
        return event;
    }

    /** Lists all conference events for a single school (requires any {@code conferences.*} permission). */
    public List<ConferenceEvent> listEventsForSchool(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requireViewAccess(ds, actorUserId, schoolId);
        return JdbcClient.create(ds)
                .sql(EVENT_SELECT_SQL + " WHERE e.school_id = ? ORDER BY e.starts_on DESC, e.id DESC")
                .param(schoolId)
                .query(ConferenceSlotService::mapEvent)
                .list();
    }

    /** Lists all conference events across every school accessible to {@code actorUserId}. */
    public List<ConferenceEvent> listEventsForAccessibleSchools(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        List<Long> schoolIds = accessService.accessibleSchoolIds(ds, actorUserId);
        if (schoolIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(", ", schoolIds.stream().map(id -> "?").toList());
        return JdbcClient.create(ds)
                .sql(EVENT_SELECT_SQL + " WHERE e.school_id IN (" + placeholders + ") ORDER BY e.starts_on DESC, e.id DESC")
                .params(schoolIds)
                .query(ConferenceSlotService::mapEvent)
                .list();
    }

    // ---- Bulk Slot Generator & Individual Slot Controls ----------------------------------------------------

    /**
     * Generates recurring teacher conference slots across {@code [startDate, endDate]} excluding any
     * configured lunch/dinner {@link BreakInterval}s and skipping already-existing start timestamps.
     */
    public BulkSlotGenerateResult generateSlots(
            DataSource ds, long actorUserId, BulkSlotGenerateRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");

        ConferenceEvent event = loadEventOrThrow(JdbcClient.create(ds), request.eventId());
        accessService.requireTeacherOrManageAccess(ds, actorUserId, event.schoolId(), request.teacherUserId());

        if ("cancelled".equals(event.status())) {
            throw new ConferenceConflictException(
                    ConflictKind.INVALID_STATE_TRANSITION,
                    "Cannot generate slots for a cancelled conference event.");
        }

        LocalDate startDate = request.startDate() != null ? request.startDate() : event.startsOn();
        LocalDate endDate = request.endDate() != null ? request.endDate() : startDate;
        if (endDate.isBefore(startDate)) {
            throw new ConferenceValidationException("Slot generation end date cannot be before start date.");
        }
        if (startDate.isBefore(event.startsOn()) || endDate.isAfter(event.endsOn())) {
            throw new ConferenceValidationException(
                    "Slot generation dates must fall within the event dates ("
                            + event.startsOn() + " to " + event.endsOn() + ").");
        }
        LocalTime dayStart = Objects.requireNonNull(request.dayStartTime(), "dayStartTime");
        LocalTime dayEnd = Objects.requireNonNull(request.dayEndTime(), "dayEndTime");
        if (!dayEnd.isAfter(dayStart)) {
            throw new ConferenceValidationException("Daily end time must be after daily start time.");
        }

        int slotMinutes = request.slotMinutes() == null ? event.defaultSlotMinutes() : request.slotMinutes();
        validateRange(slotMinutes, 5, 120, "Slot length minutes");

        List<BreakInterval> breaks = request.breaks();
        for (BreakInterval b : breaks) {
            if (!b.endsAt().isAfter(b.startsAt())) {
                throw new ConferenceValidationException("Each break interval end time must be after its start time.");
            }
        }

        String mode = request.meetingMode() == null || request.meetingMode().isBlank()
                ? "in_person"
                : requireStatusIn(request.meetingMode(), ConferenceModels.SLOT_MEETING_MODES, "Meeting mode");
        if (!event.allowVirtual() && ("virtual".equals(mode) || "hybrid".equals(mode))) {
            throw new ConferenceValidationException("This conference event does not allow virtual meetings.");
        }

        String cleanLocation = trimToNull(request.locationLabel(), 120);
        String cleanUrl = validateHttpsUrlOrNull(request.virtualMeetingUrl());

        record CandidateSlot(LocalDate date, Instant startsAt, Instant endsAt) {}
        List<CandidateSlot> candidates = new ArrayList<>();
        for (LocalDate day = startDate; !day.isAfter(endDate); day = day.plusDays(1)) {
            if (request.skipWeekends()
                    && (day.getDayOfWeek() == DayOfWeek.SATURDAY || day.getDayOfWeek() == DayOfWeek.SUNDAY)) {
                continue;
            }
            LocalTime cursor = dayStart;
            while (true) {
                LocalTime next = cursor.plusMinutes(slotMinutes);
                // Guard against midnight wrap-around and exceeding dayEnd.
                if (!next.isAfter(cursor) || next.isAfter(dayEnd)) {
                    break;
                }
                LocalTime jumpTo = null;
                for (BreakInterval b : breaks) {
                    if (cursor.isBefore(b.endsAt()) && next.isAfter(b.startsAt())) {
                        if (jumpTo == null || b.endsAt().isAfter(jumpTo)) {
                            jumpTo = b.endsAt();
                        }
                    }
                }
                if (jumpTo != null) {
                    cursor = jumpTo.isAfter(cursor) ? jumpTo : next;
                    continue;
                }
                Instant startUtc = ZonedDateTime.of(day, cursor, districtZone).toInstant();
                Instant endUtc = ZonedDateTime.of(day, next, districtZone).toInstant();
                if (!endUtc.isAfter(startUtc)) {
                    cursor = next;
                    continue;
                }
                candidates.add(new CandidateSlot(day, startUtc, endUtc));
                if (candidates.size() > MAX_GENERATED_SLOTS_PER_BATCH) {
                    throw new ConferenceValidationException(
                            "A single bulk generation run may create at most "
                                    + MAX_GENERATED_SLOTS_PER_BATCH + " slots.");
                }
                cursor = next;
            }
        }

        if (candidates.isEmpty()) {
            return new BulkSlotGenerateResult(0, 0, List.of());
        }

        record InsertOutcome(List<Long> createdIds, int skippedCount) {}
        InsertOutcome outcome = inAuditedTx(ds, actorUserId, jdbc -> {
            requireExists(jdbc,
                    "SELECT COUNT(*) FROM dbo.users WHERE id = ? AND status COLLATE DATABASE_DEFAULT = N'active'",
                    request.teacherUserId(),
                    "Active teacher user account not found.");

            List<Long> createdIds = new ArrayList<>();
            int skipped = 0;
            for (CandidateSlot c : candidates) {
                Timestamp startTs = toUtcTimestamp(c.startsAt());
                Integer existingCount = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.conference_teacher_slots
                        WHERE event_id = ?
                          AND teacher_user_id = ?
                          AND starts_at = ?
                        """)
                        .params(event.id(), request.teacherUserId(), startTs)
                        .query(Integer.class)
                        .single();
                if (existingCount != null && existingCount > 0) {
                    skipped++;
                    continue;
                }
                long slotId = jdbc.sql("""
                        INSERT INTO dbo.conference_teacher_slots (
                            event_id, school_id, teacher_user_id, slot_date,
                            starts_at, ends_at, location_label, meeting_mode,
                            virtual_meeting_url, status
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, N'open');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                        .params(
                                event.id(),
                                event.schoolId(),
                                request.teacherUserId(),
                                Date.valueOf(c.date()),
                                startTs,
                                toUtcTimestamp(c.endsAt()),
                                nullableString(cleanLocation),
                                mode,
                                nullableString(cleanUrl))
                        .query(Long.class)
                        .single();
                createdIds.add(slotId);
            }
            return new InsertOutcome(createdIds, skipped);
        });

        List<TeacherSlotView> createdViews = outcome.createdIds().isEmpty()
                ? List.of()
                : loadSlotsByIds(JdbcClient.create(ds), outcome.createdIds());
        return new BulkSlotGenerateResult(outcome.createdIds().size(), outcome.skippedCount(), createdViews);
    }

    /** Blocks an open, unbooked teacher slot so families cannot select it. */
    public TeacherSlotView blockSlot(DataSource ds, long actorUserId, long slotId) {
        Objects.requireNonNull(ds, "ds");
        TeacherSlotView current = loadSlotOrThrow(JdbcClient.create(ds), slotId);
        accessService.requireTeacherOrManageAccess(ds, actorUserId, current.schoolId(), current.teacherUserId());

        if (current.isBooked()) {
            throw new ConferenceConflictException(
                    ConflictKind.SLOT_ALREADY_BOOKED,
                    "Cancel the confirmed booking on this slot before blocking it.");
        }
        if ("cancelled".equals(current.status())) {
            throw new ConferenceConflictException(
                    ConflictKind.INVALID_STATE_TRANSITION,
                    "Cancelled slots cannot be blocked.");
        }
        if ("blocked".equals(current.status())) {
            return current;
        }

        inAuditedTx(ds, actorUserId, jdbc -> {
            Integer activeBookings = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.conference_bookings
                    WHERE slot_id = ?
                      AND status COLLATE DATABASE_DEFAULT = N'confirmed'
                    """)
                    .param(slotId)
                    .query(Integer.class)
                    .single();
            if (activeBookings != null && activeBookings > 0) {
                throw new ConferenceConflictException(
                        ConflictKind.SLOT_ALREADY_BOOKED,
                        "Cancel the confirmed booking on this slot before blocking it.");
            }
            jdbc.sql("""
                    UPDATE dbo.conference_teacher_slots
                       SET status = N'blocked',
                           updated_at = SYSUTCDATETIME()
                     WHERE id = ?
                       AND status COLLATE DATABASE_DEFAULT = N'open'
                    """)
                    .param(slotId)
                    .update();
            return null;
        });

        return loadSlotOrThrow(JdbcClient.create(ds), slotId);
    }

    /** Re-opens a blocked teacher slot so families can book it again. */
    public TeacherSlotView unblockSlot(DataSource ds, long actorUserId, long slotId) {
        Objects.requireNonNull(ds, "ds");
        TeacherSlotView current = loadSlotOrThrow(JdbcClient.create(ds), slotId);
        accessService.requireTeacherOrManageAccess(ds, actorUserId, current.schoolId(), current.teacherUserId());

        if ("cancelled".equals(current.status())) {
            throw new ConferenceConflictException(
                    ConflictKind.INVALID_STATE_TRANSITION,
                    "Cancelled slots cannot be reopened.");
        }
        if ("open".equals(current.status())) {
            return current;
        }

        inAuditedTx(ds, actorUserId, jdbc -> {
            jdbc.sql("""
                    UPDATE dbo.conference_teacher_slots
                       SET status = N'open',
                           updated_at = SYSUTCDATETIME()
                     WHERE id = ?
                       AND status COLLATE DATABASE_DEFAULT = N'blocked'
                    """)
                    .param(slotId)
                    .update();
            return null;
        });

        return loadSlotOrThrow(JdbcClient.create(ds), slotId);
    }

    /** Updates room label, meeting mode, and optional {@code https://} virtual meeting URL on a slot. */
    public TeacherSlotView updateSlotDetails(
            DataSource ds,
            long actorUserId,
            long slotId,
            String locationLabel,
            String meetingMode,
            String virtualMeetingUrl) {
        Objects.requireNonNull(ds, "ds");
        TeacherSlotView current = loadSlotOrThrow(JdbcClient.create(ds), slotId);
        accessService.requireTeacherOrManageAccess(ds, actorUserId, current.schoolId(), current.teacherUserId());
        ConferenceEvent event = loadEventOrThrow(JdbcClient.create(ds), current.eventId());

        String cleanMode = meetingMode == null || meetingMode.isBlank()
                ? current.meetingMode()
                : requireStatusIn(meetingMode, ConferenceModels.SLOT_MEETING_MODES, "Meeting mode");
        if (!event.allowVirtual() && ("virtual".equals(cleanMode) || "hybrid".equals(cleanMode))) {
            throw new ConferenceValidationException("This conference event does not allow virtual meetings.");
        }
        String cleanLocation = trimToNull(locationLabel, 120);
        String cleanUrl = validateHttpsUrlOrNull(virtualMeetingUrl);

        inAuditedTx(ds, actorUserId, jdbc -> {
            jdbc.sql("""
                    UPDATE dbo.conference_teacher_slots
                       SET location_label = ?,
                           meeting_mode = ?,
                           virtual_meeting_url = ?,
                           updated_at = SYSUTCDATETIME()
                     WHERE id = ?
                    """)
                    .params(nullableString(cleanLocation), cleanMode, nullableString(cleanUrl), slotId)
                    .update();
            return null;
        });

        return loadSlotOrThrow(JdbcClient.create(ds), slotId);
    }

    /** Lists all slots for an event (optionally filtered to one teacher), paired with confirmed booking details. */
    public List<TeacherSlotView> listSlotsForEvent(
            DataSource ds, long actorUserId, long eventId, Long teacherUserIdFilter) {
        Objects.requireNonNull(ds, "ds");
        ConferenceEvent event = loadEventOrThrow(JdbcClient.create(ds), eventId);
        accessService.requireViewAccess(ds, actorUserId, event.schoolId());

        StringBuilder sql = new StringBuilder(SLOT_SELECT_SQL);
        List<Object> params = new ArrayList<>();
        sql.append(" WHERE s.event_id = ?");
        params.add(eventId);
        if (teacherUserIdFilter != null && teacherUserIdFilter > 0) {
            sql.append(" AND s.teacher_user_id = ?");
            params.add(teacherUserIdFilter);
        }
        sql.append(" ORDER BY s.starts_at ASC, u.display_name ASC, s.id ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(ConferenceSlotService::mapSlot)
                .list();
    }

    /** Lists active teachers associated with {@code schoolId} (for staff slot builder selection). */
    public List<TeacherOption> listTeachersForSchool(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requireViewAccess(ds, actorUserId, schoolId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT u.id, u.display_name, u.email
                        FROM dbo.users AS u
                        WHERE u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND (
                              EXISTS (
                                  SELECT 1
                                  FROM dbo.section_teachers AS st
                                  JOIN dbo.sections AS sec ON sec.id = st.section_id AND sec.active = 1
                                  WHERE st.user_id = u.id
                                    AND st.active = 1
                                    AND (sec.school_id = ? OR sec.host_school_id = ?)
                              )
                              OR EXISTS (
                                  SELECT 1
                                  FROM dbo.user_role_assignments AS ura
                                  JOIN dbo.roles AS r ON r.id = ura.role_id
                                  WHERE ura.user_id = u.id
                                    AND ura.active = 1
                                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                    AND (ura.school_id = ? OR ura.school_id IS NULL)
                                    AND r.role_key COLLATE DATABASE_DEFAULT = N'teacher'
                              )
                          )
                        ORDER BY u.display_name ASC, u.id ASC
                        """)
                .params(schoolId, schoolId, schoolId)
                .query((rs, n) -> new TeacherOption(
                        rs.getLong("id"),
                        rs.getString("display_name"),
                        rs.getString("email")))
                .list();
    }

    // ---- Shared Package-Private Helpers --------------------------------------------------------------------

    static String validateHttpsUrlOrNull(String raw) {
        String trimmed = trimToNull(raw, 512);
        if (trimmed == null) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (Character.isWhitespace(ch) || Character.isISOControl(ch)) {
                throw new ConferenceValidationException("Virtual meeting URL cannot contain spaces or control characters.");
            }
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new ConferenceValidationException("Virtual meeting URL is not a valid URL.");
        }
        if (uri.getScheme() == null || !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new ConferenceValidationException("Virtual meeting URL must start with https://.");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new ConferenceValidationException("Virtual meeting URL must include a valid host name.");
        }
        return trimmed;
    }

    static Timestamp toUtcTimestamp(Instant instant) {
        Objects.requireNonNull(instant, "instant");
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    static Object toUtcTimestampParam(Instant instant) {
        return instant == null
                ? new SqlParameterValue(Types.TIMESTAMP, null)
                : toUtcTimestamp(instant);
    }

    static Instant fromUtcTimestamp(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    static Object nullableString(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    static Object nullableBigInt(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    static String trimToNull(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > maxLen) {
            throw new ConferenceValidationException("Value exceeds maximum length of " + maxLen + " characters.");
        }
        return trimmed;
    }

    static String requireTrimmed(String value, String label, int maxLen) {
        String trimmed = trimToNull(value, maxLen);
        if (trimmed == null) {
            throw new ConferenceValidationException(label + " is required.");
        }
        return trimmed;
    }

    static String requireStatusIn(String value, Set<String> allowed, String label) {
        if (value == null || value.isBlank()) {
            throw new ConferenceValidationException(label + " is required.");
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(normalized)) {
            throw new ConferenceValidationException(label + " must be one of " + allowed + ".");
        }
        return normalized;
    }

    static <T> T inAuditedTx(DataSource ds, long actorUserId, Function<JdbcClient, T> work) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> inAuditedTx(ds, actorUserId, work));
        }
        if (actorUserId <= 0) {
            return work.apply(JdbcClient.create(ds));
        }
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.apply(JdbcClient.create(ds)));
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Setting conference audit actor context", null, e);
        }
    }

    // ---- Internal Queries & Row Mappers --------------------------------------------------------------------

    private static final String EVENT_SELECT_SQL = """
            SELECT e.id, e.school_id, sch.name AS school_name, e.school_year_id, e.term_id,
                   e.title, e.description, e.starts_on, e.ends_on,
                   e.booking_opens_at, e.booking_closes_at,
                   e.default_slot_minutes, e.min_sibling_buffer_minutes,
                   e.allow_virtual, e.reminder_hours_before, e.status,
                   e.created_by_user_id, e.created_at, e.updated_at,
                   ISNULL(slot_stats.total_slots, 0) AS total_slots,
                   ISNULL(slot_stats.open_slots, 0) AS open_slots,
                   ISNULL(booking_stats.confirmed_bookings, 0) AS confirmed_bookings,
                   ISNULL(booking_stats.interpreter_requests, 0) AS interpreter_requests
            FROM dbo.conference_events AS e
            JOIN dbo.schools AS sch ON sch.id = e.school_id
            OUTER APPLY (
                SELECT COUNT(*) AS total_slots,
                       SUM(CASE
                           WHEN ts.status COLLATE DATABASE_DEFAULT = N'open'
                            AND cb.id IS NULL
                           THEN 1 ELSE 0 END) AS open_slots
                FROM dbo.conference_teacher_slots AS ts
                LEFT JOIN dbo.conference_bookings AS cb
                  ON cb.slot_id = ts.id
                 AND cb.status COLLATE DATABASE_DEFAULT = N'confirmed'
                WHERE ts.event_id = e.id
            ) AS slot_stats
            OUTER APPLY (
                SELECT COUNT(*) AS confirmed_bookings,
                       SUM(CASE WHEN cb.interpreter_needed = 1 THEN 1 ELSE 0 END) AS interpreter_requests
                FROM dbo.conference_bookings AS cb
                WHERE cb.event_id = e.id
                  AND cb.status COLLATE DATABASE_DEFAULT = N'confirmed'
            ) AS booking_stats
            """;

    private static final String SLOT_SELECT_SQL = """
            SELECT s.id AS slot_id, s.event_id, s.school_id, s.teacher_user_id,
                   u.display_name AS teacher_name,
                   s.slot_date, s.starts_at, s.ends_at,
                   s.location_label, s.meeting_mode, s.virtual_meeting_url, s.status,
                   b.id AS booking_id, b.student_id,
                   st.first_name AS student_first_name, st.last_name AS student_last_name,
                   st.preferred_first_name AS student_preferred_first_name,
                   st.grade_level AS student_grade_level,
                   b.guardian_id,
                   g.first_name AS guardian_first_name, g.last_name AS guardian_last_name,
                   b.meeting_mode AS booking_meeting_mode,
                   ISNULL(b.interpreter_needed, CAST(0 AS BIT)) AS interpreter_needed,
                   b.interpreter_language, b.interpreter_status, b.interpreter_assigned_to,
                   b.checkin_status, b.checked_in_at, b.guardian_notes
            FROM dbo.conference_teacher_slots AS s
            JOIN dbo.users AS u ON u.id = s.teacher_user_id
            LEFT JOIN dbo.conference_bookings AS b
              ON b.slot_id = s.id
             AND b.status COLLATE DATABASE_DEFAULT = N'confirmed'
            LEFT JOIN dbo.students AS st ON st.id = b.student_id
            LEFT JOIN dbo.guardians AS g ON g.id = b.guardian_id
            """;

    static ConferenceEvent loadEventOrThrow(JdbcClient jdbc, long eventId) {
        return jdbc.sql(EVENT_SELECT_SQL + " WHERE e.id = ?")
                .param(eventId)
                .query(ConferenceSlotService::mapEvent)
                .optional()
                .orElseThrow(() -> new ConferenceNotFoundException("Conference event " + eventId + " not found."));
    }

    private static TeacherSlotView loadSlotOrThrow(JdbcClient jdbc, long slotId) {
        return jdbc.sql(SLOT_SELECT_SQL + " WHERE s.id = ?")
                .param(slotId)
                .query(ConferenceSlotService::mapSlot)
                .optional()
                .orElseThrow(() -> new ConferenceNotFoundException("Conference slot " + slotId + " not found."));
    }

    private static List<TeacherSlotView> loadSlotsByIds(JdbcClient jdbc, List<Long> ids) {
        List<TeacherSlotView> out = new ArrayList<>();
        for (int start = 0; start < ids.size(); start += 400) {
            List<Long> chunk = ids.subList(start, Math.min(start + 400, ids.size()));
            String placeholders = String.join(", ", chunk.stream().map(id -> "?").toList());
            out.addAll(jdbc.sql(SLOT_SELECT_SQL + " WHERE s.id IN (" + placeholders + ") ORDER BY s.starts_at ASC, s.id ASC")
                    .params(chunk)
                    .query(ConferenceSlotService::mapSlot)
                    .list());
        }
        return List.copyOf(out);
    }

    private static ConferenceEvent mapEvent(ResultSet rs, int rowNum) throws SQLException {
        return new ConferenceEvent(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("school_year_id"),
                nullableLong(rs, "term_id"),
                rs.getString("title"),
                rs.getString("description"),
                rs.getDate("starts_on").toLocalDate(),
                rs.getDate("ends_on").toLocalDate(),
                fromUtcTimestamp(rs.getTimestamp("booking_opens_at")),
                fromUtcTimestamp(rs.getTimestamp("booking_closes_at")),
                rs.getInt("default_slot_minutes"),
                rs.getInt("min_sibling_buffer_minutes"),
                rs.getBoolean("allow_virtual"),
                rs.getInt("reminder_hours_before"),
                rs.getString("status"),
                nullableLong(rs, "created_by_user_id"),
                fromUtcTimestamp(rs.getTimestamp("created_at")),
                fromUtcTimestamp(rs.getTimestamp("updated_at")),
                rs.getInt("total_slots"),
                rs.getInt("open_slots"),
                rs.getInt("confirmed_bookings"),
                rs.getInt("interpreter_requests"));
    }

    private static TeacherSlotView mapSlot(ResultSet rs, int rowNum) throws SQLException {
        Long bookingId = nullableLong(rs, "booking_id");
        Long studentId = nullableLong(rs, "student_id");
        Long guardianId = nullableLong(rs, "guardian_id");
        return new TeacherSlotView(
                rs.getLong("slot_id"),
                rs.getLong("event_id"),
                rs.getLong("school_id"),
                rs.getLong("teacher_user_id"),
                rs.getString("teacher_name"),
                rs.getDate("slot_date").toLocalDate(),
                fromUtcTimestamp(rs.getTimestamp("starts_at")),
                fromUtcTimestamp(rs.getTimestamp("ends_at")),
                rs.getString("location_label"),
                rs.getString("meeting_mode"),
                rs.getString("virtual_meeting_url"),
                rs.getString("status"),
                bookingId,
                studentId,
                studentId == null ? null : formatStudentName(
                        rs.getString("student_preferred_first_name"),
                        rs.getString("student_first_name"),
                        rs.getString("student_last_name")),
                studentId == null ? null : rs.getString("student_grade_level"),
                guardianId,
                guardianId == null ? null : ConferenceAccessService.formatGuardianName(
                        rs.getString("guardian_first_name"),
                        rs.getString("guardian_last_name"),
                        null),
                rs.getString("booking_meeting_mode"),
                rs.getBoolean("interpreter_needed"),
                rs.getString("interpreter_language"),
                rs.getString("interpreter_status"),
                rs.getString("interpreter_assigned_to"),
                rs.getString("checkin_status"),
                fromUtcTimestamp(rs.getTimestamp("checked_in_at")),
                rs.getString("guardian_notes"));
    }

    static String formatStudentName(String preferredFirst, String first, String last) {
        String given = ConferenceAccessService.cleanToNull(preferredFirst);
        if (given == null) {
            given = ConferenceAccessService.cleanToNull(first);
        }
        String family = ConferenceAccessService.cleanToNull(last);
        if (given != null && family != null) {
            return given + " " + family;
        }
        if (given != null) {
            return given;
        }
        return family != null ? family : "Student";
    }

    static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long val = rs.getLong(column);
        return rs.wasNull() ? null : val;
    }

    private static LocalDate requireNonNullDate(LocalDate value, String label) {
        if (value == null) {
            throw new ConferenceValidationException(label + " is required.");
        }
        return value;
    }

    private static void validateBookingBounds(Instant opensAt, Instant closesAt) {
        if (opensAt != null && closesAt != null && closesAt.isBefore(opensAt)) {
            throw new ConferenceValidationException("Booking close time cannot be before booking open time.");
        }
    }

    private static void validateRange(int value, int min, int max, String label) {
        if (value < min || value > max) {
            throw new ConferenceValidationException(label + " must be between " + min + " and " + max + ".");
        }
    }

    private static void requireExists(JdbcClient jdbc, String sql, long param, String message) {
        Integer count = jdbc.sql(sql).param(param).query(Integer.class).single();
        if (count == null || count == 0) {
            throw new ConferenceValidationException(message);
        }
    }

    private static void requireExists(JdbcClient jdbc, String sql, long p1, long p2, String message) {
        Integer count = jdbc.sql(sql).params(p1, p2).query(Integer.class).single();
        if (count == null || count == 0) {
            throw new ConferenceValidationException(message);
        }
    }
}
