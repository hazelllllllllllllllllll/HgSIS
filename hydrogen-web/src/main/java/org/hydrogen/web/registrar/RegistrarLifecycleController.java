package org.hydrogen.web.registrar;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.state.StateCompliancePack;
import org.hydrogen.core.state.StateCompliancePacks;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.registrar.RegistrarAccessDeniedException;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.CreateRecordsRequestCommand;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.FlagMissingChildCommand;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.HolisticWithdrawCommand;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.HolisticWithdrawResult;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.IdentityProofKind;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.IdentityVerificationRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.MissingChildAlertRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.MissingChildFlagRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.MissingChildFlagStatus;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.MissingChildTransferBlockedException;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordIdentityVerificationCommand;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordsDirection;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordsRequestStatus;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordsTransferDashboard;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordsTransferRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverAction;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverDashboard;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverOverrideUpdate;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverRunStatus;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverRunSummary;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.WithdrawWizardSnapshot;
import org.hydrogen.domain.registrar.RegistrarLifecycleService;
import org.hydrogen.domain.registrar.RolloverAsyncDispatcher;
import org.hydrogen.domain.registrar.RolloverAsyncDispatcher.RolloverJobStatus;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Web controller for Registrar Lifecycle workflows: Year-End Rollover with feeder rules &amp; overrides,
 * MCL 380.1135 14-day Records Transfer Tracker, Holistic Transfer-Out Wizard, and 1-Click Michigan CA-60 PDF.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "registrar_lifecycle")
public class RegistrarLifecycleController {

