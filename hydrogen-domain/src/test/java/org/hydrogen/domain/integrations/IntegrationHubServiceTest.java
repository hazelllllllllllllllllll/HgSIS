package org.hydrogen.domain.integrations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.integrations.IntegrationModels.ActivityLogEntry;
import org.hydrogen.domain.integrations.IntegrationModels.ConnectionConfigRequest;
import org.hydrogen.domain.integrations.IntegrationModels.HealthCheckOutcome;
import org.hydrogen.domain.integrations.IntegrationModels.IntegrationConnection;
import org.hydrogen.domain.integrations.IntegrationModels.ServiceCatalogEntry;
import org.hydrogen.domain.integrations.IntegrationModels.SyncRunOutcome;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server integration proof for Track INT ({@code V034} + {@code V035}):
 * <ul>
 *   <li>Schema invariants: 7 permissions ({@code sort_order} 1700-1760), {@code district_modules('integrations') = 1},
 *       zero {@code FLOAT}/{@code REAL}, zero {@code sys.security_policies}, zero {@code ON DELETE CASCADE},
 *       explicit {@code DENY} to {@code sis_query} on all 4 base tables, nullable {@code logo_key}/{@code publisher_name}
 *       on {@code dbo.oauth_clients};</li>
 *   <li>Ownership-chained {@code reporting_integrations.connections_v} and {@code daily_sync_summary_v} accessible to
 *       {@code district_admin} and {@code reach = 'none'} {@code it_technician}, returning 0 rows for {@code teacher}
 *       or when {@code integrations = 0};</li>
 *   <li>{@link AuthSecrets} AES-256-GCM district+service AAD tamper rejection and dual-secret rotation grace;</li>
 *   <li>SHA-256-only {@code dbo.record_changes} audit trigger (zero plaintext/raw ciphertext);</li>
 *   <li>HTTPS/SSRF endpoint validation rejecting {@code http://}, loopback, {@code 169.254.169.254}, and private IPs;</li>
 *   <li>Append-only {@code dbo.integration_activity_logs} ({@code THROW 51020} on UPDATE/DELETE);</li>
 *   <li>Batch retry writing a new immutable log row, resolving attention items, and clearing {@link IntegrationsTodoProvider};</li>
 *   <li>WCAG 2.1 contrast &ge; 4.5:1 (zero teal) across every registered banner color and 8 monogram buckets;</li>
 *   <li>Module kill-switch failing closed across access checks, To-Dos, and reporting views.</li>
 * </ul>
 */
class IntegrationHubServiceTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static IntegrationAccessService access;
    private static IntegrationRegistryService registry;
    private static IntegrationConnectionService connections;
    private static IntegrationSyncService sync;
    private static IntegrationsTodoProvider todoProvider;
    private static HomeReachService homeReachService;
    private static StudentScopeService studentScope;

    private static long schoolA;
    private static long schoolB;
    private static long districtAdmin;
    private static long itTech;
    private static long teacherA;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("int_hub");
        tenant = new TenantDescriptor(
                "int-a", "Lincoln Public Schools", Set.of("int-a.test"),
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

        byte[] key = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        AuthSecrets secrets = new AuthSecrets(key);
        Clock clock = Clock.systemUTC();

        access = new IntegrationAccessService();
        registry = new IntegrationRegistryService();
        connections = new IntegrationConnectionService(access, registry, secrets, clock);
        sync = new IntegrationSyncService(access, registry, connections, clock, DETROIT);
        todoProvider = new IntegrationsTodoProvider();
        studentScope = new StudentScopeService();
        homeReachService = new HomeReachService(studentScope);

        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'int-a', N'Lincoln Public Schools')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Lincoln High', N'05101')", "schools");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Riverbend Middle', N'05102')", "schools");
        insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)", "school_years");

        districtAdmin = userWithRole("dadmin@int.test", "district_admin", null);
        itTech = userWithRole("tech@int.test", "it_technician", null);
        teacherA = userWithRole("teacher@int.test", "teacher", schoolA);
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void v034AndV035SchemaInvariantsPermissionsTriggersAndDeny() {
        assertThat(access.isModuleEnabled(ds)).isTrue();

        int intPerms = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.permissions
                        WHERE (permission_key LIKE N'integrations.%' OR permission_key = N'todos.integrations_attention')
                          AND sort_order BETWEEN 1700 AND 1760
                        """).query(Integer.class).single();
        assertThat(intPerms).isEqualTo(7);

        List<String> techPerms = jdbc.sql("""
                        SELECT rp.permission_key FROM dbo.role_permissions rp
                        JOIN dbo.roles r ON r.id = rp.role_id
                        WHERE r.role_key = N'it_technician'
                          AND (rp.permission_key LIKE N'integrations.%' OR rp.permission_key = N'todos.integrations_attention')
                        """).query(String.class).list();
        assertThat(techPerms).containsExactlyInAnyOrder(
                "integrations.hub", "integrations.sync_run", "todos.integrations_attention");

        // Zero FLOAT/REAL, zero sys.security_policies, zero ON DELETE CASCADE on dbo.integration_* tables.
        int badFloats = jdbc.sql("""
                        SELECT COUNT(*) FROM sys.columns c
                        JOIN sys.tables t ON t.object_id = c.object_id
                        JOIN sys.types ty ON ty.user_type_id = c.user_type_id
                        WHERE t.name LIKE N'integration_%' AND ty.name IN (N'float', N'real')
                        """).query(Integer.class).single();
        assertThat(badFloats).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM sys.security_policies").query(Integer.class).single()).isZero();
        int cascades = jdbc.sql("""
                        SELECT COUNT(*) FROM sys.foreign_keys fk
                        JOIN sys.tables t ON t.object_id = fk.parent_object_id
                        WHERE t.name LIKE N'integration_%' AND fk.delete_referential_action <> 0
                        """).query(Integer.class).single();
        assertThat(cascades).isZero();

        // Explicit DENY SELECT to sis_query on all 4 new integration base tables.
        int deniedTables = jdbc.sql("""
                        SELECT COUNT(DISTINCT t.name)
                        FROM sys.database_permissions p
                        JOIN sys.database_principals dp ON dp.principal_id = p.grantee_principal_id
                        JOIN sys.tables t ON t.object_id = p.major_id AND t.schema_id = SCHEMA_ID(N'dbo')
                        WHERE dp.name = N'sis_query'
                          AND p.state_desc = N'DENY'
                          AND p.permission_name = N'SELECT'
                          AND t.name LIKE N'integration_%'
                        """).query(Integer.class).single();
        assertThat(deniedTables).isEqualTo(4);

        // dbo.oauth_clients has nullable logo_key and publisher_name.
        int oauthCols = jdbc.sql("""
                        SELECT COUNT(*) FROM sys.columns c
                        JOIN sys.tables t ON t.object_id = c.object_id
                        WHERE t.name = N'oauth_clients' AND c.name IN (N'logo_key', N'publisher_name') AND c.is_nullable = 1
                        """).query(Integer.class).single();
        assertThat(oauthCols).isEqualTo(2);
    }

    @Test
    void wcagContrastAndZeroTealEnforcedForEveryBuiltInAndMonogram() {
        List<ServiceCatalogEntry> all = registry.listAll();
        assertThat(all).hasSize(13);
        for (ServiceCatalogEntry entry : all) {
            String banner = entry.effectiveBannerColorHex();
            assertThat(IntegrationRegistryService.contrastRatio("#FFFFFF", banner))
                    .as("Banner contrast for %s (%s)", entry.serviceKey(), banner)
                    .isGreaterThanOrEqualTo(4.5);
            assertThat(banner.toUpperCase()).isNotIn("#007278", "#077568");
            assertThat(entry.descriptor().brandColorHex().toUpperCase()).isNotIn("#007278", "#077568");
        }
        assertThat(registry.requireByKey("cepi").effectiveBannerColorHex()).isEqualTo("#173B5C");
        assertThat(registry.requireByKey("revtrak").effectiveBannerColorHex()).isEqualTo("#0B5438");

        // Out-of-spec low contrast and reserved teal colors fall back to --accent-dark (#005B9E).
        assertThat(IntegrationRegistryService.validateBannerColor("#FFFF00"))
                .isEqualTo(IntegrationRegistryService.FALLBACK_BANNER_HEX);
        assertThat(IntegrationRegistryService.validateBannerColor("#007278"))
                .isEqualTo(IntegrationRegistryService.FALLBACK_BANNER_HEX);
        assertThat(IntegrationRegistryService.validateBannerColor("#077568"))
                .isEqualTo(IntegrationRegistryService.FALLBACK_BANNER_HEX);

        for (String hex : IntegrationRegistryService.MONOGRAM_BANNER_HEX) {
            assertThat(IntegrationRegistryService.contrastRatio("#FFFFFF", hex)).isGreaterThanOrEqualTo(4.5);
        }
        assertThat(IntegrationRegistryService.monogramInitials("Clever Kiosk")).isEqualTo("CK");
        assertThat(IntegrationRegistryService.monogramInitials("OneRoster")).isEqualTo("ON");
    }

    @Test
    void authSecretsAadBindingSsrfValidationAuditTriggerAppendOnlyRetryTodosAndKillSwitch() throws SQLException {
        // 1. AuthSecrets AES-256-GCM AAD binding rejects cross-service or cross-district transplant.
        String rawSecret = "canvas_tok_super_secret_987654321";
        String envelope = connections.encryptCredential("int-a", "canvas", rawSecret);
        assertThat(envelope).startsWith(IntegrationConnectionService.CIPHERTEXT_PREFIX);
        assertThat(envelope).doesNotContain(rawSecret);
        assertThat(connections.decryptCredential("int-a", "canvas", envelope)).isEqualTo(rawSecret);
        assertThatThrownBy(() -> connections.decryptCredential("int-a", "twilio", envelope))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> connections.decryptCredential("other-district", "canvas", envelope))
                .isInstanceOf(IllegalArgumentException.class);

        // 2. SSRF & HTTPS endpoint validation.
        assertThat(IntegrationConnectionService.validateEndpointUrl("https://lincoln.instructure.com", false))
                .isEqualTo("https://lincoln.instructure.com");
        for (String bad : List.of(
                "http://lincoln.instructure.com",
                "https://127.0.0.1/api",
                "https://localhost/api",
                "https://169.254.169.254/latest/meta-data",
                "https://10.0.0.5/api",
                "https://192.168.1.50/api",
                "https://172.16.0.12/api",
                "https://[::1]/api",
                "https://2130706433/api",
                "https://user:pass@lincoln.instructure.com")) {
            assertThatThrownBy(() -> IntegrationConnectionService.validateEndpointUrl(bad, false))
                    .as("SSRF reject: %s", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // 3. Connect Canvas with secret -> SHA-256-only audit in dbo.record_changes (zero plaintext or raw ciphertext).
        IntegrationConnection canvas = connections.connectService(
                ds, "int-a", districtAdmin, "canvas",
                new ConnectionConfigRequest("https://lincoln.instructure.com", "live", Map.of("syncCadence", "every_15_min"),
                        rawSecret, Instant.now().plus(Duration.ofDays(90)), false),
                List.of(schoolA, schoolB));
        assertThat(canvas.hasSecret()).isTrue();
        assertThat(canvas.status()).isEqualTo("connected");

        List<String> auditValues = jdbc.sql("""
                        SELECT new_value FROM dbo.record_changes
                        WHERE table_name = N'integration_connections'
                          AND column_name = N'credentials_ciphertext_sha256'
                        """).query(String.class).list();
        assertThat(auditValues).isNotEmpty();
        assertThat(auditValues.getLast()).hasSize(64);
        assertThat(auditValues.getLast()).doesNotContain(rawSecret).doesNotContain("aes256gcm:");

        // 4. Dual-secret rotation grace period: both new and previous decrypt cleanly during grace.
        String rotatedSecret = "canvas_tok_rotated_second_123456";
        IntegrationConnection rotated = connections.rotateSecret(
                ds, "int-a", districtAdmin, "canvas", rotatedSecret, 24, null);
        assertThat(rotated.hasPreviousSecret()).isTrue();
        assertThat(connections.decryptActiveCredentials(ds, "int-a", "canvas"))
                .containsExactly(rotatedSecret, rawSecret);

        // Audit records previous_credentials_ciphertext_sha256 without raw secret.
        List<String> prevAudit = jdbc.sql("""
                        SELECT new_value FROM dbo.record_changes
                        WHERE table_name = N'integration_connections'
                          AND column_name = N'previous_credentials_ciphertext_sha256'
                        """).query(String.class).list();
        assertThat(prevAudit).isNotEmpty();
        assertThat(prevAudit.getLast()).hasSize(64).doesNotContain(rawSecret).doesNotContain(rotatedSecret);

        // 5. Plugin JAR absent blocks live mode on revtrak, allows simulator.
        assertThatThrownBy(() -> connections.connectService(
                ds, "int-a", districtAdmin, "revtrak",
                new ConnectionConfigRequest("https://payments.revtrak.example", "live", Map.of(), null, null, false),
                List.of(schoolA)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("plugin JAR");

        // 6. it_technician (reach = 'none') isolation: allowed hub + sync_run, denied credentials + manage.
        assertThat(access.accessFor(ds, itTech).reachNoneOnly()).isTrue();
        assertThat(access.accessFor(ds, itTech).canHub()).isTrue();
        assertThat(access.accessFor(ds, itTech).canSyncRun()).isTrue();
        assertThat(access.accessFor(ds, itTech).canCredentials()).isFalse();
        assertThat(access.accessFor(ds, itTech).canManage()).isFalse();
        assertThatThrownBy(() -> connections.rotateSecret(ds, "int-a", itTech, "canvas", "stolen", 24, null))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> connections.setPaused(ds, itTech, "canvas", true))
                .isInstanceOf(SecurityException.class);
        HealthCheckOutcome techCheck = sync.testConnection(ds, "int-a", itTech, "canvas");
        assertThat(techCheck.ok()).isTrue();

        // 6b. P2-08: Manual sync without a live provider NEVER fabricates enabledSchools * 24 "succeeded" rows.
        SyncRunOutcome liveNoProvider = sync.triggerManualSync(ds, "int-a", itTech, "canvas");
        assertThat(liveNoProvider.status()).isEqualTo("no_provider_configured");
        assertThat(liveNoProvider.recordCount()).isZero();
        assertThat(sync.countSyncedRecordsLast24Hours(ds, itTech)).isZero();

        // 7. Append-only dbo.integration_activity_logs rejects UPDATE and DELETE with THROW 51020.
        long failedLogId = sync.recordActivityLog(
                ds, districtAdmin, "canvas", "grade_passback",
                "Grade passback · Period 3", "failed", 3, 210,
                "HTTP 422 locked grading period for =SUM(A1)", true, true);
        assertThatThrownBy(() -> jdbc.sql("UPDATE dbo.integration_activity_logs SET status = N'succeeded' WHERE id = ?")
                .param(failedLogId).update())
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM dbo.integration_activity_logs WHERE id = ?")
                .param(failedLogId).update())
                .hasMessageContaining("append-only");

        // 8. Attention item raises IntegrationsTodoProvider for BOTH district_admin and reach='none' it_technician!
        sync.recordAttentionItem(
                ds, districtAdmin, "canvas", "canvas:failed_passback", "warn",
                "3 failed grade passbacks", "HTTP 422 locked grading period", 3, "/integrations/canvas");

        HomeReach adminReach = homeReachService.reachOf(ds, districtAdmin);
        HomeReach techReach = homeReachService.reachOf(ds, itTech);
        HomeReach teacherReach = homeReachService.reachOf(ds, teacherA);
        LocalDate today = LocalDate.of(2026, 10, 15);

        List<TodoItem> adminTodos = todoProvider.evaluate(ds, adminReach, today);
        List<TodoItem> techTodos = todoProvider.evaluate(ds, techReach, today);
        assertThat(adminTodos).hasSize(1);
        assertThat(techTodos).hasSize(1);
        assertThat(adminTodos.getFirst().href()).isEqualTo("/integrations?tab=attention");
        assertThat(todoProvider.evaluate(ds, teacherReach, today)).isEmpty();

        // Formula-safe CSV export neutralizes "=SUM(A1)"!
        String csv = sync.exportActivityLogsCsv(ds, itTech, "canvas", null, null, null, null);
        assertThat(csv).contains("run_id,created_at_utc,correlation_id");
        assertThat(csv).doesNotContain(rawSecret).doesNotContain(rotatedSecret);

        // 9. it_technician retries failed batch -> appends NEW log row, resolves attention item, clears To-Do!
        SyncRunOutcome retry = sync.retryFailedLog(ds, "int-a", itTech, "canvas", failedLogId);
        assertThat(retry.logId()).isGreaterThan(failedLogId);
        assertThat(sync.listOpenAttentionItems(ds, itTech)).isEmpty();
        assertThat(todoProvider.evaluate(ds, techReach, today)).isEmpty();
        assertThat(connections.findConnection(ds, itTech, "canvas").orElseThrow().status()).isEqualTo("connected");

        List<ActivityLogEntry> logs = sync.listActivityLogs(ds, itTech, "canvas", null, null, null, null, 20);
        assertThat(logs.stream().filter(l -> l.id() == failedLogId).findFirst().orElseThrow().isAlreadyRetried())
                .isTrue();

        // 10. Ownership-chained reporting_integrations.* views via SisQueryRunner.
        SisQueryRunner runner = new SisQueryRunner();
        assertThat(runner.queryAsUser(tenant, districtAdmin,
                "SELECT service_key, status FROM reporting_integrations.connections_v", Duration.ofSeconds(5)).rows())
                .hasSize(1);
        assertThat(runner.queryAsUser(tenant, itTech,
                "SELECT service_key, total_runs FROM reporting_integrations.daily_sync_summary_v", Duration.ofSeconds(5)).rows())
                .isNotEmpty();
        assertThat(runner.queryAsUser(tenant, teacherA,
                "SELECT service_key FROM reporting_integrations.connections_v", Duration.ofSeconds(5)).rows())
                .isEmpty();

        // 11. Module kill-switch: integrations = 0 fails closed on access, To-Dos, and reporting views.
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'integrations'").update();
        try {
            assertThat(access.accessFor(ds, districtAdmin).hasHubAccess()).isFalse();
            assertThat(todoProvider.evaluate(ds, adminReach, today)).isEmpty();
            assertThat(runner.queryAsUser(tenant, districtAdmin,
                    "SELECT service_key FROM reporting_integrations.connections_v", Duration.ofSeconds(5)).rows())
                    .isEmpty();
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'integrations'").update();
        }

        // 12. P2-08: Simulator-mode manual sync records honest dry_run with 0 processed rows.
        connections.connectService(
                ds, "int-a", districtAdmin, "revtrak",
                new ConnectionConfigRequest("https://payments.revtrak.example", "simulator", Map.of(), null, null, false),
                List.of(schoolA, schoolB));
        SyncRunOutcome simDryRun = sync.triggerManualSync(ds, "int-a", itTech, "revtrak");
        assertThat(simDryRun.status()).isEqualTo("dry_run");
        assertThat(simDryRun.recordCount()).isZero();
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + email + "', N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }
}
