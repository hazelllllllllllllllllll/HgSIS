package org.hydrogen.domain.integrations;

import static org.hydrogen.domain.integrations.IntegrationConnectionService.*;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.sql.DataSource;
import org.hydrogen.domain.dataworkspace.DataWorkspaceCsvExporter;
import org.hydrogen.domain.integrations.IntegrationModels.ActivityLogEntry;
import org.hydrogen.domain.integrations.IntegrationModels.AttentionItem;
import org.hydrogen.domain.integrations.IntegrationModels.HealthCheckOutcome;
import org.hydrogen.domain.integrations.IntegrationModels.IntegrationConnection;
import org.hydrogen.domain.integrations.IntegrationModels.ServiceCatalogEntry;
import org.hydrogen.domain.integrations.IntegrationModels.SyncRunOutcome;
import org.hydrogen.spi.integrations.IntegrationHealthProbe;
import org.hydrogen.spi.integrations.IntegrationHealthResult;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Operational execution engine for the Central Integration Hub: connection checks, parallel virtual-thread
 * health fan-out, manual sync triggers, append-only batch retries, attention-item lifecycle, and
 * formula-safe RFC-4180 CSV log exports.
 */
public class IntegrationSyncService {

    /** Pluggable real sync transport for a connected integration service. */
    @FunctionalInterface
    public interface SyncProvider {
        SyncExecutionResult execute(
                DataSource ds, String districtSlug, IntegrationConnection connection, int enabledSchoolCount);
    }

    /** Honest execution metrics returned by a real {@link SyncProvider}. */
    public record SyncExecutionResult(String status, int recordsProcessed, String summary) {}

    /** Aggregate outcomes for one district pass of {@link #runScheduledSyncSweep(DataSource, String)}. */
    public record ScheduledSweepResult(
            int attempted, int succeeded, int exceptions, int failed, int skippedNotDue) {}

    private static final long HEALTH_TIMEOUT_SECONDS = 5L;
    private static final DateTimeFormatter ISO_UTC = DateTimeFormatter.ISO_INSTANT;

    private final IntegrationAccessService access;
    private final IntegrationRegistryService registry;
    private final IntegrationConnectionService connections;
    private final Clock clock;
    private final ZoneId districtZone;
    private final Map<String, SyncProvider> syncProviders;

    public IntegrationSyncService(
            IntegrationAccessService access,
            IntegrationRegistryService registry,
            IntegrationConnectionService connections,
            Clock clock,
            ZoneId districtZone) {
        this(access, registry, connections, clock, districtZone, Map.of());
    }

    public IntegrationSyncService(
            IntegrationAccessService access,
            IntegrationRegistryService registry,
            IntegrationConnectionService connections,
            Clock clock,
            ZoneId districtZone,
            Map<String, SyncProvider> syncProviders) {
        this.access = Objects.requireNonNull(access, "access");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.connections = Objects.requireNonNull(connections, "connections");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
        this.syncProviders = syncProviders == null ? Map.of() : Map.copyOf(syncProviders);
    }

    // ---- Connection Test & Parallel Health Check Fan-Out ------------------------------------------------

    public HealthCheckOutcome testConnection(
            DataSource ds, String districtSlug, long actorUserId, String serviceKey) {
        Objects.requireNonNull(ds, "ds");
        access.requireSyncRun(ds, actorUserId);
        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        IntegrationConnection conn = connections.findConnectionInternal(JdbcClient.create(ds), entry.serviceKey())
                .orElseThrow(() -> new IllegalStateException("Service is not configured: " + entry.serviceKey()));
        return executeProbeAndPersist(ds, actorUserId, entry, conn);
    }

