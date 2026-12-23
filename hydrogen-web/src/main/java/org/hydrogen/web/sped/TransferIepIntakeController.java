package org.hydrogen.web.sped;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedDistrictSettingsService;
import org.hydrogen.domain.sped.SpedNotFoundException;
import org.hydrogen.domain.sped.SpedValidationException;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.CommitTransferDraftCommand;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.CommitTransferDraftResult;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.IntakeAiPosture;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.ParseDraftRequest;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.ParsedAccommodation;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.ParsedGoal;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.ParsedService;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.TransferIepDraft;
import org.hydrogen.domain.sped.intake.TransferIepParserService;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.DisabilityCategorySpec;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.LreSettingSpec;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.ModelAndView;

/**
 * Web controller for the strictly human-reviewed Transfer IEP Intake workflow
 * ({@code /sped/transfer-intake/**}, {@code T2-09}, {@code V093}).
 *
 * <p>Security &amp; compliance invariants:
 * <ul>
 *   <li>Requires {@code sped.transfer_intake} AND Tier 2+ {@code FULL_PLAN} Special Education access;
 *       Tier 1 classroom teachers always receive {@code 403 Forbidden}.</li>
 *   <li>Every handler is audited with {@link AuditsStudentAccess}, enforces {@code Cache-Control: private, no-store},
 *       {@code Vary: Cookie}, and {@code X-Content-Type-Options: nosniff}, and requires Spring Security CSRF on POSTs.</li>
 *   <li>{@code POST /sped/transfer-intake/parse} creates ONLY a {@code pending_review} staging draft in
 *       {@code dbo.transfer_iep_intake_drafts} and NEVER writes to {@code dbo.support_plans} or Tier 3
 *       {@code dbo.plan_clinical_notes}.</li>
 *   <li>{@code POST /sped/transfer-intake/{draftId}/commit} requires explicit {@code staffAttested=true}
 *       before creating a {@code transferred_in} support plan draft and redirecting to the IEP Writing Studio.</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "sped_transfer_iep_intake")
public class TransferIepIntakeController {

    private static final String FLASH_NOTICE_KEY = "hydrogen.sped.notice.transfer_intake";
    private static final String FLASH_ERROR_KEY = "hydrogen.sped.error.transfer_intake";

    private final SpedWeb web;
    private final SpedAccessService accessService;
    private final TransferIepParserService parserService;
    private final SpedDistrictSettingsService settingsService;

    @Autowired
    public TransferIepIntakeController(
            SpedWeb web,
            SpedAccessService accessService,
            TransferIepParserService parserService,
            ObjectProvider<SpedDistrictSettingsService> settingsServiceProvider) {
        this.web = Objects.requireNonNull(web, "web");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.parserService = Objects.requireNonNull(parserService, "parserService");
        this.settingsService = settingsServiceProvider != null ? settingsServiceProvider.getIfAvailable() : null;
    }

    @ExceptionHandler(SpedAccessDeniedException.class)
    public ResponseEntity<Void> handleDenied(SpedAccessDeniedException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    @ExceptionHandler(SpedNotFoundException.class)
    public ResponseEntity<Void> handleNotFound(SpedNotFoundException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
    }

    @ExceptionHandler(SpedValidationException.class)
    public ResponseEntity<String> handleValidation(SpedValidationException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT)
                .body(ex.getMessage() != null ? ex.getMessage() : "Invalid transfer IEP intake request.");
    }

    // ---- GET /sped/transfer-intake (Intake Queue & Upload / Paste Form) --------------------------------

    @GetMapping("/sped/transfer-intake")
    @AuditsStudentAccess(action = "sped_transfer_iep_intake")
    public ModelAndView intakeIndex(
            @RequestParam(name = "status", required = false, defaultValue = "all") String status,
            @RequestParam(name = "studentId", required = false) Long preselectStudentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        parserService.requireIntakeDeskAccess(ds, actor);

        String cleanStatus = normalizeStatusFilter(status);
        List<TransferIepDraft> drafts = parserService.listDrafts(ds, actor, cleanStatus);
        SpedWeb.PermissionSchoolScope scope = SpedWeb.resolvePermissionSchoolScope(
                ds, actor, List.of(TransferIepDraftModels.PERM_TRANSFER_INTAKE));
        List<SpedWeb.StudentOption> students = SpedWeb.listActiveStudents(ds, scope);
        IntakeAiPosture aiPosture = parserService.evaluateAiPosture(ds);

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/sped/transfer-intake");
        model.put("statusFilter", cleanStatus);
        model.put("preselectStudentId", preselectStudentId);
        model.put("drafts", drafts);
        model.put("students", students);
        model.put("aiPosture", aiPosture);
        model.put("notice", takeFlash(request, FLASH_NOTICE_KEY));
        model.put("error", takeFlash(request, FLASH_ERROR_KEY));
        SpedWeb.putPivotFlags(model, web.pivotFlags(accessService, actor));
        return web.page("sped/transfer_intake", model);
    }

    // ---- POST /sped/transfer-intake/parse (Stages Draft ONLY; Never Touches dbo.support_plans) ---------

    @PostMapping("/sped/transfer-intake/parse")
    @AuditsStudentAccess(action = "sped_transfer_iep_intake")
    public ModelAndView parseDraft(
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "pdfFile", required = false) MultipartFile pdfFile,
            @RequestParam(name = "file", required = false) MultipartFile fileAlias,
            @RequestParam(name = "pastedText", required = false) String pastedText,
            @RequestParam(name = "sourceFilename", required = false) String sourceFilename,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        parserService.requireIntakeDeskAccess(ds, actor);

        if (studentId == null || studentId <= 0) {
            flash(request, FLASH_ERROR_KEY, "Select a student before parsing a transfer IEP.");
            return web.redirect("/sped/transfer-intake");
        }

        MultipartFile upload = (pdfFile != null && !pdfFile.isEmpty()) ? pdfFile : fileAlias;
        byte[] pdfBytes = null;
        String effectiveName = SpedWeb.clean(sourceFilename);
        if (upload != null && !upload.isEmpty()) {
            if (upload.getSize() > TransferIepDraftModels.MAX_PDF_BYTES) {
                flash(request, FLASH_ERROR_KEY, "Uploaded PDF exceeds the 10 MB maximum file size.");
                return web.redirect("/sped/transfer-intake");
            }
            try {
                pdfBytes = upload.getBytes();
            } catch (IOException ex) {
                flash(request, FLASH_ERROR_KEY, "Could not read the uploaded PDF file.");
                return web.redirect("/sped/transfer-intake");
            }
            if (effectiveName == null) {
                effectiveName = upload.getOriginalFilename();
            }
        }

        try {
            TransferIepDraft created = parserService.parseAndSaveDraft(
                    ds,
                    actor,
                    new ParseDraftRequest(studentId, null, effectiveName, pdfBytes, pastedText));
            flash(
                    request,
                    FLASH_NOTICE_KEY,
                    "Transfer IEP parsed into a staging draft for human review. No support plan has been created yet.");
            return web.redirect("/sped/transfer-intake/" + created.id());
        } catch (SpedValidationException ex) {
            flash(request, FLASH_ERROR_KEY, ex.getMessage());
            return web.redirect("/sped/transfer-intake");
        }
    }

    // ---- GET /sped/transfer-intake/{draftId} (Side-by-Side Source Excerpt & Editable Review Form) ------

    @GetMapping("/sped/transfer-intake/{draftId}")
    @AuditsStudentAccess(action = "sped_transfer_iep_intake")
    public ModelAndView reviewDraft(
            @PathVariable("draftId") long draftId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();

        TransferIepDraft draft = parserService.getDraft(ds, actor, draftId);
        return buildReviewModelAndView(
                ds,
                actor,
                request,
                draft,
                takeFlash(request, FLASH_NOTICE_KEY),
                takeFlash(request, FLASH_ERROR_KEY),
                HttpStatus.OK);
    }

    // ---- POST /sped/transfer-intake/{draftId}/commit (Requires Mandatory staffAttested=true) -----------

    @PostMapping("/sped/transfer-intake/{draftId}/commit")
    @AuditsStudentAccess(action = "sped_transfer_iep_intake")
    public ModelAndView commitDraft(
            @PathVariable("draftId") long draftId,
            @RequestParam(name = "staffAttested", required = false) String staffAttested,
            @RequestParam(name = "planType", required = false) String planType,
            @RequestParam(name = "primaryDisabilityCode", required = false) String primaryDisabilityCode,
            @RequestParam(name = "effectiveOn", required = false) String effectiveOn,
            @RequestParam(name = "annualReviewDueOn", required = false) String annualReviewDueOn,
            @RequestParam(name = "reevalDueOn", required = false) String reevalDueOn,
            @RequestParam(name = "lreCode", required = false) String lreCode,
            @RequestParam(name = "lreGenEdPct", required = false) String lreGenEdPct,
            @RequestParam(name = "plaafpAcademic", required = false) String plaafpAcademic,
            @RequestParam(name = "plaafpFunctional", required = false) String plaafpFunctional,
            @RequestParam(name = "caseManagerUserId", required = false) String caseManagerUserId,
            @RequestParam(name = "goalDomain", required = false) List<String> goalDomains,
            @RequestParam(name = "goalText", required = false) List<String> goalTexts,
            @RequestParam(name = "goalBaseline", required = false) List<String> goalBaselines,
            @RequestParam(name = "goalTargetCriteria", required = false) List<String> goalTargetCriteria,
            @RequestParam(name = "goalTargetDate", required = false) List<String> goalTargetDates,
            @RequestParam(name = "accCategory", required = false) List<String> accCategories,
            @RequestParam(name = "accDescription", required = false) List<String> accDescriptions,
            @RequestParam(name = "accScope", required = false) List<String> accScopes,
            @RequestParam(name = "accHostVisible", required = false) List<String> accHostVisibles,
            @RequestParam(name = "svcType", required = false) List<String> svcTypes,
            @RequestParam(name = "svcProviderRole", required = false) List<String> svcProviderRoles,
            @RequestParam(name = "svcMinutes", required = false) List<String> svcMinutes,
            @RequestParam(name = "svcFrequency", required = false) List<String> svcFrequencies,
            @RequestParam(name = "svcSetting", required = false) List<String> svcSettings,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        parserService.requireIntakeDeskAccess(ds, actor);

        boolean attested = SpedWeb.ticked(staffAttested);
        TransferIepDraft existing = parserService.getDraft(ds, actor, draftId);

        List<ParsedGoal> goals = assembleGoals(goalDomains, goalTexts, goalBaselines, goalTargetCriteria, goalTargetDates);
        List<ParsedAccommodation> accommodations = assembleAccommodations(
                accCategories, accDescriptions, accScopes, accHostVisibles);
        List<ParsedService> services = assembleServices(
                svcTypes, svcProviderRoles, svcMinutes, svcFrequencies, svcSettings);

        CommitTransferDraftCommand cmd = new CommitTransferDraftCommand(
                draftId,
                attested,
                SpedWeb.clean(planType) != null ? SpedWeb.clean(planType) : existing.payload().planType(),
                SpedWeb.clean(primaryDisabilityCode),
                SpedWeb.parseDateOrNull(effectiveOn),
                SpedWeb.parseDateOrNull(annualReviewDueOn),
                SpedWeb.parseDateOrNull(reevalDueOn),
                SpedWeb.clean(lreCode),
                SpedWeb.parseBigDecimalOrNull(lreGenEdPct),
                SpedWeb.clean(plaafpAcademic),
                SpedWeb.clean(plaafpFunctional),
                SpedWeb.parseLongOrNull(caseManagerUserId),
                goals,
                accommodations,
                services);

        try {
            CommitTransferDraftResult result = parserService.commitDraft(ds, actor, cmd);
            SpedWeb.flashNotice(
                    request,
                    SpedWeb.NoticePage.STUDENT,
                    "Transferred-in IEP draft created after staff review. Complete IEP team verification in the Writing Studio.");
            return web.redirect("/students/" + result.studentId() + "/sped/plans/" + result.supportPlanId() + "/write");
        } catch (SpedValidationException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_CONTENT.value());
            return buildReviewModelAndView(
                    ds,
                    actor,
                    request,
                    existing,
                    null,
                    ex.getMessage(),
                    HttpStatus.UNPROCESSABLE_CONTENT);
        }
    }

    // ---- POST /sped/transfer-intake/{draftId}/discard --------------------------------------------------

    @PostMapping("/sped/transfer-intake/{draftId}/discard")
    @AuditsStudentAccess(action = "sped_transfer_iep_intake")
    public ModelAndView discardDraft(
            @PathVariable("draftId") long draftId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        parserService.discardDraft(ds, actor, draftId);
        flash(request, FLASH_NOTICE_KEY, "Transfer IEP intake draft discarded. No support plan was created.");
        return web.redirect("/sped/transfer-intake");
    }

    // ---- View & Form Assembly Helpers ------------------------------------------------------------------

    private ModelAndView buildReviewModelAndView(
            DataSource ds,
            long actor,
            HttpServletRequest request,
            TransferIepDraft draft,
            String notice,
            String error,
            HttpStatus status) {
        List<DisabilityCategorySpec> disabilityCategories = settingsService != null
                ? settingsService.compliancePack().disabilityCategories()
                : List.of();
        List<LreSettingSpec> lreSettings = settingsService != null
                ? settingsService.compliancePack().lreSettings()
                : List.of();
        Map<String, String> disabilityMap = SpedLabels.disabilityLabelMap(disabilityCategories);
        Map<String, String> lreMap = SpedLabels.lreLabelMap(lreSettings);
        List<SpedWeb.StaffOption> staffOptions = SpedWeb.listActiveStaff(ds);
        IntakeAiPosture aiPosture = parserService.evaluateAiPosture(ds);
        boolean canCommit = draft.isPendingReview()
                && accessService.canCreatePlan(ds, actor, draft.studentId(), draft.schoolId(), draft.payload().planType());

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/sped/transfer-intake/" + draft.id());
        model.put("draft", draft);
        model.put("aiPosture", aiPosture);
        model.put("canCommit", canCommit);
        model.put("disabilityCategories", disabilityCategories);
        model.put("lreSettings", lreSettings);
        model.put("disabilityMap", disabilityMap);
        model.put("lreMap", lreMap);
        model.put("staffOptions", staffOptions);
        model.put("notice", notice);
        model.put("error", error);
        SpedWeb.putPivotFlags(model, web.pivotFlags(accessService, actor));

        ModelAndView mav = web.page("sped/transfer_intake_review", model);
        mav.setStatus(status);
        return mav;
    }

    private static List<ParsedGoal> assembleGoals(
            List<String> domains,
            List<String> texts,
            List<String> baselines,
            List<String> criteria,
            List<String> targetDates) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        List<ParsedGoal> out = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            String text = SpedWeb.clean(texts.get(i));
            if (text == null) {
                continue;
            }
            String domain = SpedWeb.clean(getAt(domains, i));
            String baseline = SpedWeb.clean(getAt(baselines, i));
            String target = SpedWeb.clean(getAt(criteria, i));
            LocalDate date = SpedWeb.parseDateOrNull(getAt(targetDates, i));
            out.add(new ParsedGoal(
                    domain != null ? domain : "Academic",
                    text,
                    baseline,
                    target,
                    date,
                    null,
                    BigDecimal.ONE));
        }
        return List.copyOf(out);
    }

    private static List<ParsedAccommodation> assembleAccommodations(
            List<String> categories,
            List<String> descriptions,
            List<String> scopes,
            List<String> hostVisibles) {
        if (descriptions == null || descriptions.isEmpty()) {
            return List.of();
        }
        List<ParsedAccommodation> out = new ArrayList<>();
        for (int i = 0; i < descriptions.size(); i++) {
            String desc = SpedWeb.clean(descriptions.get(i));
            if (desc == null) {
                continue;
            }
            String cat = SpedWeb.clean(getAt(categories, i));
            String scope = SpedWeb.clean(getAt(scopes, i));
            String hostRaw = getAt(hostVisibles, i);
            boolean hostVisible = hostRaw == null ? true : SpedWeb.ticked(hostRaw);
            out.add(new ParsedAccommodation(
                    cat != null ? cat : "instructional",
                    desc,
                    hostVisible,
                    scope != null ? scope : "classroom",
                    null,
                    BigDecimal.ONE));
        }
        return List.copyOf(out);
    }

    private static List<ParsedService> assembleServices(
            List<String> types,
            List<String> providerRoles,
            List<String> minutesList,
            List<String> frequencies,
            List<String> settings) {
        if (types == null || types.isEmpty()) {
            return List.of();
        }
        List<ParsedService> out = new ArrayList<>();
        for (int i = 0; i < types.size(); i++) {
            String type = SpedWeb.clean(types.get(i));
            if (type == null) {
                continue;
            }
            String role = SpedWeb.clean(getAt(providerRoles, i));
            BigDecimal mins = SpedWeb.parseBigDecimalOrNull(getAt(minutesList, i));
            if (mins == null || mins.compareTo(BigDecimal.ZERO) < 0) {
                mins = BigDecimal.ZERO;
            }
            String freq = SpedWeb.clean(getAt(frequencies, i));
            String setting = SpedWeb.clean(getAt(settings, i));
            out.add(new ParsedService(
                    type,
                    role,
                    mins,
                    freq != null ? freq : "week",
                    setting,
                    null,
                    BigDecimal.ONE));
        }
        return List.copyOf(out);
    }

    private static String getAt(List<String> list, int index) {
        if (list == null || index < 0 || index >= list.size()) {
            return null;
        }
        return list.get(index);
    }

    private static String normalizeStatusFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return "all";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case TransferIepDraftModels.STATUS_PENDING_REVIEW,
                    TransferIepDraftModels.STATUS_COMMITTED_DRAFT,
                    TransferIepDraftModels.STATUS_DISCARDED -> norm;
            default -> "all";
        };
    }

    /** Clean human-readable label for a transfer intake draft review status. */
    public static String reviewStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Pending review";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case TransferIepDraftModels.STATUS_PENDING_REVIEW -> "Pending review";
            case TransferIepDraftModels.STATUS_COMMITTED_DRAFT -> "Committed to draft plan";
            case TransferIepDraftModels.STATUS_DISCARDED -> "Discarded";
            default -> SpedLabels.humanizeFallback(status);
        };
    }

    /** Formats a 0.00–1.00 confidence BigDecimal as a clean whole-number percentage string (e.g. "85%"). */
    public static String confidencePercent(BigDecimal value) {
        if (value == null) {
            return "0%";
        }
        return value.multiply(BigDecimal.valueOf(100))
                .setScale(0, java.math.RoundingMode.HALF_UP)
                .toPlainString() + "%";
    }

    private static void flash(HttpServletRequest request, String key, String value) {
        if (value != null && !value.isBlank()) {
            request.getSession(true).setAttribute(key, value);
        }
    }

    private static String takeFlash(HttpServletRequest request, String key) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object val = session.getAttribute(key);
        if (val != null) {
            session.removeAttribute(key);
        }
        return val instanceof String s ? s : null;
    }
}
