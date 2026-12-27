package org.hydrogen.web.error;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.domain.district.DistrictSettingsModels;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.shell.UiShellContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Controller;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.View;
import tools.jackson.databind.json.JsonMapper;

/**
 * Orbit error page and JSON error controller replacing Spring Boot's default Whitelabel Error Page.
 *
 * <p>Renders standalone, flat Orbit HTML documents for browser requests and structured JSON payloads for API and
 * JSON clients without performing any database queries or requiring an authenticated session. Every error is logged
 * server-side with an opaque {@code ERR-XXXXXXXX} support reference ID; exception classes, SQL statements, messages,
 * and stack traces are never returned to clients.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint(reason = "Error page renderer; never exposes student records")
public class HydrogenErrorController implements ErrorController {

    private static final Logger log = LoggerFactory.getLogger(HydrogenErrorController.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat UPPER_HEX = HexFormat.of().withUpperCase();

    static final String ERROR_PATH = "/error";
    static final String ERROR_VIEW = "error/error";
    static final String DEFAULT_BRAND_NAME = "District Portal";
    static final String DEFAULT_SCHOOL_COLOR_CLASS = "school-color--blue";
    static final int MAX_DISPLAY_PATH_LENGTH = 120;

    private static final String SPRING_SECURITY_CONTEXT_ATTR = "SPRING_SECURITY_CONTEXT";
    private static final String SCHOOL_COLOR_PREFIX = "school-color--";
    private static final String CACHE_CONTROL_NO_STORE = "private, no-store";
    private static final String HEADER_CONTENT_TYPE_OPTIONS = "X-Content-Type-Options";
    private static final String NOSNIFF = "nosniff";

    /** One contextual action button shown inside the error card. */
    public record ErrorAction(String label, String href, String icon, boolean primary) {}

    /** View model passed to {@code error/error.jte}. Contains only safe, sanitized copy. */
    public record ErrorPage(
            int statusCode,
            String title,
            String headline,
            String detail,
            String icon,
            String tone,
            String districtName,
            boolean distinctDistrict,
            boolean signedIn,
            String requestedPath,
            String referenceId,
            String timestampUtc,
            List<ErrorAction> actions,
            String schoolColorClass) {

        public ErrorPage(
                int statusCode,
                String title,
                String headline,
                String detail,
                String icon,
                String tone,
                String districtName,
                boolean distinctDistrict,
                boolean signedIn,
                String requestedPath,
                String referenceId,
                String timestampUtc,
                List<ErrorAction> actions) {
            this(
                    statusCode,
                    title,
                    headline,
                    detail,
                    icon,
                    tone,
                    districtName,
                    distinctDistrict,
                    signedIn,
                    requestedPath,
                    referenceId,
                    timestampUtc,
                    actions,
                    DEFAULT_SCHOOL_COLOR_CLASS);
        }
    }

    private record StatusCopy(String title, String headline, String detail, String icon, String tone) {}

    @RequestMapping(value = ERROR_PATH, produces = MediaType.TEXT_HTML_VALUE)
    public ModelAndView errorHtml(HttpServletRequest request, HttpServletResponse response) {
        int statusCode = resolveStatusCode(request, response);
        String originalPath = extractOriginalPath(request);
        String sanitizedPath = sanitizePath(originalPath);
        String referenceId = generateReferenceId();
        StatusCopy copy = copyFor(statusCode);

        logError(statusCode, referenceId, sanitizedPath, extractThrowable(request));

        if (wantsJson(request, originalPath)) {
            Map<String, Object> payload = jsonPayload(statusCode, copy, referenceId);
            return new ModelAndView(new JsonErrorView(statusCode, payload));
        }

        boolean signedIn = isSignedIn(request);
        String districtName = resolveDistrictName();
        boolean distinctDistrict = !DEFAULT_BRAND_NAME.equals(districtName);
        String schoolColorClass = resolveSchoolColorClass(request);
        String displayPath = statusCode == HttpServletResponse.SC_NOT_FOUND
                && sanitizedPath != null
                && !sanitizedPath.isBlank()
                && !ERROR_PATH.equals(sanitizedPath)
                ? sanitizedPath
                : null;
        String timestampUtc = DateTimeFormatter.ISO_INSTANT.format(Instant.now().truncatedTo(ChronoUnit.SECONDS));

        ErrorPage page = new ErrorPage(
                statusCode,
                copy.title(),
                copy.headline(),
                copy.detail(),
                copy.icon(),
                copy.tone(),
                districtName,
                distinctDistrict,
                signedIn,
                displayPath,
                referenceId,
                timestampUtc,
                actionsFor(statusCode, signedIn),
                schoolColorClass);

        response.setStatus(statusCode);
        response.setHeader(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL_NO_STORE);
        response.setHeader(HttpHeaders.VARY, HttpHeaders.COOKIE);
        response.setHeader(HEADER_CONTENT_TYPE_OPTIONS, NOSNIFF);

        return new ModelAndView(ERROR_VIEW, Map.of("page", page), HttpStatusCode.valueOf(statusCode));
    }

    @RequestMapping(ERROR_PATH)
    public ResponseEntity<Map<String, Object>> errorJson(HttpServletRequest request) {
        int statusCode = resolveStatusCode(request, null);
        String sanitizedPath = sanitizePath(extractOriginalPath(request));
        String referenceId = generateReferenceId();
        StatusCopy copy = copyFor(statusCode);

        logError(statusCode, referenceId, sanitizedPath, extractThrowable(request));

        return ResponseEntity.status(HttpStatusCode.valueOf(statusCode))
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL_NO_STORE)
                .header(HEADER_CONTENT_TYPE_OPTIONS, NOSNIFF)
                .body(jsonPayload(statusCode, copy, referenceId));
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<String> mediaTypeNotAcceptable(HttpServletRequest request) {
        int statusCode = resolveStatusCode(request, null);
        return ResponseEntity.status(HttpStatusCode.valueOf(statusCode))
                .header(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL_NO_STORE)
                .header(HEADER_CONTENT_TYPE_OPTIONS, NOSNIFF)
                .build();
    }

    private static Map<String, Object> jsonPayload(int statusCode, StatusCopy copy, String referenceId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", statusCode);
        body.put("error", copy.title());
        body.put("message", copy.headline());
        body.put("referenceId", referenceId);
        return body;
    }

    private static void logError(int statusCode, String referenceId, String sanitizedPath, Throwable cause) {
        String pathForLog = sanitizedPath != null && !sanitizedPath.isBlank() ? sanitizedPath : ERROR_PATH;
        if (statusCode >= 500) {
            if (cause != null) {
                log.error("HTTP {} error [ref={}] path={}", statusCode, referenceId, pathForLog, cause);
            } else {
                log.error("HTTP {} error [ref={}] path={}", statusCode, referenceId, pathForLog);
            }
        } else {
            if (cause != null) {
                log.warn(
                        "HTTP {} error [ref={}] path={} exception={}",
                        statusCode,
                        referenceId,
                        pathForLog,
                        cause.getClass().getName(),
                        cause);
            } else {
                log.warn("HTTP {} error [ref={}] path={}", statusCode, referenceId, pathForLog);
            }
        }
    }

    static int resolveStatusCode(HttpServletRequest request, HttpServletResponse response) {
        Object attr = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        int code = -1;
        if (attr instanceof Number number) {
            code = number.intValue();
        } else if (attr instanceof String text) {
            try {
                code = Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                code = -1;
            }
        }
        if (code < 400 || code > 599) {
            int respStatus = response != null ? response.getStatus() : -1;
            if (respStatus >= 400 && respStatus <= 599) {
                code = respStatus;
            } else {
                code = HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
            }
        }
        return code;
    }

    static String extractOriginalPath(HttpServletRequest request) {
        Object attr = request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI);
        if (attr instanceof String uri && !uri.isBlank()) {
            return uri;
        }
        String fallback = request.getRequestURI();
        return fallback != null ? fallback : "";
    }

    static String sanitizePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return "";
        }
        String path = rawPath;
        int queryIdx = path.indexOf('?');
        if (queryIdx >= 0) {
            path = path.substring(0, queryIdx);
        }
        int fragmentIdx = path.indexOf('#');
        if (fragmentIdx >= 0) {
            path = path.substring(0, fragmentIdx);
        }
        // Redact bearer magic-link tokens before logging or rendering 404 paths
        if (path.toLowerCase(java.util.Locale.ROOT).startsWith("/comms/respond/")) {
            return "/comms/respond/[redacted]";
        }
        StringBuilder clean = new StringBuilder(Math.min(path.length(), MAX_DISPLAY_PATH_LENGTH));
        for (int i = 0; i < path.length(); i++) {
            char ch = path.charAt(i);
            if (ch < 0x20 || ch == 0x7F || Character.isISOControl(ch)) {
                continue;
            }
            clean.append(ch);
            if (clean.length() > MAX_DISPLAY_PATH_LENGTH) {
                break;
            }
        }
        if (clean.length() > MAX_DISPLAY_PATH_LENGTH) {
            return clean.substring(0, MAX_DISPLAY_PATH_LENGTH - 1) + "\u2026";
        }
        return clean.toString();
    }

    static boolean isApiPath(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        String clean = sanitizePath(path);
        return clean.startsWith("/api/")
                || clean.equals("/api")
                || clean.startsWith("/webhooks/")
                || clean.equals("/webhooks")
                || clean.startsWith("/search/suggest");
    }

    static boolean wantsJson(HttpServletRequest request, String originalPath) {
        if (isApiPath(originalPath)) {
            return true;
        }
        String accept = request.getHeader(HttpHeaders.ACCEPT);
        if (accept == null || accept.isBlank()) {
            return false;
        }
        List<MediaType> mediaTypes;
        try {
            mediaTypes = MediaType.parseMediaTypes(accept);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        double htmlQuality = -1.0;
        double jsonQuality = -1.0;
        for (MediaType mediaType : mediaTypes) {
            if (mediaType.isWildcardType()) {
                continue;
            }
            if (MediaType.TEXT_HTML.isCompatibleWith(mediaType)) {
                htmlQuality = Math.max(htmlQuality, mediaType.getQualityValue());
            } else if (MediaType.APPLICATION_JSON.isCompatibleWith(mediaType)
                    || (mediaType.getSubtype() != null && mediaType.getSubtype().endsWith("+json"))) {
                jsonQuality = Math.max(jsonQuality, mediaType.getQualityValue());
            }
        }
        return jsonQuality > 0.0 && jsonQuality > htmlQuality;
    }

    static String generateReferenceId() {
        byte[] bytes = new byte[4];
        RANDOM.nextBytes(bytes);
        return "ERR-" + UPPER_HEX.formatHex(bytes);
    }

    private static Throwable extractThrowable(HttpServletRequest request) {
        Object attr = request.getAttribute(RequestDispatcher.ERROR_EXCEPTION);
        if (attr instanceof Throwable throwable) {
            return throwable;
        }
        Object springEx = request.getAttribute(DispatcherServlet.EXCEPTION_ATTRIBUTE);
        if (springEx instanceof Throwable throwable) {
            return throwable;
        }
        return null;
    }

    private static String resolveDistrictName() {
        try {
            Optional<TenantDescriptor> tenant = TenantContext.current();
            if (tenant.isPresent()) {
                String displayName = tenant.get().displayName();
                if (displayName != null && !displayName.isBlank()) {
                    return displayName;
                }
            }
        } catch (RuntimeException ignored) {
            // Never allow tenant lookup issues to break error rendering.
        }
        return DEFAULT_BRAND_NAME;
    }

    private static boolean isSignedIn(HttpServletRequest request) {
        try {
            SecurityContext context = SecurityContextHolder.getContextHolderStrategy().getContext();
            if (isAuthenticatedContext(context)) {
                return true;
            }
            if (request != null) {
                HttpSession session = request.getSession(false);
                if (session != null) {
                    Object attr = session.getAttribute(SPRING_SECURITY_CONTEXT_ATTR);
                    if (attr instanceof SecurityContext sessionContext && isAuthenticatedContext(sessionContext)) {
                        return true;
                    }
                }
            }
            return false;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static boolean isAuthenticatedContext(SecurityContext context) {
        if (context == null) {
            return false;
        }
        Authentication auth = context.getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            return false;
        }
        if (auth instanceof AnonymousAuthenticationToken) {
            return false;
        }
        return !(auth.getPrincipal() instanceof String principal && "anonymousUser".equals(principal));
    }

    private static String resolveSchoolColorClass(HttpServletRequest request) {
        try {
            String fromShell = UiShellContext.accentBodyClassIfPresent(request);
            if (fromShell != null && !fromShell.isBlank()) {
                return fromShell;
            }
            if (request != null) {
                HttpSession session = request.getSession(false);
                if (session != null) {
                    for (String attrName : List.of("HYDROGEN_SCHOOL_COLOR", "schoolColor", "accentColor")) {
                        Object raw = session.getAttribute(attrName);
                        if (raw instanceof String value && !value.isBlank()) {
                            return normalizeSchoolColorClass(value);
                        }
                    }
                }
                Cookie[] cookies = request.getCookies();
                if (cookies != null) {
                    for (Cookie cookie : cookies) {
                        String name = cookie.getName();
                        if (("hydrogen_school_color".equals(name) || "school_color".equals(name))
                                && cookie.getValue() != null
                                && !cookie.getValue().isBlank()) {
                            return normalizeSchoolColorClass(cookie.getValue());
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // Never allow branding lookup issues to break error rendering.
        }
        return DEFAULT_SCHOOL_COLOR_CLASS;
    }

    private static String normalizeSchoolColorClass(String raw) {
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (clean.startsWith(SCHOOL_COLOR_PREFIX)) {
            clean = clean.substring(SCHOOL_COLOR_PREFIX.length());
        }
        return SCHOOL_COLOR_PREFIX + DistrictSettingsModels.normalizeAccentColor(clean);
    }

    private static StatusCopy copyFor(int statusCode) {
        return switch (statusCode) {
            case 400 -> new StatusCopy(
                    "Couldn't finish request",
                    "We couldn't finish that request.",
                    "A link you followed or a form you submitted expired or wasn't valid. Go back and try again.",
                    "warning",
                    "warn");
            case 401 -> new StatusCopy(
                    "Sign-in required",
                    "Sign in to continue.",
                    "Your session may have ended to keep student records safe, or you need an active district account for this page.",
                    "lock",
                    "accent");
            case 403 -> new StatusCopy(
                    "Access restricted",
                    "We can't open this page for your account.",
                    "Your district role and building access protect student records. Ask your school or district admin if you need access.",
                    "policy",
                    "warn");
            case 404 -> new StatusCopy(
                    "Page not found",
                    "We couldn't find that page.",
                    "It may have moved, been renamed, or the link might have a typo.",
                    "link_off",
                    "neutral");
            case 405 -> new StatusCopy(
                    "Action not available",
                    "We can't do that from this link.",
                    "Try submitting the form on the page instead of opening or refreshing this address directly.",
                    "block",
                    "warn");
            case 413 -> new StatusCopy(
                    "File too large",
                    "We couldn't upload that file because it's too large.",
                    "Try a smaller file or split it into smaller attachments, then upload again.",
                    "upload_file",
                    "warn");
            case 429 -> new StatusCopy(
                    "Too many requests",
                    "Hold on a moment and try again.",
                    "We received too many requests in a short time. Wait a few seconds and try that again.",
                    "hourglass_empty",
                    "warn");
            case 502, 503 -> new StatusCopy(
                    "Temporarily unavailable",
                    "We couldn't finish loading that page right now. Your saved work is safe.",
                    "We may be updating the service or handling heavy traffic. Wait a moment and try again.",
                    "cloud_off",
                    "danger");
            default -> statusCode >= 500
                    ? new StatusCopy(
                            "Something went wrong",
                            "We couldn't finish loading that page right now. Your saved work is safe.",
                            "Try again in a moment, or share the reference ID below with your IT team if this keeps happening.",
                            "error_outline",
                            "danger")
                    : new StatusCopy(
                            "Couldn't finish request",
                            "We couldn't finish that request.",
                            "Go back to your workspace and try again.",
                            "warning",
                            "warn");
        };
    }

    private static List<ErrorAction> actionsFor(int statusCode, boolean signedIn) {
        if (statusCode == 401 || !signedIn) {
            return List.of(new ErrorAction("Sign in", "/sign-in", "login", true));
        }
        List<ErrorAction> actions = new ArrayList<>(2);
        actions.add(new ErrorAction("Go to Home", "/home", "apps", true));
        if (statusCode == 403 || statusCode >= 500) {
            actions.add(new ErrorAction("Account settings", "/account/settings", "settings", false));
        } else if (statusCode == 404 || statusCode == 400 || statusCode == 405) {
            actions.add(new ErrorAction("Search students", "/students", "search", false));
        }
        return List.copyOf(actions);
    }

    /** Minimal JSON view used when an API path is requested with an HTML Accept header. */
    private static final class JsonErrorView implements View {

        private final int statusCode;
        private final Map<String, Object> payload;

        JsonErrorView(int statusCode, Map<String, Object> payload) {
            this.statusCode = statusCode;
            this.payload = payload;
        }

        @Override
        public String getContentType() {
            return MediaType.APPLICATION_JSON_VALUE;
        }

        @Override
        public void render(Map<String, ?> model, HttpServletRequest request, HttpServletResponse response)
                throws Exception {
            response.setStatus(statusCode);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setHeader(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL_NO_STORE);
            response.setHeader(HEADER_CONTENT_TYPE_OPTIONS, NOSNIFF);
            response.getOutputStream().write(JSON.writeValueAsBytes(payload));
        }
    }
}
