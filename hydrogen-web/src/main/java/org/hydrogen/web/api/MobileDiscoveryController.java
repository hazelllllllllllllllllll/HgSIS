package org.hydrogen.web.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.api.OAuthPkceService;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Unauthenticated mobile server discovery ({@code GET /api/v1/mobile/discovery}) for StudentAccess,
 * TeacherAccess, FamilyAccess, and Hydrogen Mobile.
 *
 * <p>Advertises Hydrogen SIS's OAuth 2.0 PKCE ({@code S256}) endpoints, per-app public client ID,
 * required scopes, district display name, and optional federated {@code lmsBaseUrl}, without exposing
 * any student PII.
 */
@RestController
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/api/v1/mobile")
@NonStudentEndpoint(reason = "Public OAuth2 mobile discovery metadata; returns no student PII")
public class MobileDiscoveryController {

    private static final String HEADER_CONTENT_TYPE_OPTIONS = "X-Content-Type-Options";
    private static final String HEADER_CSP = "Content-Security-Policy";
    private static final String JSON_CSP = "default-src 'none'; frame-ancestors 'none'";

    private record AppProfile(String key, String clientId, String displayName, String redirectUri, List<String> scopes) {}

    private static final Map<String, AppProfile> APP_PROFILES = Map.of(
            "student", new AppProfile(
                    "student",
                    "hydrogen-mobile-student",
                    "StudentAccess",
                    "studentaccess://signed-in",
                    List.of(
                            OAuthPkceService.SCOPE_ME_READ,
                            OAuthPkceService.SCOPE_STUDENTS_READ,
                            OAuthPkceService.SCOPE_SECTIONS_READ,
                            OAuthPkceService.SCOPE_ENROLLMENTS_READ,
                            OAuthPkceService.SCOPE_SCHEDULE_READ,
                            OAuthPkceService.SCOPE_GRADES_READ,
                            OAuthPkceService.SCOPE_ATTENDANCE_READ,
                            OAuthPkceService.SCOPE_MESSAGES_READ,
                            OAuthPkceService.SCOPE_MESSAGES_WRITE,
                            OAuthPkceService.SCOPE_ANNOUNCEMENTS_READ,
                            OAuthPkceService.SCOPE_STUDENT_SERVICES_READ)),
            "teacher", new AppProfile(
                    "teacher",
                    "hydrogen-mobile-teacher",
                    "TeacherAccess",
                    "teacheraccess://signed-in",
                    List.of(
                            OAuthPkceService.SCOPE_ME_READ,
                            OAuthPkceService.SCOPE_STUDENTS_READ,
                            OAuthPkceService.SCOPE_SECTIONS_READ,
                            OAuthPkceService.SCOPE_ENROLLMENTS_READ,
                            OAuthPkceService.SCOPE_SCHEDULE_READ,
                            OAuthPkceService.SCOPE_GRADES_READ,
                            OAuthPkceService.SCOPE_ATTENDANCE_READ,
                            OAuthPkceService.SCOPE_ATTENDANCE_WRITE,
                            OAuthPkceService.SCOPE_MESSAGES_READ,
                            OAuthPkceService.SCOPE_MESSAGES_WRITE,
                            OAuthPkceService.SCOPE_ANNOUNCEMENTS_READ)),
            "family", new AppProfile(
                    "family",
                    "hydrogen-mobile-family",
                    "FamilyAccess",
                    "familyaccess://signed-in",
                    List.of(
                            OAuthPkceService.SCOPE_ME_READ,
                            OAuthPkceService.SCOPE_STUDENTS_READ,
                            OAuthPkceService.SCOPE_SECTIONS_READ,
                            OAuthPkceService.SCOPE_ENROLLMENTS_READ,
                            OAuthPkceService.SCOPE_SCHEDULE_READ,
                            OAuthPkceService.SCOPE_GRADES_READ,
                            OAuthPkceService.SCOPE_ATTENDANCE_READ,
                            OAuthPkceService.SCOPE_MESSAGES_READ,
                            OAuthPkceService.SCOPE_MESSAGES_WRITE,
                            OAuthPkceService.SCOPE_ANNOUNCEMENTS_READ,
                            OAuthPkceService.SCOPE_STUDENT_SERVICES_READ)));

    private final TenantPoolManager pools;
    private final OAuthPkceService oauthService;

    public MobileDiscoveryController(TenantPoolManager pools, OAuthPkceService oauthService) {
        this.pools = pools;
        this.oauthService = oauthService;
    }

