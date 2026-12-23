package org.hydrogen.domain.rostering;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.rostering.RosteringModels.CreatedClientResult;
import org.hydrogen.domain.rostering.RosteringModels.IssuedTokenResult;
import org.hydrogen.domain.rostering.RosteringModels.RosteringClientView;
import org.hydrogen.domain.rostering.RosteringModels.VerifiedRosteringToken;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * OAuth 2.0 {@code client_credentials} client lifecycle and Bearer token service for outbound
 * OneRoster 1.1 and 1.2 REST APIs ({@code dbo.rostering_oauth_clients}, {@code dbo.rostering_access_tokens}).
 *
 * <p>Client secrets and Bearer tokens are hashed with SHA-256 before storage and verified using
 * constant-time {@link MessageDigest#isEqual(byte[], byte[])}. Plaintext secrets are returned once
 * at creation or rotation and are never persisted or written to audit logs.
 */
@Service
public class OneRosterOAuthService {

    public static final String PERM_ROSTERING_MANAGE = "rostering.manage";
    public static final String PERM_INTEGRATIONS_MANAGE = "integrations.manage";

    public static final String SCOPE_ROSTER_READ = "roster.readonly";
    public static final String SCOPE_ROSTER_CORE_READ = "roster-core.readonly";
    public static final String SCOPE_DEMOGRAPHICS_READ = "demographics.readonly";
    public static final String SCOPE_GRADEBOOK_READ = "gradebook.readonly";
    public static final String SCOPE_GRADEBOOK_CREATEPUT = "gradebook.createput";

    public static final Set<String> ALL_CANONICAL_SCOPES = Set.of(
            SCOPE_ROSTER_READ,
            SCOPE_ROSTER_CORE_READ,
            SCOPE_DEMOGRAPHICS_READ,
            SCOPE_GRADEBOOK_READ,
            SCOPE_GRADEBOOK_CREATEPUT);

    public static final long TOKEN_TTL_SECONDS = 3600L;

    private static final SecureRandom RNG = new SecureRandom();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Exception raised during OAuth2 token issuance with an RFC 6749 error code and HTTP status. */
    public static final class OAuthTokenException extends RuntimeException {
        private final String errorCode;
        private final int httpStatus;

        public OAuthTokenException(String errorCode, String message, int httpStatus) {
            super(message);
            this.errorCode = errorCode;
            this.httpStatus = httpStatus;
        }

        public String errorCode() {
            return errorCode;
        }

        public int httpStatus() {
            return httpStatus;
        }
    }

    /**
     * Returns {@code true} if the integrations module is enabled and the active user holds
     * {@code rostering.manage} (or {@code integrations.manage}).
     */
    public boolean hasManagePermission(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return false;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Boolean moduleEnabled = jdbc.sql(
                        "SELECT enabled FROM dbo.district_modules WHERE module_key COLLATE DATABASE_DEFAULT = N'integrations'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
        if (!Boolean.TRUE.equals(moduleEnabled)) {
            return false;
        }
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (N'rostering.manage', N'integrations.manage')
                        """)
                .param(userId)
                .query(Integer.class)
                .optional()
                .orElse(0);
        return count != null && count > 0;
    }

    /** Creates a new active OAuth2 client and returns its one-time plaintext secret. */
    public CreatedClientResult createClient(
            DataSource ds,
            long actorUserId,
            String name,
            String oneRosterVersion,
            Collection<String> allowedScopes,
            Collection<Long> schoolScopeIds) {
        Objects.requireNonNull(ds, "ds");
        String cleanName = name == null ? "" : name.trim();
        if (cleanName.isEmpty() || cleanName.length() > 160) {
            throw new IllegalArgumentException("Client name must be between 1 and 160 characters.");
        }
        String cleanVersion = normalizeVersion(oneRosterVersion);
        List<String> normalizedScopes = normalizeScopeCollection(allowedScopes);
        if (normalizedScopes.isEmpty()) {
            normalizedScopes = List.of(SCOPE_ROSTER_READ, SCOPE_DEMOGRAPHICS_READ);
        }
        List<Long> cleanSchools = normalizeSchoolIds(schoolScopeIds);
        String schoolJson = JSON.writeValueAsString(cleanSchools);
        String scopesText = String.join(" ", normalizedScopes);

        String clientId = "or_" + randomUrlSafe(18);
        String plaintextSecret = "hsec_" + randomUrlSafe(32);
        String secretHash = sha256Hex(plaintextSecret);

        long insertedId;
        try {
            insertedId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.rostering_oauth_clients
                            (client_id, name, secret_hash_sha256, allowed_scopes, oneroster_version,
                             school_scope_ids_json, active, created_by_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, 1, ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setString(1, clientId);
                    ps.setString(2, cleanName);
                    ps.setString(3, secretHash);
                    ps.setString(4, scopesText);
                    ps.setString(5, cleanVersion);
                    ps.setString(6, schoolJson);
                    ps.setLong(7, actorUserId);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new SQLException("Failed to read generated rostering_oauth_clients id.");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Could not create OneRoster OAuth2 client.", ex);
        }

        RosteringClientView view = findClientById(ds, insertedId)
                .orElseThrow(() -> new IllegalStateException("Created client could not be reloaded."));
        return new CreatedClientResult(view, plaintextSecret);
    }

    /** Lists all configured OneRoster OAuth2 clients (newest first). */
    public List<RosteringClientView> listClients(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, client_id, name, allowed_scopes, oneroster_version,
                               school_scope_ids_json, active, created_by_user_id,
                               last_used_at, rotated_at, created_at, updated_at
                        FROM dbo.rostering_oauth_clients
                        ORDER BY active DESC, id DESC
                        """)
                .query(OneRosterOAuthService::mapClientRow)
                .list();
    }

    /** Finds a single OAuth2 client by primary key. */
    public Optional<RosteringClientView> findClientById(DataSource ds, long clientPkId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, client_id, name, allowed_scopes, oneroster_version,
                               school_scope_ids_json, active, created_by_user_id,
                               last_used_at, rotated_at, created_at, updated_at
                        FROM dbo.rostering_oauth_clients
                        WHERE id = ?
                        """)
                .param(clientPkId)
                .query(OneRosterOAuthService::mapClientRow)
                .optional();
    }

    /** Rotates a client's secret, revokes its existing tokens, and returns the new one-time plaintext secret. */
    public CreatedClientResult rotateSecret(DataSource ds, long actorUserId, long clientPkId) {
        Objects.requireNonNull(ds, "ds");
        String plaintextSecret = "hsec_" + randomUrlSafe(32);
        String secretHash = sha256Hex(plaintextSecret);

        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                int rows;
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.rostering_oauth_clients
                        SET secret_hash_sha256 = ?,
                            rotated_at = SYSUTCDATETIME(),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND active = 1
                        """)) {
                    ps.setString(1, secretHash);
                    ps.setLong(2, clientPkId);
                    rows = ps.executeUpdate();
                }
                if (rows > 0) {
                    try (PreparedStatement revoke = conn.prepareStatement("""
                            UPDATE dbo.rostering_access_tokens
                            SET revoked_at = SYSUTCDATETIME()
                            WHERE client_pk_id = ? AND revoked_at IS NULL
                            """)) {
                        revoke.setLong(1, clientPkId);
                        revoke.executeUpdate();
                    }
                }
                return rows;
            });
            if (updated == 0) {
                throw new IllegalArgumentException("Active OAuth2 client not found: " + clientPkId);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Could not rotate OAuth2 client secret.", ex);
        }

        RosteringClientView view = findClientById(ds, clientPkId)
                .orElseThrow(() -> new IllegalStateException("Rotated client could not be reloaded."));
        return new CreatedClientResult(view, plaintextSecret);
    }

    /** Deactivates a client and revokes all of its outstanding Bearer tokens. */
    public void revokeClient(DataSource ds, long actorUserId, long clientPkId) {
        Objects.requireNonNull(ds, "ds");
        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                int rows;
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.rostering_oauth_clients
                        SET active = 0,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setLong(1, clientPkId);
                    rows = ps.executeUpdate();
                }
                if (rows > 0) {
                    try (PreparedStatement revoke = conn.prepareStatement("""
                            UPDATE dbo.rostering_access_tokens
                            SET revoked_at = SYSUTCDATETIME()
                            WHERE client_pk_id = ? AND revoked_at IS NULL
                            """)) {
                        revoke.setLong(1, clientPkId);
                        revoke.executeUpdate();
                    }
                }
                return rows;
            });
            if (updated == 0) {
                throw new IllegalArgumentException("OAuth2 client not found: " + clientPkId);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Could not revoke OAuth2 client.", ex);
        }
    }

    /**
     * Exchanges {@code client_id} and {@code client_secret} for a short-lived (3600 s) opaque Bearer token.
     */
    public IssuedTokenResult issueToken(
            DataSource ds, String clientId, String clientSecret, String requestedScope) {
        Objects.requireNonNull(ds, "ds");
        if (clientId == null || clientId.isBlank() || clientSecret == null || clientSecret.isBlank()) {
            throw new OAuthTokenException("invalid_client", "Client credentials are required.", 401);
        }

        record ClientRow(long id, String secretHash, String allowedScopes, boolean active) {}
        Optional<ClientRow> found = JdbcClient.create(ds)
                .sql("""
                        SELECT id, secret_hash_sha256, allowed_scopes, active
                        FROM dbo.rostering_oauth_clients
                        WHERE client_id = ?
                        """)
                .param(clientId.trim())
                .query((rs, n) -> new ClientRow(
                        rs.getLong("id"),
                        rs.getString("secret_hash_sha256"),
                        rs.getString("allowed_scopes"),
                        rs.getBoolean("active")))
                .optional();

        if (found.isEmpty() || !found.get().active()) {
            throw new OAuthTokenException("invalid_client", "Invalid client credentials.", 401);
        }

        String presentedHash = sha256Hex(clientSecret);
        byte[] expectedBytes = found.get().secretHash().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII);
        byte[] presentedBytes = presentedHash.getBytes(StandardCharsets.US_ASCII);
        if (!MessageDigest.isEqual(expectedBytes, presentedBytes)) {
            throw new OAuthTokenException("invalid_client", "Invalid client credentials.", 401);
        }

        Set<String> allowed = new LinkedHashSet<>(parseScopeString(found.get().allowedScopes()));
        List<String> granted = new ArrayList<>();
        if (requestedScope == null || requestedScope.isBlank()) {
            granted.addAll(allowed);
        } else {
            for (String token : requestedScope.trim().split("\\s+")) {
                String canonical = normalizeScope(token);
                if (!ALL_CANONICAL_SCOPES.contains(canonical) || !allowed.contains(canonical)) {
                    throw new OAuthTokenException("invalid_scope", "Requested scope is not permitted: " + token, 400);
                }
                if (!granted.contains(canonical)) {
                    granted.add(canonical);
                }
            }
        }

        String rawToken = "hort_" + randomUrlSafe(32);
        String tokenHash = sha256Hex(rawToken);
        String grantedText = String.join(" ", granted);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        Instant expiresAt = now.plusSeconds(TOKEN_TTL_SECONDS);

        JdbcClient.create(ds)
                .sql("""
                        INSERT INTO dbo.rostering_access_tokens (client_pk_id, token_hash_sha256, scopes, expires_at)
                        VALUES (?, ?, ?, ?)
                        """)
                .params(found.get().id(), tokenHash, grantedText,
                        Timestamp.valueOf(LocalDateTime.ofInstant(expiresAt, ZoneOffset.UTC)))
                .update();

        return new IssuedTokenResult(rawToken, "Bearer", TOKEN_TTL_SECONDS, grantedText, expiresAt);
    }

    /** Verifies a Bearer token and safely updates {@code last_used_at} on its parent client. */
    public Optional<VerifiedRosteringToken> verifyBearerToken(DataSource ds, String rawToken) {
        Objects.requireNonNull(ds, "ds");
        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        String tokenHash = sha256Hex(rawToken.trim());
        JdbcClient jdbc = JdbcClient.create(ds);

        Optional<VerifiedRosteringToken> verified = jdbc.sql("""
                        SELECT t.id AS token_id,
                               t.client_pk_id,
                               t.scopes,
                               t.expires_at,
                               c.client_id,
                               c.name,
                               c.oneroster_version,
                               c.school_scope_ids_json,
                               c.created_by_user_id
                        FROM dbo.rostering_access_tokens AS t
                        JOIN dbo.rostering_oauth_clients AS c ON c.id = t.client_pk_id
                        WHERE t.token_hash_sha256 = ?
                          AND t.revoked_at IS NULL
                          AND t.expires_at > SYSUTCDATETIME()
                          AND c.active = 1
                        """)
                .param(tokenHash)
                .query((rs, n) -> {
                    long createdBy = rs.getLong("created_by_user_id");
                    Long createdByObj = rs.wasNull() ? null : createdBy;
                    return new VerifiedRosteringToken(
                            rs.getLong("token_id"),
                            rs.getLong("client_pk_id"),
                            rs.getString("client_id"),
                            rs.getString("name"),
                            new LinkedHashSet<>(parseScopeString(rs.getString("scopes"))),
                            rs.getString("oneroster_version"),
                            new LinkedHashSet<>(parseSchoolIdsJson(rs.getString("school_scope_ids_json"))),
                            createdByObj,
                            toInstant(rs.getTimestamp("expires_at")));
                })
                .optional();

        if (verified.isPresent()) {
            try {
                jdbc.sql("UPDATE dbo.rostering_oauth_clients SET last_used_at = SYSUTCDATETIME() WHERE id = ?")
                        .param(verified.get().clientPkId())
                        .update();
            } catch (RuntimeException ignored) {
                // Non-fatal telemetry update (e.g. if connection is read-only or under contention).
            }
        }
        return verified;
    }

    /** Normalizes full IMS OneRoster 1.1/1.2 scope URIs and short aliases to canonical scope keys. */
    public static String normalizeScope(String rawScope) {
        if (rawScope == null) {
            return "";
        }
        String s = rawScope.trim().toLowerCase(Locale.ROOT);
        return switch (s) {
            case "roster.readonly",
                 "https://purl.imsglobal.org/spec/or/v1p1/scope/roster.readonly",
                 "https://purl.imsglobal.org/spec/or/v1p2/scope/roster.readonly" -> SCOPE_ROSTER_READ;
            case "roster-core.readonly",
                 "https://purl.imsglobal.org/spec/or/v1p1/scope/roster-core.readonly",
                 "https://purl.imsglobal.org/spec/or/v1p2/scope/roster-core.readonly" -> SCOPE_ROSTER_CORE_READ;
            case "demographics.readonly",
                 "roster-demographics.readonly",
                 "https://purl.imsglobal.org/spec/or/v1p1/scope/roster-demographics.readonly",
                 "https://purl.imsglobal.org/spec/or/v1p2/scope/roster-demographics.readonly" -> SCOPE_DEMOGRAPHICS_READ;
            case "gradebook.readonly",
                 "https://purl.imsglobal.org/spec/or/v1p1/scope/gradebook.readonly",
                 "https://purl.imsglobal.org/spec/or/v1p2/scope/gradebook.readonly" -> SCOPE_GRADEBOOK_READ;
            case "gradebook.createput",
                 "gradebook.write",
                 "https://purl.imsglobal.org/spec/or/v1p1/scope/gradebook.createput",
                 "https://purl.imsglobal.org/spec/or/v1p2/scope/gradebook.createput" -> SCOPE_GRADEBOOK_CREATEPUT;
            default -> s;
        };
    }

    static String sha256Hex(String input) {
        return sha256Hex(input.getBytes(StandardCharsets.UTF_8));
    }

    static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String randomUrlSafe(int numBytes) {
        byte[] buf = new byte[numBytes];
        RNG.nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    private static String normalizeVersion(String raw) {
        if (raw == null || raw.isBlank()) {
            return "both";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "1.1", "v1p1" -> "1.1";
            case "1.2", "v1p2" -> "1.2";
            case "both" -> "both";
            default -> throw new IllegalArgumentException("Unsupported OneRoster version setting: " + raw);
        };
    }

    private static List<String> normalizeScopeCollection(Collection<String> rawScopes) {
        List<String> out = new ArrayList<>();
        if (rawScopes == null) {
            return out;
        }
        for (String item : rawScopes) {
            if (item == null || item.isBlank()) {
                continue;
            }
            for (String token : item.trim().split("[\\s,]+")) {
                String canonical = normalizeScope(token);
                if (ALL_CANONICAL_SCOPES.contains(canonical) && !out.contains(canonical)) {
                    out.add(canonical);
                }
            }
        }
        return out;
    }

    private static List<String> parseScopeString(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return normalizeScopeCollection(List.of(raw));
    }

    private static List<Long> normalizeSchoolIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        Set<Long> out = new LinkedHashSet<>();
        for (Long id : ids) {
            if (id != null && id > 0) {
                out.add(id);
            }
        }
        return List.copyOf(out);
    }

    private static List<Long> parseSchoolIdsJson(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = JSON.readTree(json);
            if (root == null || !root.isArray()) {
                return List.of();
            }
            List<Long> out = new ArrayList<>();
            for (JsonNode item : root) {
                long v = item.isIntegralNumber() ? item.longValue() : -1L;
                if (v > 0) {
                    out.add(v);
                }
            }
            return List.copyOf(out);
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    private static RosteringClientView mapClientRow(ResultSet rs, int rowNum) throws SQLException {
        long createdBy = rs.getLong("created_by_user_id");
        Long createdByObj = rs.wasNull() ? null : createdBy;
        return new RosteringClientView(
                rs.getLong("id"),
                rs.getString("client_id"),
                rs.getString("name"),
                parseScopeString(rs.getString("allowed_scopes")),
                rs.getString("oneroster_version"),
                parseSchoolIdsJson(rs.getString("school_scope_ids_json")),
                rs.getBoolean("active"),
                createdByObj,
                toInstant(rs.getTimestamp("last_used_at")),
                toInstant(rs.getTimestamp("rotated_at")),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }
}
