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

    /** Explicit multi-factor RFC 8176 values that by themselves prove 2FA occurred. */
    static final Set<String> EXPLICIT_MULTI_FACTOR_AMR = Set.of("mfa", "mca");

    /** Distinct single-factor classes; two or more together constitute multi-factor authentication. */
    static final Set<String> KNOWLEDGE_FACTORS = Set.of("pwd", "pin", "kba");
    static final Set<String> POSSESSION_FACTORS = Set.of("otp", "hwk", "fido", "sc", "swk", "pop", "sms", "tel");
    static final Set<String> INHERENCE_FACTORS = Set.of("bio", "fpt", "face", "iris", "retina", "vbm", "geo");

    private OidcSignInPolicy() {}

    public static boolean amrShowsMultiFactor(Collection<String> amr) {
        if (amr == null || amr.isEmpty()) {
            return false;
        }
        boolean hasKnowledge = false;
        boolean hasPossession = false;
        boolean hasInherence = false;
        for (String raw : amr) {
            if (raw == null) {
                continue;
            }
            String v = raw.toLowerCase(Locale.ROOT);
            if (EXPLICIT_MULTI_FACTOR_AMR.contains(v)) {
                return true;
            }
            if (KNOWLEDGE_FACTORS.contains(v)) {
                hasKnowledge = true;
            } else if (POSSESSION_FACTORS.contains(v)) {
                hasPossession = true;
            } else if (INHERENCE_FACTORS.contains(v)) {
                hasInherence = true;
            }
        }
        int factorClasses = (hasKnowledge ? 1 : 0) + (hasPossession ? 1 : 0) + (hasInherence ? 1 : 0);
        return factorClasses >= 2;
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
        // Never link an account when the identity provider explicitly reports email_verified = false.
        if (Boolean.FALSE.equals(emailVerified)) {
            return false;
        }
        return Boolean.TRUE.equals(emailVerified) || !config.allowedEmailDomains().isEmpty();
    }
}
