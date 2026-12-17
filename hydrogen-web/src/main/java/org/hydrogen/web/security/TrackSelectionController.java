package org.hydrogen.web.security;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.federation.LmsFederationService;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.RootController;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Post-sign-in "Select track to sign in" screen ({@code GET /choose-track} and {@code POST /choose-track})
 * shown when Unified Suite LMS federation is enabled for the district and the user has not saved a default
 * track on this device.
 *
 * <p>Users can pick either:
 * <ul>
 *   <li><b>Learning &amp; Coursework (LMS):</b> launches {@code /federation/lms-launch?next=/lms/}</li>
 *   <li><b>School Administration / Portal (SIS):</b> navigates to {@code /home} (or {@code /portal} for
 *       portal-only students and guardians)</li>
 * </ul>
 * with an optional 30-day {@code hydrogen_default_track} device cookie that can be reset anytime via
 * {@code GET /choose-track?reset=1}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("Post-sign-in track selection between Hydrogen LMS and Hydrogen SIS")
public class TrackSelectionController {

    public static final String CHOOSE_TRACK_PATH = "/choose-track";
    public static final String TRACK_COOKIE_NAME = "hydrogen_default_track";
    public static final String TRACK_LMS = "lms";
    public static final String TRACK_SIS = "sis";

    private static final Duration REMEMBER_MAX_AGE = Duration.ofDays(30);

    private final TenantPoolManager pools;
    private final LmsFederationService federationService;
    private final HomeReachService homeReaches;
    private final PortalAccessService portalAccess;

    @Autowired
    public TrackSelectionController(
            TenantPoolManager pools,
            LmsFederationService federationService,
            ObjectProvider<HomeReachService> homeReachesProvider,
            ObjectProvider<PortalAccessService> portalAccessProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.federationService = Objects.requireNonNull(federationService, "federationService");
        this.homeReaches = homeReachesProvider == null ? null : homeReachesProvider.getIfAvailable();
        this.portalAccess = portalAccessProvider == null ? null : portalAccessProvider.getIfAvailable();
    }

    /**
     * Resolves the post-sign-in landing path for a web-role node:
     * <ul>
     *   <li>When {@code stay=sis} is requested, returns {@code /home}.</li>
     *   <li>When LMS federation is disabled or unconfigured, returns {@code null} so callers keep their
     *       standard SIS landing ({@code /home} or {@code /portal}).</li>
     *   <li>When LMS federation is active and the device has a remembered {@code hydrogen_default_track}
     *       cookie, jumps straight to {@code /federation/lms-launch?next=/lms/} or {@code /home}.</li>
     *   <li>Otherwise returns {@code /choose-track} so the user picks their track.</li>
     * </ul>
     */
    public static String resolveUnifiedLanding(
            HttpServletRequest request,
            DataSource ds,
            LmsFederationService federationService,
            String stayParam) {
        if ("sis".equalsIgnoreCase(stayParam)) {
            return null;
        }
        if (federationService == null || ds == null || !federationService.isFederationActive(ds)) {
            return null;
        }
        String remembered = resolveRememberedTrack(request);
        if (TRACK_LMS.equals(remembered)) {
            return RootController.LMS_PORTAL_LAUNCH_PATH;
        }
        if (TRACK_SIS.equals(remembered)) {
            return "/home";
        }
        return CHOOSE_TRACK_PATH;
    }

    /** Reads the {@code hydrogen_default_track} cookie if present and valid ({@code lms} or {@code sis}). */
    public static String resolveRememberedTrack(HttpServletRequest request) {
        if (request == null || request.getCookies() == null) {
            return null;
        }
        for (Cookie cookie : request.getCookies()) {
            if (cookie != null && TRACK_COOKIE_NAME.equals(cookie.getName())) {
                String value = cookie.getValue();
                if (TRACK_LMS.equalsIgnoreCase(value)) {
                    return TRACK_LMS;
                }
                if (TRACK_SIS.equalsIgnoreCase(value)) {
                    return TRACK_SIS;
                }
            }
        }
        return null;
    }

