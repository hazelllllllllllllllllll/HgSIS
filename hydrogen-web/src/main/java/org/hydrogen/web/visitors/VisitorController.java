package org.hydrogen.web.visitors;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.domain.visitors.VisitorAccessService;
import org.hydrogen.domain.visitors.VisitorAccessService.DeskAccess;
import org.hydrogen.domain.visitors.VisitorModels;
import org.hydrogen.domain.visitors.VisitorModels.CheckInRequest;
import org.hydrogen.domain.visitors.VisitorModels.CheckInResult;
import org.hydrogen.domain.visitors.VisitorModels.StudentLogRequest;
import org.hydrogen.domain.visitors.VisitorModels.StudentLogResult;
import org.hydrogen.domain.visitors.VisitorModels.VisitorRow;
import org.hydrogen.domain.visitors.VisitorModels.WatchlistRequest;
import org.hydrogen.domain.visitors.VisitorService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Web routes for the Front Desk visitor module ({@code /visitors/**}): the command center, visitor check-in with
 * live watchlist / custody screening, check-out, flag resolution, printable badge, student late-arrival /
 * early-dismissal sign-in / sign-out, and the admin watchlist.
 *
 * <p>Every route carries FERPA {@code @AuditsStudentAccess}, enforces {@code Cache-Control: private, no-store}, and
 * keeps person names out of {@code <title>}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "visitors")
public class VisitorController {

    private static final DateTimeFormatter PRINTED = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final TenantPoolManager pools;
    private final VisitorService visitors;
    private final VisitorAccessService access;
    private final SchoolDirectory schools;

    public VisitorController(
            TenantPoolManager pools, VisitorService visitors, VisitorAccessService access, SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.visitors = Objects.requireNonNull(visitors, "visitors");
        this.access = Objects.requireNonNull(access, "access");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    @GetMapping("/visitors")
    @AuditsStudentAccess(action = "viewed_visitor_desk")
    public String index(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            @RequestParam(name = "alert", required = false) String alert,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        VisitorService.DeskView desk;
        try {
            desk = visitors.deskView(ds, actor);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        DeskAccess deskAccess = desk.access();
        List<SchoolOption> allSchools = schools.active(ds);
        List<SchoolOption> viewSchools = deskAccess.districtWideView()
                ? allSchools
                : allSchools.stream().filter(s -> deskAccess.viewableSchoolIds().contains(s.id())).toList();
        List<SchoolOption> adminSchools = deskAccess.districtWideAdmin()
                ? allSchools
                : allSchools.stream().filter(s -> deskAccess.adminSchoolIds().contains(s.id())).toList();

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", deskAccess.districtWideView() ? "All schools" : "Assigned schools");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("metrics", desk.metrics());
        model.addAttribute("inBuilding", desk.inBuilding());
        model.addAttribute("flagged", desk.flagged());
        model.addAttribute("studentLogs", desk.studentLogs());
        model.addAttribute("watchlist", desk.watchlist());
        model.addAttribute("canManageWatchlist", deskAccess.canManageWatchlist());
        model.addAttribute("canAdminDistrict", deskAccess.canAdminDistrict());
        model.addAttribute("schools", viewSchools);
        model.addAttribute("adminSchools", adminSchools);
        model.addAttribute("students", visitors.listSelectableStudents(ds, actor));
        model.addAttribute("visitorTypes", VisitorModels.VISITOR_TYPES);
        model.addAttribute("alertCategories", VisitorModels.ALERT_CATEGORIES);
        model.addAttribute("directions", VisitorModels.DIRECTIONS);
        model.addAttribute("reasons", VisitorModels.REASON_CODES);
        model.addAttribute("todayIso", SchedulingClock.today().toString());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        model.addAttribute("alert", alert);
        return "visitors/index";
    }

    @PostMapping("/visitors/check-in")
    @AuditsStudentAccess(action = "checked_in_visitor")
    public String checkIn(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("visitorType") String visitorType,
            @RequestParam("firstName") String firstName,
            @RequestParam("lastName") String lastName,
            @RequestParam(name = "organization", required = false) String organization,
            @RequestParam(name = "destination", required = false) String destination,
            @RequestParam(name = "hostStaffName", required = false) String hostStaffName,
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireDesk(ds, actor);
        try {
            CheckInResult result = visitors.checkInVisitor(ds, actor, new CheckInRequest(
                    schoolId, visitorType, firstName, lastName, organization, destination, hostStaffName,
                    studentId, notes));
            if (result.flagged()) {
                redirect.addAttribute("alert", result.alertMessage());
                return "redirect:/visitors";
            }
            redirect.addAttribute("notice", "Visitor checked in. Badge " + result.badgeCode() + " issued.");
            return "redirect:/visitors/" + result.entryId() + "/badge";
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
            return "redirect:/visitors";
        }
    }

    @PostMapping("/visitors/{id}/check-out")
    @AuditsStudentAccess(action = "checked_out_visitor")
    public String checkOut(
            @PathVariable("id") long entryId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireDesk(ds, actor);
        try {
            visitors.checkOutVisitor(ds, actor, entryId);
            redirect.addAttribute("notice", "Visitor signed out.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/visitors";
    }

    @PostMapping("/visitors/{id}/resolve")
    @AuditsStudentAccess(action = "resolved_visitor_flag")
    public String resolve(
            @PathVariable("id") long entryId,
            @RequestParam("decision") String decision,
            @RequestParam(name = "note", required = false) String note,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireDesk(ds, actor);
        boolean deny = "deny".equals(decision);
        if (!deny && !"clear".equals(decision)) {
            redirect.addAttribute("error", "Choose whether to clear or deny the visitor.");
            return "redirect:/visitors";
        }
        try {
            CheckInResult result = visitors.resolveFlaggedVisitor(ds, actor, entryId, deny, note);
            if (deny) {
                redirect.addAttribute("notice", "Entry denied and recorded.");
                return "redirect:/visitors";
            }
            redirect.addAttribute("notice", "Cleared. Badge " + result.badgeCode() + " issued.");
            return "redirect:/visitors/" + entryId + "/badge";
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
            return "redirect:/visitors";
        }
    }

    @GetMapping("/visitors/{id}/badge")
    @AuditsStudentAccess(action = "viewed_visitor_badge")
    public String badge(
            @PathVariable("id") long entryId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        VisitorRow visitor;
        try {
            visitor = visitors.badgeFor(ds, actor, entryId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("visitor", visitor);
        model.addAttribute("printedAt", PRINTED.format(java.time.ZonedDateTime.now(SchedulingClock.districtZone())));
        return "visitors/badge";
    }

    @PostMapping("/visitors/student-log")
    @AuditsStudentAccess(action = "recorded_student_sign_in_out")
    public String studentLog(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("studentId") long studentId,
            @RequestParam("direction") String direction,
            @RequestParam("reasonCode") String reasonCode,
            @RequestParam(name = "pickupPersonName", required = false) String pickupPersonName,
            @RequestParam(name = "pickupIdVerified", defaultValue = "false") boolean pickupIdVerified,
            @RequestParam(name = "overrideNote", required = false) String overrideNote,
            @RequestParam(name = "effectiveTime", required = false) String effectiveTimeRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireDesk(ds, actor);
        try {
            LocalTime effectiveTime = blank(effectiveTimeRaw) ? null : parseTime(effectiveTimeRaw);
            StudentLogResult result = visitors.recordStudentSignInOut(ds, actor, new StudentLogRequest(
                    schoolId, studentId, direction, reasonCode, pickupPersonName, null, pickupIdVerified,
                    overrideNote, effectiveTime));
            redirect.addAttribute("notice", result.message());
        } catch (SecurityException e) {
            // A hard block (no-contact / do-not-release guardian) is shown to the clerk as a red alert.
            redirect.addAttribute("alert", e.getMessage());
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/visitors";
    }

    @PostMapping("/visitors/watchlist")
    @AuditsStudentAccess(action = "added_visitor_watchlist_entry")
    public String addWatchlist(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam("firstName") String firstName,
            @RequestParam("lastName") String lastName,
            @RequestParam(name = "birthDate", required = false) String birthDateRaw,
            @RequestParam("alertCategory") String alertCategory,
            @RequestParam(name = "notes", required = false) String notes,
            @RequestParam(name = "effectiveOn", required = false) String effectiveOnRaw,
            @RequestParam(name = "expiresOn", required = false) String expiresOnRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireWatchlistAdmin(ds, actor);
        try {
            visitors.addWatchlistEntry(ds, actor, new WatchlistRequest(
                    schoolId,
                    firstName,
                    lastName,
                    blank(birthDateRaw) ? null : parseDate(birthDateRaw, "Birth date"),
                    alertCategory,
                    notes,
                    blank(effectiveOnRaw) ? null : parseDate(effectiveOnRaw, "Effective date"),
                    blank(expiresOnRaw) ? null : parseDate(expiresOnRaw, "Expiry date")));
            redirect.addAttribute("notice", "Watchlist entry added.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/visitors";
    }

    @PostMapping("/visitors/watchlist/{id}/deactivate")
    @AuditsStudentAccess(action = "deactivated_visitor_watchlist_entry")
    public String deactivateWatchlist(
            @PathVariable("id") long entryId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireWatchlistAdmin(ds, actor);
        try {
            visitors.deactivateWatchlistEntry(ds, actor, entryId);
            redirect.addAttribute("notice", "Watchlist entry deactivated.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/visitors";
    }

    private void requireDesk(DataSource ds, long actor) {
        if (!access.accessFor(ds, actor).canView()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to use the Front Desk");
        }
    }

    private void requireWatchlistAdmin(DataSource ds, long actor) {
        if (!access.accessFor(ds, actor).canManageWatchlist()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to manage the watchlist");
        }
    }

    private static long requireActor(HttpServletRequest request) {
        var auth = TemplateSecurity.currentUser();
        if (auth != null && auth.userId() > 0) {
            return auth.userId();
        }
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static String requestPath(HttpServletRequest request) {
        String q = request.getQueryString();
        return q == null || q.isEmpty() ? request.getRequestURI() : request.getRequestURI() + "?" + q;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static LocalDate parseDate(String raw, String field) {
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(field + " must be a valid YYYY-MM-DD date.");
        }
    }

    private static LocalTime parseTime(String raw) {
        try {
            return LocalTime.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Time must be in HH:mm format.");
        }
    }
}
