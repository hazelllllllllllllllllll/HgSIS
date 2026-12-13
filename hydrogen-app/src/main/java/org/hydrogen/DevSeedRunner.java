package org.hydrogen;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Builds the two-district world the language-agnostic conformance suite runs against, on a SQL Server
 * that has nothing of ours on it yet (or has this world from an earlier run).
 *
 * <p>{@link #seed()} creates the {@code hydrogen_control}, {@code hydrogen_ops}, {@code district_a} and
 * {@code district_b} databases when missing, migrates all four, registers both districts and their hosts
 * in the control database, and gives each district a student with id 1: a different person at a different
 * school in each, so the host a request arrives on is the only thing that can pick the right row. It can
 * be run again: each step leaves what is already there alone, and the registry rows are brought back in
 * line with the server it is given.
 *
 * <p>It is only ever created by {@link ConformanceConfig}, which is only active under the
 * {@code conformance} profile, and it runs while the context is being built because the worker's
 * scheduler needs the ops tables to exist before it starts. Its passwords are the SQL Server login's, so
 * nothing here is for production.
 */
final class DevSeedRunner implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DevSeedRunner.class);

    static final String CONTROL_DB = "hydrogen_control";
    static final String OPS_DB = "hydrogen_ops";

    /** One seeded district: its registry row, its database, and the students it gets. */
    record SeedDistrict(String slug, String displayName, String hostname, String database, String schoolName,
            List<SeedStudent> students) {}

    record SeedStudent(String sisId, String uic, String firstName, String lastName, String grade) {}

    static final List<SeedDistrict> DISTRICTS = List.of(
            new SeedDistrict("district-a", "District A", "district-a.localtest.me", "district_a",
                    "Alder Ridge High School",
                    List.of(new SeedStudent("A-1001", "9940281741", "Maya", "Hernandez", "11"),
                            new SeedStudent("A-1002", null, "Noor", "Plainwell", "10"))),
            new SeedDistrict("district-b", "District B", "district-b.localtest.me", "district_b",
                    "Birchwood Middle School",
                    List.of(new SeedStudent("B-2001", "1234567890", "Devon", "Patel", "07"),
                            new SeedStudent("B-2002", null, "Ingrid", "Solheim", "08"))));

    private static final int CONNECT_ATTEMPTS = 30;
    private static final long CONNECT_RETRY_MILLIS = 2_000;

    private final String serverUrl;
    private final String username;
    private final String password;
    private HikariDataSource controlPool;
    private HikariDataSource opsPool;

    /**
     * @param serverUrl a SQL Server JDBC URL that names no database, such as
     *     {@code jdbc:sqlserver://localhost:1433;encrypt=true;trustServerCertificate=true}
     */
    DevSeedRunner(String serverUrl, String username, String password) {
        this.serverUrl = Objects.requireNonNull(serverUrl, "serverUrl");
        this.username = Objects.requireNonNull(username, "username");
        this.password = Objects.requireNonNull(password, "password");
    }

    void seed() {
        awaitServer();
        for (String database : databaseNames()) {
            createDatabaseIfMissing(database);
        }

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateControl(plain(CONTROL_DB));
        migrator.migrateOps(plain(OPS_DB));
        migrator.migrateAllDistricts(districtDescriptors(), DISTRICTS.size());

        for (SeedDistrict district : DISTRICTS) {
            registerInControlDatabase(district);
            seedStudents(district);
        }
        log.info("Conformance seed ready: {} districts, control and ops databases migrated", DISTRICTS.size());
    }

    /** A pool on {@code hydrogen_control}; owned by this runner and closed with it. */
    synchronized HikariDataSource controlPool() {
        if (controlPool == null) {
            controlPool = pool("hydrogen-control", CONTROL_DB, 2);
        }
        return controlPool;
    }

    /** A pool on {@code hydrogen_ops}; owned by this runner and closed with it. */
    synchronized HikariDataSource opsPool() {
        if (opsPool == null) {
            opsPool = pool("hydrogen-ops", OPS_DB, 10);
        }
        return opsPool;
    }

    @Override
    public synchronized void close() {
        if (controlPool != null) {
            controlPool.close();
            controlPool = null;
        }
        if (opsPool != null) {
            opsPool.close();
            opsPool = null;
        }
    }

    // ---- databases and migrations -----------------------------------------------------------------

    private static List<String> databaseNames() {
        return java.util.stream.Stream.concat(
                        java.util.stream.Stream.of(CONTROL_DB, OPS_DB),
                        DISTRICTS.stream().map(SeedDistrict::database))
                .toList();
    }

    private String urlFor(String database) {
        return serverUrl + (serverUrl.endsWith(";") ? "" : ";") + "databaseName=" + database;
    }

    private DriverManagerDataSource plain(String database) {
        return new DriverManagerDataSource(urlFor(database), username, password);
    }

    private HikariDataSource pool(String name, String database, int maxSize) {
        HikariConfig config = new HikariConfig();
        config.setPoolName(name);
        config.setJdbcUrl(urlFor(database));
        config.setUsername(username);
        config.setPassword(password);
        config.setMaximumPoolSize(maxSize);
        config.setMinimumIdle(1);
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }

    /** SQL Server in a container takes a while to accept logins; wait for it rather than fail the boot. */
    private void awaitServer() {
        SQLException last = null;
        for (int attempt = 1; attempt <= CONNECT_ATTEMPTS; attempt++) {
            try (Connection ignored = DriverManager.getConnection(serverUrl, username, password)) {
                return;
            } catch (SQLException e) {
                last = e;
                log.info("Waiting for SQL Server ({}/{}): {}", attempt, CONNECT_ATTEMPTS, e.getMessage());
                try {
                    Thread.sleep(CONNECT_RETRY_MILLIS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while waiting for SQL Server", interrupted);
                }
            }
        }
        throw new IllegalStateException("SQL Server did not accept a login at " + serverUrl, last);
    }

    private void createDatabaseIfMissing(String database) {
        // Names come from the constants above, never from input, so they are safe to put in the statement.
        try (Connection connection = DriverManager.getConnection(serverUrl, username, password);
                Statement statement = connection.createStatement()) {
            statement.execute("IF DB_ID(N'" + database + "') IS NULL CREATE DATABASE [" + database + "]");
        } catch (SQLException e) {
            throw new IllegalStateException("Could not create database " + database, e);
        }
    }

    private List<TenantDescriptor> districtDescriptors() {
        return DISTRICTS.stream().map(this::descriptorOf).toList();
    }

    private TenantDescriptor descriptorOf(SeedDistrict district) {
        return new TenantDescriptor(district.slug(), district.displayName(), Set.of(district.hostname()),
                urlFor(district.database()), null, username, password, null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    // ---- rows ---------------------------------------------------------------------------------------

    private void registerInControlDatabase(SeedDistrict district) {
        JdbcClient control = JdbcClient.create(plain(CONTROL_DB));
        String jdbcUrl = urlFor(district.database());
        int updated = control.sql("""
                        UPDATE dbo.districts
                           SET display_name = ?, jdbc_url = ?, username = ?, password = ?, status = N'active',
                               updated_at = SYSUTCDATETIME()
                         WHERE slug = ?
                        """)
                .params(district.displayName(), jdbcUrl, username, password, district.slug())
                .update();
        if (updated == 0) {
            control.sql("INSERT INTO dbo.districts (slug, display_name, jdbc_url, username, password) "
                            + "VALUES (?, ?, ?, ?, ?)")
                    .params(district.slug(), district.displayName(), jdbcUrl, username, password)
                    .update();
        }
        control.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.district_hostnames WHERE hostname = ?)
                            INSERT INTO dbo.district_hostnames (hostname, district_id)
                            SELECT ?, id FROM dbo.districts WHERE slug = ?
                        """)
                .params(district.hostname(), district.hostname(), district.slug())
                .update();
    }

    /** District row, school, then students, so a fresh database gives the first student id 1. */
    private void seedStudents(SeedDistrict district) {
        JdbcClient db = JdbcClient.create(plain(district.database()));
        db.sql("IF NOT EXISTS (SELECT 1 FROM dbo.districts WHERE slug = ?) "
                        + "INSERT INTO dbo.districts (slug, name) VALUES (?, ?)")
                .params(district.slug(), district.slug(), district.displayName())
                .update();
        db.sql("IF NOT EXISTS (SELECT 1 FROM dbo.schools WHERE name = ?) "
                        + "INSERT INTO dbo.schools (district_id, name) "
                        + "SELECT id, ? FROM dbo.districts WHERE slug = ?")
                .params(district.schoolName(), district.schoolName(), district.slug())
                .update();
        for (SeedStudent student : district.students()) {
            db.sql("""
                            IF NOT EXISTS (SELECT 1 FROM dbo.students WHERE sis_id = ?)
                                INSERT INTO dbo.students (school_id, sis_id, uic, first_name, last_name, grade_level, status)
                                SELECT id, ?, ?, ?, ?, ?, N'active' FROM dbo.schools WHERE name = ?
                            """)
                    .params(student.sisId(), student.sisId(), student.uic(), student.firstName(),
                            student.lastName(), student.grade(), district.schoolName())
                    .update();
        }

        SeedStudent first = district.students().getFirst();
        String lastNameOfId1 = db.sql("SELECT last_name FROM dbo.students WHERE id = 1")
                .query(String.class)
                .optional()
                .orElse(null);
        if (!first.lastName().equals(lastNameOfId1)) {
            throw new IllegalStateException("Expected " + district.database() + " to hold " + first.lastName()
                    + " as student 1 but found " + lastNameOfId1
                    + "; drop the database so the conformance seed can start from empty");
        }
    }
}
