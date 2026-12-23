package org.hydrogen.web.attendance;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.net.URI;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.ElementaryRollCallAccessDeniedException;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.HomeroomSheet;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.StudentRollCallEntry;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.SubmitHomeroomRequest;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.SubmitHomeroomResult;
import org.hydrogen.domain.attendance.ElementaryRollCallService;
import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassHeaderContext;
import org.hydrogen.domain.classes.ClassWorkspaceService;
import org.hydrogen.domain.grading.gradebook.GradebookModels.AccessibleSection;
import org.hydrogen.domain.grading.gradebook.GradebookService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.View;

/**
 * Web controller for K-5 Elementary AM/PM Homeroom Roll-Call + 1-Click Lunch Count
 * ({@code GET /attendance/elementary/{sectionId}} and {@code POST /attendance/elementary/{sectionId}}).
 *
 * <p>Enforces authentication ({@code 401}), teacher section scope or school/district reach with
 * {@code attendance.elementary_rollcall} ({@code 403}), FERPA access auditing ({@link AuditsStudentAccess}),
 * CSRF protection on POST, {@code Cache-Control: private, no-store}, {@code Vary: Cookie}, and
 * zero exposure of confidential meal eligibility tiers.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/attendance/elementary")
@AuditsStudentAccess(action = "elementary_homeroom_rollcall")
public class ElementaryRollCallController {

    private static final String NOTICE_ATTR = "hydrogen.attendance.elementary.notice";
    private static final String ERROR_ATTR = "hydrogen.attendance.elementary.error";

    private static final Pattern AM_BRACKET = Pattern.compile("^am\\[(\\d+)]$");
    private static final Pattern PM_BRACKET = Pattern.compile("^pm\\[(\\d+)]$");
    private static final Pattern LUNCH_BRACKET = Pattern.compile("^lunch\\[(\\d+)]$");
    private static final Pattern AM_UNDERSCORE = Pattern.compile("^am_(\\d+)$");
    private static final Pattern PM_UNDERSCORE = Pattern.compile("^pm_(\\d+)$");
    private static final Pattern LUNCH_UNDERSCORE = Pattern.compile("^lunch_(\\d+)$");

    private final TenantPoolManager pools;
    private final ElementaryRollCallService rollCallService;
    private final GradebookService gradebook;
    private final ClassWorkspaceService classWorkspace;

    public ElementaryRollCallController(
            TenantPoolManager pools,
            ElementaryRollCallService rollCallService) {
        this(pools, rollCallService, (GradebookService) null, (ClassWorkspaceService) null);
    }

    @Autowired
    public ElementaryRollCallController(
            TenantPoolManager pools,
            ElementaryRollCallService rollCallService,
            ObjectProvider<GradebookService> gradebookProvider,
            ObjectProvider<ClassWorkspaceService> classWorkspaceProvider) {
        this(
                pools,
                rollCallService,
                gradebookProvider != null ? gradebookProvider.getIfAvailable() : null,
                classWorkspaceProvider != null ? classWorkspaceProvider.getIfAvailable() : null);
    }

    private ElementaryRollCallController(
            TenantPoolManager pools,
            ElementaryRollCallService rollCallService,
            GradebookService gradebook,
            ClassWorkspaceService classWorkspace) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.rollCallService = Objects.requireNonNull(rollCallService, "rollCallService");
        this.gradebook = gradebook;
        this.classWorkspace = classWorkspace;
    }

    @ExceptionHandler(ElementaryRollCallAccessDeniedException.class)
    public void handleAccessDenied(ElementaryRollCallAccessDeniedException ex) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
    }

    @GetMapping("/switch")
    @AuditsStudentAccess(action = "elementary_homeroom_rollcall")
    public ModelAndView switchHomeroom(
            @RequestParam(name = "sectionId", required = false) String sectionIdParam,
            @RequestParam(name = "date", required = false) String dateParam,
            @RequestParam(name = "session", required = false) String sessionParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        requireActor(request);
        Long targetSectionId = parsePositiveLongOrNull(sectionIdParam);
        if (targetSectionId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a valid homeroom.");
        }
        LocalDate date = parseDateOrNull(dateParam);
        String session = normalizeSessionOrNull(sessionParam);
        return seeOther(rollCallPath(targetSectionId, date, session));
    }

    @GetMapping("/{sectionId}")
    @AuditsStudentAccess(action = "elementary_homeroom_rollcall")
    public ModelAndView show(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "date", required = false) String dateParam,
            @RequestParam(name = "session", required = false) String sessionParam,
            @RequestParam(name = "notice", required = false) String noticeParam,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        if (sectionId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a valid homeroom.");
        }

        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        LocalDate date = parseDateOrDefault(dateParam, rollCallService.today());

        HomeroomSheet sheet = loadSheetOrThrow(ds, actor, sectionId, date);
        String requestedSession = normalizeSessionOrNull(sessionParam);
        String activeSession = requestedSession != null ? requestedSession : sheet.defaultSessionSlot();

        String flashNotice = takeFlash(request, NOTICE_ATTR);
        String flashError = takeFlash(request, ERROR_ATTR);
        String notice = flashNotice != null ? flashNotice : clean(noticeParam);
        String error = flashError != null ? flashError : clean(errorParam);

        return new ModelAndView(
                "attendance/elementary_rollcall",
                sheetModel(tenant, ds, request, actor, sheet, activeSession, notice, error));
    }

    @PostMapping("/{sectionId}")
    @AuditsStudentAccess(action = "elementary_homeroom_rollcall")
    public ModelAndView submit(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        if (sectionId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a valid homeroom.");
        }

        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        LocalDate date = parseDateOrDefault(form.get("date"), rollCallService.today());
        String rawSession = clean(form.get("session"));
        if (rawSession == null) {
            rawSession = clean(form.get("activeSession"));
        }
        String activeSession = normalizeSessionOrNull(rawSession);
        if (activeSession == null) {
            activeSession = "AM";
        }
        String notes = form.get("notes");
        List<StudentRollCallEntry> entries = parseEntries(request, form);

        SubmitHomeroomResult result;
        try {
            result = rollCallService.submitHomeroomRollCall(
                    ds, actor, sectionId, date, new SubmitHomeroomRequest(activeSession, entries, notes));
        } catch (ElementaryRollCallAccessDeniedException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            if (isNotFoundMessage(ex.getMessage())) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
            }
            HomeroomSheet sheet = loadSheetOrThrow(ds, actor, sectionId, date);
            return new ModelAndView(
                    "attendance/elementary_rollcall",
                    sheetModel(tenant, ds, request, actor, sheet, activeSession, null, ex.getMessage()),
                    HttpStatus.UNPROCESSABLE_ENTITY);
        }

        if (!result.ok()) {
            HomeroomSheet sheet = loadSheetOrThrow(ds, actor, sectionId, date);
            return new ModelAndView(
                    "attendance/elementary_rollcall",
                    sheetModel(tenant, ds, request, actor, sheet, activeSession, null, result.error()),
                    HttpStatus.UNPROCESSABLE_ENTITY);
        }

        StringBuilder msg = new StringBuilder("We saved roll-call and lunch counts for ")
                .append(date)
                .append(" (")
                .append(result.savedMarksCount())
                .append(result.savedMarksCount() == 1 ? " mark, " : " marks, ")
                .append(result.totals().totalMeals())
                .append(result.totals().totalMeals() == 1 ? " kitchen meal)." : " kitchen meals).");
        if (result.skippedLockedCount() > 0) {
            msg.append(" ")
                    .append(result.skippedLockedCount())
                    .append(result.skippedLockedCount() == 1
                            ? " row locked by Attendance Desk stayed unchanged."
                            : " rows locked by Attendance Desk stayed unchanged.");
        }
        flash(request, NOTICE_ATTR, msg.toString());
        return seeOther(rollCallPath(sectionId, date, activeSession));
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private HomeroomSheet loadSheetOrThrow(DataSource ds, long actor, long sectionId, LocalDate date) {
        try {
            return rollCallService.loadHomeroomSheet(ds, actor, sectionId, date);
        } catch (ElementaryRollCallAccessDeniedException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            if (isNotFoundMessage(ex.getMessage())) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
            }
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    private Map<String, Object> sheetModel(
            TenantDescriptor tenant,
            DataSource ds,
            HttpServletRequest request,
            long actor,
            HomeroomSheet sheet,
            String activeSession,
            String notice,
            String error) {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", rollCallPath(sheet.section().sectionId(), sheet.attendanceDate(), activeSession));
        model.put("sheet", sheet);
        model.put("activeSession", activeSession);
        model.put("accessibleSections", loadAccessibleSections(ds, actor));
        model.put("classHeader", loadClassHeader(ds, actor, sheet.section().sectionId()));
        model.put("canViewKitchenRollup", canViewKitchenRollup(ds, actor, sheet.section().schoolId()));
        model.put("notice", notice);
        model.put("error", error);
        return model;
    }

    private List<AccessibleSection> loadAccessibleSections(DataSource ds, long actor) {
        if (gradebook == null) {
            return List.of();
        }
        return gradebook.listAccessibleSections(ds, actor);
    }

    private ClassHeaderContext loadClassHeader(DataSource ds, long actor, long sectionId) {
        if (classWorkspace == null) {
            return null;
        }
        return classWorkspace.loadHeaderContext(ds, actor, sectionId).orElse(null);
    }

    private boolean canViewKitchenRollup(DataSource ds, long actor, long schoolId) {
        if (actor <= 0 || schoolId <= 0) {
            return false;
        }
        Integer cnt = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.roles r ON r.id = ura.role_id
                        JOIN dbo.users u ON u.id = ura.user_id
                        JOIN dbo.role_permissions rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND r.reach COLLATE DATABASE_DEFAULT IN (N'open_enrollments', N'all_enrollments')
                          AND (ura.school_id IS NULL OR ura.school_id = ?)
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (
                              N'cafeteria.menus_manage',
                              N'cafeteria.desk',
                              N'cafeteria.pos_operate',
                              N'home.briefing_view',
                              N'attendance.elementary_rollcall',
                              N'attendance.desk_school_wide',
                              N'attendance.record_marks')
                        """)
                .params(actor, schoolId)
                .query(Integer.class)
                .single();
        return cnt != null && cnt > 0;
    }

    static List<StudentRollCallEntry> parseEntries(HttpServletRequest request, Map<String, String> form) {
        Set<Long> studentIds = new LinkedHashSet<>();
        Map<Long, String> amCodes = new LinkedHashMap<>();
        Map<Long, String> pmCodes = new LinkedHashMap<>();
        Map<Long, String> lunchChoices = new LinkedHashMap<>();

        String[] rawIds = request.getParameterValues("studentIds");
        if (rawIds != null) {
            for (String raw : rawIds) {
                Long parsed = parsePositiveLongOrNull(raw);
                if (parsed == null) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid student ID in submission.");
                }
                studentIds.add(parsed);
            }
        }

        for (Map.Entry<String, String> entry : form.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            Long id = matchStudentId(key, AM_BRACKET, AM_UNDERSCORE);
            if (id != null) {
                studentIds.add(id);
                amCodes.put(id, clean(value));
                continue;
            }
            id = matchStudentId(key, PM_BRACKET, PM_UNDERSCORE);
            if (id != null) {
                studentIds.add(id);
                pmCodes.put(id, clean(value));
                continue;
            }
            id = matchStudentId(key, LUNCH_BRACKET, LUNCH_UNDERSCORE);
            if (id != null) {
                studentIds.add(id);
                String trimmed = clean(value);
                lunchChoices.put(id, trimmed == null ? "" : trimmed);
            }
        }

        List<StudentRollCallEntry> entries = new ArrayList<>(studentIds.size());
        for (Long studentId : studentIds) {
            String lunch = lunchChoices.containsKey(studentId) ? lunchChoices.get(studentId) : null;
            entries.add(new StudentRollCallEntry(
                    studentId,
                    amCodes.get(studentId),
                    pmCodes.get(studentId),
                    lunch));
        }
        return entries;
    }

    private static Long matchStudentId(String key, Pattern primary, Pattern alternate) {
        Matcher m = primary.matcher(key);
        if (!m.matches()) {
            m = alternate.matcher(key);
        }
        if (!m.matches()) {
            return null;
        }
        Long id = parsePositiveLongOrNull(m.group(1));
        if (id == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid student ID in submission.");
        }
        return id;
    }

    private static String rollCallPath(long sectionId, LocalDate date, String session) {
        StringBuilder sb = new StringBuilder("/attendance/elementary/").append(sectionId);
        boolean hasQuery = false;
        if (date != null) {
            sb.append("?date=").append(date);
            hasQuery = true;
        }
        if (session != null) {
            sb.append(hasQuery ? "&session=" : "?session=").append(session);
        }
        return sb.toString();
    }

    private static String normalizeSessionOrNull(String raw) {
        String c = clean(raw);
        if (c == null) {
            return null;
        }
        String upper = c.toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "AM", "PM", "BOTH" -> upper;
            default -> null;
        };
    }

    private static boolean isNotFoundMessage(String message) {
        return message != null && message.toLowerCase(Locale.ROOT).contains("not found");
    }

    private static long requireActor(HttpServletRequest request) {
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        var current = TemplateSecurity.currentUser();
        if (current != null && current.userId() > 0) {
            return current.userId();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static ModelAndView seeOther(String path) {
        String target = URI.create(path).toString();
        if (!target.startsWith("/") || target.startsWith("//")) {
            throw new IllegalArgumentException("Redirects must stay on this site: " + path);
        }
        View view = (model, request, response) -> {
            response.setStatus(HttpStatus.SEE_OTHER.value());
            response.setHeader(HttpHeaders.LOCATION, request.getContextPath() + target);
        };
        return new ModelAndView(view);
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
        return val instanceof String s && !s.isBlank() ? s : null;
    }

    private static LocalDate parseDateOrDefault(String raw, LocalDate fallback) {
        LocalDate parsed = parseDateOrNull(raw);
        return parsed != null ? parsed : fallback;
    }

    private static LocalDate parseDateOrNull(String raw) {
        String c = clean(raw);
        if (c == null) {
            return null;
        }
        try {
            return LocalDate.parse(c);
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static Long parsePositiveLongOrNull(String raw) {
        String c = clean(raw);
        if (c == null) {
            return null;
        }
        try {
            long parsed = Long.parseLong(c);
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
