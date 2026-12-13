package org.hydrogen.db.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Runs against a real SQL Server 2022 container: registries, pool budget, and eviction. */
class TenantPoolManagerTest {

    private static String dbA;
    private static String dbB;
    private static String dbC;
    private static String controlDb;

    @BeforeAll
    static void createDistrictDatabases() {
        dbA = SharedSqlServer.createDatabase("district_a");
        dbB = SharedSqlServer.createDatabase("district_b");
        dbC = SharedSqlServer.createDatabase("district_c");
        controlDb = SharedSqlServer.uniqueIdentifier("hydrogen_control");
    }

    @AfterAll
    static void dropDistrictDatabases() {
        SharedSqlServer.dropDatabaseQuietly(dbA);
        SharedSqlServer.dropDatabaseQuietly(dbB);
        SharedSqlServer.dropDatabaseQuietly(dbC);
        SharedSqlServer.dropDatabaseQuietly(controlDb);
    }

    @Test
    void singleTenantRegistryResolvesConfiguredDistrictWithoutCreatingControlDatabase() throws SQLException {
        TenantDescriptor only = district("district-a", dbA);
        TenantRegistry registry = new SingleTenantRegistry(only);

        assertThat(registry.findByHost("district-a.test")).contains(only);
        assertThat(registry.findByHost("evil.example.com")).isEmpty();
        assertThat(registry.findBySlug("district-a")).contains(only);
        assertThat(registry.findBySlug("district-b")).isEmpty();
        assertThat(registry.listActive()).containsExactly(only);

        try (TenantPoolManager pools = new TenantPoolManager(6, 3)) {
            assertThat(currentDatabase(pools.primaryFor(only))).isEqualTo(dbA);
            // In single mode the ops tables live in the district database, on the same pool.
            OpsDataSourceProvider ops = OpsDataSourceProvider.single(pools, only);
            assertThat(currentDatabase(ops.opsDataSource())).isEqualTo(dbA);
            assertThat(pools.activePoolCount()).isEqualTo(1);
        }

        assertThat(queryOnMaster("SELECT DB_ID('" + controlDb + "')")).isNull();
    }

    @Test
    void singleTenantRegistryRequiresConfiguredHostnameUnlessExplicitlyAllowed() {
        TenantDescriptor emptyHosts = new TenantDescriptor(
                "district-a", "District A", Set.of(), jdbcUrl(dbA), null,
                SharedSqlServer.username(), SharedSqlServer.password(), null, null, TenantDescriptor.STATUS_ACTIVE);

        assertThatThrownBy(() -> new SingleTenantRegistry(emptyHosts))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new SingleTenantRegistry(emptyHosts, true).findByHost("sis.internal.example")).contains(emptyHosts);