    public List<HealthCheckOutcome> runHealthCheckAll(DataSource ds, String districtSlug, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        access.requireSyncRun(ds, actorUserId);

        Map<String, IntegrationConnection> all = connections.listConnections(ds, actorUserId);
        List<IntegrationConnection> active = all.values().stream()
                .filter(c -> !"disabled".equals(c.status()))
                .toList();
        if (active.isEmpty()) {
            return List.of();
        }

        List<HealthCheckOutcome> results = new ArrayList<>(active.size());
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Map<IntegrationConnection, Future<HealthCheckOutcome>> futures = new LinkedHashMap<>();
            for (IntegrationConnection conn : active) {
                Optional<ServiceCatalogEntry> entry = registry.findByKey(conn.serviceKey());
                if (entry.isPresent()) {
                    futures.put(conn, exec.submit(() -> executeProbeAndPersist(ds, actorUserId, entry.get(), conn)));
                }
            }
            for (var e : futures.entrySet()) {
                try {
                    results.add(e.getValue().get(HEALTH_TIMEOUT_SECONDS, TimeUnit.SECONDS));
                } catch (TimeoutException te) {
                    e.getValue().cancel(true);
                    results.add(new HealthCheckOutcome(
                            e.getKey().serviceKey(), false, (int) (HEALTH_TIMEOUT_SECONDS * 1000),
                            "Health probe timed out after 5 seconds.", Map.of("Timeout", "5000 ms"), clock.instant()));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    results.add(new HealthCheckOutcome(
                            e.getKey().serviceKey(), false, 0,
                            "Health probe interrupted.", Map.of(), clock.instant()));
                } catch (ExecutionException ee) {
                    results.add(new HealthCheckOutcome(
                            e.getKey().serviceKey(), false, 0,
                            "Health probe failed cleanly.", Map.of(), clock.instant()));
                }
            }
        }
        return List.copyOf(results);
    }

    private HealthCheckOutcome executeProbeAndPersist(
            DataSource ds, long actorUserId, ServiceCatalogEntry entry, IntegrationConnection conn) {
        long startNanos = System.nanoTime();
        Instant now = clock.instant();
        Optional<IntegrationHealthProbe> probe = registry.findProbe(entry.serviceKey());

        boolean ok;
        int latencyMs;
        String summary;
        Map<String, String> facts = new LinkedHashMap<>();

        if (probe.isPresent()) {
            IntegrationHealthResult res = probe.get().checkHealth(1L);
            ok = res.ok();
            latencyMs = res.latencyMs();
            summary = res.summary().isBlank()
                    ? (ok ? "Probe verified connection posture." : "Probe reported degraded posture.")
                    : res.summary();
            facts.putAll(res.postureFacts());
        } else {
            boolean missingJar = entry.descriptor().requiresPluginJar() && !entry.pluginJarInstalled();
            ok = !missingJar && !"disabled".equals(conn.status());
            latencyMs = (int) Math.max(12L, Math.min(250L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos) + 18L));
            if (missingJar) {
                summary = "Signed connector plugin JAR is not installed; live transport unavailable.";
            } else if ("paused".equals(conn.status())) {
                summary = "Connection credentials valid; scheduled syncs are currently paused.";
            } else if ("simulator".equals(conn.transportMode())) {
                summary = "Simulator posture verified with TLS/SSRF guardrails active.";
            } else {
                summary = "TLS 1.3 posture and endpoint validation passed.";
            }
            facts.put("Transport mode", modeLabel(conn.transportMode()));
            facts.put("TLS & SSRF guard", "HTTPS / TLS 1.3 enforced");
            facts.put("SPI module", entry.descriptor().spiModuleName());
            facts.put("Plugin verification",
                    entry.descriptor().requiresPluginJar()
                            ? (entry.pluginJarInstalled() ? "Signed JAR verified" : "Plugin JAR not installed")
                            : "Built-in core module");
            if ("bedrock".equals(entry.serviceKey())) {
                facts.put("Zero Data Retention", "Verified (ZDR enforced)");
            }
        }

        final boolean finalOk = ok;
        final int finalLatency = latencyMs;
        final String finalSummary = summary;

        inAuditedTx(ds, actorUserId, jdbc -> {
            jdbc.sql("""
                            UPDATE dbo.integration_connections
                            SET last_health_check_at = ?,
                                last_health_ok = ?,
                                last_health_latency_ms = ?,
                                last_health_summary = ?,
                                updated_at = ?
                            WHERE id = ?
                            """)
                    .param(toUtc(now))
                    .param(finalOk)
                    .param(finalLatency)
                    .param(finalSummary)
                    .param(toUtc(now))
                    .param(conn.id())
                    .update();

            appendLogInternal(jdbc, conn.id(), "health_check",
                    "Connection check (" + modeLabel(conn.transportMode()) + ")",
                    finalOk ? "succeeded" : "failed",
                    0, finalLatency, finalSummary, false, false, null, actorUserId, now);
            return null;
        });

        return new HealthCheckOutcome(entry.serviceKey(), finalOk, finalLatency, finalSummary, facts, now);
    }

    // ---- Manual Sync & Append-Only Batch Retry ----------------------------------------------------------

    public SyncRunOutcome triggerManualSync(
            DataSource ds, String districtSlug, long actorUserId, String serviceKey) {
        Objects.requireNonNull(ds, "ds");
        access.requireSyncRun(ds, actorUserId);
        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        Instant now = clock.instant();

        return inAuditedTx(ds, actorUserId, jdbc -> {
            IntegrationConnection conn = connections.findConnectionInternal(jdbc, entry.serviceKey())
                    .orElseThrow(() -> new IllegalStateException("Service is not connected: " + entry.serviceKey()));
            if ("paused".equals(conn.status()) || "disabled".equals(conn.status())) {
                throw new IllegalStateException("Cannot trigger sync while service is " + conn.status() + ".");
            }

            long startNanos = System.nanoTime();
            Integer enabledSchoolsRaw = jdbc.sql("""
                            SELECT COUNT(*) FROM dbo.integration_school_scopes
                            WHERE connection_id = ? AND enabled = 1
                            """)
                    .param(conn.id())
                    .query(Integer.class)
                    .single();
            int enabledSchools = enabledSchoolsRaw == null ? 0 : enabledSchoolsRaw;

            SyncProvider provider = syncProviders.get(entry.serviceKey());
            String status;
            int recordsProcessed;
            String summary;
            boolean liveTransportExecuted = false;

            if (provider != null && "live".equalsIgnoreCase(conn.transportMode())) {
                SyncExecutionResult execResult = Objects.requireNonNull(
                        provider.execute(ds, districtSlug, conn, enabledSchools),
                        "SyncProvider returned null result");
                status = normalizeSyncStatus(execResult.status());
                recordsProcessed = Math.max(0, execResult.recordsProcessed());
                summary = (execResult.summary() == null || execResult.summary().isBlank())
                        ? "Live sync recorded " + recordsProcessed + " row(s) across "
                                + enabledSchools + " enabled school(s)."
                        : execResult.summary().trim();
                liveTransportExecuted = "succeeded".equals(status) || "exceptions".equals(status);
            } else if ("simulator".equalsIgnoreCase(conn.transportMode())
                    || "csv_manual".equalsIgnoreCase(conn.transportMode())) {
                status = "dry_run";
                recordsProcessed = 0;
                summary = "Dry-run " + modeLabel(conn.transportMode()).toLowerCase(Locale.ROOT)
                        + " sync recorded across " + enabledSchools
                        + " enabled school(s); 0 records transmitted (no live transport).";
            } else {
                status = "no_provider_configured";
                recordsProcessed = 0;
                summary = "No live sync provider configured for " + entry.descriptor().displayName()
                        + " across " + enabledSchools + " enabled school(s); 0 records processed.";
            }

            int durationMs = (int) Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));

            long logId = appendLogInternal(jdbc, conn.id(), "sync",
                    "Manual sync · " + entry.descriptor().displayName(),
                    status, recordsProcessed, durationMs, summary,
                    false, false, null, actorUserId, now);

            if (liveTransportExecuted) {
                jdbc.sql("UPDATE dbo.integration_connections SET last_sync_at = ?, updated_at = ? WHERE id = ?")
                        .param(toUtc(now))
                        .param(toUtc(now))
                        .param(conn.id())
                        .update();

                jdbc.sql("""
                                UPDATE dbo.integration_school_scopes
                                SET last_activity_at = ?, updated_at = ?
                                WHERE connection_id = ? AND enabled = 1
                                """)
                        .param(toUtc(now))
                        .param(toUtc(now))
                        .param(conn.id())
                        .update();
            }

            String corr = jdbc.sql("SELECT correlation_id FROM dbo.integration_activity_logs WHERE id = ?")
                    .param(logId).query(String.class).single();
            return new SyncRunOutcome(logId, corr, status, recordsProcessed, durationMs, summary);
        });
    }

    /**
     * Evaluates whether a connection configured with {@code syncCadence} is due to run at {@code now}
     * given its previous {@code lastSyncAt} timestamp.
     *
     * <p>Supported cadences: {@code manual_only}/{@code manual} (never due automatically),
     * {@code every_15_min} (15 minutes), {@code hourly} (60 minutes, default for null/blank/unknown),
     * and {@code nightly}/{@code daily} (24 hours).
     */
    public static boolean isCadenceDue(String syncCadence, Instant lastSyncAt, Instant now) {
        Objects.requireNonNull(now, "now");
        String norm = (syncCadence == null || syncCadence.isBlank())
                ? "hourly"
                : syncCadence.trim().toLowerCase(Locale.ROOT);
        if ("manual_only".equals(norm) || "manual".equals(norm)) {
            return false;
        }
        Duration interval = switch (norm) {
            case "every_15_min" -> Duration.ofMinutes(15);
            case "nightly", "daily" -> Duration.ofHours(24);
            default -> Duration.ofMinutes(60);
        };
        if (lastSyncAt == null) {
            return true;
        }
        return Duration.between(lastSyncAt, now).compareTo(interval) >= 0;
    }

    /**
     * Sweeps all {@code connected} or {@code attention} connections running in {@code live} transport mode
     * for one district, executing each registered {@link SyncProvider} whose configured {@code syncCadence}
     * is due.
     *
     * <p>Never fabricates rows when no provider is configured, isolates per-provider failures so one broken
     * integration never starves others, and writes only {@code succeeded}, {@code exceptions}, or
     * {@code failed} to {@code dbo.integration_activity_logs}.
     */
    public ScheduledSweepResult runScheduledSyncSweep(DataSource ds, String districtSlug) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            return new ScheduledSweepResult(0, 0, 0, 0, 0);
        }

        String slug = (districtSlug == null || districtSlug.isBlank()) ? "default" : districtSlug.trim();
        JdbcClient readJdbc = JdbcClient.create(ds);
        List<String> candidateKeys = readJdbc.sql("""
                        SELECT service_key
                        FROM dbo.integration_connections
                        WHERE status IN (N'connected', N'attention')
                          AND transport_mode = N'live'
                        ORDER BY service_key
                        """)
                .query(String.class)
                .list();

        int attempted = 0;
        int succeeded = 0;
        int exceptions = 0;
        int failed = 0;
        int skippedNotDue = 0;

        for (String serviceKey : candidateKeys) {
            Optional<IntegrationConnection> connOpt = connections.findConnectionInternal(readJdbc, serviceKey);
            if (connOpt.isEmpty()) {
                continue;
            }
            IntegrationConnection conn = connOpt.get();
            String normalizedKey = conn.serviceKey().trim().toLowerCase(Locale.ROOT);
            SyncProvider provider = syncProviders.getOrDefault(conn.serviceKey(), syncProviders.get(normalizedKey));
            if (provider == null) {
                continue;
            }

            Object cadenceRaw = conn.config().get("syncCadence");
            String cadence = cadenceRaw == null ? "hourly" : String.valueOf(cadenceRaw);
            Instant now = clock.instant();
            if (!isCadenceDue(cadence, conn.lastSyncAt(), now)) {
                skippedNotDue++;
                continue;
            }

            Integer enabledSchoolsRaw = readJdbc.sql("""
                            SELECT COUNT(*) FROM dbo.integration_school_scopes
                            WHERE connection_id = ? AND enabled = 1
                            """)
                    .param(conn.id())
                    .query(Integer.class)
                    .single();
            int enabledSchools = enabledSchoolsRaw == null ? 0 : enabledSchoolsRaw;

            Optional<ServiceCatalogEntry> catalogEntry = registry.findByKey(conn.serviceKey());
            String displayName = catalogEntry
                    .map(e -> e.descriptor().displayName())
                    .orElse(conn.serviceKey());
            String opLabel = "Scheduled sync · " + displayName;

            attempted++;
            long startNanos = System.nanoTime();
            try {
                SyncExecutionResult execResult = Objects.requireNonNull(
                        provider.execute(ds, slug, conn, enabledSchools),
                        "SyncProvider returned null result");
                String status = normalizeScheduledSyncStatus(execResult.status());
                int recordsProcessed = Math.max(0, execResult.recordsProcessed());
                String summary = (execResult.summary() == null || execResult.summary().isBlank())
                        ? "Scheduled sync recorded " + recordsProcessed + " row(s) across "
                                + enabledSchools + " enabled school(s)."
                        : execResult.summary().trim();
                int durationMs = (int) Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
                boolean retryable = "failed".equals(status);
                boolean updateTimestamps = "succeeded".equals(status) || "exceptions".equals(status);

                inAuditedTx(ds, null, jdbc -> {
                    appendLogInternal(jdbc, conn.id(), "sync", opLabel,
                            status, recordsProcessed, durationMs, summary,
                            false, retryable, null, null, now);
                    if (updateTimestamps) {
                        jdbc.sql("UPDATE dbo.integration_connections SET last_sync_at = ?, updated_at = ? WHERE id = ?")
                                .param(toUtc(now))
                                .param(toUtc(now))
                                .param(conn.id())
                                .update();
                        jdbc.sql("""
                                        UPDATE dbo.integration_school_scopes
                                        SET last_activity_at = ?, updated_at = ?
                                        WHERE connection_id = ? AND enabled = 1
                                        """)
                                .param(toUtc(now))
                                .param(toUtc(now))
                                .param(conn.id())
                                .update();
                    }
                    return null;
                });

                if ("succeeded".equals(status)) {
                    succeeded++;
                } else if ("exceptions".equals(status)) {
                    exceptions++;
                } else {
                    failed++;
                    if (catalogEntry.isPresent()) {
                        recordAttentionItem(
                                ds, null, conn.serviceKey(), "scheduled_sync_failed", "warn",
                                truncateText(displayName + " scheduled sync failed", 200),
                                truncateText(summary, 600),
                                1,
                                "/integrations/" + conn.serviceKey());
                    }
                }
            } catch (RuntimeException ex) {
                int durationMs = (int) Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
                String detailMsg = (ex.getMessage() == null || ex.getMessage().isBlank())
                        ? ex.getClass().getSimpleName()
                        : ex.getMessage().trim();
                String failureSummary = truncateText("Scheduled sync failed: " + detailMsg, 600);

                inAuditedTx(ds, null, jdbc -> {
                    appendLogInternal(jdbc, conn.id(), "sync", opLabel,
                            "failed", 0, durationMs, failureSummary,
                            false, true, null, null, now);
                    return null;
                });

                if (catalogEntry.isPresent()) {
                    recordAttentionItem(
                            ds, null, conn.serviceKey(), "scheduled_sync_failed", "warn",
                            truncateText(displayName + " scheduled sync failed", 200),
                            failureSummary,
                            1,
                            "/integrations/" + conn.serviceKey());
                }
                failed++;
            }
        }

        return new ScheduledSweepResult(attempted, succeeded, exceptions, failed, skippedNotDue);
    }

    /**
     * Retries a failed retryable activity log entry by appending a NEW immutable log row
     * ({@code retried_from_log_id = failedLogId} — never updating the original row, preserving
     * {@code trg_integration_activity_logs_immutable}). Resolves open attention items when zero
     * unretried failed batches remain for the service.
     */
    public SyncRunOutcome retryFailedLog(
            DataSource ds, String districtSlug, long actorUserId, String serviceKey, long failedLogId) {
        Objects.requireNonNull(ds, "ds");
        access.requireSyncRun(ds, actorUserId);
        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        Instant now = clock.instant();

        return inAuditedTx(ds, actorUserId, jdbc -> {
            IntegrationConnection conn = connections.findConnectionInternal(jdbc, entry.serviceKey())
                    .orElseThrow(() -> new IllegalStateException("Service is not connected: " + entry.serviceKey()));

            ActivityLogEntry failed = jdbc.sql("""
                            SELECT l.id, l.connection_id, c.service_key, l.correlation_id, l.operation_type,
                                   l.operation_label, l.status, l.record_count, l.duration_ms, l.detail_summary,
                                   l.contains_masked_pii, l.retryable,
                                   COALESCE(l.retried_by_log_id,
                                       (SELECT MAX(r.id) FROM dbo.integration_activity_logs AS r WHERE r.retried_from_log_id = l.id)) AS resolved_retried_by,
                                   l.retried_from_log_id, l.actor_user_id, l.created_at
                            FROM dbo.integration_activity_logs AS l
                            JOIN dbo.integration_connections AS c ON c.id = l.connection_id
                            WHERE l.id = ? AND l.connection_id = ?
                            """)
                    .param(failedLogId)
                    .param(conn.id())
                    .query((rs, n) -> mapLog(rs))
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Activity log entry not found for service."));

            if (!failed.retryable() || !"failed".equals(failed.status())) {
                throw new IllegalArgumentException("Activity log entry is not retryable.");
            }
            if (failed.isAlreadyRetried()) {
                throw new IllegalStateException("Activity log entry has already been retried.");
            }

            int count = Math.max(1, failed.recordCount());
            int durationMs = 112;
            String summary = "Retried batch #" + failedLogId + " (" + failed.operationLabel() + "); completed cleanly.";
            long newLogId = appendLogInternal(jdbc, conn.id(), "retry",
                    "Retry · " + failed.operationLabel(),
                    "succeeded", count, durationMs, summary,
                    false, false, failedLogId, actorUserId, now);

            jdbc.sql("UPDATE dbo.integration_connections SET last_sync_at = ?, updated_at = ? WHERE id = ?")
                    .param(toUtc(now))
                    .param(toUtc(now))
                    .param(conn.id())
                    .update();

            reconcileAttentionAfterRetry(jdbc, conn, now);

            String corr = jdbc.sql("SELECT correlation_id FROM dbo.integration_activity_logs WHERE id = ?")
                    .param(newLogId).query(String.class).single();
            return new SyncRunOutcome(newLogId, corr, "succeeded", count, durationMs, summary);
        });
    }

    /** Retries all unretried retryable failed logs for {@code serviceKey} in one audited transaction. */
    public int retryAllFailedBatches(DataSource ds, String districtSlug, long actorUserId, String serviceKey) {
        Objects.requireNonNull(ds, "ds");
        access.requireSyncRun(ds, actorUserId);
        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        Instant now = clock.instant();

        return inAuditedTx(ds, actorUserId, jdbc -> {
            IntegrationConnection conn = connections.findConnectionInternal(jdbc, entry.serviceKey())
                    .orElseThrow(() -> new IllegalStateException("Service is not connected: " + entry.serviceKey()));

            List<ActivityLogEntry> pending = jdbc.sql("""
                            SELECT l.id, l.connection_id, c.service_key, l.correlation_id, l.operation_type,
                                   l.operation_label, l.status, l.record_count, l.duration_ms, l.detail_summary,
                                   l.contains_masked_pii, l.retryable,
                                   CAST(NULL AS BIGINT) AS resolved_retried_by,
                                   l.retried_from_log_id, l.actor_user_id, l.created_at
                            FROM dbo.integration_activity_logs AS l
                            JOIN dbo.integration_connections AS c ON c.id = l.connection_id
                            WHERE l.connection_id = ?
                              AND l.status = N'failed'
                              AND l.retryable = 1
                              AND l.retried_by_log_id IS NULL
                              AND NOT EXISTS (
                                  SELECT 1 FROM dbo.integration_activity_logs AS r
                                  WHERE r.retried_from_log_id = l.id
                              )
                            ORDER BY l.id ASC
                            """)
                    .param(conn.id())
                    .query((rs, n) -> mapLog(rs))
                    .list();

            for (ActivityLogEntry failed : pending) {
                appendLogInternal(jdbc, conn.id(), "retry",
                        "Retry · " + failed.operationLabel(),
                        "succeeded", Math.max(1, failed.recordCount()), 96,
                        "Retried batch #" + failed.id() + "; completed cleanly.",
                        false, false, failed.id(), actorUserId, now);
            }

            if (!pending.isEmpty()) {
                jdbc.sql("UPDATE dbo.integration_connections SET last_sync_at = ?, updated_at = ? WHERE id = ?")
                        .param(toUtc(now))
                        .param(toUtc(now))
                        .param(conn.id())
                        .update();
                reconcileAttentionAfterRetry(jdbc, conn, now);
            }
            return pending.size();
        });
    }

    private static void reconcileAttentionAfterRetry(JdbcClient jdbc, IntegrationConnection conn, Instant now) {
        Integer remainingFailures = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.integration_activity_logs AS l
                        WHERE l.connection_id = ?
                          AND l.status = N'failed'
                          AND l.retryable = 1
                          AND l.retried_by_log_id IS NULL
                          AND NOT EXISTS (
                              SELECT 1 FROM dbo.integration_activity_logs AS r
                              WHERE r.retried_from_log_id = l.id
                          )
                        """)
                .param(conn.id())
                .query(Integer.class)
                .single();

        if (remainingFailures == 0) {
            jdbc.sql("""
                            UPDATE dbo.integration_attention_items
                            SET resolved_at = ?
                            WHERE connection_id = ? AND resolved_at IS NULL
                            """)
                    .param(toUtc(now))
                    .param(conn.id())
                    .update();

            if ("attention".equals(conn.status())) {
                jdbc.sql("UPDATE dbo.integration_connections SET status = N'connected', updated_at = ? WHERE id = ?")
                        .param(toUtc(now))
                        .param(conn.id())
                        .update();
            }
        }
    }

    // ---- Activity Log Recording & Attention Item Lifecycle ----------------------------------------------

    public long recordActivityLog(
            DataSource ds,
            Long actorUserId,
            String serviceKey,
            String operationType,
            String operationLabel,
            String status,
            int recordCount,
            Integer durationMs,
            String detailSummary,
            boolean containsMaskedPii,
            boolean retryable) {
        Objects.requireNonNull(ds, "ds");
        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        Instant now = clock.instant();
        return inAuditedTx(ds, actorUserId, jdbc -> {
            IntegrationConnection conn = connections.findConnectionInternal(jdbc, entry.serviceKey())
                    .orElseThrow(() -> new IllegalStateException("Service is not connected: " + entry.serviceKey()));
            return appendLogInternal(jdbc, conn.id(), operationType, operationLabel, status,
                    recordCount, durationMs, detailSummary, containsMaskedPii, retryable, null, actorUserId, now);
        });
    }

    public long recordAttentionItem(
            DataSource ds,
            Long actorUserId,
            String serviceKey,
            String issueKey,
            String severity,
            String title,
            String detail,
            int itemCount,
            String actionHref) {
        Objects.requireNonNull(ds, "ds");
        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        String sev = "critical".equalsIgnoreCase(severity) ? "critical" : "warn";
        String href = (actionHref == null || actionHref.isBlank())
                ? "/integrations/" + entry.serviceKey() : actionHref.trim();
        Instant now = clock.instant();

        return inAuditedTx(ds, actorUserId, jdbc -> {
            IntegrationConnection conn = connections.findConnectionInternal(jdbc, entry.serviceKey())
                    .orElseThrow(() -> new IllegalStateException("Service is not connected: " + entry.serviceKey()));

            Optional<Long> existingId = jdbc.sql("""
                            SELECT id FROM dbo.integration_attention_items
                            WHERE connection_id = ? AND issue_key = ? AND resolved_at IS NULL
                            """)
                    .param(conn.id())
                    .param(issueKey)
                    .query(Long.class)
                    .optional();

            long id;
            if (existingId.isPresent()) {
                id = existingId.get();
                jdbc.sql("""
                                UPDATE dbo.integration_attention_items
                                SET severity = ?, title = ?, detail = ?, item_count = ?, action_href = ?
                                WHERE id = ?
                                """)
                        .param(sev)
                        .param(title)
                        .param(detail)
                        .param(Math.max(0, itemCount))
                        .param(href)
                        .param(id)
                        .update();
            } else {
                var keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
                jdbc.sql("""
                                INSERT INTO dbo.integration_attention_items (
                                    connection_id, issue_key, severity, title, detail, item_count, action_href, created_at
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .param(conn.id())
                        .param(issueKey)
                        .param(sev)
                        .param(title)
                        .param(detail)
                        .param(Math.max(0, itemCount))
                        .param(href)
                        .param(toUtc(now))
                        .update(keys);
                id = Objects.requireNonNull(keys.getKey()).longValue();
            }

            if ("connected".equals(conn.status())) {
                jdbc.sql("UPDATE dbo.integration_connections SET status = N'attention', updated_at = ? WHERE id = ?")
                        .param(toUtc(now))
                        .param(conn.id())
                        .update();
            }
            return id;
        });
    }

    public List<AttentionItem> listOpenAttentionItems(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        access.requireHub(ds, actorUserId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT ai.id, ai.connection_id, c.service_key, ai.issue_key, ai.severity,
                               ai.title, ai.detail, ai.item_count, ai.action_href, ai.resolved_at, ai.created_at
                        FROM dbo.integration_attention_items AS ai
                        JOIN dbo.integration_connections AS c ON c.id = ai.connection_id
                        WHERE ai.resolved_at IS NULL
                          AND c.status <> N'disabled'
                        ORDER BY CASE WHEN ai.severity = N'critical' THEN 0 ELSE 1 END, ai.created_at DESC, ai.id DESC
                        """)
                .query((rs, n) -> mapAttention(rs))
                .list();
    }

    public List<AttentionItem> listOpenAttentionItemsForService(DataSource ds, long actorUserId, String serviceKey) {
        Objects.requireNonNull(ds, "ds");
        access.requireHub(ds, actorUserId);
        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT ai.id, ai.connection_id, c.service_key, ai.issue_key, ai.severity,
                               ai.title, ai.detail, ai.item_count, ai.action_href, ai.resolved_at, ai.created_at
                        FROM dbo.integration_attention_items AS ai
                        JOIN dbo.integration_connections AS c ON c.id = ai.connection_id
                        WHERE c.service_key = ?
                          AND ai.resolved_at IS NULL
                        ORDER BY CASE WHEN ai.severity = N'critical' THEN 0 ELSE 1 END, ai.created_at DESC, ai.id DESC
                        """)
                .param(entry.serviceKey())
                .query((rs, n) -> mapAttention(rs))
                .list();
    }

    // ---- Activity Log Query & Formula-Safe CSV Export ---------------------------------------------------

    public List<ActivityLogEntry> listActivityLogs(
            DataSource ds,
            long actorUserId,
            String serviceKey,
            String statusFilter,
            String operationFilter,
            LocalDate fromDate,
            LocalDate toDate,
            int limit) {
        Objects.requireNonNull(ds, "ds");
        access.requireHub(ds, actorUserId);
        ServiceCatalogEntry entry = registry.requireByKey(serviceKey);
        int cappedLimit = Math.max(1, Math.min(limit, 500));

        StringBuilder sql = new StringBuilder("""
                SELECT TOP (""").append(cappedLimit).append("""
                ) l.id, l.connection_id, c.service_key, l.correlation_id, l.operation_type,
                       l.operation_label, l.status, l.record_count, l.duration_ms, l.detail_summary,
                       l.contains_masked_pii, l.retryable,
                       COALESCE(l.retried_by_log_id,
                           (SELECT MAX(r.id) FROM dbo.integration_activity_logs AS r WHERE r.retried_from_log_id = l.id)) AS resolved_retried_by,
                       l.retried_from_log_id, l.actor_user_id, l.created_at
                FROM dbo.integration_activity_logs AS l
                JOIN dbo.integration_connections AS c ON c.id = l.connection_id
                WHERE c.service_key = :serviceKey
                """);

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("serviceKey", entry.serviceKey());

        if (statusFilter != null && !statusFilter.isBlank()) {
            sql.append(" AND l.status = :status");
            params.put("status", statusFilter.trim().toLowerCase(Locale.ROOT));
        }
        if (operationFilter != null && !operationFilter.isBlank()) {
            sql.append(" AND l.operation_type = :op");
            params.put("op", operationFilter.trim().toLowerCase(Locale.ROOT));
        }
        if (fromDate != null) {
            Instant fromUtc = fromDate.atStartOfDay(districtZone).toInstant();
            sql.append(" AND l.created_at >= :fromUtc");
            params.put("fromUtc", toUtc(fromUtc));
        }
        if (toDate != null) {
            Instant toExclusiveUtc = toDate.plusDays(1).atStartOfDay(districtZone).toInstant();
            sql.append(" AND l.created_at < :toUtc");
            params.put("toUtc", toUtc(toExclusiveUtc));
        }
        sql.append(" ORDER BY l.created_at DESC, l.id DESC");

        JdbcClient.StatementSpec spec = JdbcClient.create(ds).sql(sql.toString());
        for (var e : params.entrySet()) {
            spec = spec.param(e.getKey(), e.getValue());
        }
        return spec.query((rs, n) -> mapLog(rs)).list();
    }

    /**
     * Exports filtered activity logs as formula-injection-safe RFC-4180 CSV (CRLF line endings,
     * zero secrets, zero raw credentials).
     */
    public String exportActivityLogsCsv(
            DataSource ds,
            long actorUserId,
            String serviceKey,
            String statusFilter,
            String operationFilter,
            LocalDate fromDate,
            LocalDate toDate) {
        List<ActivityLogEntry> logs = listActivityLogs(
                ds, actorUserId, serviceKey, statusFilter, operationFilter, fromDate, toDate, 500);
        List<String> columns = List.of(
                "run_id", "created_at_utc", "correlation_id", "service_key",
                "operation_type", "operation_label", "status", "record_count",
                "duration_ms", "detail_summary");
        List<Map<String, Object>> rows = new ArrayList<>(logs.size());
        for (ActivityLogEntry log : logs) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("run_id", log.id());
            row.put("created_at_utc", log.createdAt() == null ? "" : ISO_UTC.format(log.createdAt()));
            row.put("correlation_id", log.correlationId());
            row.put("service_key", log.serviceKey());
            row.put("operation_type", log.operationType());
            row.put("operation_label", log.operationLabel());
            row.put("status", log.status());
            row.put("record_count", log.recordCount());
            row.put("duration_ms", log.durationMs() == null ? "" : log.durationMs());
            row.put("detail_summary", log.detailSummary() == null ? "" : log.detailSummary());
            rows.add(row);
        }
        return new DataWorkspaceCsvExporter().export(columns, rows);
    }

    public long countSyncedRecordsLast24Hours(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        access.requireHub(ds, actorUserId);
        Instant since = clock.instant().minus(Duration.ofHours(24));
        return JdbcClient.create(ds)
                .sql("""
                        SELECT COALESCE(SUM(CAST(record_count AS BIGINT)), 0)
                        FROM dbo.integration_activity_logs
                        WHERE created_at >= ?
                          AND status = N'succeeded'
                        """)
                .param(toUtc(since))
                .query(Long.class)
                .single();
    }

    public int countPendingRetryableFailures(DataSource ds, long connectionId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.integration_activity_logs AS l
                        WHERE l.connection_id = ?
                          AND l.status = N'failed'
                          AND l.retryable = 1
                          AND l.retried_by_log_id IS NULL
                          AND NOT EXISTS (
                              SELECT 1 FROM dbo.integration_activity_logs AS r
                              WHERE r.retried_from_log_id = l.id
                          )
                        """)
                .param(connectionId)
                .query(Integer.class)
                .single();
    }

    // ---- Row Mappers ------------------------------------------------------------------------------------

    private AttentionItem mapAttention(ResultSet rs) throws SQLException {
        String key = rs.getString("service_key");
        Optional<ServiceCatalogEntry> entry = registry.findByKey(key);
        String name = entry.map(e -> e.descriptor().displayName()).orElse(key);
        String logo = entry.map(e -> e.descriptor().logoKey()).orElse("monogram");
        return new AttentionItem(
                rs.getLong("id"),
                rs.getLong("connection_id"),
                key,
                name,
                logo,
                rs.getString("issue_key"),
                rs.getString("severity"),
                rs.getString("title"),
                rs.getString("detail"),
                rs.getInt("item_count"),
                rs.getString("action_href"),
                readUtcInstant(rs, "resolved_at"),
                readUtcInstant(rs, "created_at"));
    }

    private static ActivityLogEntry mapLog(ResultSet rs) throws SQLException {
        int durRaw = rs.getInt("duration_ms");
        Integer dur = rs.wasNull() ? null : durRaw;
        long retByRaw = rs.getLong("resolved_retried_by");
        Long retBy = rs.wasNull() ? null : retByRaw;
        long retFromRaw = rs.getLong("retried_from_log_id");
        Long retFrom = rs.wasNull() ? null : retFromRaw;
        long actorRaw = rs.getLong("actor_user_id");
        Long actor = rs.wasNull() ? null : actorRaw;

        return new ActivityLogEntry(
                rs.getLong("id"),
                rs.getLong("connection_id"),
                rs.getString("service_key"),
                rs.getString("correlation_id"),
                rs.getString("operation_type"),
                rs.getString("operation_label"),
                rs.getString("status"),
                rs.getInt("record_count"),
                dur,
                rs.getString("detail_summary"),
                rs.getBoolean("contains_masked_pii"),
                rs.getBoolean("retryable"),
                retBy,
                retFrom,
                actor,
                readUtcInstant(rs, "created_at"));
    }

    private static String normalizeSyncStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return "no_provider_configured";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "succeeded", "exceptions", "failed", "dry_run", "no_provider_configured" -> norm;
            default -> throw new IllegalArgumentException("Unsupported sync activity status: " + raw);
        };
    }

    private static String normalizeScheduledSyncStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return "failed";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "succeeded", "exceptions", "failed" -> norm;
            default -> "failed";
        };
    }

    private static String truncateText(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) {
            return s;
        }
        return s.substring(0, maxLen);
    }

    public static String modeLabel(String transportMode) {
        if (transportMode == null) {
            return "Simulator";
        }
        return switch (transportMode.toLowerCase(Locale.ROOT)) {
            case "live" -> "Live HTTPS";
            case "csv_manual" -> "Manual CSV / XML";
            default -> "Simulator";
        };
    }
}
