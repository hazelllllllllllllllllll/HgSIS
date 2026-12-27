package org.hydrogen.db.tenancy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Registry for {@code multi} mode, backed by {@code dbo.districts} and {@code dbo.district_hostnames}
 * in the control database.
 *
 * <p>Lookups are answered from an in-memory snapshot of the active districts, so an unknown host
 * costs no database round trip. The snapshot is reloaded on the first lookup after {@code ttl} has
 * passed, which is how long a new, changed, or suspended district can take to be noticed. If a reload
 * fails, the previous snapshot stays in use for another {@code ttl}; only the very first load
 * propagates the failure.
 */
public final class MultiTenantRegistry implements TenantRegistry {

    private static final Logger log = LoggerFactory.getLogger(MultiTenantRegistry.class);

    private static final String LOAD_ACTIVE_SQL = """
            SELECT d.slug, d.display_name, d.jdbc_url, d.replica_jdbc_url, d.username, d.password,
                   d.sis_query_username, d.sis_query_password, d.status, h.hostname
            FROM dbo.districts d
            LEFT JOIN dbo.district_hostnames h ON h.district_id = d.id
            WHERE d.status = ?
            ORDER BY d.slug
            """;

    private record Snapshot(
            Map<String, TenantDescriptor> byHost,
            Map<String, TenantDescriptor> bySlug,
            List<TenantDescriptor> active,
            long loadedAtNanos) {}

    private final DataSource controlDataSource;
    private final long ttlNanos;
    private final LongSupplier nanoClock;
    private volatile Snapshot snapshot;

    public MultiTenantRegistry(DataSource controlDataSource, Duration ttl) {
        this(controlDataSource, ttl, System::nanoTime);
    }

    /** @param nanoClock a monotonic nanosecond clock; tests pass their own to move time forward */
    public MultiTenantRegistry(DataSource controlDataSource, Duration ttl, LongSupplier nanoClock) {
        this.controlDataSource = Objects.requireNonNull(controlDataSource, "controlDataSource");
        this.ttlNanos = Objects.requireNonNull(ttl, "ttl").toNanos();
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    }

    @Override
    public Optional<TenantDescriptor> findByHost(String normalizedHost) {
        if (normalizedHost == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(current().byHost().get(normalizedHost.toLowerCase(Locale.ROOT)));
    }

    @Override
    public Optional<TenantDescriptor> findBySlug(String slug) {
        return slug == null ? Optional.empty() : Optional.ofNullable(current().bySlug().get(slug));
    }

    @Override
    public List<TenantDescriptor> listActive() {
        return current().active();
    }

    /** Returns the control database pool backing this multi-tenant registry. */
    public DataSource controlDataSource() {
        return controlDataSource;
    }

    private Snapshot current() {
        Snapshot seen = snapshot;
        if (seen != null && !isStale(seen)) {
            return seen;
        }
        synchronized (this) {
            Snapshot latest = snapshot;
            if (latest != null && !isStale(latest)) {
                return latest;
            }
            try {
                snapshot = load();
            } catch (SQLException e) {
                if (latest == null) {
                    throw new IllegalStateException("Could not load the district registry", e);
                }
                log.warn("Could not reload the district registry; keeping the previous snapshot", e);
                snapshot = new Snapshot(latest.byHost(), latest.bySlug(), latest.active(), nanoClock.getAsLong());
            }
            return snapshot;
        }
    }

    private boolean isStale(Snapshot candidate) {
        return nanoClock.getAsLong() - candidate.loadedAtNanos() >= ttlNanos;
    }

    private Snapshot load() throws SQLException {
        Map<String, String[]> rowsBySlug = new LinkedHashMap<>();
        Map<String, Set<String>> hostsBySlug = new HashMap<>();
        try (Connection connection = controlDataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(LOAD_ACTIVE_SQL)) {
            statement.setString(1, TenantDescriptor.STATUS_ACTIVE);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String slug = rows.getString("slug");
                    rowsBySlug.computeIfAbsent(slug, _ -> new String[9]);
                    String[] row = rowsBySlug.get(slug);
                    for (int column = 0; column < row.length; column++) {
                        row[column] = rows.getString(column + 1);
                    }
                    String hostname = rows.getString("hostname");
                    Set<String> hosts = hostsBySlug.computeIfAbsent(slug, _ -> new HashSet<>());
                    if (hostname != null) {
                        hosts.add(hostname.toLowerCase(Locale.ROOT));
                    }
                }
            }
        }

        Map<String, TenantDescriptor> byHost = new HashMap<>();
        Map<String, TenantDescriptor> bySlug = new LinkedHashMap<>();
        rowsBySlug.forEach((slug, row) -> {
            TenantDescriptor tenant = new TenantDescriptor(
                    row[0], row[1], hostsBySlug.get(slug), row[2], row[3], row[4], row[5], row[6], row[7], row[8]);
            bySlug.put(slug, tenant);
            tenant.hostnames().forEach(host -> byHost.put(host, tenant));
        });
        return new Snapshot(
                Map.copyOf(byHost), Map.copyOf(bySlug), List.copyOf(bySlug.values()), nanoClock.getAsLong());
    }
}
