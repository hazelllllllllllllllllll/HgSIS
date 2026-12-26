package org.hydrogen.web.security;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.federation.LmsFederationModels.SchoolLmsTrackView;
import org.hydrogen.domain.federation.LmsFederationService;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.shell.UiShellContext;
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
 * Post-sign-in School Track Picker ({@code GET /choose-track} and {@code POST /choose-track})
 * shown when Unified Suite LMS federation is enabled for the district and the user has not saved a
 * default school track on this device.
 *
 * <p>Users pick one of their accessible school tracks ({@code school:<id>}) — or {@code all} for
 * district-wide role holders in multi-school districts — with an optional 30-day
 * {@code hydrogen_default_track} device cookie that can be reset anytime via
 * {@code GET /choose-track?reset=1}. Choosing a school track binds
 * {@link UiShellContext#ACTIVE_SCHOOL_SESSION_ATTR} and lands on {@code /home} (or {@code /portal} for
 * portal-only students and guardians), where Unified SIS + LMS Home renders automatically when the
 * selected school has {@code lms_enabled = 1}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("Post-sign-in school track selection for Unified Suite Mode")
public class TrackSelectionController {

    public static final String CHOOSE_TRACK_PATH = "/choose-track";
    public static final String TRACK_COOKIE_NAME = "hydrogen_default_track";
    public static final String TRACK_ALL = "all";
    public static final String TRACK_SCHOOL_PREFIX = "school:";

    private static final Duration REMEMBER_MAX_AGE = Duration.ofDays(30);

    private static final String SUMMARY_UNIFIED_STAFF =
            "Unified Home with SIS operations, Attendance, Gradebook, Courses, Live Classroom, Grading Studio & Student Action Center.";
    private static final String SUMMARY_UNIFIED_PORTAL =
            "Unified Learning & Family Portal with Courses, Lessons, Attendance, Grades & Messages.";
    private static final String SUMMARY_SIS_STAFF =
            "SIS Home with Attendance Desk, Gradebook, Student Records, Scheduling & School Operations.";
    private static final String SUMMARY_SIS_PORTAL =
            "Student & Family Portal with Attendance, Report Cards, Schedule & School Forms.";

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

    /** Formats a school ID as the canonical school track value ({@code "school:<id>"}). */
    public static String schoolTrackValue(long schoolId) {
        return TRACK_SCHOOL_PREFIX + schoolId;
    }

