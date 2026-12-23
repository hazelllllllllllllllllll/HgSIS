package org.hydrogen.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.hydrogen.cli.BackupVerifyCommand.RehearsalSummary;
import org.hydrogen.cli.DbaConnectionFactory.TargetConnectionOpener;
import org.hydrogen.cli.DbMigrateStatusCommand.LocalMigrationScript;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Comprehensive unit and live SQL Server suite for all six online DBA &amp; operations CLI commands:
 * {@code db-check}, {@code db-migrate-status}, {@code backup-verify}, {@code kek-rotate-plan},
 * {@code tenant-health}, and {@code index-fragmentation-report}.
 */
class OnlineDbaCliCommandsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant FIXED_NOW = Instant.parse("2026-12-23T15:30:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
    private static final String VALID_URL =
            "jdbc:sqlserver://sql.internal:1433;databaseName=district_oak;encrypt=true;trustServerCertificate=false";
    private static final Map<String, String> VALID_ENV = Map.of(
            DbaConnectionFactory.ENV_SQL_URL, VALID_URL,
            DbaConnectionFactory.ENV_SQL_USER, "dba_audit",
            DbaConnectionFactory.ENV_SQL_PASSWORD, "SuperSecretEnvOnly!99");

    @TempDir
    Path tempDir;

    // ---------------------------------------------------------------- Security & Credential Guardrails

    @Test
    void rawCredentialFlagsAreRefusedWithExitCodeTwoAndGuidance() {
        List<String[]> forbiddenInvocations = List.of(
                new String[] {"db-check", "--url", VALID_URL, "--user", "dba", "--password", "secret123"},
                new String[] {"db-check", "--url", VALID_URL, "--user", "dba", "--password=secret123"},
                new String[] {"db-migrate-status", "--url", VALID_URL, "--pass", "secret123"},
                new String[] {"backup-verify", "--url", VALID_URL, "--secret", "secret123"},
                new String[] {"tenant-health", "--url", VALID_URL, "--pwd=secret123"},
                new String[] {"index-fragmentation-report", "--url", VALID_URL, "-p", "secret123"},
                new String[] {"kek-rotate-plan", "--target-kek-version", "kek-v2", "-p=secret123"});

        for (String[] args : forbiddenInvocations) {
            RunCapture capture = capture(
                    (out, err) -> HydrogenCliRunner.run(args, out, err, VALID_ENV::get));
            assertThat(capture.exitCode()).as(String.join(" ", args)).isEqualTo(2);
            assertThat(capture.err())
                    .contains("--password-env")
                    .contains("HYDROGEN_SQL_PASSWORD")
                    .contains("integratedSecurity=true")
                    .doesNotContain("secret123");
            assertThat(capture.out()).doesNotContain("secret123");
        }
    }

    @Test
    void encryptFalseOrMissingEncryptIsRefusedWithExitCodeTwo() {
        List<String> insecureUrls = List.of(
                "jdbc:sqlserver://sql.internal:1433;databaseName=district_oak;encrypt=false",
                "jdbc:sqlserver://sql.internal:1433;databaseName=district_oak;encrypt=optional",
                "jdbc:sqlserver://sql.internal:1433;databaseName=district_oak;encrypt=0",
                "jdbc:sqlserver://sql.internal:1433;databaseName=district_oak");

        for (String badUrl : insecureUrls) {
            RunCapture capture = capture((out, err) -> new DbCheckCommand().run(
                    new String[] {"db-check", "--url", badUrl, "--user", "dba", "--password-env", "HYDROGEN_SQL_PASSWORD"},
                    out, err, VALID_ENV::get));
            assertThat(capture.exitCode()).as(badUrl).isEqualTo(2);
            assertThat(capture.err()).contains("encrypt=true");
        }
    }

    @Test
    void integratedAuthUrlPassesValidationWithoutSqlPassword() {
        String integratedUrl =
                "jdbc:sqlserver://sql.internal:1433;databaseName=district_oak;encrypt=true;integratedSecurity=true";
        DbaCliArgs parsed = DbaCliArgs.parse(
                new String[] {"db-check", "--url", integratedUrl},
                1, Set.of("json"), Set.of("url", "user", "password-env"), Set.of());
        DbaConnectionFactory.ConnectionConfig cfg = DbaConnectionFactory.resolvePrimary(parsed, k -> null);

        assertThat(cfg.integratedSecurity()).isTrue();
        assertThat(cfg.jdbcUrl()).isEqualTo(integratedUrl);
        assertThat(cfg.toString()).contains("password=****");
    }

    // ---------------------------------------------------------------- 1. db-check

    @Test
    void dbCheckReturnsExitZeroWhenAllPostureChecksPassInJsonAndText() {
        StubJdbc stub = healthyDbCheckStub();
        DbCheckCommand cmd = new DbCheckCommand(stub::open);

        RunCapture jsonRun = capture((out, err) -> cmd.run(
                new String[] {"db-check", "--json"}, out, err, VALID_ENV::get));
        assertThat(jsonRun.exitCode()).isZero();
        assertThat(jsonRun.err()).isEmpty();
        JsonNode root = JSON.readTree(jsonRun.out());
        assertThat(root.get("command").asString()).isEqualTo("db-check");
        assertThat(root.get("status").asString()).isEqualTo("HEALTHY");
        assertThat(root.get("database").asString()).isEqualTo("district_oak");
        assertThat(root.get("failedCount").asInt()).isZero();
        assertThat(root.get("passedCount").asInt()).isEqualTo(7);

        RunCapture textRun = capture((out, err) -> cmd.run(
                new String[] {"db-check"}, out, err, VALID_ENV::get));
        assertThat(textRun.exitCode()).isZero();
        assertThat(textRun.out())
                .contains("DB Check [HEALTHY]")
                .contains("[PASS] rcsi_enabled")
                .contains("[PASS] sis_query_isolation")
                .contains("[PASS] immutable_audit_triggers");
    }

    @Test
    void dbCheckReturnsExitOneOnDriftAndExitTwoOnConnectionError() {
        StubJdbc driftStub = healthyDbCheckStub();
        driftStub.onQuery("sys.databases", rows(List.of("1", "2", "3"), List.of(List.of(false, 0, "OFF"))));
        driftStub.onQuery("sys.security_policies", rows(List.of("cnt"), List.of(List.of(2L))));
        driftStub.onQuery("sys.triggers", rows(
                List.of("name", "is_disabled"),
                List.of(List.of("trg_record_changes_immutable", true))));

        RunCapture driftRun = capture((out, err) -> new DbCheckCommand(driftStub::open).run(
                new String[] {"db-check", "--json"}, out, err, VALID_ENV::get));
        assertThat(driftRun.exitCode()).isEqualTo(1);
        JsonNode root = JSON.readTree(driftRun.out());
        assertThat(root.get("status").asString()).isEqualTo("UNHEALTHY");
        assertThat(root.get("failedCount").asInt()).isGreaterThanOrEqualTo(4);

        TargetConnectionOpener failingOpener = (cfg, db) -> {
            throw new SQLException("TCP Provider: connection refused");
        };
        RunCapture connFail = capture((out, err) -> new DbCheckCommand(failingOpener).run(
                new String[] {"db-check"}, out, err, VALID_ENV::get));
        assertThat(connFail.exitCode()).isEqualTo(2);
        assertThat(connFail.err()).contains("Connection error");
    }

    // ---------------------------------------------------------------- 2. db-migrate-status

    @Test
    void dbMigrateStatusReportsUpToDatePendingFailedAndChecksumMismatch() {
        List<LocalMigrationScript> districtScripts = List.of(
                new LocalMigrationScript("001", "enable rcsi", "V001__enable_rcsi.sql", 11111),
                new LocalMigrationScript("002", "core tables", "V002__core_tables.sql", 22222));
        List<LocalMigrationScript> opsScripts = List.of(
                new LocalMigrationScript("001", "create ops", "V001__create_ops.sql", 33333));
        DbMigrateStatusCommand.ScriptCatalog catalog = target -> switch (target) {
            case "district" -> districtScripts;
            case "ops" -> opsScripts;
            default -> List.of();
        };

        // Case A: Up to date (district + ops) -> exit 0
        StubJdbc upToDate = new StubJdbc();
        upToDate.onQuery("SELECT DB_NAME()", scalar("district_oak"));
        upToDate.onQuery("OBJECT_ID(N'dbo.flyway_schema_history'", scalar(100));
        upToDate.onQuery("OBJECT_ID(N'dbo.flyway_ops_schema_history'", scalar(101));
        upToDate.onQuery("FROM dbo.[flyway_schema_history]", rows(
                List.of("installed_rank", "version", "description", "type", "script", "checksum", "installed_on", "success"),
                List.of(
                        List.of(1, "001", "enable rcsi", "SQL", "V001__enable_rcsi.sql", 11111, Timestamp.from(FIXED_NOW), true),
                        List.of(2, "002", "core tables", "SQL", "V002__core_tables.sql", 22222, Timestamp.from(FIXED_NOW), true))));
        upToDate.onQuery("FROM dbo.[flyway_ops_schema_history]", rows(
                List.of("installed_rank", "version", "description", "type", "script", "checksum", "installed_on", "success"),
                List.of(
                        List.of(1, "001", "create ops", "SQL", "V001__create_ops.sql", 33333, Timestamp.from(FIXED_NOW), true))));

        RunCapture clean = capture((out, err) -> new DbMigrateStatusCommand((c, d) -> upToDate.open(), catalog).run(
                new String[] {"db-migrate-status", "--include-ops", "--json"}, out, err, VALID_ENV::get));
        assertThat(clean.exitCode()).isZero();
        JsonNode cleanJson = JSON.readTree(clean.out());
        assertThat(cleanJson.get("upToDate").asBoolean()).isTrue();
        assertThat(cleanJson.get("targets").size()).isEqualTo(2);
        assertThat(cleanJson.get("targets").get(0).get("currentVersion").asString()).isEqualTo("002");

        // Case B: Pending + failed + checksum mismatch -> exit 1
        StubJdbc drifted = new StubJdbc();
        drifted.onQuery("SELECT DB_NAME()", scalar("district_oak"));
        drifted.onQuery("OBJECT_ID(N'dbo.flyway_schema_history'", scalar(100));
        drifted.onQuery("FROM dbo.[flyway_schema_history]", rows(
                List.of("installed_rank", "version", "description", "type", "script", "checksum", "installed_on", "success"),
                List.of(
                        List.of(1, "001", "enable rcsi", "SQL", "V001__enable_rcsi.sql", 99999, Timestamp.from(FIXED_NOW), true),
                        List.of(2, "002", "core tables", "SQL", "V002__core_tables.sql", 22222, Timestamp.from(FIXED_NOW), false))));

        RunCapture driftRun = capture((out, err) -> new DbMigrateStatusCommand((c, d) -> drifted.open(), catalog).run(
                new String[] {"db-migrate-status", "--json"}, out, err, VALID_ENV::get));
        assertThat(driftRun.exitCode()).isEqualTo(1);
        JsonNode driftJson = JSON.readTree(driftRun.out());
        JsonNode target0 = driftJson.get("targets").get(0);
        assertThat(target0.get("pendingMigrations").size()).isEqualTo(1);
        assertThat(target0.get("failedMigrations").size()).isEqualTo(1);
        assertThat(target0.get("checksumMismatches").size()).isEqualTo(1);
    }

    // ---------------------------------------------------------------- 3. backup-verify

    @Test
    void backupVerifyAuditsPolicyManifestSha256AndRehearsalDelegate() throws Exception {
        Path bakFile = tempDir.resolve("oak_20261223.bak");
        Files.writeString(bakFile, "encrypted-backup-payload-bytes", StandardCharsets.UTF_8);
        String actualSha = sha256Hex("encrypted-backup-payload-bytes");

        Path manifestJson = tempDir.resolve("backup.manifest.json");
        Files.writeString(manifestJson,
                "{\"file\":\"" + bakFile.getFileName() + "\",\"sha256\":\"" + actualSha + "\"}",
                StandardCharsets.UTF_8);

        StubJdbc compliantDb = compliantBackupStub(actualSha);
        BackupVerifyCommand.RehearsalRunner passingRehearsal = (cfg, db, dir, cert) -> new RehearsalSummary(
                db, "rh_a1b2c3d4_" + db, "PASSED", true, 4200L, true, true, List.of());

        BackupVerifyCommand cmd = new BackupVerifyCommand((c, d) -> compliantDb.open(), passingRehearsal, FIXED_CLOCK);
        RunCapture okRun = capture((out, err) -> cmd.run(
                new String[] {"backup-verify", "--manifest", manifestJson.toString(), "--rehearse", "--json"},
                out, err, VALID_ENV::get));
        assertThat(okRun.exitCode()).isZero();
        JsonNode okJson = JSON.readTree(okRun.out());
        assertThat(okJson.get("status").asString()).isEqualTo("COMPLIANT");
        assertThat(okJson.get("rehearsal").get("passed").asBoolean()).isTrue();
        assertThat(okJson.get("manifestEntries").get(0).get("matched").asBoolean()).isTrue();

        // Tamper manifest digest -> exit 1
        Path badManifest = tempDir.resolve("bad.sha256");
        Files.writeString(badManifest, "0".repeat(64) + "  " + bakFile.getFileName() + "\n", StandardCharsets.UTF_8);
        RunCapture mismatchRun = capture((out, err) -> new BackupVerifyCommand().run(
                new String[] {"backup-verify", "--manifest", badManifest.toString(), "--json"},
                out, err, k -> null));
        assertThat(mismatchRun.exitCode()).isEqualTo(1);
        assertThat(JSON.readTree(mismatchRun.out()).get("status").asString()).isEqualTo("NON_COMPLIANT");

        // Missing manifest file -> exit 2
        RunCapture missingManifest = capture((out, err) -> new BackupVerifyCommand().run(
                new String[] {"backup-verify", "--manifest", tempDir.resolve("does-not-exist.json").toString()},
                out, err, k -> null));
        assertThat(missingManifest.exitCode()).isEqualTo(2);
    }

    // ---------------------------------------------------------------- 4. kek-rotate-plan

    @Test
    void kekRotatePlanValidatesAnchorCountsWrappedDeksAndEmitsRunbookDryRun() throws Exception {
        String validAnchor = "HYD-ANCHOR-2:0123456789abcdef:"
                + Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        Path anchorFile = tempDir.resolve("escrow.anchor");
        Files.writeString(anchorFile, validAnchor, StandardCharsets.UTF_8);

        StubJdbc dbStub = new StubJdbc();
        dbStub.onQuery("SELECT DB_NAME()", scalar("district_oak"));
        dbStub.onQuery("FROM sys.tables", rows(
                List.of("name"),
                List.of(List.of("sped_case_notes"), List.of("health_clinical_notes"))));
        dbStub.onQuery("FROM dbo.[sped_case_notes]", rows(
                List.of("kek_version", "cnt"),
                List.of(List.of("kek-v1", 12L), List.of("kek-v2", 5L))));
        dbStub.onQuery("FROM dbo.[health_clinical_notes]", rows(
                List.of("kek_version", "cnt"),
                List.of(List.of("kek-v2", 8L))));

        KekRotatePlanCommand cmd = new KekRotatePlanCommand((c, d) -> dbStub.open());
        RunCapture planRun = capture((out, err) -> cmd.run(
                new String[] {
                        "kek-rotate-plan",
                        "--target-kek-version", "kek-v3",
                        "--anchor-file", anchorFile.toString(),
                        "--nodes", "3",
                        "--json"
                },
                out, err, VALID_ENV::get));
        assertThat(planRun.exitCode()).isZero();
        JsonNode root = JSON.readTree(planRun.out());
        assertThat(root.get("status").asString()).isEqualTo("PLAN_READY");
        assertThat(root.get("dryRun").asBoolean()).isTrue();
        assertThat(root.get("currentKekVersion").asString()).isEqualTo("kek-v2");
        assertThat(root.get("targetKekVersion").asString()).isEqualTo("kek-v3");
        assertThat(root.get("totalWrappedRecords").asLong()).isEqualTo(25L);
        assertThat(root.get("recordsNeedingRewrap").asLong()).isEqualTo(25L);
        assertThat(root.get("anchor").get("valid").asBoolean()).isTrue();
        assertThat(root.get("anchor").get("escrowId").asString()).isEqualTo("0123456789abcdef");
        assertThat(root.get("runbook").size()).isEqualTo(6);
        assertThat(dbStub.executedWriteSql()).isEmpty();

        // Malformed anchor -> exit 1
        RunCapture badAnchor = capture((out, err) -> new KekRotatePlanCommand().run(
                new String[] {"kek-rotate-plan", "--target-kek-version", "kek-v2", "--anchor", "HYD-ANCHOR-1:bad:data"},
                out, err, k -> null));
        assertThat(badAnchor.exitCode()).isEqualTo(1);

        // Non-monotonic target version -> exit 1
        RunCapture staleTarget = capture((out, err) -> new KekRotatePlanCommand().run(
                new String[] {"kek-rotate-plan", "--current-kek-version", "kek-v3", "--target-kek-version", "kek-v2"},
                out, err, k -> null));
        assertThat(staleTarget.exitCode()).isEqualTo(1);

        // Invalid syntax -> exit 2
        RunCapture badSyntax = capture((out, err) -> new KekRotatePlanCommand().run(
                new String[] {"kek-rotate-plan", "--target-kek-version", "v2"},
                out, err, k -> null));
        assertThat(badSyntax.exitCode()).isEqualTo(2);
    }

    // ---------------------------------------------------------------- 5. tenant-health

    @Test
    void tenantHealthChecksSingleAndMultiModeWithZeroPii() {
        StubJdbc controlStub = new StubJdbc();
        controlStub.onQuery("FROM dbo.districts", rows(
                List.of("slug", "display_name", "jdbc_url", "username", "password"),
                List.of(
                        List.of("oak-ridge", "Oak Ridge Public Schools", VALID_URL, "dba_oak", "oak-secret-pw"),
                        List.of("maple-valley", "Maple Valley Schools",
                                "jdbc:sqlserver://sql.internal:1433;databaseName=maple;encrypt=false",
                                "dba_maple", "maple-secret-pw"))));

        StubJdbc oakStub = healthyTenantStub("district_oak");

        TargetConnectionOpener multiOpener = (cfg, overrideDb) -> {
            if (cfg.jdbcUrl().contains("hydrogen_control")) {
                return controlStub.open();
            }
            return oakStub.open();
        };

        // Single mode healthy -> exit 0
        TenantHealthCommand singleCmd = new TenantHealthCommand((c, d) -> oakStub.open(), FIXED_CLOCK);
        RunCapture singleRun = capture((out, err) -> singleCmd.run(
                new String[] {"tenant-health", "--mode", "single", "--min-flyway-version", "80", "--json"},
                out, err, VALID_ENV::get));
        assertThat(singleRun.exitCode()).isZero();
        JsonNode singleJson = JSON.readTree(singleRun.out());
        assertThat(singleJson.get("status").asString()).isEqualTo("HEALTHY");
        assertThat(singleJson.get("districts").get(0).get("activeUserCount").asLong()).isEqualTo(42L);
        assertThat(singleJson.get("districts").get(0).get("rpoStatus").asString()).isEqualTo("OK");

        // Multi mode with one healthy + one insecure encrypt=false district -> exit 1, zero password leak
        Map<String, String> multiEnv = Map.of(
                DbaConnectionFactory.ENV_CONTROL_SQL_URL,
                "jdbc:sqlserver://sql.internal:1433;databaseName=hydrogen_control;encrypt=true",
                DbaConnectionFactory.ENV_CONTROL_SQL_USER, "ctrl_ro",
                DbaConnectionFactory.ENV_CONTROL_SQL_PASSWORD, "ctrl-secret-pw");
        TenantHealthCommand multiCmd = new TenantHealthCommand(multiOpener, FIXED_CLOCK);
        RunCapture multiRun = capture((out, err) -> multiCmd.run(
                new String[] {"tenant-health", "--mode", "multi", "--json"},
                out, err, multiEnv::get));
        assertThat(multiRun.exitCode()).isEqualTo(1);
        assertThat(multiRun.out())
                .doesNotContain("oak-secret-pw")
                .doesNotContain("maple-secret-pw")
                .doesNotContain("ctrl-secret-pw");
        JsonNode multiJson = JSON.readTree(multiRun.out());
        assertThat(multiJson.get("totalDistricts").asInt()).isEqualTo(2);
        assertThat(multiJson.get("healthyDistricts").asInt()).isEqualTo(1);
        assertThat(multiJson.get("unhealthyDistricts").asInt()).isEqualTo(1);
    }

    // ---------------------------------------------------------------- 6. index-fragmentation-report

    @Test
    void indexFragmentationReportEmitsReorganizeAndOnlineRebuildWithoutExecutingDdl() {
        StubJdbc cleanStub = new StubJdbc();
        cleanStub.onQuery("SELECT DB_NAME()", scalar("district_oak"));
        cleanStub.onQuery("dm_db_index_physical_stats", rows(
                List.of("schema_name", "table_name", "index_name", "index_type", "avg_fragmentation_in_percent", "page_count"),
                List.of()));

        RunCapture cleanRun = capture((out, err) -> new IndexFragmentationReportCommand(cleanStub::open).run(
                new String[] {"index-fragmentation-report", "--json"}, out, err, VALID_ENV::get));
        assertThat(cleanRun.exitCode()).isZero();
        assertThat(JSON.readTree(cleanRun.out()).get("ddlExecuted").asBoolean()).isFalse();

        StubJdbc fragStub = new StubJdbc();
        fragStub.onQuery("SELECT DB_NAME()", scalar("district_oak"));
        fragStub.onQuery("dm_db_index_physical_stats", rows(
                List.of("schema_name", "table_name", "index_name", "index_type", "avg_fragmentation_in_percent", "page_count"),
                List.of(
                        List.of("dbo", "attendance_records", "ix_attendance_student", "NONCLUSTERED", 68.45, 4200L),
                        List.of("dbo", "gradebook_scores", "ix_gradebook_section", "NONCLUSTERED", 37.20, 1500L))));

        RunCapture fragRun = capture((out, err) -> new IndexFragmentationReportCommand(fragStub::open).run(
                new String[] {"index-fragmentation-report", "--min-frag=30", "--min-pages=1000", "--json"},
                out, err, VALID_ENV::get));
        assertThat(fragRun.exitCode()).isEqualTo(1);
        JsonNode root = JSON.readTree(fragRun.out());
        assertThat(root.get("ddlExecuted").asBoolean()).isFalse();
        assertThat(root.get("advisories").get(0).get("recommendation").asString()).isEqualTo("REBUILD");
        assertThat(root.get("advisories").get(0).get("advisorySql").asString())
                .isEqualTo("ALTER INDEX [ix_attendance_student] ON [dbo].[attendance_records] REBUILD WITH (ONLINE = ON);");
        assertThat(root.get("advisories").get(1).get("recommendation").asString()).isEqualTo("REORGANIZE");
        assertThat(root.get("advisories").get(1).get("advisorySql").asString())
                .isEqualTo("ALTER INDEX [ix_gradebook_section] ON [dbo].[gradebook_scores] REORGANIZE;");
        assertThat(fragStub.executedWriteSql()).isEmpty();
    }

    // ---------------------------------------------------------------- Live SQL Server Integration Test

    @Test
    void liveSqlServerExecutesAllOnlineDbaCommandsWhenConfigured() throws Exception {
        assumeTrue(isLiveSqlServerConfigured(),
                "Live SQL Server not configured (HYDROGEN_TEST_SQLSERVER_URL unset)");

        String dbName = SharedSqlServer.createDatabase("dba_cli");
        try {
            String jdbcUrl = SharedSqlServer.jdbcUrl(dbName);
            DataSource ds = SharedSqlServer.dataSource(dbName);
            TenantDescriptor tenant = new TenantDescriptor(
                    "dba-cli-live",
                    "DBA CLI Live District",
                    Set.of("dba-cli.local"),
                    jdbcUrl,
                    null,
                    SharedSqlServer.username(),
                    SharedSqlServer.password(),
                    null,
                    null,
                    TenantDescriptor.STATUS_ACTIVE);

            HydrogenMigrator migrator = new HydrogenMigrator();
            migrator.migrateDistrict(tenant, ds);
            migrator.migrateOps(ds);

            Map<String, String> liveEnv = Map.of(
                    DbaConnectionFactory.ENV_SQL_URL, jdbcUrl,
                    DbaConnectionFactory.ENV_SQL_USER, SharedSqlServer.username(),
                    DbaConnectionFactory.ENV_SQL_PASSWORD, SharedSqlServer.password());

            // 1. db-check -> exit 0
            RunCapture dbCheck = capture((out, err) -> HydrogenCliRunner.run(
                    new String[] {"db-check", "--json"}, out, err, liveEnv::get));
            assertThat(dbCheck.exitCode()).as(dbCheck.out() + dbCheck.err()).isZero();
            assertThat(JSON.readTree(dbCheck.out()).get("status").asString()).isEqualTo("HEALTHY");

            // 2. db-migrate-status (--include-ops) -> exit 0
            RunCapture migrateStatus = capture((out, err) -> HydrogenCliRunner.run(
                    new String[] {"db-migrate-status", "--include-ops", "--json"}, out, err, liveEnv::get));
            assertThat(migrateStatus.exitCode()).as(migrateStatus.out() + migrateStatus.err()).isZero();
            assertThat(JSON.readTree(migrateStatus.out()).get("upToDate").asBoolean()).isTrue();

            // 3. backup-verify before recording backup -> exit 1; after compliant policy & runs -> exit 0
            RunCapture backupBefore = capture((out, err) -> HydrogenCliRunner.run(
                    new String[] {"backup-verify", "--json"}, out, err, liveEnv::get));
            assertThat(backupBefore.exitCode()).isEqualTo(1);

            String sampleSha = "a".repeat(64);
            try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                st.execute("""
                        UPDATE dbo.district_backup_policies
                        SET enabled = 1,
                            encryption_certificate = N'HydrogenBackupCert',
                            require_encryption = 1,
                            offsite_target_uri = N's3://district-backups/live',
                            offsite_immutable_lock = 1,
                            last_backup_at = SYSUTCDATETIME(),
                            last_backup_status = N'succeeded',
                            last_rehearsal_at = SYSUTCDATETIME(),
                            last_rehearsal_status = N'passed'
                        WHERE id = 1
                        """);
                st.execute("INSERT INTO dbo.district_backup_runs "
                        + "(run_kind, trigger_source, status, database_name, sha256_hex, duration_ms, "
                        + "encrypted, offsite_manifest_sha256, offsite_synced_at, rpo_compliant, finished_at) "
                        + "VALUES (N'full_backup', N'scheduled', N'succeeded', DB_NAME(), N'" + sampleSha
                        + "', 1200, 1, N'" + sampleSha + "', SYSUTCDATETIME(), 1, SYSUTCDATETIME())");
                st.execute("INSERT INTO dbo.district_backup_runs "
                        + "(run_kind, trigger_source, status, database_name, sha256_hex, duration_ms, "
                        + "encrypted, rpo_compliant, rto_compliant, finished_at) "
                        + "VALUES (N'dr_rehearsal', N'manual', N'succeeded', DB_NAME(), N'" + sampleSha
                        + "', 2500, 1, 1, 1, SYSUTCDATETIME())");
            }

            RunCapture backupAfter = capture((out, err) -> HydrogenCliRunner.run(
                    new String[] {"backup-verify", "--json"}, out, err, liveEnv::get));
            assertThat(backupAfter.exitCode()).as(backupAfter.out() + backupAfter.err()).isZero();

            // 4. kek-rotate-plan -> exit 0
            RunCapture kekPlan = capture((out, err) -> HydrogenCliRunner.run(
                    new String[] {"kek-rotate-plan", "--target-kek-version", "kek-v2", "--json"},
                    out, err, liveEnv::get));
            assertThat(kekPlan.exitCode()).as(kekPlan.out() + kekPlan.err()).isZero();

            // 5. tenant-health -> exit 0
            RunCapture tenantHealth = capture((out, err) -> HydrogenCliRunner.run(
                    new String[] {"tenant-health", "--mode", "single", "--json"}, out, err, liveEnv::get));
            assertThat(tenantHealth.exitCode()).as(tenantHealth.out() + tenantHealth.err()).isZero();
            assertThat(JSON.readTree(tenantHealth.out()).get("status").asString()).isEqualTo("HEALTHY");

            // 6. index-fragmentation-report -> exit 0 (fresh DB, zero DDL executed)
            RunCapture idxReport = capture((out, err) -> HydrogenCliRunner.run(
                    new String[] {"index-fragmentation-report", "--json"}, out, err, liveEnv::get));
            assertThat(idxReport.exitCode()).as(idxReport.out() + idxReport.err()).isZero();
            assertThat(JSON.readTree(idxReport.out()).get("ddlExecuted").asBoolean()).isFalse();
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    private static boolean isLiveSqlServerConfigured() {
        String envUrl = System.getenv(SharedSqlServer.EXTERNAL_URL_ENV);
        String propUrl = System.getProperty("hydrogen.test.sqlserver.url");
        return (envUrl != null && !envUrl.isBlank()) || (propUrl != null && !propUrl.isBlank());
    }

    // ---------------------------------------------------------------- Stub Helpers

    private static StubJdbc healthyDbCheckStub() {
        StubJdbc stub = new StubJdbc();
        stub.onQuery("SERVERPROPERTY", rows(
                List.of("1", "2", "3"),
                List.of(List.of("district_oak", "16.0.4150.1", "Developer Edition (64-bit)"))));
        stub.onQuery("dm_exec_connections", scalar("TRUE"));
        stub.onQuery("sys.databases", rows(List.of("1", "2", "3"), List.of(List.of(true, 1, "ON"))));
        stub.onQuery("sys.security_policies", scalar(0L));
        stub.onQuery("sys.database_principals", scalar(1L));
        stub.onQueryThrow("FROM dbo.students", new SQLException("The SELECT permission was denied", "42000", 229));
        stub.onQuery("FROM reporting.students_v", scalar(0L));
        stub.onQuery("sys.triggers", rows(
                List.of("name", "is_disabled"),
                List.of(
                        List.of("trg_record_changes_immutable", false),
                        List.of("trg_access_log_entries_immutable", false),
                        List.of("trg_district_backup_runs_immutable", false))));
        return stub;
    }

    private static StubJdbc compliantBackupStub(String sha256) {
        StubJdbc stub = new StubJdbc();
        stub.onQuery("SELECT DB_NAME()", scalar("district_oak"));
        stub.onQuery("OBJECT_ID(N'dbo.district_backup_policies'", scalar(10));
        stub.onQuery("OBJECT_ID(N'dbo.district_backup_runs'", scalar(11));
        stub.onQuery("FROM dbo.district_backup_policies", rows(
                List.of("enabled", "retention_days", "rehearsal_cadence_days",
                        "last_backup_at", "last_backup_status", "last_rehearsal_at", "last_rehearsal_status",
                        "encryption_certificate", "require_encryption", "offsite_target_uri",
                        "offsite_immutable_lock", "rpo_target_minutes", "rto_target_minutes"),
                List.of(List.of(true, 30, 30,
                        Timestamp.from(FIXED_NOW.minusSeconds(1800)), "succeeded",
                        Timestamp.from(FIXED_NOW.minusSeconds(86400)), "passed",
                        "HydrogenBackupCert", true, "s3://district-backups/oak",
                        true, 1440, 240))));
        stub.onQuery("IN (N'full_backup'", rows(
                List.of("id", "run_kind", "status", "sha256_hex", "duration_ms", "finished_at",
                        "encrypted", "offsite_manifest_sha256", "offsite_synced_at", "rpo_compliant", "rto_compliant"),
                List.of(List.of(50L, "full_backup", "succeeded", sha256, 3200L,
                        Timestamp.from(FIXED_NOW.minusSeconds(1800)), true,
                        sha256, Timestamp.from(FIXED_NOW.minusSeconds(1700)), true, true))));
        stub.onQuery("run_kind = N'dr_rehearsal'", rows(
                List.of("id", "run_kind", "status", "sha256_hex", "duration_ms", "finished_at",
                        "encrypted", "offsite_manifest_sha256", "offsite_synced_at", "rpo_compliant", "rto_compliant"),
                List.of(Arrays.asList(51L, "dr_rehearsal", "succeeded", sha256, 4500L,
                        Timestamp.from(FIXED_NOW.minusSeconds(86400)), true,
                        null, null, true, true))));
        return stub;
    }

    private static StubJdbc healthyTenantStub(String dbName) {
        StubJdbc stub = new StubJdbc();
        stub.onQuery("SELECT DB_NAME()", scalar(dbName));
        stub.onQuery("sys.databases", scalar(true));
        stub.onQuery("OBJECT_ID(N'dbo.flyway_schema_history'", scalar(1));
        stub.onQuery("OBJECT_ID(N'dbo.district_backup_policies'", scalar(2));
        stub.onQuery("OBJECT_ID(N'dbo.users'", scalar(3));
        stub.onQuery("OBJECT_ID(N'dbo.schools'", scalar(4));
        stub.onQuery("OBJECT_ID(N'dbo.students'", scalar(5));
        stub.onQuery("SELECT TOP (1) version FROM dbo.flyway_schema_history", scalar("093"));
        stub.onQuery("WHERE success = 0", scalar(0L));
        stub.onQuery("FROM dbo.district_backup_policies", rows(
                List.of("enabled", "last_backup_at", "last_backup_status",
                        "last_rehearsal_at", "last_rehearsal_status",
                        "rpo_target_minutes", "rehearsal_cadence_days"),
                List.of(List.of(true,
                        Timestamp.from(FIXED_NOW.minusSeconds(600)), "succeeded",
                        Timestamp.from(FIXED_NOW.minusSeconds(86400)), "passed",
                        1440, 30))));
        stub.onQuery("FROM sys.tables WHERE is_ms_shipped = 0", scalar(115L));
        stub.onQuery("FROM dbo.users WHERE status", scalar(42L));
        stub.onQuery("FROM dbo.schools", scalar(6L));
        stub.onQuery("FROM dbo.students", scalar(1850L));
        return stub;
    }

    private static String sha256Hex(String text) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    private record RunCapture(int exitCode, String out, String err) {}

    @FunctionalInterface
    private interface CliInvocation {
        int execute(PrintStream out, PrintStream err);
    }

    private static RunCapture capture(CliInvocation invocation) {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        int exit = invocation.execute(
                new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8));
        return new RunCapture(
                exit,
                outBytes.toString(StandardCharsets.UTF_8),
                errBytes.toString(StandardCharsets.UTF_8));
    }

    private static StubResultSet scalar(Object value) {
        return rows(List.of("col1"), List.of(List.of(value)));
    }

    private static StubResultSet rows(List<String> columns, List<List<Object>> data) {
        return new StubResultSet(columns, data);
    }

    private record StubResultSet(List<String> columns, List<List<Object>> rows) {}

    /** Minimal dynamic-proxy JDBC stub for deterministic, dependency-free unit tests. */
    private static final class StubJdbc {

        private final Map<String, StubResultSet> queryResults = new LinkedHashMap<>();
        private final Map<String, SQLException> queryErrors = new LinkedHashMap<>();
        private final List<String> executedWriteSql = new ArrayList<>();

        void onQuery(String sqlSubstring, StubResultSet result) {
            queryResults.put(sqlSubstring, result);
        }

        void onQueryThrow(String sqlSubstring, SQLException error) {
            queryErrors.put(sqlSubstring, error);
        }

        List<String> executedWriteSql() {
            return List.copyOf(executedWriteSql);
        }

        Connection open() {
            AtomicBoolean closed = new AtomicBoolean(false);
            return (Connection) Proxy.newProxyInstance(
                    StubJdbc.class.getClassLoader(),
                    new Class<?>[] {Connection.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "createStatement" -> createStatementProxy(null);
                        case "prepareStatement" -> createStatementProxy((String) args[0]);
                        case "close" -> {
                            closed.set(true);
                            yield null;
                        }
                        case "isClosed" -> closed.get();
                        case "isValid" -> !closed.get();
                        case "setAutoCommit" -> null;
                        case "getAutoCommit" -> true;
                        default -> null;
                    });
        }

        private Object createStatementProxy(String preparedSql) {
            Class<?> iface = preparedSql != null ? PreparedStatement.class : Statement.class;
            return Proxy.newProxyInstance(
                    StubJdbc.class.getClassLoader(),
                    new Class<?>[] {iface},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("executeQuery".equals(name)) {
                            String sql = preparedSql != null ? preparedSql : (String) args[0];
                            return dispatchQuery(sql);
                        }
                        if ("execute".equals(name)) {
                            String sql = preparedSql != null ? preparedSql : (String) args[0];
                            recordIfWrite(sql);
                            return false;
                        }
                        if ("executeUpdate".equals(name)) {
                            String sql = preparedSql != null ? preparedSql : (String) args[0];
                            recordIfWrite(sql);
                            return 0;
                        }
                        if ("close".equals(name) || name.startsWith("set")) {
                            return null;
                        }
                        if ("isClosed".equals(name)) {
                            return false;
                        }
                        return null;
                    });
        }

        private void recordIfWrite(String sql) {
            if (sql == null) {
                return;
            }
            String upper = sql.strip().toUpperCase(Locale.ROOT);
            if (upper.startsWith("ALTER ") || upper.startsWith("UPDATE ")
                    || upper.startsWith("DELETE ") || upper.startsWith("INSERT ")
                    || upper.startsWith("DROP ") || upper.startsWith("CREATE ")) {
                executedWriteSql.add(sql);
            }
        }

        private ResultSet dispatchQuery(String sql) throws SQLException {
            for (Map.Entry<String, SQLException> entry : queryErrors.entrySet()) {
                if (sql.contains(entry.getKey())) {
                    throw entry.getValue();
                }
            }
            for (Map.Entry<String, StubResultSet> entry : queryResults.entrySet()) {
                if (sql.contains(entry.getKey())) {
                    return resultSetProxy(entry.getValue());
                }
            }
            return resultSetProxy(new StubResultSet(List.of(), List.of()));
        }

        private static ResultSet resultSetProxy(StubResultSet data) {
            int[] cursor = new int[] {-1};
            return (ResultSet) Proxy.newProxyInstance(
                    StubJdbc.class.getClassLoader(),
                    new Class<?>[] {ResultSet.class},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("next".equals(name)) {
                            cursor[0]++;
                            return cursor[0] < data.rows().size();
                        }
                        if ("close".equals(name)) {
                            return null;
                        }
                        if ("isClosed".equals(name)) {
                            return false;
                        }
                        if (args != null && args.length == 1 && name.startsWith("get")) {
                            Object val = resolveValue(data, cursor[0], args[0]);
                            return coerce(name, val);
                        }
                        return null;
                    });
        }

        private static Object resolveValue(StubResultSet data, int rowIndex, Object columnKey) {
            List<Object> row = data.rows().get(rowIndex);
            if (columnKey instanceof Integer colIdx) {
                return row.get(colIdx - 1);
            }
            String colName = columnKey.toString();
            for (int i = 0; i < data.columns().size(); i++) {
                if (data.columns().get(i).equalsIgnoreCase(colName)) {
                    return row.get(i);
                }
            }
            throw new IllegalArgumentException("Unknown stub column: " + colName + " in " + data.columns());
        }

        private static Object coerce(String getter, Object val) {
            return switch (getter) {
                case "getString" -> val == null ? null : val.toString();
                case "getBoolean" -> val instanceof Boolean b ? b : (val instanceof Number n && n.intValue() != 0);
                case "getInt" -> val == null ? 0 : ((Number) val).intValue();
                case "getLong" -> val == null ? 0L : ((Number) val).longValue();
                case "getDouble" -> val == null ? 0.0d : ((Number) val).doubleValue();
                case "getTimestamp" -> val instanceof Timestamp ts ? ts : null;
                case "getObject" -> val;
                default -> val;
            };
        }
    }
}
