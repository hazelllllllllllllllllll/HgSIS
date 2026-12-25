package org.hydrogen.web.portals;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.academics.AcademicsAccessDeniedException;
import org.hydrogen.domain.academics.AcademicsModels.PortalCourseRequestView;
import org.hydrogen.domain.academics.AcademicsService;
import org.hydrogen.domain.assessments.AssessmentModels.StudentAssessmentProfile;
import org.hydrogen.domain.assessments.AssessmentRepositoryService;
import org.hydrogen.domain.assets.AssetInventoryService;
import org.hydrogen.domain.assets.AssetModels.ParentPortalDevicesSummary;
import org.hydrogen.domain.cafeteria.CafeteriaAccessService;
import org.hydrogen.domain.cafeteria.CafeteriaEligibilityService;
import org.hydrogen.domain.cafeteria.CafeteriaModels.PortalMealBenefitsCard;
import org.hydrogen.domain.counseling.CounselingEdpService;
import org.hydrogen.domain.counseling.CounselingModels.PortalEdpSummary;
import org.hydrogen.domain.counseling.CounselingPhase2Models.PortalIripCardView;
import org.hydrogen.domain.counseling.MtssInterventionService;
import org.hydrogen.domain.fees.FeeLedgerService;
import org.hydrogen.domain.fees.FeeModels;
import org.hydrogen.domain.fees.FeeModels.PortalStudentFeeSummary;
import org.hydrogen.domain.forms.DigitalFormAssignmentService;
import org.hydrogen.domain.forms.DigitalFormModels.PendingPortalFormItem;
import org.hydrogen.domain.health.HealthNoticeService;
import org.hydrogen.domain.health.HealthNoticeService.PortalHealthComplianceSummary;
import org.hydrogen.domain.lockers.LockerParkingModels.PortalLockerParkingSummary;
import org.hydrogen.domain.lockers.LockerService;
import org.hydrogen.domain.lockers.ParkingPermitService;
import org.hydrogen.domain.olr.AnnualDataConfirmationService;
import org.hydrogen.domain.olr.OlrModels.ConfirmationStudentDraft;
import org.hydrogen.domain.olr.OlrModels.OlrCampaignView;
import org.hydrogen.domain.olr.PublicOlrService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.AccessStatus;
import org.hydrogen.domain.portals.PortalAccessService.CoursePortalSection;
import org.hydrogen.domain.portals.PortalAccessService.PortalHomeView;
import org.hydrogen.domain.portals.PortalAccessService.StudentPortalView;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.hydrogen.domain.portals.WhatIfCalculator;
import org.hydrogen.domain.portals.WhatIfCalculator.AssignmentEntry;
import org.hydrogen.domain.portals.WhatIfCalculator.AssignmentProjection;
import org.hydrogen.domain.registrar.RegistrarDataOpsAccessDeniedException;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.ResidencyChangeRequestRow;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.SubmitResidencyRequestCommand;
import org.hydrogen.domain.registrar.ResidencyChangeService;
import org.hydrogen.domain.sped.SpecialProgramsModels.PortalSpecialProgramsSummary;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedPortalService;
import org.hydrogen.domain.standards.PortalStandardsAndReportCardService;
import org.hydrogen.domain.standards.StandardsPhase2Models.PortalReportCardsWorkspace;
import org.hydrogen.domain.standards.StandardsPhase2Models.PortalStandardsProgressView;
import org.hydrogen.domain.transportation.DailyDismissalModels.PortalDismissalView;
import org.hydrogen.domain.transportation.DailyDismissalService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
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
 * Parent (Family) and Student Portal routes on the dedicated Family &amp; Student Portal chrome and 5-tab architecture:
 * <ul>
 *   <li>{@code GET /portal}: linked children cards (with FERPA Age-18 status) or single-child / student spotlight</li>
 *   <li>{@code GET /portal/students/{studentId}}: Tab 1 Overview (4 status tiles, Needs Your Attention, classes snapshot,
 *       top-5 recent/missing published assignments, today's dismissal strip) — or Tab 2 Academics What-If when
 *       {@code ?sectionId=} is supplied</li>
 *   <li>{@code GET /portal/students/{studentId}/academics}: Tab 2 Classes, What-If grade sandbox, and Career Plan (EDP)</li>
 *   <li>{@code POST /portal/students/{studentId}/what-if}: pure in-memory What-If grade projection (CSRF-protected,
 *       zero database writes)</li>
 *   <li>{@code GET /portal/students/{studentId}/attendance}: Tab 3 Attendance summary &amp; recent days</li>
 *   <li>{@code GET /portal/students/{studentId}/household}: Tab 4 Meals, Fees &amp; Devices hub</li>
 *   <li>{@code GET /portal/students/{studentId}/support}: Tab 5 Health, Reading Support (IRIP), Special Programs &amp;
 *       FERPA Age-18 privacy sharing</li>
 *   <li>{@code POST /portal/students/{studentId}/edp/acknowledge}: annual EDP review acknowledgment</li>
 *   <li>{@code POST /portal/students/{studentId}/ferpa-consent}: adult student FERPA guardian access control</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/portal")
@AuditsStudentAccess(action = "portal_access")
public class PortalController {

    private static final String HYPOTHETICAL_PREFIX = "hypothetical_";
    private static final int MAX_RECENT_ASSIGNMENTS = 5;

    /** One consolidated family action item displayed in the Overview "Needs your attention" card. */
    public record OverviewActionItem(String icon, String label, String actionLabel, String href) {}

    /** One published assignment row shown in the compact Overview "Recent & missing work" feed. */
    public record RecentAssignmentRow(
            long sectionId,
            String courseCode,
            String courseTitle,
            long assignmentId,
            String assignmentTitle,
            LocalDate dueDate,
            BigDecimal actualScore,
            BigDecimal pointsPossible,
            String statusCode) {}

    /** Aggregated academic KPI figures for Overview Tile 1. */
    public record OverviewAcademicStats(BigDecimal averageGradePercent, int courseCount, int totalMissingCount) {}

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
    private final DailyDismissalService dailyDismissalService;
    private final CafeteriaAccessService cafeteriaAccessService;
    private final PortalChromeLoader portalChromeLoader;
    private final ResidencyChangeService residencyChangeService;
    private final AssessmentRepositoryService assessmentRepositoryService;
    private final AcademicsService academicsService;
    private PublicOlrService publicOlrService;
    private AnnualDataConfirmationService annualDataConfirmationService;
    private LockerService lockerService;
    private ParkingPermitService parkingPermitService;
    private DigitalFormAssignmentService digitalFormAssignmentService;

    @Autowired(required = false)
    public void setPublicOlrService(ObjectProvider<PublicOlrService> publicOlrService) {
        this.publicOlrService = publicOlrService != null ? publicOlrService.getIfAvailable() : null;
    }

    @Autowired(required = false)
    public void setAnnualDataConfirmationService(
            ObjectProvider<AnnualDataConfirmationService> annualDataConfirmationService) {
        this.annualDataConfirmationService =
                annualDataConfirmationService != null ? annualDataConfirmationService.getIfAvailable() : null;
    }

    @Autowired(required = false)
    public void setLockerService(ObjectProvider<LockerService> lockerService) {
        this.lockerService = lockerService != null ? lockerService.getIfAvailable() : null;
    }

    @Autowired(required = false)
    public void setParkingPermitService(ObjectProvider<ParkingPermitService> parkingPermitService) {
        this.parkingPermitService = parkingPermitService != null ? parkingPermitService.getIfAvailable() : null;
    }

    @Autowired(required = false)
    public void setDigitalFormAssignmentService(
            ObjectProvider<DigitalFormAssignmentService> digitalFormAssignmentService) {
        this.digitalFormAssignmentService =
                digitalFormAssignmentService != null ? digitalFormAssignmentService.getIfAvailable() : null;
    }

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
            ObjectProvider<SpedPortalService> spedPortalService,
            ObjectProvider<DailyDismissalService> dailyDismissalService,
            ObjectProvider<CafeteriaAccessService> cafeteriaAccessService,
            ObjectProvider<PortalChromeLoader> portalChromeLoader,
            ObjectProvider<ResidencyChangeService> residencyChangeService,
            ObjectProvider<AssessmentRepositoryService> assessmentRepositoryService,
            ObjectProvider<AcademicsService> academicsService) {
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
        this.dailyDismissalService = dailyDismissalService != null ? dailyDismissalService.getIfAvailable() : null;
        this.cafeteriaAccessService = cafeteriaAccessService != null ? cafeteriaAccessService.getIfAvailable() : null;
        PortalChromeLoader resolvedChrome = portalChromeLoader != null ? portalChromeLoader.getIfAvailable() : null;
        this.portalChromeLoader = resolvedChrome != null ? resolvedChrome : new PortalChromeLoader(portalService);
        this.residencyChangeService =
                residencyChangeService != null ? residencyChangeService.getIfAvailable() : null;
        this.assessmentRepositoryService =
                assessmentRepositoryService != null ? assessmentRepositoryService.getIfAvailable() : null;
        this.academicsService = academicsService != null ? academicsService.getIfAvailable() : null;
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
            ObjectProvider<MtssInterventionService> mtssInterventionService,
            ObjectProvider<SpedPortalService> spedPortalService,
            ObjectProvider<DailyDismissalService> dailyDismissalService,
            ObjectProvider<CafeteriaAccessService> cafeteriaAccessService,
            ObjectProvider<PortalChromeLoader> portalChromeLoader,
            ObjectProvider<ResidencyChangeService> residencyChangeService) {
        this(pools, portalService, healthNoticeService, cafeteriaEligibilityService, feeLedgerService,
                counselingEdpService, assetInventoryService, portalStandardsService, mtssInterventionService,
                spedPortalService, dailyDismissalService, cafeteriaAccessService, portalChromeLoader,
                residencyChangeService, null, null);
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
            ObjectProvider<MtssInterventionService> mtssInterventionService,
            ObjectProvider<SpedPortalService> spedPortalService,
            ObjectProvider<DailyDismissalService> dailyDismissalService,
            ObjectProvider<CafeteriaAccessService> cafeteriaAccessService,
            ObjectProvider<PortalChromeLoader> portalChromeLoader) {
        this(pools, portalService, healthNoticeService, cafeteriaEligibilityService, feeLedgerService,
                counselingEdpService, assetInventoryService, portalStandardsService, mtssInterventionService,
                spedPortalService, dailyDismissalService, cafeteriaAccessService, portalChromeLoader, null);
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
            ObjectProvider<MtssInterventionService> mtssInterventionService,
            ObjectProvider<SpedPortalService> spedPortalService) {
        this(pools, portalService, healthNoticeService, cafeteriaEligibilityService, feeLedgerService,
                counselingEdpService, assetInventoryService, portalStandardsService, mtssInterventionService,
                spedPortalService, null, null, null);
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
                counselingEdpService, assetInventoryService, portalStandardsService, mtssInterventionService,
                null, null, null, null);
    }

    public PortalController(
            TenantPoolManager pools,
            PortalAccessService portalService,
            ObjectProvider<HealthNoticeService> healthNoticeService) {
        this(pools, portalService, healthNoticeService, null, null, null, null, null, null, null, null, null, null);
    }

    @GetMapping
    @AuditsStudentAccess(action = "viewed_portal_home")
    public ModelAndView index(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = ds(tenant);
        PortalHomeView home = portalService.resolvePortalHome(dataSource, actor);
        if (!home.hasAccess()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No active portal access for this account.");
        }

        PortalChromeModel portalChrome = portalChromeLoader.fromHome(
                home, null, PortalChromeModel.TAB_HOME, true, true, true, true, 0);

        boolean dataConfirmationEnabled = false;
        boolean dataConfirmationBannerOpen = false;
        int dataConfirmationPendingCount = 0;
        String dataConfirmationSchoolYear = null;
        boolean publicOlrEnabled = false;
        int pendingEnrollmentApplications = 0;
        if (home.primaryRole() != ViewerRole.STUDENT && publicOlrService != null) {
            try {
                OlrCampaignView campaign = publicOlrService.loadCurrentCampaign(dataSource);
                if (campaign != null) {
                    publicOlrEnabled = campaign.publicOlrEnabled();
                    if (campaign.dataConfirmationEnabled() && annualDataConfirmationService != null) {
                        dataConfirmationEnabled = true;
                        dataConfirmationSchoolYear = campaign.schoolYearName();
                        List<ConfirmationStudentDraft> drafts =
                                annualDataConfirmationService.listGuardianStudentsForConfirmation(dataSource, actor);
                        int unconfirmed = 0;
                        for (ConfirmationStudentDraft draft : drafts) {
                            if (draft.status() == null
                                    || AnnualDataConfirmationService.STATUS_PENDING.equalsIgnoreCase(draft.status())) {
                                unconfirmed++;
                            }
                        }
                        dataConfirmationPendingCount = unconfirmed;
                        dataConfirmationBannerOpen = unconfirmed > 0;
                    }
                }
                for (var pkt : publicOlrService.listGuardianSubmittedPackets(dataSource, actor)) {
                    if ("submitted".equalsIgnoreCase(pkt.status()) || "info_requested".equalsIgnoreCase(pkt.status())) {
                        pendingEnrollmentApplications++;
                    }
                }
            } catch (RuntimeException ignored) {
                // Omit annual data confirmation / enrollment banners when unavailable.
            }
        }

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/portal");
        model.put("home", home);
        model.put("portalChrome", portalChrome);
        model.put("feesEnabled", feeLedgerService != null);
        model.put("dataConfirmationEnabled", dataConfirmationEnabled);
        model.put("dataConfirmationBannerOpen", dataConfirmationBannerOpen);
        model.put("dataConfirmationPendingCount", dataConfirmationPendingCount);
        model.put("dataConfirmationSchoolYear", dataConfirmationSchoolYear);
        model.put("publicOlrEnabled", publicOlrEnabled);
        model.put("pendingEnrollmentApplications", pendingEnrollmentApplications);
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

        // Backward-compatible deep link: ?sectionId= opens the Academics What-If sandbox directly.
        if (sectionId != null) {
            return renderAcademicsView(
                    request, tenant, dataSource, actor, studentId, sectionId, "classes",
                    Map.of(), null, HttpStatus.OK);
        }

        StudentPortalView view = portalService
                .loadStudentPortalView(dataSource, actor, studentId, null, Map.of())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));

        Map<String, Object> model = studentModel(
                request, tenant, view, "/portal/students/" + studentId, Map.of(), null);
        PortalCards cards = loadPortalCards(dataSource, actor, studentId);
        cards.putInto(model);

        OverviewAcademicStats academicStats = computeAcademicStats(view);
        List<RecentAssignmentRow> recentAssignments = computeRecentAssignments(view);
        boolean scheduleGated = isScheduleGated(dataSource, actor, view);
        List<PendingPortalFormItem> pendingDigitalForms = loadPendingDigitalForms(dataSource, view);
        List<OverviewActionItem> baseActions = computeActionItems(view, cards, academicStats, pendingDigitalForms);
        List<OverviewActionItem> actionItems;
        if (scheduleGated) {
            List<OverviewActionItem> combined = new ArrayList<>(baseActions.size() + 1);
            combined.add(new OverviewActionItem(
                    "verified",
                    "Complete your annual data confirmation to view this year's schedule",
                    "Complete confirmation",
                    "/portal/confirm?studentId=" + studentId));
            combined.addAll(baseActions);
            actionItems = List.copyOf(combined);
        } else {
            actionItems = baseActions;
        }
        int supportPendingCount = countSupportPending(view, cards);

        PortalChromeModel portalChrome = buildChrome(
                dataSource, actor, view, cards, PortalChromeModel.TAB_OVERVIEW, supportPendingCount);

        model.put("portalChrome", portalChrome);
        model.put("academicStats", academicStats);
        model.put("recentAssignments", recentAssignments);
        model.put("actionItems", actionItems);
        model.put("pendingDigitalForms", pendingDigitalForms);
        model.put("scheduleGated", scheduleGated);
        return new ModelAndView("portals/student", model);
    }

    @GetMapping("/students/{studentId}/academics")
    @AuditsStudentAccess(action = "viewed_portal_academics")
    public ModelAndView showAcademics(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "sectionId", required = false) Long sectionId,
            @RequestParam(name = "sub", required = false, defaultValue = "classes") String sub,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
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

        String normalizedSub = "edp".equalsIgnoreCase(sub) ? "edp" : "classes";
        return renderAcademicsView(
                request, tenant, dataSource, actor, studentId, sectionId, normalizedSub,
                Map.of(), null, sanitizePortalMessage(notice), sanitizePortalMessage(error), HttpStatus.OK);
    }

    @PostMapping("/students/{studentId}/course-requests")
    @AuditsStudentAccess(action = "submitted_portal_course_request")
    public ModelAndView submitPortalCourseRequest(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "courseId") long courseId,
            @RequestParam(name = "priority", defaultValue = "primary") String priority,
            @RequestParam(name = "notes", required = false) String notes,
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
        if (academicsService == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Course request service unavailable.");
        }

        try {
            academicsService.submitPortalCourseRequest(
                    dataSource,
                    actor,
                    studentId,
                    courseId,
                    priority,
                    notes == null || notes.isBlank() ? null : notes.trim());
        } catch (AcademicsAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            String msg = ex.getMessage() == null || ex.getMessage().isBlank()
                    ? "Unable to save course request."
                    : ex.getMessage().trim();
            if (msg.length() > 200) {
                msg = msg.substring(0, 200);
            }
            RedirectView errRedirect = new RedirectView(
                    "/portal/students/" + studentId + "/academics?error="
                            + URLEncoder.encode(msg, StandardCharsets.UTF_8),
                    true, false, false);
            errRedirect.setStatusCode(HttpStatus.SEE_OTHER);
            return new ModelAndView(errRedirect);
        }

        RedirectView redirect = new RedirectView(
                "/portal/students/" + studentId + "/academics?notice=Course+request+saved.",
                true, false, false);
        redirect.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(redirect);
    }

    @PostMapping("/students/{studentId}/course-requests/{requestId}/withdraw")
    @AuditsStudentAccess(action = "withdrew_portal_course_request")
    public ModelAndView withdrawPortalCourseRequest(
            @PathVariable("studentId") long studentId,
            @PathVariable("requestId") long requestId,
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
        if (academicsService == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Course request service unavailable.");
        }

        try {
            academicsService.withdrawPortalCourseRequest(dataSource, actor, studentId, requestId);
        } catch (AcademicsAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            String msg = ex.getMessage() == null || ex.getMessage().isBlank()
                    ? "Unable to remove course request."
                    : ex.getMessage().trim();
            if (msg.length() > 200) {
                msg = msg.substring(0, 200);
            }
            RedirectView errRedirect = new RedirectView(
                    "/portal/students/" + studentId + "/academics?error="
                            + URLEncoder.encode(msg, StandardCharsets.UTF_8),
                    true, false, false);
            errRedirect.setStatusCode(HttpStatus.SEE_OTHER);
            return new ModelAndView(errRedirect);
        }

        RedirectView redirect = new RedirectView(
                "/portal/students/" + studentId + "/academics?notice=Course+request+removed.",
                true, false, false);
        redirect.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(redirect);
    }

    @GetMapping("/students/{studentId}/attendance")
    @AuditsStudentAccess(action = "viewed_portal_attendance")
    public ModelAndView showAttendance(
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

        StudentPortalView view = portalService
                .loadStudentPortalView(dataSource, actor, studentId, null, Map.of())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));

        PortalCards cards = loadPortalCards(dataSource, actor, studentId);
        Map<String, Object> model = studentModel(
                request, tenant, view, "/portal/students/" + studentId + "/attendance", Map.of(), null);
        model.put("dismissalSummary", cards.dismissalSummary());
        model.put("portalChrome", buildChrome(
                dataSource, actor, view, cards, PortalChromeModel.TAB_ATTENDANCE, countSupportPending(view, cards)));
        return new ModelAndView("portals/attendance", model);
    }

    @GetMapping("/students/{studentId}/household")
    @AuditsStudentAccess(action = "viewed_portal_household")
    public ModelAndView showHousehold(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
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
                .loadStudentPortalView(dataSource, actor, studentId, null, Map.of())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));

        PortalCards cards = loadPortalCards(dataSource, actor, studentId);
        boolean cafeteriaPosEnabled = false;
        if (cafeteriaAccessService != null) {
            try {
                cafeteriaPosEnabled = cafeteriaAccessService.isModuleEnabled(dataSource)
                        && cafeteriaAccessService.isPosEnabled(dataSource);
            } catch (RuntimeException ignored) {
                cafeteriaPosEnabled = false;
            }
        }
        List<ResidencyChangeRequestRow> residencyRequests = List.of();
        if (residencyChangeService != null) {
            try {
                residencyRequests = residencyChangeService.listForStudent(dataSource, studentId);
            } catch (RuntimeException ignored) {
                residencyRequests = List.of();
            }
        }

        Map<String, Object> model = studentModel(
                request, tenant, view, "/portal/students/" + studentId + "/household", Map.of(), null);
        model.put("mealBenefitsCard", cards.mealBenefitsCard());
        model.put("feeStudentSummary", cards.feeStudentSummary());
        model.put("portalAssetsSummary", cards.portalAssetsSummary());
        model.put("portalLockerParkingSummary", cards.portalLockerParkingSummary());
        model.put("cafeteriaPosEnabled", cafeteriaPosEnabled);
        model.put("residencyRequests", residencyRequests);
        model.put("residencyEnabled", residencyChangeService != null);
        model.put("notice", sanitizePortalMessage(notice));
        model.put("error", sanitizePortalMessage(error));
        model.put("portalChrome", buildChrome(
                dataSource, actor, view, cards, PortalChromeModel.TAB_HOUSEHOLD, countSupportPending(view, cards)));
        return new ModelAndView("portals/household", model);
    }

    @PostMapping("/students/{studentId}/residency-request")
    @AuditsStudentAccess(action = "submitted_portal_residency_request")
    public ModelAndView submitResidencyRequest(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "streetLine1", defaultValue = "") String streetLine1,
            @RequestParam(name = "streetLine2", required = false) String streetLine2,
            @RequestParam(name = "city", defaultValue = "") String city,
            @RequestParam(name = "stateCode", defaultValue = "MI") String stateCode,
            @RequestParam(name = "postalCode", defaultValue = "") String postalCode,
            @RequestParam(name = "effectiveDate", required = false) String effectiveDateRaw,
            @RequestParam(name = "note", required = false) String note,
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
        if (decision.viewerRole() == ViewerRole.STUDENT && !decision.adultStudent()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "A parent or guardian must submit home address updates for minor students.");
        }
        if (residencyChangeService == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Residency update service unavailable.");
        }

        LocalDate effectiveDate = null;
        if (effectiveDateRaw != null && !effectiveDateRaw.isBlank()) {
            try {
                effectiveDate = LocalDate.parse(effectiveDateRaw.trim());
            } catch (DateTimeParseException badDate) {
                RedirectView errRedirect = new RedirectView(
                        "/portal/students/" + studentId
                                + "/household?error=Enter+a+valid+effective+date+in+YYYY-MM-DD+format.",
                        true, false, false);
                errRedirect.setStatusCode(HttpStatus.SEE_OTHER);
                return new ModelAndView(errRedirect);
            }
        }

        try {
            SubmitResidencyRequestCommand cmd = new SubmitResidencyRequestCommand(
                    streetLine1 == null ? "" : streetLine1.trim(),
                    streetLine2 == null || streetLine2.isBlank() ? null : streetLine2.trim(),
                    city == null ? "" : city.trim(),
                    stateCode == null || stateCode.isBlank() ? "MI" : stateCode.trim().toUpperCase(Locale.ROOT),
                    postalCode == null ? "" : postalCode.trim(),
                    effectiveDate,
                    note == null || note.isBlank() ? null : note.trim());
            residencyChangeService.submitRequest(dataSource, actor, studentId, cmd);
        } catch (RegistrarDataOpsAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            String msg = ex.getMessage() == null || ex.getMessage().isBlank()
                    ? "Please complete all required home address fields."
                    : ex.getMessage().trim();
            if (msg.length() > 200) {
                msg = msg.substring(0, 200);
            }
            RedirectView errRedirect = new RedirectView(
                    "/portal/students/" + studentId + "/household?error="
                            + URLEncoder.encode(msg, StandardCharsets.UTF_8),
                    true, false, false);
            errRedirect.setStatusCode(HttpStatus.SEE_OTHER);
            return new ModelAndView(errRedirect);
        }

        RedirectView redirect = new RedirectView(
                "/portal/students/" + studentId
                        + "/household?notice=Address+change+request+submitted+for+registrar+review.",
                true, false, false);
        redirect.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(redirect);
    }

    @GetMapping("/students/{studentId}/support")
    @AuditsStudentAccess(action = "viewed_portal_support")
    public ModelAndView showSupport(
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

        StudentPortalView view = portalService
                .loadStudentPortalView(dataSource, actor, studentId, null, Map.of())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));

        PortalCards cards = loadPortalCards(dataSource, actor, studentId);
        Map<String, Object> model = studentModel(
                request, tenant, view, "/portal/students/" + studentId + "/support", Map.of(), null);
        model.put("healthCompliance", cards.healthCompliance());
        model.put("iripCard", cards.iripCard());
        model.put("specialProgramsSummary", cards.specialProgramsSummary());
        model.put("portalChrome", buildChrome(
                dataSource, actor, view, cards, PortalChromeModel.TAB_SUPPORT, countSupportPending(view, cards)));
        return new ModelAndView("portals/support", model);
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
            return buildAcademicsModelAndView(
                    request, tenant, dataSource, actor, view, "classes", rawInputs, validationError, status);
        } catch (IllegalArgumentException | ArithmeticException badScore) {
            StudentPortalView fallbackView = portalService
                    .loadStudentPortalView(dataSource, actor, studentId, sectionId, Map.of())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
            String msg = badScore instanceof ArithmeticException
                    ? "Enter valid decimal point values (for example 88 or 92.5)."
                    : badScore.getMessage();
            return buildAcademicsModelAndView(
                    request, tenant, dataSource, actor, fallbackView, "classes", rawInputs, msg,
                    HttpStatus.UNPROCESSABLE_ENTITY);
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
        RedirectView redirect = new RedirectView(
                URI.create("/portal/students/" + studentId + "/academics?sub=edp").toString(), true, false, false);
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

        RedirectView redirect = new RedirectView(
                URI.create("/portal/students/" + studentId + "/support").toString(), true, false, false);
        redirect.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(redirect);
    }

    // ---- Internal View Assembly Helpers -----------------------------------------------------------------

    private ModelAndView renderAcademicsView(
            HttpServletRequest request,
            TenantDescriptor tenant,
            DataSource dataSource,
            long actor,
            long studentId,
            Long sectionId,
            String subTab,
            Map<String, String> hypotheticalInputs,
            String errorMessage,
            HttpStatus status) {
        return renderAcademicsView(
                request, tenant, dataSource, actor, studentId, sectionId, subTab,
                hypotheticalInputs, errorMessage, null, null, status);
    }

    private ModelAndView renderAcademicsView(
            HttpServletRequest request,
            TenantDescriptor tenant,
            DataSource dataSource,
            long actor,
            long studentId,
            Long sectionId,
            String subTab,
            Map<String, String> hypotheticalInputs,
            String errorMessage,
            String notice,
            String error,
            HttpStatus status) {
        StudentPortalView view = portalService
                .loadStudentPortalView(dataSource, actor, studentId, sectionId, Map.of())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
        return buildAcademicsModelAndView(
                request, tenant, dataSource, actor, view, subTab, hypotheticalInputs, errorMessage, notice, error, status);
    }

    private ModelAndView buildAcademicsModelAndView(
            HttpServletRequest request,
            TenantDescriptor tenant,
            DataSource dataSource,
            long actor,
            StudentPortalView view,
            String subTab,
            Map<String, String> hypotheticalInputs,
            String errorMessage,
            HttpStatus status) {
        return buildAcademicsModelAndView(
                request, tenant, dataSource, actor, view, subTab, hypotheticalInputs, errorMessage, null, null, status);
    }

    private ModelAndView buildAcademicsModelAndView(
            HttpServletRequest request,
            TenantDescriptor tenant,
            DataSource dataSource,
            long actor,
            StudentPortalView view,
            String subTab,
            Map<String, String> hypotheticalInputs,
            String errorMessage,
            String notice,
            String error,
            HttpStatus status) {
        PortalCards cards = loadPortalCards(dataSource, actor, view.studentId());
        StudentAssessmentProfile assessmentProfile = null;
        if (assessmentRepositoryService != null) {
            try {
                assessmentProfile = assessmentRepositoryService.loadPortalAssessmentProfile(dataSource, view.studentId());
            } catch (RuntimeException ignored) {
                assessmentProfile = null;
            }
        }
        PortalCourseRequestView courseRequestView = null;
        if (academicsService != null) {
            try {
                courseRequestView = academicsService.loadPortalCourseRequests(dataSource, view.studentId());
            } catch (RuntimeException ignored) {
                courseRequestView = null;
            }
        }
        String path = "/portal/students/" + view.studentId() + "/academics";
        Map<String, Object> model = studentModel(request, tenant, view, path, hypotheticalInputs, errorMessage);
        model.put("subTab", subTab);
        model.put("edpSummary", cards.edpSummary());
        model.put("portalReportCards", cards.portalReportCards());
        model.put("portalStandardsProgress", cards.portalStandardsProgress());
        model.put("assessmentProfile", assessmentProfile);
        model.put("courseRequestView", courseRequestView);
        model.put("scheduleGated", isScheduleGated(dataSource, actor, view));
        model.put("notice", notice);
        model.put("error", error);
        model.put("portalChrome", buildChrome(
                dataSource, actor, view, cards, PortalChromeModel.TAB_ACADEMICS, countSupportPending(view, cards)));
        return new ModelAndView("portals/academics", model, status);
    }

    private boolean isScheduleGated(DataSource dataSource, long actor, StudentPortalView view) {
        if (annualDataConfirmationService == null || view.access().viewerRole() == ViewerRole.STUDENT) {
            return false;
        }
        try {
            return annualDataConfirmationService.isScheduleGatedForGuardian(dataSource, actor, view.studentId());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private record PortalCards(
            PortalHealthComplianceSummary healthCompliance,
            PortalMealBenefitsCard mealBenefitsCard,
            PortalStudentFeeSummary feeStudentSummary,
            PortalEdpSummary edpSummary,
            ParentPortalDevicesSummary portalAssetsSummary,
            PortalReportCardsWorkspace portalReportCards,
            PortalStandardsProgressView portalStandardsProgress,
            PortalIripCardView iripCard,
            PortalSpecialProgramsSummary specialProgramsSummary,
            PortalDismissalView dismissalSummary,
            PortalLockerParkingSummary portalLockerParkingSummary) {

        void putInto(Map<String, Object> model) {
            if (healthCompliance != null) model.put("healthCompliance", healthCompliance);
            if (mealBenefitsCard != null) model.put("mealBenefitsCard", mealBenefitsCard);
            if (feeStudentSummary != null) model.put("feeStudentSummary", feeStudentSummary);
            if (edpSummary != null) model.put("edpSummary", edpSummary);
            if (portalAssetsSummary != null) model.put("portalAssetsSummary", portalAssetsSummary);
            if (portalReportCards != null) model.put("portalReportCards", portalReportCards);
            if (portalStandardsProgress != null) model.put("portalStandardsProgress", portalStandardsProgress);
            if (iripCard != null) model.put("iripCard", iripCard);
            if (specialProgramsSummary != null) model.put("specialProgramsSummary", specialProgramsSummary);
            if (dismissalSummary != null) model.put("dismissalSummary", dismissalSummary);
            if (portalLockerParkingSummary != null) {
                model.put("portalLockerParkingSummary", portalLockerParkingSummary);
            }
        }
    }

    private PortalCards loadPortalCards(DataSource ds, long actor, long studentId) {
        PortalHealthComplianceSummary health = null;
        if (healthNoticeService != null) {
            try {
                health = healthNoticeService.loadPortalComplianceSummary(ds, studentId);
            } catch (RuntimeException ignored) {
                // Omit when unavailable.
            }
        }
        PortalMealBenefitsCard meal = null;
        if (cafeteriaEligibilityService != null) {
            try {
                meal = cafeteriaEligibilityService.loadPortalMealBenefitsCard(ds, actor, studentId);
            } catch (SecurityException ignored) {
                // Omit when not authorized.
            }
        }
        PortalStudentFeeSummary fees = null;
        if (feeLedgerService != null) {
            try {
                fees = feeLedgerService.loadPortalStudentFeeSummary(ds, actor, studentId);
            } catch (SecurityException ignored) {
                // Omit when not authorized.
            }
        }
        PortalEdpSummary edp = null;
        if (counselingEdpService != null) {
            try {
                edp = counselingEdpService.loadPortalEdpSummary(ds, actor, studentId);
            } catch (SecurityException ignored) {
                // Omit when not authorized.
            }
        }
        ParentPortalDevicesSummary assets = null;
        if (assetInventoryService != null) {
            try {
                assets = assetInventoryService.loadParentPortalDevicesSummary(ds, actor, studentId);
            } catch (SecurityException ignored) {
                // Omit when not authorized.
            }
        }
        PortalReportCardsWorkspace reportCards = null;
        PortalStandardsProgressView standards = null;
        if (portalStandardsService != null) {
            try {
                reportCards = portalStandardsService.loadReleasedReportCards(ds, actor, studentId);
                standards = portalStandardsService.loadStandardsProgress(ds, actor, studentId, null);
            } catch (SecurityException ignored) {
                // Omit when grade viewing or FERPA adult consent blocks portal access.
            }
        }
        PortalIripCardView irip = null;
        if (mtssInterventionService != null) {
            try {
                irip = mtssInterventionService.loadPortalIripCard(ds, actor, studentId);
            } catch (SecurityException ignored) {
                // Omit when not authorized.
            }
        }
        PortalSpecialProgramsSummary sped = null;
        if (spedPortalService != null) {
            try {
                sped = spedPortalService.loadSpecialProgramsSummary(ds, actor, studentId);
            } catch (SpedAccessDeniedException | SecurityException ignored) {
                // Omit when not authorized (custody, no_contact, or Age-18 gate).
            }
        }
        PortalDismissalView dismissal = null;
        if (dailyDismissalService != null) {
            try {
                dismissal = dailyDismissalService.loadPortalDismissal(ds, actor, studentId);
            } catch (SecurityException | IllegalArgumentException ignored) {
                // Omit when transportation/dismissal is disabled or unavailable.
            }
        }
        PortalLockerParkingSummary lockerParking = null;
        if (lockerService != null) {
            try {
                lockerParking = lockerService.loadPortalSummary(ds, actor, studentId);
            } catch (RuntimeException ignored) {
                // Omit when unauthorized (FERPA Age-18) or unavailable.
            }
        } else if (parkingPermitService != null) {
            try {
                lockerParking = parkingPermitService.loadPortalSummary(ds, actor, studentId);
            } catch (RuntimeException ignored) {
                // Omit when unauthorized (FERPA Age-18) or unavailable.
            }
        }
        return new PortalCards(
                health, meal, fees, edp, assets, reportCards, standards, irip, sped, dismissal, lockerParking);
    }

    private PortalChromeModel buildChrome(
            DataSource ds,
            long actor,
            StudentPortalView view,
            PortalCards cards,
            String activeTab,
            int supportPendingCount) {
        boolean showAcademics = view.access().canViewGrades()
                || (cards.edpSummary() != null && cards.edpSummary().moduleEnabled() && cards.edpSummary().edpRequiredForGrade())
                || cards.portalReportCards() != null;
        boolean showAttendance = view.access().canViewAttendance() || cards.dismissalSummary() != null;
        boolean anyHouseholdServiceWired = cafeteriaEligibilityService != null
                || feeLedgerService != null
                || assetInventoryService != null;
        boolean showHousehold = !anyHouseholdServiceWired
                || residencyChangeService != null
                || (cards.mealBenefitsCard() != null && cards.mealBenefitsCard().moduleEnabled())
                || (cards.feeStudentSummary() != null && cards.feeStudentSummary().moduleEnabled() && cards.feeStudentSummary().allowed())
                || (cards.portalAssetsSummary() != null && cards.portalAssetsSummary().moduleEnabled() && cards.portalAssetsSummary().allowed())
                || (cards.portalLockerParkingSummary() != null && cards.portalLockerParkingSummary().hasContent());
        return portalChromeLoader.load(
                ds, actor, view.studentId(), activeTab,
                showAcademics, showAttendance, showHousehold, true, supportPendingCount);
    }

    private static OverviewAcademicStats computeAcademicStats(StudentPortalView view) {
        if (!view.access().canViewGrades() || view.courses().isEmpty()) {
            return new OverviewAcademicStats(null, 0, 0);
        }
        BigDecimal sum = BigDecimal.ZERO;
        int gradedCourses = 0;
        int totalMissing = 0;
        for (CoursePortalSection c : view.courses()) {
            if (c.displayCurrentPercentage() != null) {
                sum = sum.add(c.displayCurrentPercentage());
                gradedCourses++;
            }
            if (c.projection() != null && c.projection().current() != null) {
                totalMissing += c.projection().current().missingCount();
            }
        }
        BigDecimal avg = gradedCourses > 0
                ? sum.divide(BigDecimal.valueOf(gradedCourses), 2, RoundingMode.HALF_UP)
                : null;
        return new OverviewAcademicStats(avg, view.courses().size(), totalMissing);
    }

    private static List<RecentAssignmentRow> computeRecentAssignments(StudentPortalView view) {
        if (!view.access().canViewGrades() || view.courses().isEmpty()) {
            return List.of();
        }
        List<RecentAssignmentRow> all = new ArrayList<>();
        for (CoursePortalSection course : view.courses()) {
            if (course.projection() == null) {
                continue;
            }
            for (AssignmentProjection proj : course.projection().assignments()) {
                AssignmentEntry a = proj.assignment();
                all.add(new RecentAssignmentRow(
                        course.sectionId(),
                        course.courseCode(),
                        course.courseTitle(),
                        a.assignmentId(),
                        a.title(),
                        a.dueDate(),
                        a.actualScore(),
                        a.pointsPossible(),
                        a.statusCode()));
            }
        }
        // Prioritize missing items first, then most recent due date / newest assignment id.
        all.sort(Comparator
                .comparing((RecentAssignmentRow r) -> !"missing".equalsIgnoreCase(r.statusCode()))
                .thenComparing(RecentAssignmentRow::dueDate, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(Comparator.comparingLong(RecentAssignmentRow::assignmentId).reversed()));
        return all.size() <= MAX_RECENT_ASSIGNMENTS
                ? List.copyOf(all)
                : List.copyOf(all.subList(0, MAX_RECENT_ASSIGNMENTS));
    }

    private List<PendingPortalFormItem> loadPendingDigitalForms(DataSource dataSource, StudentPortalView view) {
        if (digitalFormAssignmentService == null || view == null || view.access() == null) {
            return List.of();
        }
        try {
            String role = view.access().viewerRole() == ViewerRole.STUDENT ? "student" : "guardian";
            return digitalFormAssignmentService.listPendingActionItemsForStudent(
                    dataSource, view.studentId(), role);
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    private static List<OverviewActionItem> computeActionItems(
            StudentPortalView view, PortalCards cards, OverviewAcademicStats academicStats) {
        return computeActionItems(view, cards, academicStats, List.of());
    }

    private static List<OverviewActionItem> computeActionItems(
            StudentPortalView view,
            PortalCards cards,
            OverviewAcademicStats academicStats,
            List<PendingPortalFormItem> pendingDigitalForms) {
        long sid = view.studentId();
        List<OverviewActionItem> items = new ArrayList<>();

        if (pendingDigitalForms != null && !pendingDigitalForms.isEmpty()) {
            if (pendingDigitalForms.size() == 1) {
                PendingPortalFormItem form = pendingDigitalForms.getFirst();
                String prefix = form.overdue() ? "Overdue digital form: " : "Digital form needs your signature: ";
                items.add(new OverviewActionItem(
                        "assignment",
                        prefix + form.title(),
                        "Review & sign",
                        form.href()));
            } else {
                long overdueCount = pendingDigitalForms.stream().filter(PendingPortalFormItem::overdue).count();
                String suffix = overdueCount > 0 ? " (" + overdueCount + " overdue)" : "";
                items.add(new OverviewActionItem(
                        "assignment",
                        pendingDigitalForms.size() + " digital forms need your signature" + suffix,
                        "Review & sign forms",
                        "/portal/students/" + sid + "/forms"));
            }
        }

        PortalSpecialProgramsSummary sped = cards.specialProgramsSummary();
        if (sped != null && hasSpecialProgramsContent(sped)) {
            if (sped.viewerCanSignConsent() || !sped.upcomingMeetings().isEmpty()) {
                items.add(new OverviewActionItem(
                        "accessibility_new",
                        sped.viewerCanSignConsent()
                                ? "Special programs plan, notices, and consent options available"
                                : "Upcoming special programs meeting scheduled",
                        "Open special programs",
                        "/portal/students/" + sid + "/special-programs"));
            }
        }

        PortalHealthComplianceSummary health = cards.healthCompliance();
        if (health != null && health.moduleEnabled()) {
            boolean missingVaccines = !health.missingVaccineGroups().isEmpty();
            boolean missingScreenings = health.kindergartenScreeningRequired() && !health.missingScreenings().isEmpty();
            if (missingVaccines || missingScreenings) {
                items.add(new OverviewActionItem(
                        "warning",
                        "Immunization or school health screening update needed",
                        "View health requirements",
                        "/portal/students/" + sid + "/support#pt-health"));
            }
        }

        PortalEdpSummary edp = cards.edpSummary();
        if (edp != null && edp.moduleEnabled() && edp.edpRequiredForGrade() && edp.allowPortalAck()) {
            items.add(new OverviewActionItem(
                    "school",
                    "Annual Educational Development Plan (EDP) is ready to review",
                    "Review & acknowledge EDP",
                    "/portal/students/" + sid + "/academics?sub=edp"));
        }

        if (view.access().canViewGrades() && academicStats.totalMissingCount() > 0) {
            int count = academicStats.totalMissingCount();
            items.add(new OverviewActionItem(
                    "warning",
                    count + (count == 1 ? " missing assignment posted" : " missing assignments posted"),
                    "See missing work",
                    "/portal/students/" + sid + "/academics"));
        }

        PortalStudentFeeSummary fees = cards.feeStudentSummary();
        if (fees != null && fees.moduleEnabled() && fees.allowed() && fees.currentBalance().signum() > 0) {
            items.add(new OverviewActionItem(
                    "payments",
                    "Open school fee balance of " + FeeModels.formatUsd(fees.currentBalance()),
                    "Pay online",
                    "/portal/fees"));
        }

        PortalMealBenefitsCard meal = cards.mealBenefitsCard();
        if (meal != null && meal.moduleEnabled() && meal.actionNeeded()) {
            items.add(new OverviewActionItem(
                    "shopping_bag",
                    "Meal benefits update: " + meal.statusLabel(),
                    "Open meal benefits",
                    "/portal/cafeteria/students/" + sid));
        }

        PortalDismissalView dismissal = cards.dismissalSummary();
        if (dismissal != null && dismissal.cutoff() != null
                && dismissal.cutoff().approachingCutoff() && !dismissal.cutoff().pastCutoff()) {
            items.add(new OverviewActionItem(
                    "schedule",
                    "Dismissal changes close in " + dismissal.cutoff().minutesRemaining() + " minutes",
                    "Check today's dismissal",
                    "/portal/students/" + sid + "/dismissal"));
        }

        if (view.access().viewerRole() == ViewerRole.STUDENT
                && view.access().adultStudent()
                && !view.guardianConsents().isEmpty()
                && view.guardianConsents().stream().noneMatch(g -> g.adultConsentGranted())) {
            items.add(new OverviewActionItem(
                    "lock",
                    "Adult student privacy is active — manage family portal access",
                    "Manage family access",
                    "/portal/students/" + sid + "/support#pt-ferpa"));
        }

        return List.copyOf(items);
    }

    private static int countSupportPending(StudentPortalView view, PortalCards cards) {
        int count = 0;
        PortalHealthComplianceSummary health = cards.healthCompliance();
        if (health != null && health.moduleEnabled()) {
            if (!health.missingVaccineGroups().isEmpty()
                    || (health.kindergartenScreeningRequired() && !health.missingScreenings().isEmpty())) {
                count++;
            }
        }
        PortalSpecialProgramsSummary sped = cards.specialProgramsSummary();
        if (sped != null && !sped.upcomingMeetings().isEmpty()) {
            count++;
        }
        if (view.access().viewerRole() == ViewerRole.STUDENT
                && view.access().adultStudent()
                && !view.guardianConsents().isEmpty()
                && view.guardianConsents().stream().noneMatch(g -> g.adultConsentGranted())) {
            count++;
        }
        return count;
    }

    public static boolean hasSpecialProgramsContent(PortalSpecialProgramsSummary summary) {
        return summary != null && (!summary.activePlans().isEmpty()
                || !summary.finalizedPwns().isEmpty()
                || !summary.upcomingMeetings().isEmpty()
                || !summary.consentSignatures().isEmpty());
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
            String currentPath,
            Map<String, String> hypotheticalInputs,
            String errorMessage) {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", currentPath);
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

    private static String sanitizePortalMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() > 240 ? trimmed.substring(0, 240) : trimmed;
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
