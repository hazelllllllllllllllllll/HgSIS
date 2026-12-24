package org.hydrogen.web.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.api.OAuthPkceService;
import org.hydrogen.domain.api.OAuthPkceService.VerifiedAccessToken;
import org.hydrogen.domain.federation.LmsFederationModels.SsoLaunchRedirect;
import org.hydrogen.domain.federation.LmsFederationService;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Federated SIS &rarr; LMS mobile SSO handoff endpoint ({@code POST /api/v1/mobile/lms-handoff}).
 *
 * <p>Authenticated strictly by a verified SIS OAuth 2.0 PKCE Bearer token holding
 * {@link OAuthPkceService#SCOPE_ME_READ}. Mints a short-lived (60s) single-use HMAC-SHA256-signed
 * handoff token via {@link LmsFederationService#mintSsoLaunchRedirect} so unified mobile clients can
 * seamlessly establish a Hydrogen LMS mobile session ({@code POST /api/v1/session/federated}) without
 * a second interactive sign-in.
 */
@RestController
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/api/v1/mobile")
@NonStudentEndpoint(reason = "Federated SIS-to-LMS mobile SSO handoff token minting; returns no student PII")
public class MobileSsoHandoffController {

    private static final String HEADER_CONTENT_TYPE_OPTIONS = "X-Content-Type-Options";
    private static final String HEADER_CSP = "Content-Security-Policy";
    private static final String JSON_CSP = "default-src 'none'; frame-ancestors 'none'";
    private static final String SSO_CALLBACK_PATH = "/lms/sso/callback";

    private final TenantPoolManager pools;
    private final LmsFederationService federationService;

    @Autowired
    public MobileSsoHandoffController(TenantPoolManager pools, LmsFederationService federationService) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.federationService = Objects.requireNonNull(federationService, "federationService");
    }

    @PostMapping(path = "/lms-handoff", produces = MediaType.APPLICATION_JSON_VALUE)
    @NonStudentEndpoint(reason = "Federated SIS-to-LMS mobile SSO handoff token minting; returns no student PII")
    public ResponseEntity<Map<String, Object>> mintLmsHandoff(
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_ME_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }

        DataSource ds = pools.primaryFor(tenant);
        if (ds == null) {
            return errorResponse(
                    HttpStatus.NOT_FOUND,
                    null,
                    "not_found",
                    "LMS federation is not configured or enabled for this district.");
        }

        Optional<SsoLaunchRedirect> launchOpt = federationService.mintSsoLaunchRedirect(
                ds,
                tenant.slug(),
                auth.token().userId(),
                LmsFederationService.DEFAULT_LMS_NEXT_PATH);
        if (launchOpt.isEmpty()) {
            return errorResponse(
                    HttpStatus.NOT_FOUND,
                    null,
                    "not_found",
                    "LMS federation is not configured or enabled for this district.");
        }

        Optional<HandoffParts> partsOpt = extractHandoffParts(launchOpt.get().redirectUrl());
        if (partsOpt.isEmpty()) {
            return errorResponse(
                    HttpStatus.NOT_FOUND,
                    null,
                    "not_found",
                    "LMS federation is not configured or enabled for this district.");
        }

        HandoffParts parts = partsOpt.get();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("lmsBaseUrl", parts.lmsBaseUrl());
        data.put("handoffToken", parts.handoffToken());
        data.put("expiresInSeconds", LmsFederationService.SSO_LAUNCH_TTL_SECONDS);

        return ResponseEntity.ok(Map.of("data", data));
    }

    private record HandoffParts(String lmsBaseUrl, String handoffToken) {}

    static Optional<HandoffParts> extractHandoffParts(String redirectUrl) {
        if (redirectUrl == null || redirectUrl.isBlank()) {
            return Optional.empty();
        }
        URI uri;
        try {
            uri = URI.create(redirectUrl.trim());
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
        String rawQuery = uri.getRawQuery();
        if (rawQuery == null || rawQuery.isBlank()) {
            return Optional.empty();
        }
        String token = null;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && "token".equals(pair.substring(0, eq))) {
                token = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                break;
            }
        }
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }

        int queryIdx = redirectUrl.indexOf('?');
        String urlWithoutQuery = queryIdx >= 0 ? redirectUrl.substring(0, queryIdx) : redirectUrl;
        String baseUrl;
        if (urlWithoutQuery.endsWith(SSO_CALLBACK_PATH)) {
            baseUrl = urlWithoutQuery.substring(0, urlWithoutQuery.length() - SSO_CALLBACK_PATH.length());
        } else {
            int callbackIdx = urlWithoutQuery.indexOf(SSO_CALLBACK_PATH);
            if (callbackIdx <= 0) {
                return Optional.empty();
            }
            baseUrl = urlWithoutQuery.substring(0, callbackIdx);
        }
        while (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }
        if (baseUrl.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new HandoffParts(baseUrl, token));
    }

    private record EitherAuth(VerifiedAccessToken token, ResponseEntity<Map<String, Object>> failure) {}

    private static EitherAuth authorize(
            HttpServletRequest request,
            TenantDescriptor tenant,
            String requiredScope) {
        Optional<VerifiedAccessToken> tokenOpt = ApiSecurityConfig.verifiedToken(request)
                .filter(tok -> tok.districtSlug().equals(tenant.slug()));
        if (tokenOpt.isEmpty()) {
            return new EitherAuth(null, errorResponse(
                    HttpStatus.UNAUTHORIZED,
                    "Bearer realm=\"hydrogen-api\", error=\"invalid_token\"",
                    "unauthorized",
                    "Valid Bearer access token required."));
        }
        VerifiedAccessToken token = tokenOpt.get();
        if (!token.hasScope(requiredScope)) {
            return new EitherAuth(null, errorResponse(
                    HttpStatus.FORBIDDEN,
                    "Bearer realm=\"hydrogen-api\", error=\"insufficient_scope\", scope=\"" + requiredScope + "\"",
                    "insufficient_scope",
                    "Token lacks required scope: " + requiredScope));
        }
        return new EitherAuth(token, null);
    }

    private static ResponseEntity<Map<String, Object>> errorResponse(
            HttpStatus status,
            String wwwAuthenticate,
            String code,
            String message) {
        Map<String, Object> errorObj = new LinkedHashMap<>();
        errorObj.put("code", code);
        errorObj.put("message", message);
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON);
        if (wwwAuthenticate != null) {
            builder.header(HttpHeaders.WWW_AUTHENTICATE, wwwAuthenticate);
        }
        return builder.body(Map.of("error", errorObj));
    }

    private static void applySecurityHeaders(HttpServletResponse response) {
        if (response == null) {
            return;
        }
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, HttpHeaders.AUTHORIZATION);
        response.setHeader(HEADER_CONTENT_TYPE_OPTIONS, "nosniff");
        response.setHeader(ApiV1Controller.HEADER_FERPA_REDISCLOSURE_PROHIBITED, "true");
        response.setHeader(HEADER_CSP, JSON_CSP);
    }
}
