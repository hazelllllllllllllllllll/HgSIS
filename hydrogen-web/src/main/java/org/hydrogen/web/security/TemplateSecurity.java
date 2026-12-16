package org.hydrogen.web.security;

import jakarta.servlet.http.HttpServletRequest;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.auth.ImpersonationState;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * What a template needs from the security layer without every controller passing it in: the CSRF token for a form
 * and the CSP nonce for an inline script or style. Both are null when the request did not go through
 * {@link HydrogenSecurityConfig}'s chain (a test application without it), so a template can leave the field out.
 */
public final class TemplateSecurity {

    /** A form field: its name and the (masked) token value. */
    public record Csrf(String parameterName, String token) {}

    private TemplateSecurity() {}

    public static Csrf csrf() {
        HttpServletRequest request = currentRequest();
        if (request == null || !(request.getAttribute(CsrfToken.class.getName()) instanceof CsrfToken token)) {
            return null;
        }
        return new Csrf(token.getParameterName(), token.getToken());
    }

    public static String cspNonce() {
        HttpServletRequest request = currentRequest();
        return request != null && request.getAttribute(CspNonceFilter.ATTRIBUTE) instanceof String nonce ? nonce : null;
    }

    public static AuthUser currentUser() {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        return authentication instanceof HydrogenAuthentication hydrogen ? hydrogen.user() : null;
    }

    /** Active impersonation state for the current request, or {@code null} when not impersonating. */
    public static ImpersonationState impersonation() {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        if (authentication instanceof HydrogenAuthentication hydrogen && hydrogen.impersonation().isPresent()) {
            return hydrogen.impersonation().get();
        }
        HttpServletRequest request = currentRequest();
        if (request != null
                && request.getAttribute(AuthenticatedUserAttributeFilter.IMPERSONATION_STATE_ATTRIBUTE)
                        instanceof ImpersonationState state) {
            return state;
        }
        return null;
    }

    /** Whether the current signed-in user holds {@code district.impersonate_users} and is not impersonating. */
    public static boolean canImpersonate() {
        HttpServletRequest request = currentRequest();
        return request != null
                && Boolean.TRUE.equals(request.getAttribute(AuthenticatedUserAttributeFilter.CAN_IMPERSONATE_ATTRIBUTE));
    }

    private static HttpServletRequest currentRequest() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        return attributes instanceof ServletRequestAttributes servlet ? servlet.getRequest() : null;
    }
}
