package org.hydrogen.web.discipline;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.discipline.DisciplineAccessService;
import org.hydrogen.domain.discipline.DisciplineBehaviorConfigService;
import org.hydrogen.domain.discipline.DisciplineBehaviorConfigService.AttachableFormOption;
import org.hydrogen.domain.discipline.DisciplineBehaviorConfigService.BehaviorChip;
import org.hydrogen.domain.discipline.DisciplineBehaviorConfigService.FormTriggerRule;
import org.hydrogen.domain.discipline.DisciplineTaxonomy;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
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
 * Admin settings web controller for Behavior Quick-Chips ({@code dbo.discipline_behavior_chips})
 * and conditional Visual Form Designer triggers ({@code dbo.discipline_form_triggers}) at
 * {@code /discipline/settings}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "discipline_behavior_settings")
public class DisciplineBehaviorSettingsController {

    private final TenantPoolManager pools;
    private final DisciplineAccessService access;
    private final SchoolDirectory schools;
    private final DisciplineBehaviorConfigService configService;

    @Autowired
    public DisciplineBehaviorSettingsController(
            TenantPoolManager pools,
            DisciplineAccessService access,
            SchoolDirectory schools,
            ObjectProvider<DisciplineBehaviorConfigService> configServiceProvider) {
        this(
                pools,
                access,
                schools,
                configServiceProvider != null
                        ? configServiceProvider.getIfAvailable(DisciplineBehaviorConfigService::new)
                        : new DisciplineBehaviorConfigService());
    }

