package org.hydrogen.domain.integrations;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.integrations.IntegrationModels.ActivityLogEntry;
import org.hydrogen.domain.integrations.IntegrationModels.AttentionItem;
import org.hydrogen.domain.integrations.IntegrationModels.ConnectionConfigRequest;
import org.hydrogen.domain.integrations.IntegrationModels.HealthCheckOutcome;
import org.hydrogen.domain.integrations.IntegrationModels.IntegrationConnection;
import org.hydrogen.domain.integrations.IntegrationModels.ServiceCatalogEntry;
import org.hydrogen.domain.integrations.IntegrationModels.SyncRunOutcome;
import org.hydrogen.domain.integrations.IntegrationSyncService.ScheduledSweepResult;
import org.hydrogen.domain.integrations.IntegrationSyncService.SyncProvider;
import org.hydrogen.domain.integrations.providers.BuiltInIntegrationProviders;
import org.hydrogen.spi.integrations.IntegrationHealthProbe;
import org.hydrogen.spi.integrations.IntegrationHealthResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server integration tests for Wave 1 Track 1B:
 * <ul>
 *   <li>Catalog invariants: 13 built-in services, {@code clever} upgraded to built-in OneRoster + Clever
 *       ({@code requiresPluginJar = false}, {@code /integrations/rostering}), {@code revtrak} still requires
 *       signed plugin JAR;</li>
 *   <li>Real built-in {@link NamedIntegrationSyncProvider}s and {@link IntegrationHealthProbe}s for
 *       {@code clever}, {@code cepi}, {@code webhooks}, {@code county_hub}, and {@code wayne} reporting
 *       live SQL counts with zero fabricated records;</li>
 *   <li>{@link IntegrationSyncService#isCadenceDue(String, Instant, Instant)} and
 *       {@link IntegrationSyncService#runScheduledSyncSweep(javax.sql.DataSource, String)} cadence enforcement,
 *       paused/simulator skipping, timestamp updates, immutable logs, and fault isolation with attention items.</li>
 * </ul>
 */
class WiredIntegrationProvidersTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static MutableClock clock;
    private static IntegrationAccessService access;
    private static IntegrationRegistryService registry;
    private static IntegrationConnectionService connections;
    private static IntegrationSyncService sync;

    private static long districtId;
    private static long schoolA;
    private static long schoolB;
    private static long schoolYearId;
    private static long districtAdmin;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("int_providers");
        tenant = new TenantDescriptor(
                "int-prov", "Oakridge Public Schools", Set.of("int-prov.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);
        jdbc = JdbcClient.create(ds);

        clock = new MutableClock(Instant.parse("2026-10-15T12:00:00Z"));
        byte[] key = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        AuthSecrets secrets = new AuthSecrets(key);

        access = new IntegrationAccessService();
        registry = new IntegrationRegistryService(BuiltInIntegrationProviders.defaultHealthProbes(), null, null);
        connections = new IntegrationConnectionService(access, registry, secrets, clock);
        sync = new IntegrationSyncService(
                access, registry, connections, clock, DETROIT, BuiltInIntegrationProviders.defaultSyncProviders());

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'int-prov', N'Oakridge Public Schools')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Oakridge High', N'06101')", "schools");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Oakridge Middle', N'06102')", "schools");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)", "school_years");

        districtAdmin = userWithRole("dadmin@int-prov.test", "district_admin", null);
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void registryMaintains13BuiltInsUpgradesCleverAndRetainsRevtrakPluginGate() {
        List<ServiceCatalogEntry> all = registry.listAll();
        assertThat(all).hasSize(13);

        ServiceCatalogEntry clever = registry.requireByKey("clever");
        assertThat(clever.descriptor().requiresPluginJar()).isFalse();
        assertThat(clever.descriptor().expectedPluginJarName()).isNull();
        assertThat(clever.descriptor().domainConsoleHref()).isEqualTo("/integrations/rostering");
        assertThat(clever.descriptor().domainConsoleLabel()).isEqualTo("Open OneRoster + Clever");
        assertThat(clever.descriptor().spiModuleName()).isEqualTo("hydrogen-domain (OneRoster + Clever)");
        assertThat(clever.pluginJarInstalled()).isTrue();

        ServiceCatalogEntry revtrak = registry.requireByKey("revtrak");
        assertThat(revtrak.descriptor().requiresPluginJar()).isTrue();
        assertThat(revtrak.descriptor().expectedPluginJarName()).isEqualTo("hydrogen-payments-revtrak.jar");
        assertThat(revtrak.pluginJarInstalled()).isFalse();

        // All 5 built-in health probes run safely without an active TenantContext.
        for (String key : List.of("clever", "cepi", "webhooks", "county_hub", "wayne")) {
            IntegrationHealthProbe probe = registry.findProbe(key).orElseThrow();
            IntegrationHealthResult res = probe.checkHealth(districtId);
            assertThat(res.ok()).as("Probe ok for %s", key).isTrue();
            assertThat(res.postureFacts()).as("Posture facts for %s", key).isNotEmpty();
        }
        assertThat(registry.findProbe("clever").orElseThrow().checkHealth(districtId).postureFacts())
                .containsEntry("Protocol", "OneRoster 1.1 & 1.2 + Clever 5-File")
                .containsEntry("Transport", "Built-in core module")
                .containsEntry("FERPA guard", "Directory opt-out & no-contact enforced");
        assertThat(registry.findProbe("cepi").orElseThrow().checkHealth(districtId).postureFacts())
                .containsEntry("Schema", "Michigan CEPI MSDS / TSDL / REP");
        assertThat(registry.findProbe("webhooks").orElseThrow().checkHealth(districtId).postureFacts())
                .containsEntry("Signing", "HMAC-SHA256");
        assertThat(registry.findProbe("county_hub").orElseThrow().checkHealth(districtId).postureFacts())
                .containsEntry("Privacy posture", "Aggregate KPI rollups only (zero student PII)");
        assertThat(registry.findProbe("wayne").orElseThrow().checkHealth(districtId).postureFacts())
                .containsEntry("Format", "Formula-safe RFC-4180 CSV/TSV")
                .containsEntry("Transport", "Pinned SFTP");
    }

    @Test
    void builtInProvidersReturnHonestLiveCountsAndExceptions() {
        // Seed 2 active students in schoolA (1 missing UIC initially), 1 section, 2 active schedules.
        long student1 = insert("""
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, status)
                VALUES (%d, N'PROV-001', N'7100000001', N'7100000001', N'Ava', N'Harper', N'10', N'active')
                """.formatted(schoolA), "students");
        long student2 = insert("""
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, status)
                VALUES (%d, N'PROV-002', NULL, NULL, N'Liam', N'Brooks', N'10', N'active')
                """.formatted(schoolA), "students");

        jdbc.sql("""
                        INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                        VALUES (?, ?, ?, N'10', 1, N'home', 1.00, '2026-08-25', N'active')
                        """).params(student1, schoolA, schoolYearId).update();
        jdbc.sql("""
                        INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                        VALUES (?, ?, ?, N'10', 1, N'home', 1.00, '2026-08-25', N'active')
                        """).params(student2, schoolA, schoolYearId).update();

        long courseId = insert("""
                INSERT INTO dbo.courses (district_id, school_id, course_code, title)
                VALUES (%d, %d, N'ALG1', N'Algebra 1')
                """.formatted(districtId, schoolA), "courses");
        long sectionId = insert("""
                INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, active)
                VALUES (%d, %d, %d, N'01', 1)
                """.formatted(schoolYearId, schoolA, courseId), "sections");
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(student1, sectionId).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(student2, sectionId).update();

        // 1. Clever live sync (built-in, no plugin JAR required): 2 students + 1 section + 2 schedules = 5.
        connections.connectService(
                ds, "int-prov", districtAdmin, "clever",
                new ConnectionConfigRequest("https://api.clever.com", "live", Map.of("syncCadence", "every_15_min"), null, null, false),
                List.of(schoolA, schoolB));
        HealthCheckOutcome cleverHealth = sync.testConnection(ds, "int-prov", districtAdmin, "clever");
        assertThat(cleverHealth.ok()).isTrue();
        assertThat(cleverHealth.postureFacts()).containsKey("Protocol");

        SyncRunOutcome cleverRun = sync.triggerManualSync(ds, "int-prov", districtAdmin, "clever");
        assertThat(cleverRun.status()).isEqualTo("succeeded");
        assertThat(cleverRun.recordCount()).isEqualTo(5);
        assertThat(cleverRun.summary()).contains("2 students").contains("1 sections").contains("2 enrollments");

        // 2. CEPI live sync: initially flags 1 missing UIC -> "exceptions", then passes -> "succeeded" once fixed.
        connections.connectService(
                ds, "int-prov", districtAdmin, "cepi",
                new ConnectionConfigRequest("https://cepi.state.mi.us", "live", Map.of("syncCadence", "hourly"), null, null, false),
                List.of(schoolA, schoolB));
        SyncRunOutcome cepiMissingUic = sync.triggerManualSync(ds, "int-prov", districtAdmin, "cepi");
        assertThat(cepiMissingUic.status()).isEqualTo("exceptions");
        assertThat(cepiMissingUic.recordCount()).isEqualTo(2);
        assertThat(cepiMissingUic.summary()).contains("1 active student(s) missing UIC");

        jdbc.sql("UPDATE dbo.students SET uic = N'7100000002', state_student_id = N'7100000002' WHERE id = ?")
                .param(student2).update();
        SyncRunOutcome cepiClean = sync.triggerManualSync(ds, "int-prov", districtAdmin, "cepi");
        assertThat(cepiClean.status()).isEqualTo("succeeded");
        assertThat(cepiClean.recordCount()).isEqualTo(2);

        // 3. Webhooks & OAuth live sync: healthy -> "succeeded"; endpoint with consecutive_failures >= 3 -> "exceptions".
        jdbc.sql("""
                        INSERT INTO dbo.oauth_clients (client_id, name, client_type, redirect_uris_json, allowed_scopes_json, active)
                        VALUES (N'prov-app-1', N'Roster Client', N'public', N'["https://app.example/cb"]', N'["students:read"]', 1)
                        """).update();
        long whId = insert("""
                INSERT INTO dbo.webhook_endpoints (name, url, secret_ciphertext, events_json, active, consecutive_failures)
                VALUES (N'SIS Hook', N'https://hooks.example/sis', N'enc:test', N'["student.enrolled"]', 1, 0)
                """, "webhook_endpoints");
        connections.connectService(
                ds, "int-prov", districtAdmin, "webhooks",
                new ConnectionConfigRequest("https://hooks.example", "live", Map.of("syncCadence", "hourly"), null, null, false),
                List.of(schoolA, schoolB));
        SyncRunOutcome whHealthy = sync.triggerManualSync(ds, "int-prov", districtAdmin, "webhooks");
        assertThat(whHealthy.status()).isEqualTo("succeeded");
        assertThat(whHealthy.recordCount()).isEqualTo(2); // 1 webhook + 1 oauth client

        jdbc.sql("UPDATE dbo.webhook_endpoints SET consecutive_failures = 4 WHERE id = ?").param(whId).update();
        SyncRunOutcome whDegraded = sync.triggerManualSync(ds, "int-prov", districtAdmin, "webhooks");
        assertThat(whDegraded.status()).isEqualTo("exceptions");
        assertThat(whDegraded.recordCount()).isEqualTo(2);
        assertThat(whDegraded.summary()).contains(">=3 consecutive failures");
        jdbc.sql("UPDATE dbo.webhook_endpoints SET consecutive_failures = 0 WHERE id = ?").param(whId).update();

        // 4. County Hub live sync: aggregate-only (recordsProcessed == enabledSchools, zero PII in summary).
        connections.connectService(
                ds, "int-prov", districtAdmin, "county_hub",
                new ConnectionConfigRequest("https://hub.county.example", "live", Map.of("syncCadence", "nightly"), null, null, false),
                List.of(schoolA, schoolB));
        SyncRunOutcome countyRun = sync.triggerManualSync(ds, "int-prov", districtAdmin, "county_hub");
        assertThat(countyRun.status()).isEqualTo("succeeded");
        assertThat(countyRun.recordCount()).isEqualTo(2);
        assertThat(countyRun.summary())
                .doesNotContain("Harper")
                .doesNotContain("Brooks")
                .doesNotContain("PROV-001");

        // 5. Wayne RESA live sync: 2 enrollments + 2 schedules = 4.
        connections.connectService(
                ds, "int-prov", districtAdmin, "wayne",
                new ConnectionConfigRequest("https://feeds.resa.example", "live", Map.of("syncCadence", "manual_only"), null, null, false),
                List.of(schoolA, schoolB));
        SyncRunOutcome wayneRun = sync.triggerManualSync(ds, "int-prov", districtAdmin, "wayne");
        assertThat(wayneRun.status()).isEqualTo("succeeded");
        assertThat(wayneRun.recordCount()).isEqualTo(4);

        // 6. Canvas still has no built-in live provider configured.
        connections.connectService(
                ds, "int-prov", districtAdmin, "canvas",
                new ConnectionConfigRequest("https://oakridge.instructure.com", "live", Map.of("syncCadence", "hourly"), null, null, false),
                List.of(schoolA));
        SyncRunOutcome canvasRun = sync.triggerManualSync(ds, "int-prov", districtAdmin, "canvas");
        assertThat(canvasRun.status()).isEqualTo("no_provider_configured");
        assertThat(canvasRun.recordCount()).isZero();
    }

    @Test
    void isCadenceDueCoversAllSupportedIntervals() {
        Instant now = Instant.parse("2026-10-15T14:00:00Z");

        assertThat(IntegrationSyncService.isCadenceDue("manual_only", null, now)).isFalse();
        assertThat(IntegrationSyncService.isCadenceDue("manual", now.minus(Duration.ofDays(30)), now)).isFalse();

        assertThat(IntegrationSyncService.isCadenceDue("every_15_min", null, now)).isTrue();
        assertThat(IntegrationSyncService.isCadenceDue("every_15_min", now.minus(Duration.ofMinutes(14)), now)).isFalse();
        assertThat(IntegrationSyncService.isCadenceDue("every_15_min", now.minus(Duration.ofMinutes(15)), now)).isTrue();

        assertThat(IntegrationSyncService.isCadenceDue("hourly", now.minus(Duration.ofMinutes(59)), now)).isFalse();
        assertThat(IntegrationSyncService.isCadenceDue("hourly", now.minus(Duration.ofMinutes(60)), now)).isTrue();
        assertThat(IntegrationSyncService.isCadenceDue(null, now.minus(Duration.ofMinutes(60)), now)).isTrue();
        assertThat(IntegrationSyncService.isCadenceDue("unknown_cadence", now.minus(Duration.ofMinutes(59)), now)).isFalse();
        assertThat(IntegrationSyncService.isCadenceDue("unknown_cadence", now.minus(Duration.ofMinutes(60)), now)).isTrue();

        assertThat(IntegrationSyncService.isCadenceDue("nightly", now.minus(Duration.ofHours(23)), now)).isFalse();
        assertThat(IntegrationSyncService.isCadenceDue("nightly", now.minus(Duration.ofHours(24)), now)).isTrue();
        assertThat(IntegrationSyncService.isCadenceDue("daily", now.minus(Duration.ofHours(24)), now)).isTrue();
    }

    @Test
    void scheduledSyncSweepRespectsCadenceSkipsPausedAndSimulatorAndIsolatesFailures() {
        String sweepDb = SharedSqlServer.createDatabase("int_sweep");
        TenantDescriptor sweepTenant = new TenantDescriptor(
                "int-sweep", "Sweep Test Schools", Set.of("int-sweep.test"),
                SharedSqlServer.jdbcUrl(sweepDb), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(sweepTenant), 1);

        HikariDataSource sweepDs = new HikariDataSource();
        sweepDs.setJdbcUrl(SharedSqlServer.jdbcUrl(sweepDb));
        sweepDs.setUsername(SharedSqlServer.username());
        sweepDs.setPassword(SharedSqlServer.password());
        sweepDs.setMaximumPoolSize(4);

        try {
            JdbcClient sJdbc = JdbcClient.create(sweepDs);
            long dId = insertOn(sJdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'int-sweep', N'Sweep Test Schools')", "districts");
            long sId = insertOn(sJdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                    + dId + ", N'Sweep High', N'07101')", "schools");
            long adminId = userWithRoleOn(sJdbc, "admin@int-sweep.test", "district_admin", null);

            MutableClock sweepClock = new MutableClock(Instant.parse("2026-10-16T08:00:00Z"));
            AuthSecrets secrets = new AuthSecrets("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
            IntegrationAccessService sAccess = new IntegrationAccessService();
            IntegrationRegistryService sReg = new IntegrationRegistryService(
                    BuiltInIntegrationProviders.defaultHealthProbes(), null, null);
            IntegrationConnectionService sConn = new IntegrationConnectionService(sAccess, sReg, secrets, sweepClock);

            // Wire real providers + override "cepi" with a throwing provider to verify fault isolation!
            Map<String, SyncProvider> providers = new LinkedHashMap<>(BuiltInIntegrationProviders.defaultSyncProviders());
            providers.put("cepi", (dataSource, slug, conn, schools) -> {
                throw new IllegalStateException("Simulated CEPI upstream timeout");
            });
            IntegrationSyncService sSync = new IntegrationSyncService(
                    sAccess, sReg, sConn, sweepClock, DETROIT, providers);

            // clever: every_15_min, live
            sConn.connectService(sweepDs, "int-sweep", adminId, "clever",
                    new ConnectionConfigRequest("https://api.clever.com", "live", Map.of("syncCadence", "every_15_min"), null, null, false),
                    List.of(sId));
            // cepi: hourly, live (throws on sweep -> must record failed retryable log + attention item & NOT starve others!)
            sConn.connectService(sweepDs, "int-sweep", adminId, "cepi",
                    new ConnectionConfigRequest("https://cepi.state.mi.us", "live", Map.of("syncCadence", "hourly"), null, null, false),
                    List.of(sId));
            // county_hub: nightly, live
            sConn.connectService(sweepDs, "int-sweep", adminId, "county_hub",
                    new ConnectionConfigRequest("https://hub.county.example", "live", Map.of("syncCadence", "nightly"), null, null, false),
                    List.of(sId));
            // wayne: manual_only, live (always skippedNotDue)
            sConn.connectService(sweepDs, "int-sweep", adminId, "wayne",
                    new ConnectionConfigRequest("https://feeds.resa.example", "live", Map.of("syncCadence", "manual_only"), null, null, false),
                    List.of(sId));
            // webhooks: hourly, live, then PAUSED (excluded from sweep query)
            sConn.connectService(sweepDs, "int-sweep", adminId, "webhooks",
                    new ConnectionConfigRequest("https://hooks.example", "live", Map.of("syncCadence", "hourly"), null, null, false),
                    List.of(sId));
            sConn.setPaused(sweepDs, adminId, "webhooks", true);
            // revtrak: simulator mode (excluded from live sweep query)
            sConn.connectService(sweepDs, "int-sweep", adminId, "revtrak",
                    new ConnectionConfigRequest("https://payments.revtrak.example", "simulator", Map.of("syncCadence", "every_15_min"), null, null, false),
                    List.of(sId));

            // First sweep at T=08:00: clever (ok), cepi (throws -> failed), county_hub (ok); wayne skippedNotDue!
            ScheduledSweepResult first = sSync.runScheduledSyncSweep(sweepDs, "int-sweep");
            assertThat(first.attempted()).isEqualTo(3);
            assertThat(first.succeeded()).isEqualTo(2);
            assertThat(first.exceptions()).isZero();
            assertThat(first.failed()).isEqualTo(1);
            assertThat(first.skippedNotDue()).isEqualTo(1);

            // Verify clever & county_hub updated last_sync_at and wrote immutable scheduled sync log rows.
            IntegrationConnection cleverAfter = sConn.findConnection(sweepDs, adminId, "clever").orElseThrow();
            assertThat(cleverAfter.lastSyncAt()).isEqualTo(sweepClock.instant());
            List<ActivityLogEntry> cleverLogs = sSync.listActivityLogs(sweepDs, adminId, "clever", "succeeded", "sync", null, null, 10);
            assertThat(cleverLogs).hasSize(1);
            assertThat(cleverLogs.getFirst().actorUserId()).isNull();
            assertThat(cleverLogs.getFirst().operationLabel()).contains("Scheduled sync");

            // Verify cepi failure logged retryable failed row + opened scheduled_sync_failed attention item.
            List<ActivityLogEntry> cepiLogs = sSync.listActivityLogs(sweepDs, adminId, "cepi", "failed", "sync", null, null, 10);
            assertThat(cepiLogs).hasSize(1);
            assertThat(cepiLogs.getFirst().retryable()).isTrue();
            assertThat(cepiLogs.getFirst().detailSummary()).contains("Simulated CEPI upstream timeout");
            List<AttentionItem> cepiAttention = sSync.listOpenAttentionItemsForService(sweepDs, adminId, "cepi");
            assertThat(cepiAttention).hasSize(1);
            assertThat(cepiAttention.getFirst().issueKey()).isEqualTo("scheduled_sync_failed");
            assertThat(sConn.findConnection(sweepDs, adminId, "cepi").orElseThrow().status()).isEqualTo("attention");

            // Advance 10 minutes: clever not due yet, county_hub not due, wayne manual_only; cepi still has null last_sync_at so it retries!
            sweepClock.advance(Duration.ofMinutes(10));
            ScheduledSweepResult at10Min = sSync.runScheduledSyncSweep(sweepDs, "int-sweep");
            assertThat(at10Min.attempted()).isEqualTo(1); // cepi only
            assertThat(at10Min.failed()).isEqualTo(1);
            assertThat(at10Min.skippedNotDue()).isEqualTo(3); // clever + county_hub + wayne

            // Advance 6 more minutes (total 16 min): clever IS now due (every_15_min), county_hub still not due!
            sweepClock.advance(Duration.ofMinutes(6));
            ScheduledSweepResult at16Min = sSync.runScheduledSyncSweep(sweepDs, "int-sweep");
            assertThat(at16Min.attempted()).isEqualTo(2); // clever + cepi
            assertThat(at16Min.succeeded()).isEqualTo(1); // clever
            assertThat(at16Min.failed()).isEqualTo(1); // cepi
            assertThat(at16Min.skippedNotDue()).isEqualTo(2); // county_hub + wayne

            // Module kill-switch disables scheduled sweep cleanly.
            sJdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'integrations'").update();
            try {
                sweepClock.advance(Duration.ofHours(25));
                ScheduledSweepResult disabled = sSync.runScheduledSyncSweep(sweepDs, "int-sweep");
                assertThat(disabled).isEqualTo(new ScheduledSweepResult(0, 0, 0, 0, 0));
            } finally {
                sJdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'integrations'").update();
            }
        } finally {
            sweepDs.close();
            SharedSqlServer.dropDatabaseQuietly(sweepDb);
        }
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        return userWithRoleOn(jdbc, email, roleKey, schoolId);
    }

    private static long userWithRoleOn(JdbcClient client, String email, String roleKey, Long schoolId) {
        long uid = insertOn(client, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + email + "', N'active')", "users");
        client.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long insert(String sql, String table) {
        return insertOn(jdbc, sql, table);
    }

    private static long insertOn(JdbcClient client, String sql, String table) {
        client.sql(sql).update();
        return client.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration d) {
            current.updateAndGet(i -> i.plus(d));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
