package org.hydrogen.web.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Puts the signed-in user's id in the request attribute {@link AccessLogInterceptor#USER_ID_ATTRIBUTE}, so every
 * FERPA access-log row names who asked. Runs on every request once the security context is loaded.
 */
public final class AuthenticatedUserAttributeFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        if (authentication instanceof HydrogenAuthentication hydrogen) {
            request.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, hydrogen.user().userId());
        }
        chain.doFilter(request, response);
    }
}
