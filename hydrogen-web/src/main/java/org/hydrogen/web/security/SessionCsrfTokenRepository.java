package org.hydrogen.web.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.security.SecureRandom;
import java.util.Base64;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.DefaultCsrfToken;

/**
 * The synchronizer CSRF token, kept in the HTTP session as a plain string so the session stays JSON
 * ({@code HttpSessionCsrfTokenRepository} would store a Java object). Forms send it as {@code _csrf}, scripts as
 * {@code X-CSRF-TOKEN}. The token is 256 random bits; Spring Security masks it per response against BREACH.
 */
public final class SessionCsrfTokenRepository implements CsrfTokenRepository {

    public static final String ATTRIBUTE = "hydrogen.csrf";
    public static final String PARAMETER = "_csrf";
    public static final String HEADER = "X-CSRF-TOKEN";

    private final SecureRandom random = new SecureRandom();

    @Override
    public CsrfToken generateToken(HttpServletRequest request) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return new DefaultCsrfToken(HEADER, PARAMETER, Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
    }

    @Override
    public void saveToken(CsrfToken token, HttpServletRequest request, HttpServletResponse response) {
        if (token == null) {
            HttpSession session = request.getSession(false);
            if (session != null) {
                session.removeAttribute(ATTRIBUTE);
            }
        } else {
            request.getSession(true).setAttribute(ATTRIBUTE, token.getToken());
        }
    }

    @Override
    public CsrfToken loadToken(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        return session != null && session.getAttribute(ATTRIBUTE) instanceof String value
                ? new DefaultCsrfToken(HEADER, PARAMETER, value)
                : null;
    }
}
