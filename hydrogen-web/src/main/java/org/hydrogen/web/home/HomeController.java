package org.hydrogen.web.home;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.federation.LmsFederationModels.LmsHomeSummary;
import org.hydrogen.domain.federation.LmsFederationService;
import org.hydrogen.domain.home.HomeLiveTileModels.LiveTileBoard;
import org.hydrogen.domain.home.HomeLiveTileService;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.home.ModularHomeService;
import org.hydrogen.domain.home.ModularHomeService.ModularHomeView;
import org.hydrogen.domain.home.StaffTodayService;
import org.hydrogen.domain.home.TeacherNowService;
import org.hydrogen.domain.home.TodoEngine;
import org.hydrogen.domain.home.TodoResult;
import org.hydrogen.domain.mtss.MtssHomeService;
import org.hydrogen.domain.mtss.MtssHomeService.MtssHomeView;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.UiShellContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Smart Home: today's classes for a teacher, the day's pulse for the Attendance Desk and administrators, and the To-Do
 * list for everyone, each limited to what the signed-in person's roles reach.
 *
 * <p>Every route is audited (the FERPA access log has a row for each request, refused ones included), carries
 * {@code Cache-Control: private, no-store} and {@code Vary: Cookie}, and needs a signed-in user (401 without one).
 * The two POSTs change data, so they are also behind CSRF protection. Home shows counts and class names, never a
 * student's name, because it can be on a classroom screen.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "home")
public class HomeController {

    private final TenantPoolManager pools;
    private final HomeReachService reaches;
    private final TeacherNowService teacherNow;
    private final StaffTodayService staffToday;
    private final TodoEngine todos;
    private final PortalAccessService portalAccess;
    private final HomeLiveTileService liveTiles;
    private final LmsFederationService federationService;
    private final MtssHomeService mtssHomeService;
    private final ModularHomeService modularHomeService;

    public HomeController(TenantPoolManager pools, HomeReachService reaches, TeacherNowService teacherNow,
            StaffTodayService staffToday, TodoEngine todos) {
        this(pools, reaches, teacherNow, staffToday, todos, null, null, null, null, null);
    }

    public HomeController(TenantPoolManager pools, HomeReachService reaches, TeacherNowService teacherNow,
            StaffTodayService staffToday, TodoEngine todos,
            ObjectProvider<PortalAccessService> portalAccessProvider) {
        this(pools, reaches, teacherNow, staffToday, todos, portalAccessProvider, null, null, null, null);
    }

    public HomeController(TenantPoolManager pools, HomeReachService reaches, TeacherNowService teacherNow,
            StaffTodayService staffToday, TodoEngine todos,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            ObjectProvider<HomeLiveTileService> liveTilesProvider) {
        this(pools, reaches, teacherNow, staffToday, todos, portalAccessProvider, liveTilesProvider, null, null, null);
    }

    public HomeController(TenantPoolManager pools, HomeReachService reaches, TeacherNowService teacherNow,
            StaffTodayService staffToday, TodoEngine todos,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            ObjectProvider<HomeLiveTileService> liveTilesProvider,
            ObjectProvider<LmsFederationService> federationServiceProvider) {
        this(pools, reaches, teacherNow, staffToday, todos, portalAccessProvider, liveTilesProvider,
                federationServiceProvider, null, null);
    }

    public HomeController(TenantPoolManager pools, HomeReachService reaches, TeacherNowService teacherNow,
            StaffTodayService staffToday, TodoEngine todos,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            ObjectProvider<HomeLiveTileService> liveTilesProvider,
            ObjectProvider<LmsFederationService> federationServiceProvider,
            ObjectProvider<MtssHomeService> mtssHomeServiceProvider) {
        this(pools, reaches, teacherNow, staffToday, todos, portalAccessProvider, liveTilesProvider,
                federationServiceProvider, mtssHomeServiceProvider, null);
    }

    @Autowired
    public HomeController(TenantPoolManager pools, HomeReachService reaches, TeacherNowService teacherNow,
            StaffTodayService staffToday, TodoEngine todos,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            ObjectProvider<HomeLiveTileService> liveTilesProvider,
            ObjectProvider<LmsFederationService> federationServiceProvider,
            ObjectProvider<MtssHomeService> mtssHomeServiceProvider,
            ObjectProvider<ModularHomeService> modularHomeServiceProvider) {
        this.pools = pools;
        this.reaches = reaches;
        this.teacherNow = teacherNow;
        this.staffToday = staffToday;
        this.todos = todos;
        this.portalAccess = portalAccessProvider != null ? portalAccessProvider.getIfAvailable() : null;
        this.liveTiles = liveTilesProvider != null ? liveTilesProvider.getIfAvailable() : null;
        this.federationService = federationServiceProvider != null ? federationServiceProvider.getIfAvailable() : null;
        this.mtssHomeService = mtssHomeServiceProvider != null ? mtssHomeServiceProvider.getIfAvailable() : null;
        this.modularHomeService =
                modularHomeServiceProvider != null ? modularHomeServiceProvider.getIfAvailable() : null;
    }

