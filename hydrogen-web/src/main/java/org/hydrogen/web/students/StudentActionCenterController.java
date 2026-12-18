package org.hydrogen.web.students;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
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
import static org.hydrogen.domain.actioncenter.StudentActionCenterModels.*;

import org.hydrogen.domain.actioncenter.StudentActionCenterModels.*;
import org.hydrogen.domain.actioncenter.StudentActionCenterService;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.UiShellContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.view.RedirectView;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring MVC controller for the Hydrogen SIS Student Action Center ({@code V079}).
 *
 * <p>Requires an authenticated user holding {@code students.action_center} (redirects unauthenticated
 * visitors to {@code /sign-in}; returns HTTP 403 when lacking the permission). All session-scoped preview,
 * one-time execution receipt, and flash attributes are persisted as compact JSON or plain {@link String}
 * values so they remain strictly compatible with {@code JsonSessionAttributeCodec}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("Student Action Center workspace; access-controlled via students.action_center and append-only audit ledger.")
public class StudentActionCenterController {

    public static final String ACTION_CENTER_PATH = "/students/action-center";
    public static final String SESSION_PREVIEW_KEY = "hydrogen.actionCenter.preview";
    public static final String SESSION_RESULT_KEY = "hydrogen.actionCenter.result";

    private static final String SESSION_NOTICE_KEY = "hydrogen.actionCenter.notice";
    private static final String SESSION_ERROR_KEY = "hydrogen.actionCenter.error";
    private static final String SESSION_DRAFT_KEY = "hydrogen.actionCenter.draft";
    private static final int RECENT_RUN_LIMIT = 15;
    private static final int MAX_PROMPT_LENGTH = 1000;

    private static final Logger log = LoggerFactory.getLogger(StudentActionCenterController.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final TenantPoolManager pools;
    private final StudentActionCenterService service;

    public StudentActionCenterController(TenantPoolManager pools, StudentActionCenterService service) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.service = Objects.requireNonNull(service, "service");
    }

    // ---- GET Workspace ---------------------------------------------------------------------------------