    public DisciplineBehaviorSettingsController(
            TenantPoolManager pools,
            DisciplineAccessService access,
            SchoolDirectory schools,
            DisciplineBehaviorConfigService configService) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.schools = Objects.requireNonNull(schools, "schools");
        this.configService = configService != null ? configService : new DisciplineBehaviorConfigService();
    }

    @GetMapping("/discipline/settings")
    @AuditsStudentAccess(action = "viewed_discipline_behavior_settings")
    public String settings(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DisciplineAccessService.DeskAccess deskAccess = requireManageAccess(ds, actor);

        List<SchoolOption> allSchools = schools.active(ds);
        List<SchoolOption> manageableSchools = deskAccess.districtWideManage()
                ? allSchools
                : allSchools.stream().filter(s -> deskAccess.manageableSchoolIds().contains(s.id())).toList();

        List<BehaviorChip> configuredChips = configService.listConfiguredChips(ds, null).stream()
                .filter(c -> deskAccess.districtWideManage()
                        || c.schoolId() == null
                        || deskAccess.manageableSchoolIds().contains(c.schoolId()))
                .toList();
        List<BehaviorChip> defaultChips = DisciplineBehaviorConfigService.defaultChips();

        List<FormTriggerRule> activeTriggers = configService.listActiveTriggers(ds, null).stream()
                .filter(t -> deskAccess.districtWideManage()
                        || t.schoolId() == null
                        || deskAccess.manageableSchoolIds().contains(t.schoolId()))
                .toList();
        List<AttachableFormOption> attachableTemplates = configService.listAttachableTemplates(ds);

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", deskAccess.districtWideManage() ? "All schools" : "Assigned schools");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("districtWideManage", deskAccess.districtWideManage());
        model.addAttribute("manageableSchoolIds", deskAccess.manageableSchoolIds());
        model.addAttribute("schools", manageableSchools);
        model.addAttribute("configuredChips", configuredChips);
        model.addAttribute("defaultChips", defaultChips);
        model.addAttribute("activeTriggers", activeTriggers);
        model.addAttribute("attachableTemplates", attachableTemplates);
        model.addAttribute("behaviors", DisciplineTaxonomy.BEHAVIORS);
        model.addAttribute("locations", DisciplineTaxonomy.LOCATIONS);
        model.addAttribute("severities", DisciplineTaxonomy.SEVERITIES);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "discipline/settings";
    }

    @PostMapping("/discipline/settings/chips")
    @AuditsStudentAccess(action = "created_discipline_behavior_chip")
    public String createChip(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam("severityTier") String severityTier,
            @RequestParam("label") String label,
            @RequestParam("msdsBehaviorCode") String msdsBehaviorCode,
            @RequestParam(name = "sortOrder", defaultValue = "100") int sortOrder,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DisciplineAccessService.DeskAccess deskAccess = requireManageAccess(ds, actor);

        Long cleanSchoolId = schoolId != null && schoolId > 0 ? schoolId : null;
        requireManageScope(deskAccess, cleanSchoolId);

        try {
            configService.createChip(ds, actor, cleanSchoolId, severityTier, label, msdsBehaviorCode, sortOrder);
            redirect.addAttribute("notice", "Quick-chip \"" + label.trim() + "\" added.");
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/discipline/settings";
    }

    @PostMapping("/discipline/settings/chips/{id}/delete")
    @AuditsStudentAccess(action = "deleted_discipline_behavior_chip")
    public String deleteChip(
            @PathVariable("id") long chipId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DisciplineAccessService.DeskAccess deskAccess = requireManageAccess(ds, actor);

        if (!deskAccess.districtWideManage()) {
            configService.listConfiguredChips(ds, null).stream()
                    .filter(c -> c.id() == chipId)
                    .findFirst()
                    .ifPresent(c -> requireManageScope(deskAccess, c.schoolId()));
        }

        configService.deleteChip(ds, actor, chipId);
        redirect.addAttribute("notice", "Quick-chip removed.");
        return "redirect:/discipline/settings";
    }

    @PostMapping("/discipline/settings/triggers")
    @AuditsStudentAccess(action = "created_discipline_form_trigger")
    public String createTrigger(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "templateId", defaultValue = "0") long templateId,
            @RequestParam("triggerKind") String triggerKind,
            @RequestParam(name = "triggerValue", required = false) String triggerValue,
            @RequestParam(name = "requiredOnIntake", defaultValue = "false") boolean requiredOnIntake,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DisciplineAccessService.DeskAccess deskAccess = requireManageAccess(ds, actor);

        Long cleanSchoolId = schoolId != null && schoolId > 0 ? schoolId : null;
        requireManageScope(deskAccess, cleanSchoolId);

        try {
            configService.createTrigger(
                    ds, actor, cleanSchoolId, templateId, triggerKind, triggerValue, requiredOnIntake);
            redirect.addAttribute("notice", "Conditional form trigger saved.");
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/discipline/settings";
    }

    @PostMapping("/discipline/settings/triggers/{id}/delete")
    @AuditsStudentAccess(action = "deleted_discipline_form_trigger")
    public String deleteTrigger(
            @PathVariable("id") long triggerId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DisciplineAccessService.DeskAccess deskAccess = requireManageAccess(ds, actor);

        if (!deskAccess.districtWideManage()) {
            configService.listActiveTriggers(ds, null).stream()
                    .filter(t -> t.id() == triggerId)
                    .findFirst()
                    .ifPresent(t -> requireManageScope(deskAccess, t.schoolId()));
        }

        configService.deleteTrigger(ds, actor, triggerId);
        redirect.addAttribute("notice", "Conditional form trigger removed.");
        return "redirect:/discipline/settings";
    }

    private DisciplineAccessService.DeskAccess requireManageAccess(DataSource ds, long actor) {
        DisciplineAccessService.DeskAccess deskAccess = access.accessFor(ds, actor);
        if (!deskAccess.canManage()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to manage behavior quick-chips and form triggers.");
        }
        return deskAccess;
    }

    private static void requireManageScope(DisciplineAccessService.DeskAccess deskAccess, Long schoolId) {
        if (schoolId == null) {
            if (!deskAccess.districtWideManage()) {
                throw new ResponseStatusException(
                        HttpStatus.FORBIDDEN, "Only district administrators can manage district-wide behavior rules.");
            }
        } else if (!deskAccess.canManageSchool(schoolId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to manage behavior settings for this school.");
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
}
