package org.hydrogen.web.cafeteria;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.cafeteria.CafeteriaAccessService;
import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess;
import org.hydrogen.domain.cafeteria.CafeteriaCepService;
import org.hydrogen.domain.cafeteria.CafeteriaEligibilityService;
import org.hydrogen.domain.cafeteria.CafeteriaModels.*;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.portals.PortalChromeLoader;
import org.hydrogen.web.portals.PortalChromeModel;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Web controller for Cafeteria POS &amp; Child Nutrition Phase 1 ({@code /cafeteria/**},
 * {@code /students/{id}/cafeteria/**}, and {@code /portal/cafeteria/students/{studentId}/**}).
 *
 * <p>Enforces FERPA access logging ({@link AuditsStudentAccess} / {@link NonStudentEndpoint}),
 * {@code Cache-Control: private, no-store}, {@code Vary: Cookie}, zero student names in {@code <title>},
 * server-rendered Privacy Blur, strict USDA 7 CFR 245.6 Tier-3 confidentiality, and zero overt
 * identification on Parent Portal Meal Benefits cards.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class CafeteriaController {

    private static final long MAX_DIRECT_CERT_BYTES = 4 * 1024 * 1024;

    private final TenantPoolManager pools;
    private final CafeteriaAccessService access;
    private final CafeteriaEligibilityService eligibility;
    private final CafeteriaCepService cepService;
    private final StudentService students;
    private final SchoolDirectory schools;
    private final PortalChromeLoader portalChromeLoader;

    @Autowired
    public CafeteriaController(
            TenantPoolManager pools,
            CafeteriaAccessService access,
            CafeteriaEligibilityService eligibility,
            CafeteriaCepService cepService,
            StudentService students,
            SchoolDirectory schools,
            ObjectProvider<PortalChromeLoader> portalChromeLoaderProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.eligibility = Objects.requireNonNull(eligibility, "eligibility");
        this.cepService = Objects.requireNonNull(cepService, "cepService");
        this.students = Objects.requireNonNull(students, "students");
        this.schools = Objects.requireNonNull(schools, "schools");
        this.portalChromeLoader = portalChromeLoaderProvider != null ? portalChromeLoaderProvider.getIfAvailable() : null;
    }

    public CafeteriaController(
            TenantPoolManager pools,
            CafeteriaAccessService access,
            CafeteriaEligibilityService eligibility,
            CafeteriaCepService cepService,
            StudentService students,
            SchoolDirectory schools) {
        this(pools, access, eligibility, cepService, students, schools, null);
    }

    // ---- Role-Smart Landing (/cafeteria) ---------------------------------------------------------------

    @GetMapping("/cafeteria")
    @NonStudentEndpoint(reason = "Role-smart cafeteria module landing redirect; returns no student records.")
    public String landing(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cafeteria module is disabled.");
        }
        if (desk.posEnabled() && desk.canOperatePos() && !desk.canViewEligibilityConfidential()) {
            return "redirect:/cafeteria/pos";
        }
        if (desk.posEnabled() && desk.canOperatePos() && desk.canViewEligibilityConfidential()) {
            return "redirect:/cafeteria/pos";
        }
        if (desk.canViewEligibilityConfidential()) {
            return "redirect:/cafeteria/eligibility";
        }
        if (desk.posEnabled() && desk.canClaimsAndGl()) {
            return "redirect:/cafeteria/claims";
        }
        if (desk.posEnabled() && desk.canViewAccounts()) {
            return "redirect:/cafeteria/accounts";
        }
        if (desk.canCepAudit()) {
            return "redirect:/cafeteria/eligibility/cep";
        }
        if (desk.canManageSettings()) {
            return "redirect:/cafeteria/settings";
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for Cafeteria screens.");
    }

    // ---- Eligibility Desk (/cafeteria/eligibility) -----------------------------------------------------

    @GetMapping("/cafeteria/eligibility")
    @AuditsStudentAccess(action = "viewed_cafeteria_eligibility_desk")
    public String eligibilityDesk(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccessFor(ds, actor);

        // A cep_audit-only user (e.g., pupil_accountant) lands directly on aggregate CEP.
        if (desk.moduleEnabled() && !desk.canViewEligibilityConfidential() && desk.canCepAudit()) {
            return "redirect:/cafeteria/eligibility/cep";
        }

        EligibilityDeskDashboard dashboard;
        try {
            dashboard = eligibility.loadEligibilityDesk(ds, actor);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        populateCommonModel(model, tenant, ds, desk, request);
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "cafeteria/eligibility_desk";
    }

    // ---- Direct Certification & Sibling Extensions -----------------------------------------------------

    @GetMapping("/cafeteria/eligibility/direct-cert")
    @AuditsStudentAccess(action = "viewed_cafeteria_direct_cert")
    public String directCert(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccessFor(ds, actor);
        DirectCertPageView page;
        try {
            page = eligibility.loadDirectCertPage(ds, actor);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        populateCommonModel(model, tenant, ds, desk, request);
        model.addAttribute("page", page);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "cafeteria/direct_cert";
    }

    @PostMapping("/cafeteria/eligibility/direct-cert/import")
    @AuditsStudentAccess(action = "imported_cafeteria_direct_cert")
    public String importDirectCert(
            @RequestParam("file") MultipartFile file,
            @RequestParam(name = "checkpointCode", defaultValue = "boy") String checkpointCode,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        if (file == null || file.isEmpty()) {
            redirect.addAttribute("error", "Choose a CEPI direct certification CSV file to upload.");
            return "redirect:/cafeteria/eligibility/direct-cert";
        }
        if (file.getSize() > MAX_DIRECT_CERT_BYTES) {
            redirect.addAttribute("error", "Direct certification file exceeds the 4 MB limit.");
            return "redirect:/cafeteria/eligibility/direct-cert";
        }
        try {
            DirectCertImportResult res = eligibility.importDirectCertCsv(
                    ds, tenant.slug(), actor, checkpointCode, file.getOriginalFilename(), file.getBytes());
            redirect.addAttribute("notice",
                    "Imported " + res.totalRows() + " row(s): " + res.exactMatches() + " exact match(es), "
                            + res.nearMatches() + " near-match(es), " + res.siblingExtensionsApplied()
                            + " sibling extension(s) applied.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IOException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/eligibility/direct-cert";
    }

    @PostMapping("/cafeteria/eligibility/direct-cert/rows/{id}/confirm")
    @AuditsStudentAccess(action = "confirmed_cafeteria_direct_cert_match")
    public String confirmNearMatch(
            @PathVariable("id") long rowId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        try {
            int extended = eligibility.resolveNearMatch(ds, actor, rowId, true);
            redirect.addAttribute("notice", "Near-match confirmed (" + extended + " sibling extension(s) applied).");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/eligibility/direct-cert";
    }

    @PostMapping("/cafeteria/eligibility/direct-cert/rows/{id}/reject")
    @AuditsStudentAccess(action = "rejected_cafeteria_direct_cert_match")
    public String rejectNearMatch(
            @PathVariable("id") long rowId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        try {
            eligibility.resolveNearMatch(ds, actor, rowId, false);
            redirect.addAttribute("notice", "Near-match marked as not a match.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/eligibility/direct-cert";
    }

    @PostMapping("/cafeteria/eligibility/direct-cert/siblings/apply")
    @AuditsStudentAccess(action = "applied_cafeteria_sibling_extensions")
    public String applySiblingExtensions(
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        try {
            int count = eligibility.applyPendingSiblingExtensions(ds, actor);
            redirect.addAttribute("notice", "Applied " + count + " household sibling extension(s).");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        return "redirect:/cafeteria/eligibility/direct-cert";
    }

    // ---- Household Applications Queue & Review ---------------------------------------------------------

    @GetMapping("/cafeteria/eligibility/applications")
    @AuditsStudentAccess(action = "viewed_cafeteria_applications")
    public String applications(
            @RequestParam(name = "status", required = false, defaultValue = "") String status,
            @RequestParam(name = "formType", required = false, defaultValue = "") String formType,
            @RequestParam(name = "q", required = false, defaultValue = "") String query,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccessFor(ds, actor);

        List<ApplicationSummary> apps;
        EligibilityDeskDashboard dash;
        try {
            apps = eligibility.listApplications(ds, actor, status, formType, query);
            dash = eligibility.loadEligibilityDesk(ds, actor);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        populateCommonModel(model, tenant, ds, desk, request);
        model.addAttribute("schoolYearName", dash.schoolYearName());
        model.addAttribute("applications", apps);
        model.addAttribute("statusFilter", status);
        model.addAttribute("formTypeFilter", formType);
        model.addAttribute("searchQuery", query);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "cafeteria/applications";
    }

    @GetMapping("/cafeteria/eligibility/applications/new")
    @AuditsStudentAccess(action = "viewed_cafeteria_application_form")
    public String newApplicationForm(
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled() || !desk.canManageEligibility()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to enter paper meal applications.");
        }
        EligibilityDeskDashboard dash = eligibility.loadEligibilityDesk(ds, actor);
        populateCommonModel(model, tenant, ds, desk, request);
        model.addAttribute("schoolYearName", dash.schoolYearName());
        model.addAttribute("error", error);
        return "cafeteria/application_new";
    }

    @PostMapping("/cafeteria/eligibility/applications")
    @AuditsStudentAccess(action = "created_cafeteria_application")
    public String createPaperApplication(
            @RequestParam(name = "formType", defaultValue = "nslp_frl") String formType,
            @RequestParam("householdDisplayLabel") String householdDisplayLabel,
            @RequestParam(name = "householdSize", defaultValue = "4") int householdSize,
            @RequestParam("studentIds") String studentIdsRaw,
            @RequestParam(name = "signerName", required = false) String signerName,
            @RequestParam(name = "lastFourSsn", required = false) String lastFourSsn,
            @RequestParam(name = "categoricalProgram", required = false) String categoricalProgram,
            @RequestParam(name = "categoricalCaseNumber", required = false) String categoricalCaseNumber,
            @RequestParam(name = "incomeDollars", defaultValue = "0.00") String incomeDollarsRaw,
            @RequestParam(name = "incomeFrequency", defaultValue = "monthly") String incomeFrequency,
            @RequestParam(name = "householdNotes", required = false) String householdNotes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        try {
            List<Long> stuIds = parseIdList(studentIdsRaw);
            int incomeCents = parseDollarsToCents(incomeDollarsRaw);
            List<IncomeLine> incomes = incomeCents > 0
                    ? List.of(new IncomeLine(signerName == null || signerName.isBlank() ? "Adult member" : signerName.trim(),
                            incomeCents, incomeFrequency))
                    : List.of();
            long appId = eligibility.submitApplication(ds, tenant.slug(), actor, new SubmitApplicationRequest(
                    0L, formType, null, householdDisplayLabel, "paper_desk", "en", householdSize,
                    stuIds, signerName, lastFourSsn, categoricalProgram, categoricalCaseNumber,
                    signerName == null || signerName.isBlank() ? List.of() : List.of(signerName.trim()),
                    incomes, householdNotes));
            redirect.addAttribute("notice", "Application encrypted and saved.");
            return "redirect:/cafeteria/eligibility/applications/" + appId;
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
            return "redirect:/cafeteria/eligibility/applications/new";
        }
    }

    @GetMapping("/cafeteria/eligibility/applications/{id}")
    @AuditsStudentAccess(action = "viewed_cafeteria_eligibility")
    public String applicationDetail(
            @PathVariable("id") long applicationId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccessFor(ds, actor);

        ApplicationDetail detail;
        EligibilityDeskDashboard dash;
        try {
            detail = eligibility.loadApplicationDetail(ds, tenant.slug(), actor, applicationId);
            dash = eligibility.loadEligibilityDesk(ds, actor);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }

        populateCommonModel(model, tenant, ds, desk, request);
        model.addAttribute("schoolYearName", dash.schoolYearName());
        model.addAttribute("detail", detail);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "cafeteria/application_detail";
    }

    @PostMapping("/cafeteria/eligibility/applications/{id}/decision")
    @AuditsStudentAccess(action = "edited_cafeteria_eligibility")
    public String decideApplication(
            @PathVariable("id") long applicationId,
            @RequestParam(name = "decisionStatus", defaultValue = "pending") String decisionStatus,
            @RequestParam(name = "saveIncomplete", defaultValue = "false") boolean saveIncomplete,
            @RequestParam(name = "reviewerNote", required = false) String reviewerNote,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        String finalDecision = saveIncomplete ? "incomplete" : decisionStatus;
        try {
            eligibility.reviewApplication(ds, actor, applicationId,
                    new ReviewApplicationRequest(finalDecision, reviewerNote));
            redirect.addAttribute("notice", "Application decision recorded prospectively.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/eligibility/applications/" + applicationId;
    }

    @GetMapping("/cafeteria/eligibility/applications/{id}/notice.pdf")
    @AuditsStudentAccess(action = "downloaded_cafeteria_determination_pdf")
    public ResponseEntity<byte[]> applicationNoticePdf(
            @PathVariable("id") long applicationId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        byte[] pdf;
        try {
            pdf = eligibility.renderApplicationDeterminationNoticePdf(ds, actor, tenant.displayName(), applicationId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        return pdfResponse(pdf, "determination-notice-" + applicationId + ".pdf");
    }

    // ---- 30-Operating-Day Carryover Monitor ------------------------------------------------------------

    @GetMapping("/cafeteria/eligibility/carryover")
    @AuditsStudentAccess(action = "viewed_cafeteria_carryover")
    public String carryover(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccessFor(ds, actor);
        CarryoverDashboard dash;
        try {
            dash = eligibility.loadCarryoverMonitor(ds, actor, null);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        populateCommonModel(model, tenant, ds, desk, request);
        model.addAttribute("dashboard", dash);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "cafeteria/carryover";
    }

    @PostMapping("/cafeteria/eligibility/carryover/expire")
    @AuditsStudentAccess(action = "expired_cafeteria_carryover")
    public String expireCarryovers(
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        try {
            int count = eligibility.expireElapsedCarryovers(ds, actor, null);
            redirect.addAttribute("notice", "Transitioned " + count + " expired carryover record(s) to paid.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        return "redirect:/cafeteria/eligibility/carryover";
    }

    // ---- 3% Federal Verification Workbench & FNS-742 ---------------------------------------------------

    @GetMapping("/cafeteria/eligibility/verification")
    @AuditsStudentAccess(action = "viewed_cafeteria_verification")
    public String verification(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccessFor(ds, actor);
        VerificationDashboard dash;
        try {
            dash = eligibility.loadVerificationDashboard(ds, actor, null);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        populateCommonModel(model, tenant, ds, desk, request);
        model.addAttribute("dashboard", dash);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "cafeteria/verification";
    }

    @PostMapping("/cafeteria/eligibility/verification/draw")
    @AuditsStudentAccess(action = "drew_cafeteria_verification_sample")
    public String drawVerificationSample(
            @RequestParam(name = "samplingMethod", defaultValue = "standard_3pct_error_prone") String samplingMethod,
            @RequestParam(name = "seed", defaultValue = "20261001") long seed,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        try {
            var res = eligibility.drawVerificationSample(ds, actor, null, samplingMethod, seed);
            redirect.addAttribute("notice",
                    "Selected " + res.selectedCases().size() + " case(s) from pool of " + res.poolSize() + ".");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/eligibility/verification";
    }

    @PostMapping("/cafeteria/verification/{caseId}/follow-up")
    @AuditsStudentAccess(action = "recorded_cafeteria_verification_followup")
    public String recordVerificationFollowUp(
            @PathVariable("caseId") long caseId,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        try {
            eligibility.recordVerificationFollowUp(ds, actor, caseId, notes);
            redirect.addAttribute("notice", "Follow-up contact recorded for verification case.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/eligibility/verification";
    }

    @PostMapping("/cafeteria/verification/{caseId}/adverse-notice")
    @AuditsStudentAccess(action = "sent_cafeteria_verification_adverse_notice")
    public String sendVerificationAdverseNotice(
            @PathVariable("caseId") long caseId,
            @RequestParam(name = "noticeSentOn", required = false) String noticeSentOnRaw,
            @RequestParam(name = "effectiveOn", required = false) String effectiveOnRaw,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        try {
            LocalDate sentOn = parseOptionalDate(noticeSentOnRaw, "Adverse notice sent date");
            LocalDate effOn = parseOptionalDate(effectiveOnRaw, "Adverse effective date");
            eligibility.sendVerificationAdverseNotice(ds, actor, caseId, sentOn, effOn, notes);
            redirect.addAttribute("notice", "10-calendar-day advance adverse-action notice recorded.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/eligibility/verification";
    }

    @PostMapping("/cafeteria/verification/{caseId}/resolve")
    @AuditsStudentAccess(action = "resolved_cafeteria_verification_case")
    public String resolveVerificationCase(
            @PathVariable("caseId") long caseId,
            @RequestParam(name = "finalResult") String finalResult,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        try {
            eligibility.resolveVerificationCase(ds, actor, caseId, finalResult, notes);
            redirect.addAttribute("notice", "Verification case resolved prospectively.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/eligibility/verification";
    }

    private static LocalDate parseOptionalDate(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(fieldName + " must be formatted as YYYY-MM-DD.");
        }
    }

    @GetMapping("/cafeteria/eligibility/verification/fns742.csv")
    @NonStudentEndpoint(reason = "Aggregate FNS-742 verification summary CSV with zero student identifiers.")
    public ResponseEntity<byte[]> exportFns742Csv(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        Fns742Summary fns;
        try {
            fns = eligibility.buildFns742Summary(ds, actor, null);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        String csv = "school_year,sampling_method,total_selected,verified_no_change,free_to_reduced,free_to_paid,"
                + "reduced_to_free,reduced_to_paid,terminated_no_response,still_pending\n"
                + fns.schoolYearName() + "," + fns.samplingMethod() + "," + fns.totalSelected() + ","
                + fns.verifiedNoChange() + "," + fns.changedFreeToReduced() + "," + fns.changedFreeToPaid() + ","
                + fns.changedReducedToFree() + "," + fns.changedReducedToPaid() + ","
                + fns.terminatedNoResponse() + "," + fns.stillPending() + "\n";
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename("fns-742-summary.csv", StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.parseMediaType("text/csv; charset=utf-8"))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }

    // ---- CEP ISP x 1.6 Calculator & Grouping Simulator -------------------------------------------------

    @GetMapping("/cafeteria/eligibility/cep")
    @NonStudentEndpoint(reason = "Aggregate building CEP ISP percentages with small-cell suppression; zero student PII.")
    public String cepCalculator(
            @RequestParam(name = "groupSchoolId", required = false) List<Long> groupSchoolIds,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccessFor(ds, actor);

        CepDashboard dashboard;
        CepSimulationView simulation = null;
        Set<Long> selectedIds = groupSchoolIds == null ? Set.of() : Set.copyOf(groupSchoolIds);
        try {
            dashboard = cepService.loadCepDashboard(ds, actor, null);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        if (!selectedIds.isEmpty()) {
            try {
                simulation = cepService.simulateGroup(ds, actor, null, "Simulated CEP group", selectedIds);
            } catch (SecurityException e) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
            } catch (IllegalArgumentException e) {
                // Keep page renderable if an invalid school id was submitted.
            }
        }

        populateCommonModel(model, tenant, ds, desk, request);
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("simulation", simulation);
        model.addAttribute("selectedSchoolIds", selectedIds);
        return "cafeteria/cep";
    }

    // ---- Settings & Fund 25 Mode (/cafeteria/settings) -------------------------------------------------

    @GetMapping("/cafeteria/settings")
    @NonStudentEndpoint(reason = "District and school Fund 25 cafeteria configuration; zero student data.")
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
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled() || !desk.canManageSettings()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to manage cafeteria settings.");
        }
        populateCommonModel(model, tenant, ds, desk, request);
        model.addAttribute("settings", eligibility.loadDistrictSettings(ds, actor));
        model.addAttribute("schools", eligibility.listSchoolSettings(ds, actor));
        model.addAttribute("glMappings", eligibility.listGlMappings(ds, actor));
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "cafeteria/settings";
    }

    @PostMapping("/cafeteria/settings/district")
    @NonStudentEndpoint(reason = "Updates district cafeteria deployment mode and Fund 25 settings; zero student data.")
    public String saveDistrictSettings(
            @RequestParam(name = "posEnabled", defaultValue = "true") boolean posEnabled,
            @RequestParam(name = "stateUniversalFreeMeals", defaultValue = "false") boolean stateUniversalFreeMeals,
            @RequestParam(name = "fund25Code", defaultValue = "25") String fund25Code,
            @RequestParam(name = "allowReimbursableNegative", defaultValue = "false") boolean allowReimbursableNegative,
            @RequestParam(name = "autoAddReimbursableOnScan", defaultValue = "false") boolean autoAddReimbursableOnScan,
            @RequestParam(name = "pinScope", defaultValue = "school") String pinScope,
            @RequestParam(name = "retentionFiscalYears", defaultValue = "3") int retentionFiscalYears,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        try {
            DistrictSettings current = eligibility.loadDistrictSettings(ds, actor);
            eligibility.updateDistrictSettings(ds, actor, new UpdateDistrictSettingsRequest(
                    posEnabled, stateUniversalFreeMeals, fund25Code, allowReimbursableNegative,
                    current.blockAlacarteBelowCents(), current.lowBalanceThresholdCents(),
                    current.shiftVarianceAlertCents(), autoAddReimbursableOnScan, pinScope, retentionFiscalYears));
            redirect.addAttribute("notice", "District cafeteria settings saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/settings";
    }

    @PostMapping("/cafeteria/settings/school/{schoolId}")
    @NonStudentEndpoint(reason = "Updates school meal program mode and attendance factor; zero student data.")
    public String saveSchoolSettings(
            @PathVariable("schoolId") long schoolId,
            @RequestParam(name = "mealProgramMode", defaultValue = "standard_nslp") String mealProgramMode,
            @RequestParam(name = "cepGroupCode", required = false) String cepGroupCode,
            @RequestParam(name = "classroomLunchCountEnabled", defaultValue = "false") boolean classroomLunchCountEnabled,
            @RequestParam(name = "lunchCountCutoffTime", defaultValue = "09:15") String cutoffRaw,
            @RequestParam(name = "attendanceFactorPct", defaultValue = "93.00") BigDecimal attendanceFactorPct,
            @RequestParam(name = "breakfastEnabled", defaultValue = "true") boolean breakfastEnabled,
            @RequestParam(name = "lunchEnabled", defaultValue = "true") boolean lunchEnabled,
            @RequestParam(name = "snackEnabled", defaultValue = "false") boolean snackEnabled,
            @RequestParam(name = "supperEnabled", defaultValue = "false") boolean supperEnabled,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        try {
            eligibility.updateSchoolSettings(ds, actor, new UpdateSchoolSettingsRequest(
                    schoolId, mealProgramMode, cepGroupCode, classroomLunchCountEnabled,
                    parseTime(cutoffRaw), attendanceFactorPct,
                    breakfastEnabled, lunchEnabled, snackEnabled, supperEnabled));
            redirect.addAttribute("notice", "School meal program settings saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/settings";
    }

    // ---- Student Profile Cafeteria Pivot (/students/{id}/cafeteria) ------------------------------------

    @GetMapping("/students/{id}/cafeteria")
    @AuditsStudentAccess(action = "viewed_student_cafeteria_profile")
    public String studentCafeteria(
            @PathVariable("id") long studentId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        StudentCafeteriaProfile profile;
        try {
            profile = eligibility.loadStudentCafeteriaProfile(ds, actor, studentId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        Student student = students.find(ds, studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found."));

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("student", student);
        model.addAttribute("profile", profile);
        return "cafeteria/student";
    }

    @GetMapping("/students/{id}/cafeteria/notice.pdf")
    @AuditsStudentAccess(action = "downloaded_cafeteria_determination_pdf")
    public ResponseEntity<byte[]> studentDeterminationNoticePdf(
            @PathVariable("id") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        byte[] pdf;
        try {
            pdf = eligibility.renderStudentDeterminationNoticePdf(ds, actor, tenant.displayName(), studentId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        return pdfResponse(pdf, "student-" + studentId + "-determination-notice.pdf");
    }

    // ---- Read-Only Parent Portal Meal Benefits Card (ZERO Overt Identification!) -----------------------

    @GetMapping("/portal/cafeteria/students/{studentId}")
    @AuditsStudentAccess(action = "viewed_portal_meal_benefits")
    public String portalMealBenefits(
            @PathVariable("studentId") long studentId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        PortalMealBenefitsCard card;
        try {
            card = eligibility.loadPortalMealBenefitsCard(ds, actor, studentId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        if (!card.moduleEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Meal benefits module is not enabled.");
        }
        Student student = students.find(ds, studentId).orElse(null);
        String schoolName = student != null ? student.schoolName() : tenant.displayName();
        String studentDisplayName = student != null ? student.firstName() + " " + student.lastName() : null;
        PortalChromeModel portalChrome = portalChromeLoader != null
                ? portalChromeLoader.load(ds, actor, studentId, PortalChromeModel.TAB_HOUSEHOLD)
                : null;
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolName);
        model.addAttribute("studentDisplayName", studentDisplayName);
        model.addAttribute("gradeLevel", student != null ? student.gradeLevel() : null);
        model.addAttribute("sisId", student != null ? student.sisId() : null);
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("card", card);
        model.addAttribute("portalChrome", portalChrome);
        return "cafeteria/portal_benefits";
    }

    @GetMapping("/portal/cafeteria/students/{studentId}/notice.pdf")
    @AuditsStudentAccess(action = "downloaded_portal_determination_pdf")
    public ResponseEntity<byte[]> portalDeterminationNoticePdf(
            @PathVariable("studentId") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        byte[] pdf;
        try {
            pdf = eligibility.renderPortalDeterminationNoticePdf(ds, actor, tenant.displayName(), studentId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        return pdfResponse(pdf, "meal-benefits-decision-" + studentId + ".pdf");
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private void populateCommonModel(
            Model model, TenantDescriptor tenant, DataSource ds, DeskAccess desk, HttpServletRequest request) {
        List<SchoolOption> visible = schools.active(ds).stream()
                .filter(s -> desk.allowsSchool(s.id()))
                .toList();
        String schoolHeader = desk.districtWide() || visible.size() != 1
                ? "All schools" : visible.getFirst().name();
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolHeader);
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("deskAccess", desk);
    }

    private DataSource currentDataSource() {
        return pools.primaryFor(TenantContext.requireCurrent());
    }

    private static long requireActor(HttpServletRequest request) {
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Long id && id > 0) {
            return id;
        }
        var current = TemplateSecurity.currentUser();
        if (current != null && current.userId() > 0) {
            return current.userId();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign-in required.");
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static ResponseEntity<byte[]> pdfResponse(byte[] pdf, String fileName) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline().filename(fileName, StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.APPLICATION_PDF)
                .body(pdf);
    }

    private static String requestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri == null ? "/cafeteria" : uri;
    }

    private static List<Long> parseIdList(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("At least one student ID is required.");
        }
        Set<Long> ids = new LinkedHashSet<>();
        for (String part : raw.split("[,\\s]+")) {
            if (!part.isBlank()) {
                ids.add(Long.parseLong(part.trim()));
            }
        }
        if (ids.isEmpty()) {
            throw new IllegalArgumentException("At least one student ID is required.");
        }
        return new ArrayList<>(ids);
    }

    private static int parseDollarsToCents(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            BigDecimal bd = new BigDecimal(raw.trim().replace("$", "").replace(",", ""));
            if (bd.signum() < 0) {
                throw new IllegalArgumentException("Income amount must not be negative.");
            }
            return bd.movePointRight(2).setScale(0, RoundingMode.HALF_UP).intValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException("Enter a valid dollar amount.");
        }
    }

    private static LocalTime parseTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return LocalTime.of(9, 15);
        }
        try {
            return LocalTime.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid cutoff time: " + raw);
        }
    }
}