    @GetMapping(ACTION_CENTER_PATH)
    public String index(
            @RequestParam(name = "ids", required = false) List<String> rawIds,
            @RequestParam(name = "studentIds", required = false) List<String> rawStudentIds,
            @RequestParam(name = "groupId", required = false) Long groupId,
            @RequestParam(name = "smartGroup", required = false) String smartGroup,
            @RequestParam(name = "prompt", required = false) String promptParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        applyNoStoreHeaders(response);
        AuthContext ctx = resolveAuth(request);
        if (ctx == null) {
            return "redirect:/sign-in";
        }
        requireActionCenterPermission(ctx);

        Long activeSchoolId = UiShellContext.activeSchoolId();
        List<StudentRow> allStudents = service.listStudents(ctx.ds(), ctx.userId(), activeSchoolId);
        List<StudentGroupView> groups = service.listGroups(ctx.ds(), ctx.userId(), activeSchoolId);
        List<SmartGroupView> smartGroups = service.listSmartGroups(ctx.ds(), ctx.userId(), activeSchoolId);
        List<String> counselorNames = service.listCounselorNames(ctx.ds(), activeSchoolId);
        List<RunHistoryItem> recentRuns = service.listRecentRuns(ctx.ds(), ctx.userId(), RECENT_RUN_LIMIT);

        List<Long> urlIds = parseIdParams(rawIds, rawStudentIds);
        String cleanSmartGroup = smartGroup == null ? "" : smartGroup.trim();
        boolean hasUrlSelection = !urlIds.isEmpty() || (groupId != null && groupId > 0) || !cleanSmartGroup.isEmpty();

        StagedPreview staged = readSessionJson(request, SESSION_PREVIEW_KEY, StagedPreview.class);
        ExecutionResult lastResult = takeSessionJson(request, SESSION_RESULT_KEY, ExecutionResult.class);
        DraftState draft = takeSessionJson(request, SESSION_DRAFT_KEY, DraftState.class);
        String notice = takeSessionString(request, SESSION_NOTICE_KEY);
        String errorMessage = takeSessionString(request, SESSION_ERROR_KEY);

        Set<Long> selectedIds = new LinkedHashSet<>();
        String activeGroupKey = "";
        String prompt = promptParam == null ? "" : promptParam.trim();

        if (hasUrlSelection) {
            // A fresh selection via URL parameters clears any staged preview for an older selection.
            removeSessionAttribute(request, SESSION_PREVIEW_KEY);
            staged = null;
            if (groupId != null && groupId > 0) {
                for (StudentGroupView g : groups) {
                    if (g.id() == groupId.longValue()) {
                        selectedIds.addAll(g.memberStudentIds());
                        activeGroupKey = "group:" + g.id();
                        break;
                    }
                }
            } else if (!cleanSmartGroup.isEmpty()) {
                selectedIds.addAll(service.resolveSmartGroupStudentIds(
                        ctx.ds(), ctx.userId(), activeSchoolId, cleanSmartGroup));
                activeGroupKey = cleanSmartGroup;
            } else {
                selectedIds.addAll(urlIds);
            }
        } else if (staged != null) {
            if (staged.selectedIds() != null) {
                selectedIds.addAll(staged.selectedIds());
            }
            activeGroupKey = staged.activeGroupKey() == null ? "" : staged.activeGroupKey();
            if (prompt.isEmpty() && staged.plan() != null) {
                prompt = staged.plan().prompt();
            }
        } else if (draft != null) {
            if (draft.selectedIds() != null) {
                selectedIds.addAll(draft.selectedIds());
            }
            activeGroupKey = draft.activeGroupKey() == null ? "" : draft.activeGroupKey();
            if (prompt.isEmpty() && draft.prompt() != null) {
                prompt = draft.prompt();
            }
        }

        // Restrict displayed selectedIds to students actually visible in allStudents.
        Set<Long> visibleIdSet = new LinkedHashSet<>();
        for (StudentRow row : allStudents) {
            visibleIdSet.add(row.studentId());
        }
        selectedIds.retainAll(visibleIdSet);

        model.addAttribute("districtName", UiShellContext.resolveDistrictName(ctx.tenant().displayName()));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("allStudents", allStudents);
        model.addAttribute("selectedIds", Collections.unmodifiableSet(selectedIds));
        model.addAttribute("groups", groups);
        model.addAttribute("smartGroups", smartGroups);
        model.addAttribute("counselorNames", counselorNames);
        model.addAttribute("activeGroupKey", activeGroupKey);
        model.addAttribute("prompt", prompt);
        model.addAttribute("previewPlan", staged != null ? staged.plan() : null);
        model.addAttribute("previewToken", staged != null ? staged.token() : null);
        model.addAttribute("lastResult", lastResult);
        model.addAttribute("recentRuns", recentRuns);
        model.addAttribute("notice", notice);
        model.addAttribute("errorMessage", errorMessage);
        return "students/action_center";
    }

    // ---- POST Preview ----------------------------------------------------------------------------------

