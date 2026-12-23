package org.hydrogen.web.cafeteria;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.ElementaryRollCallAccessDeniedException;
import org.hydrogen.domain.attendance.ElementaryRollCallModels.KitchenLunchRollup;
import org.hydrogen.domain.attendance.ElementaryRollCallService;
import org.hydrogen.domain.cafeteria.CafeteriaAccessService;
import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

/**
 * Web controller for the Building Kitchen Lunch Count Rollup ({@code GET /cafeteria/kitchen-rollup}).
 *
 * <p>Renders building Hot/Cold/Sack/Milk/Home totals, room submission timestamps, missing rooms, and
 * absent exclusions for authorized cafeteria, school admin, district admin, and attendance clerk roles.
 * Strictly operational: NEVER queries or surfaces confidential USDA meal eligibility tiers.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/cafeteria/kitchen-rollup")
@AuditsStudentAccess(action = "cafeteria_kitchen_lunch_rollup")
public class KitchenLunchRollupController {

    private final TenantPoolManager pools;
    private final ElementaryRollCallService rollCallService;
    private final CafeteriaAccessService cafeteriaAccess;
    private final SchoolDirectory schoolDirectory;

    public KitchenLunchRollupController(
            TenantPoolManager pools,
            ElementaryRollCallService rollCallService) {
        this(pools, rollCallService, (CafeteriaAccessService) null, (SchoolDirectory) null);
    }

    @Autowired
    public KitchenLunchRollupController(
            TenantPoolManager pools,
            ElementaryRollCallService rollCallService,
            ObjectProvider<CafeteriaAccessService> cafeteriaAccessProvider,
            ObjectProvider<SchoolDirectory> schoolDirectoryProvider) {
        this(
                pools,
                rollCallService,
                cafeteriaAccessProvider != null ? cafeteriaAccessProvider.getIfAvailable() : null,
                schoolDirectoryProvider != null ? schoolDirectoryProvider.getIfAvailable() : null);
    }

    private KitchenLunchRollupController(
            TenantPoolManager pools,
            ElementaryRollCallService rollCallService,
            CafeteriaAccessService cafeteriaAccess,
            SchoolDirectory schoolDirectory) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.rollCallService = Objects.requireNonNull(rollCallService, "rollCallService");
        this.cafeteriaAccess = cafeteriaAccess;
        this.schoolDirectory = schoolDirectory;
    }

    @ExceptionHandler(ElementaryRollCallAccessDeniedException.class)
    public void handleAccessDenied(ElementaryRollCallAccessDeniedException ex) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
    }

    @GetMapping
    @AuditsStudentAccess(action = "cafeteria_kitchen_lunch_rollup")
    public ModelAndView show(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "date", required = false) String dateParam,
            @RequestParam(name = "notice", required = false) String noticeParam,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        LocalDate serviceDate = parseDateOrDefault(dateParam, rollCallService.today());

        List<SchoolOption> visibleSchools = loadPermittedSchools(ds, actor);
        long activeSchoolId;
        if (schoolId != null) {
            if (schoolId <= 0) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a valid school.");
            }
            activeSchoolId = schoolId;
        } else {
            if (visibleSchools.isEmpty()) {
                throw new ResponseStatusException(
                        HttpStatus.FORBIDDEN, "You do not have permission to view the Kitchen Lunch Rollup.");
            }
            activeSchoolId = visibleSchools.getFirst().id();
        }

        KitchenLunchRollup rollup;
        try {
            rollup = rollCallService.loadKitchenLunchRollup(ds, actor, activeSchoolId, serviceDate);
        } catch (ElementaryRollCallAccessDeniedException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            if (ex.getMessage() != null && ex.getMessage().toLowerCase(Locale.ROOT).contains("not found")) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
            }
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }

        DeskAccess deskAccess = cafeteriaAccess != null ? cafeteriaAccess.deskAccessFor(ds, actor) : null;
        String schoolName = rollup.schoolName() != null && !rollup.schoolName().isBlank()
                ? rollup.schoolName()
                : schoolNameFor(visibleSchools, activeSchoolId, tenant.displayName());

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("schoolName", schoolName);
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/cafeteria/kitchen-rollup?schoolId=" + activeSchoolId + "&date=" + serviceDate);
        model.put("deskAccess", deskAccess);
        model.put("visibleSchools", visibleSchools);
        model.put("activeSchoolId", activeSchoolId);
        model.put("serviceDate", serviceDate);
        model.put("rollup", rollup);
        model.put("notice", clean(noticeParam));
        model.put("error", clean(errorParam));
        return new ModelAndView("cafeteria/kitchen_rollup", model);
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private List<SchoolOption> loadPermittedSchools(DataSource ds, long actor) {
        if (actor <= 0) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Long> scopedIds = jdbc.sql("""
                        SELECT DISTINCT ura.school_id
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.roles r ON r.id = ura.role_id
                        JOIN dbo.users u ON u.id = ura.user_id
                        JOIN dbo.role_permissions rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND r.reach COLLATE DATABASE_DEFAULT IN (N'open_enrollments', N'all_enrollments')
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (
                              N'cafeteria.menus_manage',
                              N'cafeteria.desk',
                              N'cafeteria.pos_operate',
                              N'home.briefing_view',
                              N'attendance.elementary_rollcall',
                              N'attendance.desk_school_wide',
                              N'attendance.record_marks')
                        """)
                .param(actor)
                .query((rs, n) -> {
                    long id = rs.getLong("school_id");
                    return rs.wasNull() ? null : id;
                })
                .list();

        if (scopedIds.isEmpty()) {
            return List.of();
        }

        boolean districtWide = false;
        Set<Long> allowedIds = new LinkedHashSet<>();
        for (Long id : scopedIds) {
            if (id == null) {
                districtWide = true;
                break;
            }
            allowedIds.add(id);
        }

        List<SchoolOption> allSchools = schoolDirectory != null
                ? schoolDirectory.active(ds)
                : jdbc.sql("SELECT id, name FROM dbo.schools WHERE active = 1 ORDER BY name ASC, id ASC")
                        .query((rs, n) -> new SchoolOption(rs.getLong("id"), rs.getString("name")))
                        .list();

        if (districtWide) {
            return allSchools;
        }
        return allSchools.stream().filter(s -> allowedIds.contains(s.id())).toList();
    }

    private static String schoolNameFor(List<SchoolOption> visible, long schoolId, String fallback) {
        return visible.stream()
                .filter(s -> s.id() == schoolId)
                .map(SchoolOption::name)
                .findFirst()
                .orElse(fallback);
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

    private static LocalDate parseDateOrDefault(String raw, LocalDate fallback) {
        String c = clean(raw);
        if (c == null) {
            return fallback;
        }
        try {
            return LocalDate.parse(c);
        } catch (DateTimeParseException ex) {
            return fallback;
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
