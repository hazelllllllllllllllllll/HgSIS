package org.hydrogen.domain.auth;

import java.sql.SQLException;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Finds the user a sign-in belongs to, in {@code dbo.users} and {@code dbo.auth_identities} of one district.
 *
 * <p>Only users whose {@code status} is {@code active} are ever returned, so a deactivated user cannot sign in by
 * any method. Like the other repositories it holds no tenant state: the caller passes the district's
 * {@link DataSource}.
 */
@Component
public class AuthIdentityRepository {

    private static final String USER_COLUMNS = "u.id, u.email, u.display_name";

    public Optional<DirectoryUser> findActiveUserById(DataSource ds, long userId) {
        return JdbcClient.create(ds)
                .sql("SELECT " + USER_COLUMNS + " FROM dbo.users u WHERE u.id = ? AND u.status = N'active'")
                .param(userId)
                .query(AuthIdentityRepository::user)
                .optional();
    }

    /** The email comparison follows the column's case-insensitive collation. */
    public Optional<DirectoryUser> findActiveUserByEmail(DataSource ds, String email) {
        if (email == null || email.isBlank()) {
            return Optional.empty();
        }
        return JdbcClient.create(ds)
                .sql("SELECT " + USER_COLUMNS + " FROM dbo.users u WHERE u.email = ? AND u.status = N'active'")
                .param(email.trim())
                .query(AuthIdentityRepository::user)
                .optional();
    }

    /** The user an identity provider's {@code (iss, sub)} pair was linked to, compared case-sensitively. */
    public Optional<DirectoryUser> findActiveUserByOidcSubject(DataSource ds, String issuer, String subject) {
        return JdbcClient.create(ds)
                .sql("SELECT " + USER_COLUMNS + " FROM dbo.auth_identities i JOIN dbo.users u ON u.id = i.user_id "
                        + "WHERE i.provider = N'oidc' AND i.issuer = ? AND i.subject = ? AND u.status = N'active'")
                .params(issuer, subject)
                .query(AuthIdentityRepository::user)
                .optional();
    }

    /** Whether the user has a {@code local} identity row, which marks a break-glass account. */
    public boolean hasLocalIdentity(DataSource ds, long userId) {
        return JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.auth_identities WHERE user_id = ? AND provider = N'local'")
                .param(userId)
                .query(Integer.class)
                .single() > 0;
    }

    /**
     * Whether the user is bound to OIDC or local break-glass authentication, or holds an active staff role
     * in a district that has OIDC enabled, or uses an email domain managed by an enabled OIDC provider.
     * Such accounts must never bypass OIDC/MFA or break-glass passwords via passwordless email OTP.
     */
    public boolean isEmailOtpForbidden(DataSource ds, long userId, String normalizedEmail) {
        JdbcClient db = JdbcClient.create(ds);
        Integer boundIdentity = db.sql("""
                        SELECT COUNT(*) FROM dbo.auth_identities
                         WHERE user_id = ? AND provider IN (N'oidc', N'local')
                        """)
                .param(userId)
                .query(Integer.class)
                .single();
        if (boundIdentity != null && boundIdentity > 0) {
            return true;
        }
        java.util.List<String> oidcDomainLists = db.sql("""
                        SELECT allowed_email_domains FROM dbo.district_oidc_configs WHERE enabled = 1
                        """)
                .query((row, n) -> row.getString(1))
                .list();
        if (oidcDomainLists.isEmpty()) {
            return false;
        }
        Integer staffRoles = db.sql("""
                        SELECT COUNT(*) FROM dbo.user_role_assignments
                         WHERE user_id = ? AND active = 1
                        """)
                .param(userId)
                .query(Integer.class)
                .single();
        if (staffRoles != null && staffRoles > 0) {
            return true;
        }
        int at = normalizedEmail.lastIndexOf('@');
        if (at > 0) {
            String domain = normalizedEmail.substring(at + 1).trim().toLowerCase(Locale.ROOT);
            for (String domains : oidcDomainLists) {
                if (domains == null || domains.isBlank()) {
                    continue;
                }
                for (String token : domains.split(",")) {
                    if (domain.equals(token.trim().toLowerCase(Locale.ROOT))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Links {@code (iss, sub)} to the user. A concurrent sign-in that linked the same pair first is not an error
     * (unique index {@code ux_auth_identities_subject}).
     */
    public void linkOidcSubject(DataSource ds, long userId, String issuer, String subject, String email) {
        Objects.requireNonNull(issuer, "issuer");
        Objects.requireNonNull(subject, "subject");
        try {
            JdbcClient.create(ds)
                    .sql("INSERT INTO dbo.auth_identities (user_id, provider, issuer, subject, email, last_sign_in_at) "
                            + "VALUES (?, N'oidc', ?, ?, ?, SYSUTCDATETIME())")
                    .params(userId, issuer, subject, email)
                    .update();
        } catch (DuplicateKeyException alreadyLinked) {
            // Another request linked it a moment ago; the caller looks the pair up again.
        }
    }

    /** Stamps {@code last_sign_in_at} on the identity used; an email-code sign-in creates its row the first time. */
    public void recordSignIn(DataSource ds, long userId, AuthMethod method, String issuer, String subject, String email) {
        JdbcClient db = JdbcClient.create(ds);
        switch (method) {
            case OIDC -> db.sql("UPDATE dbo.auth_identities SET last_sign_in_at = SYSUTCDATETIME(), updated_at = SYSUTCDATETIME() "
                            + "WHERE provider = N'oidc' AND issuer = ? AND subject = ?")
                    .params(issuer, subject)
                    .update();
            case BREAK_GLASS -> db.sql("UPDATE dbo.auth_identities SET last_sign_in_at = SYSUTCDATETIME(), updated_at = SYSUTCDATETIME() "
                            + "WHERE user_id = ? AND provider = N'local'")
                    .param(userId)
                    .update();
            case EMAIL_OTP -> db.sql("""
                            UPDATE dbo.auth_identities SET last_sign_in_at = SYSUTCDATETIME(), updated_at = SYSUTCDATETIME(), email = ?
                             WHERE user_id = ? AND provider = N'email_otp';
                            IF @@ROWCOUNT = 0
                                INSERT INTO dbo.auth_identities (user_id, provider, email, last_sign_in_at)
                                VALUES (?, N'email_otp', ?, SYSUTCDATETIME());
                            """)
                    .params(email, userId, userId, email)
                    .update();
            case PASSKEY -> db.sql("""
                            UPDATE dbo.auth_identities SET last_sign_in_at = SYSUTCDATETIME(), updated_at = SYSUTCDATETIME(), email = ?
                             WHERE user_id = ? AND provider = N'passkey';
                            IF @@ROWCOUNT = 0
                                INSERT INTO dbo.auth_identities (user_id, provider, email, last_sign_in_at)
                                VALUES (?, N'passkey', ?, SYSUTCDATETIME());
                            """)
                    .params(email, userId, userId, email)
                    .update();
        }
    }

    static String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    private static DirectoryUser user(java.sql.ResultSet row, int n) throws SQLException {
        return new DirectoryUser(row.getLong(1), row.getString(2), row.getString(3));
    }
}
