package org.hydrogen.web.gradebook;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.classes.ClassWorkspaceModels;
import org.hydrogen.domain.classes.ClassWorkspaceService;
import org.hydrogen.domain.grading.gradebook.GradebookAccessService;
import org.hydrogen.domain.grading.gradebook.GradebookCalculator;
import org.hydrogen.domain.grading.gradebook.GradebookModels.AccessibleSection;
import org.hydrogen.domain.grading.gradebook.GradebookModels.AssignmentInput;
import org.hydrogen.domain.grading.gradebook.GradebookModels.AssignmentRecord;
import org.hydrogen.domain.grading.gradebook.GradebookModels.BatchSaveResult;
import org.hydrogen.domain.grading.gradebook.GradebookModels.CategoryInput;
import org.hydrogen.domain.grading.gradebook.GradebookModels.CategoryRecord;
import org.hydrogen.domain.grading.gradebook.GradebookModels.CellState;
import org.hydrogen.domain.grading.gradebook.GradebookModels.MutationResult;
import org.hydrogen.domain.grading.gradebook.GradebookModels.ScoreCellInput;
import org.hydrogen.domain.grading.gradebook.GradebookModels.ScoreRecord;
import org.hydrogen.domain.grading.gradebook.GradebookModels.SectionGradebookView;
import org.hydrogen.domain.grading.gradebook.GradebookModels.SyncMode;
import org.hydrogen.domain.grading.gradebook.GradebookModels.TermMarkSyncResult;
import org.hydrogen.domain.grading.gradebook.GradebookService;
import org.hydrogen.domain.grading.gradebook.TermMarkSyncService;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Section Gradebook web controller:
 * <ul>
 *   <li>{@code GET /gradebook} (the signed-in user's accessible sections; Quick Jump's Gradebook target)</li>
 *   <li>{@code GET /gradebook/sections/{sectionId}}</li>
 *   <li>{@code POST /gradebook/sections/{sectionId}/categories}</li>
 *   <li>{@code POST /gradebook/sections/{sectionId}/assignments}</li>
 *   <li>{@code POST /gradebook/sections/{sectionId}/scores} (form POST or optimistic JSON batch POST)</li>
 *   <li>{@code POST /gradebook/sections/{sectionId}/sync-term-marks}</li>
 * </ul>
 *
 * <p>Enforces authentication, section-level authorization (assigned teacher including hosted sections, or
 * school/district-scoped admin/registrar), CSRF, FERPA access auditing ({@link AuditsStudentAccess}),
 * {@code Cache-Control: private, no-store}, {@code Vary: Cookie}, and server-rendered Privacy Blur.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/gradebook")
@AuditsStudentAccess(action = "gradebook")
public class GradebookController {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern SCORE_CELL_PARAM =
            Pattern.compile("^scores\\[(\\d{1,18})]\\[(\\d{1,18})](?:\\[(value|input|comment|updatedAt)])?$");

    /** Largest JSON batch body read (512 KB); a 2,000-cell edit set is well under 200 KB. */
    static final int MAX_JSON_BODY_BYTES = 512 * 1024;
    /** Most cells one JSON batch may carry. The grid only sends cells the teacher changed. */
    static final int MAX_JSON_CELLS = 2000;
    /** Most cells a no-JS form post may carry (it submits the whole grid, two parameters per cell). */
    static final int MAX_FORM_CELLS = GradebookService.MAX_BATCH_CELLS;

    private final GradebookWeb web;
    private final GradebookAccessService access;
    private final GradebookService gradebook;
    private final TermMarkSyncService termMarkSync;
    private final ClassWorkspaceService classWorkspace;

    public GradebookController(
            GradebookWeb web,
            GradebookAccessService access,
            GradebookService gradebook,
            TermMarkSyncService termMarkSync) {
        this(web, access, gradebook, termMarkSync, null);
    }

    @Autowired
    public GradebookController(
            GradebookWeb web,
            GradebookAccessService access,
            GradebookService gradebook,
            TermMarkSyncService termMarkSync,
            ObjectProvider<ClassWorkspaceService> classWorkspaceProvider) {
        this.web = web;
        this.access = access;
        this.gradebook = gradebook;
        this.termMarkSync = termMarkSync;
        this.classWorkspace = classWorkspaceProvider != null ? classWorkspaceProvider.getIfAvailable() : null;
    }

