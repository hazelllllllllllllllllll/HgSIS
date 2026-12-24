package org.hydrogen.web.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.Base64;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Sends a strict {@code Content-Security-Policy} with a fresh 128-bit nonce on every response.
 *
 * <p>Scripts and styles may come from this origin's own files, or be inline only when they carry the nonce; there
 * is no {@code unsafe-inline} or {@code unsafe-eval}, so injected markup cannot run script. Plugins, {@code <base>}
 * changes and framing are refused, and forms may only post back to this origin. Templates read the nonce from the
 * request attribute {@link #ATTRIBUTE} (or {@link TemplateSecurity#cspNonce()}).
 */
public final class CspNonceFilter extends OncePerRequestFilter {

    public static final String ATTRIBUTE = CspNonceFilter.class.getName() + ".NONCE";

    private final SecureRandom random = new SecureRandom();

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        String nonce = Base64.getEncoder().encodeToString(bytes);
        request.setAttribute(ATTRIBUTE, nonce);
        response.setHeader("Content-Security-Policy", policy(nonce));
        chain.doFilter(request, response);
    }

    static String policy(String nonce) {
        return "default-src 'self'; "
                + "script-src 'self' 'nonce-" + nonce + "'; "
                + "style-src 'self' 'nonce-" + nonce + "'; "
                + "img-src 'self' data:; "
                + "font-src 'self'; "
                + "connect-src 'self'; "
                + "object-src 'none'; "
                + "base-uri 'none'; "
                + "frame-ancestors 'none'; "
                + "form-action 'self'";
    }

    /**
     * CSP policy for the interactive OAuth 2.0 PKCE consent page ({@code GET /oauth/authorize}),
     * extending {@code form-action} so Chrome Custom Tabs allows the post-approval redirect to
     * registered mobile custom schemes.
     */
    public static String oauthAuthorizePolicy(String nonce) {
        String safeNonce = nonce == null ? "" : nonce;
        return "default-src 'self'; "
                + "script-src 'self' 'nonce-" + safeNonce + "'; "
                + "style-src 'self' 'nonce-" + safeNonce + "'; "
                + "img-src 'self' data:; "
                + "font-src 'self'; "
                + "connect-src 'self'; "
                + "object-src 'none'; "
                + "base-uri 'none'; "
                + "frame-ancestors 'none'; "
                + "form-action 'self' studentaccess: teacheraccess: familyaccess: hydrogen:";
    }

    public static String currentNonce(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        Object attr = request.getAttribute(ATTRIBUTE);
        return attr instanceof String s ? s : "";
    }
}
