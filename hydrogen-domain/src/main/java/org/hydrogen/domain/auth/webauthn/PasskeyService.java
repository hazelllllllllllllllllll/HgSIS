package org.hydrogen.domain.auth.webauthn;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.auth.AuthIdentityRepository;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.auth.DirectoryUser;
import org.hydrogen.domain.auth.TotpService;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

/**
 * Domain orchestrator for WebAuthn / FIDO2 passkeys and hardware security keys in one district database.
 *
 * <p>Stateless: every method takes the district's {@link DataSource}. All credential and policy mutations run on
 * {@link ActorContextConnection} so {@code dbo.record_changes} captures the acting user id while never storing raw
 * public-key blobs or challenge bytes. Challenges are issued with a 5-minute TTL and consumed atomically via a single
 * SQL Server {@code UPDATE ... OUTPUT} statement to prevent cross-node replay races.
 */
public final class PasskeyService {

    public static final String PERMISSION_PASSKEYS_MANAGE = "security.passkeys_manage";
    public static final Duration CHALLENGE_TTL = Duration.ofMinutes(5);
    public static final int CEREMONY_TIMEOUT_MS = 300_000;
    public static final int MAX_LABEL_LENGTH = 100;

    private static final String DEFAULT_PRIVILEGED_ROLES =
            "district_admin,data_admin,school_nurse,sped_director,bookkeeper,counselor,food_service_director,student_stability_liaison";
    private static final String CEREMONY_REGISTRATION = "registration";
    private static final String CEREMONY_AUTHENTICATION = "authentication";
    private static final String CEREMONY_STEP_UP = "step_up";

