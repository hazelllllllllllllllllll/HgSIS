package org.hydrogen.web.lottery;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.lottery.LotteryModels;
import org.hydrogen.domain.lottery.LotteryModels.CommitSeedResult;
import org.hydrogen.domain.lottery.LotteryModels.CreateCycleRequest;
import org.hydrogen.domain.lottery.LotteryModels.DrawExecutionResult;
import org.hydrogen.domain.lottery.LotteryModels.LotteryApplicationRow;
import org.hydrogen.domain.lottery.LotteryModels.LotteryCycleDetail;
import org.hydrogen.domain.lottery.LotteryModels.LotteryCycleSummary;
import org.hydrogen.domain.lottery.LotteryModels.LotteryWaitlistOfferRow;
import org.hydrogen.domain.lottery.LotteryModels.OfferResponseResult;
import org.hydrogen.domain.lottery.LotteryModels.PreEnrollmentHandoffResult;
import org.hydrogen.domain.lottery.LotteryModels.SubmitApplicationRequest;
import org.hydrogen.domain.lottery.LotteryModels.VerificationTranscript;
import org.hydrogen.domain.lottery.LotteryModels.VerifyPriorityRequest;
import org.hydrogen.domain.lottery.LotteryModels.WaitlistExpirySweepResult;
import org.hydrogen.domain.lottery.LotteryService;
import org.hydrogen.domain.lottery.LotteryWaitlistService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.view.RedirectView;
import tools.jackson.databind.json.JsonMapper;