    @GetMapping(path = "/discovery", produces = MediaType.APPLICATION_JSON_VALUE)
    @NonStudentEndpoint(reason = "Public OAuth2 mobile discovery metadata; returns no student PII")
    public ResponseEntity<Map<String, Object>> discovery(
            @RequestParam(name = "app", required = false) String app,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        AppProfile profile = resolveProfile(app);

        String lmsBaseUrl = null;
        if (pools != null) {
            try {
                DataSource ds = pools.primaryFor(tenant);
                if (ds != null) {
                    if (oauthService != null) {
                        oauthService.ensurePublicMobileClient(
                                ds,
                                profile.clientId(),
                                profile.displayName(),
                                profile.redirectUri(),
                                Set.copyOf(profile.scopes()));
                    }
                    lmsBaseUrl = loadOptionalLmsBaseUrl(ds);
                }
            } catch (RuntimeException ignored) {
                // Non-fatal: discovery still serves OAuth endpoints even if optional lookup fails.
            }
        }

        String origin = resolveRequestOrigin(request);
        String scopeString = String.join(" ", profile.scopes());
        String authorizeBase = origin + "/oauth/authorize";
        // Use a path-relative provider URL so mobile clients resolve it against the exact scheme/host
        // they connected to (even behind reverse proxies that rewrite X-Forwarded-Proto).
        String providerUrl = "/oauth/authorize"
                + "?response_type=code"
                + "&client_id=" + urlEncode(profile.clientId())
                + "&redirect_uri=" + urlEncode(profile.redirectUri())
                + "&scope=" + urlEncode(scopeString);

        Map<String, Object> oauth = new LinkedHashMap<>();
        oauth.put("clientId", profile.clientId());
        oauth.put("redirectUri", profile.redirectUri());
        oauth.put("authorizeUrl", authorizeBase);
        oauth.put("tokenUrl", origin + "/oauth/token");
        oauth.put("revokeUrl", origin + "/oauth/revoke");
        oauth.put("scopes", profile.scopes());

        Map<String, Object> provider = new LinkedHashMap<>();
        provider.put("id", "school");
        provider.put("label", "Sign in to " + tenant.displayName());
        provider.put("url", providerUrl);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("serverKind", "sis");
        data.put("apiVersion", "v1");
        data.put("schoolName", tenant.displayName());
        data.put("districtSlug", tenant.slug());
        data.put("districtName", tenant.displayName());
        data.put("lmsBaseUrl", lmsBaseUrl);
        data.put("oauth", oauth);
        data.put("providers", List.of(provider));

        return ResponseEntity.ok(Map.of("data", data));
    }

    private static AppProfile resolveProfile(String raw) {
        if (raw == null || raw.isBlank()) {
            return APP_PROFILES.get("student");
        }
        return APP_PROFILES.getOrDefault(raw.trim().toLowerCase(Locale.ROOT), APP_PROFILES.get("student"));
    }

    private static String loadOptionalLmsBaseUrl(DataSource ds) {
        try {
            JdbcClient jdbc = JdbcClient.create(ds);
            List<String> urls = jdbc.sql("""
                    IF OBJECT_ID(N'dbo.lms_federation_settings', N'U') IS NOT NULL
                       AND COL_LENGTH(N'dbo.lms_federation_settings', N'lms_base_url') IS NOT NULL
                    BEGIN
                        SELECT TOP (1) lms_base_url
                        FROM dbo.lms_federation_settings
                        WHERE lms_base_url IS NOT NULL
                          AND LTRIM(RTRIM(lms_base_url)) <> N''
                        ORDER BY id ASC
                    END
                    """).query(String.class).list();
            if (!urls.isEmpty() && urls.getFirst() != null && !urls.getFirst().isBlank()) {
                return urls.getFirst().trim();
            }
        } catch (RuntimeException ignored) {
            // Optional table; ignore when unconfigured.
        }
        return null;
    }

    private static String resolveRequestOrigin(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        String forwardedProto = firstHeaderValue(request.getHeader("X-Forwarded-Proto"));
        String scheme = (forwardedProto != null && !forwardedProto.isBlank())
                ? forwardedProto.toLowerCase(Locale.ROOT)
                : request.getScheme();
        String forwardedHost = firstHeaderValue(request.getHeader("X-Forwarded-Host"));
        if (forwardedHost != null && !forwardedHost.isBlank()) {
            return scheme + "://" + forwardedHost;
        }
        String hostHeader = firstHeaderValue(request.getHeader(HttpHeaders.HOST));
        if (hostHeader != null && !hostHeader.isBlank()) {
            return scheme + "://" + hostHeader;
        }
        String host = request.getServerName();
        int port = request.getServerPort();
        boolean defaultPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443);
        return defaultPort ? (scheme + "://" + host) : (scheme + "://" + host + ":" + port);
    }

    private static String firstHeaderValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        int comma = raw.indexOf(',');
        String first = (comma >= 0 ? raw.substring(0, comma) : raw).trim();
        if (first.isEmpty() || first.contains("\r") || first.contains("\n") || first.contains("/")) {
            return null;
        }
        return first;
    }

    private static void applySecurityHeaders(HttpServletResponse response) {
        if (response == null) {
            return;
        }
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HEADER_CONTENT_TYPE_OPTIONS, "nosniff");
        response.setHeader(ApiV1Controller.HEADER_FERPA_REDISCLOSURE_PROHIBITED, "true");
        response.setHeader(HEADER_CSP, JSON_CSP);
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