        TenantDescriptor mixedCaseHost = new TenantDescriptor(
                "district-a", "District A", Set.of("District-A.Test"), jdbcUrl(dbA), null,
                SharedSqlServer.username(), SharedSqlServer.password(), null, null, TenantDescriptor.STATUS_ACTIVE);
        assertThat(new SingleTenantRegistry(mixedCaseHost).findByHost("district-a.test")).contains(mixedCaseHost);
        assertThat(new SingleTenantRegistry(mixedCaseHost).findByHost("other.test")).isEmpty();
    }

    @Test
    void multiTenantRegistryLoadsActiveDistrictsAndHidesSuspendedAndUnknownHosts() throws SQLException {
        executeOnMaster("CREATE DATABASE " + controlDb);
        try (HikariDataSource control = controlDataSource()) {
            Flyway.configure()
                    .dataSource(control)
                    .locations("classpath:db/migration/control")
                    .load()
                    .migrate();
            insertDistrict(control, "district-a", dbA, "active", "district-a.test", "A.Alias.Test");
            insertDistrict(control, "district-b", dbB, "active", "district-b.test");
            insertDistrict(control, "district-s", dbC, "suspended", "suspended.test");

            AtomicLong nanos = new AtomicLong();
            MultiTenantRegistry registry = new MultiTenantRegistry(control, Duration.ofSeconds(30), nanos::get);

            assertThat(registry.findByHost("district-a.test").orElseThrow().slug()).isEqualTo("district-a");
            assertThat(registry.findByHost("a.alias.test").orElseThrow().slug()).isEqualTo("district-a");
            TenantDescriptor b = registry.findByHost("district-b.test").orElseThrow();
            assertThat(b.slug()).isEqualTo("district-b");
            assertThat(b.displayName()).isEqualTo("District district-b");
            assertThat(b.hostnames()).containsExactly("district-b.test");
            assertThat(b.jdbcUrl()).isEqualTo(jdbcUrl(dbB));
            assertThat(b.replicaJdbcUrl()).isNull();
            assertThat(b.username()).isEqualTo(SharedSqlServer.username());
            assertThat(b.password()).isEqualTo(SharedSqlServer.password());
            assertThat(b.sisQueryUsername()).isEqualTo("sis_query");
            assertThat(b.sisQueryPassword()).isEqualTo("query-secret");
            assertThat(b.isActive()).isTrue();

            assertThat(registry.findByHost("suspended.test")).isEmpty();
            assertThat(registry.findByHost("evil.example.com")).isEmpty();
            assertThat(registry.findBySlug("district-b")).contains(b);
            assertThat(registry.findBySlug("district-s")).isEmpty();
            assertThat(registry.findBySlug("nope")).isEmpty();
            assertThat(registry.listActive()).extracting(TenantDescriptor::slug)
                    .containsExactly("district-a", "district-b");

            // The loaded district is usable end to end.
            try (TenantPoolManager pools = new TenantPoolManager(6, 3)) {
                assertThat(currentDatabase(pools.primaryFor(b))).isEqualTo(dbB);
            }

            // Lookups are answered from the snapshot until the TTL passes, then reloaded.
            execute(control, "UPDATE dbo.districts SET status = 'active' WHERE slug = 'district-s'");
            nanos.addAndGet(Duration.ofSeconds(29).toNanos());
            assertThat(registry.findByHost("suspended.test")).isEmpty();
            nanos.addAndGet(Duration.ofSeconds(2).toNanos());
            assertThat(registry.findByHost("suspended.test").orElseThrow().slug()).isEqualTo("district-s");

            // One hostname can never route to two districts.
            assertThatThrownBy(() -> execute(control,
                            "INSERT INTO dbo.district_hostnames (district_id, hostname) "
                                    + "SELECT id, 'DISTRICT-A.test' FROM dbo.districts WHERE slug = 'district-b'"))
                    .isInstanceOf(SQLException.class);

            // A row the registry could not turn into a descriptor is refused at the door.
            assertThatThrownBy(() -> execute(control,
                            "INSERT INTO dbo.districts (slug, display_name, jdbc_url) VALUES ('blank-url', 'Blank', '  ')"))
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> execute(control,
                            "INSERT INTO dbo.districts (slug, display_name, jdbc_url) VALUES (' ', 'Blank', 'jdbc:sqlserver://x')"))
                    .isInstanceOf(SQLException.class);
        } finally {
            SharedSqlServer.dropDatabaseQuietly(controlDb);
        }
    }

    @Test
    void evictsLeastRecentlyUsedPoolAndClosesItToStayWithinGlobalConnectionBudget() throws SQLException {
        TenantDescriptor a = district("district-a", dbA);
        TenantDescriptor b = district("district-b", dbB);
        TenantDescriptor c = district("district-c", dbC);

        try (TenantPoolManager pools = new TenantPoolManager(6, 3)) {
            HikariDataSource poolA = (HikariDataSource) pools.primaryFor(a);
            HikariDataSource poolB = (HikariDataSource) pools.primaryFor(b);
            assertThat(poolA.getMaximumPoolSize()).isEqualTo(3);
            assertThat(poolA.getMinimumIdle()).isEqualTo(1);
            assertThat(poolA.getIdleTimeout()).isEqualTo(60_000);
            assertThat(pools.activePoolCount()).isEqualTo(2);
            assertThat(pools.totalAllocatedMaxConnections()).isEqualTo(6);

            // Touch A so B becomes the least recently used pool.
            assertThat(pools.primaryFor(a)).isSameAs(poolA);

            HikariDataSource poolC = (HikariDataSource) pools.primaryFor(c);

            assertThat(poolB.isClosed()).as("least recently used pool is closed").isTrue();
            assertThat(poolA.isClosed()).isFalse();
            assertThat(poolC.isClosed()).isFalse();
            assertThat(currentDatabase(poolA)).isEqualTo(dbA);
            assertThat(currentDatabase(poolC)).isEqualTo(dbC);
            assertThat(pools.activePoolCount()).isEqualTo(2);
            assertThat(pools.totalAllocatedMaxConnections()).isLessThanOrEqualTo(6);

            // An evicted district simply gets a fresh pool on its next use, pushing out the next LRU (A).
            HikariDataSource poolB2 = (HikariDataSource) pools.primaryFor(b);
            assertThat(poolB2).isNotSameAs(poolB);
            assertThat(currentDatabase(poolB2)).isEqualTo(dbB);
            assertThat(poolA.isClosed()).isTrue();
            assertThat(pools.totalAllocatedMaxConnections()).isLessThanOrEqualTo(6);
        }
    }

    @Test
    void replicaPoolsCountAgainstTheBudgetAndEvictClosesEveryPoolOfTheDistrict() throws SQLException {
        TenantDescriptor a = district("district-a", dbA);
        TenantDescriptor withReplica = new TenantDescriptor(
                "district-b", "District B", Set.of("district-b.test"), jdbcUrl(dbB), jdbcUrl(dbB),
                SharedSqlServer.username(), SharedSqlServer.password(), null, null, TenantDescriptor.STATUS_ACTIVE);

        try (TenantPoolManager pools = new TenantPoolManager(9, 3)) {
            // No replica configured: reads share the primary pool rather than opening a second one.
            assertThat(pools.replicaOrPrimaryFor(a)).isSameAs(pools.primaryFor(a));
            assertThat(pools.activePoolCount()).isEqualTo(1);

            HikariDataSource primary = (HikariDataSource) pools.primaryFor(withReplica);
            HikariDataSource replica = (HikariDataSource) pools.replicaOrPrimaryFor(withReplica);
            assertThat(replica).isNotSameAs(primary);
            assertThat(replica.isReadOnly()).isTrue();
            assertThat(currentDatabase(replica)).isEqualTo(dbB);
            assertThat(pools.activePoolCount()).isEqualTo(3);
            assertThat(pools.totalAllocatedMaxConnections()).isEqualTo(9);

            pools.evict("district-b");

            assertThat(primary.isClosed()).isTrue();
            assertThat(replica.isClosed()).isTrue();
            assertThat(pools.activePoolCount()).isEqualTo(1);
            assertThat(pools.totalAllocatedMaxConnections()).isEqualTo(3);

            pools.evict("never-opened");
            assertThat(pools.activePoolCount()).isEqualTo(1);
        }
    }

    @Test
    void reopensThePoolWhenTheDistrictNowPointsAtADifferentDatabase() throws SQLException {
        try (TenantPoolManager pools = new TenantPoolManager(6, 3)) {
            HikariDataSource before = (HikariDataSource) pools.primaryFor(district("district-a", dbA));

            DataSource after = pools.primaryFor(district("district-a", dbB));

            assertThat(before.isClosed()).isTrue();
            assertThat(currentDatabase(after)).isEqualTo(dbB);
            assertThat(pools.activePoolCount()).isEqualTo(1);
        }
    }

    @Test
    void closingTheManagerClosesEveryPool() {
        TenantPoolManager pools = new TenantPoolManager(6, 3);
        HikariDataSource poolA = (HikariDataSource) pools.primaryFor(district("district-a", dbA));

        pools.close();

        assertThat(poolA.isClosed()).isTrue();
        assertThat(pools.activePoolCount()).isZero();
        assertThat(pools.totalAllocatedMaxConnections()).isZero();
        assertThatThrownBy(() -> pools.primaryFor(district("district-a", dbA)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsABudgetThatCannotHoldOneDistrictPool() {
        assertThatThrownBy(() -> new TenantPoolManager(2, 3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TenantPoolManager(6, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    // --- helpers -------------------------------------------------------------------------------

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    private static TenantDescriptor district(String slug, String database) {
        return new TenantDescriptor(
                slug, "District " + slug, Set.of(slug + ".test"), jdbcUrl(database), null,
                SharedSqlServer.username(), SharedSqlServer.password(), "sis_query", "query-secret",
                TenantDescriptor.STATUS_ACTIVE);
    }

    private static HikariDataSource controlDataSource() {
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(jdbcUrl(controlDb));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(2);
        return ds;
    }

    private static void insertDistrict(
            DataSource control, String slug, String database, String status, String... hostnames)
            throws SQLException {
        try (Connection connection = control.getConnection()) {
            try (var insert = connection.prepareStatement(
                    "INSERT INTO dbo.districts (slug, display_name, jdbc_url, username, password, "
                            + "sis_query_username, sis_query_password, status) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
                insert.setString(1, slug);
                insert.setString(2, "District " + slug);
                insert.setString(3, jdbcUrl(database));
                insert.setString(4, SharedSqlServer.username());
                insert.setString(5, SharedSqlServer.password());
                insert.setString(6, "sis_query");
                insert.setString(7, "query-secret");
                insert.setString(8, status);
                insert.executeUpdate();
            }
            try (var insert = connection.prepareStatement(
                    "INSERT INTO dbo.district_hostnames (district_id, hostname) "
                            + "SELECT id, ? FROM dbo.districts WHERE slug = ?")) {
                for (String hostname : hostnames) {
                    insert.setString(1, hostname);
                    insert.setString(2, slug);
                    insert.executeUpdate();
                }
            }
        }
    }

    private static String currentDatabase(DataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT DB_NAME()")) {
            rows.next();
            return rows.getString(1);
        }
    }

    private static void execute(DataSource dataSource, String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static Connection masterConnection() throws SQLException {
        return DriverManager.getConnection(jdbcUrl("master"), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static void executeOnMaster(String sql) throws SQLException {
        try (Connection connection = masterConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static Object queryOnMaster(String sql) throws SQLException {
        try (Connection connection = masterConnection();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getObject(1);
        }
    }
}
