package org.hydrogen.web.portals;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.assets.AssetInventoryService;
import org.hydrogen.domain.cafeteria.CafeteriaEligibilityService;
import org.hydrogen.domain.counseling.CounselingEdpService;
import org.hydrogen.domain.counseling.MtssInterventionService;
import org.hydrogen.domain.fees.FeeLedgerService;
import org.hydrogen.domain.health.HealthNoticeService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedPortalService;
import org.hydrogen.domain.standards.PortalStandardsAndReportCardService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.AccessStatus;
import org.hydrogen.domain.portals.PortalAccessService.PortalHomeView;
import org.hydrogen.domain.portals.PortalAccessService.StudentPortalView;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.hydrogen.domain.portals.WhatIfCalculator;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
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
 * Parent (Family) and Student Portal routes:
 * <ul>
 *   <li>{@code GET /portal}: linked children switcher (with FERPA Age-18 status) or student dashboard</li>
 *   <li>{@code GET /portal/students/{studentId}}: current published grades, assignments, attendance summary,
 *       and stateless What-If calculator form</li>
 *   <li>{@code POST /portal/students/{studentId}/what-if}: pure in-memory What-If grade projection (CSRF-protected,
 *       zero database writes)</li>
 *   <li>{@code POST /portal/students/{studentId}/ferpa-consent}: allows an 18+ student to grant or revoke adult
 *       FERPA portal access for a linked guardian</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/portal")
@AuditsStudentAccess(action = "portal_access")
public class PortalController {

    private static final String HYPOTHETICAL_PREFIX = "hypothetical_";

    private final TenantPoolManager pools;
    private final PortalAccessService portalService;
    private final HealthNoticeService healthNoticeService;
    private final CafeteriaEligibilityService cafeteriaEligibilityService;
    private final FeeLedgerService feeLedgerService;
    private final CounselingEdpService counselingEdpService;
    private final AssetInventoryService assetInventoryService;
    private final PortalStandardsAndReportCardService portalStandardsService;
    private final MtssInterventionService mtssInterventionService;
    private final SpedPortalService spedPortalService;

    @Autowired
    public PortalController(
            TenantPoolManager pools,
            PortalAccessService portalService,
            ObjectProvider<HealthNoticeService> healthNoticeService,
            ObjectProvider<CafeteriaEligibilityService> cafeteriaEligibilityService,
            ObjectProvider<FeeLedgerService> feeLedgerService,
            ObjectProvider<CounselingEdpService> counselingEdpService,
            ObjectProvider<AssetInventoryService> assetInventoryService,
            ObjectProvider<PortalStandardsAndReportCardService> portalStandardsService,
            ObjectProvider<MtssInterventionService> mtssInterventionService,
            ObjectProvider<SpedPortalService> spedPortalService) {
        this.pools = pools;
        this.portalService = portalService;
        this.healthNoticeService = healthNoticeService != null ? healthNoticeService.getIfAvailable() : null;
        this.cafeteriaEligibilityService =
                cafeteriaEligibilityService != null ? cafeteriaEligibilityService.getIfAvailable() : null;
        this.feeLedgerService = feeLedgerService != null ? feeLedgerService.getIfAvailable() : null;
        this.counselingEdpService = counselingEdpService != null ? counselingEdpService.getIfAvailable() : null;
        this.assetInventoryService = assetInventoryService != null ? assetInventoryService.getIfAvailable() : null;
        this.portalStandardsService =
                portalStandardsService != null ? portalStandardsService.getIfAvailable() : null;
        this.mtssInterventionService =
                mtssInterventionService != null ? mtssInterventionService.getIfAvailable() : null;
        this.spedPortalService = spedPortalService != null ? spedPortalService.getIfAvailable() : null;
    }

    public PortalController(
            TenantPoolManager pools,
            PortalAccessService portalService,
            ObjectProvider<HealthNoticeService> healthNoticeService,
            ObjectProvider<CafeteriaEligibilityService> cafeteriaEligibilityService,
            ObjectProvider<FeeLedgerService> feeLedgerService,
            ObjectProvider<CounselingEdpService> counselingEdpService,
            ObjectProvider<AssetInventoryService> assetInventoryService,
            ObjectProvider<PortalStandardsAndReportCardService> portalStandardsService,
            ObjectProvider<MtssInterventionService> mtssInterventionService) {
        this(pools, portalService, healthNoticeService, cafeteriaEligibilityService, feeLedgerService,
                counselingEdpService, assetInventoryService, portalStandardsService, mtssInterventionService, null);
    }

    public PortalController(
            TenantPoolManager pools,
            PortalAccessService portalService,
            ObjectProvider<HealthNoticeService> healthNoticeService) {
        this(pools, portalService, healthNoticeService, null, null, null, null, null, null, null);
    }

    @GetMapping
    @AuditsStudentAccess(action = "viewed_portal_home")
    public ModelAndView index(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        PortalHomeView home = portalService.resolvePortalHome(ds(tenant), actor);
        if (!home.hasAccess()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No active portal access for this account.");
        }

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/portal");
        model.put("home", home);
        return new ModelAndView("portals/index", model);
    }

