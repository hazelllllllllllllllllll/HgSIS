package org.hydrogen.web.conferences;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.conferences.ConferenceWebSupport.ConferenceAccess;
import org.hydrogen.web.conferences.ConferenceWebSupport.EventSummaryRow;
import org.hydrogen.web.conferences.ConferenceWebSupport.InterpreterQueueRow;
import org.hydrogen.web.conferences.ConferenceWebSupport.SchoolYearOption;
import org.hydrogen.web.conferences.ConferenceWebSupport.SlotRosterRow;
import org.hydrogen.web.conferences.ConferenceWebSupport.TeacherOption;
import org.hydrogen.web.conferences.ConferenceWebSupport.TermOption;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Staff, teacher, and EL interpreter controller for Parent-Teacher Conferences ({@code /conferences/**}).
 *
 * <p>Security &amp; privacy invariants:
 * <ul>
 *   <li>Every route carries FERPA {@code @AuditsStudentAccess}, enforces {@code Cache-Control: private, no-store}
 *       with {@code Vary: Cookie}, requires authentication ({@code 401}) and school-scoped RBAC ({@code 403}),
 *       omits student names from {@code <title>}, and marks student &amp; guardian PII with
 *       {@code data-pii-blur}.</li>
 *   <li>All mutations run through {@link ActorContextConnection} so {@code dbo.record_changes} triggers capture
 *       the signed-in staff actor.</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "conferences")
public class StaffConferenceController {

    private static final int MAX_GENERATED_SLOTS = 240;

    private final TenantPoolManager pools;

    public StaffConferenceController(TenantPoolManager pools) {
        this.pools = Objects.requireNonNull(pools, "pools");
    }

    // ---- Conference Events Index ---------------------------------------------------------------------------

    @GetMapping("/conferences")
    @AuditsStudentAccess(action = "viewed_conferences_index")
    public String index(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        ConferenceWebSupport.noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = ConferenceWebSupport.requireActor(request);
        requireModuleEnabled(ds);

        List<Long> accessibleIds = ConferenceWebSupport.accessibleSchoolIds(ds, actor);
        long resolvedSchoolId = ConferenceWebSupport.resolveSchoolId(accessibleIds, schoolId);
        ConferenceAccess access = ConferenceWebSupport.accessForSchool(ds, actor, resolvedSchoolId);

        if (!access.canOpenEvents()) {
            if (access.canOpenInterpreterQueue()) {
                return "redirect:/conferences/interpreters?schoolId=" + resolvedSchoolId;
            }
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view conferences.");
        }

        List<SchoolOption> visibleSchools = ConferenceWebSupport.loadVisibleSchools(ds, accessibleIds);
        List<EventSummaryRow> events = loadEventsForSchool(ds, resolvedSchoolId);
        List<SchoolYearOption> schoolYears = access.canManage()
                ? ConferenceWebSupport.loadSchoolYears(ds)
                : List.of();
        List<TermOption> terms = access.canManage()
                ? ConferenceWebSupport.loadTermsForSchool(ds, resolvedSchoolId)
                : List.of();

        long openEventsCount = events.stream().filter(e -> "open".equals(e.status())).count();
        int totalSlotsCount = events.stream().mapToInt(EventSummaryRow::totalSlots).sum();
        int bookedSlotsCount = events.stream().mapToInt(EventSummaryRow::bookedSlots).sum();
        int interpreterCount = events.stream().mapToInt(EventSummaryRow::interpreterRequests).sum();

        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("events", events);
        model.addAttribute("schoolYears", schoolYears);
        model.addAttribute("terms", terms);
        model.addAttribute("openEventsCount", openEventsCount);
        model.addAttribute("totalSlotsCount", totalSlotsCount);
        model.addAttribute("bookedSlotsCount", bookedSlotsCount);
        model.addAttribute("interpreterCount", interpreterCount);
        model.addAttribute("todayIso", SchedulingClock.today().toString());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "conferences/index";
    }

    @PostMapping("/conferences/events")
    @AuditsStudentAccess(action = "created_conference_event")
    public String createEvent(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam("title") String title,
            @RequestParam(name = "description", required = false) String description,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "termId", required = false) Long termId,
            @RequestParam("startsOn") String startsOnRaw,
            @RequestParam("endsOn") String endsOnRaw,
            @RequestParam(name = "bookingOpensAt", required = false) String bookingOpensAtRaw,
            @RequestParam(name = "bookingClosesAt", required = false) String bookingClosesAtRaw,
            @RequestParam(name = "defaultSlotMinutes", defaultValue = "15") int defaultSlotMinutes,
            @RequestParam(name = "minSiblingBufferMinutes", defaultValue = "0") int minSiblingBufferMinutes,
            @RequestParam(name = "reminderHoursBefore", defaultValue = "24") int reminderHoursBefore,
            @RequestParam(name = "allowVirtual", defaultValue = "false") boolean allowVirtual,
            @RequestParam(name = "status", defaultValue = "draft") String status,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        ConferenceWebSupport.noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = ConferenceWebSupport.requireActor(request);
        requireModuleEnabled(ds);

        List<Long> accessibleIds = ConferenceWebSupport.accessibleSchoolIds(ds, actor);
        long resolvedSchoolId = ConferenceWebSupport.resolveSchoolId(accessibleIds, schoolId);
        ConferenceAccess access = ConferenceWebSupport.accessForSchool(ds, actor, resolvedSchoolId);
        if (!access.canManage()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to create conference events for this building.");
        }
        redirect.addAttribute("schoolId", resolvedSchoolId);

        try {
            String cleanTitle = ConferenceWebSupport.trimToNull(title, 200);
            if (cleanTitle == null) {
                throw new IllegalArgumentException("Event title is required.");
            }
            String cleanDescription = ConferenceWebSupport.trimToNull(description, 2000);
            LocalDate startsOn = ConferenceWebSupport.parseRequiredDate(startsOnRaw, "Start date");
            LocalDate endsOn = ConferenceWebSupport.parseRequiredDate(endsOnRaw, "End date");
            if (endsOn.isBefore(startsOn)) {
                throw new IllegalArgumentException("End date must be on or after the start date.");
            }
            Instant bookingOpensAt = ConferenceWebSupport.parseOptionalDateTime(
                    bookingOpensAtRaw, "Booking opens date and time");
            Instant bookingClosesAt = ConferenceWebSupport.parseOptionalDateTime(
                    bookingClosesAtRaw, "Booking closes date and time");
            if (bookingOpensAt != null && bookingClosesAt != null && !bookingClosesAt.isAfter(bookingOpensAt)) {
                throw new IllegalArgumentException("Booking close time must be after the open time.");
            }
            if (defaultSlotMinutes < 5 || defaultSlotMinutes > 120) {
                throw new IllegalArgumentException("Default slot length must be between 5 and 120 minutes.");
            }
            if (minSiblingBufferMinutes < 0 || minSiblingBufferMinutes > 120) {
                throw new IllegalArgumentException("Sibling buffer must be between 0 and 120 minutes.");
            }
            if (reminderHoursBefore < 0 || reminderHoursBefore > 168) {
                throw new IllegalArgumentException("Reminder lead time must be between 0 and 168 hours.");
            }
            String cleanStatus = "open".equals(status) ? "open" : "draft";
            long resolvedYearId = resolveSchoolYearId(ds, schoolYearId);
            Long resolvedTermId = (termId != null && termId > 0) ? termId : null;

            long eventId = insertConferenceEvent(
                    ds, actor, resolvedSchoolId, resolvedYearId, resolvedTermId,
                    cleanTitle, cleanDescription, startsOn, endsOn,
                    bookingOpensAt, bookingClosesAt, defaultSlotMinutes,
                    minSiblingBufferMinutes, allowVirtual, reminderHoursBefore, cleanStatus);

            redirect.addAttribute("notice", "We created \"" + cleanTitle + "\". Add teacher slots below.");
            return "redirect:/conferences/events/" + eventId;
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
            return "redirect:/conferences";
        }
    }

    @PostMapping("/conferences/events/{id}/status")
    @AuditsStudentAccess(action = "updated_conference_event_status")
    public String updateEventStatus(
            @PathVariable("id") long eventId,
            @RequestParam("status") String status,
            @RequestParam(name = "returnTo", defaultValue = "index") String returnTo,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        ConferenceWebSupport.noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = ConferenceWebSupport.requireActor(request);
        requireModuleEnabled(ds);

        EventSummaryRow event = loadEventById(ds, eventId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Conference event not found."));
        ConferenceAccess access = ConferenceWebSupport.accessForSchool(ds, actor, event.schoolId());
        if (!access.canManage()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to update conference event status.");
        }

        if (status == null || !ConferenceWebSupport.EVENT_STATUSES.contains(status)) {
            redirect.addAttribute("error", "Choose a valid conference status.");
        } else {
            runAsActor(ds, actor, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.conference_events
                        SET status = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setString(1, status);
                    ps.setLong(2, eventId);
                    ps.executeUpdate();
                }
            });
            redirect.addAttribute(
                    "notice",
                    "Updated \"" + event.title() + "\" to " + ConferenceWebSupport.eventStatusLabel(status) + ".");
        }

        if ("detail".equals(returnTo)) {
            return "redirect:/conferences/events/" + eventId;
        }
        redirect.addAttribute("schoolId", event.schoolId());
        return "redirect:/conferences";
    }

    // ---- Event Detail: Slot Builder, Live Roster & Teacher Check-In Desk -----------------------------------

    @GetMapping("/conferences/events/{id}")
    @AuditsStudentAccess(action = "viewed_conference_event")
    public String eventDetail(
            @PathVariable("id") long eventId,
            @RequestParam(name = "teacherUserId", required = false) Long teacherUserId,
            @RequestParam(name = "date", required = false) String dateRaw,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        ConferenceWebSupport.noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = ConferenceWebSupport.requireActor(request);
        requireModuleEnabled(ds);

        EventSummaryRow event = loadEventById(ds, eventId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Conference event not found."));
        ConferenceAccess access = ConferenceWebSupport.accessForSchool(ds, actor, event.schoolId());
        if (!access.canOpenEvents()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to view this conference event.");
        }

        List<Long> accessibleIds = ConferenceWebSupport.accessibleSchoolIds(ds, actor);
        List<SchoolOption> visibleSchools = ConferenceWebSupport.loadVisibleSchools(ds, accessibleIds);
        List<TeacherOption> teachers = ConferenceWebSupport.loadTeachersForSchool(ds, event.schoolId());

        LocalDate filterDate = null;
        if (dateRaw != null && !dateRaw.isBlank()) {
            try {
                filterDate = ConferenceWebSupport.parseOptionalDate(dateRaw, "Date filter");
            } catch (IllegalArgumentException e) {
                error = e.getMessage();
            }
        }
        Long effectiveTeacherFilter = (teacherUserId != null && teacherUserId > 0) ? teacherUserId : null;
        List<SlotRosterRow> slots = loadSlotRoster(ds, eventId, effectiveTeacherFilter, filterDate);

        long bookedCount = slots.stream().filter(SlotRosterRow::isBooked).count();
        long openCount = slots.stream()
                .filter(s -> !s.isBooked() && "open".equals(s.slotStatus()))
                .count();
        long blockedCount = slots.stream()
                .filter(s -> !s.isBooked() && "blocked".equals(s.slotStatus()))
                .count();
        long checkedInCount = slots.stream()
                .filter(s -> s.isBooked()
                        && ("checked_in".equals(s.checkinStatus()) || "completed".equals(s.checkinStatus())))
                .count();
        long interpreterCount = slots.stream()
                .filter(s -> s.isBooked() && s.interpreterNeeded())
                .count();

        String defaultRoom = teachers.stream()
                .filter(t -> t.userId() == actor)
                .map(TeacherOption::defaultRoom)
                .findFirst()
                .orElse("");

        populateShellAttributes(model, tenant, visibleSchools, event.schoolId(), access, request);
        model.addAttribute("actorUserId", actor);
        model.addAttribute("event", event);
        model.addAttribute("teachers", teachers);
        model.addAttribute("slots", slots);
        model.addAttribute("filterTeacherUserId", effectiveTeacherFilter);
        model.addAttribute("filterDate", filterDate != null ? filterDate.toString() : "");
        model.addAttribute("defaultRoom", defaultRoom);
        model.addAttribute("bookedCount", bookedCount);
        model.addAttribute("openCount", openCount);
        model.addAttribute("blockedCount", blockedCount);
        model.addAttribute("checkedInCount", checkedInCount);
        model.addAttribute("interpreterCount", interpreterCount);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "conferences/event_detail";
    }

    @PostMapping("/conferences/events/{id}/slots/generate")
    @AuditsStudentAccess(action = "generated_conference_slots")
    public String generateSlots(
            @PathVariable("id") long eventId,
            @RequestParam(name = "teacherUserId", required = false) Long teacherUserId,
            @RequestParam("slotDate") String slotDateRaw,
            @RequestParam("startTime") String startTimeRaw,
            @RequestParam("endTime") String endTimeRaw,
            @RequestParam(name = "slotMinutes", required = false) Integer slotMinutes,
            @RequestParam(name = "breakStartTime", required = false) String breakStartRaw,
            @RequestParam(name = "breakEndTime", required = false) String breakEndRaw,
            @RequestParam(name = "locationLabel", required = false) String locationLabel,
            @RequestParam(name = "meetingMode", defaultValue = "in_person") String meetingMode,
            @RequestParam(name = "virtualMeetingUrl", required = false) String virtualMeetingUrl,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        ConferenceWebSupport.noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = ConferenceWebSupport.requireActor(request);
        requireModuleEnabled(ds);

        EventSummaryRow event = loadEventById(ds, eventId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Conference event not found."));
        ConferenceAccess access = ConferenceWebSupport.accessForSchool(ds, actor, event.schoolId());
        if (!access.canOpenEvents()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to generate conference slots.");
        }

        long targetTeacherId = (teacherUserId != null && teacherUserId > 0) ? teacherUserId : actor;
        if (!access.canManage() && targetTeacherId != actor) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Teachers can only generate conference slots for their own schedule.");
        }

        try {
            LocalDate slotDate = ConferenceWebSupport.parseRequiredDate(slotDateRaw, "Conference date");
            if (slotDate.isBefore(event.startsOn()) || slotDate.isAfter(event.endsOn())) {
                throw new IllegalArgumentException(
                        "Conference date must fall between "
                                + ConferenceWebSupport.formatDate(event.startsOn())
                                + " and "
                                + ConferenceWebSupport.formatDate(event.endsOn())
                                + ".");
            }
            LocalTime startTime = ConferenceWebSupport.parseRequiredTime(startTimeRaw, "Start time");
            LocalTime endTime = ConferenceWebSupport.parseRequiredTime(endTimeRaw, "End time");
            if (!endTime.isAfter(startTime)) {
                throw new IllegalArgumentException("End time must be after start time.");
            }
            int duration = (slotMinutes != null && slotMinutes > 0) ? slotMinutes : event.defaultSlotMinutes();
            if (duration < 5 || duration > 120) {
                throw new IllegalArgumentException("Slot duration must be between 5 and 120 minutes.");
            }

            LocalTime breakStart = ConferenceWebSupport.parseOptionalTime(breakStartRaw, "Break start time");
            LocalTime breakEnd = ConferenceWebSupport.parseOptionalTime(breakEndRaw, "Break end time");
            if ((breakStart == null) != (breakEnd == null)) {
                throw new IllegalArgumentException(
                        "Enter both a break start time and break end time, or leave both blank.");
            }
            if (breakStart != null && !breakEnd.isAfter(breakStart)) {
                throw new IllegalArgumentException("Break end time must be after break start time.");
            }

            String mode = ConferenceWebSupport.MEETING_MODES.contains(meetingMode) ? meetingMode : "in_person";
            if (!event.allowVirtual() && !"in_person".equals(mode)) {
                throw new IllegalArgumentException("Virtual meetings are disabled for this conference event.");
            }
            String cleanUrl = ConferenceWebSupport.normalizeOptionalVirtualUrl(virtualMeetingUrl);
            if ("virtual".equals(mode) && cleanUrl == null) {
                throw new IllegalArgumentException("Enter a secure https:// meeting link for virtual-only slots.");
            }
            if ("in_person".equals(mode)) {
                cleanUrl = null;
            }
            String cleanLocation = ConferenceWebSupport.trimToNull(locationLabel, 120);

            ZoneId zone = SchedulingClock.districtZone();
            record PendingSlot(Instant startsAt, Instant endsAt) {}
            List<PendingSlot> pending = new ArrayList<>();
            LocalTime cursor = startTime;
            while (!cursor.plusMinutes(duration).isAfter(endTime)) {
                LocalTime next = cursor.plusMinutes(duration);
                boolean overlapsBreak = breakStart != null
                        && cursor.isBefore(breakEnd)
                        && next.isAfter(breakStart);
                if (!overlapsBreak) {
                    Instant sUtc = slotDate.atTime(cursor).atZone(zone).toInstant();
                    Instant eUtc = slotDate.atTime(next).atZone(zone).toInstant();
                    pending.add(new PendingSlot(sUtc, eUtc));
                    if (pending.size() > MAX_GENERATED_SLOTS) {
                        throw new IllegalArgumentException(
                                "Too many slots in one batch (maximum " + MAX_GENERATED_SLOTS + ").");
                    }
                }
                cursor = next;
            }

            if (pending.isEmpty()) {
                throw new IllegalArgumentException(
                        "No slots fit inside the selected hours after excluding the break.");
            }

            int[] counts = new int[2]; // [inserted, skipped]
            final String finalLocation = cleanLocation;
            final String finalMode = mode;
            final String finalUrl = cleanUrl;
            runAsActor(ds, actor, conn -> {
                String sql = """
                        INSERT INTO dbo.conference_teacher_slots (
                            event_id, school_id, teacher_user_id, slot_date, starts_at, ends_at,
                            location_label, meeting_mode, virtual_meeting_url, status
                        )
                        SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, N'open'
                        WHERE NOT EXISTS (
                            SELECT 1
                            FROM dbo.conference_teacher_slots
                            WHERE event_id = ? AND teacher_user_id = ? AND starts_at = ?
                        )
                        """;
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    for (PendingSlot slot : pending) {
                        ps.setLong(1, eventId);
                        ps.setLong(2, event.schoolId());
                        ps.setLong(3, targetTeacherId);
                        ps.setDate(4, Date.valueOf(slotDate));
                        ps.setTimestamp(5, ConferenceWebSupport.toUtcTimestamp(slot.startsAt()));
                        ps.setTimestamp(6, ConferenceWebSupport.toUtcTimestamp(slot.endsAt()));
                        if (finalLocation == null) {
                            ps.setNull(7, Types.NVARCHAR);
                        } else {
                            ps.setString(7, finalLocation);
                        }
                        ps.setString(8, finalMode);
                        if (finalUrl == null) {
                            ps.setNull(9, Types.NVARCHAR);
                        } else {
                            ps.setString(9, finalUrl);
                        }
                        ps.setLong(10, eventId);
                        ps.setLong(11, targetTeacherId);
                        ps.setTimestamp(12, ConferenceWebSupport.toUtcTimestamp(slot.startsAt()));
                        int rows = ps.executeUpdate();
                        if (rows > 0) {
                            counts[0]++;
                        } else {
                            counts[1]++;
                        }
                    }
                }
            });

            String msg = counts[1] > 0
                    ? "We added " + counts[0] + " slots (" + counts[1] + " already existed and were kept)."
                    : "We added " + counts[0] + " conference slots.";
            redirect.addAttribute("notice", msg);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/conferences/events/" + eventId;
    }

    @PostMapping("/conferences/slots/{id}/block")
    @AuditsStudentAccess(action = "toggled_conference_slot_block")
    public String toggleSlotBlock(
            @PathVariable("id") long slotId,
            @RequestParam(name = "blocked", defaultValue = "true") boolean blocked,
            @RequestParam(name = "teacherUserId", required = false) Long filterTeacherUserId,
            @RequestParam(name = "date", required = false) String filterDate,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        ConferenceWebSupport.noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = ConferenceWebSupport.requireActor(request);
        requireModuleEnabled(ds);

        record SlotMeta(long id, long eventId, long schoolId, long teacherUserId, boolean hasConfirmedBooking) {}
        SlotMeta slot = JdbcClient.create(ds)
                .sql("""
                        SELECT s.id, s.event_id, s.school_id, s.teacher_user_id,
                               CASE WHEN EXISTS (
                                   SELECT 1 FROM dbo.conference_bookings AS b
                                   WHERE b.slot_id = s.id AND b.status = N'confirmed'
                               ) THEN 1 ELSE 0 END AS has_booking
                        FROM dbo.conference_teacher_slots AS s
                        WHERE s.id = ?
                        """)
                .param(slotId)
                .query((rs, n) -> new SlotMeta(
                        rs.getLong("id"),
                        rs.getLong("event_id"),
                        rs.getLong("school_id"),
                        rs.getLong("teacher_user_id"),
                        rs.getInt("has_booking") == 1))
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Conference slot not found."));

        ConferenceAccess access = ConferenceWebSupport.accessForSchool(ds, actor, slot.schoolId());
        if (!access.canManage() && !(access.canView() && slot.teacherUserId() == actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to update this conference slot.");
        }

        if (filterTeacherUserId != null && filterTeacherUserId > 0) {
            redirect.addAttribute("teacherUserId", filterTeacherUserId);
        }
        if (filterDate != null && !filterDate.isBlank()) {
            redirect.addAttribute("date", filterDate);
        }

        if (blocked && slot.hasConfirmedBooking()) {
            redirect.addAttribute("error", "This slot already has a confirmed family booking and cannot be blocked.");
            return "redirect:/conferences/events/" + slot.eventId();
        }

        String nextStatus = blocked ? "blocked" : "open";
        runAsActor(ds, actor, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.conference_teacher_slots
                    SET status = ?, updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setString(1, nextStatus);
                ps.setLong(2, slotId);
                ps.executeUpdate();
            }
        });
        redirect.addAttribute("notice", blocked ? "Slot blocked from family booking." : "Slot reopened for families.");
        return "redirect:/conferences/events/" + slot.eventId();
    }

    @PostMapping("/conferences/bookings/{id}/checkin")
    @AuditsStudentAccess(action = "updated_conference_checkin")
    public String updateCheckin(
            @PathVariable("id") long bookingId,
            @RequestParam("checkinStatus") String checkinStatus,
            @RequestParam(name = "teacherUserId", required = false) Long filterTeacherUserId,
            @RequestParam(name = "date", required = false) String filterDate,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        ConferenceWebSupport.noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = ConferenceWebSupport.requireActor(request);
        requireModuleEnabled(ds);

        record BookingMeta(long id, long eventId, long schoolId, long teacherUserId, String status) {}
        BookingMeta booking = JdbcClient.create(ds)
                .sql("""
                        SELECT b.id, b.event_id, s.school_id, s.teacher_user_id, b.status
                        FROM dbo.conference_bookings AS b
                        JOIN dbo.conference_teacher_slots AS s ON s.id = b.slot_id
                        WHERE b.id = ?
                        """)
                .param(bookingId)
                .query((rs, n) -> new BookingMeta(
                        rs.getLong("id"),
                        rs.getLong("event_id"),
                        rs.getLong("school_id"),
                        rs.getLong("teacher_user_id"),
                        rs.getString("status")))
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Conference booking not found."));

        ConferenceAccess access = ConferenceWebSupport.accessForSchool(ds, actor, booking.schoolId());
        if (!access.canManage() && !(access.canView() && booking.teacherUserId() == actor)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to update attendance check-in for this booking.");
        }

        if (filterTeacherUserId != null && filterTeacherUserId > 0) {
            redirect.addAttribute("teacherUserId", filterTeacherUserId);
        }
        if (filterDate != null && !filterDate.isBlank()) {
            redirect.addAttribute("date", filterDate);
        }

        if (!"confirmed".equals(booking.status())) {
            redirect.addAttribute("error", "Only confirmed bookings can be checked in.");
            return "redirect:/conferences/events/" + booking.eventId();
        }
        if (checkinStatus == null || !ConferenceWebSupport.CHECKIN_STATUSES.contains(checkinStatus)) {
            redirect.addAttribute("error", "Choose a valid attendance check-in status.");
            return "redirect:/conferences/events/" + booking.eventId();
        }

        runAsActor(ds, actor, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.conference_bookings
                    SET checkin_status = ?,
                        checked_in_at = CASE
                            WHEN ? IN (N'checked_in', N'completed') THEN COALESCE(checked_in_at, SYSUTCDATETIME())
                            ELSE NULL
                        END,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setString(1, checkinStatus);
                ps.setString(2, checkinStatus);
                ps.setLong(3, bookingId);
                ps.executeUpdate();
            }
        });
        redirect.addAttribute(
                "notice",
                "Check-in updated to " + ConferenceWebSupport.checkinStatusLabel(checkinStatus) + ".");
        return "redirect:/conferences/events/" + booking.eventId();
    }

    // ---- EL Interpreter Assignment Queue -------------------------------------------------------------------

    @GetMapping("/conferences/interpreters")
    @AuditsStudentAccess(action = "viewed_conference_interpreter_queue")
    public String interpreterQueue(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "eventId", required = false) Long eventId,
            @RequestParam(name = "status", required = false) String statusFilter,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        ConferenceWebSupport.noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = ConferenceWebSupport.requireActor(request);
        requireModuleEnabled(ds);

        List<Long> accessibleIds = ConferenceWebSupport.accessibleSchoolIds(ds, actor);
        long resolvedSchoolId = ConferenceWebSupport.resolveSchoolId(accessibleIds, schoolId);
        ConferenceAccess access = ConferenceWebSupport.accessForSchool(ds, actor, resolvedSchoolId);
        if (!access.canOpenInterpreterQueue()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to manage the conference interpreter queue.");
        }

        List<SchoolOption> visibleSchools = ConferenceWebSupport.loadVisibleSchools(ds, accessibleIds);
        List<EventSummaryRow> schoolEvents = loadEventsForSchool(ds, resolvedSchoolId);
        Long effectiveEventId = (eventId != null && eventId > 0) ? eventId : null;
        String cleanStatus = (statusFilter != null && ConferenceWebSupport.INTERPRETER_STATUSES.contains(statusFilter))
                ? statusFilter
                : "";

        List<InterpreterQueueRow> allRows = loadInterpreterQueue(ds, resolvedSchoolId, effectiveEventId, null);
        List<InterpreterQueueRow> rows = cleanStatus.isEmpty()
                ? allRows
                : allRows.stream().filter(r -> cleanStatus.equals(r.interpreterStatus())).toList();

        long requestedCount = allRows.stream().filter(r -> "requested".equals(r.interpreterStatus())).count();
        long assignedCount = allRows.stream().filter(r -> "assigned".equals(r.interpreterStatus())).count();
        long confirmedCount = allRows.stream().filter(r -> "confirmed".equals(r.interpreterStatus())).count();

        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("events", schoolEvents);
        model.addAttribute("selectedEventId", effectiveEventId);
        model.addAttribute("statusFilter", cleanStatus);
        model.addAttribute("queueRows", rows);
        model.addAttribute("totalCount", allRows.size());
        model.addAttribute("requestedCount", requestedCount);
        model.addAttribute("assignedCount", assignedCount);
        model.addAttribute("confirmedCount", confirmedCount);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "conferences/interpreters";
    }

    @PostMapping("/conferences/interpreters/{bookingId}/assign")
    @AuditsStudentAccess(action = "assigned_conference_interpreter")
    public String assignInterpreter(
            @PathVariable("bookingId") long bookingId,
            @RequestParam(name = "interpreterAssignedTo", required = false) String interpreterAssignedTo,
            @RequestParam(name = "interpreterStatus", defaultValue = "assigned") String interpreterStatus,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "eventId", required = false) Long eventId,
            @RequestParam(name = "status", required = false) String statusFilter,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        ConferenceWebSupport.noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = ConferenceWebSupport.requireActor(request);
        requireModuleEnabled(ds);

        record BookingScope(long id, long schoolId, String status) {}
        BookingScope booking = JdbcClient.create(ds)
                .sql("""
                        SELECT b.id, s.school_id, b.status
                        FROM dbo.conference_bookings AS b
                        JOIN dbo.conference_teacher_slots AS s ON s.id = b.slot_id
                        WHERE b.id = ?
                        """)
                .param(bookingId)
                .query((rs, n) -> new BookingScope(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("status")))
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Conference booking not found."));

        ConferenceAccess access = ConferenceWebSupport.accessForSchool(ds, actor, booking.schoolId());
        if (!access.canOpenInterpreterQueue()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to assign interpreters for this building.");
        }

        redirect.addAttribute("schoolId", schoolId != null && schoolId > 0 ? schoolId : booking.schoolId());
        if (eventId != null && eventId > 0) {
            redirect.addAttribute("eventId", eventId);
        }
        if (statusFilter != null && !statusFilter.isBlank()) {
            redirect.addAttribute("status", statusFilter);
        }

        if (!"confirmed".equals(booking.status())) {
            redirect.addAttribute("error", "Cancelled bookings cannot be assigned an interpreter.");
            return "redirect:/conferences/interpreters";
        }
        if (interpreterStatus == null || !ConferenceWebSupport.INTERPRETER_STATUSES.contains(interpreterStatus)) {
            redirect.addAttribute("error", "Choose a valid interpreter status.");
            return "redirect:/conferences/interpreters";
        }

        String cleanAssignee = ConferenceWebSupport.trimToNull(interpreterAssignedTo, 160);
        if (("assigned".equals(interpreterStatus) || "confirmed".equals(interpreterStatus)) && cleanAssignee == null) {
            redirect.addAttribute("error", "Enter an interpreter name before marking a request assigned or confirmed.");
            return "redirect:/conferences/interpreters";
        }

        runAsActor(ds, actor, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.conference_bookings
                    SET interpreter_needed = 1,
                        interpreter_assigned_to = ?,
                        interpreter_status = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                if (cleanAssignee == null) {
                    ps.setNull(1, Types.NVARCHAR);
                } else {
                    ps.setString(1, cleanAssignee);
                }
                ps.setString(2, interpreterStatus);
                ps.setLong(3, bookingId);
                ps.executeUpdate();
            }
        });

        String msg = cleanAssignee != null
                ? "Saved " + cleanAssignee + " (" + ConferenceWebSupport.interpreterStatusLabel(interpreterStatus) + ")."
                : "Updated interpreter request to " + ConferenceWebSupport.interpreterStatusLabel(interpreterStatus) + ".";
        redirect.addAttribute("notice", msg);
        return "redirect:/conferences/interpreters";
    }

    // ---- Database Queries & Write Helpers ------------------------------------------------------------------

    private static void requireModuleEnabled(DataSource ds) {
        if (!ConferenceWebSupport.isModuleEnabled(ds)) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND, "Parent-Teacher Conferences is not enabled for this district.");
        }
    }

    private void populateShellAttributes(
            Model model,
            TenantDescriptor tenant,
            List<SchoolOption> visibleSchools,
            long resolvedSchoolId,
            ConferenceAccess access,
            HttpServletRequest request) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", ConferenceWebSupport.schoolNameFor(visibleSchools, resolvedSchoolId));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", ConferenceWebSupport.requestPath(request));
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("selectedSchoolId", resolvedSchoolId);
        model.addAttribute("access", access);
    }

    private static long resolveSchoolYearId(DataSource ds, Long requestedId) {
        if (requestedId != null && requestedId > 0) {
            return requestedId;
        }
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC")
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException(
                        "No school year is configured yet. Create a school year before adding conference events."));
    }

    private static long insertConferenceEvent(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long schoolYearId,
            Long termId,
            String title,
            String description,
            LocalDate startsOn,
            LocalDate endsOn,
            Instant bookingOpensAt,
            Instant bookingClosesAt,
            int defaultSlotMinutes,
            int minSiblingBufferMinutes,
            boolean allowVirtual,
            int reminderHoursBefore,
            String status) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                String sql = """
                        INSERT INTO dbo.conference_events (
                            school_id, school_year_id, term_id, title, description,
                            starts_on, ends_on, booking_opens_at, booking_closes_at,
                            default_slot_minutes, min_sibling_buffer_minutes,
                            allow_virtual, reminder_hours_before, status, created_by_user_id
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """;
                try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, schoolId);
                    ps.setLong(2, schoolYearId);
                    if (termId == null) {
                        ps.setNull(3, Types.BIGINT);
                    } else {
                        ps.setLong(3, termId);
                    }
                    ps.setString(4, title);
                    if (description == null) {
                        ps.setNull(5, Types.NVARCHAR);
                    } else {
                        ps.setString(5, description);
                    }
                    ps.setDate(6, Date.valueOf(startsOn));
                    ps.setDate(7, Date.valueOf(endsOn));
                    if (bookingOpensAt == null) {
                        ps.setNull(8, Types.TIMESTAMP);
                    } else {
                        ps.setTimestamp(8, ConferenceWebSupport.toUtcTimestamp(bookingOpensAt));
                    }
                    if (bookingClosesAt == null) {
                        ps.setNull(9, Types.TIMESTAMP);
                    } else {
                        ps.setTimestamp(9, ConferenceWebSupport.toUtcTimestamp(bookingClosesAt));
                    }
                    ps.setInt(10, defaultSlotMinutes);
                    ps.setInt(11, minSiblingBufferMinutes);
                    ps.setBoolean(12, allowVirtual);
                    ps.setInt(13, reminderHoursBefore);
                    ps.setString(14, status);
                    ps.setLong(15, actorUserId);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (keys.next()) {
                            return keys.getLong(1);
                        }
                        throw new SQLException("No generated key returned for conference event.");
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create conference event.", e);
        }
    }

    private static void runAsActor(DataSource ds, long actorUserId, ActorContextConnection.ConnectionWork work) {
        try {
            new ActorContextConnection(ds).runAs(actorUserId, work);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save conference update.", e);
        }
    }

    private static List<EventSummaryRow> loadEventsForSchool(DataSource ds, long schoolId) {
        return JdbcClient.create(ds)
                .sql(EVENT_SUMMARY_SELECT + " WHERE e.school_id = ? ORDER BY e.starts_on DESC, e.id DESC")
                .param(schoolId)
                .query(StaffConferenceController::mapEventSummaryRow)
                .list();
    }

    private static Optional<EventSummaryRow> loadEventById(DataSource ds, long eventId) {
        return JdbcClient.create(ds)
                .sql(EVENT_SUMMARY_SELECT + " WHERE e.id = ?")
                .param(eventId)
                .query(StaffConferenceController::mapEventSummaryRow)
                .optional();
    }

    private static final String EVENT_SUMMARY_SELECT = """
            SELECT e.id,
                   e.school_id,
                   e.school_year_id,
                   COALESCE(sy.name, N'') AS school_year_name,
                   e.term_id,
                   COALESCE(t.name, N'') AS term_name,
                   e.title,
                   e.description,
                   e.starts_on,
                   e.ends_on,
                   e.booking_opens_at,
                   e.booking_closes_at,
                   e.default_slot_minutes,
                   e.min_sibling_buffer_minutes,
                   e.allow_virtual,
                   e.reminder_hours_before,
                   e.status,
                   (SELECT COUNT(*) FROM dbo.conference_teacher_slots AS s
                    WHERE s.event_id = e.id AND s.status <> N'cancelled') AS total_slots,
                   (SELECT COUNT(*) FROM dbo.conference_teacher_slots AS s
                    WHERE s.event_id = e.id AND s.status = N'open'
                      AND NOT EXISTS (
                          SELECT 1 FROM dbo.conference_bookings AS b
                          WHERE b.slot_id = s.id AND b.status = N'confirmed'
                      )) AS open_slots,
                   (SELECT COUNT(*) FROM dbo.conference_bookings AS b
                    WHERE b.event_id = e.id AND b.status = N'confirmed') AS booked_slots,
                   (SELECT COUNT(*) FROM dbo.conference_teacher_slots AS s
                    WHERE s.event_id = e.id AND s.status = N'blocked') AS blocked_slots,
                   (SELECT COUNT(*) FROM dbo.conference_bookings AS b
                    WHERE b.event_id = e.id AND b.status = N'confirmed'
                      AND b.interpreter_needed = 1) AS interpreter_requests
            FROM dbo.conference_events AS e
            LEFT JOIN dbo.school_years AS sy ON sy.id = e.school_year_id
            LEFT JOIN dbo.terms AS t ON t.id = e.term_id
            """;

    private static EventSummaryRow mapEventSummaryRow(ResultSet rs, int rowNum) throws SQLException {
        long termRaw = rs.getLong("term_id");
        Long termId = rs.wasNull() ? null : termRaw;
        Date startsOn = rs.getDate("starts_on");
        Date endsOn = rs.getDate("ends_on");
        return new EventSummaryRow(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getLong("school_year_id"),
                rs.getString("school_year_name"),
                termId,
                rs.getString("term_name"),
                rs.getString("title"),
                rs.getString("description"),
                startsOn == null ? null : startsOn.toLocalDate(),
                endsOn == null ? null : endsOn.toLocalDate(),
                ConferenceWebSupport.toUtcInstant(rs.getTimestamp("booking_opens_at")),
                ConferenceWebSupport.toUtcInstant(rs.getTimestamp("booking_closes_at")),
                rs.getInt("default_slot_minutes"),
                rs.getInt("min_sibling_buffer_minutes"),
                rs.getBoolean("allow_virtual"),
                rs.getInt("reminder_hours_before"),
                rs.getString("status"),
                rs.getInt("total_slots"),
                rs.getInt("open_slots"),
                rs.getInt("booked_slots"),
                rs.getInt("blocked_slots"),
                rs.getInt("interpreter_requests"));
    }

    private static List<SlotRosterRow> loadSlotRoster(
            DataSource ds, long eventId, Long teacherUserId, LocalDate filterDate) {
        StringBuilder sql = new StringBuilder("""
                SELECT s.id AS slot_id,
                       s.event_id,
                       s.school_id,
                       s.teacher_user_id,
                       COALESCE(tu.display_name, N'Staff member') AS teacher_name,
                       s.slot_date,
                       s.starts_at,
                       s.ends_at,
                       s.location_label,
                       s.meeting_mode,
                       s.virtual_meeting_url,
                       s.status AS slot_status,
                       b.id AS booking_id,
                       b.student_id,
                       CASE WHEN st.id IS NOT NULL THEN st.last_name + N', ' + st.first_name ELSE NULL END AS student_name,
                       st.sis_id AS student_sis_id,
                       st.grade_level AS student_grade,
                       b.guardian_id,
                       CASE WHEN g.id IS NOT NULL
                            THEN LTRIM(RTRIM(COALESCE(g.first_name, N'') + N' ' + COALESCE(g.last_name, N'')))
                            ELSE NULL END AS guardian_name,
                       b.meeting_mode AS booking_mode,
                       b.virtual_meeting_url AS booking_virtual_url,
                       COALESCE(b.interpreter_needed, 0) AS interpreter_needed,
                       b.interpreter_language,
                       b.interpreter_status,
                       b.interpreter_assigned_to,
                       b.checkin_status,
                       b.checked_in_at,
                       b.guardian_notes
                FROM dbo.conference_teacher_slots AS s
                LEFT JOIN dbo.users AS tu ON tu.id = s.teacher_user_id
                LEFT JOIN dbo.conference_bookings AS b
                  ON b.slot_id = s.id AND b.status = N'confirmed'
                LEFT JOIN dbo.students AS st ON st.id = b.student_id
                LEFT JOIN dbo.guardians AS g ON g.id = b.guardian_id
                WHERE s.event_id = ?
                  AND s.status <> N'cancelled'
                """);
        List<Object> params = new ArrayList<>();
        params.add(eventId);
        if (teacherUserId != null) {
            sql.append(" AND s.teacher_user_id = ?");
            params.add(teacherUserId);
        }
        if (filterDate != null) {
            sql.append(" AND s.slot_date = ?");
            params.add(Date.valueOf(filterDate));
        }
        sql.append(" ORDER BY s.starts_at ASC, tu.display_name ASC, s.id ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    long bIdRaw = rs.getLong("booking_id");
                    Long bookingId = rs.wasNull() ? null : bIdRaw;
                    long stIdRaw = rs.getLong("student_id");
                    Long studentId = rs.wasNull() ? null : stIdRaw;
                    long gIdRaw = rs.getLong("guardian_id");
                    Long guardianId = rs.wasNull() ? null : gIdRaw;
                    Date slotDate = rs.getDate("slot_date");
                    return new SlotRosterRow(
                            rs.getLong("slot_id"),
                            rs.getLong("event_id"),
                            rs.getLong("school_id"),
                            rs.getLong("teacher_user_id"),
                            rs.getString("teacher_name"),
                            slotDate == null ? null : slotDate.toLocalDate(),
                            ConferenceWebSupport.toUtcInstant(rs.getTimestamp("starts_at")),
                            ConferenceWebSupport.toUtcInstant(rs.getTimestamp("ends_at")),
                            rs.getString("location_label"),
                            rs.getString("meeting_mode"),
                            rs.getString("virtual_meeting_url"),
                            rs.getString("slot_status"),
                            bookingId,
                            studentId,
                            rs.getString("student_name"),
                            rs.getString("student_sis_id"),
                            rs.getString("student_grade"),
                            guardianId,
                            rs.getString("guardian_name"),
                            rs.getString("booking_mode"),
                            rs.getString("booking_virtual_url"),
                            rs.getBoolean("interpreter_needed"),
                            rs.getString("interpreter_language"),
                            rs.getString("interpreter_status"),
                            rs.getString("interpreter_assigned_to"),
                            rs.getString("checkin_status"),
                            ConferenceWebSupport.toUtcInstant(rs.getTimestamp("checked_in_at")),
                            rs.getString("guardian_notes"));
                })
                .list();
    }

    private static List<InterpreterQueueRow> loadInterpreterQueue(
            DataSource ds, long schoolId, Long eventId, String statusFilter) {
        StringBuilder sql = new StringBuilder("""
                SELECT b.id AS booking_id,
                       b.event_id,
                       e.title AS event_title,
                       s.id AS slot_id,
                       s.slot_date,
                       s.starts_at,
                       s.ends_at,
                       s.school_id,
                       s.teacher_user_id,
                       COALESCE(tu.display_name, N'Staff member') AS teacher_name,
                       s.location_label,
                       b.meeting_mode,
                       COALESCE(b.virtual_meeting_url, s.virtual_meeting_url) AS virtual_meeting_url,
                       b.student_id,
                       st.last_name + N', ' + st.first_name AS student_name,
                       st.sis_id AS student_sis_id,
                       b.guardian_id,
                       LTRIM(RTRIM(COALESCE(g.first_name, N'') + N' ' + COALESCE(g.last_name, N''))) AS guardian_name,
                       COALESCE(NULLIF(LTRIM(RTRIM(b.interpreter_language)), N''), g.preferred_language, N'Unspecified') AS interpreter_language,
                       b.interpreter_status,
                       b.interpreter_assigned_to,
                       b.checkin_status,
                       b.guardian_notes
                FROM dbo.conference_bookings AS b
                JOIN dbo.conference_teacher_slots AS s ON s.id = b.slot_id
                JOIN dbo.conference_events AS e ON e.id = b.event_id
                JOIN dbo.students AS st ON st.id = b.student_id
                JOIN dbo.guardians AS g ON g.id = b.guardian_id
                LEFT JOIN dbo.users AS tu ON tu.id = s.teacher_user_id
                WHERE s.school_id = ?
                  AND b.status = N'confirmed'
                  AND (b.interpreter_needed = 1 OR b.interpreter_status <> N'not_needed')
                """);
        List<Object> params = new ArrayList<>();
        params.add(schoolId);
        if (eventId != null) {
            sql.append(" AND b.event_id = ?");
            params.add(eventId);
        }
        if (statusFilter != null && !statusFilter.isBlank()) {
            sql.append(" AND b.interpreter_status = ?");
            params.add(statusFilter);
        }
        sql.append(" ORDER BY s.starts_at ASC, b.id ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    Date slotDate = rs.getDate("slot_date");
                    return new InterpreterQueueRow(
                            rs.getLong("booking_id"),
                            rs.getLong("event_id"),
                            rs.getString("event_title"),
                            rs.getLong("slot_id"),
                            slotDate == null ? null : slotDate.toLocalDate(),
                            ConferenceWebSupport.toUtcInstant(rs.getTimestamp("starts_at")),
                            ConferenceWebSupport.toUtcInstant(rs.getTimestamp("ends_at")),
                            rs.getLong("school_id"),
                            rs.getLong("teacher_user_id"),
                            rs.getString("teacher_name"),
                            rs.getString("location_label"),
                            rs.getString("meeting_mode"),
                            rs.getString("virtual_meeting_url"),
                            rs.getLong("student_id"),
                            rs.getString("student_name"),
                            rs.getString("student_sis_id"),
                            rs.getLong("guardian_id"),
                            rs.getString("guardian_name"),
                            rs.getString("interpreter_language"),
                            rs.getString("interpreter_status"),
                            rs.getString("interpreter_assigned_to"),
                            rs.getString("checkin_status"),
                            rs.getString("guardian_notes"));
                })
                .list();
    }
}