    @PostMapping(ACTION_CENTER_PATH + "/preview")
    public View preview(
            @RequestParam(name = "studentIds", required = false) List<String> rawStudentIds,
            @RequestParam(name = "ids", required = false) List<String> rawIds,
            @RequestParam(name = "smartGroup", required = false) String smartGroup,
            @RequestParam(name = "groupId", required = false) Long groupId,
            @RequestParam(name = "prompt", required = false) String prompt,
            @RequestParam(name = "promptText", required = false) String promptText,
            HttpServletRequest request,
            HttpServletResponse response) {
        applyNoStoreHeaders(response);
        AuthContext ctx = resolveAuth(request);
        if (ctx == null) {
            return seeOther("/sign-in");
        }
        requireActionCenterPermission(ctx);

        removeSessionAttribute(request, SESSION_RESULT_KEY);
        removeSessionAttribute(request, SESSION_PREVIEW_KEY);

        Long activeSchoolId = UiShellContext.activeSchoolId();
        String rawPrompt = (prompt != null && !prompt.isBlank()) ? prompt : (promptText == null ? "" : promptText);
        String cleanPrompt = cleanPrompt(rawPrompt);

        List<Long> selectedIds = parseIdParams(rawStudentIds, rawIds);
        String activeGroupKey = "";
        String cleanSmart = smartGroup == null ? "" : smartGroup.trim();
        if (selectedIds.isEmpty() && groupId != null && groupId > 0) {
            for (StudentGroupView g : service.listGroups(ctx.ds(), ctx.userId(), activeSchoolId)) {
                if (g.id() == groupId.longValue()) {
                    selectedIds = g.memberStudentIds();
                    activeGroupKey = "group:" + g.id();
                    break;
                }
            }
        } else if (selectedIds.isEmpty() && !cleanSmart.isEmpty()) {
            selectedIds = service.resolveSmartGroupStudentIds(ctx.ds(), ctx.userId(), activeSchoolId, cleanSmart);
            activeGroupKey = cleanSmart;
        }

        if (cleanPrompt.isEmpty()) {
            writeSessionJson(request, SESSION_DRAFT_KEY, new DraftState(selectedIds, activeGroupKey, ""));
            flashString(request, SESSION_ERROR_KEY, "Enter a plain-English instruction before previewing actions.");
            return seeOther(ACTION_CENTER_PATH);
        }

        try {
            ActionPlan plan = service.previewPlan(ctx.ds(), ctx.userId(), activeSchoolId, selectedIds, cleanPrompt);
            String token = generatePreviewToken();
            writeSessionJson(request, SESSION_PREVIEW_KEY, new StagedPreview(token, selectedIds, activeGroupKey, plan));
            removeSessionAttribute(request, SESSION_DRAFT_KEY);
            return seeOther(ACTION_CENTER_PATH);
        } catch (ActionCenterException ex) {
            writeSessionJson(request, SESSION_DRAFT_KEY, new DraftState(selectedIds, activeGroupKey, cleanPrompt));
            flashString(request, SESSION_ERROR_KEY, cleanMessage(ex, "Unable to build action preview."));
            return seeOther(ACTION_CENTER_PATH);
        }
    }

    // ---- POST Execute ----------------------------------------------------------------------------------

    @PostMapping(ACTION_CENTER_PATH + "/execute")
    public View execute(
            @RequestParam(name = "previewToken", defaultValue = "") String previewToken,
            @RequestParam(name = "confirmRun", defaultValue = "false") boolean confirmRun,
            HttpServletRequest request,
            HttpServletResponse response) {
        applyNoStoreHeaders(response);
        AuthContext ctx = resolveAuth(request);
        if (ctx == null) {
            return seeOther("/sign-in");
        }
        requireActionCenterPermission(ctx);

        StagedPreview staged = readSessionJson(request, SESSION_PREVIEW_KEY, StagedPreview.class);
        if (staged == null || staged.plan() == null || staged.token() == null || staged.token().isBlank()) {
            flashString(request, SESSION_ERROR_KEY,
                    "No staged action plan was found in your session. Build a fresh preview before running.");
            return seeOther(ACTION_CENTER_PATH);
        }

        if (!constantTimeEquals(staged.token(), previewToken == null ? "" : previewToken.trim())) {
            flashString(request, SESSION_ERROR_KEY,
                    "Preview confirmation token did not match or expired. Review the plan and try again.");
            return seeOther(ACTION_CENTER_PATH);
        }

        if (!confirmRun) {
            flashString(request, SESSION_ERROR_KEY,
                    "Confirm that you reviewed the action plan before running it.");
            return seeOther(ACTION_CENTER_PATH);
        }

        if (staged.selectedIds() == null || staged.selectedIds().isEmpty()) {
            flashString(request, SESSION_ERROR_KEY,
                    "Select at least one student before executing this action plan.");
            return seeOther(ACTION_CENTER_PATH);
        }

        if (staged.plan().steps().isEmpty()) {
            flashString(request, SESSION_ERROR_KEY,
                    "The staged plan has no executable steps. Update your instruction and preview again.");
            return seeOther(ACTION_CENTER_PATH);
        }

        Long activeSchoolId = UiShellContext.activeSchoolId();
        try {
            ExecutionResult result = service.executePlan(
                    ctx.ds(),
                    ctx.userId(),
                    activeSchoolId,
                    staged.selectedIds(),
                    staged.plan(),
                    requestBaseUrl(request));
            removeSessionAttribute(request, SESSION_PREVIEW_KEY);
            removeSessionAttribute(request, SESSION_DRAFT_KEY);
            writeSessionJson(request, SESSION_RESULT_KEY, result);
            if (RUN_FAILED.equals(result.status())) {
                flashString(request, SESSION_ERROR_KEY, result.summaryText());
            } else {
                flashString(request, SESSION_NOTICE_KEY, result.summaryText());
            }
            return seeOther(ACTION_CENTER_PATH);
        } catch (ActionCenterException ex) {
            flashString(request, SESSION_ERROR_KEY, cleanMessage(ex, "Action Center execution failed."));
            return seeOther(ACTION_CENTER_PATH);
        }
    }

