package org.hydrogen.domain.integrations;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.integrations.IntegrationModels.ConnectionConfigRequest;
import org.hydrogen.domain.integrations.IntegrationModels.IntegrationConnection;
import org.hydrogen.domain.integrations.IntegrationModels.OAuthClientSummary;
import org.hydrogen.domain.integrations.IntegrationModels.SchoolScopeRow;
import org.hydrogen.domain.integrations.IntegrationModels.ServiceCatalogEntry;
import org.hydrogen.domain.integrations.IntegrationModels.WebhookEndpointSummary;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Manages external service connection lifecycle, {@link AuthSecrets} AES-256-GCM credential encryption
 * with district+service AAD binding and dual-secret rotation grace periods, SSRF/HTTPS endpoint validation,
 * per-school scope toggles, and platform OAuth/webhook summaries.
 */
public class IntegrationConnectionService {

    public static final String CIPHERTEXT_PREFIX = "aes256gcm:v1:sha256=";
    private static final int SHA256_HEX_LEN = 64;
    private static final int MAX_URL_LENGTH = 512;
    private static final Set<String> VALID_MODES = Set.of("live", "simulator", "csv_manual");
    private static final Pattern CANONICAL_IPV4 = Pattern.compile(
            "(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)");
    private static final Pattern NUMERIC_LABEL = Pattern.compile("\\d+|0[xX][0-9a-fA-F]*");

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<String>> LIST_TYPE = new TypeReference<>() {};

    private final IntegrationAccessService access;
    private final IntegrationRegistryService registry;
    private final AuthSecrets secrets;
    private final Clock clock;