    private static final String EXTRA_CSS = "/css/registrar_lifecycle.css";
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);
    private static final DateTimeFormatter DATE_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US);
    private static final Pattern DECISION_PARAM =
            Pattern.compile("^decisions\\[(\\d+)]\\[(action|targetSchoolId|targetGrade|note)]$");
    private static final List<String> GRADE_OPTIONS = List.of(
            "PK", "K", "01", "02", "03", "04", "05", "06", "07", "08", "09", "10", "11", "12");

    /** Scoped student entry rendered inside {@code [data-student-picker]} dropdowns. */
    public record StudentPickerOption(
            long studentId,
            long schoolId,
            String displayName,
            String localId,
            String gradeLevel,
            String status) {}

    public static final int DEFAULT_ASYNC_THRESHOLD = 500;

    private final RegistrarLifecycleService lifecycleService;
    private final TenantPoolManager pools;
    private final StudentScopeService studentScopes;
    private final ObjectProvider<RolloverAsyncDispatcher> rolloverAsyncDispatcherProvider;
    private final int asyncThreshold;

    @Autowired
    public RegistrarLifecycleController(
            RegistrarLifecycleService lifecycleService,
            TenantPoolManager pools,
            StudentScopeService studentScopes,
            ObjectProvider<RolloverAsyncDispatcher> rolloverAsyncDispatcherProvider,
            @Value("${hydrogen.registrar.rollover.async-threshold:500}") int asyncThreshold) {
        this.lifecycleService = Objects.requireNonNull(lifecycleService, "lifecycleService");
        this.pools = Objects.requireNonNull(pools, "pools");
        this.studentScopes = Objects.requireNonNull(studentScopes, "studentScopes");
        this.rolloverAsyncDispatcherProvider = rolloverAsyncDispatcherProvider;
        this.asyncThreshold = Math.max(1, asyncThreshold);
    }

    public RegistrarLifecycleController(
            RegistrarLifecycleService lifecycleService,
            TenantPoolManager pools,
            StudentScopeService studentScopes) {
        this(lifecycleService, pools, studentScopes, null, DEFAULT_ASYNC_THRESHOLD);
    }

    @ExceptionHandler(RegistrarAccessDeniedException.class)
    public ResponseEntity<Void> handleDenied(RegistrarAccessDeniedException ex, HttpServletResponse response) {
        noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .build();
    }

    @ExceptionHandler(MissingChildTransferBlockedException.class)
    public ResponseEntity<String> handleMissingChildBlocked(
            MissingChildTransferBlockedException ex, HttpServletResponse response) {
        noStore(response);
        String body = ex.getMessage() != null && !ex.getMessage().isBlank()
                ? ex.getMessage()
                : "Records transfer blocked under MCL 380.1134 / 380.1135(5): active missing-child hold.";
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                .body(body);
    }

    // ---- 1. Year-End Rollover --------------------------------------------------------------------------

    @GetMapping("/registrar/rollover")
    public String rollover(
            @RequestParam(name = "runId", required = false) String runIdRaw,
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "grade", required = false) String gradeRaw,
            @RequestParam(name = "action", required = false) String actionRaw,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        Long runId = parsePositiveLongOrNull(runIdRaw);
        Long schoolId = parsePositiveLongOrNull(schoolIdRaw);
        String filterGrade = clean(gradeRaw);
        String filterAction = clean(actionRaw);

        RolloverDashboard dashboard = lifecycleService.loadRolloverDashboard(
                ctx.ds(), ctx.actor(), runId, schoolId, filterGrade, filterAction);
        RolloverJobStatus pendingJob = null;
        RolloverAsyncDispatcher dispatcher = resolveAsyncDispatcher();
        if (dispatcher != null && dashboard.selectedRun() != null) {
            pendingJob = dispatcher
                    .findPendingJob(ctx.tenant().slug(), dashboard.selectedRun().id())
                    .orElse(null);
        }

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("schoolName", "Registrar Operations");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/registrar/rollover");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("pendingJob", pendingJob);
        model.addAttribute("filterSchoolId", schoolId);
        model.addAttribute("filterGrade", filterGrade == null ? "" : filterGrade);
        model.addAttribute("filterAction", filterAction == null ? "" : filterAction);
        model.addAttribute("gradeOptions", GRADE_OPTIONS);
        model.addAttribute("actions", RolloverAction.values());
        model.addAttribute("notice", noticeMessage(noticeCode));
        model.addAttribute("error", sanitizeError(errorParam));
        return "registrar/rollover";
    }

    @PostMapping("/registrar/rollover/feeder-rules")
    public View saveFeederRule(
            @RequestParam(name = "fromSchoolId", defaultValue = "") String fromSchoolIdRaw,
            @RequestParam(name = "fromGrade", defaultValue = "") String fromGrade,
            @RequestParam(name = "toSchoolId", defaultValue = "") String toSchoolIdRaw,
            @RequestParam(name = "toGrade", defaultValue = "") String toGrade,
            @RequestParam(name = "runId", required = false) String runIdRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        Long runId = parsePositiveLongOrNull(runIdRaw);
        try {
            long fromSchoolId = parseRequiredId(fromSchoolIdRaw, "Source school");
            long toSchoolId = parseRequiredId(toSchoolIdRaw, "Destination school");
            String cleanFromGrade = requireText(fromGrade, "Source grade");
            String cleanToGrade = requireText(toGrade, "Destination grade");
            lifecycleService.saveFeederRule(
                    ctx.ds(), ctx.actor(), fromSchoolId, cleanFromGrade, toSchoolId, cleanToGrade);
            return seeOther(rolloverRedirect(runId, "feeder_saved", null));
        } catch (RegistrarAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther(rolloverRedirect(runId, null, ex.getMessage()));
        }
    }

    @PostMapping("/registrar/rollover/feeder-rules/{ruleId}/delete")
    public View deleteFeederRule(
            @PathVariable("ruleId") long ruleId,
            @RequestParam(name = "runId", required = false) String runIdRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        Long runId = parsePositiveLongOrNull(runIdRaw);
        try {
            lifecycleService.deleteFeederRule(ctx.ds(), ctx.actor(), ruleId);
            return seeOther(rolloverRedirect(runId, "feeder_deleted", null));
        } catch (RegistrarAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther(rolloverRedirect(runId, null, ex.getMessage()));
        }
    }

    @PostMapping("/registrar/rollover/preview")
    public View createRolloverPreview(
            @RequestParam(name = "sourceYearId", defaultValue = "") String sourceYearIdRaw,
            @RequestParam(name = "targetYearId", defaultValue = "") String targetYearIdRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            long sourceYearId = parseRequiredId(sourceYearIdRaw, "Source school year");
            long targetYearId = parseRequiredId(targetYearIdRaw, "Target school year");
            Object created = lifecycleService.createRolloverPreview(
                    ctx.ds(), ctx.actor(), sourceYearId, targetYearId);
            Long createdRunId = extractRunId(created);
            return seeOther(rolloverRedirect(createdRunId, "preview_created", null));
        } catch (RegistrarAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther(rolloverRedirect(null, null, ex.getMessage()));
        }
    }

    @PostMapping("/registrar/rollover/{runId}/overrides")
    public View saveRolloverOverrides(
            @PathVariable("runId") long runId,
            @RequestParam Map<String, String> allParams,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        String filterSuffix = buildRolloverFilterSuffix(
                parsePositiveLongOrNull(allParams.get("filterSchoolId")),
                clean(allParams.get("filterGrade")),
                clean(allParams.get("filterAction")));
        try {
            List<RolloverOverrideUpdate> updates = parseOverrideUpdates(allParams);
            lifecycleService.saveRolloverOverrides(ctx.ds(), ctx.actor(), runId, updates);
            return seeOther("/registrar/rollover?runId=" + runId + filterSuffix + "&notice=overrides_saved");
        } catch (RegistrarAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/registrar/rollover?runId=" + runId + filterSuffix + "&error=" + urlEncode(ex.getMessage()));
        }
    }

    @PostMapping("/registrar/rollover/{runId}/execute")
    public View executeRolloverRun(
            @PathVariable("runId") long runId,
            @RequestParam(name = "async", defaultValue = "false") boolean forceAsync,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            RolloverAsyncDispatcher dispatcher = resolveAsyncDispatcher();
            if (dispatcher != null) {
                RolloverRunSummary validated = lifecycleService.validateRolloverActionAllowed(
                        ctx.ds(), ctx.actor(), runId, RolloverAsyncDispatcher.OPERATION_EXECUTE);
                if (forceAsync || validated.totalStudents() >= asyncThreshold) {
                    dispatcher.enqueueExecute(ctx.tenant().slug(), runId, ctx.actor());
                    return seeOther(rolloverRedirect(runId, "rollover_queued", null));
                }
            }
            lifecycleService.executeRolloverRun(ctx.ds(), ctx.actor(), runId);
            return seeOther(rolloverRedirect(runId, "rollover_executed", null));
        } catch (RegistrarAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther(rolloverRedirect(runId, null, ex.getMessage()));
        }
    }

    @PostMapping("/registrar/rollover/{runId}/rollback")
    public View rollbackRolloverRun(
            @PathVariable("runId") long runId,
            @RequestParam(name = "async", defaultValue = "false") boolean forceAsync,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            RolloverAsyncDispatcher dispatcher = resolveAsyncDispatcher();
            if (dispatcher != null) {
                RolloverRunSummary validated = lifecycleService.validateRolloverActionAllowed(
                        ctx.ds(), ctx.actor(), runId, RolloverAsyncDispatcher.OPERATION_ROLLBACK);
                if (forceAsync || validated.totalStudents() >= asyncThreshold) {
                    dispatcher.enqueueRollback(ctx.tenant().slug(), runId, ctx.actor());
                    return seeOther(rolloverRedirect(runId, "rollback_queued", null));
                }
            }
            lifecycleService.rollbackRolloverRun(ctx.ds(), ctx.actor(), runId);
            return seeOther(rolloverRedirect(runId, "rollover_rolled_back", null));
        } catch (RegistrarAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther(rolloverRedirect(runId, null, ex.getMessage()));
        }
    }

    // ---- 2. MCL 380.1135 Records Transfer Tracker ------------------------------------------------------

    @GetMapping("/registrar/records-requests")
    public String recordsRequests(
            @RequestParam(name = "direction", required = false) String directionRaw,
            @RequestParam(name = "status", required = false) String statusRaw,
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        String directionFilter = clean(directionRaw);
        String statusFilter = clean(statusRaw);
        Long schoolId = parsePositiveLongOrNull(schoolIdRaw);

        RecordsTransferDashboard dashboard = lifecycleService.loadRecordsDashboard(
                ctx.ds(), ctx.actor(), directionFilter, statusFilter, schoolId);
        List<StudentPickerOption> studentOptions = loadStudentsForPicker(ctx.ds(), ctx.actor());
        boolean canManageMissingChild = lifecycleService.canManageMissingChild(ctx.ds(), ctx.actor());
        List<MissingChildFlagRow> missingChildFlags = canManageMissingChild
                ? lifecycleService.listMissingChildFlags(ctx.ds(), ctx.actor())
                : List.of();
        List<MissingChildAlertRow> missingChildAlerts = canManageMissingChild
                ? lifecycleService.listMissingChildAlerts(ctx.ds(), ctx.actor())
                : List.of();
        List<IdentityVerificationRow> identityVerifications =
                lifecycleService.listIdentityVerifications(ctx.ds(), ctx.actor());
        long overdueIdentityCount = identityVerifications.stream()
                .filter(v -> v.overdueThirtyDay()
                        || (v.suspiciousAffidavitFlagged() && v.lawEnforcementReferralOn() == null))
                .count();

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("schoolName", "Registrar Operations");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/registrar/records-requests");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("studentOptions", studentOptions);
        model.addAttribute("canManageMissingChild", canManageMissingChild);
        model.addAttribute("missingChildFlags", missingChildFlags);
        model.addAttribute("missingChildAlerts", missingChildAlerts);
        model.addAttribute("identityVerifications", identityVerifications);
        model.addAttribute("overdueIdentityCount", overdueIdentityCount);
        model.addAttribute("proofKinds", IdentityProofKind.values());
        model.addAttribute("directionFilter", directionFilter == null ? "" : directionFilter);
        model.addAttribute("statusFilter", statusFilter == null ? "" : statusFilter);
        model.addAttribute("schoolIdFilter", schoolId);
        model.addAttribute("directions", RecordsDirection.values());
        model.addAttribute("statuses", RecordsRequestStatus.values());
        model.addAttribute("todayIso", LocalDate.now(DISTRICT_ZONE).toString());
        model.addAttribute("notice", noticeMessage(noticeCode));
        model.addAttribute("error", sanitizeError(errorParam));
        return "registrar/records_requests";
    }

    @PostMapping("/registrar/records-requests")
    public View createRecordsRequest(
            @RequestParam(name = "studentId", required = false) String studentIdRaw,
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "direction", defaultValue = "inbound") String directionRaw,
            @RequestParam(name = "partnerDistrictName", defaultValue = "") String partnerDistrictName,
            @RequestParam(name = "partnerDistrictCode", required = false) String partnerDistrictCode,
            @RequestParam(name = "partnerContactEmail", required = false) String partnerContactEmail,
            @RequestParam(name = "requestedDate", required = false) String requestedDateRaw,
            @RequestParam(name = "trackingNote", required = false) String trackingNote,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            Long studentId = parseOptionalId(studentIdRaw, "Student");
            Long schoolId = parseOptionalId(schoolIdRaw, "School");
            if (schoolId == null && studentId != null) {
                schoolId = lookupStudentSchoolId(ctx.ds(), studentId);
            }
            if (schoolId == null) {
                throw new IllegalArgumentException("School is required.");
            }
            String direction = requireText(directionRaw, "Direction");
            String districtName = requireText(partnerDistrictName, "Partner district name");
            LocalDate requestedDate = clean(requestedDateRaw) == null
                    ? LocalDate.now(DISTRICT_ZONE)
                    : parseRequiredDate(requestedDateRaw, "Requested date");

            CreateRecordsRequestCommand command = new CreateRecordsRequestCommand(
                    studentId,
                    schoolId,
                    direction,
                    districtName,
                    clean(partnerDistrictCode),
                    clean(partnerContactEmail),
                    requestedDate,
                    clean(trackingNote));
            lifecycleService.createRecordsRequest(ctx.ds(), ctx.actor(), command);
            return seeOther("/registrar/records-requests?notice=records_request_created");
        } catch (RegistrarAccessDeniedException | MissingChildTransferBlockedException blocked) {
            throw blocked;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/registrar/records-requests?error=" + urlEncode(ex.getMessage()));
        }
    }

    @PostMapping("/registrar/records-requests/{requestId}/status")
    public View updateRecordsRequestStatus(
            @PathVariable("requestId") long requestId,
            @RequestParam(name = "status", defaultValue = "") String statusRaw,
            @RequestParam(name = "completedDate", required = false) String completedDateRaw,
            @RequestParam(name = "trackingNote", required = false) String trackingNote,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            String status = requireText(statusRaw, "Status");
            LocalDate completedDate = clean(completedDateRaw) == null
                    ? null
                    : parseRequiredDate(completedDateRaw, "Completed date");
            lifecycleService.updateRecordsRequestStatus(
                    ctx.ds(), ctx.actor(), requestId, status, completedDate, clean(trackingNote));
            return seeOther("/registrar/records-requests?notice=records_request_updated");
        } catch (RegistrarAccessDeniedException | MissingChildTransferBlockedException blocked) {
            throw blocked;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/registrar/records-requests?error=" + urlEncode(ex.getMessage()));
        }
    }

    @PostMapping("/registrar/missing-child/flag")
    public View flagMissingChild(
            @RequestParam(name = "studentId", defaultValue = "") String studentIdRaw,
            @RequestParam(name = "lawEnforcementAgency", defaultValue = "") String agencyRaw,
            @RequestParam(name = "agencyPhone", defaultValue = "") String phoneRaw,
            @RequestParam(name = "caseReference", defaultValue = "") String caseRefRaw,
            @RequestParam(name = "flaggedOn", required = false) String flaggedOnRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            long studentId = parseRequiredId(studentIdRaw, "Student");
            String agency = requireText(agencyRaw, "Law enforcement agency");
            String phone = requireText(phoneRaw, "Agency phone");
            String caseRef = requireText(caseRefRaw, "Case reference");
            LocalDate flaggedOn = clean(flaggedOnRaw) == null
                    ? LocalDate.now(DISTRICT_ZONE)
                    : parseRequiredDate(flaggedOnRaw, "Flagged date");
            lifecycleService.flagMissingChild(
                    ctx.ds(),
                    ctx.actor(),
                    new FlagMissingChildCommand(studentId, agency, phone, caseRef, flaggedOn));
            return seeOther("/registrar/records-requests?notice=missing_child_flagged");
        } catch (RegistrarAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/registrar/records-requests?error=" + urlEncode(ex.getMessage()));
        }
    }

    @PostMapping("/registrar/missing-child/{flagId}/cancel")
    public View cancelMissingChildFlag(
            @PathVariable("flagId") long flagId,
            @RequestParam(name = "cancellationReceivedOn", required = false) String cancellationDateRaw,
            @RequestParam(name = "completeRemoval", defaultValue = "false") boolean completeRemoval,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            LocalDate effectiveDate = clean(cancellationDateRaw) == null
                    ? LocalDate.now(DISTRICT_ZONE)
                    : parseRequiredDate(cancellationDateRaw, "Effective date");
            if (completeRemoval) {
                lifecycleService.completeMissingChildRemoval(ctx.ds(), ctx.actor(), flagId, effectiveDate);
                return seeOther("/registrar/records-requests?notice=missing_child_removed");
            }
            lifecycleService.cancelMissingChildFlag(ctx.ds(), ctx.actor(), flagId, effectiveDate);
            return seeOther("/registrar/records-requests?notice=missing_child_cancelled");
        } catch (RegistrarAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/registrar/records-requests?error=" + urlEncode(ex.getMessage()));
        }
    }

    @PostMapping("/registrar/identity-verifications")
    public View recordIdentityVerification(
            @RequestParam(name = "studentId", defaultValue = "") String studentIdRaw,
            @RequestParam(name = "enrollmentDate", required = false) String enrollmentDateRaw,
            @RequestParam(name = "proofKind", defaultValue = "pending") String proofKindRaw,
            @RequestParam(name = "verifiedOn", required = false) String verifiedOnRaw,
            @RequestParam(name = "firstNoticeSentOn", required = false) String firstNoticeSentOnRaw,
            @RequestParam(name = "secondNoticeSentOn", required = false) String secondNoticeSentOnRaw,
            @RequestParam(name = "lawEnforcementReferralOn", required = false) String referralOnRaw,
            @RequestParam(name = "suspiciousAffidavitFlagged", defaultValue = "false") boolean suspiciousAffidavit,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            long studentId = parseRequiredId(studentIdRaw, "Student");
            LocalDate enrollmentDate = clean(enrollmentDateRaw) == null
                    ? null
                    : parseRequiredDate(enrollmentDateRaw, "Enrollment date");
            String proofKind = requireText(proofKindRaw, "Identity proof kind");
            LocalDate verifiedOn = clean(verifiedOnRaw) == null
                    ? null
                    : parseRequiredDate(verifiedOnRaw, "Verified date");
            LocalDate firstNoticeSentOn = clean(firstNoticeSentOnRaw) == null
                    ? null
                    : parseRequiredDate(firstNoticeSentOnRaw, "First notice date");
            LocalDate secondNoticeSentOn = clean(secondNoticeSentOnRaw) == null
                    ? null
                    : parseRequiredDate(secondNoticeSentOnRaw, "Second notice date");
            LocalDate referralOn = clean(referralOnRaw) == null
                    ? null
                    : parseRequiredDate(referralOnRaw, "Law enforcement referral date");

            lifecycleService.recordIdentityVerification(
                    ctx.ds(),
                    ctx.actor(),
                    new RecordIdentityVerificationCommand(
                            studentId,
                            enrollmentDate,
                            proofKind,
                            verifiedOn,
                            firstNoticeSentOn,
                            secondNoticeSentOn,
                            referralOn,
                            suspiciousAffidavit,
                            clean(notes)));
            return seeOther("/registrar/records-requests?notice=identity_verification_saved");
        } catch (RegistrarAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/registrar/records-requests?error=" + urlEncode(ex.getMessage()));
        }
    }

    // ---- 3. Holistic Transfer-Out Wizard & 1-Click CA-60 PDF -------------------------------------------

    @GetMapping("/students/{studentId}/withdraw-wizard")
    public String withdrawWizard(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "summary", required = false) String summaryParam,
            @RequestParam(name = "recordsRequestId", required = false) String recordsRequestIdRaw,
            @RequestParam(name = "droppedSections", required = false) Integer droppedSections,
            @RequestParam(name = "assetsFlagged", required = false) Boolean assetsFlagged,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        WithdrawWizardSnapshot snapshot;
        try {
            snapshot = lifecycleService.loadWithdrawWizard(ctx.ds(), ctx.actor(), studentId);
        } catch (RegistrarAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, missing.getMessage(), missing);
        }

        String resolvedNotice = sanitizeError(summaryParam);
        if (resolvedNotice == null) {
            resolvedNotice = noticeMessage(noticeCode);
        }

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("schoolName",
                snapshot.schoolName() != null && !snapshot.schoolName().isBlank()
                        ? snapshot.schoolName()
                        : "Registrar Operations");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/students/" + studentId + "/withdraw-wizard");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("snapshot", snapshot);
        model.addAttribute("exitCodes", michiganExitCodes());
        model.addAttribute("todayIso", LocalDate.now(DISTRICT_ZONE).toString());
        model.addAttribute("lastRecordsRequestId", parsePositiveLongOrNull(recordsRequestIdRaw));
        model.addAttribute("lastDroppedSections", droppedSections);
        model.addAttribute("lastAssetsFlagged", assetsFlagged);
        model.addAttribute("notice", resolvedNotice);
        model.addAttribute("error", sanitizeError(errorParam));
        return "registrar/withdraw_wizard";
    }

    @PostMapping("/students/{studentId}/withdraw-wizard")
    public View executeHolisticWithdraw(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "exitDate", required = false) String exitDateRaw,
            @RequestParam(name = "exitCode", defaultValue = "") String exitCodeRaw,
            @RequestParam(name = "dropActiveSections", defaultValue = "false") boolean dropActiveSections,
            @RequestParam(name = "flagUnreturnedAssets", defaultValue = "false") boolean flagUnreturnedAssets,
            @RequestParam(name = "createOutboundRecordsRequest", defaultValue = "false") boolean createOutboundRecordsRequest,
            @RequestParam(name = "destinationDistrictName", required = false) String destinationDistrictName,
            @RequestParam(name = "destinationDistrictCode", required = false) String destinationDistrictCode,
            @RequestParam(name = "destinationContactEmail", required = false) String destinationContactEmail,
            @RequestParam(name = "note", required = false) String note,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            LocalDate exitDate = clean(exitDateRaw) == null
                    ? LocalDate.now(DISTRICT_ZONE)
                    : parseRequiredDate(exitDateRaw, "Exit date");
            String exitCode = requireText(exitCodeRaw, "Exit code");
            HolisticWithdrawCommand command = new HolisticWithdrawCommand(
                    exitDate,
                    exitCode,
                    dropActiveSections,
                    flagUnreturnedAssets,
                    createOutboundRecordsRequest,
                    clean(destinationDistrictName),
                    clean(destinationDistrictCode),
                    clean(destinationContactEmail),
                    clean(note));
            HolisticWithdrawResult result = lifecycleService.executeHolisticWithdraw(
                    ctx.ds(), ctx.actor(), studentId, command);

            StringBuilder target = new StringBuilder("/students/")
                    .append(studentId)
                    .append("/withdraw-wizard?notice=withdraw_completed&droppedSections=")
                    .append(result.droppedSections())
                    .append("&assetsFlagged=")
                    .append(result.assetsFlagged());
            if (result.recordsRequestId() != null) {
                target.append("&recordsRequestId=").append(result.recordsRequestId());
            }
            if (result.summary() != null && !result.summary().isBlank()) {
                target.append("&summary=").append(urlEncode(result.summary()));
            }
            return seeOther(target.toString());
        } catch (RegistrarAccessDeniedException | MissingChildTransferBlockedException blocked) {
            throw blocked;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/students/" + studentId + "/withdraw-wizard?error=" + urlEncode(ex.getMessage()));
        }
    }

    @GetMapping("/students/{studentId}/ca60.pdf")
    public ResponseEntity<byte[]> downloadCa60Pdf(
            @PathVariable("studentId") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            byte[] pdfBytes = lifecycleService.renderCa60Pdf(
                    ctx.ds(), ctx.actor(), studentId, ctx.tenant().displayName());
            byte[] safeBytes = pdfBytes == null ? new byte[0] : pdfBytes;
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .header("X-Content-Type-Options", "nosniff")
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            ContentDisposition.attachment()
                                    .filename("ca60-student-" + studentId + ".pdf", StandardCharsets.UTF_8)
                                    .build()
                                    .toString())
                    .contentType(MediaType.APPLICATION_PDF)
                    .contentLength(safeBytes.length)
                    .body(safeBytes);
        } catch (RegistrarAccessDeniedException | MissingChildTransferBlockedException blocked) {
            throw blocked;
        } catch (IllegalArgumentException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Student CA-60 record not found.", missing);
        }
    }

    // ---- Template Formatting Helpers -------------------------------------------------------------------

    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TS_FMT.format(instant.atZone(DISTRICT_ZONE));
    }

    public static String formatDate(LocalDate date) {
        if (date == null) {
            return "—";
        }
        return DATE_FMT.format(date);
    }

    public static String formatMoneyCents(int cents) {
        boolean negative = cents < 0;
        long abs = Math.abs((long) cents);
        long dollars = abs / 100;
        long rem = abs % 100;
        return String.format(Locale.US, "%s$%,d.%02d", negative ? "-" : "", dollars, rem);
    }

    public static String actionLabel(String action) {
        if (action == null || action.isBlank()) {
            return "Unspecified";
        }
        try {
            RolloverAction parsed = RolloverAction.fromDbValue(action.trim());
            if (parsed != null) {
                return parsed.displayLabel();
            }
        } catch (IllegalArgumentException ignored) {
            // Fall back to formatted label
        }
        return action.trim().replace('_', ' ');
    }

    public static String actionChipClass(String action) {
        if (action == null || action.isBlank()) {
            return "";
        }
        return switch (action.trim().toLowerCase(Locale.ROOT)) {
            case "promote" -> "b3c-chip--ok";
            case "graduate" -> "b3c-chip--info";
            case "retain", "summer_hold" -> "b3c-chip--warn";
            case "transfer_out" -> "b3c-chip--alert";
            default -> "";
        };
    }

    public static String runStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Unknown";
        }
        try {
            RolloverRunStatus parsed = RolloverRunStatus.fromDbValue(status.trim());
            if (parsed != null) {
                return parsed.displayLabel();
            }
        } catch (IllegalArgumentException ignored) {
            // Fall back
        }
        return status.trim().replace('_', ' ');
    }

    public static String runStatusChipClass(String status) {
        if (status == null || status.isBlank()) {
            return "";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "executed" -> "b3c-chip--ok";
            case "preview" -> "b3c-chip--info";
            case "rolled_back" -> "b3c-chip--warn";
            default -> "";
        };
    }

    public static String directionLabel(String direction) {
        if (direction == null || direction.isBlank()) {
            return "Unknown";
        }
        try {
            RecordsDirection parsed = RecordsDirection.fromDbValue(direction.trim());
            if (parsed != null) {
                return parsed.displayLabel();
            }
        } catch (IllegalArgumentException ignored) {
            // Fall back
        }
        return direction.trim();
    }

    public static String directionChipClass(String direction) {
        if (direction == null || direction.isBlank()) {
            return "";
        }
        return switch (direction.trim().toLowerCase(Locale.ROOT)) {
            case "inbound" -> "b3c-chip--info";
            case "outbound" -> "b3c-chip--plan";
            default -> "";
        };
    }

    public static String recordsStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Unknown";
        }
        try {
            RecordsRequestStatus parsed = RecordsRequestStatus.fromDbValue(status.trim());
            if (parsed != null) {
                return parsed.displayLabel();
            }
        } catch (IllegalArgumentException ignored) {
            // Fall back
        }
        return status.trim().replace('_', ' ');
    }

    public static String recordsStatusChipClass(String status, boolean overdue) {
        if (overdue) {
            return "b3c-chip--alert";
        }
        if (status == null || status.isBlank()) {
            return "";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "complete", "received" -> "b3c-chip--ok";
            case "sent" -> "b3c-chip--info";
            case "overdue" -> "b3c-chip--alert";
            default -> "b3c-chip--warn";
        };
    }

    public static String daysRemainingLabel(RecordsTransferRow row) {
        if (row == null) {
            return "—";
        }
        if (row.completedDate() != null
                || "complete".equalsIgnoreCase(row.status())
                || "received".equalsIgnoreCase(row.status())) {
            return row.completedDate() != null ? "Completed " + row.completedDate().toString() : "Completed";
        }
        if (row.overdue() || row.daysRemaining() < 0) {
            long past = Math.abs(row.daysRemaining());
            return past == 0 ? "Overdue today" : "Overdue by " + past + " day(s)";
        }
        if (row.daysRemaining() == 0) {
            return "Due today";
        }
        return row.daysRemaining() + " day(s) remaining";
    }

    public static String studentStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Unknown";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "active" -> "Active";
            case "withdrawn" -> "Withdrawn";
            case "graduated" -> "Graduated";
            case "transferred" -> "Transferred";
            default -> status.trim();
        };
    }

    public static String missingChildStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Unknown";
        }
        try {
            return MissingChildFlagStatus.fromDbValue(status).displayLabel();
        } catch (IllegalArgumentException ignored) {
            return status.trim().replace('_', ' ');
        }
    }

    public static String missingChildStatusChipClass(String status, boolean removalOverdue) {
        if (removalOverdue) {
            return "b3c-chip--alert";
        }
        if (status == null || status.isBlank()) {
            return "";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "active" -> "b3c-chip--alert";
            case "cancelled_pending_removal" -> "b3c-chip--warn";
            case "removed" -> "b3c-chip--ok";
            default -> "";
        };
    }

    public static String identityProofLabel(String proofKind) {
        if (proofKind == null || proofKind.isBlank()) {
            return "Pending Proof";
        }
        try {
            return IdentityProofKind.fromDbValue(proofKind).displayLabel();
        } catch (IllegalArgumentException ignored) {
            return proofKind.trim().replace('_', ' ');
        }
    }

    public static String identityStatusLabel(IdentityVerificationRow row) {
        if (row == null) {
            return "Unknown";
        }
        if (row.suspiciousAffidavitFlagged() && row.lawEnforcementReferralOn() == null) {
            return "Suspicious Affidavit — Refer";
        }
        if (row.lawEnforcementReferralOn() != null) {
            return "Referred to Law Enforcement";
        }
        if (!IdentityProofKind.PENDING.dbValue().equalsIgnoreCase(row.proofKind())) {
            return "Verified";
        }
        if (row.overdueSixtyDay()) {
            return "Past Day 60 — Refer";
        }
        if (row.overdueThirtyDay()) {
            return "Past Day 30 — Notice Due";
        }
        return "Within 30-Day Window";
    }

    public static String identityStatusChipClass(IdentityVerificationRow row) {
        if (row == null) {
            return "";
        }
        if (row.suspiciousAffidavitFlagged() || row.overdueSixtyDay()) {
            return "b3c-chip--alert";
        }
        if (row.lawEnforcementReferralOn() != null) {
            return "b3c-chip--info";
        }
        if (!IdentityProofKind.PENDING.dbValue().equalsIgnoreCase(row.proofKind())) {
            return "b3c-chip--ok";
        }
        return row.overdueThirtyDay() ? "b3c-chip--warn" : "b3c-chip--info";
    }

    public static String rolloverJobStateLabel(String state) {
        if (state == null || state.isBlank()) {
            return "Queued";
        }
        return switch (state.trim().toLowerCase(Locale.ROOT)) {
            case "running" -> "Running";
            case "retrying" -> "Retrying";
            case "queued" -> "Queued";
            default -> state.trim();
        };
    }

    public static String rolloverJobOperationLabel(String operation) {
        if (RolloverAsyncDispatcher.OPERATION_ROLLBACK.equalsIgnoreCase(operation == null ? "" : operation.trim())) {
            return "Year-End Rollover Rollback";
        }
        return "Year-End Rollover Execution";
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private RolloverAsyncDispatcher resolveAsyncDispatcher() {
        if (rolloverAsyncDispatcherProvider == null) {
            return null;
        }
        RolloverAsyncDispatcher dispatcher = rolloverAsyncDispatcherProvider.getIfAvailable();
        return (dispatcher != null && dispatcher.isAvailable()) ? dispatcher : null;
    }

    private Context resolveContext(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Number id) || id.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to access Registrar Operations.");
        }
        DataSource ds = pools.primaryFor(tenant);
        return new Context(tenant, ds, id.longValue());
    }

    private List<StudentPickerOption> loadStudentsForPicker(DataSource ds, long actor) {
        ScopeFilter filter = studentScopes.viewFilter(ds, actor);
        if (filter.isNone()) {
            return List.of();
        }
        String sql = "SELECT TOP (500) s.id, s.school_id, s.sis_id, s.first_name, s.last_name, "
                + "s.preferred_first_name, s.grade_level, s.status "
                + "FROM dbo.students s "
                + "WHERE " + filter.sql() + " "
                + "ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC";
        return JdbcClient.create(ds)
                .sql(sql)
                .params(filter.params())
                .query((rs, rowNum) -> {
                    String preferred = rs.getString("preferred_first_name");
                    String first = rs.getString("first_name");
                    String last = rs.getString("last_name");
                    String effectiveFirst = (preferred != null && !preferred.isBlank())
                            ? preferred.trim()
                            : (first != null ? first.trim() : "");
                    String display = (last != null ? last.trim() : "") + ", " + effectiveFirst;
                    return new StudentPickerOption(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            display,
                            rs.getString("sis_id"),
                            rs.getString("grade_level"),
                            rs.getString("status"));
                })
                .list();
    }

    private static Long lookupStudentSchoolId(DataSource ds, long studentId) {
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElse(null);
    }

    private static List<RolloverOverrideUpdate> parseOverrideUpdates(Map<String, String> allParams) {
        Map<Long, Map<String, String>> grouped = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : allParams.entrySet()) {
            Matcher m = DECISION_PARAM.matcher(entry.getKey());
            if (!m.matches()) {
                continue;
            }
            long decisionId = Long.parseLong(m.group(1));
            if (decisionId <= 0) {
                continue;
            }
            grouped.computeIfAbsent(decisionId, k -> new LinkedHashMap<>())
                    .put(m.group(2), entry.getValue());
        }

        List<RolloverOverrideUpdate> updates = new ArrayList<>();
        for (Map.Entry<Long, Map<String, String>> entry : grouped.entrySet()) {
            long decisionId = entry.getKey();
            Map<String, String> fields = entry.getValue();
            String action = clean(fields.get("action"));
            String targetSchoolRaw = clean(fields.get("targetSchoolId"));
            String targetGrade = clean(fields.get("targetGrade"));
            String note = clean(fields.get("note"));

            // If baseline orig[id][*] markers are supplied by the browser form, skip unmodified rows.
            String origPrefix = "orig[" + decisionId + "]";
            boolean hasBaseline = allParams.containsKey(origPrefix + "[action]")
                    || allParams.containsKey(origPrefix + "[targetSchoolId]")
                    || allParams.containsKey(origPrefix + "[targetGrade]")
                    || allParams.containsKey(origPrefix + "[note]");
            if (hasBaseline) {
                String origAction = clean(allParams.get(origPrefix + "[action]"));
                String origSchool = clean(allParams.get(origPrefix + "[targetSchoolId]"));
                String origGrade = clean(allParams.get(origPrefix + "[targetGrade]"));
                String origNote = clean(allParams.get(origPrefix + "[note]"));
                if (Objects.equals(action, origAction)
                        && Objects.equals(targetSchoolRaw, origSchool)
                        && Objects.equals(targetGrade, origGrade)
                        && Objects.equals(note, origNote)) {
                    continue;
                }
            }

            if (action == null) {
                continue;
            }
            Long targetSchoolId = parseOptionalId(targetSchoolRaw, "Target school");
            updates.add(new RolloverOverrideUpdate(decisionId, action, targetSchoolId, targetGrade, note));
        }
        return updates;
    }

    private static Long extractRunId(Object created) {
        if (created instanceof RolloverRunSummary summary) {
            return summary.id();
        }
        if (created instanceof Number n && n.longValue() > 0) {
            return n.longValue();
        }
        return null;
    }

    private static String rolloverRedirect(Long runId, String noticeCode, String errorMessage) {
        StringBuilder sb = new StringBuilder("/registrar/rollover");
        boolean hasQuery = false;
        if (runId != null && runId > 0) {
            sb.append("?runId=").append(runId);
            hasQuery = true;
        }
        if (noticeCode != null && !noticeCode.isBlank()) {
            sb.append(hasQuery ? "&" : "?").append("notice=").append(noticeCode);
            hasQuery = true;
        }
        if (errorMessage != null && !errorMessage.isBlank()) {
            sb.append(hasQuery ? "&" : "?").append("error=").append(urlEncode(errorMessage));
        }
        return sb.toString();
    }

    private static String buildRolloverFilterSuffix(Long schoolId, String grade, String action) {
        StringBuilder sb = new StringBuilder();
        if (schoolId != null && schoolId > 0) {
            sb.append("&schoolId=").append(schoolId);
        }
        if (grade != null) {
            sb.append("&grade=").append(urlEncode(grade));
        }
        if (action != null) {
            sb.append("&action=").append(urlEncode(action));
        }
        return sb.toString();
    }

    private static Map<String, String> michiganExitCodes() {
        Map<String, String> fromPack = StateCompliancePacks.find("MI")
                .map(StateCompliancePack::exitCodes)
                .orElse(Map.of());
        if (!fromPack.isEmpty()) {
            return fromPack;
        }
        Map<String, String> fallback = new LinkedHashMap<>();
        fallback.put("08", "Enrolled in another public school district in Michigan");
        fallback.put("09", "Moved out of state");
        fallback.put("14", "Enrolled in home school");
        fallback.put("15", "Enrolled in non-public school");
        fallback.put("01", "Graduated from general education with a high school diploma");
        fallback.put("07", "Dropped out of school");
        fallback.put("16", "Unknown");
        return Collections.unmodifiableMap(fallback);
    }

    private static long parseRequiredId(String raw, String label) {
        Long value = parseOptionalId(raw, label);
        if (value == null) {
            throw new IllegalArgumentException(label + " is required.");
        }
        return value;
    }

    private static Long parseOptionalId(String raw, String label) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            return null;
        }
        try {
            long value = Long.parseLong(trimmed);
            if (value <= 0) {
                throw new IllegalArgumentException(label + " must be a positive identifier.");
            }
            return value;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(label + " is invalid.");
        }
    }

    private static Long parsePositiveLongOrNull(String raw) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            return null;
        }
        try {
            long val = Long.parseLong(trimmed);
            return val > 0 ? val : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static LocalDate parseRequiredDate(String raw, String label) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            throw new IllegalArgumentException(label + " is required.");
        }
        try {
            return LocalDate.parse(trimmed);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException(label + " must use YYYY-MM-DD format.");
        }
    }

    private static String requireText(String raw, String label) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            throw new IllegalArgumentException(label + " is required.");
        }
        return trimmed;
    }

    private static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String sanitizeError(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() > 320 ? trimmed.substring(0, 320) : trimmed;
    }

    private static String urlEncode(String raw) {
        String safe = (raw == null || raw.isBlank()) ? "Action could not be completed." : raw.trim();
        if (safe.length() > 280) {
            safe = safe.substring(0, 280);
        }
        return URLEncoder.encode(safe, StandardCharsets.UTF_8);
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static View seeOther(String target) {
        RedirectView view = new RedirectView(target, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static String noticeMessage(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "feeder_saved" -> "School feeder progression rule saved.";
            case "feeder_deleted" -> "School feeder rule removed.";
            case "preview_created" -> "Year-end rollover preview generated. Review and override decisions before executing.";
            case "overrides_saved" -> "Student rollover overrides saved.";
            case "rollover_executed" -> "Year-end rollover executed and target-year enrollments created.";
            case "rollover_queued" -> "Year-end rollover queued for background execution. Refresh this page to check progress.";
            case "rollover_rolled_back" -> "Year-end rollover run rolled back cleanly.";
            case "rollback_queued" -> "Year-end rollover rollback queued for background execution. Refresh this page to check progress.";
            case "records_request_created" -> "MCL 380.1135 14-day records transfer request created.";
            case "records_request_updated" -> "Records transfer request status updated.";
            case "missing_child_flagged" -> "MCL 380.1134 missing-child hold placed. Outbound transfers and CA-60 PDF exports are blocked.";
            case "missing_child_cancelled" -> "Law enforcement cancellation logged. Complete tag removal within 7 calendar days per MCL 380.1134(4).";
            case "missing_child_removed" -> "Missing-child record tag removal completed and audited.";
            case "identity_verification_saved" -> "MCL 380.1135 student identity verification status saved.";
            case "withdraw_completed" -> "Holistic withdrawal completed. Download the CA-60 PDF or monitor the records request below.";
            default -> null;
        };
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long actor) {}
}