    @GetMapping("/home")
    @AuditsStudentAccess(action = "viewed_home")
    public ModelAndView home(
            @RequestParam(name = "showDismissed", defaultValue = "false") boolean showDismissed,
            @RequestParam(name = "notice", defaultValue = "") String notice,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        HomeReach reach = reaches.reachOf(ds, actor);
        if (portalAccess != null
                && !reach.hasOffice()
                && !reach.hasTeaching()
                && reach.studentFilter().isNone()
                && !reach.hasPermission("students.menu")
                && portalAccess.resolvePortalHome(ds, actor).hasAccess()) {
            return new ModelAndView("redirect:/portal");
        }
        Set<String> activeModules = UiShellContext.activeModules();
        List<UiShellContext.ScopeSchool> accessibleSchools = UiShellContext.accessibleSchools();
        Long activeSchoolId = resolveValidatedActiveSchoolId(request, accessibleSchools);
        String activeSchoolName = resolveActiveSchoolName(activeSchoolId, accessibleSchools);

        if (UiShellContext.isMtssStandalone()) {
            String hostSisLabel = UiShellContext.hostSisLabel();
            MtssHomeView mtssHome = mtssHomeService != null
                    ? mtssHomeService.loadHome(ds, actor, activeSchoolId, hostSisLabel)
                    : MtssHomeService.emptyView(hostSisLabel);
            var user = TemplateSecurity.currentUser();
            Map<String, Object> mtssModel = new LinkedHashMap<>();
            mtssModel.put("districtName", tenant.displayName());
            mtssModel.put("schoolName", activeSchoolName);
            mtssModel.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            mtssModel.put("greeting", user == null ? "Welcome" : "Welcome, " + user.displayName());
            mtssModel.put("notice", noticeText(notice));
            mtssModel.put("timeZone", todos.zone());
            mtssModel.put("mtssHome", mtssHome);
            mtssModel.put("canManageSync",
                    reach.hasPermission("mtss.sync_manage") || reach.hasPermission("district.settings"));
            return new ModelAndView("home/mtss_home", mtssModel);
        }
        if (modularHomeService != null && !UiShellContext.isCoreSisActive()) {
            ModularHomeView modularHome = modularHomeService.loadHome(ds, reach, activeSchoolId, activeModules,
                    UiShellContext.activeBundleLabel(), UiShellContext.hostSisLabel());
            var user = TemplateSecurity.currentUser();
            Map<String, Object> modularModel = new LinkedHashMap<>();
            modularModel.put("districtName", tenant.displayName());
            modularModel.put("schoolName", activeSchoolName);
            modularModel.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            modularModel.put("greeting", user == null ? "Welcome" : "Welcome, " + user.displayName());
            modularModel.put("notice", noticeText(notice));
            modularModel.put("timeZone", todos.zone());
            modularModel.put("modularHome", modularHome);
            modularModel.put("canManageSettings", reach.hasPermission("district.settings"));
            return new ModelAndView("home/modular_home", modularModel);
        }
        TodoResult result = todos.compute(ds, tenant, reach, showDismissed);
        var user = TemplateSecurity.currentUser();
        HomePage page = new HomePage(tenant.displayName(), PrivacyBlurFilter.isBlurred(request),
                user == null ? "Welcome" : "Welcome, " + user.displayName(),
                teacherNow.forReach(ds, reach),
                staffToday.forReach(ds, reach),
                result, showDismissed, noticeText(notice), todos.zone(), reach.hasPermission("students.menu"));
        LiveTileBoard tileBoard = liveTiles != null ? liveTiles.loadBoard(ds, reach) : null;
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("page", page);
        if (tileBoard != null) {
            model.put("liveTiles", tileBoard);
        }

        boolean lmsTrackActive = federationService != null
                && UiShellContext.isModuleActive(org.hydrogen.domain.district.ModuleCatalog.INTEGRATIONS)
                && federationService.isLmsEnabledForScope(ds, activeSchoolId);
        model.put("lmsTrackActive", lmsTrackActive);
        model.put("activeSchoolName", activeSchoolName);
        if (lmsTrackActive) {
            LmsHomeSummary lmsHome = federationService.fetchLmsHomeSummary(
                    ds, user != null ? user.email() : "", activeSchoolName);
            model.put("lmsHome", lmsHome);
        }
        return new ModelAndView("home/index", model);
    }

