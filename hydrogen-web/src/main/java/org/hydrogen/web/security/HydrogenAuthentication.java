package org.hydrogen.web.security;

import java.util.List;
import java.util.Objects;
import org.hydrogen.domain.auth.AuthUser;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/**
 * A finished Hydrogen sign-in as Spring Security sees it. The principal is the {@link AuthUser}; there are no
 * credentials. Permissions come from the district's roles (a later task), so the only authority here is
 * {@code ROLE_USER}, plus {@code MFA} when a second factor was proved.
 */
public final class HydrogenAuthentication extends AbstractAuthenticationToken {

    private final AuthUser user;

    public HydrogenAuthentication(AuthUser user) {
        super(user.secondFactor()
                ? List.of(new SimpleGrantedAuthority("ROLE_USER"), new SimpleGrantedAuthority("MFA"))
                : List.of(new SimpleGrantedAuthority("ROLE_USER")));
        this.user = Objects.requireNonNull(user, "user");
        setAuthenticated(true);
    }

    public AuthUser user() {
        return user;
    }

    @Override
    public AuthUser getPrincipal() {
        return user;
    }

    @Override
    public Object getCredentials() {
        return "";
    }

    /** {@code <district>:<user id>}, also the session's principal index. */
    @Override
    public String getName() {
        return user.districtSlug() + ":" + user.userId();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof HydrogenAuthentication that && user.equals(that.user);
    }

    @Override
    public int hashCode() {
        return user.hashCode();
    }
}