    private final AuthSecrets secrets;
    private final AuthIdentityRepository identities;
    private final TotpService totp;
    private final WebAuthnVerifier verifier;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public PasskeyService(
            AuthSecrets secrets,
            AuthIdentityRepository identities,
            TotpService totp,
            WebAuthnVerifier verifier,
            Clock clock) {
        this.secrets = Objects.requireNonNull(secrets, "secrets");
        this.identities = Objects.requireNonNull(identities, "identities");
        this.totp = Objects.requireNonNull(totp, "totp");
        this.verifier = Objects.requireNonNull(verifier, "verifier");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ---- public data models -----------------------------------------------------------------------------

    public record CredentialDescriptor(String id, List<String> transports) {}

    public record RegistrationOptions(
            String challenge,
            String rpId,
            String rpName,
            String userHandle,
            String userName,
            String userDisplayName,
            int timeoutMs,
            String userVerification,
            String authenticatorAttachment,
            List<CredentialDescriptor> excludeCredentials) {}

    public record AssertionOptions(
            String challenge,
            String rpId,
            int timeoutMs,
            String userVerification,
            List<CredentialDescriptor> allowCredentials) {}

    public record AuthenticationResult(
            DirectoryUser user,
            long passkeyId,
            boolean secondFactorVerified,
            boolean requiresStepUp,
            boolean mayEnrolTotp) {}

    public record PasskeyRow(
            long id,
            long userId,
            String rpId,
            String credentialIdB64Url,
            int coseAlgorithm,
            long signCount,
            Instant cloneSuspectedAt,
            List<String> transports,
            String aaguid,
            boolean backupEligible,
            boolean backupState,
            boolean userVerifiedCapable,
            String label,
            Instant createdAt,
            Instant lastUsedAt,
            Instant revokedAt,
            Long revokedByUserId,
            String revokedByDisplayName,
            String revocationReason,
            byte[] rowVersion) {

        public boolean active() {
            return revokedAt == null;
        }

        public boolean cloneSuspected() {
            return cloneSuspectedAt != null;
        }
    }

    public record DistrictPasskeyRow(
            long id,
            long userId,
            String userDisplayName,
            String userEmail,
            String rpId,
            String label,
            boolean backupEligible,
            boolean backupState,
            boolean userVerifiedCapable,
            Instant createdAt,
            Instant lastUsedAt,
            Instant cloneSuspectedAt,
            Instant revokedAt,
            String revokedByDisplayName,
            String revocationReason) {

        public boolean active() {
            return revokedAt == null;
        }

        public boolean cloneSuspected() {
            return cloneSuspectedAt != null;
        }
    }

    public record AuthEventRow(
            long id,
            Long userId,
            Long actorUserId,
            Long passkeyId,
            String authMethod,
            String eventType,
            String outcome,
            String rpId,
            Boolean userVerified,
            Boolean backupState,
            String detailSummary,
            Instant createdAt) {}

    public record DistrictPasskeyPolicy(
            boolean enabled,
            boolean requireUvForPrivileged,
            boolean requireUvForAllStaff,
            boolean hardwareOnlyForDistrictAdmin,
            boolean allowPortalPasskeys,
            int maxPasskeysPerUser,
            String privilegedRoleKeys,
            byte[] rowVersion) {

        public Set<String> privilegedRoleKeySet() {
            Set<String> keys = new LinkedHashSet<>();
            if (privilegedRoleKeys != null) {
                for (String token : privilegedRoleKeys.split(",")) {
                    String trimmed = token.trim().toLowerCase(Locale.ROOT);
                    if (!trimmed.isEmpty()) {
                        keys.add(trimmed);
                    }
                }
            }
            return Set.copyOf(keys);
        }
    }

    public record PolicyUpdate(
            boolean enabled,
            boolean requireUvForPrivileged,
            boolean requireUvForAllStaff,
            boolean hardwareOnlyForDistrictAdmin,
            boolean allowPortalPasskeys,
            int maxPasskeysPerUser,
            byte[] expectedRowVersion) {}

    public record DistrictPasskeySummary(
            int activePasskeys,
            int hardwareBoundPasskeys,
            int usersProtected,
            int cloneAlertsLast30Days) {}

    // ---- policy & access checks -------------------------------------------------------------------------

    public DistrictPasskeyPolicy loadPolicy(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT enabled, require_uv_for_privileged, require_uv_for_all_staff,
                               hardware_only_for_district_admin, allow_portal_passkeys,
                               max_passkeys_per_user, privileged_role_keys, row_version
                          FROM dbo.district_passkey_policies
                         WHERE id = 1
                        """)
                .query((rs, n) -> new DistrictPasskeyPolicy(
                        rs.getBoolean("enabled"),
                        rs.getBoolean("require_uv_for_privileged"),
                        rs.getBoolean("require_uv_for_all_staff"),
                        rs.getBoolean("hardware_only_for_district_admin"),
                        rs.getBoolean("allow_portal_passkeys"),
                        rs.getInt("max_passkeys_per_user"),
                        rs.getString("privileged_role_keys"),
                        rs.getBytes("row_version")))
                .optional()
                .orElseGet(() -> new DistrictPasskeyPolicy(
                        true, true, false, true, true, 10, DEFAULT_PRIVILEGED_ROLES, new byte[0]));
    }

    public boolean isEnabledForDistrict(DataSource ds) {
        return loadPolicy(ds).enabled();
    }

    public boolean canManageDistrictPasskeys(DataSource ds, long userId) {
        Integer count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                          FROM dbo.user_role_assignments a
                          JOIN dbo.role_permissions rp ON rp.role_id = a.role_id
                         WHERE a.user_id = ?
                           AND a.active = 1
                           AND rp.permission_key = ?
                        """)
                .params(userId, PERMISSION_PASSKEYS_MANAGE)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    public Set<String> activeRoleKeys(DataSource ds, long userId) {
        List<String> keys = JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT r.role_key
                          FROM dbo.user_role_assignments a
                          JOIN dbo.roles r ON r.id = a.role_id
                         WHERE a.user_id = ?
                           AND a.active = 1
                        """)
                .param(userId)
                .query(String.class)
                .list();
        Set<String> normalized = new LinkedHashSet<>();
        for (String key : keys) {
            if (key != null && !key.isBlank()) {
                normalized.add(key.trim().toLowerCase(Locale.ROOT));
            }
        }
        return Set.copyOf(normalized);
    }

    public boolean isHardwareKeyRequiredForUser(DataSource ds, long userId) {
        DistrictPasskeyPolicy policy = loadPolicy(ds);
        return policy.hardwareOnlyForDistrictAdmin() && activeRoleKeys(ds, userId).contains("district_admin");
    }

    public boolean isPasskeyEnrollmentAllowedForUser(DataSource ds, long userId) {
        DistrictPasskeyPolicy policy = loadPolicy(ds);
        if (!policy.enabled()) {
            return false;
        }
        Set<String> roles = activeRoleKeys(ds, userId);
        return !roles.isEmpty() || policy.allowPortalPasskeys();
    }

    public boolean hasActivePasskey(DataSource ds, long userId) {
        Integer count = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.user_passkeys WHERE user_id = ? AND revoked_at IS NULL")
                .param(userId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    public int unusedRecoveryCodeCount(DataSource ds, long userId) {
        Integer count = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.recovery_codes WHERE user_id = ? AND used_at IS NULL")
                .param(userId)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    /** Deterministic, per-district, opaque 32-byte {@code user.id} handle containing zero PII. */
    public byte[] userHandleBytes(String districtSlug, long userId) {
        return secrets.keyedHash("webauthn_user_handle|" + districtSlug, Long.toString(userId));
    }

    public String userHandleB64Url(String districtSlug, long userId) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(userHandleBytes(districtSlug, userId));
    }

    // ---- registration ceremony --------------------------------------------------------------------------

    public RegistrationOptions beginRegistration(
            DataSource ds,
            String districtSlug,
            String districtDisplayName,
            long userId,
            String rpId,
            String origin,
            String clientIp) {
        DirectoryUser user = identities.findActiveUserById(ds, userId)
                .orElseThrow(() -> new WebAuthnException(WebAuthnException.Reason.FORBIDDEN, "Account is not active."));
        DistrictPasskeyPolicy policy = loadPolicy(ds);
        if (!policy.enabled()) {
            throw new WebAuthnException(WebAuthnException.Reason.POLICY_VIOLATION, "Passkeys are disabled for this district.");
        }
        Set<String> roleKeys = activeRoleKeys(ds, userId);
        if (roleKeys.isEmpty() && !policy.allowPortalPasskeys()) {
            throw new WebAuthnException(WebAuthnException.Reason.FORBIDDEN,
                    "Passkey enrollment is currently turned off for portal accounts.");
        }

        List<CredentialDescriptor> existing = listActiveCredentialDescriptors(ds, userId, null);
        if (existing.size() >= policy.maxPasskeysPerUser()) {
            throw new WebAuthnException(WebAuthnException.Reason.LIMIT_EXCEEDED,
                    "You have reached the district limit of " + policy.maxPasskeysPerUser() + " active passkeys.");
        }

        boolean isDistrictAdmin = roleKeys.contains("district_admin");
        boolean uvRequired = (policy.hardwareOnlyForDistrictAdmin() && isDistrictAdmin)
                || (policy.requireUvForPrivileged() && hasAny(roleKeys, policy.privilegedRoleKeySet()))
                || (policy.requireUvForAllStaff() && !roleKeys.isEmpty());
        String uv = uvRequired ? "required" : "preferred";
        String attachment = (policy.hardwareOnlyForDistrictAdmin() && isDistrictAdmin) ? "cross-platform" : null;

        String challenge = issueChallenge(ds, districtSlug, CEREMONY_REGISTRATION, userId, rpId, origin, uv, clientIp);

        return new RegistrationOptions(
                challenge,
                rpId,
                districtDisplayName == null || districtDisplayName.isBlank() ? "District Portal" : districtDisplayName,
                userHandleB64Url(districtSlug, userId),
                user.email(),
                user.displayName(),
                CEREMONY_TIMEOUT_MS,
                uv,
                attachment,
                existing);
    }

    public PasskeyRow completeRegistration(
            DataSource ds,
            String districtSlug,
            long userId,
            String requestedLabel,
            byte[] clientDataJson,
            byte[] attestationObject,
            byte[] claimedCredentialId,
            List<String> transports,
            String expectedRpId,
            String expectedOrigin,
            String clientIp) {
        identities.findActiveUserById(ds, userId)
                .orElseThrow(() -> new WebAuthnException(WebAuthnException.Reason.FORBIDDEN, "Account is not active."));
        DistrictPasskeyPolicy policy = loadPolicy(ds);
        if (!policy.enabled()) {
            throw new WebAuthnException(WebAuthnException.Reason.POLICY_VIOLATION, "Passkeys are disabled for this district.");
        }
        Set<String> roleKeys = activeRoleKeys(ds, userId);
        if (roleKeys.isEmpty() && !policy.allowPortalPasskeys()) {
            throw new WebAuthnException(WebAuthnException.Reason.FORBIDDEN,
                    "Passkey enrollment is currently turned off for portal accounts.");
        }

        String challengeStr = verifier.extractChallenge(clientDataJson);
        ConsumedChallenge consumed = consumeChallenge(ds, districtSlug, challengeStr, CEREMONY_REGISTRATION, userId);
        verifyChallengeBinding(consumed, expectedRpId, expectedOrigin);

        WebAuthnVerifier.VerifiedRegistration verified = verifier.verifyRegistration(
                new WebAuthnVerifier.RegistrationInput(clientDataJson, attestationObject, claimedCredentialId, transports),
                new WebAuthnVerifier.ExpectedChallenge(challengeStr, consumed.rpId(), consumed.origin(), consumed.userVerification()));

        if (policy.hardwareOnlyForDistrictAdmin() && roleKeys.contains("district_admin") && verified.backupEligible()) {
            throw new WebAuthnException(WebAuthnException.Reason.POLICY_VIOLATION,
                    "District policy requires a non-synced hardware security key for district administrators.");
        }

        int activeCount = listActiveCredentialDescriptors(ds, userId, null).size();
        if (activeCount >= policy.maxPasskeysPerUser()) {
            throw new WebAuthnException(WebAuthnException.Reason.LIMIT_EXCEEDED,
                    "You have reached the district limit of " + policy.maxPasskeysPerUser() + " active passkeys.");
        }

        String label = cleanLabel(requestedLabel, verified.aaguid(), verified.backupEligible());
        String transportsCsv = verified.transports().isEmpty() ? null : String.join(",", verified.transports());

        long insertedId = inTransaction(ds, userId, jdbc -> {
            KeyHolder keys = new GeneratedKeyHolder();
            try {
                jdbc.sql("""
                                INSERT INTO dbo.user_passkeys (
                                    user_id, rp_id, credential_id, credential_id_b64url, credential_id_hash,
                                    public_key_cose, cose_algorithm, sign_count, transports_csv, aaguid,
                                    backup_eligible, backup_state, user_verified_capable, label
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(
                                userId,
                                consumed.rpId(),
                                verified.credentialId(),
                                verified.credentialIdB64Url(),
                                verified.credentialIdHash(),
                                verified.publicKeyCose(),
                                verified.coseAlgorithm(),
                                verified.signCount(),
                                transportsCsv,
                                verified.aaguid(),
                                verified.backupEligible(),
                                verified.backupState(),
                                verified.userVerified(),
                                label)
                        .update(keys);
            } catch (DuplicateKeyException dup) {
                throw new WebAuthnException(WebAuthnException.Reason.DUPLICATE_CREDENTIAL,
                        "This passkey is already registered.", dup);
            }
            long id = Objects.requireNonNull(keys.getKey(), "inserted passkey id").longValue();
            insertAuthEvent(jdbc, userId, userId, id, "passkey", "passkey_registered", "succeeded",
                    consumed.rpId(), verified.userVerified(), verified.backupState(), clientIp, label);
            return id;
        });