    // ---- POST Cancel -----------------------------------------------------------------------------------

    @PostMapping(ACTION_CENTER_PATH + "/cancel")
    public View cancel(HttpServletRequest request, HttpServletResponse response) {
        applyNoStoreHeaders(response);
        AuthContext ctx = resolveAuth(request);
        if (ctx == null) {
            return seeOther("/sign-in");
        }
        requireActionCenterPermission(ctx);

        removeSessionAttribute(request, SESSION_PREVIEW_KEY);
        removeSessionAttribute(request, SESSION_DRAFT_KEY);
        flashString(request, SESSION_NOTICE_KEY, "Action preview cleared.");
        return seeOther(ACTION_CENTER_PATH);
    }

    // ---- POST Saved Groups CRUD ------------------------------------------------------------------------

    @PostMapping(ACTION_CENTER_PATH + "/groups")
    public View createGroup(
            @RequestParam(name = "name", defaultValue = "") String name,
            @RequestParam(name = "description", defaultValue = "") String description,
            @RequestParam(name = "studentIds", required = false) List<String> rawStudentIds,
            @RequestParam(name = "ids", required = false) List<String> rawIds,
            HttpServletRequest request,
            HttpServletResponse response) {
        applyNoStoreHeaders(response);
        AuthContext ctx = resolveAuth(request);
        if (ctx == null) {
            return seeOther("/sign-in");
        }
        requireActionCenterPermission(ctx);

        List<Long> memberIds = parseIdParams(rawStudentIds, rawIds);
        try {
            StudentGroupView created = service.createGroup(ctx.ds(), ctx.userId(), name, description, memberIds);
            flashString(request, SESSION_NOTICE_KEY,
                    "Saved group \"" + created.name() + "\" (" + created.memberCount()
                            + (created.memberCount() == 1 ? " student)." : " students)."));
            return seeOther(ACTION_CENTER_PATH + "?groupId=" + created.id());
        } catch (ActionCenterException ex) {
            flashString(request, SESSION_ERROR_KEY, cleanMessage(ex, "Unable to save student group."));
            return seeOther(ACTION_CENTER_PATH);
        }
    }

    @PostMapping(ACTION_CENTER_PATH + "/groups/{groupId}/delete")
    public View deleteGroup(
            @PathVariable("groupId") long groupId,
            HttpServletRequest request,
            HttpServletResponse response) {
        applyNoStoreHeaders(response);
        AuthContext ctx = resolveAuth(request);
        if (ctx == null) {
            return seeOther("/sign-in");
        }
        requireActionCenterPermission(ctx);

        try {
            service.deleteGroup(ctx.ds(), ctx.userId(), groupId);
            flashString(request, SESSION_NOTICE_KEY, "Saved student group deleted.");
        } catch (ActionCenterException ex) {
            flashString(request, SESSION_ERROR_KEY, cleanMessage(ex, "Unable to delete student group."));
        }
        return seeOther(ACTION_CENTER_PATH);
    }

    // ---- Auth, Session & Request Helpers ---------------------------------------------------------------

    private AuthContext resolveAuth(HttpServletRequest request) {
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Long userId = resolveUserId(request);
        if (userId == null) {
            return null;
        }
        return new AuthContext(tenant, pools.primaryFor(tenant), userId);
    }