    @GetMapping("")
    @AuditsStudentAccess(action = "viewed_gradebook_index")
    public ModelAndView index(HttpServletRequest request, HttpServletResponse response) {
        web.noStore(response);
        long actor = GradebookWeb.actor(request);
        List<AccessibleSection> sections = gradebook.listAccessibleSections(web.ds(), actor);
        Map<String, Object> model = GradebookWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/gradebook");
        model.put("sections", sections);
        return web.page("gradebook/index", model);
    }

    @GetMapping("/sections/switch")
    @AuditsStudentAccess(action = "switched_gradebook_section")
    public ModelAndView switchSection(
            @RequestParam(name = "sectionId", required = false) String sectionIdParam,
            @RequestParam(name = "tab", required = false) String tabParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        GradebookWeb.actor(request);
        Long targetSectionId = GradebookWeb.parsePositiveLongOrNull(sectionIdParam);
        if (targetSectionId == null) {
            return web.redirect("/gradebook");
        }
        String tab = GradebookWeb.normalizeTab(tabParam);
        return web.redirect(GradebookWeb.sectionUrl(targetSectionId, null, tab));
    }

    @GetMapping("/sections/{sectionId}")
    @AuditsStudentAccess(action = "viewed_gradebook")
    public ModelAndView show(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "gradingPeriodId", required = false) String gradingPeriodParam,
            @RequestParam(name = "tab", required = false) String tabParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = GradebookWeb.actor(request);

