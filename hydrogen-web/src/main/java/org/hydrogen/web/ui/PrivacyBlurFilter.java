package org.hydrogen.web.ui;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Reads the Privacy Blur preference from the {@value #COOKIE_NAME} cookie, so a page can be rendered on
 * the server already blurred. The first byte of the response then carries the blurred state, with no
 * flash of the real values and no dependence on script.
 *
 * <p>Only the exact value {@code 1} means blurred. Anything else, or no cookie, is not blurred.
 */
@Component
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class PrivacyBlurFilter extends OncePerRequestFilter {

    public static final String COOKIE_NAME = "hydrogen_privacy_blur";
    public static final String BLURRED_VALUE = "1";

    private static final String ATTRIBUTE = PrivacyBlurFilter.class.getName() + ".BLURRED";

    /** Whether the request carried the cookie that turns Privacy Blur on. */
    public static boolean isBlurred(HttpServletRequest request) {
        return Boolean.TRUE.equals(request.getAttribute(ATTRIBUTE));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        request.setAttribute(ATTRIBUTE, cookieSaysBlurred(request));
        chain.doFilter(request, response);
    }

    private static boolean cookieSaysBlurred(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return false;
        }
        for (Cookie cookie : cookies) {
            if (COOKIE_NAME.equals(cookie.getName()) && BLURRED_VALUE.equals(cookie.getValue())) {
                return true;
            }
        }
        return false;
    }
}
