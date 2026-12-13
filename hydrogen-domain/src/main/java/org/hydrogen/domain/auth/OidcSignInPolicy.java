package org.hydrogen.domain.auth;

import java.util.Collection;
import java.util.Locale;
import java.util.Set;

/**
 * What an OIDC sign-in must show before Hydrogen accepts it.
 *
 * <ul>
 *   <li><b>Second factor.</b> When the provider row says {@code require_mfa_amr}, the ID token's {@code amr} claim
 *       (RFC 8176) must name a multi-factor or hardware-backed method. Otherwise the user still has to pass
 *       Hydrogen's own TOTP step. Google Workspace sends no {@code amr}, so its users always get the TOTP step when
 *       the district requires it.
 *   <li><b>Email domain.</b> When the row lists domains, the token's email must be in one of them.
 *   <li><b>Linking.</b> The first sign-in of an {@code (iss, sub)} pair is linked to the active user with the same
 *       email only if the provider vouches for the address: {@code email_verified} is true, or the district limited
 *       the provider to its own domains. Hydrogen never creates users at sign-in; the roster import does.
 * </ul>
 */
public final class OidcSignInPolicy {

    /** RFC 8176 values that on their own show more than a password. */
    static final Set<String> MULTI_FACTOR_AMR = Set.of("mfa", "mca", "otp", "hwk", "fido", "sc", "swk", "pop");

    private OidcSignInPolicy() {}

    public static boolean amrShowsMultiFactor(Collection<String> amr) {
        if (amr == null) {
            return false;
        }
        return amr.stream().anyMatch(v -> v != null && MULTI_FACTOR_AMR.contains(v.toLowerCase(Locale.ROOT)));
    }

    public static boolean emailDomainAllowed(DistrictOidcConfig config, String email) {
        if (config.allowedEmailDomains().isEmpty()) {
            return true;
        }
        if (email == null) {
            return false;
        }
        int at = email.lastIndexOf('@');
        return at > 0 && config.allowedEmailDomains().contains(email.substring(at + 1).trim().toLowerCase(Locale.ROOT));
    }

    public static boolean mayLinkByEmail(DistrictOidcConfig config, String email, Boolean emailVerified) {
        if (email == null || email.isBlank() || !emailDomainAllowed(config, email)) {
            return false;
        }
        return Boolean.TRUE.equals(emailVerified) || !config.allowedEmailDomains().isEmpty();
    }
}