    @GetMapping("/students/{studentId}")
    @AuditsStudentAccess(action = "viewed_portal_student")
    public ModelAndView showStudent(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "sectionId", required = false) Long sectionId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = ds(tenant);

        AccessDecision decision = portalService.authorizeStudentAccess(dataSource, actor, studentId);
        if (!decision.allowed()) {
            return handleDeniedStudentAccess(request, tenant, studentId, decision);
        }

        StudentPortalView view = portalService
                .loadStudentPortalView(dataSource, actor, studentId, sectionId, Map.of())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));

        Map<String, Object> model = studentModel(request, tenant, view, Map.of(), null);
        attachPortalCards(model, dataSource, actor, studentId);
        return new ModelAndView("portals/student", model);
    }

    @PostMapping("/students/{studentId}/what-if")
    @AuditsStudentAccess(action = "simulated_portal_what_if")
    public ModelAndView projectWhatIf(
            @PathVariable("studentId") long studentId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = ds(tenant);

        AccessDecision decision = portalService.authorizeStudentAccess(dataSource, actor, studentId);
        if (!decision.allowed()) {
            return handleDeniedStudentAccess(request, tenant, studentId, decision);
        }
        if (!decision.canViewGrades()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Grade viewing is disabled for this portal link.");
        }

        Long sectionId = parseOptionalLong(form.get("sectionId"));
        Map<String, String> rawInputs = new LinkedHashMap<>();
        Map<Long, BigDecimal> hypotheticalScores = new LinkedHashMap<>();
        String validationError = null;

        for (Map.Entry<String, String> entry : form.entrySet()) {
            String key = entry.getKey();
            if (!key.startsWith(HYPOTHETICAL_PREFIX)) {
                continue;
            }
            String idPart = key.substring(HYPOTHETICAL_PREFIX.length()).trim();
            Long assignmentId = parseOptionalLong(idPart);
            if (assignmentId == null) {
                continue;
            }
            String value = entry.getValue() == null ? "" : entry.getValue().trim();
            if (value.isEmpty()) {
                continue;
            }
            if (rawInputs.size() >= WhatIfCalculator.MAX_HYPOTHETICAL_ENTRIES) {
                validationError = "Too many hypothetical scores; submit at most "
                        + WhatIfCalculator.MAX_HYPOTHETICAL_ENTRIES + ".";
                break;
            }
            // Echo only a bounded prefix back to the form so a hostile value is never reflected whole.
            rawInputs.put(Long.toString(assignmentId),
                    value.length() > WhatIfCalculator.MAX_HYPOTHETICAL_INPUT_CHARS
                            ? value.substring(0, WhatIfCalculator.MAX_HYPOTHETICAL_INPUT_CHARS)
                            : value);
            try {
                BigDecimal parsed = WhatIfCalculator.parseHypotheticalScore(value);
                if (parsed.compareTo(BigDecimal.ZERO) < 0) {
                    validationError = "Enter non-negative hypothetical point values.";
                } else {
                    hypotheticalScores.put(assignmentId, parsed);
                }
            } catch (IllegalArgumentException | ArithmeticException badNumber) {
                validationError = badNumber.getMessage() == null
                        ? "Enter valid decimal point values (for example 88 or 92.5)."
                        : badNumber.getMessage();
            }
        }

        try {
            Map<Long, BigDecimal> effectiveScores = validationError == null ? hypotheticalScores : Map.of();
            StudentPortalView view = portalService
                    .loadStudentPortalView(dataSource, actor, studentId, sectionId, effectiveScores)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
            HttpStatus status = validationError == null ? HttpStatus.OK : HttpStatus.UNPROCESSABLE_ENTITY;
            Map<String, Object> model = studentModel(request, tenant, view, rawInputs, validationError);
            attachPortalCards(model, dataSource, actor, studentId);
            return new ModelAndView("portals/student", model, status);
        } catch (IllegalArgumentException | ArithmeticException badScore) {
            StudentPortalView fallbackView = portalService
                    .loadStudentPortalView(dataSource, actor, studentId, sectionId, Map.of())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
            Map<String, Object> model = studentModel(request, tenant, fallbackView, rawInputs,
                    badScore instanceof ArithmeticException
                            ? "Enter valid decimal point values (for example 88 or 92.5)."
                            : badScore.getMessage());
            attachPortalCards(model, dataSource, actor, studentId);
            return new ModelAndView("portals/student", model, HttpStatus.UNPROCESSABLE_ENTITY);
        }
    }

    private void attachPortalCards(Map<String, Object> model, DataSource ds, long actor, long studentId) {
        if (healthNoticeService != null) {
            model.put("healthCompliance", healthNoticeService.loadPortalComplianceSummary(ds, studentId));
        }
        if (cafeteriaEligibilityService != null) {
            try {
                model.put("mealBenefitsCard",
                        cafeteriaEligibilityService.loadPortalMealBenefitsCard(ds, actor, studentId));
            } catch (SecurityException ignored) {
                // Omit when not authorized.
            }
        }
        if (feeLedgerService != null) {
            try {
                model.put("feeStudentSummary", feeLedgerService.loadPortalStudentFeeSummary(ds, actor, studentId));
            } catch (SecurityException ignored) {
                // Omit when not authorized.
            }
        }
        if (counselingEdpService != null) {
            try {
                model.put("edpSummary", counselingEdpService.loadPortalEdpSummary(ds, actor, studentId));
            } catch (SecurityException ignored) {
                // Omit when not authorized.
            }
        }
        if (assetInventoryService != null) {
            try {
                model.put("portalAssetsSummary",
                        assetInventoryService.loadParentPortalDevicesSummary(ds, actor, studentId));
            } catch (SecurityException ignored) {
                // Omit when not authorized.
            }
        }
        if (portalStandardsService != null) {
            try {
                model.put("portalReportCards",
                        portalStandardsService.loadReleasedReportCards(ds, actor, studentId));
                model.put("portalStandardsProgress",
                        portalStandardsService.loadStandardsProgress(ds, actor, studentId, null));
            } catch (SecurityException ignored) {
                // Omit when grade viewing or FERPA adult consent blocks portal access.
            }
        }
        if (mtssInterventionService != null) {
            try {
                model.put("iripCard", mtssInterventionService.loadPortalIripCard(ds, actor, studentId));
            } catch (SecurityException ignored) {
                // Omit when not authorized.
            }
        }
        if (spedPortalService != null) {
            try {
                model.put("specialProgramsSummary",
                        spedPortalService.loadSpecialProgramsSummary(ds, actor, studentId));
            } catch (SpedAccessDeniedException | SecurityException ignored) {
                // Omit when not authorized (custody, no_contact, or Age-18 gate).
            }
        }
    }

    @PostMapping("/students/{studentId}/edp/acknowledge")
    @AuditsStudentAccess(action = "acknowledged_portal_edp")
    public ModelAndView acknowledgeEdp(
            @PathVariable("studentId") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = ds(tenant);

        AccessDecision decision = portalService.authorizeStudentAccess(dataSource, actor, studentId);
        if (!decision.allowed()) {
            return handleDeniedStudentAccess(request, tenant, studentId, decision);
        }
        if (counselingEdpService == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Counseling module unavailable");
        }
        counselingEdpService.acknowledgePortalEdpReview(dataSource, actor, studentId);
        RedirectView redirect = new RedirectView(URI.create("/portal/students/" + studentId).toString(), true, false, false);
        redirect.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(redirect);
    }

    @PostMapping("/students/{studentId}/ferpa-consent")
    @AuditsStudentAccess(action = "updated_portal_ferpa_consent")
    public ModelAndView updateFerpaConsent(
            @PathVariable("studentId") long studentId,
            @RequestParam("guardianId") long guardianId,
            @RequestParam("decision") String decisionParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = ds(tenant);

        AccessDecision access = portalService.authorizeStudentAccess(dataSource, actor, studentId);
        if (!access.allowed() || access.viewerRole() != ViewerRole.STUDENT || !access.adultStudent()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Only an adult student aged 18 or older may change FERPA adult consent.");
        }

        if ("grant".equalsIgnoreCase(decisionParam)) {
            portalService.grantAdultFerpaConsent(
                    dataSource, actor, studentId, guardianId, "student_consent", null,
                    "Granted by adult student in Student Portal");
        } else if ("revoke".equalsIgnoreCase(decisionParam)) {
            portalService.revokeAdultFerpaConsent(dataSource, actor, studentId, guardianId);
        } else {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown consent decision.");
        }

        RedirectView redirect = new RedirectView(URI.create("/portal/students/" + studentId).toString(), true, false, false);
        redirect.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(redirect);
    }

    private ModelAndView handleDeniedStudentAccess(
            HttpServletRequest request,
            TenantDescriptor tenant,
            long studentId,
            AccessDecision decision) {
        // A missing student and an unlinked one answer identically (403) so ids cannot be probed for existence.
        if (decision.status() == AccessStatus.AGE_18_CONSENT_REQUIRED) {
            Map<String, Object> model = new LinkedHashMap<>();
            model.put("districtName", tenant.displayName());
            model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            model.put("currentPath", "/portal/students/" + studentId);
            return new ModelAndView("portals/age_18_blocked", model, HttpStatus.FORBIDDEN);
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    private static Map<String, Object> studentModel(
            HttpServletRequest request,
            TenantDescriptor tenant,
            StudentPortalView view,
            Map<String, String> hypotheticalInputs,
            String errorMessage) {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/portal/students/" + view.studentId());
        model.put("view", view);
        model.put("hypotheticalInputs", hypotheticalInputs);
        model.put("errorMessage", errorMessage);
        return model;
    }

    private DataSource ds(TenantDescriptor tenant) {
        return pools.primaryFor(tenant);
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static long requireActor(HttpServletRequest request) {
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private static Long parseOptionalLong(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(value.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
