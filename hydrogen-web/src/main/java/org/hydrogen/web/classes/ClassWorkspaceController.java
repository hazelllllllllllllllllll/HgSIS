package org.hydrogen.web.classes;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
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
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassHeaderContext;
import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassMessagingView;
import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassRosterStudent;
import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassSubBinderView;
import org.hydrogen.domain.classes.ClassWorkspaceModels.SwitchableClass;
import org.hydrogen.domain.classes.ClassWorkspaceService;
import org.hydrogen.domain.scheduling.SchedulingClock;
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
import org.springframework.web.servlet.View;

/**
 * Unified Class Workspace web controller ({@code /classes/**}):
 * <ul>
 *   <li>{@code GET /classes} — "My Classes" card hub</li>
 *   <li>{@code GET /classes/{sectionId}} — 303 redirect to Attendance tab</li>
 *   <li>{@code GET /classes/switch} — class dropdown switcher preserving active tab &amp; optional date</li>
 *   <li>{@code GET /classes/{sectionId}/roster} — Smart-Board-Safe Roster &amp; Support tab</li>
 *   <li>{@code GET/POST /classes/{sectionId}/sub-binder} — per-section Digital Sub Binder</li>
 *   <li>{@code GET /classes/{sectionId}/messages} — 1-click Family Messaging &amp; Printable Sheets</li>
 *   <li>{@code GET /classes/{sectionId}/print/roster} &amp; {@code /print/blank-roll} — clean print sheets</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/classes")
@AuditsStudentAccess(action = "class_workspace")
public class ClassWorkspaceController {

    private static final String NOTICE_ATTR = "hydrogen.classes.sub_binder.notice";
    private static final String ERROR_ATTR = "hydrogen.classes.sub_binder.error";
    private static final DateTimeFormatter UPDATED_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a", Locale.US);

    private final TenantPoolManager pools;
    private final ClassWorkspaceService workspaceService;

    public ClassWorkspaceController(TenantPoolManager pools, ClassWorkspaceService workspaceService) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.workspaceService = Objects.requireNonNull(workspaceService, "workspaceService");
    }

    @GetMapping("")
    @AuditsStudentAccess(action = "viewed_classes_index")
    public ModelAndView index(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        List<SwitchableClass> classes = workspaceService.listAccessibleClasses(ds, actor);
        String schoolName = classes.isEmpty() ? "My Classes" : classes.get(0).schoolName();

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("schoolName", schoolName);
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/classes");
        model.put("classes", classes);
        return new ModelAndView("classes/index", model);
    }

    @GetMapping("/{sectionId:\\d+}")
    @AuditsStudentAccess(action = "opened_class_workspace")
    public ModelAndView openSection(
            @PathVariable("sectionId") long sectionId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        DataSource ds = ds();
        requireSectionAccess(ds, actor, sectionId);
        return seeOther("/attendance/sections/" + sectionId);
    }

    @GetMapping("/switch")
    @AuditsStudentAccess(action = "switched_class_workspace")
    public ModelAndView switchClass(
            @RequestParam(name = "sectionId", required = false) String sectionIdParam,
            @RequestParam(name = "tab", required = false) String tabParam,
            @RequestParam(name = "date", required = false) String dateParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        Long targetSectionId = parsePositiveLongOrNull(sectionIdParam);
        if (targetSectionId == null) {
            return seeOther("/classes");
        }
        DataSource ds = ds();
        requireSectionAccess(ds, actor, targetSectionId);

        String tab = normalizeTab(tabParam);
        String validDate = parseIsoDateOrNull(dateParam);
        String dateQuery = validDate != null ? "?date=" + validDate : "";

        String targetUrl = switch (tab) {
            case "attendance" -> "/attendance/sections/" + targetSectionId + dateQuery;
            case "seating" -> "/attendance/sections/" + targetSectionId + "/seating" + dateQuery;
            case "gradebook" -> "/gradebook/sections/" + targetSectionId;
            case "standards" -> "/standards/sections/" + targetSectionId;
            case "roster" -> "/classes/" + targetSectionId + "/roster";
            case "sub-binder" -> "/classes/" + targetSectionId + "/sub-binder";
            case "messages" -> "/classes/" + targetSectionId + "/messages";
            default -> "/attendance/sections/" + targetSectionId + dateQuery;
        };
        return seeOther(targetUrl);
    }

    @GetMapping("/{sectionId:\\d+}/roster")
    @AuditsStudentAccess(action = "viewed_class_roster")
    public ModelAndView roster(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "deskMode", required = false) String deskModeParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        ClassHeaderContext header = loadRequiredHeader(ds, actor, sectionId);
        boolean privacyBlurred = PrivacyBlurFilter.isBlurred(request);
        boolean requestedDeskMode = ticked(deskModeParam);
        boolean effectiveDeskMode = requestedDeskMode && !privacyBlurred;

        List<ClassRosterStudent> roster = workspaceService
                .loadRosterAndSupport(ds, actor, sectionId, effectiveDeskMode, privacyBlurred)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));

        String deskModeHref = effectiveDeskMode
                ? "/classes/" + sectionId + "/roster"
                : "/classes/" + sectionId + "/roster?deskMode=1";

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", privacyBlurred);
        model.put("currentPath", "/classes/" + sectionId + "/roster");
        model.put("header", header);
        model.put("roster", roster);
        model.put("deskMode", effectiveDeskMode);
        model.put("deskModeHref", deskModeHref);
        return new ModelAndView("classes/roster", model);
    }

    @GetMapping("/{sectionId:\\d+}/sub-binder")
    @AuditsStudentAccess(action = "viewed_class_sub_binder")
    public ModelAndView subBinder(
            @PathVariable("sectionId") long sectionId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        ClassHeaderContext header = loadRequiredHeader(ds, actor, sectionId);
        ClassSubBinderView binder = workspaceService
                .loadSubBinder(ds, actor, sectionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/classes/" + sectionId + "/sub-binder");
        model.put("header", header);
        model.put("binder", binder);
        model.put("updatedLabel", formatInstant(binder.updatedAt()));
        model.put("notice", takeSessionAttr(request, NOTICE_ATTR));
        model.put("error", takeSessionAttr(request, ERROR_ATTR));
        return new ModelAndView("classes/sub_binder", model);
    }

    @PostMapping("/{sectionId:\\d+}/sub-binder")
    @AuditsStudentAccess(action = "updated_class_sub_binder")
    public ModelAndView saveSubBinder(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "emergencyPlanNotes", required = false) String emergencyPlanNotes,
            @RequestParam(name = "roomRoutines", required = false) String roomRoutines,
            @RequestParam(name = "reliableHelpers", required = false) String reliableHelpers,
            @RequestParam(name = "neighborContact", required = false) String neighborContact,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        DataSource ds = ds();
        requireSectionAccess(ds, actor, sectionId);

        try {
            workspaceService.saveSubBinder(
                    ds, actor, sectionId, emergencyPlanNotes, roomRoutines, reliableHelpers, neighborContact);
            flashSessionAttr(request, NOTICE_ATTR, "Sub Binder saved.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException ex) {
            flashSessionAttr(request, ERROR_ATTR, ex.getMessage());
        }
        return seeOther("/classes/" + sectionId + "/sub-binder");
    }

    @GetMapping("/{sectionId:\\d+}/messages")
    @AuditsStudentAccess(action = "viewed_class_messages")
    public ModelAndView messages(
            @PathVariable("sectionId") long sectionId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        ClassHeaderContext header = loadRequiredHeader(ds, actor, sectionId);
        ClassMessagingView messaging = workspaceService
                .loadMessagingSummary(ds, actor, sectionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/classes/" + sectionId + "/messages");
        model.put("header", header);
        model.put("messaging", messaging);
        return new ModelAndView("classes/messages", model);
    }

    @GetMapping("/{sectionId:\\d+}/print/roster")
    @AuditsStudentAccess(action = "printed_class_roster")
    public ModelAndView printRoster(
            @PathVariable("sectionId") long sectionId,
            HttpServletRequest request,
            HttpServletResponse response) {
        return renderPrintSheet(sectionId, "roster", request, response);
    }

    @GetMapping("/{sectionId:\\d+}/print/blank-roll")
    @AuditsStudentAccess(action = "printed_class_blank_roll")
    public ModelAndView printBlankRoll(
            @PathVariable("sectionId") long sectionId,
            HttpServletRequest request,
            HttpServletResponse response) {
        return renderPrintSheet(sectionId, "blank-roll", request, response);
    }

    // ---- Helpers --------------------------------------------------------------------------------------------

    private ModelAndView renderPrintSheet(
            long sectionId, String sheetMode, HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        ClassHeaderContext header = loadRequiredHeader(ds, actor, sectionId);
        // Print sheets NEVER load confidential support flags (always Smart-Board-Safe).
        List<ClassRosterStudent> roster = workspaceService
                .loadRosterAndSupport(ds, actor, sectionId, false, false)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("header", header);
        model.put("roster", roster);
        model.put("sheetMode", sheetMode);
        model.put("generatedDate", SchedulingClock.today().toString());
        return new ModelAndView("classes/print_sheet", model);
    }

    private DataSource ds() {
        return pools.primaryFor(TenantContext.requireCurrent());
    }

    private void requireSectionAccess(DataSource ds, long actor, long sectionId) {
        if (!workspaceService.sectionExists(ds, sectionId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Class section not found.");
        }
        if (!workspaceService.canAccessSection(ds, actor, sectionId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for this class section.");
        }
    }

    private ClassHeaderContext loadRequiredHeader(DataSource ds, long actor, long sectionId) {
        requireSectionAccess(ds, actor, sectionId);
        return workspaceService
                .loadHeaderContext(ds, actor, sectionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Class section not found."));
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        boolean variesOnCookie = response.getHeaders(HttpHeaders.VARY).stream()
                .anyMatch(v -> v != null && v.toLowerCase(Locale.ROOT).contains("cookie"));
        if (!variesOnCookie) {
            response.addHeader(HttpHeaders.VARY, "Cookie");
        }
    }

    private static long actor(HttpServletRequest request) {
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private static ModelAndView seeOther(String path) {
        String target = URI.create(path).toString();
        if (!target.startsWith("/") || target.startsWith("//")) {
            throw new IllegalArgumentException("Redirects must stay on this origin: " + path);
        }
        View view = (model, request, response) -> {
            response.setStatus(HttpStatus.SEE_OTHER.value());
            response.setHeader(HttpHeaders.LOCATION, request.getContextPath() + target);
        };
        return new ModelAndView(view);
    }

    private static String normalizeTab(String raw) {
        if (raw == null) {
            return "attendance";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "attendance" -> "attendance";
            case "seating" -> "seating";
            case "gradebook" -> "gradebook";
            case "standards" -> "standards";
            case "roster" -> "roster";
            case "sub-binder" -> "sub-binder";
            case "messages" -> "messages";
            default -> "attendance";
        };
    }

    private static Long parsePositiveLongOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long val = Long.parseLong(raw.trim());
            return val > 0 ? val : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String parseIsoDateOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim()).toString();
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static boolean ticked(String raw) {
        if (raw == null) {
            return false;
        }
        String v = raw.trim().toLowerCase(Locale.ROOT);
        return v.equals("1") || v.equals("true") || v.equals("yes") || v.equals("on");
    }

    private static String formatInstant(Instant instant) {
        if (instant == null) {
            return null;
        }
        ZoneId zone = SchedulingClock.districtZone();
        return UPDATED_FMT.format(instant.atZone(zone));
    }

    private static void flashSessionAttr(HttpServletRequest request, String key, String value) {
        if (value != null && !value.isBlank()) {
            request.getSession(true).setAttribute(key, value);
        }
    }

    private static String takeSessionAttr(HttpServletRequest request, String key) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object value = session.getAttribute(key);
        if (value != null) {
            session.removeAttribute(key);
        }
        return value instanceof String s ? s : null;
    }
}
