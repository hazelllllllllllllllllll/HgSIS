package org.hydrogen.web.olr;

import static org.hydrogen.domain.olr.OlrModels.*;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.olr.AnnualDataConfirmationService;
import org.hydrogen.domain.olr.OlrCustomFormService;
import org.hydrogen.domain.olr.PublicOlrService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

/**
 * District admin &amp; registrar controller for Online Registration &amp; Annual Data Confirmation
 * campaign settings ({@code /pre-enrollment/olr-settings}).
 *
 * <p>Requires {@code olr.manage} permission ({@link PublicOlrService#hasManagePermission}) and
 * displays only district campaign settings plus aggregate school-level completion metrics (zero
 * individual student records).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class OlrAdminController {

    private final TenantPoolManager pools;
    private final PublicOlrService publicOlrService;
    private final AnnualDataConfirmationService confirmationService;
    private final OlrCustomFormService customFormService;

    @Autowired
    public OlrAdminController(
            TenantPoolManager pools,
            PublicOlrService publicOlrService,
            AnnualDataConfirmationService confirmationService,
            ObjectProvider<OlrCustomFormService> customFormServiceProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.publicOlrService = Objects.requireNonNull(publicOlrService, "publicOlrService");
        this.confirmationService = Objects.requireNonNull(confirmationService, "confirmationService");
        OlrCustomFormService resolved = customFormServiceProvider != null
                ? customFormServiceProvider.getIfAvailable()
                : null;
        this.customFormService = resolved != null ? resolved : new OlrCustomFormService();
    }

    public OlrAdminController(
            TenantPoolManager pools,
            PublicOlrService publicOlrService,
            AnnualDataConfirmationService confirmationService) {
        this(pools, publicOlrService, confirmationService, null);
    }

    @GetMapping("/pre-enrollment/olr-settings")
    @NonStudentEndpoint(reason = "District Online Registration campaign settings and aggregate school-level completion rollups only; exposes no individual student records.")
    public String showSettings(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest req,
            HttpServletResponse res,
            Model model) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long actorUserId = requireUserId(req);
        requireManagePermission(ds, actorUserId);

        OlrCampaignView campaign = publicOlrService.loadCurrentCampaign(ds);
        List<PublicOlrSchoolOption> allSchools = listAllActiveSchools(ds);
        List<ConfirmationCompletionSummary> summaries =
                confirmationService.listSchoolCompletionSummaries(ds);
        Set<Long> allowedSchoolIdSet = new HashSet<>(campaign.allowedSchoolIds());
        List<OlrAttachableFormTemplate> availableTemplates = customFormService.listAvailableTemplates(ds);
        Map<Long, OlrCampaignFormView> attachedFormsByTemplateId = new LinkedHashMap<>();
        if (campaign.id() > 0) {
            for (OlrCampaignFormView f : customFormService.listCampaignForms(ds, campaign.id())) {
                attachedFormsByTemplateId.put(f.templateId(), f);
            }
        }

        populateShell(model, tenant, req);
        model.addAttribute("campaign", campaign);
        model.addAttribute("allSchools", allSchools);
        model.addAttribute("allowedSchoolIdSet", allowedSchoolIdSet);
        model.addAttribute("availableTemplates", availableTemplates);
        model.addAttribute("attachedFormsByTemplateId", attachedFormsByTemplateId);
        model.addAttribute("summaries", summaries);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "olr/admin_settings";
    }

    @PostMapping("/pre-enrollment/olr-settings")
    @NonStudentEndpoint(reason = "Saves district Online Registration and Annual Data Confirmation campaign settings; touches no individual student records.")
    public String saveSettings(
            @RequestParam(name = "publicOlrEnabled", defaultValue = "false") boolean publicOlrEnabled,
            @RequestParam(name = "allowedSchoolIds", required = false) List<Long> allowedSchoolIds,
            @RequestParam(name = "welcomeMessage", required = false) String welcomeMessage,
            @RequestParam(name = "dataConfirmationEnabled", defaultValue = "false") boolean dataConfirmationEnabled,
            @RequestParam(name = "gateScheduleUntilConfirmed", defaultValue = "false") boolean gateScheduleUntilConfirmed,
            @RequestParam(name = "attachedTemplateIds", required = false) List<Long> attachedTemplateIds,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long actorUserId = requireUserId(req);
        requireManagePermission(ds, actorUserId);

        try {
            OlrCampaignView saved = publicOlrService.saveCampaign(
                    ds,
                    actorUserId,
                    publicOlrEnabled,
                    allowedSchoolIds == null ? List.of() : allowedSchoolIds,
                    welcomeMessage,
                    dataConfirmationEnabled,
                    gateScheduleUntilConfirmed);
            if (saved.id() > 0) {
                List<OlrCampaignFormBinding> bindings = new ArrayList<>();
                if (attachedTemplateIds != null) {
                    int order = 10;
                    for (Long tid : attachedTemplateIds) {
                        if (tid == null || tid <= 0) {
                            continue;
                        }
                        String mode = req.getParameter("cfMode_" + tid);
                        String gradesCsv = req.getParameter("cfGrades_" + tid);
                        boolean inConfirm = "true".equalsIgnoreCase(req.getParameter("cfConfirm_" + tid));
                        bindings.add(new OlrCampaignFormBinding(
                                tid,
                                "required".equalsIgnoreCase(mode) ? "required" : "optional",
                                OlrCustomFormService.parseGradeLevelsCsv(gradesCsv),
                                inConfirm,
                                order));
                        order += 10;
                    }
                }
                customFormService.saveCampaignForms(ds, actorUserId, saved.id(), bindings);
            }
            return "redirect:/pre-enrollment/olr-settings?notice="
                    + enc("We saved your Online Registration campaign settings.");
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return "redirect:/pre-enrollment/olr-settings?error=" + enc(ex.getMessage());
        }
    }

    // ---- helpers ---------------------------------------------------------------------------------------

    private void requireManagePermission(DataSource ds, long actorUserId) {
        if (!publicOlrService.hasManagePermission(ds, actorUserId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Not authorized to manage Online Registration campaign settings.");
        }
    }

    private static List<PublicOlrSchoolOption> listAllActiveSchools(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, name
                        FROM dbo.schools
                        WHERE active = 1
                        ORDER BY name ASC, id ASC
                        """)
                .query((rs, rowNum) -> new PublicOlrSchoolOption(rs.getLong("id"), rs.getString("name")))
                .list();
    }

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

    private static void populateShell(Model model, TenantDescriptor tenant, HttpServletRequest req) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", "All schools");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(req));
        String query = req.getQueryString();
        String path = req.getRequestURI() + (query == null || query.isBlank() ? "" : "?" + query);
        model.addAttribute("currentPath", path);
    }

    private static void noStore(HttpServletResponse res) {
        res.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        res.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static String enc(String text) {
        return URLEncoder.encode(text == null ? "" : text, StandardCharsets.UTF_8);
    }
}
