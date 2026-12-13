package org.hydrogen.domain.auth;

import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * The local break-glass sign-in, for when the district's identity provider is down or misconfigured.
 *
 * <p>A break-glass account must have all of: a password hash from {@link BreakGlassCredentials} (held outside the
 * district database, see the report), a {@code local} row in {@code dbo.auth_identities}, an active user, and a
 * confirmed TOTP authenticator. The password is only the first step: the caller must then ask for a TOTP or
 * recovery code. Every refusal looks the same, and an unknown address still costs a full password hash, so the
 * answer does not reveal which accounts exist.
 */
public final class BreakGlassAuthService {

    /** Checks a password against a stored hash (Argon2id or BCrypt, in Spring Security's {@code {id}} format). */
    @FunctionalInterface
    public interface PasswordVerifier {

        /**
         * @param encodedHash the stored hash, or null when the account has none; then spend the same time as a real
         *     check and return false
         */
        boolean matches(String rawPassword, String encodedHash);
    }

    /** Where break-glass password hashes are kept. */
    @FunctionalInterface
    public interface BreakGlassCredentials {

        /** @param email lowercased and trimmed */
        Optional<String> passwordHash(String districtSlug, String email);
    }

    private final BreakGlassCredentials credentials;
    private final PasswordVerifier passwords;
    private final AuthIdentityRepository identities;
    private final TotpService totp;

    public BreakGlassAuthService(BreakGlassCredentials credentials, PasswordVerifier passwords,
            AuthIdentityRepository identities, TotpService totp) {
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.passwords = Objects.requireNonNull(passwords, "passwords");
        this.identities = Objects.requireNonNull(identities, "identities");
        this.totp = Objects.requireNonNull(totp, "totp");
    }

    /** @return the user whose password this is, who must still pass TOTP; empty for every kind of refusal */
    public Optional<DirectoryUser> checkPassword(DataSource ds, String districtSlug, String email, String password) {
        String address = EmailOtpService.normalize(email);
        String hash = address.isEmpty() ? null : credentials.passwordHash(districtSlug, address).orElse(null);
        boolean passwordOk = passwords.matches(password == null ? "" : password, hash) && hash != null;
        if (!passwordOk) {
            return Optional.empty();
        }
        return identities.findActiveUserByEmail(ds, address)
                .filter(user -> identities.hasLocalIdentity(ds, user.id()))
                .filter(user -> totp.hasConfirmed(ds, user.id()));
    }
}
