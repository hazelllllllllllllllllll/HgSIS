package org.hydrogen.web.students;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.enrollment.QuickJumpResult;
import org.hydrogen.domain.enrollment.QuickJumpService;
import org.hydrogen.domain.enrollment.ScreenMatch;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.shell.ShellNavigation;
import org.hydrogen.web.ui.shell.UiShellContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

/**
 * {@code GET /quick-jump?q=...}: what the Quick Jump box submits. It sends the browser straight to the one
 * permitted screen or student that matches, or else to the student list with the same search so the user can choose.
 * The destination is always built here from ids and fixed local paths, never copied from the request, so it
 * cannot be made to send anyone off the site. Every request is audited because it searches students.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class QuickJumpController {

    private static final int MAX_QUERY = 200;

    private final StudentWeb web;
    private final QuickJumpService quickJump;
    private final ShellNavigation shellNavigation;

    @Autowired
    public QuickJumpController(
            StudentWeb web,
            QuickJumpService quickJump,
            ObjectProvider<ShellNavigation> shellNavigationProvider) {
        this.web = web;
        this.quickJump = quickJump;
        this.shellNavigation = shellNavigationProvider != null ? shellNavigationProvider.getIfAvailable() : null;
    }

    public QuickJumpController(StudentWeb web, QuickJumpService quickJump) {
        this(web, quickJump, null);
    }

    @GetMapping("/quick-jump")
    @AuditsStudentAccess(action = "quick_jump")
    public ModelAndView jump(
            @RequestParam(name = "q", defaultValue = "") String q,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        String typed = q.length() > MAX_QUERY ? q.substring(0, MAX_QUERY) : q;
        QuickJumpResult result;
        if (shellNavigation != null) {
            ShellNavigation.NavigationView nav = UiShellContext.isMtssStandalone()
                    ? shellNavigation.forUserMtssStandalone(web.ds(), actor)
                    : shellNavigation.forUser(web.ds(), actor);
            result = quickJump.jump(web.ds(), typed, web.viewFilter(actor), permittedScreensFrom(nav));
        } else {
            result = quickJump.jump(web.ds(), typed, web.viewFilter(actor));
        }
        return web.redirect(result.destination());
    }

    /**
     * Collects every screen the signed-in user is permitted to open from their {@link ShellNavigation.NavigationView}
     * (all modules plus features, reports, kiosks, codes, settings, utilities, and workspaces).
     */
    public static List<ScreenMatch> permittedScreensFrom(ShellNavigation.NavigationView nav) {
        if (nav == null) {
            return List.of();
        }
        Map<String, ScreenMatch> byTitle = new LinkedHashMap<>();
        // 1. Primary module entries first so canonical module labels win.
        for (ShellNavigation.NavModule mod : nav.allModules()) {
            addScreen(byTitle, mod.label(), mod.href());
        }
        // 2. Every sub-link across features, reports, kiosks, codes, settings, and utilities.
        for (ShellNavigation.NavModule mod : nav.allModules()) {
            addLinks(byTitle, mod.features());
            addLinks(byTitle, mod.reports());
            addLinks(byTitle, mod.kiosks());
            addLinks(byTitle, mod.codes());
            addLinks(byTitle, mod.settings());
            addLinks(byTitle, mod.utilities());
        }
        // 3. Dedicated top-level report / AI / workspace destinations when permitted.
        if (nav.canViewReports()) {
            addScreen(byTitle, "Reports", "/reports");
        }
        if (nav.canCreateAiReport()) {
            addScreen(byTitle, "Ask AI", "/ai");
        }
        for (ShellNavigation.WorkspaceItem ws : nav.workspaces()) {
            addScreen(byTitle, ws.label(), ws.href());
        }
        return List.copyOf(byTitle.values());
    }

    private static void addLinks(Map<String, ScreenMatch> out, List<ShellNavigation.NavLink> links) {
        if (links == null) {
            return;
        }
        for (ShellNavigation.NavLink link : links) {
            if (link != null) {
                addScreen(out, link.label(), link.href());
            }
        }
    }

    private static void addScreen(Map<String, ScreenMatch> out, String label, String href) {
        if (label == null || label.isBlank() || href == null || !href.startsWith("/") || href.startsWith("//")) {
            return;
        }
        String cleanLabel = label.trim();
        String key = cleanLabel.toLowerCase(Locale.ROOT);
        out.putIfAbsent(key, new ScreenMatch(cleanLabel, href.trim()));
    }
}
