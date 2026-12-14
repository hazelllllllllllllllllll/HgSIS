package org.hydrogen.db.migration;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Runs the Flyway migrations for the three kinds of Hydrogen database: the control database, the ops
 * database, and each district's database.
 *
 * <p>District and ops migrations keep separate Flyway history tables, because in {@code single} mode
 * the ops tables live in the district's own database. Both therefore baseline at version 0 when they
 * find tables the other one created.
 *
 * <p>Before a district's migrations run, {@link #migrateDistrict} turns on
 * {@code READ_COMMITTED_SNAPSHOT} and {@code ALLOW_SNAPSHOT_ISOLATION} if they are off. SQL Server
 * refuses to change them inside a transaction, and Flyway wraps each migration in one, so this cannot
 * be a migration script. Turning on {@code READ_COMMITTED_SNAPSHOT} disconnects every other session in
 * that database. It happens once, on the database's first migration; later runs find it on and leave
 * the database alone.
 */
public final class HydrogenMigrator {

    static final String CONTROL_LOCATION = "classpath:db/migration/control";
    static final String OPS_LOCATION = "classpath:db/migration/ops";
    static final String DISTRICT_LOCATION = "classpath:db/migration/district";

    /** Flyway's default name, kept for district and control databases. */
    static final String DEFAULT_HISTORY_TABLE = "flyway_schema_history";

    static final String OPS_HISTORY_TABLE = "flyway_ops_schema_history";

    /** Migrates the control database (multi mode only): the registry of districts. */
    public void migrateControl(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        Flyway.configure()
                .dataSource(ds)
                .locations(CONTROL_LOCATION)
                .table(DEFAULT_HISTORY_TABLE)
                .load()
                .migrate();
    }

    /**
     * Migrates the ops tables (jobs, sessions, live events). {@code ds} is the {@code hydrogen_ops}
     * database in multi mode, or the district's own database in single mode.
     */
    public void migrateOps(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        Flyway.configure()
                .dataSource(ds)
                .locations(OPS_LOCATION)
                .table(OPS_HISTORY_TABLE)
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load()
                .migrate();
    }

    /**
     * Migrates one district's database. {@code migrationDs} must connect to that district's database
     * as a user who may alter it. The first run against a new database disconnects every other
     * session in it, including idle connections a pool holds.
     */
    public void migrateDistrict(TenantDescriptor tenant, DataSource migrationDs) {
        migrateDistrictUpTo(tenant, migrationDs, null);
    }

    /** Migrates one district's database up to {@code targetVersion} (or latest when {@code null}). */
    public void migrateDistrictUpTo(TenantDescriptor tenant, DataSource migrationDs, String targetVersion) {
        Objects.requireNonNull(tenant, "tenant");
        Objects.requireNonNull(migrationDs, "migrationDs");
        try {
            enableRowVersioning(migrationDs);
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Could not turn on READ_COMMITTED_SNAPSHOT for district '" + tenant.slug() + "'", e);
        }
        var cfg = Flyway.configure()
                .dataSource(migrationDs)
                .locations(DISTRICT_LOCATION)
                .table(DEFAULT_HISTORY_TABLE)
                .baselineOnMigrate(true)
                .baselineVersion("0");
        if (targetVersion != null && !targetVersion.isBlank()) {
            cfg.target(targetVersion);
        }
        cfg.load().migrate();
    }

    /**
     * Migrates every district, at most {@code maxConcurrency} at a time, each over its own short-lived
     * connections made from the descriptor's {@code jdbcUrl}, {@code username} and {@code password}.
     *
     * <p>Halts on the first failure: districts not yet started are skipped, districts already running
     * are left to finish (a migration is never interrupted part-way), and then the first failure is
     * thrown.
     *
     * @throws DistrictMigrationException naming the first district that failed
     */
    public void migrateAllDistricts(List<TenantDescriptor> tenants, int maxConcurrency) {
        Objects.requireNonNull(tenants, "tenants");
        if (maxConcurrency < 1) {
            throw new IllegalArgumentException("maxConcurrency must be at least 1, but was " + maxConcurrency);
        }
        if (tenants.isEmpty()) {
            return;
        }

        AtomicReference<DistrictMigrationException> firstFailure = new AtomicReference<>();
        ExecutorService workers = Executors.newFixedThreadPool(Math.min(maxConcurrency, tenants.size()));
        boolean interrupted = false;
        try {
            for (TenantDescriptor tenant : tenants) {
                workers.execute(() -> {
                    if (firstFailure.get() != null) {
                        return;
                    }
                    try {
                        migrateDistrict(tenant, migrationDataSourceFor(tenant));
                    } catch (RuntimeException | Error e) {
                        firstFailure.compareAndSet(null, new DistrictMigrationException(tenant.slug(), e));
                    }
                });
            }
        } finally {
            workers.shutdown();
            while (!workers.isTerminated()) {
                try {
                    workers.awaitTermination(1, TimeUnit.MINUTES);
                } catch (InterruptedException e) {
                    // Stop starting districts, but let the ones already migrating finish.
                    interrupted = true;
                    firstFailure.compareAndSet(null, new DistrictMigrationException(null, e));
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        DistrictMigrationException failure = firstFailure.get();
        if (failure != null) {
            throw failure;
        }
    }

    /** Not pooled: every connection Flyway opens is a new one, and closing it really closes it. */
    private static DataSource migrationDataSourceFor(TenantDescriptor tenant) {
        return new DriverManagerDataSource(tenant.jdbcUrl(), tenant.username(), tenant.password());
    }

    private static void enableRowVersioning(DataSource ds) throws SQLException {
        try (Connection connection = ds.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            // ALTER DATABASE ... SET READ_COMMITTED_SNAPSHOT is refused inside a transaction.
            connection.setAutoCommit(true);
            try (Statement statement = connection.createStatement()) {
                boolean readCommittedSnapshot;
                boolean snapshotIsolation;
                try (ResultSet row = statement.executeQuery(
                        "SELECT is_read_committed_snapshot_on, snapshot_isolation_state "
                                + "FROM sys.databases WHERE database_id = DB_ID()")) {
                    row.next();
                    readCommittedSnapshot = row.getBoolean(1);
                    snapshotIsolation = row.getInt(2) == 1;
                }
                if (!readCommittedSnapshot) {
                    statement.execute(
                            "ALTER DATABASE CURRENT SET READ_COMMITTED_SNAPSHOT ON WITH ROLLBACK IMMEDIATE");
                }
                if (!snapshotIsolation) {
                    statement.execute("ALTER DATABASE CURRENT SET ALLOW_SNAPSHOT_ISOLATION ON");
                }
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        }
    }

    /** One district's migration failed, or the run was interrupted before every district started. */
    public static final class DistrictMigrationException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String districtSlug;

        DistrictMigrationException(String districtSlug, Throwable cause) {
            super(
                    districtSlug == null
                            ? "Interrupted while migrating districts; districts not yet started were skipped"
                            : "Migrating district '" + districtSlug
                                    + "' failed; districts not yet started were skipped",
                    cause);
            this.districtSlug = districtSlug;
        }

        /** The district that failed, or null when the run was interrupted instead. */
        public String districtSlug() {
            return districtSlug;
        }
    }
}
