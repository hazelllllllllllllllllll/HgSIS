package org.hydrogen.dr.sqlserver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.dr.sqlserver.DrRehearsalReport.Outcome;
import org.hydrogen.dr.sqlserver.DrRehearsalReport.Status;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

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
    private static boolean expressEdition;
    private static final List<String> EXTRA_DATABASES = new ArrayList<>();
    private static final List<String> BACKUP_FILES = new ArrayList<>();

    private static final long PROBE_USER = 42;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        expressEdition = detectExpressEdition();
        source = SharedSqlServer.createDatabase("dr_src");
        sibling = SharedSqlServer.createDatabase("dr_sib");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district(source), district(sibling)), 2);
        seed(source, "Source", 3);
        seed(sibling, "Sibling", 2);
    }

    @AfterAll
    static void cleanUp() throws Exception {
        List<Throwable> cleanupErrors = new ArrayList<>();
        List<String> files = BACKUP_FILES.stream().filter(Objects::nonNull).distinct().toList();
        for (String file : files) {
            try {
                deleteBackupFile(file);
            } catch (Exception e) {
                cleanupErrors.add(e);
            }
        }
        List<String> extras = EXTRA_DATABASES.stream().filter(Objects::nonNull).distinct().toList();
        for (String extra : extras) {
            try {
                forceDrop(extra);
            } catch (Exception e) {
                cleanupErrors.add(e);
            }
        }
        SharedSqlServer.dropDatabaseQuietly(source);
        SharedSqlServer.dropDatabaseQuietly(sibling);
        if (!cleanupErrors.isEmpty()) {
            AssertionError error = new AssertionError(
                    "Cleanup failed with " + cleanupErrors.size() + " error(s): " + cleanupErrors.getFirst().getMessage());
            cleanupErrors.forEach(error::addSuppressed);
            throw error;
        }
        for (String extra : extras) {
            assertThat(databasesLike(extra)).as("leftover test database " + extra).isEmpty();
        }
        // No database of ours, including any rehearsal database named after the source, may survive.
        if (source != null) {
            assertThat(databasesLike("%" + source + "%")).isEmpty();
        }
        if (sibling != null) {
            assertThat(databasesLike("%" + sibling + "%")).isEmpty();
        }
        for (String file : files) {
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
                rehearsalOptions().withReportingProbeUserId(PROBE_USER));
        DrRehearsalReport report = service.rehearse(source);
        BACKUP_FILES.add(report.backupPath());

        assertThat(report.status()).as(report.toJson()).isEqualTo(Status.PASSED);
        assertThat(report.districtDatabase()).isEqualTo(source);
        assertThat(report.rehearsalDatabase()).startsWith("rh_").endsWith(source).isNotEqualTo(source)
                .matches("rh_[0-9a-f]{8}_[a-z0-9_]{1,52}");
        assertThat(DistrictBackupRehearsalService.isAllowedRehearsalName(report.rehearsalDatabase())).isTrue();
        assertThat(report.rehearsalDatabaseDropped()).isTrue();
        assertThat(report.rehearsalDatabaseLeftInPlace()).isFalse();
        assertThat(report.rehearsalDatabaseLeftInPlaceReason()).isNull();

        // Backup facts, as recorded by msdb.
        assertThat(report.backup().copyOnly()).isTrue();
        assertThat(report.backup().hasChecksums()).isTrue();
        assertThat(report.backup().verifyOnlyPassed()).isTrue();
        assertThat(report.backup().backupSizeBytes()).isPositive();
        assertThat(report.backup().position()).as("the only backup set in its own new file").isEqualTo(1);
        assertThat(report.backup().encrypted()).isFalse();
        assertThat(report.files()).extracting(DrRehearsalReport.BackupFile::type).containsExactlyInAnyOrder("D", "L");

        // The plaintext .bak is gone: the service deletes what it made.
        assertThat(report.backupPath()).isNotNull();
        assertThat(report.backupFileDeleted()).isTrue();
        assertThat(report.backupFileLeftAt()).isNull();
        assertThat(fileExists(report.backupPath())).as(".bak removed from the SQL Server host").isFalse();

        // Every check passed, and the ones the brief names are present.
        assertThat(report.checks()).extracting(DrRehearsalReport.Check::outcome).containsOnly(Outcome.PASS);
        assertThat(report.check("backup-copy-only").outcome()).isEqualTo(Outcome.PASS);
        assertThat(report.check("backup-own-file").detail()).contains("position=1");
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
        assertThat(report.check("backup-file-deleted").outcome()).isEqualTo(Outcome.PASS);

        // The rehearsal database is gone. (Interloper tests leave their own rh_ databases until @AfterAll,
        // which then proves nothing named after the source survives.)
        assertThat(databasesLike(report.rehearsalDatabase())).isEmpty();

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
        assertThat(json).contains("\"status\" : \"PASSED\"").contains("\"districtDatabase\"")
                .contains("\"rehearsalDatabaseLeftInPlace\" : false").contains("\"backupFileDeleted\" : true");
        assertThat(json).doesNotContain(SharedSqlServer.password()).doesNotContain("jdbc:");
    }

    @Test
    void theRehearsalDatabaseAndBackupAreStillRemovedWhenAFailureHitsAfterARealRestore() throws Exception {
        // Fail the moment the service opens the restored database (the sis_query isolation step), i.e.
        // after the backup, VERIFYONLY and a real RESTORE have all succeeded.
        ConnectionFactory failsOnRestored = database -> {
            if (database != null && database.startsWith("rh_")) {
                throw new SQLException("simulated failure opening the rehearsal database");
            }
            return connections().open(database);
        };

        DrRehearsalReport report = new DistrictBackupRehearsalService(failsOnRestored, rehearsalOptions())
                .rehearse(source);
        BACKUP_FILES.add(report.backupPath());

        assertThat(report.status()).isEqualTo(Status.FAILED);
        assertThat(report.check("restore-isolated").outcome()).isEqualTo(Outcome.PASS); // the restore really ran
        assertThat(report.check("rehearsal-aborted").detail()).contains("simulated failure");
        assertThat(report.check("rehearsal-dropped").outcome()).isEqualTo(Outcome.PASS);
        assertThat(report.rehearsalDatabaseDropped()).isTrue();
        assertThat(report.rehearsalDatabaseLeftInPlace()).isFalse();
        assertThat(databasesLike(report.rehearsalDatabase())).isEmpty();
        assertThat(report.backupFileDeleted()).as("deleted on failure too").isTrue();
        assertThat(fileExists(report.backupPath())).isFalse();
    }

    @Test
    void aPreExistingDatabaseWithTheRehearsalNameIsRefusedAndNeverTouched() throws Exception {
        String taken = "rh_" + HexFormat.of().formatHex(new byte[] {1, 2, 3, 4}) + "_" + SharedSqlServer.uniqueIdentifier("taken");
        createDatabaseWithMarker(taken);

        DrRehearsalReport report = new DistrictBackupRehearsalService(connections(), rehearsalOptions())
                .rehearse(source, taken);

        assertThat(report.status()).isEqualTo(Status.FAILED);
        assertThat(report.check("rehearsal-aborted").detail()).contains("already exists");
        assertThat(report.backupPath()).isNull(); // refused before any backup was taken
        assertThat(report.rehearsalDatabaseDropped()).isFalse();
        assertThat(count(taken, "dbo.precious")).as("an existing database must never be dropped or restored over").isEqualTo(1);
    }

    @Test
    void aDatabaseCreatedBetweenTheCheckAndTheRestoreIsLeftInPlace() throws Exception {
        // A concurrent actor creates a database under the rehearsal name after the existence check passed and
        // just before RESTORE runs. The restore fails; the service must not drop what it did not create.
        String[] interloper = new String[1];
        InterceptingConnections conns = new InterceptingConnections(connections())
                .before("RESTORE DATABASE ", sql -> {
                    interloper[0] = bracketName(sql);
                    createDatabaseWithMarker(interloper[0]);
                });

        DrRehearsalReport report = new DistrictBackupRehearsalService(conns, rehearsalOptions()).rehearse(source);
        BACKUP_FILES.add(report.backupPath());

        assertThat(conns.fired("RESTORE DATABASE ")).isTrue();
        assertThat(report.rehearsalDatabase()).isEqualTo(interloper[0]);
        assertThat(report.status()).isEqualTo(Status.FAILED);
        assertThat(report.rehearsalDatabaseDropped()).isFalse();
        assertThat(report.rehearsalDatabaseLeftInPlace()).isTrue();
        assertThat(report.rehearsalDatabaseLeftInPlaceReason()).contains("not created by this run").contains("nonce");
        assertThat(report.check("rehearsal-dropped").outcome()).isEqualTo(Outcome.FAIL);
        assertThat(count(interloper[0], "dbo.precious")).as("the interloper's database is intact").isEqualTo(1);
        assertThat(report.backupFileDeleted()).isTrue();
    }

    @Test
    void someoneElsesRestoringDatabaseUnderTheRehearsalNameIsNeverDropped() throws Exception {
        // The nastier race: the interloper's database is itself in RESTORING, which is exactly the state a
        // failed restore of ours would leave. Its files do not carry this run's nonce, so it is left alone.
        String siblingBak = copyOnlyBackup(sibling);
        String[] interloper = new String[1];
        InterceptingConnections conns = new InterceptingConnections(connections())
                .before("RESTORE DATABASE ", sql -> {
                    interloper[0] = bracketName(sql);
                    EXTRA_DATABASES.add(interloper[0]);
                    restoreAs(siblingBak, interloper[0], "_interloper", false);
                });

        DrRehearsalReport report = new DistrictBackupRehearsalService(conns, rehearsalOptions()).rehearse(source);
        BACKUP_FILES.add(report.backupPath());

        assertThat(report.status()).isEqualTo(Status.FAILED);
        assertThat(report.check("rehearsal-aborted").outcome()).isEqualTo(Outcome.FAIL); // our RESTORE failed
        assertThat(report.rehearsalDatabaseDropped()).isFalse();
        assertThat(report.rehearsalDatabaseLeftInPlace()).isTrue();
        assertThat(report.rehearsalDatabaseLeftInPlaceReason()).contains("not created by this run").contains("nonce");
        assertThat(scalarString(server -> "SELECT state_desc FROM sys.databases WHERE name = '" + interloper[0] + "'"))
                .isEqualTo("RESTORING");
    }

    @Test
    void aRehearsalDatabaseReplacedAfterTheRestoreIsLeftInPlace() throws Exception {
        // After our restore succeeded and ownership (database_id + create_date) was recorded, someone drops it
        // and restores another database under the same name onto the very same file paths (so even the file
        // nonce matches; database ids are reused, so only create_date tells them apart). Not ours: left alone.
        String siblingBak = copyOnlyBackup(sibling);
        String[] name = new String[1];
        InterceptingConnections conns = new InterceptingConnections(connections())
                .before("RESTORE DATABASE ", sql -> name[0] = bracketName(sql))
                .after("hydrogen-dr:ownership", sql -> {
                    EXTRA_DATABASES.add(name[0]);
                    List<String[]> files = filesOf(name[0]);
                    forceDrop(name[0]);
                    Thread.sleep(50); // create_date has ~3 ms resolution
                    restoreOnto(siblingBak, name[0], files);
                });

        DrRehearsalReport report = new DistrictBackupRehearsalService(conns, rehearsalOptions()).rehearse(source);
        BACKUP_FILES.add(report.backupPath());

        assertThat(conns.fired("hydrogen-dr:ownership")).isTrue();
        assertThat(report.status()).isEqualTo(Status.FAILED);
        assertThat(report.rehearsalDatabaseDropped()).isFalse();
        assertThat(report.rehearsalDatabaseLeftInPlace()).isTrue();
        assertThat(report.rehearsalDatabaseLeftInPlaceReason()).contains("not created by this run").contains("create_date");
        assertThat(count(name[0], "dbo.students")).as("the replacement (sibling data) is intact").isEqualTo(2);
    }

    @Test
    void cleanupStillHappensWhenTheServerSessionWasKilled() throws Exception {
        // A DBA's "ALTER DATABASE ... ROLLBACK IMMEDIATE" (or a network blip) kills the service's main session
        // mid-rehearsal. The drop and the .bak deletion must not be lost with it: they reopen a connection.
        InterceptingConnections conns = new InterceptingConnections(connections());
        conns.before("EXECUTE AS USER", sql -> conns.opened().get(0).close());

        DrRehearsalReport report = new DistrictBackupRehearsalService(conns, rehearsalOptions()).rehearse(source);
        BACKUP_FILES.add(report.backupPath());

        assertThat(conns.fired("EXECUTE AS USER")).isTrue();
        assertThat(report.rehearsalDatabaseDropped()).as(report.toJson()).isTrue();
        assertThat(report.rehearsalDatabaseLeftInPlace()).isFalse();
        assertThat(databasesLike(report.rehearsalDatabase())).isEmpty();
        assertThat(report.backupFileDeleted()).isTrue();
        assertThat(fileExists(report.backupPath())).isFalse();
    }

    @Test
    void aNightlyFullBackupLandingMidRehearsalIsReportedAsTheCauseOfAMovedBase() throws Exception {
        InterceptingConnections conns = new InterceptingConnections(connections())
                .after("BACKUP DATABASE [" + source + "]", sql -> BACKUP_FILES.add(fullBackupOutsideTheService(source)));

        DrRehearsalReport report = new DistrictBackupRehearsalService(conns, rehearsalOptions()).rehearse(source);
        BACKUP_FILES.add(report.backupPath());

        assertThat(conns.fired("BACKUP DATABASE [" + source + "]")).isTrue();
        assertThat(report.check("backup-chain-untouched").outcome()).as(report.toJson()).isEqualTo(Outcome.WARN);
        assertThat(report.check("backup-chain-untouched").detail()).contains("base moved by another backup");
        assertThat(report.check("backup-copy-only").outcome()).isEqualTo(Outcome.PASS);
        assertThat(report.status()).isEqualTo(Status.PASSED_WITH_WARNINGS);
    }

    @Test
    void aBackupFileThatCannotBeDeletedIsReportedLoudly() throws Exception {
        InterceptingConnections conns = new InterceptingConnections(connections())
                .before("xp_delete_files", sql -> {
                    throw new SQLException("simulated: EXECUTE permission denied on xp_delete_files", "42000", 229);
                });

        DrRehearsalReport report = new DistrictBackupRehearsalService(conns, rehearsalOptions()).rehearse(source);
        BACKUP_FILES.add(report.backupPath());

        assertThat(report.status()).isEqualTo(Status.FAILED);
        assertThat(report.backupFileDeleted()).isFalse();
        assertThat(report.backupFileLeftAt()).isEqualTo(report.backupPath());
        assertThat(report.check("backup-file-deleted").outcome()).isEqualTo(Outcome.FAIL);
        assertThat(report.check("backup-file-deleted").detail()).contains(report.backupPath()).contains("PII")
                .contains("permission denied");
        assertThat(fileExists(report.backupPath())).isTrue();
        assertThat(report.rehearsalDatabaseDropped()).isTrue();
    }

    @Test
    void aBackupWrittenBeforeAnMsdbFailureIsStillDeletedOrReported() throws Exception {
        // BACKUP succeeded, then reading msdb fails. The complete plaintext .bak must not be orphaned silently.
        InterceptingConnections conns = new InterceptingConnections(connections())
                .before("backupmediafamily", sql -> {
                    throw new SQLException("simulated msdb failure after the backup was written");
                });

        DrRehearsalReport report = new DistrictBackupRehearsalService(conns, rehearsalOptions()).rehearse(source);
        BACKUP_FILES.add(report.backupPath());

        assertThat(conns.fired("backupmediafamily")).isTrue();
        assertThat(report.status()).isEqualTo(Status.FAILED);
        assertThat(report.check("rehearsal-aborted").detail()).contains("simulated msdb failure");
        assertThat(report.backupPath()).isNotNull();
        assertThat(report.backupFileDeleted()).as(report.toJson()).isTrue();
        assertThat(report.backupFileLeftAt()).isNull();
        assertThat(fileExists(report.backupPath())).isFalse();
    }

    @Test
    void keepingTheBackupIsAnExplicitWarnedChoice() throws Exception {
        DrRehearsalReport report = new DistrictBackupRehearsalService(connections(),
                rehearsalOptions().withKeepBackupFile(true)).rehearse(source);
        BACKUP_FILES.add(report.backupPath());

        assertThat(report.status()).isEqualTo(Status.PASSED_WITH_WARNINGS);
        assertThat(report.backupFileLeftAt()).isEqualTo(report.backupPath());
        assertThat(report.check("backup-file-kept").outcome()).isEqualTo(Outcome.WARN);
        assertThat(fileExists(report.backupPath())).isTrue();
    }

    @Test
    void aBackupCanBeEncryptedWithAServerCertificate() throws Exception {
        assumeFalse(expressEdition, "SQL Server Express Edition does not support BACKUP WITH ENCRYPTION (SQL error 1844)");
        String cert = "hydrogen_dr_test_" + HexFormat.of().formatHex(java.security.SecureRandom.getSeed(4));
        boolean createdMasterKey = false;
        try (Connection c = connections().open(null); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery(
                    "SELECT COUNT(*) FROM master.sys.symmetric_keys WHERE name = '##MS_DatabaseMasterKey##'")) {
                rs.next();
                if (rs.getInt(1) == 0) {
                    s.execute("USE master; CREATE MASTER KEY ENCRYPTION BY PASSWORD = N'Dr-Test-"
                            + HexFormat.of().formatHex(java.security.SecureRandom.getSeed(16)) + "!'");
                    createdMasterKey = true;
                }
            }
            s.execute("USE master; CREATE CERTIFICATE [" + cert + "] WITH SUBJECT = N'hydrogen-dr test'");
        }
        try {
            DrRehearsalReport report = new DistrictBackupRehearsalService(connections(),
                    rehearsalOptions().withBackupEncryptionCertificate(cert)).rehearse(source);
            BACKUP_FILES.add(report.backupPath());

            assertThat(report.status()).as(report.toJson()).isEqualTo(Status.PASSED);
            assertThat(report.backup().encrypted()).isTrue();
            assertThat(report.check("backup-encrypted").detail()).contains("aes_256").contains(cert);
            assertThat(report.backupFileDeleted()).isTrue();
        } finally {
            try (Connection c = connections().open(null); Statement s = c.createStatement()) {
                s.execute("USE master; DROP CERTIFICATE [" + cert + "]");
                if (createdMasterKey) {
                    s.execute("USE master; DROP MASTER KEY");
                }
            }
        }
    }

    @Test
    void aMissingDistrictDatabaseIsAFailedReportNotAnException() {
        String missing = SharedSqlServer.uniqueIdentifier("dr_missing");

        DrRehearsalReport report = new DistrictBackupRehearsalService(connections(), rehearsalOptions())
                .rehearse(missing);

        assertThat(report.status()).isEqualTo(Status.FAILED);
        assertThat(report.check("rehearsal-aborted").detail()).contains("does not exist");
        assertThat(report.rehearsalDatabaseDropped()).as("nothing was created, so nothing was dropped").isFalse();
        assertThat(report.rehearsalDatabaseLeftInPlace()).isFalse();
        assertThat(report.backupPath()).isNull();
        assertThat(report.backupFileLeftAt()).isNull();
    }

    @Test
    void sqlInjectionSystemAndTenantShapedNamesNeverReachTheServer() {
        ConnectionFactory exploding = database -> {
            throw new AssertionError("the service must reject the name before opening any connection");
        };
        DistrictBackupRehearsalService service = new DistrictBackupRehearsalService(exploding, RehearsalOptions.defaults());

        for (String bad : List.of(
                "x]; DROP DATABASE master; --", "dr_src; SHUTDOWN", "Dr_Upper", "dr-hyphen", "dr src", "",
                "a".repeat(65), "master", "tempdb", "msdb", "model", "distribution", "dаta", "db\n", "db'--", "[dr_src]")) {
            assertThatThrownBy(() -> service.rehearse(bad)).as("source name: %s", bad)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.rehearse(source, bad)).as("rehearsal name: %s", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        // A rehearsal name must look like a rehearsal name: a real tenant database can never be the target.
        for (String tenantShaped : List.of(
                "district_b", sibling, "dr_taken_0123abcd", "rh_district_b", "rh_0123abc_x", "rh_0123ABCD_x",
                "rh_0123abcd_", "rh_0123abcd_" + "x".repeat(53), "rh_0123abcd_x\n", "xrh_0123abcd_x")) {
            assertThatThrownBy(() -> service.rehearse(source, tenantShaped)).as("rehearsal name: %s", tenantShaped)
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("rh_");
            assertThat(DistrictBackupRehearsalService.isAllowedRehearsalName(tenantShaped)).isFalse();
        }
        assertThat(DistrictBackupRehearsalService.isAllowedRehearsalName("rh_0123abcd_" + "x".repeat(52))).isTrue();
        assertThatThrownBy(() -> service.rehearse(null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(DistrictBackupRehearsalService.isAllowedDatabaseName("dr_src_0123abcd")).isTrue();
        assertThat(DistrictBackupRehearsalService.isAllowedDatabaseName("a".repeat(64))).isTrue();
        // The generated name for a 64-character source still fits the rule.
        assertThat(DistrictBackupRehearsalService.rehearsalNameFor("a".repeat(64)))
                .matches("rh_[0-9a-f]{8}_a{52}");
    }

    @Test
    void serverPathsAreAllowListed() {
        ConnectionFactory exploding = database -> {
            throw new AssertionError("no connection for a path check");
        };
        for (String ok : List.of(
                "/var/opt/mssql/data", "/var/opt/mssql/data/", "D:\\Backups\\dr", "E:/sql/backups",
                "C:\\Program Files\\Microsoft SQL Server\\MSSQL16.MSSQLSERVER\\MSSQL\\DATA\\")) {
            new DistrictBackupRehearsalService(exploding, RehearsalOptions.defaults().withBackupDirectory(ok));
        }
        for (String bad : List.of(
                "\\\\evilhost\\share", "//evilhost/share", "D:\\bak\\x.bak:stream", "D:\\bak\n", "C:\\Windows\\System32",
                "c:/windows/temp", "C:\\WINDOWS", "c:\\Windows", "D:\\windows\\x", "/tmp/../etc",
                "/var/opt/mssql/data/../../etc", "D:\\a\\.\\b", "D:\\a\\..\\b", "D:\\a\\b.", "D:\\a\\...\\b",
                ":D\\x", "1:\\x", "D:x", "relative\\dir", "D:\\bak\\…", "D:\\Program Files (x86)\\x",
                "/tmp/x'; DROP DATABASE master; --", "D:\\" + "a".repeat(240))) {
            assertThatThrownBy(() -> new DistrictBackupRehearsalService(exploding,
                    RehearsalOptions.defaults().withBackupDirectory(bad))).as("path %s", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        // UNC only with the explicit opt-in, and still with the other rules.
        new DistrictBackupRehearsalService(exploding,
                RehearsalOptions.defaults().withAllowUncPaths(true).withBackupDirectory("\\\\backup01\\dr"));
        assertThatThrownBy(() -> new DistrictBackupRehearsalService(exploding,
                RehearsalOptions.defaults().withAllowUncPaths(true).withBackupDirectory("\\\\backup01\\..\\c")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- helpers -------------------------------------------------------------------------------

    /** The bracket-quoted name after the statement keyword, e.g. RESTORE DATABASE [name] ... */
    private static String bracketName(String sql) {
        int open = sql.indexOf('[');
        return sql.substring(open + 1, sql.indexOf(']', open));
    }

    private static void createDatabaseWithMarker(String name) throws SQLException {
        EXTRA_DATABASES.add(name);
        try (Connection c = connections().open(null); Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE [" + name + "]");
        }
        try (Connection c = connect(name); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE dbo.precious (id INT NOT NULL); INSERT INTO dbo.precious VALUES (1)");
        }
    }

    private static RehearsalOptions rehearsalOptions() {
        return RehearsalOptions.defaults().withCompression(!expressEdition);
    }

    private static boolean detectExpressEdition() throws SQLException {
        try (Connection c = connections().open(null);
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT CAST(SERVERPROPERTY('EngineEdition') AS INT), "
                                + "CAST(SERVERPROPERTY('Edition') AS NVARCHAR(128))")) {
            rs.next();
            int engineEdition = rs.getInt(1);
            String edition = rs.getString(2);
            return engineEdition == 4
                    || (edition != null && edition.toLowerCase(Locale.ROOT).contains("express"));
        }
    }

    private static String serverDefaultBackupDir(Connection c) throws SQLException {
        try (Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT COALESCE(CAST(SERVERPROPERTY('InstanceDefaultBackupPath') AS NVARCHAR(400)), "
                                + "CAST(SERVERPROPERTY('InstanceDefaultDataPath') AS NVARCHAR(400)))")) {
            rs.next();
            String dir = rs.getString(1);
            if (dir == null || dir.isBlank()) {
                throw new IllegalStateException("Could not determine SQL Server default backup directory");
            }
            return dir;
        }
    }

    private static String joinServerPath(String dir, String file) {
        boolean windows = dir.indexOf('\\') >= 0 || (dir.length() > 1 && dir.charAt(1) == ':');
        char sep = windows ? '\\' : '/';
        return dir.endsWith("/") || dir.endsWith("\\") ? dir + file : dir + sep + file;
    }

    private static String copyOnlyBackup(String database) throws SQLException {
        try (Connection c = connections().open(null)) {
            String dir = serverDefaultBackupDir(c);
            String path = joinServerPath(dir, database + "_copy_" + System.nanoTime() + ".bak");
            BACKUP_FILES.add(path);
            try (PreparedStatement ps = c.prepareStatement("BACKUP DATABASE [" + database + "] TO DISK = ? WITH COPY_ONLY, INIT")) {
                ps.setString(1, path);
                ps.execute();
            }
            return path;
        }
    }

    /** Restores {@code bak} as {@code name}, files named after it with {@code suffix}; RECOVERY or NORECOVERY. */
    private static void restoreAs(String bak, String name, String suffix, boolean recovery) throws SQLException {
        try (Connection c = connections().open(null)) {
            String dataDir;
            String logDir;
            try (Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery(
                            "SELECT CAST(SERVERPROPERTY('InstanceDefaultDataPath') AS NVARCHAR(400)), "
                                    + "CAST(SERVERPROPERTY('InstanceDefaultLogPath') AS NVARCHAR(400))")) {
                rs.next();
                dataDir = rs.getString(1);
                logDir = rs.getString(2);
            }
            if (dataDir == null || logDir == null) {
                throw new IllegalStateException("Could not determine SQL Server default data/log directories");
            }
            List<String[]> logical = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("RESTORE FILELISTONLY FROM DISK = ?")) {
                ps.setString(1, bak);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        logical.add(new String[] {rs.getString("LogicalName"), rs.getString("Type")});
                    }
                }
            }
            List<String[]> targets = new ArrayList<>();
            int i = 0;
            for (String[] f : logical) {
                boolean log = f[1].equals("L");
                String dir = log ? logDir : dataDir;
                String ext = log ? ".ldf" : (i == 0 ? ".mdf" : ".ndf");
                targets.add(new String[] {f[0], joinServerPath(dir, name + suffix + "_" + (i++) + ext)});
            }
            restore(c, bak, name, targets, recovery);
        }
    }

    /** Restores {@code bak} as {@code name} onto exactly the given physical paths (logical name, path). */
    private static void restoreOnto(String bak, String name, List<String[]> physicalByType) throws SQLException {
        try (Connection c = connections().open(null)) {
            List<String[]> logical = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("RESTORE FILELISTONLY FROM DISK = ?")) {
                ps.setString(1, bak);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        logical.add(new String[] {rs.getString("LogicalName"), rs.getString("Type")});
                    }
                }
            }
            List<String[]> targets = new ArrayList<>();
            for (String[] f : logical) {
                String type = f[1].equals("L") ? "1" : "0";
                String path = physicalByType.stream().filter(p -> p[0].equals(type)).findFirst().orElseThrow()[1];
                targets.add(new String[] {f[0], path});
            }
            restore(c, bak, name, targets, true);
        }
    }

    private static void restore(Connection c, String bak, String name, List<String[]> moves, boolean recovery)
            throws SQLException {
        StringBuilder sql = new StringBuilder("RESTORE DATABASE [" + name + "] FROM DISK = ? WITH ");
        for (int i = 0; i < moves.size(); i++) {
            sql.append("MOVE ? TO ?, ");
        }
        sql.append(recovery ? "RECOVERY" : "NORECOVERY");
        try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
            int p = 1;
            ps.setString(p++, bak);
            for (String[] m : moves) {
                ps.setString(p++, m[0]);
                ps.setString(p++, m[1]);
            }
            ps.execute();
        }
    }

    /** (type, physical_name) for each file of {@code db}: type 0 = data, 1 = log. */
    private static List<String[]> filesOf(String db) throws SQLException {
        List<String[]> out = new ArrayList<>();
        try (Connection c = connections().open(null);
                PreparedStatement ps = c.prepareStatement(
                        "SELECT CAST(type AS NVARCHAR(4)), physical_name FROM sys.master_files WHERE database_id = DB_ID(?)")) {
            ps.setString(1, db);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new String[] {rs.getString(1), rs.getString(2)});
                }
            }
        }
        return out;
    }

    /** Drops {@code db} whatever its state (RESTORING databases cannot be set SINGLE_USER first). */
    private static void forceDrop(String db) throws SQLException {
        try (Connection c = connections().open(null); Statement s = c.createStatement()) {
            try {
                s.execute("ALTER DATABASE [" + db + "] SET SINGLE_USER WITH ROLLBACK IMMEDIATE");
            } catch (SQLException ignored) {
                // RESTORING or already gone
            }
            s.execute("DROP DATABASE IF EXISTS [" + db + "]");
        }
    }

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
        try (Connection c = connections().open(null)) {
            String dir = serverDefaultBackupDir(c);
            String path = joinServerPath(dir, database + "_regular_" + System.nanoTime() + ".bak");
            BACKUP_FILES.add(path);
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

    private static boolean fileExists(String path) throws SQLException {
        if (path == null) {
            return false;
        }
        try (Connection c = connections().open(null);
                PreparedStatement ps = c.prepareStatement("SELECT file_exists FROM sys.dm_os_file_exists(?)")) {
            ps.setString(1, path);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private static void deleteBackupFile(String path) throws SQLException {
        if (path == null || !fileExists(path)) {
            return;
        }
        try (Connection c = connections().open(null);
                PreparedStatement ps = c.prepareStatement("EXEC master.sys.xp_delete_files ?")) {
            ps.setString(1, path);
            boolean isResultSet = ps.execute();
            while (true) {
                if (isResultSet) {
                    try (ResultSet drained = ps.getResultSet()) {
                        while (drained.next()) {
                            // discard
                        }
                    }
                } else if (ps.getUpdateCount() == -1) {
                    break;
                }
                isResultSet = ps.getMoreResults();
            }
        }
    }
}