    /**
     * Resolves the post-sign-in landing path for a web-role node:
     * <ul>
     *   <li>When {@code stay=sis} is requested, returns {@code null} (stay on {@code /home}).</li>
     *   <li>When LMS federation is disabled or unconfigured, returns {@code null} so callers keep their
     *       standard SIS landing ({@code /home} or {@code /portal}).</li>
     *   <li>When LMS federation is active and the device has a remembered {@code hydrogen_default_track}
     *       cookie ({@code all} or {@code school:<id>}), synchronizes
     *       {@link UiShellContext#ACTIVE_SCHOOL_SESSION_ATTR} and jumps straight to {@code /home}.</li>
     *   <li>Otherwise returns {@code /choose-track} so the user picks their school track.</li>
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
        if (TRACK_ALL.equals(remembered)) {
            if (request != null) {
                HttpSession session = request.getSession(false);
                if (session != null) {
                    session.removeAttribute(UiShellContext.ACTIVE_SCHOOL_SESSION_ATTR);
                }
            }
            return "/home";
        }
        Long schoolId = parseSchoolTrackId(remembered, false);
        if (schoolId != null) {
            if (request != null) {
                request.getSession(true).setAttribute(UiShellContext.ACTIVE_SCHOOL_SESSION_ATTR, schoolId);
            }
            return "/home";
        }
        return CHOOSE_TRACK_PATH;
    }

    /**
     * Reads the {@code hydrogen_default_track} cookie if present and valid ({@code all} or
     * {@code school:<positiveId>}).
     */
    public static String resolveRememberedTrack(HttpServletRequest request) {
        if (request == null || request.getCookies() == null) {
            return null;
        }
        for (Cookie cookie : request.getCookies()) {
            if (cookie != null && TRACK_COOKIE_NAME.equals(cookie.getName())) {
                String value = cookie.getValue();
                if (value == null || value.isBlank()) {
                    continue;
                }
                String trimmed = value.trim();
                if (TRACK_ALL.equalsIgnoreCase(trimmed)) {
                    return TRACK_ALL;
                }
                Long schoolId = parseSchoolTrackId(trimmed, false);
                if (schoolId != null) {
                    return schoolTrackValue(schoolId);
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
        boolean federationActive = federationService.isFederationActive(ds);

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

        List<SchoolLmsTrackView> accessibleTracks = federationService.listAccessibleSchoolTracks(ds, userId);
        boolean showAllSchoolsOption = federationService.hasDistrictWideScope(ds, userId);

        List<TrackSelectionPage.SchoolTrackOption> options = new ArrayList<>(accessibleTracks.size());
        boolean anySchoolHasLms = false;
        for (SchoolLmsTrackView track : accessibleTracks) {
            boolean effectiveLms = federationActive && track.lmsEnabled();
            if (effectiveLms) {
                anySchoolHasLms = true;
            }
            String summaryLine = effectiveLms
                    ? (portalOnly ? SUMMARY_UNIFIED_PORTAL : SUMMARY_UNIFIED_STAFF)
                    : (portalOnly ? SUMMARY_SIS_PORTAL : SUMMARY_SIS_STAFF);
            var branding = UiShellContext.schoolBranding(track.schoolId());
            String mascot = branding == null ? null : branding.mascotName();
            options.add(new TrackSelectionPage.SchoolTrackOption(
                    track.schoolId(),
                    track.schoolName(),
                    track.schoolCode(),
                    track.trackLabel(),
                    effectiveLms,
                    summaryLine,
                    UiShellContext.schoolAccentBodyClass(track.schoolId()),
                    UiShellContext.schoolLogoUrl(track.schoolId()),
                    mascot,
                    TrackSelectionPage.monogramOf(track.schoolName())));
        }

        model.addAttribute("page", new TrackSelectionPage(
                tenant.displayName(),
                displayName,
                email,
                roleLabel,
                portalOnly,
                federationActive,
                showAllSchoolsOption,
                anySchoolHasLms,
                options,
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

        String normalized = track == null ? "" : track.trim().toLowerCase(Locale.ROOT);
        if (TRACK_ALL.equals(normalized)) {
            if (!federationService.hasDistrictWideScope(ds, userId)) {
                return seeOther(CHOOSE_TRACK_PATH);
            }
            HttpSession session = request.getSession(false);
            if (session != null) {
                session.removeAttribute(UiShellContext.ACTIVE_SCHOOL_SESSION_ATTR);
            }
            if (remember) {
                writeTrackCookie(request, response, TRACK_ALL, REMEMBER_MAX_AGE);
            } else {
                writeTrackCookie(request, response, "", Duration.ZERO);
            }
            return seeOther(isPortalOnlyUser(ds, userId) ? "/portal" : "/home");
        }

        Long schoolId = parseSchoolTrackId(normalized, true);
        if (schoolId != null) {
            List<SchoolLmsTrackView> accessible = federationService.listAccessibleSchoolTracks(ds, userId);
            boolean allowed = accessible.stream().anyMatch(s -> s.schoolId() == schoolId.longValue());
            if (!allowed) {
                return seeOther(CHOOSE_TRACK_PATH);
            }
            request.getSession(true).setAttribute(UiShellContext.ACTIVE_SCHOOL_SESSION_ATTR, schoolId);
            if (remember) {
                writeTrackCookie(request, response, schoolTrackValue(schoolId), REMEMBER_MAX_AGE);
            } else {
                writeTrackCookie(request, response, "", Duration.ZERO);
            }
            return seeOther(isPortalOnlyUser(ds, userId) ? "/portal" : "/home");
        }

        return seeOther(CHOOSE_TRACK_PATH);
    }

    private static Long parseSchoolTrackId(String raw, boolean allowBareNumeric) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        String digits;
        if (lower.startsWith(TRACK_SCHOOL_PREFIX)) {
            digits = trimmed.substring(TRACK_SCHOOL_PREFIX.length()).trim();
        } else if (allowBareNumeric) {
            digits = trimmed;
        } else {
            return null;
        }
        if (digits.isEmpty()) {
            return null;
        }
        try {
            long id = Long.parseLong(digits);
            return id > 0 ? id : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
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
