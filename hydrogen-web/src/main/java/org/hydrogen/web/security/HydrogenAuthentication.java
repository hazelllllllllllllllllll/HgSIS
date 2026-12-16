package org.hydrogen.web.security;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.auth.ImpersonationState;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/**
 * A finished Hydrogen sign-in as Spring Security sees it. The principal is the {@link AuthUser} (the effective
 * user when admin impersonation is active); there are no credentials. Permissions come from the district's roles,
 * so the only authority here is {@code ROLE_USER}, plus {@code MFA} when a second factor was proved.
 */
public final class HydrogenAuthentication extends AbstractAuthenticationToken {

    private final AuthUser user;
    private final ImpersonationState impersonation;

    public HydrogenAuthentication(AuthUser user) {
        this(user, null);
    }

    public HydrogenAuthentication(AuthUser effectiveUser, ImpersonationState impersonation) {
        super(effectiveUser.secondFactor()
                ? List.of(new SimpleGrantedAuthority("ROLE_USER"), new SimpleGrantedAuthority("MFA"))
                : List.of(new SimpleGrantedAuthority("ROLE_USER")));
        this.user = Objects.requireNonNull(effectiveUser, "user");
        this.impersonation = impersonation;
        setAuthenticated(true);
    }

    public AuthUser user() {
        return user;
    }

    /** Active impersonation state when an administrator is viewing as another user, or empty otherwise. */
    public Optional<ImpersonationState> impersonation() {
        return Optional.ofNullable(impersonation);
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
        return other instanceof HydrogenAuthentication that
                && user.equals(that.user)
                && Objects.equals(impersonation, that.impersonation);
    }

    @Override
    public int hashCode() {
        return Objects.hash(user, impersonation);
    }
}