    private void requireActionCenterPermission(AuthContext ctx) {
        if (!service.hasPermission(ctx.ds(), ctx.userId())) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Missing permission: " + PERMISSION_ACTION_CENTER);
        }
    }

    private static Long resolveUserId(HttpServletRequest request) {
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number num && num.longValue() > 0) {
            return num.longValue();
        }
        AuthUser user = TemplateSecurity.currentUser();
        if (user != null && user.userId() > 0) {
            return user.userId();
        }
        return null;
    }

    private static void applyNoStoreHeaders(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static View seeOther(String target) {
        RedirectView view = new RedirectView(target, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static String generatePreviewToken() {
        byte[] bytes = new byte[24];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static boolean constantTimeEquals(String expected, String supplied) {
        if (expected == null || supplied == null || expected.isEmpty() || supplied.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8));
    }

    private static List<Long> parseIdParams(List<String> primary, List<String> fallback) {
        Set<Long> out = new LinkedHashSet<>();
        addParsedIds(primary, out);
        addParsedIds(fallback, out);
        return List.copyOf(out);
    }

    private static void addParsedIds(List<String> rawValues, Set<Long> out) {
        if (rawValues == null) {
            return;
        }
        for (String raw : rawValues) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            for (String token : raw.split("[,\\s]+")) {
                String trimmed = token.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                try {
                    long parsed = Long.parseLong(trimmed);
                    if (parsed > 0) {
                        out.add(parsed);
                    }
                } catch (NumberFormatException ignored) {
                    // Ignore malformed student ID query fragments.
                }
            }
        }
    }

    private static String cleanPrompt(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        return trimmed.length() <= MAX_PROMPT_LENGTH ? trimmed : trimmed.substring(0, MAX_PROMPT_LENGTH).trim();
    }

    private static String cleanMessage(Exception ex, String fallback) {
        String msg = ex != null ? ex.getMessage() : null;
        return (msg != null && !msg.isBlank()) ? msg : fallback;
    }

    private static String requestBaseUrl(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        String scheme = request.getScheme();
        String host = request.getServerName();
        int port = request.getServerPort();
        if (scheme == null || host == null || host.isBlank()) {
            return "";
        }
        boolean standardPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443)
                || port <= 0;
        return standardPort ? scheme + "://" + host : scheme + "://" + host + ":" + port;
    }

    private static void flashString(HttpServletRequest request, String key, String value) {
        if (value != null && !value.isBlank()) {
            request.getSession(true).setAttribute(key, value);
        }
    }

    private static void writeSessionJson(HttpServletRequest request, String key, Object value) {
        if (value == null) {
            return;
        }
        try {
            request.getSession(true).setAttribute(key, JSON.writeValueAsString(value));
        } catch (RuntimeException ex) {
            log.warn("Unable to serialize Action Center session attribute {}: {}", key, ex.getMessage());
        }
    }

    private static String readSessionString(HttpServletRequest request, String key) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object val = session.getAttribute(key);
        return val instanceof String s && !s.isBlank() ? s : null;
    }

    private static String takeSessionString(HttpServletRequest request, String key) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object val = session.getAttribute(key);
        if (val != null) {
            session.removeAttribute(key);
        }
        return val instanceof String s && !s.isBlank() ? s : null;
    }

    private static <T> T readSessionJson(HttpServletRequest request, String key, Class<T> type) {
        String raw = readSessionString(request, key);
        if (raw == null) {
            return null;
        }
        try {
            return JSON.readValue(raw, type);
        } catch (RuntimeException ex) {
            log.warn("Unable to deserialize Action Center session attribute {}: {}", key, ex.getMessage());
            removeSessionAttribute(request, key);
            return null;
        }
    }

    private static <T> T takeSessionJson(HttpServletRequest request, String key, Class<T> type) {
        String raw = takeSessionString(request, key);
        if (raw == null) {
            return null;
        }
        try {
            return JSON.readValue(raw, type);
        } catch (RuntimeException ex) {
            log.warn("Unable to deserialize Action Center session attribute {}: {}", key, ex.getMessage());
            return null;
        }
    }

    private static void removeSessionAttribute(HttpServletRequest request, String key) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.removeAttribute(key);
        }
    }

    private record AuthContext(TenantDescriptor tenant, DataSource ds, long userId) {}

    private record StagedPreview(String token, List<Long> selectedIds, String activeGroupKey, ActionPlan plan) {}

    private record DraftState(List<Long> selectedIds, String activeGroupKey, String prompt) {}
}