    public IntegrationConnectionService(
            IntegrationAccessService access,
            IntegrationRegistryService registry,
            AuthSecrets secrets,
            Clock clock) {
        this.access = Objects.requireNonNull(access, "access");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.secrets = Objects.requireNonNull(secrets, "secrets");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ---- Queries ----------------------------------------------------------------------------------------

    public Map<String, IntegrationConnection> listConnections(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        access.requireHub(ds, actorUserId);
        Map<String, IntegrationConnection> map = new LinkedHashMap<>();
        JdbcClient.create(ds)
                .sql("""
                        SELECT id, service_key, status, transport_mode, endpoint_url, config_json,
                               credentials_ciphertext, previous_credentials_ciphertext,
                               rotation_grace_until, secret_expires_at, last_sync_at,
                               last_health_check_at, last_health_ok, last_health_latency_ms,
                               last_health_summary, updated_by_user_id, updated_at
                        FROM dbo.integration_connections
                        ORDER BY service_key
                        """)
                .query((rs, n) -> {
                    IntegrationConnection conn = mapConnection(rs);
                    map.put(conn.serviceKey(), conn);
                    return conn;
                })
                .list();
        return map;
    }

    public Optional<IntegrationConnection> findConnection(DataSource ds, long actorUserId, String serviceKey) {
        Objects.requireNonNull(ds, "ds");
        access.requireHub(ds, actorUserId);
        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        return findConnectionInternal(JdbcClient.create(ds), entry.serviceKey());
    }

    Optional<IntegrationConnection> findConnectionInternal(JdbcClient jdbc, String serviceKey) {
        return jdbc.sql("""
                        SELECT id, service_key, status, transport_mode, endpoint_url, config_json,
                               credentials_ciphertext, previous_credentials_ciphertext,
                               rotation_grace_until, secret_expires_at, last_sync_at,
                               last_health_check_at, last_health_ok, last_health_latency_ms,
                               last_health_summary, updated_by_user_id, updated_at
                        FROM dbo.integration_connections
                        WHERE service_key = ?
                        """)
                .param(serviceKey)
                .query((rs, n) -> mapConnection(rs))
                .optional();
    }

    // ---- Connect & Save Configuration -------------------------------------------------------------------

    public IntegrationConnection connectService(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            String serviceKey,
            ConnectionConfigRequest req,
            List<Long> enabledSchoolIds) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(req, "req");

        access.requireManage(ds, actorUserId);
        if (req.secretValue() != null && !req.secretValue().isBlank()) {
            access.requireCredentials(ds, actorUserId);
        }

        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        String mode = normalizeMode(req.transportMode(), "simulator");
        enforcePluginJarForLiveMode(entry, mode);
        String validatedUrl = validateEndpointUrl(req.endpointUrl(), "simulator".equals(mode) && req.allowLocalSimulatorEndpoint());
        String configJson = toJson(req.config());
        String ciphertext = (req.secretValue() != null && !req.secretValue().isBlank())
                ? encryptCredential(districtSlug, entry.serviceKey(), req.secretValue().trim())
                : null;
        Instant now = clock.instant();

        return inAuditedTx(ds, actorUserId, jdbc -> {
            Optional<IntegrationConnection> existing = findConnectionInternal(jdbc, entry.serviceKey());
            long connectionId;
            if (existing.isPresent()) {
                connectionId = existing.get().id();
                if (ciphertext != null) {
                    jdbc.sql("""
                                    UPDATE dbo.integration_connections
                                    SET status = N'connected',
                                        transport_mode = ?,
                                        endpoint_url = ?,
                                        config_json = ?,
                                        credentials_ciphertext = ?,
                                        previous_credentials_ciphertext = NULL,
                                        rotation_grace_until = NULL,
                                        secret_expires_at = ?,
                                        updated_by_user_id = ?,
                                        updated_at = ?
                                    WHERE id = ?
                                    """)
                            .param(mode)
                            .param(nullableNVarChar(validatedUrl))
                            .param(configJson)
                            .param(ciphertext)
                            .param(nullableUtc(req.secretExpiresAt()))
                            .param(actorUserId)
                            .param(toUtc(now))
                            .param(connectionId)
                            .update();
                } else {
                    jdbc.sql("""
                                    UPDATE dbo.integration_connections
                                    SET status = N'connected',
                                        transport_mode = ?,
                                        endpoint_url = ?,
                                        config_json = ?,
                                        secret_expires_at = COALESCE(?, secret_expires_at),
                                        updated_by_user_id = ?,
                                        updated_at = ?
                                    WHERE id = ?
                                    """)
                            .param(mode)
                            .param(nullableNVarChar(validatedUrl))
                            .param(configJson)
                            .param(nullableUtc(req.secretExpiresAt()))
                            .param(actorUserId)
                            .param(toUtc(now))
                            .param(connectionId)
                            .update();
                }
            } else {
                KeyHolder keys = new GeneratedKeyHolder();
                jdbc.sql("""
                                INSERT INTO dbo.integration_connections (
                                    service_key, status, transport_mode, endpoint_url, config_json,
                                    credentials_ciphertext, secret_expires_at, updated_by_user_id, created_at, updated_at
                                ) VALUES (?, N'connected', ?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .param(entry.serviceKey())
                        .param(mode)
                        .param(nullableNVarChar(validatedUrl))
                        .param(configJson)
                        .param(nullableNVarChar(ciphertext))
                        .param(nullableUtc(req.secretExpiresAt()))
                        .param(actorUserId)
                        .param(toUtc(now))
                        .param(toUtc(now))
                        .update(keys);
                connectionId = Objects.requireNonNull(keys.getKey()).longValue();
            }

            syncInitialSchoolScopes(jdbc, connectionId, enabledSchoolIds, now);
            appendLogInternal(jdbc, connectionId, "connect",
                    "Connected " + entry.descriptor().displayName() + " (" + mode + ")",
                    "succeeded", 0, 0, "Initial configuration saved.", false, false, null, actorUserId, now);
            return findConnectionInternal(jdbc, entry.serviceKey()).orElseThrow();
        });
    }

    public IntegrationConnection saveConfiguration(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            String serviceKey,
            ConnectionConfigRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(req, "req");

        access.requireManage(ds, actorUserId);
        boolean updatingSecret = req.secretValue() != null && !req.secretValue().isBlank();
        if (updatingSecret) {
            access.requireCredentials(ds, actorUserId);
        }

        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        String mode = normalizeMode(req.transportMode(), "simulator");
        enforcePluginJarForLiveMode(entry, mode);
        String validatedUrl = validateEndpointUrl(req.endpointUrl(), "simulator".equals(mode) && req.allowLocalSimulatorEndpoint());
        String configJson = toJson(req.config());
        String ciphertext = updatingSecret
                ? encryptCredential(districtSlug, entry.serviceKey(), req.secretValue().trim())
                : null;
        Instant now = clock.instant();

        return inAuditedTx(ds, actorUserId, jdbc -> {
            IntegrationConnection existing = findConnectionInternal(jdbc, entry.serviceKey())
                    .orElseThrow(() -> new IllegalStateException("Service is not connected: " + entry.serviceKey()));

            if (updatingSecret) {
                jdbc.sql("""
                                UPDATE dbo.integration_connections
                                SET transport_mode = ?,
                                    endpoint_url = ?,
                                    config_json = ?,
                                    credentials_ciphertext = ?,
                                    secret_expires_at = ?,
                                    updated_by_user_id = ?,
                                    updated_at = ?
                                WHERE id = ?
                                """)
                        .param(mode)
                        .param(nullableNVarChar(validatedUrl))
                        .param(configJson)
                        .param(ciphertext)
                        .param(nullableUtc(req.secretExpiresAt()))
                        .param(actorUserId)
                        .param(toUtc(now))
                        .param(existing.id())
                        .update();
            } else {
                jdbc.sql("""
                                UPDATE dbo.integration_connections
                                SET transport_mode = ?,
                                    endpoint_url = ?,
                                    config_json = ?,
                                    secret_expires_at = COALESCE(?, secret_expires_at),
                                    updated_by_user_id = ?,
                                    updated_at = ?
                                WHERE id = ?
                                """)
                        .param(mode)
                        .param(nullableNVarChar(validatedUrl))
                        .param(configJson)
                        .param(nullableUtc(req.secretExpiresAt()))
                        .param(actorUserId)
                        .param(toUtc(now))
                        .param(existing.id())
                        .update();
            }

            appendLogInternal(jdbc, existing.id(), "config_update",
                    "Updated configuration (" + mode + ")",
                    "succeeded", 0, 0,
                    updatingSecret ? "Configuration and encrypted credential updated." : "Configuration updated.",
                    false, false, null, actorUserId, now);
            return findConnectionInternal(jdbc, entry.serviceKey()).orElseThrow();
        });
    }

    // ---- Dual-Secret Credential Rotation ----------------------------------------------------------------

    public IntegrationConnection rotateSecret(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            String serviceKey,
            String newRawSecret,
            int graceHours,
            Instant newExpiresAt) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(districtSlug, "districtSlug");
        access.requireCredentials(ds, actorUserId);

        if (newRawSecret == null || newRawSecret.isBlank()) {
            throw new IllegalArgumentException("New secret value is required.");
        }
        if (graceHours < 0 || graceHours > 168) {
            throw new IllegalArgumentException("Rotation grace period must be between 0 and 168 hours.");
        }
        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        String newCiphertext = encryptCredential(districtSlug, entry.serviceKey(), newRawSecret.trim());
        Instant now = clock.instant();
        Instant graceUntil = graceHours > 0 ? now.plus(Duration.ofHours(graceHours)) : null;

        return inAuditedTx(ds, actorUserId, jdbc -> {
            IntegrationConnection existing = findConnectionInternal(jdbc, entry.serviceKey())
                    .orElseThrow(() -> new IllegalStateException("Service is not connected: " + entry.serviceKey()));
            String currentCipher = jdbc.sql("SELECT credentials_ciphertext FROM dbo.integration_connections WHERE id = ?")
                    .param(existing.id())
                    .query(String.class)
                    .optional()
                    .orElse(null);

            String previousCipher = (graceHours > 0 && currentCipher != null && !currentCipher.isBlank())
                    ? currentCipher : null;

            jdbc.sql("""
                            UPDATE dbo.integration_connections
                            SET credentials_ciphertext = ?,
                                previous_credentials_ciphertext = ?,
                                rotation_grace_until = ?,
                                secret_expires_at = ?,
                                updated_by_user_id = ?,
                                updated_at = ?
                            WHERE id = ?
                            """)
                    .param(newCiphertext)
                    .param(nullableNVarChar(previousCipher))
                    .param(nullableUtc(graceUntil))
                    .param(nullableUtc(newExpiresAt))
                    .param(actorUserId)
                    .param(toUtc(now))
                    .param(existing.id())
                    .update();

            String summary = graceHours > 0
                    ? "Rotated credential with " + graceHours + "-hour dual-key grace period."
                    : "Rotated credential with immediate cutover.";
            appendLogInternal(jdbc, existing.id(), "secret_rotate",
                    "Credential rotated", "succeeded", 0, 0, summary, false, false, null, actorUserId, now);
            return findConnectionInternal(jdbc, entry.serviceKey()).orElseThrow();
        });
    }

    /**
     * Decrypts active credential(s) for server-side workers. Returns 1 secret normally, or 2 secrets
     * (new primary first, then previous) while inside a dual-secret rotation grace period.
     */
    public List<String> decryptActiveCredentials(DataSource ds, String districtSlug, String serviceKey) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(districtSlug, "districtSlug");
        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        Instant now = clock.instant();

        record CipherRow(String primary, String previous, Instant graceUntil) {}
        Optional<CipherRow> opt = JdbcClient.create(ds)
                .sql("""
                        SELECT credentials_ciphertext, previous_credentials_ciphertext, rotation_grace_until
                        FROM dbo.integration_connections
                        WHERE service_key = ? AND status <> N'disabled'
                        """)
                .param(entry.serviceKey())
                .query((rs, n) -> new CipherRow(
                        rs.getString("credentials_ciphertext"),
                        rs.getString("previous_credentials_ciphertext"),
                        readUtcInstant(rs, "rotation_grace_until")))
                .optional();

        if (opt.isEmpty()) {
            return List.of();
        }
        CipherRow row = opt.get();
        List<String> out = new ArrayList<>(2);
        if (row.primary() != null && !row.primary().isBlank()) {
            out.add(decryptCredential(districtSlug, entry.serviceKey(), row.primary()));
        }
        if (row.previous() != null && !row.previous().isBlank()
                && row.graceUntil() != null && row.graceUntil().isAfter(now)) {
            out.add(decryptCredential(districtSlug, entry.serviceKey(), row.previous()));
        }
        return List.copyOf(out);
    }

    // ---- Pause, Resume & Disconnect ---------------------------------------------------------------------

    public IntegrationConnection setPaused(DataSource ds, long actorUserId, String serviceKey, boolean paused) {
        Objects.requireNonNull(ds, "ds");
        access.requireManage(ds, actorUserId);
        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        Instant now = clock.instant();

        return inAuditedTx(ds, actorUserId, jdbc -> {
            IntegrationConnection existing = findConnectionInternal(jdbc, entry.serviceKey())
                    .orElseThrow(() -> new IllegalStateException("Service is not connected: " + entry.serviceKey()));
            if ("disabled".equals(existing.status())) {
                throw new IllegalStateException("Cannot pause or resume a disconnected service.");
            }
            String nextStatus;
            if (paused) {
                nextStatus = "paused";
            } else {
                Integer openAttention = jdbc.sql("""
                                SELECT COUNT(*)
                                FROM dbo.integration_attention_items
                                WHERE connection_id = ? AND resolved_at IS NULL
                                """)
                        .param(existing.id())
                        .query(Integer.class)
                        .single();
                nextStatus = openAttention > 0 ? "attention" : "connected";
            }
            jdbc.sql("""
                            UPDATE dbo.integration_connections
                            SET status = ?, updated_by_user_id = ?, updated_at = ?
                            WHERE id = ?
                            """)
                    .param(nextStatus)
                    .param(actorUserId)
                    .param(toUtc(now))
                    .param(existing.id())
                    .update();

            appendLogInternal(jdbc, existing.id(), paused ? "pause" : "resume",
                    paused ? "Integration paused" : "Integration resumed",
                    "succeeded", 0, 0,
                    paused ? "Scheduled syncs held by administrator." : "Scheduled syncs restored (status: " + nextStatus + ").",
                    false, false, null, actorUserId, now);
            return findConnectionInternal(jdbc, entry.serviceKey()).orElseThrow();
        });
    }

    public IntegrationConnection disconnectService(DataSource ds, long actorUserId, String serviceKey) {
        Objects.requireNonNull(ds, "ds");
        access.requireManage(ds, actorUserId);
        access.requireCredentials(ds, actorUserId);
        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        Instant now = clock.instant();

        return inAuditedTx(ds, actorUserId, jdbc -> {
            IntegrationConnection existing = findConnectionInternal(jdbc, entry.serviceKey())
                    .orElseThrow(() -> new IllegalStateException("Service is not connected: " + entry.serviceKey()));

            jdbc.sql("""
                            UPDATE dbo.integration_connections
                            SET status = N'disabled',
                                credentials_ciphertext = NULL,
                                previous_credentials_ciphertext = NULL,
                                rotation_grace_until = NULL,
                                secret_expires_at = NULL,
                                updated_by_user_id = ?,
                                updated_at = ?
                            WHERE id = ?
                            """)
                    .param(actorUserId)
                    .param(toUtc(now))
                    .param(existing.id())
                    .update();

            jdbc.sql("""
                            UPDATE dbo.integration_attention_items
                            SET resolved_at = ?
                            WHERE connection_id = ? AND resolved_at IS NULL
                            """)
                    .param(toUtc(now))
                    .param(existing.id())
                    .update();

            appendLogInternal(jdbc, existing.id(), "disconnect",
                    "Disconnected " + entry.descriptor().displayName(),
                    "succeeded", 0, 0,
                    "Stored credentials revoked; append-only audit history preserved.",
                    false, false, null, actorUserId, now);
            return findConnectionInternal(jdbc, entry.serviceKey()).orElseThrow();
        });
    }

    // ---- Per-School Scope Management --------------------------------------------------------------------

    public List<SchoolScopeRow> listSchoolScopes(DataSource ds, long actorUserId, String serviceKey) {
        Objects.requireNonNull(ds, "ds");
        access.requireHub(ds, actorUserId);
        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        Optional<IntegrationConnection> conn = findConnectionInternal(JdbcClient.create(ds), entry.serviceKey());
        if (conn.isEmpty()) {
            return JdbcClient.create(ds)
                    .sql("SELECT id, name FROM dbo.schools WHERE active = 1 ORDER BY name, id")
                    .query((rs, n) -> new SchoolScopeRow(
                            rs.getLong("id"), rs.getString("name"), true, null, 0, null))
                    .list();
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT s.id AS school_id,
                               s.name AS school_name,
                               COALESCE(iss.enabled, CAST(0 AS BIT)) AS enabled,
                               iss.external_school_code,
                               COALESCE(iss.linked_record_count, 0) AS linked_record_count,
                               iss.last_activity_at
                        FROM dbo.schools AS s
                        LEFT JOIN dbo.integration_school_scopes AS iss
                               ON iss.school_id = s.id AND iss.connection_id = ?
                        WHERE s.active = 1
                        ORDER BY s.name, s.id
                        """)
                .param(conn.get().id())
                .query((rs, n) -> new SchoolScopeRow(
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getBoolean("enabled"),
                        rs.getString("external_school_code"),
                        rs.getInt("linked_record_count"),
                        readUtcInstant(rs, "last_activity_at")))
                .list();
    }

    public void toggleSchoolScope(DataSource ds, long actorUserId, String serviceKey, long schoolId, boolean enabled) {
        Objects.requireNonNull(ds, "ds");
        access.requireManage(ds, actorUserId);
        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        Instant now = clock.instant();

        inAuditedTx(ds, actorUserId, jdbc -> {
            IntegrationConnection conn = findConnectionInternal(jdbc, entry.serviceKey())
                    .orElseThrow(() -> new IllegalStateException("Service is not connected: " + entry.serviceKey()));
            int updated = jdbc.sql("""
                            UPDATE dbo.integration_school_scopes
                            SET enabled = ?, updated_at = ?
                            WHERE connection_id = ? AND school_id = ?
                            """)
                    .param(enabled)
                    .param(toUtc(now))
                    .param(conn.id())
                    .param(schoolId)
                    .update();
            if (updated == 0) {
                jdbc.sql("""
                                INSERT INTO dbo.integration_school_scopes (connection_id, school_id, enabled, updated_at)
                                VALUES (?, ?, ?, ?)
                                """)
                        .param(conn.id())
                        .param(schoolId)
                        .param(enabled)
                        .param(toUtc(now))
                        .update();
            }
            return null;
        });
    }

    public void updateSchoolExternalCode(
            DataSource ds, long actorUserId, String serviceKey, long schoolId, String externalCode) {
        Objects.requireNonNull(ds, "ds");
        access.requireManage(ds, actorUserId);
        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        String trimmed = externalCode == null || externalCode.isBlank() ? null : externalCode.trim();
        if (trimmed != null && trimmed.length() > 128) {
            throw new IllegalArgumentException("External school code must be 128 characters or fewer.");
        }
        Instant now = clock.instant();

        inAuditedTx(ds, actorUserId, jdbc -> {
            IntegrationConnection conn = findConnectionInternal(jdbc, entry.serviceKey())
                    .orElseThrow(() -> new IllegalStateException("Service is not connected: " + entry.serviceKey()));
            int updated = jdbc.sql("""
                            UPDATE dbo.integration_school_scopes
                            SET external_school_code = ?, updated_at = ?
                            WHERE connection_id = ? AND school_id = ?
                            """)
                    .param(nullableNVarChar(trimmed))
                    .param(toUtc(now))
                    .param(conn.id())
                    .param(schoolId)
                    .update();
            if (updated == 0) {
                jdbc.sql("""
                                INSERT INTO dbo.integration_school_scopes (connection_id, school_id, enabled, external_school_code, updated_at)
                                VALUES (?, ?, 1, ?, ?)
                                """)
                        .param(conn.id())
                        .param(schoolId)
                        .param(nullableNVarChar(trimmed))
                        .param(toUtc(now))
                        .update();
            }
            return null;
        });
    }

    // ---- Webhooks & OAuth 2.0 Application Summaries -----------------------------------------------------

    public List<WebhookEndpointSummary> listWebhookEndpoints(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        access.requireWebhooks(ds, actorUserId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, name, url, events_json, active, consecutive_failures
                        FROM dbo.webhook_endpoints
                        ORDER BY active DESC, name, id
                        """)
                .query((rs, n) -> new WebhookEndpointSummary(
                        rs.getLong("id"),
                        rs.getString("name"),
                        extractHostSafe(rs.getString("url")),
                        parseStringList(rs.getString("events_json")),
                        rs.getBoolean("active"),
                        rs.getInt("consecutive_failures")))
                .list();
    }

    public List<OAuthClientSummary> listOAuthClients(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        access.requireOAuthApps(ds, actorUserId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, client_id, name, logo_key, publisher_name, redirect_uris_json, allowed_scopes_json, active
                        FROM dbo.oauth_clients
                        ORDER BY active DESC, name, id
                        """)
                .query((rs, n) -> {
                    List<String> uris = parseStringList(rs.getString("redirect_uris_json"));
                    String host = uris.isEmpty() ? null : extractHostSafe(uris.getFirst());
                    return new OAuthClientSummary(
                            rs.getLong("id"),
                            rs.getString("client_id"),
                            rs.getString("name"),
                            rs.getString("logo_key"),
                            rs.getString("publisher_name"),
                            host,
                            parseStringList(rs.getString("allowed_scopes_json")),
                            rs.getBoolean("active"));
                })
                .list();
    }

    public void revokeOAuthClient(DataSource ds, long actorUserId, String clientId) {
        Objects.requireNonNull(ds, "ds");
        access.requireOAuthApps(ds, actorUserId);
        if (clientId == null || clientId.isBlank()) {
            throw new IllegalArgumentException("OAuth client_id is required.");
        }
        Instant now = clock.instant();
        inAuditedTx(ds, actorUserId, jdbc -> {
            jdbc.sql("UPDATE dbo.oauth_clients SET active = 0, updated_at = ? WHERE client_id = ?")
                    .param(toUtc(now))
                    .param(clientId.trim())
                    .update();
            return null;
        });
    }

    // ---- AuthSecrets AES-256-GCM Encryption & AAD Binding -----------------------------------------------

    public String encryptCredential(String districtSlug, String serviceKey, String rawSecret) {
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(serviceKey, "serviceKey");
        if (rawSecret == null || rawSecret.isBlank()) {
            throw new IllegalArgumentException("Credential value must not be blank.");
        }
        String sha256Hex = sha256Hex(rawSecret);
        byte[] sealed = secrets.encrypt(
                rawSecret.getBytes(StandardCharsets.UTF_8),
                credentialAad(districtSlug, serviceKey, sha256Hex));
        return CIPHERTEXT_PREFIX + sha256Hex + ":" + Base64.getUrlEncoder().withoutPadding().encodeToString(sealed);
    }

    public String decryptCredential(String districtSlug, String serviceKey, String envelope) {
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(serviceKey, "serviceKey");
        if (envelope == null || !envelope.startsWith(CIPHERTEXT_PREFIX)) {
            throw new IllegalArgumentException("Malformed integration credential envelope.");
        }
        int digestStart = CIPHERTEXT_PREFIX.length();
        int sepIdx = digestStart + SHA256_HEX_LEN;
        if (envelope.length() <= sepIdx + 1 || envelope.charAt(sepIdx) != ':') {
            throw new IllegalArgumentException("Malformed integration credential envelope.");
        }
        String expectedSha = envelope.substring(digestStart, sepIdx);
        byte[] cipherBytes = Base64.getUrlDecoder().decode(envelope.substring(sepIdx + 1));
        byte[] plainBytes = secrets.decrypt(cipherBytes, credentialAad(districtSlug, serviceKey, expectedSha));
        String rawSecret = new String(plainBytes, StandardCharsets.UTF_8);
        if (!expectedSha.equals(sha256Hex(rawSecret))) {
            throw new IllegalArgumentException("Credential digest verification failed.");
        }
        return rawSecret;
    }

    public static String credentialAad(String districtSlug, String serviceKey, String sha256Hex) {
        return "integration_connections|" + districtSlug + "|" + serviceKey + "|" + sha256Hex;
    }

    public static String extractDigestOrNull(String envelope) {
        if (envelope == null || !envelope.startsWith(CIPHERTEXT_PREFIX)) {
            return null;
        }
        int start = CIPHERTEXT_PREFIX.length();
        int end = start + SHA256_HEX_LEN;
        if (envelope.length() <= end || envelope.charAt(end) != ':') {
            return null;
        }
        return envelope.substring(start, end);
    }

    public static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    // ---- HTTPS & SSRF Endpoint Validation ---------------------------------------------------------------

    /**
     * Validates an external integration endpoint URL against HTTPS and SSRF rules.
     *
     * <p>Rejects plain {@code http://}, URL userinfo, queries/fragments, non-canonical IPv4 forms,
     * loopback ({@code 127.0.0.0/8}, {@code ::1}, {@code localhost}), link-local &amp; cloud metadata
     * ({@code 169.254.0.0/16}, {@code 169.254.169.254}, {@code fe80::/10}), RFC 1918 private ranges
     * ({@code 10/8}, {@code 172.16/12}, {@code 192.168/16}), CGNAT ({@code 100.64/10}), IPv6 ULA
     * ({@code fc00::/7}), and {@code .internal}/{@code .local} hosts — unless {@code allowLocalSimulator}
     * is explicitly enabled for a loopback simulator endpoint.
     */
    public static String validateEndpointUrl(String rawUrl, boolean allowLocalSimulator) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() > MAX_URL_LENGTH) {
            throw new IllegalArgumentException("Endpoint URL exceeds maximum length of 512 characters.");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x20 || c >= 0x7F) {
                throw new IllegalArgumentException("Endpoint URL contains invalid whitespace or control characters.");
            }
        }
        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Endpoint URL is malformed.");
        }
        if (!uri.isAbsolute() || uri.isOpaque()) {
            throw new IllegalArgumentException("Endpoint URL must be an absolute https:// address.");
        }
        if (uri.getRawUserInfo() != null || (uri.getRawAuthority() != null && uri.getRawAuthority().contains("@"))) {
            throw new IllegalArgumentException("Endpoint URL must not contain embedded userinfo credentials.");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Endpoint URL must not contain query parameters or fragments.");
        }

        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        boolean isHttps = "https".equals(scheme);
        boolean isHttp = "http".equals(scheme);
        if (!isHttps && !(allowLocalSimulator && isHttp)) {
            throw new IllegalArgumentException("Endpoint URL must use https://.");
        }

        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            throw new IllegalArgumentException("Endpoint URL must include a valid hostname.");
        }
        int port = uri.getPort();
        if (port < -1 || port == 0 || port > 65535) {
            throw new IllegalArgumentException("Endpoint URL specifies an invalid port.");
        }

        boolean hostIsLoopback = validateHostSsrf(rawHost, allowLocalSimulator);
        if (isHttp && !hostIsLoopback) {
            throw new IllegalArgumentException("Plain http:// is permitted only for local simulator loopback endpoints.");
        }
        return trimmed;
    }

    private static boolean validateHostSsrf(String rawHost, boolean allowLoopback) {
        if (rawHost.startsWith("[") && rawHost.endsWith("]")) {
            String inner = rawHost.substring(1, rawHost.length() - 1);
            if (inner.isEmpty() || inner.contains("%")) {
                throw new IllegalArgumentException("Endpoint URL IPv6 literal is invalid.");
            }
            InetAddress addr;
            try {
                addr = InetAddress.ofLiteral(inner);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Endpoint URL IPv6 literal is invalid.");
            }
            validateIpBytes(addr, allowLoopback);
            return addr.isLoopbackAddress();
        }

        String host = rawHost.toLowerCase(Locale.ROOT);
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.isEmpty() || host.length() > 253) {
            throw new IllegalArgumentException("Endpoint URL hostname is invalid.");
        }
        if ("localhost".equals(host) || host.endsWith(".localhost")) {
            if (!allowLoopback) {
                throw new IllegalArgumentException("Endpoint URL blocks loopback, private, and metadata hosts.");
            }
            return true;
        }
        if ("metadata.google.internal".equals(host) || host.endsWith(".internal") || host.endsWith(".local")) {
            throw new IllegalArgumentException("Endpoint URL blocks internal, private, and metadata hosts.");
        }

        String[] labels = host.split("\\.", -1);
        String lastLabel = labels[labels.length - 1];
        if (NUMERIC_LABEL.matcher(lastLabel).matches()) {
            if (!CANONICAL_IPV4.matcher(host).matches()) {
                throw new IllegalArgumentException("Endpoint URL rejects non-canonical numeric IP literals.");
            }
            InetAddress ipv4;
            try {
                ipv4 = InetAddress.ofLiteral(host);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Endpoint URL contains an invalid IPv4 address.");
            }
            validateIpBytes(ipv4, allowLoopback);
            return ipv4.isLoopbackAddress();
        }

        if (labels.length < 2) {
            throw new IllegalArgumentException("Endpoint URL must use a fully qualified public hostname.");
        }
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 63 || label.startsWith("-") || label.endsWith("-")) {
                throw new IllegalArgumentException("Endpoint URL hostname label is invalid.");
            }
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-';
                if (!ok) {
                    throw new IllegalArgumentException("Endpoint URL hostname contains disallowed characters.");
                }
            }
        }
        return false;
    }

    private static void validateIpBytes(InetAddress address, boolean allowLoopback) {
        if (address instanceof Inet4Address ipv4) {
            validateIpv4(ipv4.getAddress(), allowLoopback);
        } else if (address instanceof Inet6Address ipv6) {
            validateIpv6(ipv6.getAddress(), allowLoopback);
        } else {
            throw new IllegalArgumentException("Unsupported IP address family.");
        }
    }

    private static void validateIpv4(byte[] b, boolean allowLoopback) {
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        if (b0 == 127) {
            if (!allowLoopback) {
                throw new IllegalArgumentException("Endpoint URL blocks loopback, private, and metadata IP ranges.");
            }
            return;
        }
        boolean blocked = b0 == 0
                || b0 == 10
                || (b0 == 100 && b1 >= 64 && b1 <= 127)
                || (b0 == 169 && b1 == 254)
                || (b0 == 172 && b1 >= 16 && b1 <= 31)
                || (b0 == 192 && b1 == 168)
                || (b0 == 198 && (b1 == 18 || b1 == 19))
                || b0 >= 224;
        if (blocked) {
            throw new IllegalArgumentException("Endpoint URL blocks loopback, private, and metadata IP ranges.");
        }
    }

    private static void validateIpv6(byte[] b, boolean allowLoopback) {
        if (allZero(b, 0, 16)) {
            throw new IllegalArgumentException("Endpoint URL blocks unspecified IPv6 addresses.");
        }
        if (allZero(b, 0, 15) && b[15] == 1) {
            if (!allowLoopback) {
                throw new IllegalArgumentException("Endpoint URL blocks loopback, private, and metadata IP ranges.");
            }
            return;
        }
        boolean ipv4Mapped = allZero(b, 0, 10) && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF;
        boolean ipv4Compat = allZero(b, 0, 12);
        boolean nat64 = (b[0] & 0xFF) == 0x00 && (b[1] & 0xFF) == 0x64
                && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B && allZero(b, 4, 12);
        if (ipv4Mapped || ipv4Compat || nat64) {
            validateIpv4(new byte[] {b[12], b[13], b[14], b[15]}, false);
            return;
        }
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        boolean ula = (b0 & 0xFE) == 0xFC;
        boolean linkLocal = b0 == 0xFE && (b1 & 0xC0) == 0x80;
        boolean siteLocal = b0 == 0xFE && (b1 & 0xC0) == 0xC0;
        boolean multicast = b0 == 0xFF;
        if (ula || linkLocal || siteLocal || multicast) {
            throw new IllegalArgumentException("Endpoint URL blocks private, link-local, or multicast IPv6 ranges.");
        }
    }

    private static boolean allZero(byte[] b, int from, int to) {
        for (int i = from; i < to; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    // ---- Internal Helpers -------------------------------------------------------------------------------

    private static void enforcePluginJarForLiveMode(ServiceCatalogEntry entry, String mode) {
        if ("live".equals(mode) && entry.descriptor().requiresPluginJar() && !entry.pluginJarInstalled()) {
            throw new IllegalArgumentException(
                    "Live mode requires signed connector plugin JAR "
                            + entry.descriptor().expectedPluginJarName() + " to be installed.");
        }
    }

    private static String normalizeMode(String requested, String fallback) {
        String candidate = requested == null || requested.isBlank() ? fallback : requested.trim().toLowerCase(Locale.ROOT);
        if (!VALID_MODES.contains(candidate)) {
            throw new IllegalArgumentException("Unsupported transport mode: " + candidate);
        }
        return candidate;
    }

    private static void syncInitialSchoolScopes(
            JdbcClient jdbc, long connectionId, List<Long> enabledSchoolIds, Instant now) {
        List<Long> allSchools = jdbc.sql("SELECT id FROM dbo.schools WHERE active = 1")
                .query(Long.class)
                .list();
        Set<Long> enabledSet = enabledSchoolIds == null ? Set.copyOf(allSchools) : Set.copyOf(enabledSchoolIds);
        for (Long schoolId : allSchools) {
            boolean enabled = enabledSet.contains(schoolId);
            int updated = jdbc.sql("""
                            UPDATE dbo.integration_school_scopes
                            SET enabled = ?, updated_at = ?
                            WHERE connection_id = ? AND school_id = ?
                            """)
                    .param(enabled)
                    .param(toUtc(now))
                    .param(connectionId)
                    .param(schoolId)
                    .update();
            if (updated == 0) {
                jdbc.sql("""
                                INSERT INTO dbo.integration_school_scopes (connection_id, school_id, enabled, updated_at)
                                VALUES (?, ?, ?, ?)
                                """)
                        .param(connectionId)
                        .param(schoolId)
                        .param(enabled)
                        .param(toUtc(now))
                        .update();
            }
        }
    }

    static long appendLogInternal(
            JdbcClient jdbc,
            long connectionId,
            String operationType,
            String operationLabel,
            String status,
            int recordCount,
            Integer durationMs,
            String detailSummary,
            boolean containsMaskedPii,
            boolean retryable,
            Long retriedFromLogId,
            Long actorUserId,
            Instant now) {
        KeyHolder keys = new GeneratedKeyHolder();
        String corr = "int-" + UUID.randomUUID().toString().substring(0, 12);
        jdbc.sql("""
                        INSERT INTO dbo.integration_activity_logs (
                            connection_id, correlation_id, operation_type, operation_label, status,
                            record_count, duration_ms, detail_summary, contains_masked_pii,
                            retryable, retried_from_log_id, actor_user_id, created_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                .param(connectionId)
                .param(corr)
                .param(operationType)
                .param(truncate(operationLabel, 240))
                .param(status)
                .param(Math.max(0, recordCount))
                .param(nullableInt(durationMs))
                .param(nullableNVarChar(truncate(detailSummary, 600)))
                .param(containsMaskedPii)
                .param(retryable)
                .param(nullableBigInt(retriedFromLogId))
                .param(nullableBigInt(actorUserId))
                .param(toUtc(now))
                .update(keys);
        return Objects.requireNonNull(keys.getKey()).longValue();
    }

    private static IntegrationConnection mapConnection(ResultSet rs) throws SQLException {
        String primaryCipher = rs.getString("credentials_ciphertext");
        String prevCipher = rs.getString("previous_credentials_ciphertext");
        boolean lastOkRaw = rs.getBoolean("last_health_ok");
        Boolean lastHealthOk = rs.wasNull() ? null : lastOkRaw;
        int latRaw = rs.getInt("last_health_latency_ms");
        Integer latency = rs.wasNull() ? null : latRaw;
        long updByRaw = rs.getLong("updated_by_user_id");
        Long updatedBy = rs.wasNull() ? null : updByRaw;

        return new IntegrationConnection(
                rs.getLong("id"),
                rs.getString("service_key"),
                rs.getString("status"),
                rs.getString("transport_mode"),
                rs.getString("endpoint_url"),
                parseMap(rs.getString("config_json")),
                primaryCipher != null && !primaryCipher.isBlank(),
                extractDigestOrNull(primaryCipher),
                prevCipher != null && !prevCipher.isBlank(),
                readUtcInstant(rs, "rotation_grace_until"),
                readUtcInstant(rs, "secret_expires_at"),
                readUtcInstant(rs, "last_sync_at"),
                readUtcInstant(rs, "last_health_check_at"),
                lastHealthOk,
                latency,
                rs.getString("last_health_summary"),
                updatedBy,
                readUtcInstant(rs, "updated_at"));
    }

    static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }

    static LocalDateTime toUtc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    static SqlParameterValue nullableUtc(Instant instant) {
        return new SqlParameterValue(Types.TIMESTAMP, instant == null ? null : toUtc(instant));
    }

    static SqlParameterValue nullableNVarChar(String value) {
        return new SqlParameterValue(Types.NVARCHAR, value);
    }

    static SqlParameterValue nullableInt(Integer value) {
        return new SqlParameterValue(Types.INTEGER, value);
    }

    static SqlParameterValue nullableBigInt(Long value) {
        return new SqlParameterValue(Types.BIGINT, value);
    }

    static <T> T inAuditedTx(DataSource ds, Long actorUserId, Function<JdbcClient, T> work) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> inAuditedTx(ds, actorUserId, work));
        }
        Supplier<T> action = () -> work.apply(JdbcClient.create(ds));
        if (actorUserId == null || actorUserId <= 0) {
            return action.get();
        }
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, c -> action.get());
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Setting audit actor context", null, e);
        }
    }

    private static String toJson(Map<String, Object> config) {
        if (config == null || config.isEmpty()) {
            return "{}";
        }
        return JSON.writeValueAsString(config);
    }

    private static Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JSON.readValue(json, MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = JSON.readValue(json, LIST_TYPE);
            return parsed == null ? List.of() : parsed;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static String extractHostSafe(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        try {
            String host = URI.create(url).getHost();
            return host == null ? "" : host;
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max);
    }
}
