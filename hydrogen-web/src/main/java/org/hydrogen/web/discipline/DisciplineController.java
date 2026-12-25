package org.hydrogen.web.discipline;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.discipline.DisciplineAccessService;
import org.hydrogen.domain.discipline.DisciplineBehaviorConfigService;
import org.hydrogen.domain.discipline.DisciplineModels.*;
import org.hydrogen.domain.discipline.DisciplineService;
import org.hydrogen.domain.discipline.DisciplineTaxonomy;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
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
 * Web routes for the Discipline &amp; Behavior module ({@code /discipline/**} and
 * {@code /students/{studentId}/discipline}).
 *
 * <p>Every route carries FERPA {@code @AuditsStudentAccess}, enforces {@code Cache-Control: private, no-store},
 * keeps student names out of {@code <title>}, and enforces school/district scope through
 * {@link DisciplineAccessService} and {@link DisciplineService}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "discipline")
public class DisciplineController {

    private final TenantPoolManager pools;
    private final DisciplineService discipline;
    private final DisciplineAccessService access;
    private final StudentService students;
    private final SchoolDirectory schools;
    private final DisciplineBehaviorConfigService behaviorConfig;

    @Autowired
    public DisciplineController(
            TenantPoolManager pools,
            DisciplineService discipline,
            DisciplineAccessService access,
            StudentService students,
            SchoolDirectory schools,
            ObjectProvider<DisciplineBehaviorConfigService> behaviorConfigProvider) {
        this(
                pools,
                discipline,
                access,
                students,
                schools,
                behaviorConfigProvider != null
                        ? behaviorConfigProvider.getIfAvailable(DisciplineBehaviorConfigService::new)
                        : new DisciplineBehaviorConfigService());
    }

    public DisciplineController(
            TenantPoolManager pools,
            DisciplineService discipline,
            DisciplineAccessService access,
            StudentService students,
            SchoolDirectory schools) {
        this(pools, discipline, access, students, schools, new DisciplineBehaviorConfigService());
    }

    public DisciplineController(
            TenantPoolManager pools,
            DisciplineService discipline,
            DisciplineAccessService access,
            StudentService students,
            SchoolDirectory schools,
            DisciplineBehaviorConfigService behaviorConfig) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.discipline = Objects.requireNonNull(discipline, "discipline");
        this.access = Objects.requireNonNull(access, "access");
        this.students = Objects.requireNonNull(students, "students");
        this.schools = Objects.requireNonNull(schools, "schools");
        this.behaviorConfig = behaviorConfig != null ? behaviorConfig : new DisciplineBehaviorConfigService();
    }

    @GetMapping("/discipline")
    @AuditsStudentAccess(action = "viewed_discipline_console")
    public String index(
            @RequestParam(name = "status", required = false) String statusFilter,
            @RequestParam(name = "notice", required = false) String notice,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DisciplineService.DeskView desk;
        try {
            desk = discipline.listDesk(ds, actor, statusFilter);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", desk.access().districtWideView() ? "All schools" : "Assigned schools");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("metrics", desk.metrics());
        model.addAttribute("incidents", desk.incidents());
        model.addAttribute("canManage", desk.access().canManage());
        model.addAttribute("selectedStatus", statusFilter == null ? "" : statusFilter);
        model.addAttribute("statuses", DisciplineTaxonomy.STATUSES);
        model.addAttribute("notice", notice);
        return "discipline/index";
    }

    @GetMapping("/discipline/new")
    @AuditsStudentAccess(action = "viewed_discipline_form")
    public String newForm(
            @RequestParam(name = "studentId", required = false) Long preselectedStudentId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DisciplineAccessService.DeskAccess deskAccess = access.accessFor(ds, actor);
        if (!deskAccess.canManage()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to log discipline incidents");
        }
        populateFormModel(model, tenant, ds, actor, deskAccess, request, preselectedStudentId, null);
        return "discipline/new";
    }

    @PostMapping("/discipline")
    @AuditsStudentAccess(action = "created_discipline_incident")
    public String create(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("primaryStudentId") long primaryStudentId,
            @RequestParam("occurredOn") String occurredOnRaw,
            @RequestParam(name = "occurredTime", required = false) String occurredTime,
            @RequestParam("locationCode") String locationCode,
            @RequestParam("behaviorCode") String behaviorCode,
            @RequestParam("severity") String severity,
            @RequestParam(name = "participantRole", defaultValue = "offender") String participantRole,
            @RequestParam(name = "seclusionUsed", defaultValue = "false") boolean seclusionUsed,
            @RequestParam(name = "restraintUsed", defaultValue = "false") boolean restraintUsed,
            @RequestParam("summary") String summary,
            @RequestParam(name = "alreadyTried", required = false) List<String> alreadyTried,
            @RequestParam(name = "participantNotes", required = false) String participantNotes,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DisciplineAccessService.DeskAccess deskAccess = access.accessFor(ds, actor);
        if (!deskAccess.canManage()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to log discipline incidents");
        }
        try {
            LocalDate occurredOn = parseDate(occurredOnRaw, "Incident date");
            String mergedNotes = mergeAlreadyTried(alreadyTried, participantNotes);
            long incidentId = discipline.createIncident(ds, actor, new CreateIncidentRequest(
                    schoolId, occurredOn, occurredTime, locationCode, behaviorCode, severity,
                    seclusionUsed, restraintUsed, summary, primaryStudentId, participantRole, mergedNotes));
            int formsSaved = behaviorConfig.saveTriggeredIntakeForms(
                    ds, actor, incidentId, schoolId, behaviorCode, locationCode, severity, extractDfParams(request));
            redirect.addAttribute(
                    "notice",
                    formsSaved > 0
                            ? "Incident logged with " + formsSaved + " attached custom "
                                    + (formsSaved == 1 ? "form." : "forms.")
                            : "Incident logged.");
            return "redirect:/discipline/" + incidentId;
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            populateFormModel(model, tenant, ds, actor, deskAccess, request, primaryStudentId, e.getMessage());
            return "discipline/new";
        }
    }

    @GetMapping("/discipline/{id}")
    @AuditsStudentAccess(action = "viewed_discipline_incident")
    public String show(
            @PathVariable("id") long incidentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        IncidentDetail detail;
        try {
            detail = discipline.getIncident(ds, actor, incidentId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        boolean canManage = access.accessFor(ds, actor).canManageSchool(detail.incident().schoolId());
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", detail.incident().schoolName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("detail", detail);
        model.addAttribute("actionStatuses", discipline.listActionStatusesForIncident(ds, incidentId));
        model.addAttribute("canManage", canManage);
        model.addAttribute("actionTypes", DisciplineTaxonomy.ACTION_TYPES);
        model.addAttribute("statuses", DisciplineTaxonomy.STATUSES);
        model.addAttribute("notificationMethods", DisciplineTaxonomy.NOTIFICATION_METHODS);
        model.addAttribute("attachedForms", behaviorConfig.listIncidentForms(ds, incidentId));
        model.addAttribute(
                "attachableTemplates", canManage ? behaviorConfig.listAttachableTemplates(ds) : List.of());
        model.addAttribute("todayIso", SchedulingClock.today().toString());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "discipline/show";
    }

    @PostMapping("/discipline/{id}/forms")
    @AuditsStudentAccess(action = "attached_discipline_custom_form")
    public String attachCustomForm(
            @PathVariable("id") long incidentId,
            @RequestParam(name = "templateId", defaultValue = "0") long templateId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        IncidentDetail detail;
        try {
            detail = discipline.getIncident(ds, actor, incidentId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        if (!access.accessFor(ds, actor).canManageSchool(detail.incident().schoolId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to attach forms to this incident.");
        }
        try {
            behaviorConfig.attachFormToIncident(ds, actor, incidentId, templateId, extractDfParams(request));
            redirect.addAttribute("notice", "Custom form attached to incident.");
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/discipline/" + incidentId;
    }

    @PostMapping("/discipline/{id}/actions")
    @AuditsStudentAccess(action = "recorded_discipline_action")
    public String addAction(
            @PathVariable("id") long incidentId,
            @RequestParam("studentId") long studentId,
            @RequestParam("actionType") String actionType,
            @RequestParam(name = "removalDays", defaultValue = "0.00") String removalDaysRaw,
            @RequestParam(name = "startsOn", required = false) String startsOnRaw,
            @RequestParam(name = "endsOn", required = false) String endsOnRaw,
            @RequestParam(name = "restorativePlan", required = false) String restorativePlan,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            BigDecimal days = parseDecimal(removalDaysRaw, "Removal days");
            LocalDate startsOn = blank(startsOnRaw) ? null : parseDate(startsOnRaw, "Start date");
            LocalDate endsOn = blank(endsOnRaw) ? null : parseDate(endsOnRaw, "End date");
            ActionRow saved = discipline.addAction(ds, actor, new AddActionRequest(
                    incidentId, studentId, actionType, days, startsOn, endsOn, restorativePlan));
            String msg = saved.ideaMdrRequired()
                    ? "Action recorded. IDEA 10-day threshold reached: Manifestation Determination Review flagged."
                    : "Action recorded.";
            redirect.addAttribute("notice", msg);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/discipline/" + incidentId;
    }

    @PostMapping("/discipline/{id}/status")
    @AuditsStudentAccess(action = "updated_discipline_status")
    public String updateStatus(
            @PathVariable("id") long incidentId,
            @RequestParam("status") String status,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            discipline.updateStatus(ds, actor, incidentId, status);
            redirect.addAttribute("notice", "Incident status updated.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/discipline/" + incidentId;
    }

    @PostMapping("/discipline/{id}/participants/{participantId}/notify")
    @AuditsStudentAccess(action = "recorded_discipline_parent_notification")
    public String notifyParent(
            @PathVariable("id") long incidentId,
            @PathVariable("participantId") long participantId,
            @RequestParam("method") String method,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            discipline.markParentNotified(ds, actor, incidentId, participantId, method);
            redirect.addAttribute("notice", "Parent notification recorded.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/discipline/" + incidentId;
    }

    @GetMapping("/students/{studentId}/discipline")
    @AuditsStudentAccess(action = "viewed_student_discipline")
    public String studentTab(
            @PathVariable("studentId") long studentId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        Student student = students.find(ds, studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        StudentDisciplineSummary summary;
        try {
            summary = discipline.getStudentSummary(ds, actor, studentId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        boolean canManage = access.canManageStudent(ds, actor, studentId, student.schoolId());
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("student", student);
        model.addAttribute("summary", summary);
        model.addAttribute("canManage", canManage);
        return "discipline/student_tab";
    }

    private void populateFormModel(
            Model model,
            TenantDescriptor tenant,
            DataSource ds,
            long actor,
            DisciplineAccessService.DeskAccess deskAccess,
            HttpServletRequest request,
            Long preselectedStudentId,
            String error) {
        List<SchoolOption> allSchools = schools.active(ds);
        List<SchoolOption> manageableSchools = deskAccess.districtWideManage()
                ? allSchools
                : allSchools.stream().filter(s -> deskAccess.manageableSchoolIds().contains(s.id())).toList();
        Long activeSchoolId = manageableSchools.size() == 1 ? manageableSchools.getFirst().id() : null;
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", deskAccess.districtWideManage() ? "All schools" : "Assigned schools");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schools", manageableSchools);
        model.addAttribute("students", discipline.listSelectableStudents(ds, actor));
        model.addAttribute("preselectedStudentId", preselectedStudentId);
        model.addAttribute("locations", DisciplineTaxonomy.LOCATIONS);
        model.addAttribute("behaviors", DisciplineTaxonomy.BEHAVIORS);
        model.addAttribute("severities", DisciplineTaxonomy.SEVERITIES);
        model.addAttribute("roles", DisciplineTaxonomy.PARTICIPANT_ROLES);
        model.addAttribute("behaviorChips", behaviorConfig.listEffectiveChips(ds, activeSchoolId));
        model.addAttribute("formTriggers", behaviorConfig.listActiveTriggers(ds, activeSchoolId));
        model.addAttribute(
                "alreadyTriedStrategies", DisciplineBehaviorConfigService.DEFAULT_ALREADY_TRIED_STRATEGIES);
        model.addAttribute("todayIso", SchedulingClock.today().toString());
        model.addAttribute("error", error);
    }

    private static Map<String, String> extractDfParams(HttpServletRequest request) {
        Map<String, String> out = new LinkedHashMap<>();
        request.getParameterMap().forEach((k, values) -> {
            if (k != null && k.startsWith("df_") && values != null && values.length > 0) {
                out.put(k, values[0]);
            }
        });
        return out;
    }

    private static String mergeAlreadyTried(List<String> alreadyTried, String participantNotes) {
        String strategiesLine = null;
        if (alreadyTried != null && !alreadyTried.isEmpty()) {
            List<String> clean = alreadyTried.stream()
                    .filter(s -> s != null && !s.isBlank())
                    .map(String::trim)
                    .distinct()
                    .toList();
            if (!clean.isEmpty()) {
                strategiesLine = "Already tried: " + String.join(", ", clean);
            }
        }
        String typed = blank(participantNotes) ? null : participantNotes.trim();
        if (strategiesLine != null && typed != null) {
            return strategiesLine + "\n" + typed;
        }
        return strategiesLine != null ? strategiesLine : typed;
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
        if (blank(raw)) {
            throw new IllegalArgumentException(field + " is required.");
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(field + " must be a valid YYYY-MM-DD date.");
        }
    }

    private static BigDecimal parseDecimal(String raw, String field) {
        if (blank(raw)) {
            return BigDecimal.ZERO;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 12 || trimmed.indexOf('e') >= 0 || trimmed.indexOf('E') >= 0) {
            throw new IllegalArgumentException(field + " must be a plain decimal number.");
        }
        try {
            return new BigDecimal(trimmed);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(field + " must be a valid decimal number.");
        }
    }
}
