package org.hydrogen.web.security;

import java.util.List;
import java.util.Objects;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/**
 * A redeemed substitute Day Pass as Spring Security sees it. Its ONLY authority is {@code ROLE_SUB_PASS}, never
 * {@code ROLE_USER}: every route that needs {@code ROLE_USER} (all of Hydrogen except {@code /sub/console/**} and
 * sign-out) answers {@code 403} for a pass at the filter chain, whatever a controller would have done.
 */
public final class SubPassAuthentication extends AbstractAuthenticationToken {

    public static final String AUTHORITY = "ROLE_SUB_PASS";

    private final SubPassSession session;

    public SubPassAuthentication(SubPassSession session) {
        super(List.of(new SimpleGrantedAuthority(AUTHORITY)));
        this.session = Objects.requireNonNull(session, "session");
        setAuthenticated(true);
    }

    public SubPassSession session() {
        return session;
    }

    @Override
    public SubPassSession getPrincipal() {
        return session;
    }

    @Override
    public Object getCredentials() {
        return "";
    }

    /** {@code <district>:sub-pass:<pass id>}, also the session's principal index. */
    @Override
    public String getName() {
        return session.districtSlug() + ":sub-pass:" + session.passId();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SubPassAuthentication that && session.equals(that.session);
    }

    @Override
    public int hashCode() {
        return session.hashCode();
    }
}
