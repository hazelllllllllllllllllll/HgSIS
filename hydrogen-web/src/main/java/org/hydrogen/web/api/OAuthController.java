package org.hydrogen.web.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.api.OAuthPkceService;
import org.hydrogen.domain.api.OAuthPkceService.AuthorizationPreview;
import org.hydrogen.domain.api.OAuthPkceService.IssuedAuthorizationCode;
import org.hydrogen.domain.api.OAuthPkceService.IssuedTokenPair;
import org.hydrogen.domain.api.OAuthPkceService.OAuthErrorCode;
import org.hydrogen.domain.api.OAuthPkceService.OAuthException;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.security.CspNonceFilter;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.ModelAndView;

/**
 * OAuth 2.0 Authorization Code + PKCE ({@code S256}-only) endpoints:
 * <ul>
 *   <li>{@code GET /oauth/authorize}: requires interactive session authentication, validates the client, exact
 *       {@code redirect_uri}, {@code S256} PKCE challenge and scopes, and renders a consent page. It NEVER issues
 *       a code, so a link or image tag cannot silently authorize a client.</li>
 *   <li>{@code POST /oauth/authorize}: CSRF-protected (session chain); only {@code decision=approve} issues a
 *       single-use {@code S256} code and redirects with {@code ?code=&state=}; {@code decision=deny} redirects
 *       with {@code ?error=access_denied&state=}.</li>
 *   <li>{@code POST /oauth/token}: exchanges single-use authorization codes + PKCE {@code code_verifier}, and
 *       rotates refresh tokens with reuse detection.</li>
 *   <li>{@code POST /oauth/revoke}: revokes an access or refresh token (RFC 7009).</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/oauth")
@NonStudentEndpoint(reason = "OAuth2 PKCE authorization and token lifecycle endpoints; return no student PII")
public class OAuthController {

    private final TenantPoolManager pools;
    private final OAuthPkceService oauthService;

    public OAuthController(TenantPoolManager pools, OAuthPkceService oauthService) {
        this.pools = pools;
        this.oauthService = oauthService;
    }

    @GetMapping(path = "/authorize")
    @NonStudentEndpoint(reason = "OAuth2 PKCE consent page; renders no student PII and issues no code")
    public Object authorizeConsent(
            @RequestParam Map<String, String> params,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        Long userId = interactiveUser(request);
        if (userId == null) {
            return unauthenticated();
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        try {
            AuthorizationPreview preview = oauthService.validateAuthorizationRequest(
                    pools.primaryFor(tenant),
                    userId,
                    params.get("response_type"),
                    params.get("client_id"),
                    params.get("redirect_uri"),
                    params.get("scope"),
                    params.get("code_challenge"),
                    params.get("code_challenge_method"));

            Map<String, String> hidden = new LinkedHashMap<>();
            hidden.put("response_type", params.get("response_type"));
            hidden.put("client_id", preview.clientId());
            hidden.put("redirect_uri", preview.redirectUri());
            hidden.put("scope", params.get("scope") == null ? "" : params.get("scope"));
            hidden.put("code_challenge", params.get("code_challenge"));
            hidden.put("code_challenge_method", params.get("code_challenge_method"));
            if (params.get("state") != null) {
                hidden.put("state", params.get("state"));
            }

            Map<String, Object> model = new LinkedHashMap<>();
            model.put("districtName", tenant.displayName());
            model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            model.put("currentPath", "/oauth/authorize");
            model.put("clientName", preview.clientName());
            model.put("scopeLines", preview.scopes().stream().map(OAuthController::scopeLine).toList());
            model.put("hiddenFields", hidden);
            response.setHeader("Content-Security-Policy",
                    CspNonceFilter.oauthAuthorizePolicy(CspNonceFilter.currentNonce(request)));
            return new ModelAndView("portals/oauth_authorize", model);
        } catch (OAuthException ex) {
            return oauthErrorResponse(ex, false);
        }
    }

    @PostMapping(path = "/authorize")
    @NonStudentEndpoint(reason = "OAuth2 PKCE authorization code issuance; returns no student PII")
    public Object authorizeDecision(
            @RequestParam Map<String, String> params,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        Long userId = interactiveUser(request);
        if (userId == null) {
            return unauthenticated();
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        String decision = params.get("decision");
        try {
            if ("deny".equals(decision)) {
                // Only redirect to a registered redirect_uri of an active client; never to a free-form URL.
                AuthorizationPreview target = oauthService.validateClientAndRedirect(
                        pools.primaryFor(tenant), params.get("client_id"), params.get("redirect_uri"));
                return redirectTo(target.redirectUri(), "error", "access_denied", params.get("state"));
            }
            if (!"approve".equals(decision)) {
                // A missing or unknown decision is never an approval.
                throw new OAuthException(OAuthErrorCode.INVALID_REQUEST, "decision must be approve or deny.");
            }
            IssuedAuthorizationCode issued = oauthService.issueAuthorizationCode(
                    pools.primaryFor(tenant),
                    tenant.slug(),
                    userId,
                    params.get("response_type"),
                    params.get("client_id"),
                    params.get("redirect_uri"),
                    params.get("scope"),
                    params.get("code_challenge"),
                    params.get("code_challenge_method"),
                    params.get("state"));
            return redirectTo(issued.redirectUri(), "code", issued.rawCode(), issued.state());
        } catch (OAuthException ex) {
            return oauthErrorResponse(ex, false);
        }
    }

    @PostMapping(path = "/token", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    @NonStudentEndpoint(reason = "OAuth2 PKCE token exchange and refresh rotation; returns no student PII")
    public ResponseEntity<Map<String, Object>> token(
            @RequestParam Map<String, String> params,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        ClientCredentials creds = extractClientCredentials(request, params);
        String grantType = params.get("grant_type");

        try {
            IssuedTokenPair issued;
            if ("authorization_code".equals(grantType)) {
                issued = oauthService.exchangeAuthorizationCode(
                        pools.primaryFor(tenant),
                        tenant.slug(),
                        creds.clientId(),
                        creds.clientSecret(),
                        params.get("code"),
                        params.get("redirect_uri"),
                        params.get("code_verifier"));
            } else if ("refresh_token".equals(grantType)) {
                issued = oauthService.refreshTokens(
                        pools.primaryFor(tenant),
                        tenant.slug(),
                        creds.clientId(),
                        creds.clientSecret(),
                        params.get("refresh_token"),
                        params.get("scope"));
            } else {
                throw new OAuthException(OAuthErrorCode.UNSUPPORTED_GRANT_TYPE,
                        "Supported grant_type values are authorization_code and refresh_token.");
            }

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("access_token", issued.accessToken());
            body.put("token_type", issued.tokenType());
            body.put("expires_in", issued.expiresInSeconds());
            body.put("refresh_token", issued.refreshToken());
            body.put("scope", String.join(" ", issued.scopes()));
            return ResponseEntity.ok(body);
        } catch (OAuthException ex) {
            return oauthErrorResponse(ex);
        }
    }

    @PostMapping(path = "/revoke", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    @NonStudentEndpoint(reason = "OAuth2 token revocation endpoint; returns no student PII")
    public ResponseEntity<Map<String, Object>> revoke(
            @RequestParam Map<String, String> params,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        ClientCredentials creds = extractClientCredentials(request, params);
        try {
            oauthService.revokeToken(
                    pools.primaryFor(tenant),
                    creds.clientId(),
                    creds.clientSecret(),
                    params.get("token"));
            return ResponseEntity.ok(Map.of("revoked", true));
        } catch (OAuthException ex) {
            return oauthErrorResponse(ex);
        }
    }

    private static Long interactiveUser(HttpServletRequest request) {
        Object userAttr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        return userAttr instanceof Number id && id.longValue() > 0 ? id.longValue() : null;
    }

    private static ResponseEntity<Map<String, Object>> unauthenticated() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", "access_denied", "error_description", "Interactive sign-in required."));
    }

    private static ResponseEntity<Void> redirectTo(
            String base, String key, String value, String state) {
        String sep = base.contains("?") ? "&" : "?";
        StringBuilder target = new StringBuilder(base)
                .append(sep)
                .append(key)
                .append('=')
                .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
        if (state != null && !state.isEmpty()) {
            target.append("&state=").append(URLEncoder.encode(state, StandardCharsets.UTF_8));
        }
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(target.toString())).build();
    }

    /** One human-readable consent line for a scope. */
    public record ScopeLine(String scope, String description) {}

    private static ScopeLine scopeLine(String scope) {
        return new ScopeLine(scope, switch (scope) {
            case OAuthPkceService.SCOPE_STUDENTS_READ ->
                    "Read the student records you are allowed to see";
            case OAuthPkceService.SCOPE_SECTIONS_READ ->
                    "Read course sections you are allowed to see";
            case OAuthPkceService.SCOPE_ENROLLMENTS_READ ->
                    "Read enrollments for the students you are allowed to see";
            case OAuthPkceService.SCOPE_ME_READ ->
                    "View your profile, roles, and linked students";
            case OAuthPkceService.SCOPE_SCHEDULE_READ ->
                    "View student class schedules";
            case OAuthPkceService.SCOPE_GRADES_READ ->
                    "View student grades and assignments";
            case OAuthPkceService.SCOPE_ATTENDANCE_READ ->
                    "View student attendance records";
            case OAuthPkceService.SCOPE_ATTENDANCE_WRITE ->
                    "Submit section attendance as a teacher";
            case OAuthPkceService.SCOPE_MESSAGES_READ ->
                    "Read school and family message threads";
            case OAuthPkceService.SCOPE_MESSAGES_WRITE ->
                    "Send replies in your message threads";
            case OAuthPkceService.SCOPE_ANNOUNCEMENTS_READ ->
                    "View school and district announcements";
            case OAuthPkceService.SCOPE_STUDENT_SERVICES_READ ->
                    "View transportation, cafeteria balance, and fee summaries";
            default -> "Access granted by this scope";
        });
    }

    private record ClientCredentials(String clientId, String clientSecret) {}

    private static ClientCredentials extractClientCredentials(HttpServletRequest request, Map<String, String> params) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header != null && header.trim().length() > 6
                && header.trim().substring(0, 6).toLowerCase(Locale.ROOT).equals("basic ")) {
            try {
                byte[] decoded = Base64.getDecoder().decode(header.trim().substring(6).trim());
                String pair = new String(decoded, StandardCharsets.UTF_8);
                int colon = pair.indexOf(':');
                if (colon > 0) {
                    return new ClientCredentials(pair.substring(0, colon), pair.substring(colon + 1));
                }
            } catch (IllegalArgumentException malformedBasic) {
                return new ClientCredentials(null, null);
            }
        }
        return new ClientCredentials(params.get("client_id"), params.get("client_secret"));
    }

    private static ResponseEntity<Map<String, Object>> oauthErrorResponse(OAuthException ex) {
        return oauthErrorResponse(ex, true);
    }

    private static ResponseEntity<Map<String, Object>> oauthErrorResponse(
            OAuthException ex, boolean includeBasicChallenge) {
        HttpStatus status = includeBasicChallenge && ex.errorCode() == OAuthErrorCode.INVALID_CLIENT
                ? HttpStatus.UNAUTHORIZED
                : HttpStatus.BAD_REQUEST;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", ex.oauthError());
        body.put("error_description", ex.safeDescription());
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON);
        if (status == HttpStatus.UNAUTHORIZED) {
            builder.header(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"oauth\"");
        }
        return builder.body(body);
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader(HttpHeaders.PRAGMA, "no-cache");
    }
}
