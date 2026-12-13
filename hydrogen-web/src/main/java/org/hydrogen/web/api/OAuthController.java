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
import org.hydrogen.domain.api.OAuthPkceService.IssuedAuthorizationCode;
import org.hydrogen.domain.api.OAuthPkceService.IssuedTokenPair;
import org.hydrogen.domain.api.OAuthPkceService.OAuthErrorCode;
import org.hydrogen.domain.api.OAuthPkceService.OAuthException;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * OAuth 2.0 Authorization Code + PKCE ({@code S256}-only) endpoints:
 * <ul>
 *   <li>{@code GET/POST /oauth/authorize}: requires interactive session authentication; rejects {@code plain}
 *       and unregistered {@code redirect_uri}s; issues single-use {@code S256} authorization codes.</li>
 *   <li>{@code POST /oauth/token}: exchanges single-use authorization codes + PKCE {@code code_verifier}, and
 *       rotates refresh tokens with reuse detection.</li>
 *   <li>{@code POST /oauth/revoke}: revokes an access or refresh token (RFC 7009).</li>
 * </ul>
 */
@RestController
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

    @GetMapping(path = "/authorize", produces = MediaType.APPLICATION_JSON_VALUE)
    @NonStudentEndpoint(reason = "OAuth2 PKCE authorization code issuance; returns no student PII")
    public ResponseEntity<?> authorizeGet(
            @RequestParam Map<String, String> params,
            HttpServletRequest request,
            HttpServletResponse response) {
        return handleAuthorize(params, request, response);
    }

    @PostMapping(path = "/authorize", produces = MediaType.APPLICATION_JSON_VALUE)
    @NonStudentEndpoint(reason = "OAuth2 PKCE authorization code issuance; returns no student PII")
    public ResponseEntity<?> authorizePost(
            @RequestParam Map<String, String> params,
            HttpServletRequest request,
            HttpServletResponse response) {
        return handleAuthorize(params, request, response);
    }

    @PostMapping(path = "/token", produces = MediaType.APPLICATION_JSON_VALUE)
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

    private ResponseEntity<?> handleAuthorize(
            Map<String, String> params,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        Object userAttr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(userAttr instanceof Number id) || id.longValue() <= 0) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "access_denied", "error_description", "Interactive sign-in required."));
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        try {
            IssuedAuthorizationCode issued = oauthService.issueAuthorizationCode(
                    pools.primaryFor(tenant),
                    tenant.slug(),
                    id.longValue(),
                    params.get("response_type"),
                    params.get("client_id"),
                    params.get("redirect_uri"),
                    params.get("scope"),
                    params.get("code_challenge"),
                    params.get("code_challenge_method"),
                    params.get("state"));

            String base = issued.redirectUri();
            String sep = base.contains("?") ? "&" : "?";
            StringBuilder target = new StringBuilder(base)
                    .append(sep)
                    .append("code=")
                    .append(URLEncoder.encode(issued.rawCode(), StandardCharsets.UTF_8));
            if (issued.state() != null && !issued.state().isEmpty()) {
                target.append("&state=").append(URLEncoder.encode(issued.state(), StandardCharsets.UTF_8));
            }
            return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(target.toString())).build();
        } catch (OAuthException ex) {
            return oauthErrorResponse(ex);
        }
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
        HttpStatus status = ex.errorCode() == OAuthErrorCode.INVALID_CLIENT
                ? HttpStatus.UNAUTHORIZED
                : HttpStatus.BAD_REQUEST;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", ex.oauthError());
        body.put("error_description", ex.safeDescription());
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status);
        if (status == HttpStatus.UNAUTHORIZED) {
            builder.header(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"hydrogen-oauth\"");
        }
        return builder.body(body);
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader(HttpHeaders.PRAGMA, "no-cache");
    }
}
