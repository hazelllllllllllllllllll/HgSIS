package org.hydrogen.web.schedulebuilder;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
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
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.*;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderService;
import org.hydrogen.domain.scheduling.SchedulingScopeService;
import org.hydrogen.domain.scheduling.SchedulingScopeService.SchoolScope;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

/**
 * Web controller for Master Schedule Builder ({@code V016}) under {@code /scheduling/builder/**}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "accessed_schedule_builder")
public class ScheduleBuilderController {

    private final TenantPoolManager pools;
    private final SchedulingScopeService scope;
    private final ScheduleBuilderService service;
    private final SchoolDirectory schools;

    public ScheduleBuilderController(
            TenantPoolManager pools,
            SchedulingScopeService scope,
            ScheduleBuilderService service,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.scope = Objects.requireNonNull(scope, "scope");
        this.service = Objects.requireNonNull(service, "service");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    @GetMapping("/scheduling/builder")
    @AuditsStudentAccess(action = "viewed_schedule_builder")
    public String index(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest req,
            HttpServletResponse res,
            Model model) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        SchoolScope view = requireViewScope(ds, userId);
        SchoolScope edit = scope.masterEditScope(ds, userId);

        List<SchoolOption> viewableSchools = filterSchools(schools.active(ds), view);
        List<SchoolOption> editableSchools = filterSchools(schools.active(ds), edit);
        List<ScenarioSummary> scenarios;
        try {
            scenarios = service.listScenarios(ds, userId, schoolId);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        }

        populateShell(model, tenant, req, schoolScopeLabel(viewableSchools, view));
        model.addAttribute("scenarios", scenarios);
        model.addAttribute("viewableSchools", viewableSchools);
        model.addAttribute("editableSchools", editableSchools);
        model.addAttribute("selectedSchoolId", schoolId);
        model.addAttribute("canEdit", !edit.isNone());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "schedulebuilder/index";
    }

    @PostMapping("/scheduling/builder/scenarios")
    @AuditsStudentAccess(action = "created_schedule_scenario")
    public String createScenario(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("name") String name,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        try {
            long id = service.createScenario(ds, userId, new CreateScenarioRequest(schoolId, null, name));
            return "redirect:/scheduling/builder/scenarios/" + id + "?notice=" + enc("Draft scenario created.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return "redirect:/scheduling/builder?error=" + enc(ex.getMessage());
        }
    }

    @GetMapping("/scheduling/builder/requests")
    @AuditsStudentAccess(action = "viewed_course_requests")
    public String requests(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest req,
            HttpServletResponse res,
            Model model) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        SchoolScope view = requireViewScope(ds, userId);
        SchoolScope edit = scope.masterEditScope(ds, userId);

        List<SchoolOption> viewableSchools = filterSchools(schools.active(ds), view);
        List<SchoolOption> editableSchools = filterSchools(schools.active(ds), edit);
        long activeSchoolId = schoolId != null
                ? schoolId
                : (!editableSchools.isEmpty() ? editableSchools.getFirst().id()
                        : (!viewableSchools.isEmpty() ? viewableSchools.getFirst().id() : 0L));

        List<CourseRequestRow> requestRows;
        try {
            requestRows = service.listCourseRequests(ds, userId, schoolId);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        }

        populateShell(model, tenant, req, schoolScopeLabel(viewableSchools, view));
        model.addAttribute("requests", requestRows);
        model.addAttribute("viewableSchools", viewableSchools);
        model.addAttribute("editableSchools", editableSchools);
        model.addAttribute("selectedSchoolId", schoolId);
        model.addAttribute("courses", activeSchoolId > 0 ? service.listCoursesForSchool(ds, activeSchoolId) : List.of());
        model.addAttribute("students", !edit.isNone() ? service.listStudentsForSchools(ds, edit) : List.of());
        model.addAttribute("canEdit", !edit.isNone());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "schedulebuilder/requests";
    }

    @PostMapping("/scheduling/builder/requests")
    @AuditsStudentAccess(action = "added_course_request")
    public String addRequest(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("studentId") long studentId,
            @RequestParam("courseId") long courseId,
            @RequestParam(name = "priority", defaultValue = "primary") String priority,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        try {
            service.addCourseRequest(ds, userId, new AddCourseRequestInput(schoolId, studentId, courseId, priority, notes));
            return "redirect:/scheduling/builder/requests?notice=" + enc("Course request added.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return "redirect:/scheduling/builder/requests?error=" + enc(ex.getMessage());
        }
    }

    @PostMapping("/scheduling/builder/requests/{id}/withdraw")
    @AuditsStudentAccess(action = "withdrew_course_request")
    public String withdrawRequest(
            @PathVariable("id") long id, HttpServletRequest req, HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        try {
            service.withdrawCourseRequest(ds, userId, id);
            return "redirect:/scheduling/builder/requests?notice=" + enc("Course request withdrawn.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return "redirect:/scheduling/builder/requests?error=" + enc(ex.getMessage());
        }
    }

    @GetMapping("/scheduling/builder/scenarios/{id}")
    @AuditsStudentAccess(action = "viewed_schedule_scenario")
    public String scenario(
            @PathVariable("id") long id,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest req,
            HttpServletResponse res,
            Model model) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        requireViewScope(ds, userId);

        ScenarioDetail detail;
        try {
            detail = service.getScenarioDetail(ds, userId, id)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Scenario not found"));
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        }

        long schoolId = detail.summary().schoolId();
        populateShell(model, tenant, req, detail.summary().schoolName());
        model.addAttribute("detail", detail);
        model.addAttribute("courses", service.listCoursesForSchool(ds, schoolId));
        model.addAttribute("periods", service.listPeriodsForSchool(ds, schoolId));
        model.addAttribute("teachers", service.listTeachers(ds));
        model.addAttribute("defaultStartDate", LocalDate.now().toString());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "schedulebuilder/scenario";
    }

    @PostMapping("/scheduling/builder/scenarios/{id}/sections")
    @AuditsStudentAccess(action = "added_scenario_section")
    public String addSection(
            @PathVariable("id") long id,
            @RequestParam("courseId") long courseId,
            @RequestParam("sectionNumber") String sectionNumber,
            @RequestParam("bellPeriodId") long bellPeriodId,
            @RequestParam(name = "rotationDayCode", required = false) String rotationDayCode,
            @RequestParam(name = "teacherUserId", required = false) Long teacherUserId,
            @RequestParam(name = "room", required = false) String room,
            @RequestParam(name = "maxSeats", defaultValue = "28") int maxSeats,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        try {
            service.addScenarioSection(ds, userId, id, new AddScenarioSectionRequest(
                    courseId, sectionNumber, bellPeriodId, rotationDayCode, teacherUserId, room, maxSeats));
            return "redirect:/scheduling/builder/scenarios/" + id + "?notice=" + enc("Draft section added.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return "redirect:/scheduling/builder/scenarios/" + id + "?error=" + enc(ex.getMessage());
        }
    }

    @PostMapping("/scheduling/builder/scenarios/{id}/sections/{secId}/delete")
    @AuditsStudentAccess(action = "deleted_scenario_section")
    public String deleteSection(
            @PathVariable("id") long id,
            @PathVariable("secId") long secId,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        try {
            service.deleteScenarioSection(ds, userId, id, secId);
            return "redirect:/scheduling/builder/scenarios/" + id + "?notice=" + enc("Draft section removed.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return "redirect:/scheduling/builder/scenarios/" + id + "?error=" + enc(ex.getMessage());
        }
    }

    @PostMapping("/scheduling/builder/scenarios/{id}/load")
    @AuditsStudentAccess(action = "ran_schedule_seat_loader")
    public String runLoader(
            @PathVariable("id") long id, HttpServletRequest req, HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        try {
            SeatLoadResult result = service.runSeatLoader(ds, userId, id);
            return "redirect:/scheduling/builder/scenarios/" + id + "?notice="
                    + enc("Seat loader placed " + result.placedPrimaryRequests() + "/" + result.totalPrimaryRequests()
                            + " primary requests (" + result.placementRatePct() + "%).");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return "redirect:/scheduling/builder/scenarios/" + id + "?error=" + enc(ex.getMessage());
        }
    }

    @PostMapping("/scheduling/builder/scenarios/{id}/publish")
    @AuditsStudentAccess(action = "published_schedule_scenario")
    public String publish(
            @PathVariable("id") long id,
            @RequestParam("startDate") String startDate,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        try {
            LocalDate parsed = LocalDate.parse(startDate.trim());
            PublishResult result = service.publishScenario(ds, userId, id, parsed);
            return "redirect:/scheduling/builder/scenarios/" + id + "?notice="
                    + enc("Published " + result.sectionsCreated() + " live section(s) and "
                            + result.studentSchedulesCreated() + " student schedule seat(s).");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException | java.time.format.DateTimeParseException ex) {
            return "redirect:/scheduling/builder/scenarios/" + id + "?error=" + enc(ex.getMessage());
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------------

    private TenantDescriptor requireTenant() {
        return TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district"));
    }

    private long requireUserId(HttpServletRequest req) {
        var auth = TemplateSecurity.currentUser();
        if (auth != null && auth.userId() > 0) {
            return auth.userId();
        }
        Object attr = req.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number uid && uid.longValue() > 0) {
            return uid.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign-in required");
    }

    private SchoolScope requireViewScope(DataSource ds, long userId) {
        SchoolScope view = scope.masterViewScope(ds, userId);
        if (view.isNone()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view Master Schedule Builder");
        }
        return view;
    }

    private static List<SchoolOption> filterSchools(List<SchoolOption> all, SchoolScope s) {
        if (s.unrestricted()) {
            return all;
        }
        return all.stream().filter(sc -> s.allows(sc.id())).toList();
    }

    private static String schoolScopeLabel(List<SchoolOption> schools, SchoolScope s) {
        if (s.unrestricted()) {
            return "All schools";
        }
        if (schools.size() == 1) {
            return schools.getFirst().name();
        }
        return schools.size() + " schools";
    }

    private static void populateShell(Model model, TenantDescriptor tenant, HttpServletRequest req, String schoolName) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolName);
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(req));
        String query = req.getQueryString();
        String path = req.getRequestURI() + (query == null || query.isBlank() ? "" : "?" + query);
        model.addAttribute("currentPath", path);
    }

    private static void noStore(HttpServletResponse res) {
        res.setHeader("Cache-Control", "private, no-store");
        res.setHeader("Vary", "Cookie");
    }

    private static String enc(String text) {
        return URLEncoder.encode(text == null ? "" : text, StandardCharsets.UTF_8);
    }
}
