package org.hydrogen.db.tenancy;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Opens one HikariCP pool per district database on first use and keeps the total number of connections
 * those pools may open within {@code maxTotalConnections}.
 *
 * <p>At most {@code maxTotalConnections / perDistrictMaxPoolSize} pools exist at once; a district's
 * read replica pool counts as one of them. When a new pool is needed and that many are already open,
 * the least recently requested pool is closed <em>before</em> the new one is created, so the budget is
 * never exceeded, not even briefly. Closing a pool also closes any connections still checked out of it,
 * so size the budget for the number of districts that are busy at the same time.
 *
 * <p>Ask for the {@link DataSource} each time it is needed instead of holding on to it: a pool handed
 * out earlier may since have been closed. A pool is created without connecting, so an unreachable
 * district database surfaces on {@code getConnection()} for that district and never holds up others.
 */
public final class TenantPoolManager implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(TenantPoolManager.class);

    private static final long IDLE_TIMEOUT_MS = 60_000;
    private static final int MINIMUM_IDLE = 1;

    private record PoolKey(String slug, boolean replica) {}

    /** One open pool, the settings it was opened with, and when it was last requested. */
    private static final class Entry {
        final HikariDataSource pool;
        final String jdbcUrl;
        final String username;
        final String password;
        long lastUsed;

        Entry(HikariDataSource pool, String jdbcUrl, String username, String password) {
            this.pool = pool;
            this.jdbcUrl = jdbcUrl;
            this.username = username;
            this.password = password;
        }

        boolean opensTheSameDatabaseAs(String jdbcUrl, TenantDescriptor tenant) {
            return this.jdbcUrl.equals(jdbcUrl)
                    && Objects.equals(username, tenant.username())
                    && Objects.equals(password, tenant.password());
        }
    }

    private final int perDistrictMaxPoolSize;
    private final int maxPools;
    private final Object lock = new Object();
    // Guarded by lock. Caffeine holds the pools and closes each one it lets go of; which pool goes is
    // decided here, because Caffeine's own size-based eviction is frequency-based rather than strict
    // LRU and runs only after the new entry is already in.
    private final Cache<PoolKey, Entry> pools;
    private long useCounter;
    private boolean closed;

    public TenantPoolManager(int maxTotalConnections, int perDistrictMaxPoolSize) {
        if (perDistrictMaxPoolSize < 1) {
            throw new IllegalArgumentException("perDistrictMaxPoolSize must be at least 1, was " + perDistrictMaxPoolSize);
        }
        if (maxTotalConnections < perDistrictMaxPoolSize) {
            throw new IllegalArgumentException("maxTotalConnections (" + maxTotalConnections
                    + ") cannot hold even one district pool of " + perDistrictMaxPoolSize + " connections");
        }
        this.perDistrictMaxPoolSize = perDistrictMaxPoolSize;
        this.maxPools = maxTotalConnections / perDistrictMaxPoolSize;
        this.pools = Caffeine.newBuilder()
                .maximumSize(maxPools)
                .build();
    }

    /** The read-write pool for the district's database. */
    public DataSource primaryFor(TenantDescriptor tenant) {
        return poolFor(new PoolKey(tenant.slug(), false), tenant, tenant.jdbcUrl());
    }

    /**
     * A read-only pool on the district's replica, or the primary pool itself when the district has no
     * replica.
     */
    public DataSource replicaOrPrimaryFor(TenantDescriptor tenant) {
        return tenant.hasReplica()
                ? poolFor(new PoolKey(tenant.slug(), true), tenant, tenant.replicaJdbcUrl())
                : primaryFor(tenant);
    }

    public int activePoolCount() {
        synchronized (lock) {
            return pools.asMap().size();
        }
    }

    /** The most connections the currently open pools can hold between them. */
    public int totalAllocatedMaxConnections() {
        synchronized (lock) {
            return pools.asMap().values().stream()
                    .mapToInt(entry -> entry.pool.getMaximumPoolSize())
                    .sum();
        }
    }

    /** Closes the district's primary and replica pools, if open. The next request reopens them. */
    public void evict(String slug) {
        List<HikariDataSource> toClose = new ArrayList<>(2);
        synchronized (lock) {
            removeAndCollect(new PoolKey(slug, false), toClose);
            removeAndCollect(new PoolKey(slug, true), toClose);
        }
        closeAll(toClose, "evict");
    }

    /** Closes every pool. The manager cannot be used afterwards. */
    @Override
    public void close() {
        List<HikariDataSource> toClose;
        synchronized (lock) {
            closed = true;
            toClose = pools.asMap().values().stream().map(e -> e.pool).toList();
            pools.invalidateAll();
        }
        closeAll(toClose, "close");
    }

    private HikariDataSource poolFor(PoolKey key, TenantDescriptor tenant, String jdbcUrl) {
        List<HikariDataSource> toClose = new ArrayList<>();
        HikariDataSource selected;
        synchronized (lock) {
            if (closed) {
                throw new IllegalStateException("TenantPoolManager is closed");
            }
            Map<PoolKey, Entry> open = pools.asMap();
            Entry entry = open.get(key);
            if (entry != null && !entry.opensTheSameDatabaseAs(jdbcUrl, tenant)) {
                // The registry now points this district somewhere else; drop the outdated pool.
                removeAndCollect(key, toClose);
                entry = null;
            }
            if (entry == null) {
                while (open.size() >= maxPools) {
                    PoolKey victim = open.entrySet().stream()
                            .min(Comparator.comparingInt((Map.Entry<PoolKey, Entry> e) -> activeConnections(e.getValue().pool))
                                    .thenComparingLong(e -> e.getValue().lastUsed))
                            .orElseThrow()
                            .getKey();
                    removeAndCollect(victim, toClose);
                }
                entry = new Entry(open(key, tenant, jdbcUrl), jdbcUrl, tenant.username(), tenant.password());
                pools.put(key, entry);
            }
            entry.lastUsed = ++useCounter;
            selected = entry.pool;
        }
        closeAll(toClose, "eviction");
        return selected;
    }

    private void removeAndCollect(PoolKey key, List<HikariDataSource> toClose) {
        Entry removed = pools.asMap().remove(key);
        if (removed != null) {
            toClose.add(removed.pool);
        }
    }

    private static int activeConnections(HikariDataSource pool) {
        HikariPoolMXBean bean = pool.getHikariPoolMXBean();
        return bean == null ? 0 : bean.getActiveConnections();
    }

    private HikariDataSource open(PoolKey key, TenantDescriptor tenant, String jdbcUrl) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("hydrogen-" + key.slug() + (key.replica() ? "-replica" : "-primary"));
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(tenant.username());
        config.setPassword(tenant.password());
        config.setMaximumPoolSize(perDistrictMaxPoolSize);
        config.setMinimumIdle(MINIMUM_IDLE);
        config.setIdleTimeout(IDLE_TIMEOUT_MS);
        config.setReadOnly(key.replica());
        config.setInitializationFailTimeout(-1); // do not connect while holding the lock
        return new HikariDataSource(config);
    }

    private static void closeAll(List<HikariDataSource> victims, String reason) {
        for (HikariDataSource pool : victims) {
            log.debug("Closing pool {} ({})", pool.getPoolName(), reason);
            pool.close();
        }
    }
}
