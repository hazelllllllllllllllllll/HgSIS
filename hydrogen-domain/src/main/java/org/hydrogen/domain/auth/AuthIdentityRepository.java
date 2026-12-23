package org.hydrogen.domain.auth;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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

    /**
     * Baseline privileged / Tier-3 role keys that require multi-factor authentication on Email OTP sign-in
     * (unioned with {@code dbo.district_passkey_policies.privileged_role_keys}).
     */
    public static final Set<String> DEFAULT_PRIVILEGED_ROLE_KEYS = Set.of(
            "district_admin",
            "data_admin",
            "school_nurse",
            "sped_director",
            "counselor",
            "food_service_director",
            "bookkeeper",
            "student_stability_liaison");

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

    /**
     * The user a SAML 2.0 identity provider's {@code (idpEntityId, nameId)} pair was linked to, compared
     * case-sensitively.
     */
    public Optional<DirectoryUser> findActiveUserBySamlSubject(DataSource ds, String idpEntityId, String nameId) {
        if (idpEntityId == null || idpEntityId.isBlank() || nameId == null || nameId.isBlank()) {
            return Optional.empty();
        }
        return JdbcClient.create(ds)
                .sql("SELECT " + USER_COLUMNS + " FROM dbo.auth_identities i JOIN dbo.users u ON u.id = i.user_id "
                        + "WHERE i.provider = N'saml' AND i.issuer = ? AND i.subject = ? AND u.status = N'active'")
                .params(idpEntityId, nameId)
                .query(AuthIdentityRepository::user)
                .optional();
    }

    /**
     * Finds an active user by district SIS identifier for K-12 SSO matching (students without email, or
     * staff matched by employee number / PIC):
     * <ol>
     *   <li>Active student linked via enabled {@code dbo.student_portal_accounts} matching
     *       {@code dbo.students.sis_id} or {@code dbo.students.state_student_id};</li>
     *   <li>Active staff linked via {@code dbo.staff_profiles} matching {@code employee_number} or {@code pic};</li>
     *   <li>Direct {@code dbo.users} match on {@code state_staff_id} or {@code edlink_id}.</li>
     * </ol>
     */
    public Optional<DirectoryUser> findActiveUserBySisId(DataSource ds, String sisId) {
        Objects.requireNonNull(ds, "ds");
        if (sisId == null || sisId.isBlank()) {
            return Optional.empty();
        }
        String trimmed = sisId.trim();
        JdbcClient db = JdbcClient.create(ds);

        Integer hasStudentPortal = db.sql("""
                        SELECT CASE WHEN OBJECT_ID(N'dbo.student_portal_accounts', N'U') IS NOT NULL
                                    THEN 1 ELSE 0 END
                        """)
                .query(Integer.class)
                .single();
        if (hasStudentPortal != null && hasStudentPortal == 1) {
            Optional<DirectoryUser> studentUser = db.sql("""
                            SELECT TOP 1 u.id, u.email, u.display_name
                              FROM dbo.student_portal_accounts AS spa
                              JOIN dbo.students AS s ON s.id = spa.student_id
                              JOIN dbo.users AS u ON u.id = spa.user_id
                             WHERE spa.enabled = 1
                               AND s.status = N'active'
                               AND u.status = N'active'
                               AND (s.sis_id = ? OR s.state_student_id = ?)
                             ORDER BY u.id ASC
                            """)
                    .params(trimmed, trimmed)
                    .query(AuthIdentityRepository::user)
                    .optional();
            if (studentUser.isPresent()) {
                return studentUser;
            }
        }

        Integer hasStaffProfiles = db.sql("""
                        SELECT CASE WHEN OBJECT_ID(N'dbo.staff_profiles', N'U') IS NOT NULL
                                    THEN 1 ELSE 0 END
                        """)
                .query(Integer.class)
                .single();
        if (hasStaffProfiles != null && hasStaffProfiles == 1) {
            Optional<DirectoryUser> staffUser = db.sql("""
                            SELECT TOP 1 u.id, u.email, u.display_name
                              FROM dbo.staff_profiles AS sp
                              JOIN dbo.users AS u ON u.id = sp.user_id
                             WHERE u.status = N'active'
                               AND sp.employment_status IN (N'active', N'contracted')
                               AND (sp.employee_number = ? OR sp.pic = ?)
                             ORDER BY u.id ASC
                            """)
                    .params(trimmed, trimmed)
                    .query(AuthIdentityRepository::user)
                    .optional();
            if (staffUser.isPresent()) {
                return staffUser;
            }
        }

        return db.sql("""
                        SELECT TOP 1 u.id, u.email, u.display_name
                          FROM dbo.users AS u
                         WHERE u.status = N'active'
                           AND (u.state_staff_id = ? OR u.edlink_id = ?)
                         ORDER BY u.id ASC
                        """)
                .params(trimmed, trimmed)
                .query(AuthIdentityRepository::user)
                .optional();
    }

    /**
     * Returns {@code true} when {@code userId} is linked to an enabled {@code dbo.student_portal_accounts} row
     * and holds no active staff role assignment.
     */
    public boolean isStudentPortalOnlyUser(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return false;
        }
        JdbcClient db = JdbcClient.create(ds);
        Integer hasStudentPortal = db.sql("""
                        SELECT CASE WHEN OBJECT_ID(N'dbo.student_portal_accounts', N'U') IS NOT NULL
                                    THEN 1 ELSE 0 END
                        """)
                .query(Integer.class)
                .single();
        if (hasStudentPortal == null || hasStudentPortal == 0) {
            return false;
        }
        Integer linkedStudent = db.sql("""
                        SELECT COUNT(*)
                          FROM dbo.student_portal_accounts
                         WHERE user_id = ? AND enabled = 1
                        """)
                .param(userId)
                .query(Integer.class)
                .single();
        if (linkedStudent == null || linkedStudent == 0) {
            return false;
        }
        Integer staffRoles = db.sql("""
                        SELECT COUNT(*)
                          FROM dbo.user_role_assignments
                         WHERE user_id = ?
                           AND active = 1
                           AND (ended_at IS NULL OR ended_at > SYSUTCDATETIME())
                        """)
                .param(userId)
                .query(Integer.class)
                .single();
        return staffRoles == null || staffRoles == 0;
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
     * Whether the user is bound to OIDC, SAML, or local break-glass authentication, or holds an active staff role
     * in a district that has OIDC or SAML enabled, or uses an email domain managed by an enabled OIDC or SAML
     * provider. Such accounts must never bypass SSO/MFA or break-glass passwords via passwordless email OTP.
     */
    public boolean isEmailOtpForbidden(DataSource ds, long userId, String normalizedEmail) {
        JdbcClient db = JdbcClient.create(ds);
        Integer boundIdentity = db.sql("""
                        SELECT COUNT(*) FROM dbo.auth_identities
                         WHERE user_id = ? AND provider IN (N'oidc', N'saml', N'local')
                        """)
                .param(userId)
                .query(Integer.class)
                .single();
        if (boundIdentity != null && boundIdentity > 0) {
            return true;
        }
        List<String> managedDomainLists = new ArrayList<>(db.sql("""
                        SELECT allowed_email_domains FROM dbo.district_oidc_configs WHERE enabled = 1
                        """)
                .query((row, n) -> row.getString(1))
                .list());
        Integer hasSamlTable = db.sql("""
                        SELECT CASE WHEN OBJECT_ID(N'dbo.saml_identity_providers', N'U') IS NOT NULL
                                    THEN 1 ELSE 0 END
                        """)
                .query(Integer.class)
                .single();
        if (hasSamlTable != null && hasSamlTable == 1) {
            managedDomainLists.addAll(db.sql("""
                            SELECT allowed_email_domains FROM dbo.saml_identity_providers WHERE enabled = 1
                            """)
                    .query((row, n) -> row.getString(1))
                    .list());
        }
        if (managedDomainLists.isEmpty()) {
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
        int at = normalizedEmail == null ? -1 : normalizedEmail.lastIndexOf('@');
        if (at > 0) {
            String domain = normalizedEmail.substring(at + 1).trim().toLowerCase(Locale.ROOT);
            for (String domains : managedDomainLists) {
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
     * Whether district policy requires multi-factor authentication for privileged / Tier-3 roles
     * ({@code dbo.district_passkey_policies.require_mfa_for_privileged}, defaulting to {@code true}
     * fail-closed when the column or singleton row is absent).
     */
    public boolean isRequireMfaForPrivileged(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient db = JdbcClient.create(ds);
        Integer hasCol = db.sql("""
                        SELECT CASE WHEN COL_LENGTH(N'dbo.district_passkey_policies', N'require_mfa_for_privileged') IS NOT NULL
                                    THEN 1 ELSE 0 END
                        """)
                .query(Integer.class)
                .single();
        if (hasCol == null || hasCol == 0) {
            return true;
        }
        return db.sql("SELECT require_mfa_for_privileged FROM dbo.district_passkey_policies WHERE id = 1")
                .query(Boolean.class)
                .optional()
                .orElse(Boolean.TRUE);
    }

    /**
     * Whether {@code userId} holds any active, non-ended privileged or Tier-3 role listed in
     * {@code dbo.district_passkey_policies.privileged_role_keys} or {@link #DEFAULT_PRIVILEGED_ROLE_KEYS}.
     */
    public boolean isPrivilegedUser(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return false;
        }
        JdbcClient db = JdbcClient.create(ds);
        List<String> activeRoles = db.sql("""
                        SELECT DISTINCT r.role_key
                          FROM dbo.user_role_assignments AS a
                          JOIN dbo.roles AS r ON r.id = a.role_id
                         WHERE a.user_id = ?
                           AND a.active = 1
                           AND (a.ended_at IS NULL OR a.ended_at > SYSUTCDATETIME())
                        """)
                .param(userId)
                .query(String.class)
                .list();
        if (activeRoles.isEmpty()) {
            return false;
        }
        Set<String> privilegedKeys = new LinkedHashSet<>(DEFAULT_PRIVILEGED_ROLE_KEYS);
        Integer hasPolicyTable = db.sql("""
                        SELECT CASE WHEN OBJECT_ID(N'dbo.district_passkey_policies', N'U') IS NOT NULL
                                    THEN 1 ELSE 0 END
                        """)
                .query(Integer.class)
                .single();
        if (hasPolicyTable != null && hasPolicyTable == 1) {
            db.sql("SELECT privileged_role_keys FROM dbo.district_passkey_policies WHERE id = 1")
                    .query(String.class)
                    .optional()
                    .ifPresent(csv -> {
                        if (csv != null) {
                            for (String token : csv.split(",")) {
                                String cleaned = token.trim().toLowerCase(Locale.ROOT);
                                if (!cleaned.isEmpty()) {
                                    privilegedKeys.add(cleaned);
                                }
                            }
                        }
                    });
        }
        for (String role : activeRoles) {
            if (role != null && privilegedKeys.contains(role.trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** Whether {@code userId} has at least one active (non-revoked) WebAuthn / FIDO2 passkey. */
    public boolean hasActivePasskey(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return false;
        }
        JdbcClient db = JdbcClient.create(ds);
        Integer hasPasskeyTable = db.sql("""
                        SELECT CASE WHEN OBJECT_ID(N'dbo.user_passkeys', N'U') IS NOT NULL
                                    THEN 1 ELSE 0 END
                        """)
                .query(Integer.class)
                .single();
        if (hasPasskeyTable == null || hasPasskeyTable == 0) {
            return false;
        }
        Integer count = db.sql("SELECT COUNT(*) FROM dbo.user_passkeys WHERE user_id = ? AND revoked_at IS NULL")
                .param(userId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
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

    /**
     * Links a SAML 2.0 {@code (idpEntityId, nameId)} pair to the user. A concurrent sign-in that linked the same
     * pair first is not an error (unique index {@code ux_auth_identities_subject}).
     */
    public void linkSamlSubject(DataSource ds, long userId, String idpEntityId, String nameId, String email) {
        Objects.requireNonNull(idpEntityId, "idpEntityId");
        Objects.requireNonNull(nameId, "nameId");
        try {
            JdbcClient.create(ds)
                    .sql("INSERT INTO dbo.auth_identities (user_id, provider, issuer, subject, email, last_sign_in_at) "
                            + "VALUES (?, N'saml', ?, ?, ?, SYSUTCDATETIME())")
                    .params(userId, idpEntityId, nameId, email)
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
            case SAML -> db.sql("UPDATE dbo.auth_identities SET last_sign_in_at = SYSUTCDATETIME(), updated_at = SYSUTCDATETIME() "
                            + "WHERE provider = N'saml' AND issuer = ? AND subject = ?")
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