        if (!access.canViewGradebook(web.ds(), actor, sectionId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        Long requestedPeriodId = GradebookWeb.parsePositiveLongOrNull(gradingPeriodParam);
        SectionGradebookView view = gradebook.loadSectionGradebook(web.ds(), actor, sectionId, requestedPeriodId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        String tab = GradebookWeb.normalizeTab(tabParam);
        return web.page("gradebook/section", pageModel(request, actor, view, tab, GradebookWeb.takeNotice(request), null));
    }

    @PostMapping("/sections/{sectionId}/categories")
    @AuditsStudentAccess(action = "updated_gradebook_categories")
    public ModelAndView manageCategory(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = GradebookWeb.actor(request);
        if (!access.canEditGradebook(web.ds(), actor, sectionId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        Long periodId = GradebookWeb.parsePositiveLongOrNull(form.get("gradingPeriodId"));
        String action = GradebookWeb.clean(form.get("action"));
        if (action == null) {
            action = "create";
        }
        action = action.toLowerCase(Locale.ROOT);

        if (action.equals("delete")) {
            Long categoryId = GradebookWeb.parsePositiveLongOrNull(form.get("categoryId"));
            if (categoryId == null) {
                return renderError(request, actor, sectionId, periodId, "categories",
                        "Select a valid category to remove.", HttpStatus.UNPROCESSABLE_ENTITY);
            }
            MutationResult<Long> result = gradebook.deleteCategory(web.ds(), actor, sectionId, categoryId);
            if (!result.ok()) {
                return renderError(request, actor, sectionId, periodId, "categories",
                        result.error(), HttpStatus.UNPROCESSABLE_ENTITY);
            }
            GradebookWeb.flashNotice(request, "Category removed.");
            return web.redirect(GradebookWeb.sectionUrl(sectionId, periodId, "categories"));
        }

        BigDecimal weight = parseRequiredOrZeroWeight(form.get("weightPercent"));
        if (weight == null) {
            return renderError(request, actor, sectionId, periodId, "categories",
                    "Category weight must be a number between 0 and 100.", HttpStatus.UNPROCESSABLE_ENTITY);
        }
        Integer dropLowest = parseNonNegativeOrZero(form.get("dropLowest"));
        if (dropLowest == null) {
            return renderError(request, actor, sectionId, periodId, "categories",
                    "Drop-lowest count must be a whole number 0 or greater.", HttpStatus.UNPROCESSABLE_ENTITY);
        }
        Integer sortOrder = GradebookWeb.parseIntOrNull(form.get("sortOrder"));
        CategoryInput input = new CategoryInput(form.get("name"), weight, dropLowest, sortOrder);

        MutationResult<CategoryRecord> result;
        if (action.equals("update")) {
            Long categoryId = GradebookWeb.parsePositiveLongOrNull(form.get("categoryId"));
            if (categoryId == null) {
                return renderError(request, actor, sectionId, periodId, "categories",
                        "Select a valid category to update.", HttpStatus.UNPROCESSABLE_ENTITY);
            }
            result = gradebook.updateCategory(web.ds(), actor, sectionId, categoryId, input);
        } else {
            result = gradebook.createCategory(web.ds(), actor, sectionId, input);
        }

        if (!result.ok()) {
            return renderError(request, actor, sectionId, periodId, "categories",
                    result.error(), HttpStatus.UNPROCESSABLE_ENTITY);
        }
        String verb = action.equals("update") ? "updated" : "added";
        GradebookWeb.flashNotice(request, "Category \"" + result.value().name() + "\" " + verb + ".");
        return web.redirect(GradebookWeb.sectionUrl(sectionId, periodId, "categories"));
    }

    @PostMapping("/sections/{sectionId}/assignments")
    @AuditsStudentAccess(action = "updated_gradebook_assignments")
    public ModelAndView manageAssignment(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = GradebookWeb.actor(request);
        if (!access.canEditGradebook(web.ds(), actor, sectionId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        Long periodId = GradebookWeb.parsePositiveLongOrNull(form.get("gradingPeriodId"));
        String action = GradebookWeb.clean(form.get("action"));
        if (action == null) {
            action = "create";
        }
        action = action.toLowerCase(Locale.ROOT);

        if (action.equals("delete")) {
            Long assignmentId = GradebookWeb.parsePositiveLongOrNull(form.get("assignmentId"));
            if (assignmentId == null) {
                return renderError(request, actor, sectionId, periodId, "scores",
                        "Select a valid assignment to remove.", HttpStatus.UNPROCESSABLE_ENTITY);
            }
            MutationResult<Long> result = gradebook.deleteAssignment(web.ds(), actor, sectionId, assignmentId);
            if (!result.ok()) {
                return renderError(request, actor, sectionId, periodId, "scores",
                        result.error(), HttpStatus.UNPROCESSABLE_ENTITY);
            }
            GradebookWeb.flashNotice(request, "Assignment removed.");
            return web.redirect(GradebookWeb.sectionUrl(sectionId, periodId, "scores"));
        }

        if (periodId == null) {
            return renderError(request, actor, sectionId, null, "scores",
                    "Select a valid grading period for the assignment.", HttpStatus.UNPROCESSABLE_ENTITY);
        }
        BigDecimal pointsPossible = GradebookWeb.parseDecimalOrNull(form.get("pointsPossible"));
        if (pointsPossible == null) {
            return renderError(request, actor, sectionId, periodId, "scores",
                    "Points possible must be a number greater than 0.", HttpStatus.UNPROCESSABLE_ENTITY);
        }
        Long categoryId = GradebookWeb.parsePositiveLongOrNull(form.get("categoryId"));
        LocalDate dueDate = GradebookWeb.parseDateOrNull(form.get("dueDate"));
        boolean publishedToPortal = GradebookWeb.ticked(form.get("publishedToPortal"));
        boolean countsInGrade = !form.containsKey("countsInGrade") || GradebookWeb.ticked(form.get("countsInGrade"));
        boolean extraCredit = GradebookWeb.ticked(form.get("extraCredit"));
        Integer sortOrder = GradebookWeb.parseIntOrNull(form.get("sortOrder"));

        AssignmentInput input = new AssignmentInput(
                periodId,
                categoryId,
                form.get("title"),
                form.get("description"),
                pointsPossible,
                dueDate,
                publishedToPortal,
                countsInGrade,
                extraCredit,
                sortOrder);

        MutationResult<AssignmentRecord> result;
        if (action.equals("update")) {
            Long assignmentId = GradebookWeb.parsePositiveLongOrNull(form.get("assignmentId"));
            if (assignmentId == null) {
                return renderError(request, actor, sectionId, periodId, "scores",
                        "Select a valid assignment to update.", HttpStatus.UNPROCESSABLE_ENTITY);
            }
            result = gradebook.updateAssignment(web.ds(), actor, sectionId, assignmentId, input);
        } else {
            result = gradebook.createAssignment(web.ds(), actor, sectionId, input);
        }

        if (!result.ok()) {
            return renderError(request, actor, sectionId, periodId, "scores",
                    result.error(), HttpStatus.UNPROCESSABLE_ENTITY);
        }
        String verb = action.equals("update") ? "updated" : "added";
        GradebookWeb.flashNotice(request, "Assignment \"" + result.value().title() + "\" " + verb + ".");
        return web.redirect(GradebookWeb.sectionUrl(sectionId, periodId, "scores"));
    }

    @PostMapping("/sections/{sectionId}/scores")
    @AuditsStudentAccess(action = "saved_gradebook_scores")
    public Object saveScores(
            @PathVariable("sectionId") long sectionId,
            HttpServletRequest request,
            HttpServletResponse response) throws IOException {
        web.noStore(response);
        long actor = GradebookWeb.actor(request);
        if (!access.canEditGradebook(web.ds(), actor, sectionId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        boolean jsonMode = GradebookWeb.wantsJson(request);
        Long periodId;
        List<ScoreCellInput> cells;

        try {
            if (request.getContentType() != null
                    && request.getContentType().toLowerCase(Locale.ROOT).contains("application/json")) {
                if (request.getContentLengthLong() > MAX_JSON_BODY_BYTES) {
                    return jsonError(HttpStatus.CONTENT_TOO_LARGE, "Score batch is too large.");
                }
                byte[] bytes = request.getInputStream().readNBytes(MAX_JSON_BODY_BYTES + 1);
                if (bytes.length > MAX_JSON_BODY_BYTES) {
                    return jsonError(HttpStatus.CONTENT_TOO_LARGE, "Score batch is too large.");
                }
                JsonNode root;
                try {
                    root = JSON.readTree(new String(bytes, StandardCharsets.UTF_8));
                } catch (Exception e) {
                    return jsonError(HttpStatus.BAD_REQUEST, "Malformed JSON request body.");
                }
                if (root == null || !root.isObject()) {
                    return jsonError(HttpStatus.BAD_REQUEST, "Request body must be a JSON object.");
                }
                periodId = null;
                if (root.hasNonNull("gradingPeriodId")) {
                    periodId = requirePositiveId(root.get("gradingPeriodId"), "gradingPeriodId");
                }
                JsonNode cellsNode = root.path("cells");
                if (!cellsNode.isMissingNode() && !cellsNode.isNull() && !cellsNode.isArray()) {
                    throw new BadScoreRequest("cells must be an array.");
                }
                if (cellsNode.size() > MAX_JSON_CELLS) {
                    return jsonError(HttpStatus.CONTENT_TOO_LARGE,
                            "Too many scores in one save (at most " + MAX_JSON_CELLS + " cells).");
                }
                cells = parseJsonCells(cellsNode);
            } else {
                Map<String, String> form = flattenParameters(request);
                periodId = GradebookWeb.parsePositiveLongOrNull(form.get("gradingPeriodId"));
                cells = parseFormCells(form);
                if (cells.size() > MAX_FORM_CELLS) {
                    throw new BadScoreRequest("Too many scores in one save (at most " + MAX_FORM_CELLS + " cells).");
                }
            }
        } catch (BadScoreRequest bad) {
            if (jsonMode) {
                return jsonError(HttpStatus.BAD_REQUEST, bad.getMessage());
            }
            return renderError(request, actor, sectionId, null, "scores", bad.getMessage(), HttpStatus.BAD_REQUEST);
        }

        if (periodId == null) {
            if (jsonMode) {
                return ResponseEntity.unprocessableEntity()
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("ok", false, "error", "Select a valid grading period before saving scores."));
            }
            return renderError(request, actor, sectionId, null, "scores",
                    "Select a valid grading period before saving scores.", HttpStatus.UNPROCESSABLE_ENTITY);
        }

        BatchSaveResult result = gradebook.saveScoresBatch(web.ds(), actor, sectionId, periodId, cells);
        if (jsonMode) {
            if (!result.ok()) {
                HttpStatus status = result.conflict() ? HttpStatus.CONFLICT : HttpStatus.UNPROCESSABLE_ENTITY;
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("ok", false);
                err.put("conflict", result.conflict());
                err.put("error", result.error());
                return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(err);
            }
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(toJsonBatchResponse(result));
        }

        if (!result.ok()) {
            HttpStatus status = result.conflict() ? HttpStatus.CONFLICT : HttpStatus.UNPROCESSABLE_ENTITY;
            return renderError(request, actor, sectionId, periodId, "scores", result.error(), status);
        }

        int totalChanged = result.savedCount() + result.deletedCount();
        GradebookWeb.flashNotice(request, totalChanged > 0
                ? "Scores saved (" + result.savedCount() + " updated, " + result.deletedCount() + " cleared)."
                : "No score changes to save.");
        return web.redirect(GradebookWeb.sectionUrl(sectionId, periodId, "scores"));
    }

    @PostMapping("/sections/{sectionId}/sync-term-marks")
    @AuditsStudentAccess(action = "synced_term_marks")
    public Object syncTermMarks(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = GradebookWeb.actor(request);
        if (!access.canEditGradebook(web.ds(), actor, sectionId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        boolean jsonMode = GradebookWeb.wantsJson(request);
        Long periodId = GradebookWeb.parsePositiveLongOrNull(form.get("gradingPeriodId"));
        if (periodId == null) {
            if (jsonMode) {
                return ResponseEntity.unprocessableEntity()
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("ok", false, "error", "Select a valid grading period before syncing term marks."));
            }
            return renderError(request, actor, sectionId, null, "marks",
                    "Select a valid grading period before syncing term marks.", HttpStatus.UNPROCESSABLE_ENTITY);
        }

        String rawMode = GradebookWeb.clean(form.get("mode"));
        SyncMode mode = ("submit".equalsIgnoreCase(rawMode) || "post".equalsIgnoreCase(rawMode))
                ? SyncMode.SUBMIT
                : SyncMode.DRAFT;

        TermMarkSyncResult result = termMarkSync.syncSectionTermMarks(web.ds(), actor, sectionId, periodId, mode);
        if (!result.ok()) {
            HttpStatus status = (result.refusedLocked() || result.refusedPostedCount() > 0)
                    ? HttpStatus.CONFLICT
                    : HttpStatus.UNPROCESSABLE_ENTITY;
            if (jsonMode) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("ok", false);
                err.put("refusedPostedCount", result.refusedPostedCount());
                err.put("refusedLocked", result.refusedLocked());
                err.put("error", result.error());
                return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(err);
            }
            return renderError(request, actor, sectionId, periodId, "marks", result.error(), status);
        }

        if (jsonMode) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("mode", mode.name().toLowerCase(Locale.ROOT));
            body.put("syncedCount", result.syncedCount());
            body.put("skippedEmptyCount", result.skippedEmptyCount());
            body.put("preservedCount", result.preservedCount());
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
        }

        String label = mode == SyncMode.SUBMIT ? "Term marks posted" : "Draft term marks synced";
        String preservedNote = result.preservedCount() > 0
                ? " " + result.preservedCount() + " already-posted mark(s) were left unchanged."
                : "";
        GradebookWeb.flashNotice(request, label + " for " + result.syncedCount() + " student(s)." + preservedNote);
        return web.redirect(GradebookWeb.sectionUrl(sectionId, periodId, "marks"));
    }

    // ---- Helpers --------------------------------------------------------------------------------------------

    private ModelAndView renderError(
            HttpServletRequest request,
            long actor,
            long sectionId,
            Long periodId,
            String tab,
            String error,
            HttpStatus status) {
        SectionGradebookView view = gradebook.loadSectionGradebook(web.ds(), actor, sectionId, periodId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return web.page("gradebook/section", pageModel(request, actor, view, tab, null, error), status);
    }

    private Map<String, Object> pageModel(
            HttpServletRequest request,
            long actor,
            SectionGradebookView view,
            String tab,
            String notice,
            String error) {
        boolean blurred = PrivacyBlurFilter.isBlurred(request);
        Long periodId = view.selectedPeriod() != null ? view.selectedPeriod().id() : null;
        Map<String, Object> model = GradebookWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", blurred);
        model.put("currentPath", GradebookWeb.sectionUrl(view.section().sectionId(), periodId, tab));
        model.put("view", view);
        model.put("accessibleSections", gradebook.listAccessibleSections(web.ds(), actor));
        model.put("classHeader", loadClassHeader(actor, view.section().sectionId()));
        model.put("tab", tab);
        model.put("notice", notice);
        model.put("error", error);
        return model;
    }

    private ClassWorkspaceModels.ClassHeaderContext loadClassHeader(long actor, long sectionId) {
        if (classWorkspace == null) {
            return null;
        }
        return classWorkspace.loadHeaderContext(web.ds(), actor, sectionId).orElse(null);
    }

    private static BigDecimal parseRequiredOrZeroWeight(String raw) {
        String clean = GradebookWeb.clean(raw);
        if (clean == null) {
            return BigDecimal.ZERO;
        }
        return GradebookWeb.parseDecimalOrNull(clean);
    }

    private static Integer parseNonNegativeOrZero(String raw) {
        String clean = GradebookWeb.clean(raw);
        if (clean == null) {
            return 0;
        }
        Integer parsed = GradebookWeb.parseIntOrNull(clean);
        return parsed != null && parsed >= 0 ? parsed : null;
    }

    private static Map<String, String> flattenParameters(HttpServletRequest request) {
        Map<String, String> flat = new LinkedHashMap<>();
        request.getParameterMap().forEach((k, values) -> {
            if (values != null && values.length > 0) {
                flat.put(k, values[0]);
            }
        });
        return flat;
    }

    static List<ScoreCellInput> parseFormCells(Map<String, String> form) {
        Map<String, MutableCell> byKey = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : form.entrySet()) {
            Matcher m = SCORE_CELL_PARAM.matcher(entry.getKey());
            if (!m.matches()) {
                continue;
            }
            long studentId = Long.parseLong(m.group(1));
            long assignmentId = Long.parseLong(m.group(2));
            String field = m.group(3);
            String key = studentId + ":" + assignmentId;
            MutableCell cell = byKey.computeIfAbsent(key, k -> new MutableCell(studentId, assignmentId));
            if (field == null || field.equals("value") || field.equals("input")) {
                cell.rawInput = entry.getValue() == null ? "" : entry.getValue();
            } else if (field.equals("comment")) {
                cell.comment = entry.getValue();
                cell.hasComment = true;
            } else if (field.equals("updatedAt")) {
                String token = GradebookWeb.clean(entry.getValue());
                if (token == null) {
                    // The cell had no stored score when the page rendered: expect it to still have none.
                    cell.expectNoRow = true;
                } else {
                    cell.expectedUpdatedAt = GradebookWeb.parseInstantOrNull(token);
                    if (cell.expectedUpdatedAt == null) {
                        throw new BadScoreRequest("A score cell carries an unreadable version stamp. Reload and try again.");
                    }
                }
            }
        }
        List<ScoreCellInput> cells = new ArrayList<>(byKey.size());
        for (MutableCell c : byKey.values()) {
            if (c.rawInput != null) {
                ScoreCellInput cell = ScoreCellInput.fromShorthand(
                        c.studentId, c.assignmentId, c.rawInput, c.comment, c.hasComment, c.expectedUpdatedAt);
                cells.add(c.expectedUpdatedAt == null && c.expectNoRow ? cell.expectingNoRow() : cell);
            }
        }
        return cells;
    }

    static List<ScoreCellInput> parseJsonCells(JsonNode arrayNode) {
        if (arrayNode == null || !arrayNode.isArray()) {
            return List.of();
        }
        List<ScoreCellInput> cells = new ArrayList<>();
        for (JsonNode item : arrayNode) {
            if (!item.isObject()) {
                throw new BadScoreRequest("Each cell must be an object.");
            }
            long studentId = requirePositiveId(item.get("studentId"), "studentId");
            long assignmentId = requirePositiveId(item.get("assignmentId"), "assignmentId");
            JsonNode inputNode = item.hasNonNull("input") ? item.get("input") : item.get("value");
            String input = "";
            if (inputNode != null && !inputNode.isNull()) {
                if (inputNode.isString() || inputNode.isNumber()) {
                    input = inputNode.asString();
                } else {
                    throw new BadScoreRequest("A cell's input must be text or a number.");
                }
            }
            boolean hasComment = item.has("comment");
            String comment = null;
            if (hasComment && !item.get("comment").isNull()) {
                if (!item.get("comment").isString()) {
                    throw new BadScoreRequest("A cell's comment must be text.");
                }
                comment = item.get("comment").asString();
            }
            Instant expectedUpdatedAt = null;
            boolean expectNoRow = false;
            if (item.has("expectedUpdatedAt")) {
                JsonNode expected = item.get("expectedUpdatedAt");
                String token = expected.isNull() ? null : (expected.isString() ? GradebookWeb.clean(expected.asString()) : "?");
                if (token == null) {
                    expectNoRow = true;
                } else {
                    expectedUpdatedAt = GradebookWeb.parseInstantOrNull(token);
                    if (expectedUpdatedAt == null) {
                        throw new BadScoreRequest("expectedUpdatedAt must be an ISO-8601 UTC timestamp.");
                    }
                }
            }
            ScoreCellInput cell = ScoreCellInput.fromShorthand(
                    studentId, assignmentId, input, comment, hasComment, expectedUpdatedAt);
            cells.add(expectNoRow ? cell.expectingNoRow() : cell);
        }
        return cells;
    }

    /** An integral JSON number between 1 and {@code Long.MAX_VALUE}, else a 400 instead of an uncaught 500. */
    private static long requirePositiveId(JsonNode node, String field) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() <= 0) {
            throw new BadScoreRequest(field + " must be a positive whole number.");
        }
        return node.longValue();
    }

    private static ResponseEntity<Map<String, Object>> jsonError(HttpStatus status, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", false);
        body.put("error", message);
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    /** Malformed score request (bad ids, version stamps, shapes): answered with 400, never an uncaught 500. */
    private static final class BadScoreRequest extends RuntimeException {
        BadScoreRequest(String message) {
            super(message, null, false, false);
        }
    }

    private static Map<String, Object> toJsonBatchResponse(BatchSaveResult result) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("savedCount", result.savedCount());
        body.put("deletedCount", result.deletedCount());
        body.put("unchangedCount", result.unchangedCount());

        Map<String, Object> grades = new LinkedHashMap<>();
        for (Map.Entry<Long, GradebookCalculator.StudentGradeResult> e : result.updatedGrades().entrySet()) {
            GradebookCalculator.StudentGradeResult g = e.getValue();
            Map<String, Object> gm = new LinkedHashMap<>();
            gm.put("percent", g.percent() != null ? g.percent().toPlainString() : null);
            gm.put("letterGrade", g.letterGrade());
            gm.put("incomplete", g.incomplete());
            gm.put("missingCount", g.missingCount());
            gm.put("lateCount", g.lateCount());
            grades.put(Long.toString(e.getKey()), gm);
        }
        body.put("grades", grades);

        // The server's current state for EVERY submitted cell, including unchanged and cleared ones, so the grid
        // refreshes each value and version stamp instead of guessing (an absent score is an explicit empty cell).
        List<Map<String, Object>> savedCells = new ArrayList<>();
        for (CellState state : result.cells()) {
            ScoreRecord s = state.score();
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("studentId", state.studentId());
            cm.put("assignmentId", state.assignmentId());
            cm.put("display", s != null ? s.displayValue() : "");
            cm.put("rawScore", s != null && s.rawScore() != null ? s.rawScore().toPlainString() : null);
            cm.put("status", s != null ? s.status().dbValue() : null);
            cm.put("updatedAt", s != null && s.updatedAt() != null ? s.updatedAt().toString() : null);
            savedCells.add(cm);
        }
        body.put("cells", savedCells);
        return body;
    }

    private static final class MutableCell {
        final long studentId;
        final long assignmentId;
        String rawInput;
        String comment;
        boolean hasComment;
        Instant expectedUpdatedAt;
        boolean expectNoRow;

        MutableCell(long studentId, long assignmentId) {
            this.studentId = studentId;
            this.assignmentId = assignmentId;
        }
    }
}
