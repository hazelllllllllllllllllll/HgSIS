package org.hydrogen.dr.sqlserver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.dr.sqlserver.DrRehearsalReport.Outcome;
import org.hydrogen.dr.sqlserver.DrRehearsalReport.Status;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container.ExecResult;

/**
 * LIVE: backs up a real, migrated district database on the shared SQL Server 2022 container with
 * COPY_ONLY + CHECKSUM, verifies it, restores it as an isolated rehearsal database, checks that the
 * restored database is the same district database (row counts, checksums, RCSI, no security policies,
 * sis_query isolation), proves the live source and a sibling district were untouched, and cleans up
 * both databases and every .bak file.
 */
class DistrictBackupRehearsalTest {

    private static String source;
    private static String sibling;
    private static final List<String> EXTRA_DATABASES = new ArrayList<>();
    private static final List<String> BACKUP_FILES = new ArrayList<>();

    private static final long PROBE_USER = 42;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        source = SharedSqlServer.createDatabase("dr_src");
        sibling = SharedSqlServer.createDatabase("dr_sib");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district(source), district(sibling)), 2);
        seed(source, "Source", 3);
        seed(sibling, "Sibling", 2);
    }

    @AfterAll
    static void cleanUp() throws Exception {
        for (String file : BACKUP_FILES) {
            deleteBackupFile(file);
        }
        List<String> extras = List.copyOf(EXTRA_DATABASES);
        extras.forEach(SharedSqlServer::dropDatabaseQuietly);
        SharedSqlServer.dropDatabaseQuietly(source);
        SharedSqlServer.dropDatabaseQuietly(sibling);
        for (String extra : extras) {
            assertThat(databasesLike(extra)).as("leftover test database " + extra).isEmpty();
        }
        // No database of ours, including any rehearsal database named after the source, may survive.
        assertThat(databasesLike("%" + source + "%")).isEmpty();
        assertThat(databasesLike("%" + sibling + "%")).isEmpty();
        for (String file : BACKUP_FILES) {
            assertThat(fileExists(file)).as("leftover .bak " + file).isFalse();
        }
    }

    @Test
    void backsUpVerifiesAndRestoresIntoAnIsolatedRehearsalDatabaseThenCleansUp() throws Exception {
        // Give the source a real, non-COPY_ONLY full backup first, so it has a differential base. A
        // COPY_ONLY rehearsal must leave that base exactly where it was.
        String regularBackup = fullBackupOutsideTheService(source);
        BACKUP_FILES.add(regularBackup);
        String baseLsnBefore = scalarString(server -> "SELECT CAST(MAX(differential_base_lsn) AS NVARCHAR(40)) "
                + "FROM sys.master_files WHERE type = 0 AND database_id = DB_ID('" + source + "')");
        assertThat(baseLsnBefore).as("regular full backup set a differential base").isNotNull();
        long siblingStudents = count(sibling, "dbo.students");
        long siblingChanges = count(sibling, "dbo.record_changes");
        long sourceStudents = count(source, "dbo.students");
        long sourceChanges = count(source, "dbo.record_changes");
        assertThat(sourceStudents).isEqualTo(3);
        assertThat(sourceChanges).as("the audit trigger recorded the seeded students").isGreaterThan(0);

        DistrictBackupRehearsalService service = new DistrictBackupRehearsalService(
                connections(),
                RehearsalOptions.defaults().withReportingProbeUserId(PROBE_USER));
        DrRehearsalReport report = service.rehearse(source);
        BACKUP_FILES.add(report.backupPath());

        assertThat(report.status()).as(report.toJson()).isEqualTo(Status.PASSED);
        assertThat(report.districtDatabase()).isEqualTo(source);
        assertThat(report.rehearsalDatabase()).startsWith("rh_").endsWith(source).isNotEqualTo(source);
        assertThat(DistrictBackupRehearsalService.isAllowedDatabaseName(report.rehearsalDatabase())).isTrue();
        assertThat(report.rehearsalDatabaseDropped()).isTrue();

        // Backup facts, as recorded by msdb.
        assertThat(report.backup().copyOnly()).isTrue();
        assertThat(report.backup().hasChecksums()).isTrue();
        assertThat(report.backup().verifyOnlyPassed()).isTrue();
        assertThat(report.backup().backupSizeBytes()).isPositive();
        assertThat(report.files()).extracting(DrRehearsalReport.BackupFile::type).containsExactlyInAnyOrder("D", "L");
        assertThat(fileExists(report.backupPath())).as(".bak exists on the SQL Server host").isTrue();

        // Every check passed, and the ones the brief names are present.
        assertThat(report.checks()).extracting(DrRehearsalReport.Check::outcome).containsOnly(Outcome.PASS);
        assertThat(report.check("backup-copy-only").outcome()).isEqualTo(Outcome.PASS);
        assertThat(report.check("backup-chain-untouched").detail()).contains(baseLsnBefore);
        assertThat(report.check("restore-verifyonly").outcome()).isEqualTo(Outcome.PASS);
        assertThat(report.check("read-committed-snapshot-on").detail()).contains("=1");
        assertThat(report.check("no-security-policies").detail()).contains("rows=0");
        assertThat(report.check("sis-query-user-present").outcome()).isEqualTo(Outcome.PASS);
        assertThat(report.check("sis-query-isolation").detail())
                .contains("denied (error 229)")
                .contains("reporting.students_v readable")
                .contains("visible rows=3");
        assertThat(report.check("table-students").detail()).contains("rows=3");
        assertThat(report.check("table-record_changes").detail()).contains("rows=" + sourceChanges);
        assertThat(report.check("table-schools").detail()).contains("rows=2");
        assertThat(report.check("rehearsal-dropped").outcome()).isEqualTo(Outcome.PASS);

        // The rehearsal database is gone, and nothing on the server is left named after it.
        assertThat(databasesLike(report.rehearsalDatabase())).isEmpty();
        assertThat(databasesLike("rh[_]%" + source)).isEmpty();

        // The live source and the sibling district are untouched.
        assertThat(count(source, "dbo.students")).isEqualTo(sourceStudents);
        assertThat(count(source, "dbo.record_changes")).isEqualTo(sourceChanges);
        assertThat(count(sibling, "dbo.students")).isEqualTo(siblingStudents);
        assertThat(count(sibling, "dbo.record_changes")).isEqualTo(siblingChanges);
        String baseLsnAfter = scalarString(server -> "SELECT CAST(MAX(differential_base_lsn) AS NVARCHAR(40)) "
                + "FROM sys.master_files WHERE type = 0 AND database_id = DB_ID('" + source + "')");
        assertThat(baseLsnAfter).as("COPY_ONLY must not move the production differential base").isEqualTo(baseLsnBefore);
        assertThat(scalarString(server -> "SELECT state_desc FROM sys.databases WHERE name = '" + source + "'"))
                .isEqualTo("ONLINE");

        // The report is JSON (Jackson 3) and carries no credential or connection string.
        String json = report.toJson();
        assertThat(json).contains("\"status\" : \"PASSED\"").contains("\"districtDatabase\"");
        assertThat(json).doesNotContain(SharedSqlServer.password()).doesNotContain("jdbc:");

        // Dispose of the backup on the server host, and prove it is gone.
        deleteBackupFile(report.backupPath());
        assertThat(fileExists(report.backupPath())).isFalse();
    }

    @Test
    void theRehearsalDatabaseIsStillDroppedWhenAFailureHitsAfterARealRestore() throws Exception {
        // Fail the moment the service opens the restored database (the sis_query isolation step), i.e.
        // after the backup, VERIFYONLY and a real RESTORE have all succeeded.
        ConnectionFactory failsOnRestored = database -> {
            if (database != null && database.startsWith("rh_")) {
                throw new SQLException("simulated failure opening the rehearsal database");
            }
            return connections().open(database);
        };

        DrRehearsalReport report = new DistrictBackupRehearsalService(failsOnRestored, RehearsalOptions.defaults())
                .rehearse(source);
        BACKUP_FILES.add(report.backupPath());

        assertThat(report.status()).isEqualTo(Status.FAILED);
        assertThat(report.check("restore-isolated").outcome()).isEqualTo(Outcome.PASS); // the restore really ran
        assertThat(report.check("rehearsal-aborted").detail()).contains("simulated failure");
        assertThat(report.check("rehearsal-dropped").outcome()).isEqualTo(Outcome.PASS);
        assertThat(report.rehearsalDatabaseDropped()).isTrue();
        assertThat(databasesLike(report.rehearsalDatabase())).isEmpty();
        assertThat(databasesLike("rh[_]%" + source)).isEmpty();
        deleteBackupFile(report.backupPath());
        assertThat(fileExists(report.backupPath())).isFalse();
    }

    @Test
    void rehearsalRefusesToTouchAnExistingDatabaseOfTheSameName() throws Exception {
        String taken = SharedSqlServer.createDatabase("dr_taken");
        EXTRA_DATABASES.add(taken);
        try (Connection c = connect(taken); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE dbo.precious (id INT NOT NULL); INSERT INTO dbo.precious VALUES (1)");
        }

        DrRehearsalReport report = new DistrictBackupRehearsalService(connections(), RehearsalOptions.defaults())
                .rehearse(source, taken);

        assertThat(report.status()).isEqualTo(Status.FAILED);
        assertThat(report.check("rehearsal-aborted").detail()).contains("already exists");
        assertThat(report.backupPath()).isNull(); // refused before any backup was taken
        assertThat(count(taken, "dbo.precious")).as("an existing database must never be dropped or restored over").isEqualTo(1);
    }

    @Test
    void aMissingDistrictDatabaseIsAFailedReportNotAnException() {
        String missing = SharedSqlServer.uniqueIdentifier("dr_missing");

        DrRehearsalReport report = new DistrictBackupRehearsalService(connections(), RehearsalOptions.defaults())
                .rehearse(missing);

        assertThat(report.status()).isEqualTo(Status.FAILED);
        assertThat(report.check("rehearsal-aborted").detail()).contains("does not exist");
        assertThat(report.rehearsalDatabaseDropped()).isTrue(); // nothing was created, so nothing is left
    }

    @Test
    void sqlInjectionAndSystemDatabaseNamesNeverReachTheServer() {
        ConnectionFactory exploding = database -> {
            throw new AssertionError("the service must reject the name before opening any connection");
        };
        DistrictBackupRehearsalService service = new DistrictBackupRehearsalService(exploding, RehearsalOptions.defaults());

        for (String bad : List.of(
                "x]; DROP DATABASE master; --", "dr_src; SHUTDOWN", "Dr_Upper", "dr-hyphen", "dr src", "",
                "a".repeat(65), "master", "tempdb", "msdb", "model", "dаta", "db\n", "db'--", "[dr_src]")) {
            assertThatThrownBy(() -> service.rehearse(bad)).as("source name: %s", bad)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.rehearse(source, bad)).as("rehearsal name: %s", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> service.rehearse(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.rehearse(source, source)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DistrictBackupRehearsalService(exploding,
                RehearsalOptions.defaults().withBackupDirectory("/var/opt/mssql/data/../../etc")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DistrictBackupRehearsalService(exploding,
                RehearsalOptions.defaults().withBackupDirectory("/tmp/x'; DROP DATABASE master; --")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(DistrictBackupRehearsalService.isAllowedDatabaseName("dr_src_0123abcd")).isTrue();
        assertThat(DistrictBackupRehearsalService.isAllowedDatabaseName("a".repeat(64))).isTrue();
    }

    // ---- helpers -------------------------------------------------------------------------------

    private static ConnectionFactory connections() {
        return database -> database == null
                ? DriverManager.getConnection(SharedSqlServer.serverJdbcUrl(), SharedSqlServer.username(), SharedSqlServer.password())
                : connect(database);
    }

    private static Connection connect(String database) throws SQLException {
        return DriverManager.getConnection(SharedSqlServer.jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static TenantDescriptor district(String database) {
        String slug = database.replace('_', '-');
        return new TenantDescriptor(slug, "District " + database, Set.of(slug + ".test"),
                SharedSqlServer.jdbcUrl(database), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private static void seed(String database, String label, int students) throws SQLException {
        try (Connection c = connect(database); Statement s = c.createStatement()) {
            s.execute("INSERT INTO dbo.districts (slug, name) VALUES (N'" + database + "', N'District " + label + "')");
            s.execute("SET IDENTITY_INSERT dbo.schools ON");
            s.execute("INSERT INTO dbo.schools (id, district_id, name) SELECT 1, id, N'" + label + " North' FROM dbo.districts "
                    + "UNION ALL SELECT 2, id, N'" + label + " South' FROM dbo.districts");
            s.execute("SET IDENTITY_INSERT dbo.schools OFF");
            s.execute("SET IDENTITY_INSERT dbo.users ON");
            s.execute("INSERT INTO dbo.users (id, email, display_name) VALUES (" + PROBE_USER + ", N'u@" + database + ".test', N'U')");
            s.execute("SET IDENTITY_INSERT dbo.users OFF");
            s.execute("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (" + PROBE_USER + ", 1)");
            for (int i = 1; i <= students; i++) {
                s.execute("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, uic) VALUES "
                        + "(1, N'" + label + "-" + i + "', N'First" + i + "', N'Last" + i + "', N'11111111" + (10 + i) + "')");
            }
        }
    }

    /** A plain (non-COPY_ONLY) full backup, taken the way production's nightly job would. */
    private static String fullBackupOutsideTheService(String database) throws SQLException {
        try (Connection c = connections().open(null); Statement s = c.createStatement()) {
            String dir;
            try (ResultSet rs = s.executeQuery("SELECT CAST(SERVERPROPERTY('InstanceDefaultBackupPath') AS NVARCHAR(400))")) {
                rs.next();
                dir = rs.getString(1);
            }
            String path = dir.replaceAll("/$", "") + "/" + database + "_regular_" + System.nanoTime() + ".bak";
            try (PreparedStatement ps = c.prepareStatement("BACKUP DATABASE [" + database + "] TO DISK = ? WITH INIT, CHECKSUM")) {
                ps.setString(1, path);
                ps.execute();
            }
            return path;
        }
    }

    private static long count(String database, String table) throws SQLException {
        try (Connection c = connect(database); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT COUNT_BIG(*) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private interface Sql {
        String sql(Connection server);
    }

    private static String scalarString(Sql sql) throws SQLException {
        try (Connection c = connections().open(null); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql.sql(c))) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static List<String> databasesLike(String pattern) throws SQLException {
        List<String> names = new ArrayList<>();
        try (Connection c = connections().open(null);
                PreparedStatement ps = c.prepareStatement("SELECT name FROM sys.databases WHERE name LIKE ?")) {
            ps.setString(1, pattern);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    names.add(rs.getString(1));
                }
            }
        }
        return names;
    }

    private static boolean fileExists(String path) throws Exception {
        ExecResult result = SharedSqlServer.container().execInContainer("test", "-e", path);
        return result.getExitCode() == 0;
    }

    private static void deleteBackupFile(String path) throws Exception {
        if (path != null) {
            SharedSqlServer.container().execInContainer("rm", "-f", path);
        }
    }
}
