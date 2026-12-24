package org.hydrogen.domain.api;

import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import javax.sql.DataSource;
import org.hydrogen.webhooks.oauth.AuthorizationCodeEvaluator;
import org.hydrogen.webhooks.oauth.AuthorizationCodePolicy;
import org.hydrogen.webhooks.oauth.AuthorizationCodeRecord;
import org.hydrogen.webhooks.oauth.CodeRedemption;
import org.hydrogen.webhooks.oauth.OpaqueTokenGenerator;
import org.hydrogen.webhooks.oauth.OpaqueTokenGenerator.IssuedToken;
import org.hydrogen.webhooks.oauth.OpaqueTokenGenerator.TokenType;
import org.hydrogen.webhooks.oauth.PkceVerifier;
import org.hydrogen.webhooks.oauth.RefreshDecision;
import org.hydrogen.webhooks.oauth.RefreshPolicy;
import org.hydrogen.webhooks.oauth.RefreshTokenFamilyEvaluator;
import org.hydrogen.webhooks.oauth.RefreshTokenRecord;
import org.hydrogen.webhooks.oauth.ScopeMatcher;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Built-in OAuth 2.0 Authorization Code + PKCE ({@code S256}-only) service for {@code /api/v1}, wired
 * directly to {@code hydrogen-webhooks}'s {@link PkceVerifier}, {@link OpaqueTokenGenerator},
 * {@link ScopeMatcher}, {@link AuthorizationCodeEvaluator}, and {@link RefreshTokenFamilyEvaluator}.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Only {@code S256} PKCE challenges are accepted; {@code plain}, missing, or malformed challenges fail closed.</li>
 *   <li>Raw authorization codes, access tokens, refresh tokens, and client secrets are NEVER persisted —
 *       only their SHA-256 hex digests live in {@code dbo.oauth_auth_codes}, {@code dbo.oauth_tokens}, and
 *       {@code dbo.oauth_clients}.</li>
 *   <li>Authorization codes are single-use (2-minute max TTL). Presenting a used code triggers immediate
 *       revocation of every token issued from that code.</li>
 *   <li>Refresh tokens rotate on every exchange (RFC 9700); reuse of a rotated refresh token immediately
 *       revokes the entire token family.</li>
 * </ul>
 */
public final class OAuthPkceService {

    public static final String SCOPE_STUDENTS_READ = "students:read";
    public static final String SCOPE_SECTIONS_READ = "sections:read";
    public static final String SCOPE_ENROLLMENTS_READ = "enrollments:read";
    public static final String SCOPE_ME_READ = "me:read";
    public static final String SCOPE_SCHEDULE_READ = "schedule:read";
    public static final String SCOPE_GRADES_READ = "grades:read";
    public static final String SCOPE_ATTENDANCE_READ = "attendance:read";
    public static final String SCOPE_ATTENDANCE_WRITE = "attendance:write";
    public static final String SCOPE_MESSAGES_READ = "messages:read";
    public static final String SCOPE_MESSAGES_WRITE = "messages:write";
    public static final String SCOPE_ANNOUNCEMENTS_READ = "announcements:read";
    public static final String SCOPE_STUDENT_SERVICES_READ = "student_services:read";
    public static final Set<String> SUPPORTED_API_SCOPES = Set.of(
            SCOPE_STUDENTS_READ,
            SCOPE_SECTIONS_READ,
            SCOPE_ENROLLMENTS_READ,
            SCOPE_ME_READ,
            SCOPE_SCHEDULE_READ,
            SCOPE_GRADES_READ,
            SCOPE_ATTENDANCE_READ,
            SCOPE_ATTENDANCE_WRITE,
            SCOPE_MESSAGES_READ,
            SCOPE_MESSAGES_WRITE,
            SCOPE_ANNOUNCEMENTS_READ,
            SCOPE_STUDENT_SERVICES_READ);

    private static final String REASON_CODE_REPLAY = "authorization_code_replay";
    private static final String REASON_REFRESH_REUSE = "refresh_token_reuse";
    private static final String REASON_FAMILY_REVOKED = "family_revoked";
    private static final String REASON_CLIENT_REVOKED = "client_revoked";

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    public enum OAuthErrorCode {
        INVALID_REQUEST,
        INVALID_CLIENT,
        UNAUTHORIZED_CLIENT,
        INVALID_GRANT,
        UNSUPPORTED_GRANT_TYPE,
        UNSUPPORTED_RESPONSE_TYPE,
        INVALID_SCOPE
    }

    public static final class OAuthException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final OAuthErrorCode errorCode;
        private final String safeDescription;

        public OAuthException(OAuthErrorCode errorCode, String safeDescription) {
            super(errorCode.name() + ": " + safeDescription);
            this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
            this.safeDescription = Objects.requireNonNull(safeDescription, "safeDescription");
        }

        public OAuthErrorCode errorCode() {
            return errorCode;
        }

