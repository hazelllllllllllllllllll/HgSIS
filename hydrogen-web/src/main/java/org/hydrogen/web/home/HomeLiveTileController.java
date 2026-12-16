package org.hydrogen.web.home;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.home.HomeLiveTileService;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Authenticated, CSRF-protected mutation endpoints for customizing the signed-in user's Home Live Tiles
 * ({@code dbo.user_home_tiles}, V048).
 *
 * <p>Every endpoint sets {@code Cache-Control: private, no-store} and {@code Vary: Cookie}, records a FERPA access-log
 * entry, validates ownership and permissions via {@link HomeLiveTileService}, and responds with {@code 303 See Other}
 * back to {@code /home} (or a validated same-origin {@code returnTo} path).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "home_live_tiles")
public class HomeLiveTileController {

    private static final int MAX_RETURN_TO_LENGTH = 1000;

    private final TenantPoolManager pools;
    private final HomeReachService reaches;
    private final HomeLiveTileService liveTiles;

    public HomeLiveTileController(
            TenantPoolManager pools,
            HomeReachService reaches,
            HomeLiveTileService liveTiles) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.reaches = Objects.requireNonNull(reaches, "reaches");
        this.liveTiles = Objects.requireNonNull(liveTiles, "liveTiles");
    }

    @PostMapping("/home/tiles/add")
    @AuditsStudentAccess(action = "added_home_tile")
    public ModelAndView addTile(
            @RequestParam(name = "tileKind", defaultValue = "") String tileKind,
            @RequestParam(name = "tileKey", defaultValue = "default") String tileKey,
            @RequestParam(name = "sizeSpan", defaultValue = "1") int sizeSpan,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        HomeReach reach = reaches.reachOf(ds, actor);
        try {
            liveTiles.addTile(ds, reach, tileKind, tileKey, sizeSpan);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage());
        }
        return seeOther(resolveReturnTo(returnTo, "/home?notice=tile_added"));
    }

    @PostMapping("/home/tiles/{id}/remove")
    @AuditsStudentAccess(action = "removed_home_tile")
    public ModelAndView removeTile(
            @PathVariable("id") long id,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        HomeReach reach = reaches.reachOf(ds, actor);
        boolean removed = liveTiles.removeTile(ds, reach, id);
        if (!removed) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Live tile not found.");
        }
        return seeOther(resolveReturnTo(returnTo, "/home?notice=tile_removed"));
    }

    @PostMapping("/home/tiles/{id}/move")
    @AuditsStudentAccess(action = "moved_home_tile")
    public ModelAndView moveTile(
            @PathVariable("id") long id,
            @RequestParam(name = "direction", defaultValue = "") String direction,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        HomeReach reach = reaches.reachOf(ds, actor);
        liveTiles.moveTile(ds, reach, id, direction);
        return seeOther(resolveReturnTo(returnTo, "/home?notice=tile_moved"));
    }

    @PostMapping("/home/tiles/{id}/resize")
    @AuditsStudentAccess(action = "resized_home_tile")
    public ModelAndView resizeTile(
            @PathVariable("id") long id,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        HomeReach reach = reaches.reachOf(ds, actor);
        boolean updated = liveTiles.toggleSize(ds, reach, id);
        if (!updated) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Live tile not found.");
        }
        return seeOther(resolveReturnTo(returnTo, "/home?notice=tile_resized"));
    }

    @PostMapping("/home/tiles/pin-report/{reportId}")
    @AuditsStudentAccess(action = "pinned_report_tile")
    public ModelAndView pinReport(
            @PathVariable("reportId") long reportId,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        HomeReach reach = reaches.reachOf(ds, actor);
        try {
            liveTiles.pinSavedReport(ds, reach, reportId);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage());
        }
        return seeOther(resolveReturnTo(returnTo, "/home?notice=report_pinned"));
    }

    // ---- helpers ------------------------------------------------------------------------------------------

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static long actor(HttpServletRequest request) {
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private static String resolveReturnTo(String returnTo, String fallback) {
        if (returnTo == null || returnTo.isBlank()) {
            return fallback;
        }
        String trimmed = returnTo.trim();
        if (trimmed.length() > MAX_RETURN_TO_LENGTH
                || !trimmed.startsWith("/")
                || trimmed.startsWith("//")
                || trimmed.startsWith("/\\")) {
            return fallback;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '\\' || Character.isWhitespace(c)) {
                return fallback;
            }
        }
        try {
            URI parsed = URI.create(trimmed);
            if (parsed.getScheme() != null || parsed.getHost() != null || parsed.getAuthority() != null) {
                return fallback;
            }
            return parsed.toString();
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    private static ModelAndView seeOther(String path) {
        RedirectView view = new RedirectView(path, true, false, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(view);
    }
}
