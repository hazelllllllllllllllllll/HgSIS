package org.hydrogen.web.portals;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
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
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.conferences.ConferenceBookingService;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConferenceAccessDeniedException;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConferenceConflictException;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConferenceNotFoundException;
import org.hydrogen.domain.conferences.ConferenceExceptions.ConferenceValidationException;
import org.hydrogen.domain.conferences.ConferenceIcsExporter;
import org.hydrogen.domain.conferences.ConferenceModels;
import org.hydrogen.domain.conferences.ConferenceModels.BookSlotRequest;
import org.hydrogen.domain.conferences.ConferenceModels.BookingView;
import org.hydrogen.domain.conferences.ConferenceModels.PortalChildSchedule;
import org.hydrogen.domain.conferences.ConferenceModels.PortalConferenceScheduleView;
import org.hydrogen.domain.conferences.ConferenceModels.PortalEventSummary;
import org.hydrogen.domain.conferences.ConferenceModels.PortalGuardianProfile;
import org.hydrogen.domain.conferences.ConferenceModels.PortalSlotOption;
import org.hydrogen.domain.conferences.ConferenceModels.PortalTeacherOption;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.LinkedStudentCard;
import org.hydrogen.domain.portals.PortalAccessService.PortalHomeView;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Family Portal Parent-Teacher Conference Self-Scheduler &amp; RFC 5545 {@code .ics} Export controller
 * ({@code /portal/conferences/**}).
 *
 * <p>Security &amp; FERPA invariants:
 * <ul>
 *   <li>Annotated with {@code @AuditsStudentAccess(action = "portal_conferences")} on the controller and every
 *       handler so every read, booking, cancellation, and {@code .ics} export is logged.</li>
 *   <li>Emits {@code Cache-Control: private, no-store} and {@code Vary: Cookie} on every HTML, redirect, and
 *       {@code .ics} download response.</li>
 *   <li>Delegates guardian, FERPA Age-18 transfer-of-rights, and {@code no_contact} enforcement fail-closed to
 *       {@link ConferenceBookingService} and {@link PortalAccessService}.</li>
 *   <li>Never emits any other-family PII on taken slots (only neutral "Booked" / "Unavailable" status) and never
 *       places student names in {@code <title>} or redirect query strings.</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/portal/conferences")
@AuditsStudentAccess(action = "portal_conferences")
public class PortalConferenceController {

    private static final DateTimeFormatter SHORT_DATE_FMT =
            DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US);
    private static final DateTimeFormatter FULL_DATE_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US);
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("h:mm a", Locale.US);

    private static final List<String> DEFAULT_INTERPRETER_LANGUAGES = List.of(
            "Spanish",
            "Arabic",
            "Chinese (Mandarin)",
            "Vietnamese",
            "Bengali",
            "French",
            "Korean",
            "Russian",
            "Tagalog",
            "Somali",
            "Ukrainian",
            "Hmong",
            "Urdu");

    /** Immutable view model for an open conference event shown in the family portal header/filter. */
    public record EventOptionView(
            long eventId,
            long schoolId,
            String schoolName,
            String title,
            String description,
            String dateRangeLabel,
            int minSiblingBufferMinutes,
            boolean allowVirtual,
            int reminderHoursBefore,
            boolean openForBooking) {}

    /** Immutable view model for one of the family's confirmed conference bookings. */
    public record BookingRowView(
            long bookingId,
            long eventId,
            String eventTitle,
            String schoolName,
            long studentId,
            String studentName,
            String studentGradeLevel,
            long teacherUserId,
            String teacherName,
            String dayLabel,
            String timeRangeLabel,
            String meetingMode,
            String meetingModeLabel,
            String locationLabel,
            String virtualMeetingUrl,
            boolean interpreterNeeded,
            String interpreterLanguage,
            String interpreterStatus,
            String interpreterStatusLabel,
            String interpreterTagClass,
            String guardianNotes,
            String icsHref,
            String cancelAction) {}

    /**
     * Immutable privacy-safe view model for one teacher time slot shown inside a child's conference table.
     *
     * <p>When {@code taken} is true (held by another family), {@code ownBookingId}, {@code ownBookingStudentName},
     * and {@code siblingConflictStudentName} are strictly {@code null}.
     */
    public record SlotRowView(
            long slotId,
            long eventId,
            String eventTitle,
            String dayLabel,
            String timeRangeLabel,
            String locationLabel,
            String meetingMode,
            String meetingModeLabel,
            boolean allowInPerson,
            boolean allowVirtual,
            boolean bookable,
            boolean bookedByYou,
            boolean taken,
            boolean siblingConflict,
            boolean blocked,
            boolean eventWindowClosed,
            Long ownBookingId,
            String ownBookingStudentName,
            String siblingConflictStudentName,
            int minSiblingBufferMinutes) {}

    /** Immutable view model for one active teacher panel under one child. */
    public record ChildTeacherPanel(
            long studentId,
            String studentName,
            long teacherUserId,
            String teacherName,
            String courseTitles,
            String room,
            int availableCount,
            int siblingConflictCount,
            BookingRowView existingBooking,
            List<SlotRowView> slots) {

        public ChildTeacherPanel {
            slots = slots == null ? List.of() : List.copyOf(slots);
        }
    }

    /** Immutable view model for one FERPA-eligible child and all of their active scheduled teachers. */
    public record ChildScheduleView(
            long studentId,
            String studentName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            String relationship,
            int confirmedCount,
            List<ChildTeacherPanel> teachers) {

        public ChildScheduleView {
            teachers = teachers == null ? List.of() : List.copyOf(teachers);
        }
    }

    private final TenantPoolManager pools;
    private final ConferenceBookingService bookingService;
    private final ConferenceIcsExporter icsExporter;
    private final PortalAccessService portalService;
    private final PortalChromeLoader portalChromeLoader;

    @Autowired
    public PortalConferenceController(
            TenantPoolManager pools,
            ConferenceBookingService bookingService,
            ObjectProvider<ConferenceIcsExporter> icsExporterProvider,
            ObjectProvider<PortalAccessService> portalServiceProvider,
            ObjectProvider<PortalChromeLoader> portalChromeLoaderProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.bookingService = Objects.requireNonNull(bookingService, "bookingService");
        ConferenceIcsExporter resolvedIcs =
                icsExporterProvider != null ? icsExporterProvider.getIfAvailable() : null;
        this.icsExporter = resolvedIcs != null ? resolvedIcs : new ConferenceIcsExporter();
        PortalAccessService resolvedPortal =
                portalServiceProvider != null ? portalServiceProvider.getIfAvailable() : null;
        this.portalService = resolvedPortal != null ? resolvedPortal : new PortalAccessService();
        PortalChromeLoader resolvedChrome =
                portalChromeLoaderProvider != null ? portalChromeLoaderProvider.getIfAvailable() : null;
        this.portalChromeLoader = resolvedChrome != null ? resolvedChrome : new PortalChromeLoader(this.portalService);
    }

    public PortalConferenceController(
            TenantPoolManager pools,
            ConferenceBookingService bookingService,
            ConferenceIcsExporter icsExporter,
            PortalAccessService portalService) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.bookingService = Objects.requireNonNull(bookingService, "bookingService");
        this.icsExporter = icsExporter != null ? icsExporter : new ConferenceIcsExporter();
        this.portalService = portalService != null ? portalService : new PortalAccessService();
        this.portalChromeLoader = new PortalChromeLoader(this.portalService);
    }

    // ---- GET /portal/conferences ---------------------------------------------------------------------------

    @GetMapping
    @AuditsStudentAccess(action = "portal_conferences")
    public ModelAndView showConferences(
            @RequestParam(name = "eventId", required = false) Long eventId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = pools.primaryFor(tenant);

        PortalConferenceScheduleView schedule;
        try {
            schedule = bookingService.loadPortalSchedule(dataSource, actor, eventId);
        } catch (ConferenceAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        }

        ZoneId zone = bookingService.districtZone();
        PortalHomeView portalHome = safeResolvePortalHome(dataSource, actor);
        int lockedChildCount = countLockedChildren(portalHome);
        PortalChromeModel portalChrome = portalHome != null
                ? portalChromeLoader.fromHome(
                        portalHome, null, PortalChromeModel.TAB_HOME, true, true, true, true, 0)
                : portalChromeLoader.load(
                        dataSource, actor, null, PortalChromeModel.TAB_HOME, true, true, true, true, 0);

        Map<Long, PortalEventSummary> eventsById = new LinkedHashMap<>();
        List<EventOptionView> eventViews = new ArrayList<>(schedule.events().size());
        for (PortalEventSummary ev : schedule.events()) {
            eventsById.put(ev.eventId(), ev);
            eventViews.add(toEventOptionView(ev));
        }

        Long selectedEventId = (eventId != null && eventsById.containsKey(eventId)) ? eventId : null;

        Map<Long, String> ownStudentNames = new LinkedHashMap<>();
        for (PortalChildSchedule child : schedule.children()) {
            ownStudentNames.put(child.studentId(), child.studentName());
        }

        List<BookingRowView> confirmedBookings = new ArrayList<>(schedule.confirmedBookings().size());
        Map<String, BookingRowView> bookingByStudentAndTeacher = new LinkedHashMap<>();
        Map<Long, Integer> confirmedCountByStudent = new LinkedHashMap<>();
        for (BookingView booking : schedule.confirmedBookings()) {
            BookingRowView row = toBookingRowView(booking, zone);
            confirmedBookings.add(row);
            String key = booking.studentId() + ":" + booking.teacherUserId();
            bookingByStudentAndTeacher.putIfAbsent(key, row);
            confirmedCountByStudent.merge(booking.studentId(), 1, Integer::sum);
        }

        Map<Long, List<PortalSlotOption>> slotsByTeacher = new LinkedHashMap<>();
        for (PortalSlotOption slot : schedule.slots()) {
            slotsByTeacher.computeIfAbsent(slot.teacherUserId(), k -> new ArrayList<>()).add(slot);
        }

        List<ChildScheduleView> childViews = new ArrayList<>(schedule.children().size());
        int totalOpenSlots = 0;
        int totalSiblingConflicts = 0;
        for (PortalChildSchedule child : schedule.children()) {
            List<ChildTeacherPanel> teacherPanels = new ArrayList<>(child.teachers().size());
            for (PortalTeacherOption teacher : child.teachers()) {
                List<PortalSlotOption> teacherSlots =
                        selectSlotsForChildAndTeacher(slotsByTeacher.get(teacher.teacherUserId()), child.schoolId(), eventsById);
                List<SlotRowView> slotRows = new ArrayList<>(teacherSlots.size());
                int availableCount = 0;
                int conflictCount = 0;
                for (PortalSlotOption slot : teacherSlots) {
                    PortalEventSummary ev = eventsById.get(slot.eventId());
                    SlotRowView row = toSlotRowView(slot, ev, ownStudentNames, zone);
                    slotRows.add(row);
                    if (row.bookable()) {
                        availableCount++;
                    }
                    if (row.siblingConflict()) {
                        conflictCount++;
                    }
                }
                totalOpenSlots += availableCount;
                totalSiblingConflicts += conflictCount;

                BookingRowView existingForTeacher =
                        bookingByStudentAndTeacher.get(child.studentId() + ":" + teacher.teacherUserId());
                teacherPanels.add(new ChildTeacherPanel(
                        child.studentId(),
                        child.studentName(),
                        teacher.teacherUserId(),
                        teacher.teacherName(),
                        teacher.courseTitles() == null ? "" : teacher.courseTitles(),
                        teacher.room() == null ? "" : teacher.room(),
                        availableCount,
                        conflictCount,
                        existingForTeacher,
                        slotRows));
            }
            childViews.add(new ChildScheduleView(
                    child.studentId(),
                    child.studentName(),
                    child.gradeLevel() == null || child.gradeLevel().isBlank() ? "—" : child.gradeLevel(),
                    child.schoolId(),
                    child.schoolName(),
                    child.relationship() == null ? "" : child.relationship(),
                    confirmedCountByStudent.getOrDefault(child.studentId(), 0),
                    teacherPanels));
        }

        PortalGuardianProfile guardian = schedule.guardian();
        List<String> interpreterLanguages = buildLanguageOptions(guardian.preferredLanguage());

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", selectedEventId != null
                ? "/portal/conferences?eventId=" + selectedEventId
                : "/portal/conferences");
        model.put("portalChrome", portalChrome);
        model.put("guardian", guardian);
        model.put("events", eventViews);
        model.put("selectedEventId", selectedEventId);
        model.put("confirmedBookings", confirmedBookings);
        model.put("children", childViews);
        model.put("lockedChildCount", lockedChildCount);
        model.put("totalOpenSlots", totalOpenSlots);
        model.put("totalSiblingConflicts", totalSiblingConflicts);
        model.put("interpreterLanguages", interpreterLanguages);
        model.put("notice", sanitizeMessage(notice));
        model.put("error", sanitizeMessage(error));
        return new ModelAndView("portals/conferences", model);
    }

    // ---- POST /portal/conferences/book ---------------------------------------------------------------------

    @PostMapping("/book")
    @AuditsStudentAccess(action = "portal_conferences")
    public ModelAndView bookConference(
            @RequestParam("slotId") long slotId,
            @RequestParam("studentId") long studentId,
            @RequestParam(name = "meetingMode", required = false) String meetingMode,
            @RequestParam(name = "interpreterNeeded", required = false) Boolean interpreterNeeded,
            @RequestParam(name = "interpreterToggleSubmitted", required = false) String interpreterToggleSubmitted,
            @RequestParam(name = "interpreterLanguage", required = false) String interpreterLanguage,
            @RequestParam(name = "guardianNotes", required = false) String guardianNotes,
            @RequestParam(name = "eventId", required = false) Long eventId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = pools.primaryFor(tenant);

        Boolean interpreterOverride;
        if (interpreterNeeded != null) {
            interpreterOverride = interpreterNeeded;
        } else if ("1".equals(interpreterToggleSubmitted)) {
            interpreterOverride = Boolean.FALSE;
        } else {
            interpreterOverride = null;
        }

        BookSlotRequest bookRequest = new BookSlotRequest(
                slotId,
                studentId,
                blankToNull(meetingMode),
                interpreterOverride,
                blankToNull(interpreterLanguage),
                blankToNull(guardianNotes));

        BookingView booked;
        try {
            booked = bookingService.bookSlot(dataSource, actor, bookRequest);
        } catch (ConferenceAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        } catch (ConferenceNotFoundException notFound) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, notFound.getMessage(), notFound);
        } catch (ConferenceConflictException conflict) {
            return redirectWithMessage(eventId, "error", friendlyConflictMessage(conflict));
        } catch (ConferenceValidationException validation) {
            String detail = sanitizeMessage(validation.getMessage());
            String message = detail == null
                    ? "We could not complete your conference booking. Please review your selections and try again."
                    : "We could not complete your conference booking: " + detail;
            return redirectWithMessage(eventId, "error", message);
        }

        String noticeMessage = booked.interpreterNeeded()
                ? "We confirmed your conference booking and requested a language interpreter for your meeting."
                : "We confirmed your conference booking and added it to your family schedule below.";
        return redirectWithMessage(eventId, "notice", noticeMessage);
    }

    // ---- POST /portal/conferences/bookings/{id}/cancel -----------------------------------------------------

    @PostMapping("/bookings/{id}/cancel")
    @AuditsStudentAccess(action = "portal_conferences")
    public ModelAndView cancelBooking(
            @PathVariable("id") long bookingId,
            @RequestParam(name = "eventId", required = false) Long eventId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = pools.primaryFor(tenant);

        try {
            // Strictly verify booking ownership as the current guardian before cancelling.
            bookingService.getBookingForGuardian(dataSource, actor, bookingId);
            bookingService.cancelBooking(dataSource, actor, bookingId);
        } catch (ConferenceAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        } catch (ConferenceNotFoundException notFound) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, notFound.getMessage(), notFound);
        } catch (ConferenceConflictException conflict) {
            return redirectWithMessage(
                    eventId,
                    "error",
                    "We could not cancel that booking because it was already updated. Please refresh your schedule.");
        } catch (ConferenceValidationException validation) {
            String detail = sanitizeMessage(validation.getMessage());
            return redirectWithMessage(
                    eventId,
                    "error",
                    detail == null ? "We could not cancel that conference booking." : "We could not cancel that booking: " + detail);
        }

        return redirectWithMessage(
                eventId,
                "notice",
                "We cancelled your conference booking and reopened that time slot.");
    }

    // ---- GET /portal/conferences/bookings/{id}.ics ---------------------------------------------------------

    @GetMapping("/bookings/{id}.ics")
    @AuditsStudentAccess(action = "portal_conferences")
    public ResponseEntity<byte[]> downloadBookingIcs(
            @PathVariable("id") long bookingId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = pools.primaryFor(tenant);

        BookingView booking;
        try {
            booking = bookingService.getBookingForGuardian(dataSource, actor, bookingId);
        } catch (ConferenceAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        } catch (ConferenceNotFoundException notFound) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, notFound.getMessage(), notFound);
        }

        String ics = icsExporter.exportBooking(booking);
        byte[] payload = ics.getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, ConferenceIcsExporter.MEDIA_TYPE)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"conference-" + bookingId + ".ics\"")
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .body(payload);
    }

    // ---- GET /portal/conferences/itinerary.ics -------------------------------------------------------------

    @GetMapping("/itinerary.ics")
    @AuditsStudentAccess(action = "portal_conferences")
    public ResponseEntity<byte[]> downloadItineraryIcs(
            @RequestParam(name = "eventId", required = false) Long eventId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = pools.primaryFor(tenant);

        List<BookingView> bookings;
        try {
            bookings = bookingService.listConfirmedBookingsForGuardian(dataSource, actor, eventId);
        } catch (ConferenceAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        }

        String ics = icsExporter.exportFamilyItinerary(bookings, "Parent-Teacher Conferences");
        byte[] payload = ics.getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, ConferenceIcsExporter.MEDIA_TYPE)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"family-conferences.ics\"")
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .body(payload);
    }

    // ---- View Model & Formatting Helpers -------------------------------------------------------------------

    private PortalHomeView safeResolvePortalHome(DataSource dataSource, long actorUserId) {
        try {
            return portalService.resolvePortalHome(dataSource, actorUserId);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static int countLockedChildren(PortalHomeView home) {
        if (home == null) {
            return 0;
        }
        int locked = 0;
        for (LinkedStudentCard card : home.linkedStudents()) {
            if (!card.allowed()) {
                locked++;
            }
        }
        return locked;
    }

    private static List<PortalSlotOption> selectSlotsForChildAndTeacher(
            List<PortalSlotOption> teacherSlots,
            long childSchoolId,
            Map<Long, PortalEventSummary> eventsById) {
        if (teacherSlots == null || teacherSlots.isEmpty()) {
            return List.of();
        }
        List<PortalSlotOption> sameSchool = new ArrayList<>();
        for (PortalSlotOption slot : teacherSlots) {
            PortalEventSummary ev = eventsById.get(slot.eventId());
            if (ev != null && ev.schoolId() == childSchoolId) {
                sameSchool.add(slot);
            }
        }
        return sameSchool.isEmpty() ? teacherSlots : sameSchool;
    }

    private static EventOptionView toEventOptionView(PortalEventSummary ev) {
        return new EventOptionView(
                ev.eventId(),
                ev.schoolId(),
                ev.schoolName(),
                ev.title(),
                ev.description() == null ? "" : ev.description(),
                formatDateRange(ev.startsOn(), ev.endsOn()),
                ev.minSiblingBufferMinutes(),
                ev.allowVirtual(),
                ev.reminderHoursBefore(),
                ev.openForBooking());
    }

    private static BookingRowView toBookingRowView(BookingView booking, ZoneId zone) {
        String safeVirtualUrl = "virtual".equals(booking.meetingMode())
                        && booking.virtualMeetingUrl() != null
                        && booking.virtualMeetingUrl().toLowerCase(Locale.ROOT).startsWith("https://")
                ? booking.virtualMeetingUrl().trim()
                : null;
        return new BookingRowView(
                booking.id(),
                booking.eventId(),
                booking.eventTitle(),
                booking.schoolName(),
                booking.studentId(),
                booking.studentName(),
                booking.studentGradeLevel() == null || booking.studentGradeLevel().isBlank()
                        ? "—"
                        : booking.studentGradeLevel(),
                booking.teacherUserId(),
                booking.teacherName(),
                formatSlotDay(booking.startsAt(), zone),
                formatTimeRange(booking.startsAt(), booking.endsAt(), zone),
                booking.meetingMode(),
                meetingModeLabel(booking.meetingMode()),
                booking.locationLabel() == null ? "" : booking.locationLabel(),
                safeVirtualUrl,
                booking.interpreterNeeded(),
                booking.interpreterLanguage() == null ? "" : booking.interpreterLanguage(),
                booking.interpreterStatus(),
                interpreterStatusLabel(booking.interpreterStatus()),
                interpreterTagClass(booking.interpreterStatus()),
                booking.guardianNotes() == null ? "" : booking.guardianNotes(),
                "/portal/conferences/bookings/" + booking.id() + ".ics",
                "/portal/conferences/bookings/" + booking.id() + "/cancel");
    }

    private static SlotRowView toSlotRowView(
            PortalSlotOption slot,
            PortalEventSummary event,
            Map<Long, String> ownStudentNames,
            ZoneId zone) {
        boolean eventOpen = event == null || event.openForBooking();
        boolean taken = slot.isTaken();
        boolean bookedByYou = slot.isBookedByYou();
        boolean siblingConflict = slot.isSiblingConflict();
        boolean blocked = ConferenceModels.AVAILABILITY_BLOCKED.equals(slot.availabilityState());
        boolean available = slot.isAvailable();
        boolean bookable = available && eventOpen;
        boolean eventWindowClosed = available && !eventOpen;

        String ownStudentName = (bookedByYou && slot.ownBookingStudentId() != null)
                ? ownStudentNames.getOrDefault(slot.ownBookingStudentId(), "Your student")
                : null;
        String conflictStudentName = siblingConflict ? slot.siblingConflictStudentName() : null;

        boolean allowInPerson = !"virtual".equals(slot.meetingMode());
        boolean allowVirtual = slot.virtualAvailable();

        return new SlotRowView(
                slot.slotId(),
                slot.eventId(),
                event != null ? event.title() : "",
                formatSlotDay(slot.startsAt(), zone),
                formatTimeRange(slot.startsAt(), slot.endsAt(), zone),
                slot.locationLabel() == null ? "" : slot.locationLabel(),
                slot.meetingMode(),
                meetingModeLabel(slot.meetingMode()),
                allowInPerson,
                allowVirtual,
                bookable,
                bookedByYou,
                taken,
                siblingConflict,
                blocked,
                eventWindowClosed,
                bookedByYou ? slot.ownBookingId() : null,
                ownStudentName,
                conflictStudentName,
                event != null ? event.minSiblingBufferMinutes() : 0);
    }

    private static List<String> buildLanguageOptions(String preferredLanguage) {
        Set<String> options = new LinkedHashSet<>();
        if (preferredLanguage != null && !preferredLanguage.isBlank()) {
            options.add(preferredLanguage.trim());
        }
        options.addAll(DEFAULT_INTERPRETER_LANGUAGES);
        return List.copyOf(options);
    }

    private static String friendlyConflictMessage(ConferenceConflictException conflict) {
        return switch (conflict.kind()) {
            case SLOT_ALREADY_BOOKED ->
                    "We could not reserve that time because another family just booked it. Please choose another open time below.";
            case SLOT_UNAVAILABLE ->
                    "We could not reserve that time because it is no longer open. Please choose another open time below.";
            case SIBLING_TIME_OVERLAP ->
                    "We could not reserve that time because it overlaps another confirmed conference in your family schedule (including any transition buffer). Please pick a non-overlapping time.";
            case EVENT_NOT_OPEN ->
                    "We could not complete your booking because this conference event is not currently open for scheduling.";
            case BOOKING_WINDOW_CLOSED ->
                    "We could not complete your booking because scheduling is outside the open booking period.";
            case TEACHER_NOT_ASSIGNED_TO_STUDENT ->
                    "We could not complete your booking because that teacher is not on this student's active class schedule.";
            case LOCK_CONTENTION ->
                    "We are processing another booking request for this time right now. Please try again in a moment.";
            case INVALID_STATE_TRANSITION ->
                    "We could not update that conference booking because its status has already changed.";
        };
    }

    private static ModelAndView redirectWithMessage(Long eventId, String paramName, String message) {
        String safe = sanitizeMessage(message);
        StringBuilder url = new StringBuilder("/portal/conferences?");
        if (eventId != null && eventId.longValue() > 0) {
            url.append("eventId=").append(eventId).append('&');
        }
        url.append(paramName)
                .append('=')
                .append(URLEncoder.encode(safe == null ? "Updated." : safe, StandardCharsets.UTF_8));
        RedirectView redirect = new RedirectView(url.toString(), true, false, false);
        redirect.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(redirect);
    }

    private static String formatDateRange(LocalDate startsOn, LocalDate endsOn) {
        if (startsOn == null && endsOn == null) {
            return "—";
        }
        if (startsOn == null) {
            return FULL_DATE_FMT.format(endsOn);
        }
        if (endsOn == null || startsOn.equals(endsOn)) {
            return FULL_DATE_FMT.format(startsOn);
        }
        return FULL_DATE_FMT.format(startsOn) + " – " + FULL_DATE_FMT.format(endsOn);
    }

    private static String formatSlotDay(Instant startsAt, ZoneId zone) {
        if (startsAt == null) {
            return "—";
        }
        return SHORT_DATE_FMT.format(startsAt.atZone(zone).toLocalDate());
    }

    private static String formatTimeRange(Instant startsAt, Instant endsAt, ZoneId zone) {
        if (startsAt == null) {
            return "—";
        }
        String start = TIME_FMT.format(startsAt.atZone(zone));
        if (endsAt == null) {
            return start;
        }
        return start + " – " + TIME_FMT.format(endsAt.atZone(zone));
    }

    private static String meetingModeLabel(String mode) {
        if (mode == null) {
            return "In person";
        }
        return switch (mode) {
            case "in_person" -> "In person";
            case "virtual" -> "Virtual";
            case "hybrid" -> "In person or virtual";
            default -> mode;
        };
    }

    private static String interpreterStatusLabel(String status) {
        if (status == null) {
            return "Not needed";
        }
        return switch (status) {
            case "requested" -> "Requested";
            case "assigned" -> "Assigned";
            case "confirmed" -> "Confirmed";
            default -> "Not needed";
        };
    }

    private static String interpreterTagClass(String status) {
        if (status == null) {
            return "cf-tag";
        }
        return switch (status) {
            case "requested" -> "cf-tag cf-tag--interpreter-requested";
            case "assigned" -> "cf-tag cf-tag--interpreter-assigned";
            case "confirmed" -> "cf-tag cf-tag--interpreter-confirmed";
            default -> "cf-tag";
        };
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static long requireActor(HttpServletRequest request) {
        var user = TemplateSecurity.currentUser();
        if (user != null && user.userId() > 0) {
            return user.userId();
        }
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private static String blankToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String sanitizeMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() > 260 ? trimmed.substring(0, 260) : trimmed;
    }
}