        public String oauthError() {
            return switch (errorCode) {
                case INVALID_REQUEST -> "invalid_request";
                case INVALID_CLIENT -> "invalid_client";
                case UNAUTHORIZED_CLIENT -> "unauthorized_client";
                case INVALID_GRANT -> "invalid_grant";
                case UNSUPPORTED_GRANT_TYPE -> "unsupported_grant_type";
                case UNSUPPORTED_RESPONSE_TYPE -> "unsupported_response_type";
                case INVALID_SCOPE -> "invalid_scope";
            };
        }

        public String safeDescription() {
            return safeDescription;
        }
    }

    /** Registered OAuth2 client metadata (never holds raw client secrets). */
    public record RegisteredClient(
            long id,
            String clientId,
            String name,
            String clientType,
            List<String> redirectUris,
            Set<String> allowedScopes,
            boolean active) {
        public RegisteredClient {
            redirectUris = List.copyOf(redirectUris);
            allowedScopes = Set.copyOf(allowedScopes);
        }
    }

    /** Result of issuing an authorization code (raw code returned once for the redirect URI; hash stored). */
    public record IssuedAuthorizationCode(
            String rawCode,
            String codeHash,
            String redirectUri,
            Set<String> grantedScopes,
            Instant expiresAt,
            String state) {
        @Override
        public String toString() {
            return "IssuedAuthorizationCode[rawCode=<redacted>, codeHash=" + codeHash
                    + ", expiresAt=" + expiresAt + "]";
        }
    }

    /** A fully validated authorization request, ready to show on the consent page (no code is issued). */
    public record AuthorizationPreview(
            long oauthClientId,
            String clientId,
            String clientName,
            String redirectUri,
            Set<String> scopes) {
        public AuthorizationPreview {
            scopes = Set.copyOf(scopes);
        }
    }

    /** Token endpoint response payload (raw tokens returned once; only SHA-256 hashes stored). */
    public record IssuedTokenPair(
            String accessToken,
            String refreshToken,
            String tokenType,
            long expiresInSeconds,
            Set<String> scopes,
            String familyId) {
        @Override
        public String toString() {
            return "IssuedTokenPair[accessToken=<redacted>, refreshToken=<redacted>, familyId="
                    + familyId + ", scopes=" + scopes + "]";
        }
    }

    /** Verified Bearer token principal bound to one district, active client, active user, and scope set. */
    public record VerifiedAccessToken(
            long tokenId,
            String districtSlug,
            long oauthClientId,
            String clientId,
            long userId,
            Set<String> scopes,
            String familyId,
            Instant expiresAt) {
        public VerifiedAccessToken {
            scopes = Set.copyOf(scopes);
        }

        public boolean hasScope(String requiredScope) {
            return scopes.contains(requiredScope);
        }
    }

    private final Clock clock;
    private final OpaqueTokenGenerator tokenGenerator;
    private final AuthorizationCodePolicy codePolicy;
    private final RefreshPolicy refreshPolicy;
    private final AuthorizationCodeEvaluator codeEvaluator;
    private final RefreshTokenFamilyEvaluator refreshEvaluator;

    public OAuthPkceService() {
        this(Clock.systemUTC(), new OpaqueTokenGenerator(),
                AuthorizationCodePolicy.defaults(), RefreshPolicy.defaults());
    }

    public OAuthPkceService(Clock clock) {
        this(clock, new OpaqueTokenGenerator(),
                AuthorizationCodePolicy.defaults(), RefreshPolicy.defaults());
    }

    public OAuthPkceService(
            Clock clock,
            OpaqueTokenGenerator tokenGenerator,
            AuthorizationCodePolicy codePolicy,
            RefreshPolicy refreshPolicy) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.tokenGenerator = Objects.requireNonNull(tokenGenerator, "tokenGenerator");
        this.codePolicy = Objects.requireNonNull(codePolicy, "codePolicy");
        this.refreshPolicy = Objects.requireNonNull(refreshPolicy, "refreshPolicy");
        this.codeEvaluator = new AuthorizationCodeEvaluator(clock, codePolicy);
        this.refreshEvaluator = new RefreshTokenFamilyEvaluator(clock, refreshPolicy);
    }

    /** Lowercase SHA-256 hex digest using {@code hydrogen-webhooks}'s {@link OpaqueTokenGenerator#hash}. */
    public static String sha256Hex(String rawSecret) {
        return OpaqueTokenGenerator.hash(rawSecret);
    }

    /** Registers a public or confidential OAuth2 client in {@code dbo.oauth_clients}. */
    public RegisteredClient registerClient(
            DataSource ds,
            Long createdByUserId,
            String clientId,
            String name,
            String clientType,
            String rawClientSecret,
            List<String> redirectUris,
            Set<String> allowedScopes) {
        Objects.requireNonNull(ds, "ds");
        if (clientId == null || clientId.isBlank()) {
            throw new IllegalArgumentException("clientId is required");
        }
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("name is required");
        }
        String normalizedType = clientType == null ? "public" : clientType.trim();
        if (!"public".equals(normalizedType) && !"confidential".equals(normalizedType)) {
            throw new IllegalArgumentException("clientType must be public or confidential");
        }
        if ("confidential".equals(normalizedType) && (rawClientSecret == null || rawClientSecret.isBlank())) {
            throw new IllegalArgumentException("Confidential clients require a client secret");
        }
        if (redirectUris == null || redirectUris.isEmpty()) {
            throw new IllegalArgumentException("At least one redirectUri is required");
        }
        if (allowedScopes == null || allowedScopes.isEmpty()) {
            throw new IllegalArgumentException("At least one allowed scope is required");
        }

        String secretHash = "confidential".equals(normalizedType)
                ? OpaqueTokenGenerator.hash(rawClientSecret)
                : null;
        List<String> cleanUris = redirectUris.stream().map(String::trim).toList();
        Set<String> sortedScopes = new TreeSet<>(allowedScopes);

        JdbcClient jdbc = JdbcClient.create(ds);
        long id = jdbc.sql("""
                INSERT INTO dbo.oauth_clients
                    (client_id, name, client_type, client_secret_hash, redirect_uris_json, allowed_scopes_json,
                     active, created_by_user_id)
                VALUES (?, ?, ?, ?, ?, ?, 1, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                """)
                .params(
                        clientId.trim(),
                        name.trim(),
                        normalizedType,
                        secretHash == null ? new SqlParameterValue(Types.NVARCHAR, null) : secretHash,
                        JSON.writeValueAsString(cleanUris),
                        JSON.writeValueAsString(new ArrayList<>(sortedScopes)),
                        createdByUserId == null ? new SqlParameterValue(Types.BIGINT, null) : createdByUserId)
                .query(Long.class)
                .single();
        return new RegisteredClient(id, clientId.trim(), name.trim(), normalizedType, cleanUris, sortedScopes, true);
    }

    /**
     * Ensures a built-in public mobile OAuth2 client (StudentAccess, TeacherAccess, or FamilyAccess)
     * exists in {@code dbo.oauth_clients}. Idempotent and safe to call on discovery.
     */
    public void ensurePublicMobileClient(
            DataSource ds,
            String clientId,
            String displayName,
            String redirectUri,
            Set<String> allowedScopes) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        Integer existing = jdbc.sql("SELECT COUNT(*) FROM dbo.oauth_clients WHERE client_id = ?")
                .param(clientId)
                .query(Integer.class)
                .single();
        if (existing != null && existing > 0) {
            return;
        }
        registerClient(ds, null, clientId, displayName, "public", null, List.of(redirectUri), allowedScopes);
    }

    /**
     * Validates an authorization request (active client, exact {@code redirect_uri}, {@code response_type=code},
     * {@code S256} PKCE challenge, active user, permitted scopes) WITHOUT issuing anything. The consent page
     * ({@code GET /oauth/authorize}) uses this; it never writes a row.
     */
    public AuthorizationPreview validateAuthorizationRequest(
            DataSource ds,
            long authenticatedUserId,
            String responseType,
            String clientId,
            String redirectUri,
            String scopeParameter,
            String codeChallenge,
            String codeChallengeMethod) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        ClientRow client = validateAuthorizationRequest(
                jdbc, authenticatedUserId, responseType, clientId, redirectUri, codeChallenge, codeChallengeMethod);
        ScopeMatcher.ScopeDecision scopeDecision = ScopeMatcher.authorize(client.allowedScopes(), scopeParameter);
        if (!scopeDecision.granted()) {
            throw new OAuthException(OAuthErrorCode.INVALID_SCOPE, "Requested scope is invalid or not permitted.");
        }
        return new AuthorizationPreview(
                client.id(), client.clientId(), client.name(), redirectUri, scopeDecision.scopes());
    }

    /**
     * Validates only the client and exact {@code redirect_uri}; used before redirecting an
     * {@code access_denied} error back to a client (never redirect to an unvalidated URI).
     */
    public AuthorizationPreview validateClientAndRedirect(DataSource ds, String clientId, String redirectUri) {
        Objects.requireNonNull(ds, "ds");
        ClientRow client = findActiveClient(JdbcClient.create(ds), clientId)
                .orElseThrow(() -> new OAuthException(OAuthErrorCode.INVALID_CLIENT, "Unknown or inactive OAuth client."));
        requireRegisteredRedirect(client, redirectUri);
        return new AuthorizationPreview(client.id(), client.clientId(), client.name(), redirectUri, Set.of());
    }

    private ClientRow validateAuthorizationRequest(
            JdbcClient jdbc,
            long authenticatedUserId,
            String responseType,
            String clientId,
            String redirectUri,
            String codeChallenge,
            String codeChallengeMethod) {
        ClientRow client = findActiveClient(jdbc, clientId)
                .orElseThrow(() -> new OAuthException(OAuthErrorCode.INVALID_CLIENT, "Unknown or inactive OAuth client."));
        requireRegisteredRedirect(client, redirectUri);
        if (!"code".equals(responseType)) {
            throw new OAuthException(OAuthErrorCode.UNSUPPORTED_RESPONSE_TYPE, "response_type must be code.");
        }
        if (!PkceVerifier.METHOD_S256.equals(codeChallengeMethod)) {
            throw new OAuthException(OAuthErrorCode.INVALID_REQUEST, "PKCE code_challenge_method must be S256.");
        }
        if (!PkceVerifier.isValidChallenge(codeChallenge)) {
            throw new OAuthException(OAuthErrorCode.INVALID_REQUEST, "Malformed PKCE S256 code_challenge.");
        }
        if (!isUserActive(jdbc, authenticatedUserId)) {
            throw new OAuthException(OAuthErrorCode.INVALID_GRANT, "User account is inactive.");
        }
        return client;
    }

    private static void requireRegisteredRedirect(ClientRow client, String redirectUri) {
        if (redirectUri == null || client.redirectUris().stream().noneMatch(u -> exactlyEqual(u, redirectUri))) {
            throw new OAuthException(OAuthErrorCode.INVALID_REQUEST, "Unregistered redirect_uri.");
        }
    }

    /**
     * Validates an authorization request and issues a single-use {@code S256} PKCE authorization code,
     * storing ONLY its SHA-256 {@code code_hash} in {@code dbo.oauth_auth_codes}. Callers must only reach this
     * after an explicit, CSRF-protected user approval.
     */
    public IssuedAuthorizationCode issueAuthorizationCode(
            DataSource ds,
            String districtSlug,
            long authenticatedUserId,
            String responseType,
            String clientId,
            String redirectUri,
            String scopeParameter,
            String codeChallenge,
            String codeChallengeMethod,
            String state) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(districtSlug, "districtSlug");

        JdbcClient jdbc = JdbcClient.create(ds);
        ClientRow client = validateAuthorizationRequest(
                jdbc, authenticatedUserId, responseType, clientId, redirectUri, codeChallenge, codeChallengeMethod);

        ScopeMatcher.ScopeDecision scopeDecision = ScopeMatcher.authorize(client.allowedScopes(), scopeParameter);
        if (!scopeDecision.granted()) {
            throw new OAuthException(OAuthErrorCode.INVALID_SCOPE, "Requested scope is invalid or not permitted.");
        }

        Instant now = nowMillis();
        Instant expiresAt = codePolicy.expiresAt(now);
        IssuedToken issuedCode = tokenGenerator.issue(TokenType.AUTHORIZATION_CODE);

        jdbc.sql("""
                INSERT INTO dbo.oauth_auth_codes
                    (code_hash, oauth_client_id, user_id, redirect_uri, scopes_json,
                     code_challenge, code_challenge_method, expires_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?, N'S256', ?, ?)
                """)
                .params(
                        issuedCode.tokenHash(),
                        client.id(),
                        authenticatedUserId,
                        redirectUri,
                        JSON.writeValueAsString(new ArrayList<>(scopeDecision.scopes())),
                        codeChallenge,
                        toUtcDateTime(expiresAt),
                        toUtcDateTime(now))
                .update();

        return new IssuedAuthorizationCode(
                issuedCode.rawToken(),
                issuedCode.tokenHash(),
                redirectUri,
                scopeDecision.scopes(),
                expiresAt,
                state);
    }

    /**
     * Exchanges a single-use authorization code + PKCE {@code code_verifier} for a short-lived access token
     * and rotating refresh token. Replaying an already-used code revokes all tokens minted from that code.
     */
    public IssuedTokenPair exchangeAuthorizationCode(
            DataSource ds,
            String districtSlug,
            String clientId,
            String rawClientSecret,
            String rawCode,
            String redirectUri,
            String codeVerifier) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(districtSlug, "districtSlug");

        JdbcClient jdbc = JdbcClient.create(ds);
        ClientRow client = authenticateClient(jdbc, clientId, rawClientSecret);

        Optional<String> codeHashOpt = OpaqueTokenGenerator.hashIfWellFormed(rawCode, TokenType.AUTHORIZATION_CODE);
        StoredAuthCode storedRow = codeHashOpt.flatMap(hash -> findStoredCode(jdbc, hash, districtSlug)).orElse(null);

        CodeRedemption verdict = codeEvaluator.redeem(
                storedRow == null ? null : storedRow.record(),
                districtSlug,
                client.clientId(),
                redirectUri,
                codeVerifier);

        return switch (verdict) {
            case CodeRedemption.Reject reject ->
                    throw new OAuthException(OAuthErrorCode.INVALID_GRANT, "Authorization code exchange refused.");
            case CodeRedemption.RevokeTokensIssuedFromCode replay -> {
                revokeTokensForAuthCode(jdbc, replay.codeHash(), nowMillis());
                throw new OAuthException(OAuthErrorCode.INVALID_GRANT, "Authorization code has already been used.");
            }
            case CodeRedemption.Redeem redeem -> redeemAtomically(ds, client, storedRow, redeem);
        };
    }

    /**
     * Rotates a refresh token into a fresh access + refresh token pair using
     * {@link RefreshTokenFamilyEvaluator}. Presenting a rotated refresh token revokes the entire family.
     */
    public IssuedTokenPair refreshTokens(
            DataSource ds,
            String districtSlug,
            String clientId,
            String rawClientSecret,
            String rawRefreshToken,
            String scopeParameter) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(districtSlug, "districtSlug");

        JdbcClient jdbc = JdbcClient.create(ds);
        ClientRow client = authenticateClient(jdbc, clientId, rawClientSecret);

        Optional<String> hashOpt = OpaqueTokenGenerator.hashIfWellFormed(rawRefreshToken, TokenType.REFRESH_TOKEN);
        StoredRefreshRow stored = hashOpt.flatMap(hash -> findStoredRefreshToken(jdbc, hash, districtSlug)).orElse(null);

        RefreshDecision decision = refreshEvaluator.evaluate(
                stored == null ? null : stored.record(),
                districtSlug,
                client.clientId(),
                scopeParameter != null && scopeParameter.isBlank() ? null : scopeParameter);

        return switch (decision.outcome()) {
            case REJECT -> {
                OAuthErrorCode err = switch (decision.reason()) {
                    case SCOPE_EMPTY, SCOPE_MALFORMED, SCOPE_WILDCARD, SCOPE_ESCALATION -> OAuthErrorCode.INVALID_SCOPE;
                    default -> OAuthErrorCode.INVALID_GRANT;
                };
                throw new OAuthException(err, "Refresh token rejected.");
            }
            case REVOKE_ENTIRE_FAMILY -> {
                revokeEntireFamily(jdbc, decision.familyId(), REASON_REFRESH_REUSE, nowMillis());
                throw new OAuthException(OAuthErrorCode.INVALID_GRANT, "Refresh token reuse detected; grant revoked.");
            }
            case ROTATE -> rotateAtomically(ds, client, stored, decision);
        };
    }

    /** Revokes an access or refresh token (RFC 7009); revoking a refresh token revokes its entire family. */
    public void revokeToken(DataSource ds, String clientId, String rawClientSecret, String rawToken) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        ClientRow client = authenticateClient(jdbc, clientId, rawClientSecret);
        if (rawToken == null || rawToken.isBlank()) {
            return;
        }
        String hash = OpaqueTokenGenerator.hash(rawToken.trim());
        Instant now = nowMillis();
        record Found(String tokenType, String familyId) {}
        Optional<Found> found = jdbc.sql("""
                SELECT token_type, family_id
                FROM dbo.oauth_tokens
                WHERE token_hash = ? AND oauth_client_id = ?
                """)
                .params(hash, client.id())
                .query((rs, n) -> new Found(rs.getString("token_type"), rs.getString("family_id")))
                .optional();
        if (found.isEmpty()) {
            return;
        }
        if ("refresh".equals(found.get().tokenType())) {
            revokeEntireFamily(jdbc, found.get().familyId(), REASON_FAMILY_REVOKED, now);
        } else {
            jdbc.sql("""
                    UPDATE dbo.oauth_tokens
                    SET revoked_at = ?, revoked_reason = ?
                    WHERE token_hash = ? AND oauth_client_id = ? AND revoked_at IS NULL
                    """)
                    .params(toUtcDateTime(now), REASON_CLIENT_REVOKED, hash, client.id())
                    .update();
        }
    }

    /**
     * Authenticates a {@code Bearer} access token against the bound district's {@code dbo.oauth_tokens}.
     * Returns empty if malformed, unknown, refresh-typed, expired, revoked, or owned by an inactive client/user.
     */
    public Optional<VerifiedAccessToken> verifyAccessToken(DataSource ds, String districtSlug, String rawAccessToken) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(districtSlug, "districtSlug");

        Optional<String> tokenHashOpt = OpaqueTokenGenerator.hashIfWellFormed(rawAccessToken, TokenType.ACCESS_TOKEN);
        if (tokenHashOpt.isEmpty()) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        JdbcClient jdbc = JdbcClient.create(ds);

        return jdbc.sql("""
                SELECT t.id, t.oauth_client_id, c.client_id, t.user_id, t.scopes_json, t.family_id, t.expires_at
                FROM dbo.oauth_tokens t
                JOIN dbo.oauth_clients c ON c.id = t.oauth_client_id AND c.active = 1
                JOIN dbo.users u ON u.id = t.user_id AND u.status = N'active'
                WHERE t.token_hash = ?
                  AND t.token_type = N'access'
                  AND t.revoked_at IS NULL
                  AND t.rotated_at IS NULL
                  AND NOT EXISTS (
                      SELECT 1
                      FROM dbo.oauth_tokens fam
                      WHERE fam.family_id = t.family_id
                        AND fam.revoked_reason IN (?, ?, ?)
                  )
                """)
                .params(tokenHashOpt.get(), REASON_CODE_REPLAY, REASON_REFRESH_REUSE, REASON_FAMILY_REVOKED)
                .query((rs, n) -> {
                    Instant expiresAt = fromUtcDateTime(rs.getObject("expires_at", LocalDateTime.class));
                    Set<String> scopes = parseScopesJson(rs.getString("scopes_json"));
                    return new VerifiedAccessToken(
                            rs.getLong("id"),
                            districtSlug,
                            rs.getLong("oauth_client_id"),
                            rs.getString("client_id"),
                            rs.getLong("user_id"),
                            scopes,
                            rs.getString("family_id"),
                            expiresAt);
                })
                .optional()
                .filter(tok -> now.isBefore(tok.expiresAt()));
    }

    // ---- Internals --------------------------------------------------------------------------------------

    private record ClientRow(
            long id,
            String clientId,
            String name,
            String clientType,
            String clientSecretHash,
            List<String> redirectUris,
            Set<String> allowedScopes) {}

    private record StoredAuthCode(long userId, AuthorizationCodeRecord record) {}

    private record StoredRefreshRow(long userId, String authCodeHash, RefreshTokenRecord record) {}

    /**
     * Result of a token-issuing transaction. A refusal that must leave revocations behind is returned as a value
     * (so the transaction COMMITS those revocations) and thrown only after the commit; throwing from inside the
     * {@link TransactionTemplate} callback would roll the revocation back and leave the minted tokens live.
     */
    private record TxOutcome(IssuedTokenPair issued, OAuthException refusal) {
        static TxOutcome issued(IssuedTokenPair pair) {
            return new TxOutcome(pair, null);
        }

        static TxOutcome refused(OAuthException refusal) {
            return new TxOutcome(null, refusal);
        }

        IssuedTokenPair orThrow() {
            if (refusal != null) {
                throw refusal;
            }
            return issued;
        }
    }

    private IssuedTokenPair redeemAtomically(
            DataSource ds,
            ClientRow client,
            StoredAuthCode stored,
            CodeRedemption.Redeem redeem) {
        TxOutcome outcome = new TransactionTemplate(new DataSourceTransactionManager(ds)).execute(status -> {
            JdbcClient jdbc = JdbcClient.create(ds);
            Instant usedAt = redeem.markUsed().usedAt().truncatedTo(ChronoUnit.MILLIS);
            int updated = jdbc.sql("""
                    UPDATE dbo.oauth_auth_codes
                    SET used_at = ?
                    WHERE code_hash = ? AND used_at IS NULL
                    """)
                    .params(toUtcDateTime(usedAt), redeem.markUsed().codeHash())
                    .update();
            if (updated != 1) {
                // A concurrent redemption won: revoke what it minted, and COMMIT that revocation.
                CodeRedemption.RevokeTokensIssuedFromCode lost = redeem.markUsed().lostCompareAndSet();
                revokeTokensForAuthCode(jdbc, lost.codeHash(), usedAt);
                return TxOutcome.refused(new OAuthException(
                        OAuthErrorCode.INVALID_GRANT, "Authorization code replay detected."));
            }
            if (stored == null || !isUserActive(jdbc, stored.userId())) {
                // No tokens exist yet, so there is nothing to revoke; roll the used_at mark back.
                throw new OAuthException(OAuthErrorCode.INVALID_GRANT, "User account is inactive.");
            }

            String familyId = UUID.randomUUID().toString();
            IssuedToken access = tokenGenerator.issue(TokenType.ACCESS_TOKEN);
            IssuedToken refresh = tokenGenerator.issue(TokenType.REFRESH_TOKEN);
            Instant accessExpires = usedAt.plus(refreshPolicy.accessTokenTtl());
            Instant refreshExpires = usedAt.plus(refreshPolicy.refreshTokenTtl());
            String scopesJson = JSON.writeValueAsString(new ArrayList<>(redeem.scopes()));

            insertTokenRow(jdbc, access.tokenHash(), "access", familyId, redeem.markUsed().codeHash(),
                    client.id(), stored.userId(), scopesJson, usedAt, accessExpires);
            insertTokenRow(jdbc, refresh.tokenHash(), "refresh", familyId, redeem.markUsed().codeHash(),
                    client.id(), stored.userId(), scopesJson, usedAt, refreshExpires);

            long expiresIn = Math.max(1L, Duration.between(usedAt, accessExpires).toSeconds());
            return TxOutcome.issued(new IssuedTokenPair(
                    access.rawToken(),
                    refresh.rawToken(),
                    "Bearer",
                    expiresIn,
                    redeem.scopes(),
                    familyId));
        });
        return Objects.requireNonNull(outcome, "transaction outcome").orThrow();
    }

    private IssuedTokenPair rotateAtomically(
            DataSource ds,
            ClientRow client,
            StoredRefreshRow stored,
            RefreshDecision decision) {
        TxOutcome outcome = new TransactionTemplate(new DataSourceTransactionManager(ds)).execute(status -> {
            JdbcClient jdbc = JdbcClient.create(ds);
            Instant now = nowMillis();
            int rotated = jdbc.sql("""
                    UPDATE dbo.oauth_tokens
                    SET rotated_at = ?
                    WHERE token_hash = ?
                      AND token_type = N'refresh'
                      AND rotated_at IS NULL
                      AND revoked_at IS NULL
                    """)
                    .params(toUtcDateTime(now), decision.rotation().presentedHash())
                    .update();
            if (rotated != 1) {
                // Concurrent reuse: revoke the family and COMMIT the revocation (never roll it back).
                RefreshDecision lost = decision.rotation().lostCompareAndSet();
                revokeEntireFamily(jdbc, lost.familyId(), REASON_REFRESH_REUSE, now);
                return TxOutcome.refused(new OAuthException(
                        OAuthErrorCode.INVALID_GRANT, "Concurrent refresh token reuse detected."));
            }
            if (stored == null || !isUserActive(jdbc, stored.userId())) {
                revokeEntireFamily(jdbc, decision.familyId(), REASON_FAMILY_REVOKED, now);
                return TxOutcome.refused(new OAuthException(
                        OAuthErrorCode.INVALID_GRANT, "User account is inactive."));
            }

            // Retire prior active access tokens in the family on rotation so only the new bearer stays live.
            jdbc.sql("""
                    UPDATE dbo.oauth_tokens
                    SET rotated_at = ?
                    WHERE family_id = ?
                      AND token_type = N'access'
                      AND rotated_at IS NULL
                      AND revoked_at IS NULL
                    """)
                    .params(toUtcDateTime(now), decision.familyId())
                    .update();

            IssuedToken newAccess = tokenGenerator.issue(TokenType.ACCESS_TOKEN);
            IssuedToken newRefresh = tokenGenerator.issue(TokenType.REFRESH_TOKEN);
            Instant accessExpiry = decision.newAccessExpiresAt().truncatedTo(ChronoUnit.MILLIS);
            Instant refreshExpiry = decision.newRefreshExpiresAt().truncatedTo(ChronoUnit.MILLIS);
            String scopesJson = JSON.writeValueAsString(new ArrayList<>(decision.grantedScopes()));

            insertTokenRow(jdbc, newAccess.tokenHash(), "access", decision.familyId(), stored.authCodeHash(),
                    client.id(), stored.userId(), scopesJson, now, accessExpiry);
            insertTokenRow(jdbc, newRefresh.tokenHash(), "refresh", decision.familyId(), stored.authCodeHash(),
                    client.id(), stored.userId(), scopesJson, now, refreshExpiry);

            long expiresIn = Math.max(1L, Duration.between(now, accessExpiry).toSeconds());
            return TxOutcome.issued(new IssuedTokenPair(
                    newAccess.rawToken(),
                    newRefresh.rawToken(),
                    "Bearer",
                    expiresIn,
                    decision.grantedScopes(),
                    decision.familyId()));
        });
        return Objects.requireNonNull(outcome, "transaction outcome").orThrow();
    }

    private static void insertTokenRow(
            JdbcClient jdbc,
            String tokenHash,
            String tokenType,
            String familyId,
            String authCodeHash,
            long oauthClientId,
            long userId,
            String scopesJson,
            Instant issuedAt,
            Instant expiresAt) {
        jdbc.sql("""
                INSERT INTO dbo.oauth_tokens
                    (token_hash, token_type, family_id, auth_code_hash, oauth_client_id, user_id,
                     scopes_json, issued_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)
                .params(
                        tokenHash,
                        tokenType,
                        familyId,
                        authCodeHash == null ? new SqlParameterValue(Types.NVARCHAR, null) : authCodeHash,
                        oauthClientId,
                        userId,
                        scopesJson,
                        toUtcDateTime(issuedAt),
                        toUtcDateTime(expiresAt))
                .update();
    }

    private static void revokeTokensForAuthCode(JdbcClient jdbc, String codeHash, Instant now) {
        List<String> families = jdbc.sql("""
                SELECT DISTINCT family_id
                FROM dbo.oauth_tokens
                WHERE auth_code_hash = ?
                """)
                .param(codeHash)
                .query(String.class)
                .list();
        for (String familyId : families) {
            revokeEntireFamily(jdbc, familyId, REASON_CODE_REPLAY, now);
        }
    }

    private static void revokeEntireFamily(JdbcClient jdbc, String familyId, String reason, Instant now) {
        if (familyId == null || familyId.isBlank()) {
            return;
        }
        jdbc.sql("""
                UPDATE dbo.oauth_tokens
                SET revoked_at = COALESCE(revoked_at, ?),
                    revoked_reason = ?
                WHERE family_id = ?
                """)
                .params(toUtcDateTime(now), reason, familyId)
                .update();
    }

    private static ClientRow authenticateClient(JdbcClient jdbc, String clientId, String rawClientSecret) {
        ClientRow client = findActiveClient(jdbc, clientId)
                .orElseThrow(() -> new OAuthException(OAuthErrorCode.INVALID_CLIENT, "Invalid OAuth client."));
        if ("confidential".equals(client.clientType())) {
            if (rawClientSecret == null || rawClientSecret.isBlank()) {
                throw new OAuthException(OAuthErrorCode.INVALID_CLIENT, "Confidential client secret is required.");
            }
            String presentedHash = OpaqueTokenGenerator.hash(rawClientSecret);
            if (!OpaqueTokenGenerator.hashesEqual(client.clientSecretHash(), presentedHash)) {
                throw new OAuthException(OAuthErrorCode.INVALID_CLIENT, "Invalid OAuth client credentials.");
            }
        }
        return client;
    }

    private static Optional<ClientRow> findActiveClient(JdbcClient jdbc, String clientId) {
        if (clientId == null || clientId.isBlank()) {
            return Optional.empty();
        }
        return jdbc.sql("""
                SELECT id, client_id, name, client_type, client_secret_hash, redirect_uris_json, allowed_scopes_json
                FROM dbo.oauth_clients
                WHERE client_id = ? AND active = 1
                """)
                .param(clientId.trim())
                .query((rs, n) -> new ClientRow(
                        rs.getLong("id"),
                        rs.getString("client_id"),
                        rs.getString("name"),
                        rs.getString("client_type"),
                        rs.getString("client_secret_hash"),
                        JSON.readValue(rs.getString("redirect_uris_json"), STRING_LIST),
                        parseScopesJson(rs.getString("allowed_scopes_json"))))
                .optional();
    }

    private static Optional<StoredAuthCode> findStoredCode(JdbcClient jdbc, String codeHash, String districtSlug) {
        return jdbc.sql("""
                SELECT ac.code_hash, ac.user_id, c.client_id, ac.redirect_uri, ac.scopes_json,
                       ac.code_challenge, ac.code_challenge_method, ac.created_at, ac.expires_at, ac.used_at
                FROM dbo.oauth_auth_codes ac
                JOIN dbo.oauth_clients c ON c.id = ac.oauth_client_id
                WHERE ac.code_hash = ?
                """)
                .param(codeHash)
                .query((rs, n) -> {
                    LocalDateTime usedLdt = rs.getObject("used_at", LocalDateTime.class);
                    AuthorizationCodeRecord record = new AuthorizationCodeRecord(
                            rs.getString("code_hash"),
                            districtSlug,
                            rs.getString("client_id"),
                            rs.getString("redirect_uri"),
                            rs.getString("code_challenge"),
                            rs.getString("code_challenge_method"),
                            parseScopesJson(rs.getString("scopes_json")),
                            fromUtcDateTime(rs.getObject("created_at", LocalDateTime.class)),
                            fromUtcDateTime(rs.getObject("expires_at", LocalDateTime.class)),
                            usedLdt == null ? null : fromUtcDateTime(usedLdt));
                    return new StoredAuthCode(rs.getLong("user_id"), record);
                })
                .optional();
    }

    private static Optional<StoredRefreshRow> findStoredRefreshToken(
            JdbcClient jdbc, String tokenHash, String districtSlug) {
        return jdbc.sql("""
                SELECT t.token_hash, t.family_id, t.auth_code_hash, t.user_id, c.client_id, t.scopes_json,
                       t.expires_at, t.rotated_at, t.revoked_at,
                       (SELECT MIN(f1.issued_at) FROM dbo.oauth_tokens f1 WHERE f1.family_id = t.family_id)
                           AS family_issued_at,
                       (SELECT MIN(f2.revoked_at) FROM dbo.oauth_tokens f2
                        WHERE f2.family_id = t.family_id
                          AND f2.revoked_reason IN (?, ?, ?))
                           AS family_revoked_at
                FROM dbo.oauth_tokens t
                JOIN dbo.oauth_clients c ON c.id = t.oauth_client_id
                WHERE t.token_hash = ?
                  AND t.token_type = N'refresh'
                """)
                .params(REASON_CODE_REPLAY, REASON_REFRESH_REUSE, REASON_FAMILY_REVOKED, tokenHash)
                .query((rs, n) -> {
                    LocalDateTime rotatedAt = rs.getObject("rotated_at", LocalDateTime.class);
                    LocalDateTime revokedAt = rs.getObject("revoked_at", LocalDateTime.class);
                    LocalDateTime familyRevokedLdt = rs.getObject("family_revoked_at", LocalDateTime.class);
                    RefreshTokenRecord.State state = revokedAt != null
                            ? RefreshTokenRecord.State.REVOKED
                            : rotatedAt != null ? RefreshTokenRecord.State.ROTATED : RefreshTokenRecord.State.ACTIVE;
                    RefreshTokenRecord rec = new RefreshTokenRecord(
                            rs.getString("token_hash"),
                            rs.getString("family_id"),
                            districtSlug,
                            rs.getString("client_id"),
                            parseScopesJson(rs.getString("scopes_json")),
                            fromUtcDateTime(rs.getObject("family_issued_at", LocalDateTime.class)),
                            fromUtcDateTime(rs.getObject("expires_at", LocalDateTime.class)),
                            state,
                            familyRevokedLdt == null ? null : fromUtcDateTime(familyRevokedLdt));
                    return new StoredRefreshRow(rs.getLong("user_id"), rs.getString("auth_code_hash"), rec);
                })
                .optional();
    }

    private static boolean isUserActive(JdbcClient jdbc, long userId) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND status = N'active'")
                .param(userId).query(Integer.class).single();
        return count != null && count > 0;
    }

    private static Set<String> parseScopesJson(String json) {
        if (json == null || json.isBlank()) {
            return Set.of();
        }
        return new TreeSet<>(JSON.readValue(json, STRING_LIST));
    }

    private Instant nowMillis() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    private static LocalDateTime toUtcDateTime(Instant instant) {
        return LocalDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }

    private static Instant fromUtcDateTime(LocalDateTime ldt) {
        return ldt.toInstant(ZoneOffset.UTC);
    }

    private static boolean exactlyEqual(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) {
            return false;
        }
        for (int i = 0; i < a.length(); i++) {
            if (a.charAt(i) != b.charAt(i)) {
                return false;
            }
        }
        return true;
    }
}
