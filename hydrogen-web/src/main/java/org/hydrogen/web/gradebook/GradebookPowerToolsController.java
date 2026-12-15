package org.hydrogen.web.gradebook;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.grading.gradebook.AssignmentAttachmentService;
import org.hydrogen.domain.grading.gradebook.GradebookAccessService;
import org.hydrogen.domain.grading.gradebook.GradebookModels.AccessibleSection;
import org.hydrogen.domain.grading.gradebook.GradebookModels.AssignmentRecord;
import org.hydrogen.domain.grading.gradebook.GradebookModels.MutationResult;
import org.hydrogen.domain.grading.gradebook.GradebookModels.SectionGradebookView;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.AttachmentDownload;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.AttachmentMetadata;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.BulkFillAction;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.BulkFillResult;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.CopyAssignmentsResult;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.GradebookPowerToolsAccessDeniedException;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.LatePenaltyPolicy;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.MissingWorkOutreachDraftResult;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.MissingWorkOutreachPreview;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsService;
import org.hydrogen.domain.grading.gradebook.GradebookService;
import org.hydrogen.domain.grading.gradebook.LatePenaltyPolicyCalculator;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

/**
 * Track 2C Teacher Everyday Gradebook Power Tools web controller:
 * <ul>
 *   <li>Assignment column bulk fill ({@code POST /gradebook/sections/{id}/assignments/{aid}/bulk-fill} and
 *       {@code POST /gradebook/sections/{id}/scores/bulk-fill})</li>
 *   <li>Copy assignments across sections ({@code GET/POST /gradebook/sections/{id}/copy-assignments})</li>
 *   <li>Per-section late-work penalty policy ({@code GET/POST /gradebook/sections/{id}/late-policy})</li>
 *   <li>Assignment file attachments ({@code GET /gradebook/sections/{id}/attachments},
 *       {@code POST .../assignments/{aid}/attachments}, {@code GET /gradebook/attachments/{attId}},
 *       {@code POST /gradebook/attachments/{attId}/delete})</li>
 *   <li>FERPA-isolated missing-work family outreach ({@code GET/POST /gradebook/sections/{id}/missing-work-outreach})</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/gradebook")
@AuditsStudentAccess(action = "gradebook_power_tools")
public class GradebookPowerToolsController {

    private static final String ERROR_ATTRIBUTE = "hydrogen.gradebook.power_tools.error";
    private static final BigDecimal DEFAULT_OUTREACH_THRESHOLD = new BigDecimal("70.00");

    private final GradebookWeb web;
    private final GradebookAccessService access;
    private final GradebookService gradebook;
    private final GradebookPowerToolsService powerTools;
    private final AssignmentAttachmentService attachments;

    public GradebookPowerToolsController(
            GradebookWeb web,
            GradebookAccessService access,
            GradebookService gradebook,
            GradebookPowerToolsService powerTools,
            AssignmentAttachmentService attachments) {
        this.web = web;
        this.access = access;
        this.gradebook = gradebook;
        this.powerTools = powerTools;
        this.attachments = attachments;
    }

    @ExceptionHandler(GradebookPowerToolsAccessDeniedException.class)
    public void handleDenied(GradebookPowerToolsAccessDeniedException ex) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
    }

    // ---- 1. Assignment Column Bulk Fill ---------------------------------------------------------------------

    @PostMapping("/sections/{sectionId}/assignments/{assignmentId}/bulk-fill")
    @AuditsStudentAccess(action = "bulk_filled_gradebook_column")
    public ModelAndView bulkFillByPath(
            @PathVariable("sectionId") long sectionId,
            @PathVariable("assignmentId") long assignmentId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        return handleBulkFill(sectionId, assignmentId, form, request, response);
    }

    @PostMapping("/sections/{sectionId}/scores/bulk-fill")
    @AuditsStudentAccess(action = "bulk_filled_gradebook_column")
    public ModelAndView bulkFillByForm(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        Long assignmentId = GradebookWeb.parsePositiveLongOrNull(form.get("assignmentId"));
        if (assignmentId == null) {
            web.noStore(response);
            long actor = GradebookWeb.actor(request);
            if (!powerTools.canUsePowerTools(web.ds(), actor, sectionId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
            Long periodId = GradebookWeb.parsePositiveLongOrNull(form.get("gradingPeriodId"));
            flashError(request, "Select an assignment before applying a bulk fill.");
            return web.redirect(GradebookWeb.sectionUrl(sectionId, periodId, "scores"));
        }
        return handleBulkFill(sectionId, assignmentId, form, request, response);
    }

    private ModelAndView handleBulkFill(
            long sectionId,
            long assignmentId,
            Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = GradebookWeb.actor(request);
        if (!powerTools.canUsePowerTools(web.ds(), actor, sectionId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        Long periodId = GradebookWeb.parsePositiveLongOrNull(form.get("gradingPeriodId"));
        BulkFillAction action = BulkFillAction.fromParam(form.get("action")).orElse(null);
        BigDecimal scoreValue = GradebookWeb.parseDecimalOrNull(form.get("scoreValue"));

        if (action == null) {
            flashError(request, "Select a valid bulk fill action.");
            return web.redirect(GradebookWeb.sectionUrl(sectionId, periodId, "scores"));
        }

        BulkFillResult result = powerTools.bulkFillColumn(
                web.ds(), actor, sectionId, assignmentId, action, scoreValue);
        if (!result.ok()) {
            flashError(request, result.error());
        } else {
            String summary = switch (result.action()) {
                case CLEAR_COLUMN -> "Cleared " + result.affectedCount() + " scores from the assignment column.";
                case SET_ALL_FULL_CREDIT -> "Set full credit for " + result.affectedCount() + " students.";
                case FILL_EMPTY_WITH_SCORE -> "Filled " + result.affectedCount() + " blank cells"
                        + (result.skippedExistingCount() > 0
                                ? " (" + result.skippedExistingCount() + " existing scores kept)."
                                : ".");
                case MARK_EMPTY_MISSING -> "Marked " + result.affectedCount() + " blank cells as Missing (M)"
                        + (result.skippedExistingCount() > 0
                                ? " (" + result.skippedExistingCount() + " existing scores kept)."
                                : ".");
                case MARK_EMPTY_EXEMPT -> "Marked " + result.affectedCount() + " blank cells as Exempt (X)"
                        + (result.skippedExistingCount() > 0
                                ? " (" + result.skippedExistingCount() + " existing scores kept)."
                                : ".");
            };
            GradebookWeb.flashNotice(request, summary);
        }
        return web.redirect(GradebookWeb.sectionUrl(sectionId, periodId, "scores"));
    }

    // ---- 2. Copy Assignments Across Sections ----------------------------------------------------------------

    @GetMapping("/sections/{sectionId}/copy-assignments")
    @AuditsStudentAccess(action = "viewed_copy_assignments")
    public ModelAndView showCopyAssignments(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "gradingPeriodId", required = false) String gradingPeriodParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = GradebookWeb.actor(request);
        if (!powerTools.canUsePowerTools(web.ds(), actor, sectionId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Long periodId = GradebookWeb.parsePositiveLongOrNull(gradingPeriodParam);
        SectionGradebookView view = gradebook.loadSectionGradebook(web.ds(), actor, sectionId, periodId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        return web.page("gradebook/copy_assignments",
                copyModel(request, actor, view, GradebookWeb.takeNotice(request), takeError(request)));
    }

    @PostMapping("/sections/{sectionId}/copy-assignments")
    @AuditsStudentAccess(action = "copied_gradebook_assignments")
    public ModelAndView submitCopyAssignments(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "gradingPeriodId", required = false) String gradingPeriodParam,
            @RequestParam(name = "assignmentIds", required = false) List<String> rawAssignmentIds,
            @RequestParam(name = "targetSectionIds", required = false) List<String> rawTargetSectionIds,
            @RequestParam(name = "targetGradingPeriodId", required = false) String targetGradingPeriodParam,
            @RequestParam(name = "copyPublishedState", required = false) String copyPublishedParam,
            @RequestParam(name = "dueDateRule", required = false) String dueDateRuleParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = GradebookWeb.actor(request);
        if (!powerTools.canUsePowerTools(web.ds(), actor, sectionId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        Long periodId = GradebookWeb.parsePositiveLongOrNull(gradingPeriodParam);
        Long targetPeriodId = GradebookWeb.parsePositiveLongOrNull(targetGradingPeriodParam);
        List<Long> assignmentIds = parsePositiveLongList(rawAssignmentIds);
        List<Long> targetSectionIds = parsePositiveLongList(rawTargetSectionIds);
        boolean copyPublished = GradebookWeb.ticked(copyPublishedParam);
        boolean clearDueDates = "clear".equalsIgnoreCase(GradebookWeb.clean(dueDateRuleParam));

        CopyAssignmentsResult result = powerTools.copyAssignmentsToSections(
                web.ds(), actor, sectionId, assignmentIds, targetSectionIds,
                targetPeriodId, copyPublished, clearDueDates);
        if (!result.ok()) {
            SectionGradebookView view = gradebook.loadSectionGradebook(web.ds(), actor, sectionId, periodId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
            return web.page("gradebook/copy_assignments",
                    copyModel(request, actor, view, null, result.error()),
                    HttpStatus.UNPROCESSABLE_ENTITY);
        }

        String msg = "Copied " + result.copiedAssignmentsCount()
                + (result.copiedAssignmentsCount() == 1 ? " assignment" : " assignments")
                + " to " + result.targetSectionsCount()
                + (result.targetSectionsCount() == 1 ? " section" : " sections")
                + (result.createdCategoriesCount() > 0
                        ? " (created " + result.createdCategoriesCount() + " matching "
                                + (result.createdCategoriesCount() == 1 ? "category" : "categories") + ")."
                        : ".");
        GradebookWeb.flashNotice(request, msg);
        return web.redirect(GradebookWeb.sectionUrl(sectionId, periodId, "scores"));
    }

    // ---- 3. Per-Section Late Penalty Policy -----------------------------------------------------------------

    @GetMapping("/sections/{sectionId}/late-policy")
    @AuditsStudentAccess(action = "viewed_section_late_policy")
    public ModelAndView showLatePolicy(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "gradingPeriodId", required = false) String gradingPeriodParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = GradebookWeb.actor(request);
        if (!access.canViewGradebook(web.ds(), actor, sectionId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Long periodId = GradebookWeb.parsePositiveLongOrNull(gradingPeriodParam);
        SectionGradebookView view = gradebook.loadSectionGradebook(web.ds(), actor, sectionId, periodId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        LatePenaltyPolicy policy = powerTools.loadLatePolicy(web.ds(), sectionId);
        boolean canEdit = powerTools.canUsePowerTools(web.ds(), actor, sectionId);
        return web.page("gradebook/late_policy",
                latePolicyModel(request, view, policy, canEdit, GradebookWeb.takeNotice(request), takeError(request)));
    }

    @PostMapping("/sections/{sectionId}/late-policy")
    @AuditsStudentAccess(action = "updated_section_late_policy")
    public ModelAndView saveLatePolicy(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = GradebookWeb.actor(request);
        if (!powerTools.canUsePowerTools(web.ds(), actor, sectionId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        Long periodId = GradebookWeb.parsePositiveLongOrNull(form.get("gradingPeriodId"));
        boolean enabled = GradebookWeb.ticked(form.get("enabled"));
        BigDecimal perDay = GradebookWeb.parseDecimalOrNull(form.get("penaltyPctPerDay"));
        BigDecimal maxCap = GradebookWeb.parseDecimalOrNull(form.get("maxPenaltyPct"));
        Integer graceDays = GradebookWeb.parseIntOrNull(form.get("graceDays"));
        String floorRaw = GradebookWeb.clean(form.get("missingFloorPct"));
        BigDecimal floor = floorRaw == null ? null : GradebookWeb.parseDecimalOrNull(floorRaw);

        String validationError = null;
        if (perDay == null) {
            validationError = "Enter a valid deduction per late day between 0 and 100.";
        } else if (maxCap == null) {
            validationError = "Enter a valid maximum penalty cap between 0 and 100.";
        } else if (graceDays == null || graceDays < 0 || graceDays > 30) {
            validationError = "Grace period must be a whole number between 0 and 30 days.";
        } else if (floorRaw != null && floor == null) {
            validationError = "Minimum floor must be blank or a number between 0 and 100.";
        }

        if (validationError != null) {
            SectionGradebookView view = gradebook.loadSectionGradebook(web.ds(), actor, sectionId, periodId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
            LatePenaltyPolicy current = powerTools.loadLatePolicy(web.ds(), sectionId);
            return web.page("gradebook/late_policy",
                    latePolicyModel(request, view, current, true, null, validationError),
                    HttpStatus.UNPROCESSABLE_ENTITY);
        }

        LatePenaltyPolicy toSave = new LatePenaltyPolicy(sectionId, enabled, perDay, maxCap, graceDays, floor);
        MutationResult<LatePenaltyPolicy> saved = powerTools.saveLatePolicy(web.ds(), actor, toSave);
        if (!saved.ok()) {
            SectionGradebookView view = gradebook.loadSectionGradebook(web.ds(), actor, sectionId, periodId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
            return web.page("gradebook/late_policy",
                    latePolicyModel(request, view, toSave, true, null, saved.error()),
                    HttpStatus.UNPROCESSABLE_ENTITY);
        }

        GradebookWeb.flashNotice(request, enabled
                ? "Late penalty policy saved and enabled."
                : "Late penalty policy saved (currently off).");
        String returnTo = GradebookWeb.clean(form.get("returnTo"));
        if ("categories".equalsIgnoreCase(returnTo)) {
            return web.redirect(GradebookWeb.sectionUrl(sectionId, periodId, "categories"));
        }
        String target = "/gradebook/sections/" + sectionId + "/late-policy"
                + (periodId != null ? "?gradingPeriodId=" + periodId : "");
        return web.redirect(target);
    }

    // ---- 4. Assignment File Attachments ---------------------------------------------------------------------

    @GetMapping("/sections/{sectionId}/attachments")
    @AuditsStudentAccess(action = "viewed_assignment_attachments")
    public ModelAndView showAttachments(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "gradingPeriodId", required = false) String gradingPeriodParam,
            @RequestParam(name = "assignmentId", required = false) String assignmentIdParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = GradebookWeb.actor(request);
        if (!access.canViewGradebook(web.ds(), actor, sectionId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Long periodId = GradebookWeb.parsePositiveLongOrNull(gradingPeriodParam);
        SectionGradebookView view = gradebook.loadSectionGradebook(web.ds(), actor, sectionId, periodId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        Long requestedAssignmentId = GradebookWeb.parsePositiveLongOrNull(assignmentIdParam);
        AssignmentRecord selected = selectAssignment(view.assignments(), requestedAssignmentId);
        List<AttachmentMetadata> files = selected != null
                ? attachments.listAttachments(web.ds(), selected.id(), false)
                : List.of();
        boolean canEdit = powerTools.canUsePowerTools(web.ds(), actor, sectionId);
        return web.page("gradebook/attachments",
                attachmentsModel(request, view, selected, files, canEdit,
                        GradebookWeb.takeNotice(request), takeError(request)));
    }

    @PostMapping("/sections/{sectionId}/assignments/{assignmentId}/attachments")
    @AuditsStudentAccess(action = "uploaded_assignment_attachment")
    public ModelAndView uploadAttachment(
            @PathVariable("sectionId") long sectionId,
            @PathVariable("assignmentId") long assignmentId,
            @RequestParam("file") MultipartFile file,
            @RequestParam(name = "visibleToPortal", required = false, defaultValue = "true") String visibleParam,
            @RequestParam(name = "gradingPeriodId", required = false) String gradingPeriodParam,
            HttpServletRequest request,
            HttpServletResponse response) throws IOException {
        web.noStore(response);
        long actor = GradebookWeb.actor(request);
        if (!powerTools.canUsePowerTools(web.ds(), actor, sectionId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Long periodId = GradebookWeb.parsePositiveLongOrNull(gradingPeriodParam);
        boolean visibleToPortal = GradebookWeb.ticked(visibleParam);

        String redirectTarget = attachmentsUrl(sectionId, periodId, assignmentId);
        if (file == null || file.isEmpty()) {
            flashError(request, "Select a non-empty file to upload.");
            return web.redirect(redirectTarget);
        }
        if (file.getSize() > AssignmentAttachmentService.MAX_BYTES) {
            flashError(request, "Attachment exceeds the 2 MB maximum size limit.");
            return web.redirect(redirectTarget);
        }

        byte[] bytes = file.getBytes();
        MutationResult<AttachmentMetadata> result = attachments.uploadAttachment(
                web.ds(), actor, sectionId, assignmentId,
                file.getOriginalFilename(), file.getContentType(), bytes, visibleToPortal);
        if (!result.ok()) {
            SectionGradebookView view = gradebook.loadSectionGradebook(web.ds(), actor, sectionId, periodId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
            AssignmentRecord selected = selectAssignment(view.assignments(), assignmentId);
            List<AttachmentMetadata> files = selected != null
                    ? attachments.listAttachments(web.ds(), selected.id(), false)
                    : List.of();
            return web.page("gradebook/attachments",
                    attachmentsModel(request, view, selected, files, true, null, result.error()),
                    HttpStatus.UNPROCESSABLE_ENTITY);
        }

        GradebookWeb.flashNotice(request, "Uploaded attachment \"" + result.value().fileName() + "\".");
        return web.redirect(redirectTarget);
    }

    @GetMapping("/attachments/{attachmentId}")
    @AuditsStudentAccess(action = "downloaded_assignment_attachment")
    public ResponseEntity<byte[]> downloadAttachment(
            @PathVariable("attachmentId") long attachmentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = GradebookWeb.actor(request);
        Optional<AttachmentDownload> downloadOpt = attachments.loadForDownload(web.ds(), actor, attachmentId);
        if (downloadOpt.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        AttachmentDownload download = downloadOpt.get();
        AttachmentMetadata meta = download.metadata();

        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(meta.fileName(), StandardCharsets.UTF_8)
                .build();

        HttpHeaders headers = new HttpHeaders();
        headers.setContentDisposition(disposition);
        headers.setContentType(MediaType.parseMediaType(meta.contentType()));
        headers.setContentLength(download.contentBytes().length);
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set(HttpHeaders.CACHE_CONTROL, "private, no-store");
        headers.set(HttpHeaders.VARY, "Cookie");
        headers.set("Content-Security-Policy", "default-src 'none'; sandbox");
        return new ResponseEntity<>(download.contentBytes(), headers, HttpStatus.OK);
    }

    @PostMapping("/attachments/{attachmentId}/delete")
    @AuditsStudentAccess(action = "deleted_assignment_attachment")
    public ModelAndView deleteAttachmentStandalone(
            @PathVariable("attachmentId") long attachmentId,
            @RequestParam(name = "gradingPeriodId", required = false) String gradingPeriodParam,
            @RequestParam(name = "assignmentId", required = false) String assignmentIdParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        return handleDeleteAttachment(null, assignmentIdParam, attachmentId, gradingPeriodParam, request, response);
    }

    @PostMapping("/sections/{sectionId}/assignments/{assignmentId}/attachments/{attachmentId}/delete")
    @AuditsStudentAccess(action = "deleted_assignment_attachment")
    public ModelAndView deleteAttachmentScoped(
            @PathVariable("sectionId") long sectionId,
            @PathVariable("assignmentId") long assignmentId,
            @PathVariable("attachmentId") long attachmentId,
            @RequestParam(name = "gradingPeriodId", required = false) String gradingPeriodParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        return handleDeleteAttachment(
                sectionId, Long.toString(assignmentId), attachmentId, gradingPeriodParam, request, response);
    }

    private ModelAndView handleDeleteAttachment(
            Long pathSectionId,
            String assignmentIdParam,
            long attachmentId,
            String gradingPeriodParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = GradebookWeb.actor(request);
        Long periodId = GradebookWeb.parsePositiveLongOrNull(gradingPeriodParam);
        Long assignmentId = GradebookWeb.parsePositiveLongOrNull(assignmentIdParam);

        MutationResult<Long> deleted = attachments.deleteAttachment(web.ds(), actor, attachmentId);
        if (!deleted.ok()) {
            if (pathSectionId != null) {
                flashError(request, deleted.error());
                return web.redirect(attachmentsUrl(pathSectionId, periodId, assignmentId));
            }
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, deleted.error());
        }
        long targetSectionId = pathSectionId != null ? pathSectionId : deleted.value();
        GradebookWeb.flashNotice(request, "Attachment removed.");
        return web.redirect(attachmentsUrl(targetSectionId, periodId, assignmentId));
    }

    // ---- 5. Missing-Work & Low-Grade Family Outreach --------------------------------------------------------

    @GetMapping("/sections/{sectionId}/missing-work-outreach")
    @AuditsStudentAccess(action = "previewed_missing_work_outreach")
    public ModelAndView previewMissingWorkOutreach(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "gradingPeriodId", required = false) String gradingPeriodParam,
            @RequestParam(name = "belowPercent", required = false) String belowPercentParam,
            @RequestParam(name = "includeMissing", required = false) String includeMissingParam,
            @RequestParam(name = "assignmentId", required = false) String assignmentIdParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = GradebookWeb.actor(request);
        if (!powerTools.canUsePowerTools(web.ds(), actor, sectionId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        Long periodId = GradebookWeb.parsePositiveLongOrNull(gradingPeriodParam);
        BigDecimal threshold = parseThresholdOrDefault(belowPercentParam);
        boolean includeMissing = includeMissingParam == null || GradebookWeb.ticked(includeMissingParam);
        Long filterAssignmentId = GradebookWeb.parsePositiveLongOrNull(assignmentIdParam);

        SectionGradebookView view = gradebook.loadSectionGradebook(web.ds(), actor, sectionId, periodId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        MissingWorkOutreachPreview preview = powerTools.buildMissingWorkOutreachPreview(
                web.ds(), actor, sectionId, periodId, threshold, includeMissing, filterAssignmentId);

        return web.page("gradebook/missing_work_outreach",
                outreachModel(request, view, preview, threshold, includeMissing, filterAssignmentId,
                        GradebookWeb.takeNotice(request), takeError(request)));
    }

    @PostMapping({"/sections/{sectionId}/missing-work-outreach", "/sections/{sectionId}/missing-work-outreach/draft"})
    @AuditsStudentAccess(action = "created_missing_work_outreach_drafts")
    public ModelAndView createMissingWorkOutreachDrafts(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = GradebookWeb.actor(request);
        if (!powerTools.canUsePowerTools(web.ds(), actor, sectionId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        Long periodId = GradebookWeb.parsePositiveLongOrNull(form.get("gradingPeriodId"));
        BigDecimal threshold = parseThresholdOrDefault(form.get("belowPercent"));
        boolean includeMissing = !form.containsKey("includeMissing") || GradebookWeb.ticked(form.get("includeMissing"));
        Long filterAssignmentId = GradebookWeb.parsePositiveLongOrNull(form.get("assignmentId"));
        String subject = GradebookWeb.clean(form.get("subject"));
        String messageTemplate = GradebookWeb.clean(form.get("messageTemplate"));

        MissingWorkOutreachDraftResult result = powerTools.createMissingWorkOutreachDraft(
                web.ds(), actor, sectionId, periodId, threshold, includeMissing,
                filterAssignmentId, subject, messageTemplate);
        if (!result.ok()) {
            SectionGradebookView view = gradebook.loadSectionGradebook(web.ds(), actor, sectionId, periodId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
            MissingWorkOutreachPreview preview = powerTools.buildMissingWorkOutreachPreview(
                    web.ds(), actor, sectionId, periodId, threshold, includeMissing, filterAssignmentId);
            return web.page("gradebook/missing_work_outreach",
                    outreachModel(request, view, preview, threshold, includeMissing, filterAssignmentId,
                            null, result.error()),
                    HttpStatus.UNPROCESSABLE_ENTITY);
        }

        String msg = "Created " + result.draftsCreatedCount() + " individual FERPA-isolated outreach "
                + (result.draftsCreatedCount() == 1 ? "draft" : "drafts")
                + " (" + result.totalDeliveriesQueued() + " guardian "
                + (result.totalDeliveriesQueued() == 1 ? "recipient" : "recipients") + ")."
                + (result.skippedNoEligibleGuardianCount() > 0
                        ? " Skipped " + result.skippedNoEligibleGuardianCount() + " with no eligible guardian email."
                        : "");
        GradebookWeb.flashNotice(request, msg);
        StringBuilder redirect = new StringBuilder("/gradebook/sections/")
                .append(sectionId).append("/missing-work-outreach?belowPercent=").append(threshold.toPlainString())
                .append("&includeMissing=").append(includeMissing ? "true" : "false");
        if (periodId != null) {
            redirect.append("&gradingPeriodId=").append(periodId);
        }
        if (filterAssignmentId != null) {
            redirect.append("&assignmentId=").append(filterAssignmentId);
        }
        return web.redirect(redirect.toString());
    }

    // ---- Model builders & helpers ---------------------------------------------------------------------------

    private Map<String, Object> copyModel(
            HttpServletRequest request,
            long actor,
            SectionGradebookView view,
            String notice,
            String error) {
        List<AccessibleSection> targetSections = gradebook.listAccessibleSections(web.ds(), actor).stream()
                .filter(AccessibleSection::editable)
                .filter(s -> s.section().sectionId() != view.section().sectionId())
                .filter(s -> powerTools.canUsePowerTools(web.ds(), actor, s.section().sectionId()))
                .toList();

        Map<Long, Integer> attachmentCounts = new LinkedHashMap<>();
        if (view.selectedPeriod() != null) {
            for (AttachmentMetadata att : attachments.listAttachmentsForPeriod(
                    web.ds(), view.section().sectionId(), view.selectedPeriod().id())) {
                attachmentCounts.merge(att.assignmentId(), 1, Integer::sum);
            }
        }

        Map<String, Object> model = GradebookWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/gradebook/sections/" + view.section().sectionId() + "/copy-assignments");
        model.put("view", view);
        model.put("targetSections", targetSections);
        model.put("attachmentCounts", attachmentCounts);
        model.put("notice", notice);
        model.put("error", error);
        return model;
    }

    private Map<String, Object> latePolicyModel(
            HttpServletRequest request,
            SectionGradebookView view,
            LatePenaltyPolicy policy,
            boolean canEdit,
            String notice,
            String error) {
        Map<String, Object> model = GradebookWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/gradebook/sections/" + view.section().sectionId() + "/late-policy");
        model.put("view", view);
        model.put("policy", policy);
        model.put("workedExample", LatePenaltyPolicyCalculator.workedExample(policy));
        model.put("canEdit", canEdit);
        model.put("notice", notice);
        model.put("error", error);
        return model;
    }

    private Map<String, Object> attachmentsModel(
            HttpServletRequest request,
            SectionGradebookView view,
            AssignmentRecord selectedAssignment,
            List<AttachmentMetadata> files,
            boolean canEdit,
            String notice,
            String error) {
        Map<String, Object> model = GradebookWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/gradebook/sections/" + view.section().sectionId() + "/attachments");
        model.put("view", view);
        model.put("selectedAssignment", selectedAssignment);
        model.put("files", files);
        model.put("canEdit", canEdit);
        model.put("notice", notice);
        model.put("error", error);
        return model;
    }

    private Map<String, Object> outreachModel(
            HttpServletRequest request,
            SectionGradebookView view,
            MissingWorkOutreachPreview preview,
            BigDecimal belowPercent,
            boolean includeMissing,
            Long filterAssignmentId,
            String notice,
            String error) {
        Map<String, Object> model = GradebookWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/gradebook/sections/" + view.section().sectionId() + "/missing-work-outreach");
        model.put("view", view);
        model.put("preview", preview);
        model.put("belowPercent", belowPercent);
        model.put("includeMissing", includeMissing);
        model.put("filterAssignmentId", filterAssignmentId);
        model.put("defaultSubject", "Missing work update · " + view.section().courseCode()
                + " §" + view.section().sectionNumber());
        model.put("defaultTemplate",
                "Hello,\n\nThis is a progress update for {student_first_name} in {course_title}.\n"
                        + "Missing assignments: {missing_list}.\n"
                        + "Current standing: {current_grade}.\n\n"
                        + "Please let me know if you would like to review a plan to complete this work.");
        model.put("notice", notice);
        model.put("error", error);
        return model;
    }

    private static AssignmentRecord selectAssignment(List<AssignmentRecord> assignments, Long requestedId) {
        if (assignments.isEmpty()) {
            return null;
        }
        if (requestedId != null) {
            for (AssignmentRecord a : assignments) {
                if (a.id() == requestedId) {
                    return a;
                }
            }
        }
        return assignments.getFirst();
    }

    private static BigDecimal parseThresholdOrDefault(String raw) {
        String clean = GradebookWeb.clean(raw);
        if (clean == null) {
            return DEFAULT_OUTREACH_THRESHOLD;
        }
        BigDecimal parsed = GradebookWeb.parseDecimalOrNull(clean);
        return parsed == null ? DEFAULT_OUTREACH_THRESHOLD : parsed;
    }

    private static List<Long> parsePositiveLongList(List<String> rawValues) {
        if (rawValues == null || rawValues.isEmpty()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>(rawValues.size());
        for (String raw : rawValues) {
            Long parsed = GradebookWeb.parsePositiveLongOrNull(raw);
            if (parsed != null) {
                ids.add(parsed);
            }
        }
        return ids;
    }

    private static String attachmentsUrl(long sectionId, Long periodId, Long assignmentId) {
        StringBuilder sb = new StringBuilder("/gradebook/sections/").append(sectionId).append("/attachments");
        boolean first = true;
        if (periodId != null && periodId > 0) {
            sb.append(first ? "?" : "&").append("gradingPeriodId=").append(periodId);
            first = false;
        }
        if (assignmentId != null && assignmentId > 0) {
            sb.append(first ? "?" : "&").append("assignmentId=").append(assignmentId);
        }
        return sb.toString();
    }

    private static void flashError(HttpServletRequest request, String error) {
        if (error != null && !error.isBlank()) {
            request.getSession(true).setAttribute(ERROR_ATTRIBUTE, error);
        }
    }

    private static String takeError(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object err = session.getAttribute(ERROR_ATTRIBUTE);
        if (err != null) {
            session.removeAttribute(ERROR_ATTRIBUTE);
        }
        return err instanceof String s ? s : null;
    }
}