    @GetMapping(CHOOSE_TRACK_PATH)
    public String chooseTrack(
            @RequestParam(name = "reset", defaultValue = "false") boolean reset,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        Long userId = resolveActorUserId(request);
        if (userId == null) {
            return "redirect:/sign-in";
        }
        Optional<TenantDescriptor> tenantOpt = TenantContext.current();
        if (tenantOpt.isEmpty()) {
            return "redirect:/home";
        }
        TenantDescriptor tenant = tenantOpt.get();
        DataSource ds = pools.primaryFor(tenant);
        if (!federationService.isFederationActive(ds)) {
            return "redirect:/home";
        }

        String remembered = resolveRememberedTrack(request);
        if (reset) {
            writeTrackCookie(request, response, "", Duration.ZERO);
            remembered = null;
        }

        boolean portalOnly = isPortalOnlyUser(ds, userId);
        AuthUser currentUser = TemplateSecurity.currentUser();
        String displayName = currentUser != null && currentUser.displayName() != null && !currentUser.displayName().isBlank()
                ? currentUser.displayName()
                : "Signed-in User";
        String email = currentUser != null && currentUser.email() != null ? currentUser.email() : "";
        String roleLabel = portalOnly ? "Student & Family Account" : "Staff Account";

        String lmsTitle = portalOnly ? "Learning & Coursework" : "Learning Workspace (LMS)";
        String lmsDesc = portalOnly
                ? "Courses, lessons, quizzes, daily route, adaptive warm-ups, and messages with your mentor."
                : "Courses, live classroom grid, focus triage, grading studio, authoring, and Student Action Center.";
        String sisTitle = portalOnly ? "Student & Family Portal" : "School Administration (SIS)";
        String sisDesc = portalOnly
                ? "Attendance history, report cards, schedules, transcripts, bus & cafeteria details, and school forms."
                : "Attendance desk, gradebook, student records, scheduling, special education, reports, and district tools.";

        model.addAttribute("page", new TrackSelectionPage(
                tenant.displayName(),
                displayName,
                email,
                roleLabel,
                portalOnly,
                lmsTitle,
                lmsDesc,
                sisTitle,
                sisDesc,
                remembered,
                TemplateSecurity.csrf(),
                TemplateSecurity.cspNonce()));
        return "auth/choose_track";
    }

    @PostMapping(CHOOSE_TRACK_PATH)
    public View selectTrack(
            @RequestParam(name = "track", defaultValue = "") String track,
            @RequestParam(name = "remember", defaultValue = "false") boolean remember,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        Long userId = resolveActorUserId(request);
        if (userId == null) {
            return seeOther("/sign-in");
        }
        Optional<TenantDescriptor> tenantOpt = TenantContext.current();
        if (tenantOpt.isEmpty()) {
            return seeOther("/home");
        }
        DataSource ds = pools.primaryFor(tenantOpt.get());

        String normalized = track == null ? "" : track.trim().toLowerCase(java.util.Locale.ROOT);
        if (TRACK_LMS.equals(normalized)) {
            if (!federationService.isFederationActive(ds)) {
                return seeOther("/home");
            }
            if (remember) {
                writeTrackCookie(request, response, TRACK_LMS, REMEMBER_MAX_AGE);
            } else {
                writeTrackCookie(request, response, "", Duration.ZERO);
            }
            return seeOther(RootController.LMS_PORTAL_LAUNCH_PATH);
        }
        if (TRACK_SIS.equals(normalized)) {
            if (remember) {
                writeTrackCookie(request, response, TRACK_SIS, REMEMBER_MAX_AGE);
            } else {
                writeTrackCookie(request, response, "", Duration.ZERO);
            }
            return seeOther(isPortalOnlyUser(ds, userId) ? "/portal" : "/home");
        }
        return seeOther(CHOOSE_TRACK_PATH);
    }

    private boolean isPortalOnlyUser(DataSource ds, long userId) {
        if (portalAccess == null || homeReaches == null) {
            return false;
        }
        HomeReach reach = homeReaches.reachOf(ds, userId);
        return !reach.hasOffice()
                && !reach.hasTeaching()
                && reach.studentFilter().isNone()
                && !reach.hasPermission("students.menu")
                && portalAccess.resolvePortalHome(ds, userId).hasAccess();
    }

    private static Long resolveActorUserId(HttpServletRequest request) {
        AuthUser currentUser = TemplateSecurity.currentUser();
        if (currentUser != null && currentUser.userId() > 0) {
            return currentUser.userId();
        }
        if (request != null && request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id
                && id.longValue() > 0) {
            return id.longValue();
        }
        return null;
    }

    private static void writeTrackCookie(
            HttpServletRequest request, HttpServletResponse response, String value, Duration maxAge) {
        boolean secure = request != null && (request.isSecure()
                || "https".equalsIgnoreCase(request.getHeader("X-Forwarded-Proto")));
        ResponseCookie cookie = ResponseCookie.from(TRACK_COOKIE_NAME, value)
                .path("/")
                .httpOnly(true)
                .sameSite("Lax")
                .secure(secure)
                .maxAge(maxAge)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static View seeOther(String target) {
        RedirectView view = new RedirectView(target, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }
}