        return findPasskeyById(ds, insertedId)
                .orElseThrow(() -> new IllegalStateException("Inserted passkey disappeared: " + insertedId));
    }

    // ---- primary authentication ceremony ----------------------------------------------------------------

    public AssertionOptions beginAuthentication(
            DataSource ds,
            String districtSlug,
            String rpId,
            String origin,
            String clientIp) {
        DistrictPasskeyPolicy policy = loadPolicy(ds);
        if (!policy.enabled()) {
            throw new WebAuthnException(WebAuthnException.Reason.POLICY_VIOLATION, "Passkeys are disabled for this district.");
        }
        String challenge = issueChallenge(
                ds, districtSlug, CEREMONY_AUTHENTICATION, null, rpId, origin, "preferred", clientIp);
        return new AssertionOptions(challenge, rpId, CEREMONY_TIMEOUT_MS, "preferred", List.of());
    }

    public AuthenticationResult completeAuthentication(
            DataSource ds,
            String districtSlug,
            byte[] credentialId,
            byte[] clientDataJson,
            byte[] authenticatorData,
            byte[] signature,
            byte[] userHandle,
            String expectedRpId,
            String expectedOrigin,
            String clientIp) {
        DistrictPasskeyPolicy policy = loadPolicy(ds);
        if (!policy.enabled()) {
            throw new WebAuthnException(WebAuthnException.Reason.POLICY_VIOLATION, "Passkeys are disabled for this district.");
        }
        if (credentialId == null || credentialId.length == 0 || credentialId.length > 1023) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "Invalid credential id");
        }

        String challengeStr = verifier.extractChallenge(clientDataJson);
        ConsumedChallenge consumed = consumeChallenge(ds, districtSlug, challengeStr, CEREMONY_AUTHENTICATION, null);
        verifyChallengeBinding(consumed, expectedRpId, expectedOrigin);

        JdbcClient db = JdbcClient.create(ds);
        Optional<CredentialLookup> found = lookupActiveCredential(db, WebAuthnVerifier.sha256(credentialId));
        if (found.isEmpty()) {
            insertAuthEvent(db, null, null, null, "passkey", "passkey_sign_in_failed", "failed",
                    consumed.rpId(), null, null, clientIp, "credential_not_found_or_inactive");
            throw new WebAuthnException(WebAuthnException.Reason.CREDENTIAL_NOT_FOUND, "Credential not found or inactive");
        }
        CredentialLookup cred = found.get();
        if (!MessageDigest.isEqual(cred.credentialId(), credentialId)
                || !cred.rpId().equalsIgnoreCase(consumed.rpId())) {
            insertAuthEvent(db, cred.user().id(), null, cred.id(), "passkey", "passkey_sign_in_failed", "failed",
                    consumed.rpId(), null, null, clientIp, "credential_id_or_rp_mismatch");
            throw new WebAuthnException(WebAuthnException.Reason.CREDENTIAL_NOT_FOUND, "Credential binding mismatch");
        }
        if (userHandle != null && userHandle.length > 0
                && !MessageDigest.isEqual(userHandle, userHandleBytes(districtSlug, cred.user().id()))) {
            insertAuthEvent(db, cred.user().id(), null, cred.id(), "passkey", "passkey_sign_in_failed", "failed",
                    consumed.rpId(), null, null, clientIp, "user_handle_mismatch");
            throw new WebAuthnException(WebAuthnException.Reason.CREDENTIAL_NOT_FOUND, "User handle mismatch");
        }

        Set<String> roleKeys = activeRoleKeys(ds, cred.user().id());
        if (roleKeys.isEmpty() && !policy.allowPortalPasskeys()) {
            insertAuthEvent(db, cred.user().id(), null, cred.id(), "passkey", "passkey_sign_in_failed", "blocked",
                    consumed.rpId(), null, null, clientIp, "portal_passkeys_disabled");
            throw new WebAuthnException(WebAuthnException.Reason.POLICY_VIOLATION, "Portal passkeys are disabled");
        }
        if (policy.hardwareOnlyForDistrictAdmin() && roleKeys.contains("district_admin") && cred.backupEligible()) {
            insertAuthEvent(db, cred.user().id(), null, cred.id(), "passkey", "passkey_sign_in_failed", "blocked",
                    consumed.rpId(), null, null, clientIp, "hardware_key_required_for_role");
            throw new WebAuthnException(WebAuthnException.Reason.POLICY_VIOLATION, "Hardware security key required for role");
        }

        WebAuthnVerifier.VerifiedAssertion verified;
        try {
            verified = verifier.verifyAssertion(
                    new WebAuthnVerifier.AssertionInput(clientDataJson, authenticatorData, signature),
                    new WebAuthnVerifier.ExpectedChallenge(challengeStr, consumed.rpId(), consumed.origin(), "preferred"),
                    new WebAuthnVerifier.StoredCredential(cred.publicKeyCose(), cred.coseAlgorithm(), cred.backupEligible()));
        } catch (WebAuthnException e) {
            insertAuthEvent(db, cred.user().id(), null, cred.id(), "passkey", "passkey_sign_in_failed", "failed",
                    consumed.rpId(), null, null, clientIp, e.reason().name().toLowerCase(Locale.ROOT));
            throw e;
        }

        enforceSignCountAndUpdate(db, cred, verified, consumed.rpId(), clientIp);

        if (verified.userVerified()) {
            identities.recordSignIn(ds, cred.user().id(), AuthMethod.PASSKEY, null, null, cred.user().email());
            insertAuthEvent(db, cred.user().id(), cred.user().id(), cred.id(), "passkey",
                    "passkey_sign_in_succeeded", "succeeded", consumed.rpId(), true, verified.backupState(),
                    clientIp, "uv_verified");
            return new AuthenticationResult(cred.user(), cred.id(), true, false, false);
        }

        boolean privilegedUv = policy.requireUvForPrivileged() && hasAny(roleKeys, policy.privilegedRoleKeySet());
        boolean staffUv = policy.requireUvForAllStaff() && !roleKeys.isEmpty();
        boolean hasConfirmedTotp = totp.hasConfirmed(ds, cred.user().id());

        if (privilegedUv || staffUv || hasConfirmedTotp) {
            insertAuthEvent(db, cred.user().id(), cred.user().id(), cred.id(), "passkey",
                    "passkey_step_up_required", "step_up", consumed.rpId(), false, verified.backupState(),
                    clientIp, "uv_false_step_up");
            return new AuthenticationResult(cred.user(), cred.id(), false, true, !hasConfirmedTotp);
        }

        identities.recordSignIn(ds, cred.user().id(), AuthMethod.PASSKEY, null, null, cred.user().email());
        insertAuthEvent(db, cred.user().id(), cred.user().id(), cred.id(), "passkey",
                "passkey_sign_in_succeeded", "succeeded", consumed.rpId(), false, verified.backupState(),
                clientIp, "up_only");
        return new AuthenticationResult(cred.user(), cred.id(), false, false, false);
    }

    // ---- second-factor step-up ceremony -----------------------------------------------------------------

    public AssertionOptions beginStepUp(
            DataSource ds,
            String districtSlug,
            long userId,
            String rpId,
            String origin,
            String clientIp) {
        DistrictPasskeyPolicy policy = loadPolicy(ds);
        if (!policy.enabled()) {
            throw new WebAuthnException(WebAuthnException.Reason.POLICY_VIOLATION, "Passkeys are disabled for this district.");
        }
        List<CredentialDescriptor> allowed = listActiveCredentialDescriptors(ds, userId, rpId);
        if (allowed.isEmpty()) {
            throw new WebAuthnException(WebAuthnException.Reason.CREDENTIAL_NOT_FOUND,
                    "No active passkeys or security keys are registered for this host.");
        }
        Set<String> roleKeys = activeRoleKeys(ds, userId);
        String uv = (policy.requireUvForPrivileged() && hasAny(roleKeys, policy.privilegedRoleKeySet()))
                ? "required"
                : "preferred";
        String challenge = issueChallenge(ds, districtSlug, CEREMONY_STEP_UP, userId, rpId, origin, uv, clientIp);
        return new AssertionOptions(challenge, rpId, CEREMONY_TIMEOUT_MS, uv, allowed);
    }

    public void completeStepUp(
            DataSource ds,
            String districtSlug,
            long expectedUserId,
            byte[] credentialId,
            byte[] clientDataJson,
            byte[] authenticatorData,
            byte[] signature,
            byte[] userHandle,
            String expectedRpId,
            String expectedOrigin,
            String clientIp) {
        DistrictPasskeyPolicy policy = loadPolicy(ds);
        if (!policy.enabled()) {
            throw new WebAuthnException(WebAuthnException.Reason.POLICY_VIOLATION, "Passkeys are disabled for this district.");
        }
        if (credentialId == null || credentialId.length == 0 || credentialId.length > 1023) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "Invalid credential id");
        }

        String challengeStr = verifier.extractChallenge(clientDataJson);
        ConsumedChallenge consumed = consumeChallenge(ds, districtSlug, challengeStr, CEREMONY_STEP_UP, expectedUserId);
        verifyChallengeBinding(consumed, expectedRpId, expectedOrigin);

        JdbcClient db = JdbcClient.create(ds);
        Optional<CredentialLookup> found = lookupActiveCredential(db, WebAuthnVerifier.sha256(credentialId));
        if (found.isEmpty()) {
            insertAuthEvent(db, expectedUserId, null, null, "passkey", "passkey_second_factor_failed", "failed",
                    consumed.rpId(), null, null, clientIp, "credential_not_found");
            throw new WebAuthnException(WebAuthnException.Reason.CREDENTIAL_NOT_FOUND, "Credential not found or inactive");
        }
        CredentialLookup cred = found.get();
        if (cred.user().id() != expectedUserId
                || !MessageDigest.isEqual(cred.credentialId(), credentialId)
                || !cred.rpId().equalsIgnoreCase(consumed.rpId())) {
            insertAuthEvent(db, expectedUserId, null, cred.id(), "passkey", "passkey_second_factor_failed", "failed",
                    consumed.rpId(), null, null, clientIp, "credential_owner_or_rp_mismatch");
            throw new WebAuthnException(WebAuthnException.Reason.CREDENTIAL_NOT_FOUND, "Credential does not belong to pending user");
        }
        if (userHandle != null && userHandle.length > 0
                && !MessageDigest.isEqual(userHandle, userHandleBytes(districtSlug, expectedUserId))) {
            insertAuthEvent(db, expectedUserId, null, cred.id(), "passkey", "passkey_second_factor_failed", "failed",
                    consumed.rpId(), null, null, clientIp, "user_handle_mismatch");
            throw new WebAuthnException(WebAuthnException.Reason.CREDENTIAL_NOT_FOUND, "User handle mismatch");
        }

        Set<String> roleKeys = activeRoleKeys(ds, expectedUserId);
        if (policy.hardwareOnlyForDistrictAdmin() && roleKeys.contains("district_admin") && cred.backupEligible()) {
            insertAuthEvent(db, expectedUserId, null, cred.id(), "passkey", "passkey_second_factor_failed", "blocked",
                    consumed.rpId(), null, null, clientIp, "hardware_key_required_for_role");
            throw new WebAuthnException(WebAuthnException.Reason.POLICY_VIOLATION, "Hardware security key required for role");
        }

        WebAuthnVerifier.VerifiedAssertion verified;
        try {
            verified = verifier.verifyAssertion(
                    new WebAuthnVerifier.AssertionInput(clientDataJson, authenticatorData, signature),
                    new WebAuthnVerifier.ExpectedChallenge(
                            challengeStr, consumed.rpId(), consumed.origin(), consumed.userVerification()),
                    new WebAuthnVerifier.StoredCredential(cred.publicKeyCose(), cred.coseAlgorithm(), cred.backupEligible()));
        } catch (WebAuthnException e) {
            insertAuthEvent(db, expectedUserId, null, cred.id(), "passkey", "passkey_second_factor_failed", "failed",
                    consumed.rpId(), null, null, clientIp, e.reason().name().toLowerCase(Locale.ROOT));
            throw e;
        }

        enforceSignCountAndUpdate(db, cred, verified, consumed.rpId(), clientIp);
        insertAuthEvent(db, expectedUserId, expectedUserId, cred.id(), "passkey",
                "passkey_second_factor_succeeded", "succeeded", consumed.rpId(),
                verified.userVerified(), verified.backupState(), clientIp, "step_up_complete");
    }

    // ---- self-service & admin credential management -----------------------------------------------------

    public List<PasskeyRow> listForUser(DataSource ds, long userId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT p.id, p.user_id, p.rp_id, p.credential_id_b64url, p.cose_algorithm, p.sign_count,
                               p.clone_suspected_at, p.transports_csv, p.aaguid, p.backup_eligible, p.backup_state,
                               p.user_verified_capable, p.label, p.created_at, p.last_used_at, p.revoked_at,
                               p.revoked_by_user_id, r.display_name AS revoked_by_name, p.revocation_reason,
                               p.row_version
                          FROM dbo.user_passkeys p
                          LEFT JOIN dbo.users r ON r.id = p.revoked_by_user_id
                         WHERE p.user_id = ?
                         ORDER BY CASE WHEN p.revoked_at IS NULL THEN 0 ELSE 1 END, p.created_at DESC, p.id DESC
                        """)
                .param(userId)
                .query(PasskeyService::mapPasskeyRow)
                .list();
    }

    public List<AuthEventRow> recentEventsForUser(DataSource ds, long userId, int limit) {
        int capped = Math.max(1, Math.min(limit, 50));
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (?) id, user_id, actor_user_id, passkey_id, auth_method, event_type, outcome,
                               rp_id, user_verified, backup_state, detail_summary, created_at
                          FROM dbo.auth_events
                         WHERE user_id = ?
                         ORDER BY created_at DESC, id DESC
                        """)
                .params(capped, userId)
                .query(PasskeyService::mapAuthEventRow)
                .list();
    }

    public void renameOwnPasskey(
            DataSource ds, long userId, long passkeyId, String newLabel, byte[] expectedRowVersion, String clientIp) {
        String trimmed = newLabel == null ? "" : newLabel.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_LABEL_LENGTH) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT,
                    "Passkey label must be between 1 and " + MAX_LABEL_LENGTH + " characters.");
        }
        inTransaction(ds, userId, jdbc -> {
            Optional<PasskeyRow> existing = findPasskeyById(jdbc, passkeyId);
            if (existing.isEmpty() || existing.get().userId() != userId) {
                throw new WebAuthnException(WebAuthnException.Reason.NOT_FOUND, "Passkey not found.");
            }
            if (!existing.get().active()) {
                throw new WebAuthnException(WebAuthnException.Reason.POLICY_VIOLATION, "Revoked passkeys cannot be renamed.");
            }
            int updated;
            if (expectedRowVersion != null && expectedRowVersion.length > 0) {
                updated = jdbc.sql("""
                                UPDATE dbo.user_passkeys
                                   SET label = ?
                                 WHERE id = ? AND user_id = ? AND revoked_at IS NULL AND row_version = ?
                                """)
                        .params(trimmed, passkeyId, userId, expectedRowVersion)
                        .update();
                if (updated == 0) {
                    throw new WebAuthnException(WebAuthnException.Reason.STALE_VERSION,
                            "This passkey changed in another tab. Reload the page and try again.");
                }
            } else {
                updated = jdbc.sql("""
                                UPDATE dbo.user_passkeys
                                   SET label = ?
                                 WHERE id = ? AND user_id = ? AND revoked_at IS NULL
                                """)
                        .params(trimmed, passkeyId, userId)
                        .update();
                if (updated == 0) {
                    throw new WebAuthnException(WebAuthnException.Reason.NOT_FOUND, "Passkey not found.");
                }
            }
            insertAuthEvent(jdbc, userId, userId, passkeyId, "passkey", "passkey_renamed", "changed",
                    existing.get().rpId(), null, null, clientIp, trimmed);
            return null;
        });
    }

    public void revokeOwnPasskey(
            DataSource ds, long userId, long passkeyId, byte[] expectedRowVersion, String clientIp) {
        inTransaction(ds, userId, jdbc -> {
            Optional<PasskeyRow> existing = findPasskeyById(jdbc, passkeyId);
            if (existing.isEmpty() || existing.get().userId() != userId) {
                throw new WebAuthnException(WebAuthnException.Reason.NOT_FOUND, "Passkey not found.");
            }
            if (!existing.get().active()) {
                return null;
            }
            int updated;
            if (expectedRowVersion != null && expectedRowVersion.length > 0) {
                updated = jdbc.sql("""
                                UPDATE dbo.user_passkeys
                                   SET revoked_at = SYSUTCDATETIME(),
                                       revoked_by_user_id = ?,
                                       revocation_reason = N'Revoked by account owner'
                                 WHERE id = ? AND user_id = ? AND revoked_at IS NULL AND row_version = ?
                                """)
                        .params(userId, passkeyId, userId, expectedRowVersion)
                        .update();
                if (updated == 0) {
                    throw new WebAuthnException(WebAuthnException.Reason.STALE_VERSION,
                            "This passkey changed in another tab. Reload the page and try again.");
                }
            } else {
                updated = jdbc.sql("""
                                UPDATE dbo.user_passkeys
                                   SET revoked_at = SYSUTCDATETIME(),
                                       revoked_by_user_id = ?,
                                       revocation_reason = N'Revoked by account owner'
                                 WHERE id = ? AND user_id = ? AND revoked_at IS NULL
                                """)
                        .params(userId, passkeyId, userId)
                        .update();
                if (updated == 0) {
                    throw new WebAuthnException(WebAuthnException.Reason.NOT_FOUND, "Passkey not found.");
                }
            }
            insertAuthEvent(jdbc, userId, userId, passkeyId, "passkey", "passkey_revoked", "changed",
                    existing.get().rpId(), null, null, clientIp, existing.get().label());
            return null;
        });
    }

    public void adminRevokePasskey(
            DataSource ds, long adminUserId, long passkeyId, String reason, String clientIp) {
        if (!canManageDistrictPasskeys(ds, adminUserId)) {
            throw new WebAuthnException(WebAuthnException.Reason.FORBIDDEN,
                    "You do not have permission to manage district passkeys.");
        }
        String cleanReason = reason == null || reason.isBlank()
                ? "Revoked by district administrator"
                : truncate(reason.trim(), 200);
        inTransaction(ds, adminUserId, jdbc -> {
            Optional<PasskeyRow> existing = findPasskeyById(jdbc, passkeyId);
            if (existing.isEmpty()) {
                throw new WebAuthnException(WebAuthnException.Reason.NOT_FOUND, "Passkey not found.");
            }
            if (!existing.get().active()) {
                return null;
            }
            jdbc.sql("""
                            UPDATE dbo.user_passkeys
                               SET revoked_at = SYSUTCDATETIME(),
                                   revoked_by_user_id = ?,
                                   revocation_reason = ?
                             WHERE id = ? AND revoked_at IS NULL
                            """)
                    .params(adminUserId, cleanReason, passkeyId)
                    .update();
            insertAuthEvent(jdbc, existing.get().userId(), adminUserId, passkeyId, "passkey",
                    "passkey_admin_revoked", "changed", existing.get().rpId(), null, null, clientIp, cleanReason);
            return null;
        });
    }

    public DistrictPasskeyPolicy updatePolicy(
            DataSource ds, long adminUserId, PolicyUpdate update, String clientIp) {
        Objects.requireNonNull(update, "update");
        if (!canManageDistrictPasskeys(ds, adminUserId)) {
            throw new WebAuthnException(WebAuthnException.Reason.FORBIDDEN,
                    "You do not have permission to update district passkey policies.");
        }
        if (update.maxPasskeysPerUser() < 1 || update.maxPasskeysPerUser() > 25) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT,
                    "Maximum active passkeys per user must be between 1 and 25.");
        }
        inTransaction(ds, adminUserId, jdbc -> {
            int updated;
            if (update.expectedRowVersion() != null && update.expectedRowVersion().length > 0) {
                updated = jdbc.sql("""
                                UPDATE dbo.district_passkey_policies
                                   SET enabled = ?,
                                       require_uv_for_privileged = ?,
                                       require_uv_for_all_staff = ?,
                                       hardware_only_for_district_admin = ?,
                                       allow_portal_passkeys = ?,
                                       max_passkeys_per_user = ?,
                                       updated_by_user_id = ?,
                                       updated_at = SYSUTCDATETIME()
                                 WHERE id = 1 AND row_version = ?
                                """)
                        .params(
                                update.enabled(),
                                update.requireUvForPrivileged(),
                                update.requireUvForAllStaff(),
                                update.hardwareOnlyForDistrictAdmin(),
                                update.allowPortalPasskeys(),
                                update.maxPasskeysPerUser(),
                                adminUserId,
                                update.expectedRowVersion())
                        .update();
                if (updated == 0) {
                    throw new WebAuthnException(WebAuthnException.Reason.STALE_VERSION,
                            "District passkey policy was changed by another administrator. Reload and try again.");
                }
            } else {
                updated = jdbc.sql("""
                                UPDATE dbo.district_passkey_policies
                                   SET enabled = ?,
                                       require_uv_for_privileged = ?,
                                       require_uv_for_all_staff = ?,
                                       hardware_only_for_district_admin = ?,
                                       allow_portal_passkeys = ?,
                                       max_passkeys_per_user = ?,
                                       updated_by_user_id = ?,
                                       updated_at = SYSUTCDATETIME()
                                 WHERE id = 1
                                """)
                        .params(
                                update.enabled(),
                                update.requireUvForPrivileged(),
                                update.requireUvForAllStaff(),
                                update.hardwareOnlyForDistrictAdmin(),
                                update.allowPortalPasskeys(),
                                update.maxPasskeysPerUser(),
                                adminUserId)
                        .update();
                if (updated == 0) {
                    throw new WebAuthnException(WebAuthnException.Reason.NOT_FOUND, "Policy row missing.");
                }
            }
            String summary = "enabled=" + update.enabled()
                    + ",uvPriv=" + update.requireUvForPrivileged()
                    + ",uvStaff=" + update.requireUvForAllStaff()
                    + ",hwAdmin=" + update.hardwareOnlyForDistrictAdmin()
                    + ",portal=" + update.allowPortalPasskeys()
                    + ",max=" + update.maxPasskeysPerUser();
            insertAuthEvent(jdbc, adminUserId, adminUserId, null, "passkey",
                    "passkey_policy_updated", "changed", null, null, null, clientIp, summary);
            return null;
        });
        return loadPolicy(ds);
    }

    public DistrictPasskeySummary districtSummary(DataSource ds) {
        LocalDateTime thirtyDaysAgoUtc = LocalDateTime.ofInstant(clock.instant().minus(Duration.ofDays(30)), ZoneOffset.UTC);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT
                            (SELECT COUNT(*) FROM dbo.user_passkeys WHERE revoked_at IS NULL) AS active_cnt,
                            (SELECT COUNT(*) FROM dbo.user_passkeys WHERE revoked_at IS NULL AND backup_eligible = 0) AS hw_cnt,
                            (SELECT COUNT(DISTINCT user_id) FROM dbo.user_passkeys WHERE revoked_at IS NULL) AS users_cnt,
                            (SELECT COUNT(*) FROM dbo.auth_events WHERE event_type = N'passkey_clone_detected' AND created_at >= ?) AS clone_cnt
                        """)
                .param(thirtyDaysAgoUtc)
                .query((rs, n) -> new DistrictPasskeySummary(
                        rs.getInt("active_cnt"),
                        rs.getInt("hw_cnt"),
                        rs.getInt("users_cnt"),
                        rs.getInt("clone_cnt")))
                .single();
    }

    public List<DistrictPasskeyRow> searchDistrictPasskeys(DataSource ds, String query, String statusFilter) {
        String filter = statusFilter == null ? "active" : statusFilter.trim().toLowerCase(Locale.ROOT);
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (200)
                       p.id, p.user_id, u.display_name, u.email, p.rp_id, p.label,
                       p.backup_eligible, p.backup_state, p.user_verified_capable,
                       p.created_at, p.last_used_at, p.clone_suspected_at, p.revoked_at,
                       r.display_name AS revoked_by_name, p.revocation_reason
                  FROM dbo.user_passkeys p
                  JOIN dbo.users u ON u.id = p.user_id
                  LEFT JOIN dbo.users r ON r.id = p.revoked_by_user_id
                 WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        switch (filter) {
            case "clone" -> sql.append(" AND p.clone_suspected_at IS NOT NULL");
            case "revoked" -> sql.append(" AND p.revoked_at IS NOT NULL");
            case "all" -> { /* include all */ }
            default -> sql.append(" AND p.revoked_at IS NULL");
        }
        if (query != null && !query.isBlank()) {
            String escaped = "%" + escapeLike(query.trim()) + "%";
            sql.append("""
                     AND (u.email LIKE ? ESCAPE N'\\'
                          OR u.display_name LIKE ? ESCAPE N'\\'
                          OR p.label LIKE ? ESCAPE N'\\')
                    """);
            params.add(escaped);
            params.add(escaped);
            params.add(escaped);
        }
        sql.append(" ORDER BY CASE WHEN p.clone_suspected_at IS NOT NULL THEN 0 ELSE 1 END, p.created_at DESC, p.id DESC");
        JdbcClient.StatementSpec spec = JdbcClient.create(ds).sql(sql.toString());
        for (Object p : params) {
            spec = spec.param(p);
        }
        return spec.query((rs, n) -> new DistrictPasskeyRow(
                        rs.getLong("id"),
                        rs.getLong("user_id"),
                        rs.getString("display_name"),
                        rs.getString("email"),
                        rs.getString("rp_id"),
                        rs.getString("label"),
                        rs.getBoolean("backup_eligible"),
                        rs.getBoolean("backup_state"),
                        rs.getBoolean("user_verified_capable"),
                        readUtcInstant(rs, "created_at"),
                        readUtcInstant(rs, "last_used_at"),
                        readUtcInstant(rs, "clone_suspected_at"),
                        readUtcInstant(rs, "revoked_at"),
                        rs.getString("revoked_by_name"),
                        rs.getString("revocation_reason")))
                .list();
    }

    // ---- internal challenge, clone-detection & persistence helpers --------------------------------------

    private record ConsumedChallenge(
            long id,
            String ceremonyType,
            Long userId,
            String rpId,
            String origin,
            String userVerification) {}

    private record CredentialLookup(
            long id,
            DirectoryUser user,
            String rpId,
            byte[] credentialId,
            byte[] publicKeyCose,
            int coseAlgorithm,
            long signCount,
            boolean backupEligible) {}

    private String issueChallenge(
            DataSource ds,
            String districtSlug,
            String ceremonyType,
            Long userId,
            String rpId,
            String origin,
            String userVerification,
            String clientIp) {
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String challengeB64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        byte[] challengeHash = secrets.keyedHash("webauthn_challenge|" + districtSlug, challengeB64Url);

        Instant now = clock.instant();
        LocalDateTime expiresUtc = LocalDateTime.ofInstant(now.plus(CHALLENGE_TTL), ZoneOffset.UTC);
        LocalDateTime purgeBeforeUtc = LocalDateTime.ofInstant(now.minus(Duration.ofMinutes(10)), ZoneOffset.UTC);

        JdbcClient db = JdbcClient.create(ds);
        db.sql("DELETE TOP (200) FROM dbo.webauthn_challenges WHERE expires_at < ?")
                .param(purgeBeforeUtc)
                .update();

        db.sql("""
                        INSERT INTO dbo.webauthn_challenges (
                            challenge_hash, ceremony_type, user_id, rp_id, origin,
                            user_verification, requested_ip, expires_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                .params(challengeHash, ceremonyType, userId, rpId, origin,
                        userVerification, truncate(clientIp, 45), expiresUtc)
                .update();
        return challengeB64Url;
    }

    private ConsumedChallenge consumeChallenge(
            DataSource ds, String districtSlug, String challengeB64Url, String ceremonyType, Long expectedUserId) {
        byte[] hash = secrets.keyedHash("webauthn_challenge|" + districtSlug, challengeB64Url);
        LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        JdbcClient db = JdbcClient.create(ds);
        Optional<ConsumedChallenge> consumed;
        if (expectedUserId != null) {
            consumed = db.sql("""
                            UPDATE dbo.webauthn_challenges
                               SET consumed_at = SYSUTCDATETIME()
                            OUTPUT INSERTED.id, INSERTED.ceremony_type, INSERTED.user_id,
                                   INSERTED.rp_id, INSERTED.origin, INSERTED.user_verification
                             WHERE challenge_hash = ?
                               AND ceremony_type = ?
                               AND user_id = ?
                               AND consumed_at IS NULL
                               AND expires_at > ?
                            """)
                    .params(hash, ceremonyType, expectedUserId, nowUtc)
                    .query(PasskeyService::mapConsumedChallenge)
                    .optional();
        } else {
            consumed = db.sql("""
                            UPDATE dbo.webauthn_challenges
                               SET consumed_at = SYSUTCDATETIME()
                            OUTPUT INSERTED.id, INSERTED.ceremony_type, INSERTED.user_id,
                                   INSERTED.rp_id, INSERTED.origin, INSERTED.user_verification
                             WHERE challenge_hash = ?
                               AND ceremony_type = ?
                               AND consumed_at IS NULL
                               AND expires_at > ?
                            """)
                    .params(hash, ceremonyType, nowUtc)
                    .query(PasskeyService::mapConsumedChallenge)
                    .optional();
        }
        return consumed.orElseThrow(() -> new WebAuthnException(
                WebAuthnException.Reason.INVALID_CHALLENGE, "Challenge expired, already used, or unknown."));
    }

    private static void verifyChallengeBinding(ConsumedChallenge consumed, String expectedRpId, String expectedOrigin) {
        if (!consumed.rpId().equalsIgnoreCase(expectedRpId)) {
            throw new WebAuthnException(WebAuthnException.Reason.RP_ID_MISMATCH, "Challenge rpId does not match request host.");
        }
        if (!consumed.origin().equals(expectedOrigin)) {
            throw new WebAuthnException(WebAuthnException.Reason.ORIGIN_MISMATCH, "Challenge origin does not match request origin.");
        }
    }

    private Optional<CredentialLookup> lookupActiveCredential(JdbcClient db, byte[] credentialIdHash) {
        return db.sql("""
                        SELECT p.id, p.user_id, u.email, u.display_name, p.rp_id, p.credential_id,
                               p.public_key_cose, p.cose_algorithm, p.sign_count, p.backup_eligible
                          FROM dbo.user_passkeys p
                          JOIN dbo.users u ON u.id = p.user_id
                         WHERE p.credential_id_hash = ?
                           AND p.revoked_at IS NULL
                           AND u.status = N'active'
                        """)
                .param(credentialIdHash)
                .query((rs, n) -> new CredentialLookup(
                        rs.getLong("id"),
                        new DirectoryUser(rs.getLong("user_id"), rs.getString("email"), rs.getString("display_name")),
                        rs.getString("rp_id"),
                        rs.getBytes("credential_id"),
                        rs.getBytes("public_key_cose"),
                        rs.getInt("cose_algorithm"),
                        rs.getLong("sign_count"),
                        rs.getBoolean("backup_eligible")))
                .optional();
    }

    private void enforceSignCountAndUpdate(
            JdbcClient db,
            CredentialLookup cred,
            WebAuthnVerifier.VerifiedAssertion verified,
            String rpId,
            String clientIp) {
        long stored = cred.signCount();
        long incoming = verified.signCount();
        // Synced passkeys legitimately stay at 0 -> 0. Any non-zero rollback or stagnation is a suspected clone.
        if ((stored > 0L || incoming > 0L) && incoming <= stored) {
            markCloneDetected(db, cred, stored, incoming, rpId, clientIp);
            throw new WebAuthnException(WebAuthnException.Reason.CLONE_DETECTED,
                    "Signature counter rollback detected; passkey has been revoked.");
        }
        int updated = db.sql("""
                        UPDATE dbo.user_passkeys
                           SET sign_count = ?,
                               backup_state = ?,
                               user_verified_capable = CASE WHEN user_verified_capable = 1 OR ? = 1 THEN 1 ELSE 0 END,
                               last_used_at = SYSUTCDATETIME()
                         WHERE id = ?
                           AND revoked_at IS NULL
                           AND ((sign_count = 0 AND ? = 0) OR ? > sign_count)
                        """)
                .params(incoming, verified.backupState(), verified.userVerified() ? 1 : 0,
                        cred.id(), incoming, incoming)
                .update();
        if (updated != 1) {
            markCloneDetected(db, cred, stored, incoming, rpId, clientIp);
            throw new WebAuthnException(WebAuthnException.Reason.CLONE_DETECTED,
                    "Concurrent signature counter conflict; passkey has been revoked.");
        }
    }

    private void markCloneDetected(
            JdbcClient db, CredentialLookup cred, long stored, long incoming, String rpId, String clientIp) {
        db.sql("""
                        UPDATE dbo.user_passkeys
                           SET clone_suspected_at = COALESCE(clone_suspected_at, SYSUTCDATETIME()),
                               revoked_at = COALESCE(revoked_at, SYSUTCDATETIME()),
                               revocation_reason = COALESCE(revocation_reason,
                                   N'Signature counter rollback detected (possible cloned key)')
                         WHERE id = ? AND revoked_at IS NULL
                        """)
                .param(cred.id())
                .update();
        insertAuthEvent(db, cred.user().id(), null, cred.id(), "passkey", "passkey_clone_detected", "blocked",
                rpId, null, null, clientIp, "sign_count_rollback:" + stored + "->" + incoming);
    }

    private List<CredentialDescriptor> listActiveCredentialDescriptors(DataSource ds, long userId, String rpIdFilter) {
        JdbcClient db = JdbcClient.create(ds);
        if (rpIdFilter != null) {
            return db.sql("""
                            SELECT credential_id_b64url, transports_csv
                              FROM dbo.user_passkeys
                             WHERE user_id = ? AND rp_id = ? AND revoked_at IS NULL
                             ORDER BY created_at DESC, id DESC
                            """)
                    .params(userId, rpIdFilter)
                    .query((rs, n) -> new CredentialDescriptor(
                            rs.getString("credential_id_b64url"), parseTransportsCsv(rs.getString("transports_csv"))))
                    .list();
        }
        return db.sql("""
                        SELECT credential_id_b64url, transports_csv
                          FROM dbo.user_passkeys
                         WHERE user_id = ? AND revoked_at IS NULL
                         ORDER BY created_at DESC, id DESC
                        """)
                .param(userId)
                .query((rs, n) -> new CredentialDescriptor(
                        rs.getString("credential_id_b64url"), parseTransportsCsv(rs.getString("transports_csv"))))
                .list();
    }

    private Optional<PasskeyRow> findPasskeyById(DataSource ds, long id) {
        return findPasskeyById(JdbcClient.create(ds), id);
    }

    private Optional<PasskeyRow> findPasskeyById(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                        SELECT p.id, p.user_id, p.rp_id, p.credential_id_b64url, p.cose_algorithm, p.sign_count,
                               p.clone_suspected_at, p.transports_csv, p.aaguid, p.backup_eligible, p.backup_state,
                               p.user_verified_capable, p.label, p.created_at, p.last_used_at, p.revoked_at,
                               p.revoked_by_user_id, r.display_name AS revoked_by_name, p.revocation_reason,
                               p.row_version
                          FROM dbo.user_passkeys p
                          LEFT JOIN dbo.users r ON r.id = p.revoked_by_user_id
                         WHERE p.id = ?
                        """)
                .param(id)
                .query(PasskeyService::mapPasskeyRow)
                .optional();
    }

    private void insertAuthEvent(
            JdbcClient jdbc,
            Long userId,
            Long actorUserId,
            Long passkeyId,
            String authMethod,
            String eventType,
            String outcome,
            String rpId,
            Boolean userVerified,
            Boolean backupState,
            String clientIp,
            String detailSummary) {
        jdbc.sql("""
                        INSERT INTO dbo.auth_events (
                            user_id, actor_user_id, passkey_id, auth_method, event_type, outcome,
                            rp_id, user_verified, backup_state, client_ip, detail_summary
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                .params(
                        userId,
                        actorUserId,
                        passkeyId,
                        authMethod,
                        eventType,
                        outcome,
                        truncate(rpId, 255),
                        userVerified,
                        backupState,
                        truncate(clientIp, 45),
                        truncate(detailSummary, 400))
                .update();
    }

    private static ConsumedChallenge mapConsumedChallenge(ResultSet rs, int rowNum) throws SQLException {
        long id = rs.getLong("id");
        String type = rs.getString("ceremony_type");
        long rawUid = rs.getLong("user_id");
        Long userId = rs.wasNull() ? null : rawUid;
        return new ConsumedChallenge(
                id,
                type,
                userId,
                rs.getString("rp_id"),
                rs.getString("origin"),
                rs.getString("user_verification"));
    }

    private static PasskeyRow mapPasskeyRow(ResultSet rs, int rowNum) throws SQLException {
        long rawRevoker = rs.getLong("revoked_by_user_id");
        Long revokedBy = rs.wasNull() ? null : rawRevoker;
        return new PasskeyRow(
                rs.getLong("id"),
                rs.getLong("user_id"),
                rs.getString("rp_id"),
                rs.getString("credential_id_b64url"),
                rs.getInt("cose_algorithm"),
                rs.getLong("sign_count"),
                readUtcInstant(rs, "clone_suspected_at"),
                parseTransportsCsv(rs.getString("transports_csv")),
                rs.getString("aaguid"),
                rs.getBoolean("backup_eligible"),
                rs.getBoolean("backup_state"),
                rs.getBoolean("user_verified_capable"),
                rs.getString("label"),
                readUtcInstant(rs, "created_at"),
                readUtcInstant(rs, "last_used_at"),
                readUtcInstant(rs, "revoked_at"),
                revokedBy,
                rs.getString("revoked_by_name"),
                rs.getString("revocation_reason"),
                rs.getBytes("row_version"));
    }

    private static AuthEventRow mapAuthEventRow(ResultSet rs, int rowNum) throws SQLException {
        long rawUser = rs.getLong("user_id");
        Long userId = rs.wasNull() ? null : rawUser;
        long rawActor = rs.getLong("actor_user_id");
        Long actorId = rs.wasNull() ? null : rawActor;
        long rawPk = rs.getLong("passkey_id");
        Long passkeyId = rs.wasNull() ? null : rawPk;
        boolean rawUv = rs.getBoolean("user_verified");
        Boolean uv = rs.wasNull() ? null : rawUv;
        boolean rawBs = rs.getBoolean("backup_state");
        Boolean bs = rs.wasNull() ? null : rawBs;
        return new AuthEventRow(
                rs.getLong("id"),
                userId,
                actorId,
                passkeyId,
                rs.getString("auth_method"),
                rs.getString("event_type"),
                rs.getString("outcome"),
                rs.getString("rp_id"),
                uv,
                bs,
                rs.getString("detail_summary"),
                readUtcInstant(rs, "created_at"));
    }

    private static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }

    private static List<String> parseTransportsCsv(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static boolean hasAny(Set<String> userRoles, Set<String> targetRoles) {
        for (String role : userRoles) {
            if (targetRoles.contains(role)) {
                return true;
            }
        }
        return false;
    }

    private static String cleanLabel(String requested, String aaguid, boolean backupEligible) {
        String trimmed = requested == null ? "" : requested.trim();
        if (trimmed.isEmpty()) {
            trimmed = AaguidCatalog.defaultLabel(aaguid, backupEligible);
        }
        return truncate(trimmed, MAX_LABEL_LENGTH);
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    private static String escapeLike(String input) {
        return input
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_")
                .replace("[", "\\[");
    }

    @FunctionalInterface
    private interface TransactionalWork<T> {
        T run(JdbcClient jdbc);
    }

    private <T> T inTransaction(DataSource ds, long actorUserId, TransactionalWork<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, connection -> {
                boolean ownTransaction = connection.getAutoCommit();
                if (ownTransaction) {
                    connection.setAutoCommit(false);
                }
                T result = work.run(JdbcClient.create(new SingleConnectionDataSource(connection, true)));
                if (ownTransaction) {
                    connection.commit();
                    connection.setAutoCommit(true);
                }
                return result;
            });
        } catch (SQLException e) {
            throw new DataAccessResourceFailureException("Could not complete passkey operation", e);
        }
    }
}