    /** Hides one of the signed-in person's To-Dos: for 24 hours with {@code snooze=true}, until restored otherwise. */
    @PostMapping("/home/todos/{key:[A-Za-z0-9][A-Za-z0-9._:-]{0,119}}/dismiss")
    @AuditsStudentAccess(action = "dismissed_todo")
    public ModelAndView dismiss(
            @PathVariable("key") String key,
            @RequestParam(name = "snooze", defaultValue = "false") boolean snooze,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        try {
            todos.dismiss(pools.primaryFor(tenant), tenant, actor, key, snooze);
        } catch (NoSuchElementException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND); // not an item this person has
        }
        return redirect(snooze ? "/home?notice=snoozed" : "/home?notice=dismissed");
    }

    /** Brings back a To-Do the signed-in person dismissed or snoozed. */
    @PostMapping("/home/todos/{key:[A-Za-z0-9][A-Za-z0-9._:-]{0,119}}/restore")
    @AuditsStudentAccess(action = "restored_todo")
    public ModelAndView restore(
            @PathVariable("key") String key, HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        todos.restoreTodo(pools.primaryFor(tenant), actor, key);
        return redirect("/home?showDismissed=true&notice=restored");
    }

    // ---- small steps --------------------------------------------------------------------------------------

    private static Long resolveValidatedActiveSchoolId(
            HttpServletRequest request, List<UiShellContext.ScopeSchool> accessibleSchools) {
        Long activeSchoolId = UiShellContext.activeSchoolId();
        if (activeSchoolId == null && accessibleSchools != null && accessibleSchools.size() == 1) {
            return accessibleSchools.getFirst().id();
        }
        if (activeSchoolId == null) {
            HttpSession session = request.getSession(false);
            if (session != null
                    && session.getAttribute(UiShellContext.ACTIVE_SCHOOL_SESSION_ATTR) instanceof Number n
                    && n.longValue() > 0) {
                long candidate = n.longValue();
                if (accessibleSchools != null && accessibleSchools.stream().anyMatch(s -> s.id() == candidate)) {
                    activeSchoolId = candidate;
                }
            }
        }
        return activeSchoolId;
    }

    private static Long resolveActiveSchoolId(HttpServletRequest request) {
        Long activeSchoolId = UiShellContext.activeSchoolId();
        if (activeSchoolId != null) {
            return activeSchoolId;
        }
        HttpSession session = request.getSession(false);
        if (session != null
                && session.getAttribute(UiShellContext.ACTIVE_SCHOOL_SESSION_ATTR) instanceof Number n
                && n.longValue() > 0) {
            return n.longValue();
        }
        return null;
    }

    private static String resolveActiveSchoolName(
            Long activeSchoolId, List<UiShellContext.ScopeSchool> accessibleSchools) {
        if (activeSchoolId != null && accessibleSchools != null) {
            for (UiShellContext.ScopeSchool school : accessibleSchools) {
                if (school.id() == activeSchoolId.longValue()
                        && school.name() != null
                        && !school.name().isBlank()) {
                    return school.name();
                }
            }
        }
        String label = UiShellContext.activeSchoolLabel();
        return (label != null && !label.isBlank()) ? label : "My schools";
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    /** The signed-in user's id; a request with none is refused with 401 before anything is read or written. */
    private static long actor(HttpServletRequest request) {
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    /** 303 See Other to a path on this site: after a change the browser asks for the page with GET. */
    private static ModelAndView redirect(String path) {
        RedirectView view = new RedirectView(URI.create(path).toString(), true, false, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(view);
    }

    private static String noticeText(String notice) {
        return switch (notice) {
            case "dismissed" -> "That To-Do is hidden until you restore it.";
            case "snoozed" -> "That To-Do is hidden for 24 hours.";
            case "restored" -> "That To-Do is back on your list.";
            case "tile_added" -> "Live tile added to Home.";
            case "tile_removed" -> "Live tile removed from Home.";
            case "tile_moved" -> "Live tile order updated.";
            case "tile_resized" -> "Live tile size updated.";
            case "report_pinned" -> "Report pinned to Home.";
            default -> "";
        };
    }
}