/**
 * Staff Admissions Lottery Admin Console ({@code /admissions/lottery/**}).
 *
 * <p>Enforces school-scoped RBAC ({@code lottery.manage} for mutations, {@code lottery.manage} or
 * {@code lottery.audit} for read/audit views), FERPA access auditing ({@code @AuditsStudentAccess}),
 * {@code Cache-Control: private, no-store}, {@code Vary: Cookie}, zero student names in {@code <title>},
 * and one-time escrowed draw-seed display via plain-string session flash attributes compatible with
 * {@code JsonSessionAttributeCodec}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/admissions/lottery")
@AuditsStudentAccess(action = "lottery_admissions")
public class LotteryAdminController {

    private static final String FLASH_NOTICE = "lottery.flash.notice";
    private static final String FLASH_ERROR = "lottery.flash.error";
    private static final String FLASH_ESCROWED_SEED_PREFIX = "lottery.flash.escrowed_seed.";
    private static final DateTimeFormatter UTC_DISPLAY =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public static final List<String> GRADE_OPTIONS = List.of(
            "PK", "KG", "01", "02", "03", "04", "05", "06", "07", "08", "09", "10", "11", "12");

    public record SchoolYearOption(long id, String name, boolean current) {}

    public record DashboardKpis(
            int totalCycles,
            int activeCycles,
            int drawnCycles,
            int totalApplications,
            int seatsFilled,
            int totalWaitlisted) {}

    private final TenantPoolManager pools;
    private final LotteryService lotteryService;
    private final LotteryWaitlistService waitlistService;
    private final SchoolDirectory schools;

    @Autowired
    public LotteryAdminController(
            TenantPoolManager pools,
            ObjectProvider<LotteryService> lotteryServiceProvider,
            ObjectProvider<LotteryWaitlistService> waitlistServiceProvider,
            ObjectProvider<SchoolDirectory> schoolDirectoryProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        LotteryService resolvedLottery = lotteryServiceProvider != null
                ? lotteryServiceProvider.getIfAvailable(LotteryService::new)
                : new LotteryService();
        this.lotteryService = resolvedLottery;
        this.waitlistService = waitlistServiceProvider != null
                ? waitlistServiceProvider.getIfAvailable(
                        () -> new LotteryWaitlistService(resolvedLottery, new AppLockService(), Clock.systemUTC()))
                : new LotteryWaitlistService(resolvedLottery, new AppLockService(), Clock.systemUTC());
        this.schools = schoolDirectoryProvider != null
                ? schoolDirectoryProvider.getIfAvailable(SchoolDirectory::new)
                : new SchoolDirectory();
    }

    public LotteryAdminController(
            TenantPoolManager pools,
            LotteryService lotteryService,
            LotteryWaitlistService waitlistService,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.lotteryService = Objects.requireNonNull(lotteryService, "lotteryService");
        this.waitlistService = Objects.requireNonNull(waitlistService, "waitlistService");
        this.schools = schools != null ? schools : new SchoolDirectory();
    }

    // ---- Dashboard & Create Cycle ----------------------------------------------------------------------

    @GetMapping
    @AuditsStudentAccess(action = "lottery_admissions")
    public String index(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "notice", required = false) String noticeParam,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(request);
        requireAuditAccess(ds, userId);

        List<LotteryCycleSummary> cycles;
        try {
            cycles = lotteryService.listCycles(ds, userId, schoolId, status);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        }

        List<SchoolOption> allActiveSchools = schools.active(ds);
        List<SchoolOption> auditSchools = allActiveSchools.stream()
                .filter(s -> lotteryService.hasAuditAccess(ds, userId, s.id()))
                .toList();
        List<SchoolOption> manageSchools = allActiveSchools.stream()
                .filter(s -> lotteryService.hasManageAccess(ds, userId, s.id()))
                .toList();
        List<SchoolYearOption> schoolYears = loadSchoolYears(ds);
        boolean canManage = !manageSchools.isEmpty() && lotteryService.hasManageAccess(ds, userId);

        String notice = firstNonBlank(takeFlash(request, FLASH_NOTICE), noticeParam);
        String error = firstNonBlank(takeFlash(request, FLASH_ERROR), errorParam);

        populateShell(model, tenant, request, scopeLabel(auditSchools));
        model.addAttribute("cycles", cycles);
        model.addAttribute("kpis", computeKpis(cycles));
        model.addAttribute("schools", auditSchools);
        model.addAttribute("manageSchools", manageSchools);
        model.addAttribute("schoolYears", schoolYears);
        model.addAttribute("grades", GRADE_OPTIONS);
        model.addAttribute("selectedSchoolId", schoolId);
        model.addAttribute("selectedStatus", status == null ? "" : status.trim().toLowerCase(Locale.ROOT));
        model.addAttribute("canManage", canManage);
        model.addAttribute("defaultOpensDate", LocalDate.now(ZoneOffset.UTC).toString());
        model.addAttribute("defaultClosesDate", LocalDate.now(ZoneOffset.UTC).plusDays(30).toString());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "lottery/index";
    }

    @PostMapping("/cycles")
    @AuditsStudentAccess(action = "lottery_admissions")
    public RedirectView createCycle(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("schoolYearId") long schoolYearId,
            @RequestParam("cycleCode") String cycleCode,
            @RequestParam("title") String title,
            @RequestParam("gradeLevel") String gradeLevel,
            @RequestParam("seatCapacity") int seatCapacity,
            @RequestParam("opensAt") String opensAtRaw,
            @RequestParam("closesAt") String closesAtRaw,
            @RequestParam(name = "offerExpiryHours", defaultValue = "72") int offerExpiryHours,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(request);
        requireManageAccess(ds, userId, schoolId);

        try {
            Instant opensAt = parseFlexibleInstant(opensAtRaw, false, "opensAt");
            Instant closesAt = parseFlexibleInstant(closesAtRaw, true, "closesAt");
            LotteryCycleSummary created = lotteryService.createCycle(ds, userId, new CreateCycleRequest(
                    schoolId, schoolYearId, cycleCode, title, gradeLevel,
                    seatCapacity, opensAt, closesAt, offerExpiryHours));
            putFlash(request, FLASH_NOTICE, "Lottery cycle " + created.cycleCode() + " created.");
            return seeOther("/admissions/lottery/cycles/" + created.id());
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            putFlash(request, FLASH_ERROR, ex.getMessage());
            return seeOther("/admissions/lottery");
        }
    }

    // ---- Cycle Detail & Lifecycle ----------------------------------------------------------------------

    @GetMapping("/cycles/{cycleId}")
    @AuditsStudentAccess(action = "lottery_admissions")
    public String cycleDetail(
            @PathVariable("cycleId") long cycleId,
            @RequestParam(name = "notice", required = false) String noticeParam,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(request);
        requireAuditAccess(ds, userId);

        LotteryCycleDetail detail;
        try {
            detail = lotteryService.getCycleDetail(ds, userId, cycleId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Lottery cycle not found."));
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        }

        boolean canManage = lotteryService.hasManageAccess(ds, userId, detail.cycle().schoolId());
        String escrowedSeedHex = takeFlash(request, FLASH_ESCROWED_SEED_PREFIX + cycleId);
        String notice = firstNonBlank(takeFlash(request, FLASH_NOTICE), noticeParam);
        String error = firstNonBlank(takeFlash(request, FLASH_ERROR), errorParam);

        Map<Long, LotteryApplicationRow> applicationsById = new LinkedHashMap<>();
        for (LotteryApplicationRow app : detail.applications()) {
            applicationsById.put(app.id(), app);
        }

        populateShell(model, tenant, request, detail.cycle().schoolName());
        model.addAttribute("detail", detail);
        model.addAttribute("applicationsById", applicationsById);
        model.addAttribute("canManage", canManage);
        model.addAttribute("escrowedSeedHex", escrowedSeedHex);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "lottery/detail";
    }

    @PostMapping("/cycles/{cycleId}/open")
    @AuditsStudentAccess(action = "lottery_admissions")
    public RedirectView openCycle(
            @PathVariable("cycleId") long cycleId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(request);
        requireManageAccess(ds, userId);

        try {
            lotteryService.openCycle(ds, userId, cycleId);
            putFlash(request, FLASH_NOTICE, "Lottery cycle opened for applicant intake.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            putFlash(request, FLASH_ERROR, ex.getMessage());
        }
        return seeOther("/admissions/lottery/cycles/" + cycleId);
    }

    @PostMapping("/cycles/{cycleId}/close")
    @AuditsStudentAccess(action = "lottery_admissions")
    public RedirectView closeCycle(
            @PathVariable("cycleId") long cycleId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(request);
        requireManageAccess(ds, userId);

        try {
            lotteryService.closeCycle(ds, userId, cycleId);
            putFlash(request, FLASH_NOTICE, "Lottery cycle closed.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            putFlash(request, FLASH_ERROR, ex.getMessage());
        }
        return seeOther("/admissions/lottery/cycles/" + cycleId);
    }

    // ---- Applicant Intake & Priority Proof Verification ------------------------------------------------

    @PostMapping("/cycles/{cycleId}/applications")
    @AuditsStudentAccess(action = "lottery_admissions")
    public RedirectView submitApplication(
            @PathVariable("cycleId") long cycleId,
            @RequestParam("applicantFirstName") String applicantFirstName,
            @RequestParam("applicantLastName") String applicantLastName,
            @RequestParam("applicantBirthDate") String applicantBirthDateRaw,
            @RequestParam("guardianName") String guardianName,
            @RequestParam(name = "guardianEmail", required = false) String guardianEmail,
            @RequestParam(name = "guardianPhone", required = false) String guardianPhone,
            @RequestParam(name = "priorityTier", defaultValue = "4") String priorityTierRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(request);
        requireManageAccess(ds, userId);

        try {
            LocalDate dob = parseDate(applicantBirthDateRaw, "applicantBirthDate");
            int tier = LotteryModels.priorityTierFromCode(priorityTierRaw);
            LotteryApplicationRow created = lotteryService.submitApplication(ds, userId, new SubmitApplicationRequest(
                    cycleId,
                    applicantFirstName,
                    applicantLastName,
                    dob,
                    guardianName,
                    guardianEmail,
                    guardianPhone,
                    tier));
            putFlash(request, FLASH_NOTICE,
                    "Application recorded. Public lookup code: " + created.publicLookupCode() + ".");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            putFlash(request, FLASH_ERROR, ex.getMessage());
        }
        return seeOther("/admissions/lottery/cycles/" + cycleId);
    }

    @PostMapping("/applications/{applicationId}/verify-priority")
    @AuditsStudentAccess(action = "lottery_admissions")
    public RedirectView verifyPriority(
            @PathVariable("applicationId") long applicationId,
            @RequestParam(name = "cycleId", required = false) Long cycleId,
            @RequestParam(name = "verified", defaultValue = "false") boolean verified,
            @RequestParam(name = "verificationNote", required = false) String verificationNote,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(request);
        requireManageAccess(ds, userId);

        long targetCycleId = cycleId != null && cycleId > 0
                ? cycleId
                : lookupCycleIdForApplication(ds, applicationId);
        try {
            LotteryApplicationRow updated = lotteryService.verifyPriorityProof(
                    ds, userId, new VerifyPriorityRequest(applicationId, verified, verificationNote));
            targetCycleId = updated.cycleId();
            putFlash(request, FLASH_NOTICE,
                    "Priority verification updated for " + updated.publicLookupCode()
                            + " (" + updated.effectivePriorityLabel() + ").");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            putFlash(request, FLASH_ERROR, ex.getMessage());
        }
        return seeOther(targetCycleId > 0 ? "/admissions/lottery/cycles/" + targetCycleId : "/admissions/lottery");
    }

    // ---- Two-Step Cryptographic Seed Commitment & Deterministic Draw -----------------------------------

    @PostMapping("/cycles/{cycleId}/commit-seed")
    @AuditsStudentAccess(action = "lottery_admissions")
    public RedirectView commitDrawSeed(
            @PathVariable("cycleId") long cycleId,
            @RequestParam(name = "suppliedSeedHex", required = false) String suppliedSeedHex,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(request);
        requireManageAccess(ds, userId);

        try {
            CommitSeedResult committed = lotteryService.commitDrawSeed(ds, userId, cycleId, suppliedSeedHex);
            putFlash(request, FLASH_ESCROWED_SEED_PREFIX + cycleId, committed.secretSeedHex());
            putFlash(request, FLASH_NOTICE,
                    "Draw seed committed (SHA-256 " + shortHash(committed.seedCommitmentSha256())
                            + "). Copy and escrow the one-time secret seed displayed below before running the draw.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            putFlash(request, FLASH_ERROR, ex.getMessage());
        }
        return seeOther("/admissions/lottery/cycles/" + cycleId);
    }

    @PostMapping("/cycles/{cycleId}/execute-draw")
    @AuditsStudentAccess(action = "lottery_admissions")
    public RedirectView executeDeterministicDraw(
            @PathVariable("cycleId") long cycleId,
            @RequestParam(name = "revealedSeedHex", required = false) String revealedSeedHex,
            @RequestParam(name = "seedHex", required = false) String seedHexAlias,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(request);
        requireManageAccess(ds, userId);

        String effectiveSeed = firstNonBlank(revealedSeedHex, seedHexAlias);
        try {
            DrawExecutionResult result = lotteryService.executeDeterministicDraw(ds, userId, cycleId, effectiveSeed);
            putFlash(request, FLASH_NOTICE,
                    "Deterministic draw completed: " + result.totalRanked() + " ranked, "
                            + result.initialOffersIssued() + " initial offer(s) issued, "
                            + result.waitlistedCount() + " waitlisted.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            putFlash(request, FLASH_ERROR, ex.getMessage());
        }
        return seeOther("/admissions/lottery/cycles/" + cycleId);
    }

    // ---- Waitlist Offers, Expiry Sweep & Pre-Enrollment Handoff ----------------------------------------

    @PostMapping("/cycles/{cycleId}/issue-offers")
    @AuditsStudentAccess(action = "lottery_admissions")
    public RedirectView issueNextOffers(
            @PathVariable("cycleId") long cycleId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(request);
        requireManageAccess(ds, userId);

        try {
            List<LotteryWaitlistOfferRow> issued = waitlistService.issueNextOffers(ds, userId, cycleId);
            putFlash(request, FLASH_NOTICE, issued.isEmpty()
                    ? "No additional offers issued (seats full or no waitlisted applicants remaining)."
                    : "Issued " + issued.size() + " next waitlist offer(s).");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            putFlash(request, FLASH_ERROR, ex.getMessage());
        }
        return seeOther("/admissions/lottery/cycles/" + cycleId);
    }

    @PostMapping("/cycles/{cycleId}/expire-overdue")
    @AuditsStudentAccess(action = "lottery_admissions")
    public RedirectView expireOverdueOffers(
            @PathVariable("cycleId") long cycleId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(request);

        LotteryCycleDetail detail;
        try {
            detail = lotteryService.getCycleDetail(ds, userId, cycleId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Lottery cycle not found."));
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        }
        requireManageAccess(ds, userId, detail.cycle().schoolId());

        try {
            WaitlistExpirySweepResult sweep = waitlistService.expireAndPromoteWaitlist(ds);
            putFlash(request, FLASH_NOTICE,
                    "Overdue offer sweep complete: " + sweep.expiredOffersCount() + " expired, "
                            + sweep.promotedOffersCount() + " waitlisted applicant(s) promoted.");
        } catch (IllegalArgumentException | IllegalStateException ex) {
            putFlash(request, FLASH_ERROR, ex.getMessage());
        }
        return seeOther("/admissions/lottery/cycles/" + cycleId);
    }

    @PostMapping("/offers/{offerId}/respond")
    @AuditsStudentAccess(action = "lottery_admissions")
    public RedirectView respondToOffer(
            @PathVariable("offerId") long offerId,
            @RequestParam(name = "cycleId", required = false) Long cycleId,
            @RequestParam(name = "accept", required = false) Boolean acceptParam,
            @RequestParam(name = "decision", required = false) String decisionParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(request);
        requireManageAccess(ds, userId);

        long targetCycleId = cycleId != null && cycleId > 0
                ? cycleId
                : lookupCycleIdForOffer(ds, offerId);

        boolean accept;
        if (acceptParam != null) {
            accept = acceptParam;
        } else if ("accept".equalsIgnoreCase(decisionParam) || "accepted".equalsIgnoreCase(decisionParam)) {
            accept = true;
        } else if ("decline".equalsIgnoreCase(decisionParam) || "declined".equalsIgnoreCase(decisionParam)) {
            accept = false;
        } else {
            putFlash(request, FLASH_ERROR, "Specify whether to accept or decline the offer.");
            return seeOther(targetCycleId > 0 ? "/admissions/lottery/cycles/" + targetCycleId : "/admissions/lottery");
        }

        try {
            OfferResponseResult result = waitlistService.respondToOffer(ds, userId, offerId, accept);
            if (accept) {
                putFlash(request, FLASH_NOTICE,
                        "Offer accepted and Pre-Enrollment packet #" + result.preEnrollmentPacketId() + " created.");
            } else if (result.promotedOfferId() != null) {
                putFlash(request, FLASH_NOTICE,
                        "Offer declined. Next waitlisted applicant promoted (Offer #" + result.promotedOfferId() + ").");
            } else {
                putFlash(request, FLASH_NOTICE, "Offer declined.");
            }
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            putFlash(request, FLASH_ERROR, ex.getMessage());
        }
        return seeOther(targetCycleId > 0 ? "/admissions/lottery/cycles/" + targetCycleId : "/admissions/lottery");
    }

    @PostMapping("/applications/{applicationId}/handoff")
    @AuditsStudentAccess(action = "lottery_admissions")
    public RedirectView handoffToPreEnrollment(
            @PathVariable("applicationId") long applicationId,
            @RequestParam(name = "cycleId", required = false) Long cycleId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(request);
        requireManageAccess(ds, userId);

        long targetCycleId = cycleId != null && cycleId > 0
                ? cycleId
                : lookupCycleIdForApplication(ds, applicationId);
        try {
            PreEnrollmentHandoffResult handoff = waitlistService.handoffToPreEnrollment(ds, userId, applicationId);
            putFlash(request, FLASH_NOTICE,
                    "Pre-Enrollment packet " + handoff.packetNumber() + " ready for registrar intake.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            putFlash(request, FLASH_ERROR, ex.getMessage());
        }
        return seeOther(targetCycleId > 0 ? "/admissions/lottery/cycles/" + targetCycleId : "/admissions/lottery");
    }

    // ---- Cryptographic Audit View & Downloadable JSON Verification Transcript --------------------------

    @GetMapping("/cycles/{cycleId}/audit")
    @AuditsStudentAccess(action = "lottery_admissions")
    public String cycleAudit(
            @PathVariable("cycleId") long cycleId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(request);
        requireAuditAccess(ds, userId);

        VerificationTranscript transcript;
        try {
            transcript = lotteryService.exportVerificationTranscript(ds, userId, cycleId);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage());
        }

        populateShell(model, tenant, request, transcript.schoolName());
        model.addAttribute("transcript", transcript);
        return "lottery/audit";
    }

    @GetMapping(value = "/cycles/{cycleId}/transcript.json", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "lottery_admissions")
    public ResponseEntity<byte[]> downloadTranscriptJson(
            @PathVariable("cycleId") long cycleId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(request);
        requireAuditAccess(ds, userId);

        VerificationTranscript transcript;
        try {
            transcript = lotteryService.exportVerificationTranscript(ds, userId, cycleId);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage());
        }

        byte[] body = JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(transcript);
        String safeCode = sanitizeFilenameSegment(transcript.cycleCode());
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"lottery-transcript-" + safeCode + ".json\"")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    // ---- Template Display Helpers ----------------------------------------------------------------------

    public static String formatInstant(Instant instant) {
        return instant == null ? "—" : UTC_DISPLAY.format(instant);
    }

    public static String shortHash(String hex) {
        if (hex == null || hex.isBlank()) {
            return "—";
        }
        String trimmed = hex.trim();
        return trimmed.length() <= 16 ? trimmed : trimmed.substring(0, 16) + "...";
    }

    public static String cycleStatusLabel(String status) {
        if (status == null) {
            return "Unknown";
        }
        return switch (status) {
            case LotteryModels.CYCLE_DRAFT -> "Draft";
            case LotteryModels.CYCLE_OPEN -> "Open";
            case LotteryModels.CYCLE_COMMITTED -> "Seed Committed";
            case LotteryModels.CYCLE_DRAWN -> "Drawn";
            case LotteryModels.CYCLE_CLOSED -> "Closed";
            default -> status;
        };
    }

    public static String offerStatusLabel(String status) {
        if (status == null) {
            return "Unknown";
        }
        return switch (status) {
            case LotteryModels.OFFER_PENDING -> "Pending";
            case LotteryModels.OFFER_ACCEPTED -> "Accepted";
            case LotteryModels.OFFER_DECLINED -> "Declined";
            case LotteryModels.OFFER_EXPIRED -> "Expired";
            default -> status;
        };
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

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

    private void requireAuditAccess(DataSource ds, long userId) {
        if (!lotteryService.hasAuditAccess(ds, userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to access Admissions Lottery.");
        }
    }

    private void requireManageAccess(DataSource ds, long userId) {
        if (!lotteryService.hasManageAccess(ds, userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to manage Admissions Lottery.");
        }
    }

    private void requireManageAccess(DataSource ds, long userId, long schoolId) {
        if (!lotteryService.hasManageAccess(ds, userId, schoolId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to manage Admissions Lottery for school " + schoolId + ".");
        }
    }

    private static List<SchoolYearOption> loadSchoolYears(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT id, name, is_current FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC")
                .query((rs, n) -> new SchoolYearOption(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getBoolean("is_current")))
                .list();
    }

    private static long lookupCycleIdForApplication(DataSource ds, long applicationId) {
        return JdbcClient.create(ds)
                .sql("SELECT cycle_id FROM dbo.lottery_applications WHERE id = ?")
                .param(applicationId)
                .query(Long.class)
                .optional()
                .orElse(0L);
    }

    private static long lookupCycleIdForOffer(DataSource ds, long offerId) {
        return JdbcClient.create(ds)
                .sql("SELECT cycle_id FROM dbo.lottery_waitlist_offers WHERE id = ?")
                .param(offerId)
                .query(Long.class)
                .optional()
                .orElse(0L);
    }

    private static DashboardKpis computeKpis(List<LotteryCycleSummary> cycles) {
        int active = 0;
        int drawn = 0;
        int apps = 0;
        int filled = 0;
        int waitlisted = 0;
        for (LotteryCycleSummary c : cycles) {
            if (LotteryModels.CYCLE_OPEN.equals(c.status()) || LotteryModels.CYCLE_COMMITTED.equals(c.status())) {
                active++;
            }
            if (c.isDrawn()) {
                drawn++;
            }
            apps += c.totalApplications();
            filled += c.seatsFilled();
            waitlisted += c.waitlistedCount();
        }
        return new DashboardKpis(cycles.size(), active, drawn, apps, filled, waitlisted);
    }

    private static String scopeLabel(List<SchoolOption> allowedSchools) {
        if (allowedSchools.size() == 1) {
            return allowedSchools.getFirst().name();
        }
        return allowedSchools.isEmpty() ? "All schools" : allowedSchools.size() + " schools";
    }

    private static void populateShell(Model model, TenantDescriptor tenant, HttpServletRequest req, String schoolName) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolName);
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(req));
        String query = req.getQueryString();
        String path = req.getRequestURI() + (query == null || query.isBlank() ? "" : "?" + query);
        model.addAttribute("currentPath", path);
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static RedirectView seeOther(String target) {
        RedirectView view = new RedirectView(target);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        view.setExposeModelAttributes(false);
        return view;
    }

    private static void putFlash(HttpServletRequest request, String key, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        HttpSession session = request.getSession(true);
        session.setAttribute(key, value);
    }

    private static String takeFlash(HttpServletRequest request, String key) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object raw = session.getAttribute(key);
        if (raw != null) {
            session.removeAttribute(key);
        }
        return raw instanceof String s && !s.isBlank() ? s : null;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        if (b != null && !b.isBlank()) {
            return b.trim();
        }
        return null;
    }

    private static Instant parseFlexibleInstant(String raw, boolean endOfDayIfDateOnly, String field) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        String trimmed = raw.trim();
        try {
            return Instant.parse(trimmed);
        } catch (DateTimeParseException ignored) {
            // Try next format.
        }
        try {
            return OffsetDateTime.parse(trimmed).toInstant();
        } catch (DateTimeParseException ignored) {
            // Try next format.
        }
        try {
            return LocalDateTime.parse(trimmed).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
            // Try date-only format.
        }
        try {
            LocalDate date = LocalDate.parse(trimmed);
            return endOfDayIfDateOnly
                    ? date.atTime(23, 59, 59).toInstant(ZoneOffset.UTC)
                    : date.atStartOfDay(ZoneOffset.UTC).toInstant();
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException(
                    "Invalid " + field + " timestamp. Use YYYY-MM-DD or ISO-8601 format.");
        }
    }

    private static LocalDate parseDate(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Invalid " + field + ". Use YYYY-MM-DD.");
        }
    }

    private static String sanitizeFilenameSegment(String raw) {
        if (raw == null || raw.isBlank()) {
            return "cycle";
        }
        String cleaned = raw.trim().replaceAll("[^A-Za-z0-9._-]", "_");
        return cleaned.isEmpty() ? "cycle" : cleaned;
    }
}
