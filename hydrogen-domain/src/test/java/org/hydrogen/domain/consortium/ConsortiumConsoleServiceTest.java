package org.hydrogen.domain.consortium;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumAccessDeniedException;
import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumBlueprintView;
import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumConsoleSnapshot;
import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumSettingsView;
import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumValidationException;
import org.hydrogen.domain.consortium.ConsortiumModels.CreateBlueprintCommand;
import org.hydrogen.domain.consortium.ConsortiumModels.CreateProgramLinkCommand;
import org.hydrogen.domain.consortium.ConsortiumModels.DistrictLifecycleStatus;
import org.hydrogen.domain.consortium.ConsortiumModels.EntityKind;
import org.hydrogen.domain.consortium.ConsortiumModels.HealthStatus;
import org.hydrogen.domain.consortium.ConsortiumModels.HostedDistrictView;
import org.hydrogen.domain.consortium.ConsortiumModels.ProgramKind;
import org.hydrogen.domain.consortium.ConsortiumModels.ProvisioningRunView;
import org.hydrogen.domain.consortium.ConsortiumModels.RegionalProgramLinkView;
import org.hydrogen.domain.consortium.ConsortiumModels.RegisterDistrictCommand;
import org.hydrogen.domain.consortium.ConsortiumModels.UpdateConsortiumSettingsCommand;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server integration tests for {@link ConsortiumConsoleService} ({@code V050}).
 */
class ConsortiumConsoleServiceTest {

    private final ConsortiumConsoleService service = new ConsortiumConsoleService();

    @Test
    void accessControlEnforcesConsortiumManageOrDistrictSettings() throws Exception {
        String dbName = SharedSqlServer.createDatabase("con_svc_access");
        try {
            DataSource ds = migrateFreshDistrict(dbName, "con-acc", "Washtenaw Regional Consortium");
            JdbcClient db = JdbcClient.create(ds);

            long adminId = createUser(db, "admin@consortium.test", "Jordan Admin", "active");
            long teacherId = createUser(db, "teacher@consortium.test", "Riley Teacher", "active");
            long inactiveAdminId = createUser(db, "inactive@consortium.test", "Morgan Inactive", "inactive");
            long consortiumLeadId = createUser(db, "lead@consortium.test", "Casey Lead", "active");

            assignRole(db, adminId, "district_admin", null);
            assignRole(db, teacherId, "teacher", null);
            assignRole(db, inactiveAdminId, "district_admin", null);

            // Custom role holding ONLY consortium.manage
            db.sql("""
                    INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by)
                    VALUES (N'consortium_lead', N'Consortium Lead', 0, N'none', N'district_only', N'district_admins')
                    """).update();
            long customRoleId = db.sql("SELECT id FROM dbo.roles WHERE role_key = N'consortium_lead'")
                    .query(Long.class).single();
            db.sql("INSERT INTO dbo.role_permissions (role_id, permission_key) VALUES (?, N'consortium.manage')")
                    .param(customRoleId).update();
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(consortiumLeadId, customRoleId).update();

            assertThat(service.hasAccess(ds, adminId)).isTrue();
            assertThat(service.hasAccess(ds, consortiumLeadId)).isTrue();
            assertThat(service.hasAccess(ds, teacherId)).isFalse();
            assertThat(service.hasAccess(ds, inactiveAdminId)).isFalse();
            assertThat(service.hasAccess(ds, 0L)).isFalse();

            assertThatThrownBy(() -> service.requireAccess(ds, teacherId))
                    .isInstanceOf(ConsortiumAccessDeniedException.class);
            assertThatThrownBy(() -> service.loadConsole(ds, teacherId, null, null))
                    .isInstanceOf(ConsortiumAccessDeniedException.class);
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    @Test
    void updatesSettingsCreatesBlueprintsAndRegistersDistrictsWithAutoDefaults() throws Exception {
        String dbName = SharedSqlServer.createDatabase("con_svc_reg");
        try {
            DataSource ds = migrateFreshDistrict(dbName, "con-reg", "Huron Regional Consortium");
            JdbcClient db = JdbcClient.create(ds);

            long adminId = createUser(db, "admin@huron-isd.test", "Avery Admin", "active");
            assignRole(db, adminId, "district_admin", null);

            // Update consortium settings + verify audit trail
            ConsortiumSettingsView updated = service.updateSettings(ds, adminId, new UpdateConsortiumSettingsCommand(
                    "Huron Valley ISD Consortium",
                    "81000",
                    "https://hub.huron.local",
                    "sis.huron.local",
                    "sql01.huron.local:1433",
                    "hsis_lea_",
                    "oidc_google",
                    "https://accounts.google.com",
                    true));
            assertThat(updated.consortiumName()).isEqualTo("Huron Valley ISD Consortium");
            assertThat(updated.isdCode()).isEqualTo("81000");
            assertThat(updated.baseDomain()).isEqualTo("sis.huron.local");
            assertThat(updated.dbNamePrefix()).isEqualTo("hsis_lea_");
            assertThat(updated.defaultSsoProvider()).isEqualTo("oidc_google");

            Long auditRows = db.sql("""
                    SELECT COUNT(*) FROM dbo.record_changes
                    WHERE table_name = N'consortium_settings'
                      AND operation = 'UPDATE'
                      AND actor_user_id = ?
                      AND column_name = N'consortium_name'
                    """).param(adminId).query(Long.class).single();
            assertThat(auditRows).isGreaterThanOrEqualTo(1L);

            // Invalid settings rejected
            assertThatThrownBy(() -> service.updateSettings(ds, adminId, new UpdateConsortiumSettingsCommand(
                    " ", "81000", null, "sis.huron.local", "127.0.0.1:1433", "hsis_", "oidc_entra", null, true)))
                    .isInstanceOf(ConsortiumValidationException.class);
            assertThatThrownBy(() -> service.updateSettings(ds, adminId, new UpdateConsortiumSettingsCommand(
                    "Valid", "81000", "ftp://bad.url", "sis.huron.local", "127.0.0.1:1433", "hsis_", "oidc_entra", null, true)))
                    .isInstanceOf(ConsortiumValidationException.class);

            // Create blueprint
            ConsortiumBlueprintView bp = service.createBlueprint(ds, adminId, new CreateBlueprintCommand(
                    "k12-standard",
                    "K-12 Comprehensive District",
                    "Standard regional K-12 template",
                    EntityKind.LEA,
                    "{\"buildingSingular\":\"School\"}",
                    "{\"special_ed\":true,\"county_hub\":true}",
                    "[{\"profileName\":\"Default Student CSV\",\"importKind\":\"csv_students\",\"columnMap\":{\"sis_id\":\"StudentId\"}}]",
                    "oidc_entra",
                    true));
            assertThat(bp.id()).isPositive();
            assertThat(bp.blueprintKey()).isEqualTo("k12-standard");
            assertThat(bp.assignedDistrictCount()).isZero();

            // Duplicate key and bad JSON rejected
            assertThatThrownBy(() -> service.createBlueprint(ds, adminId, new CreateBlueprintCommand(
                    "k12-standard", "Dup", null, EntityKind.LEA, "{}", "{}", "[]", "oidc_entra", true)))
                    .isInstanceOf(ConsortiumValidationException.class);
            assertThatThrownBy(() -> service.createBlueprint(ds, adminId, new CreateBlueprintCommand(
                    "bad key!", "Bad", null, EntityKind.LEA, "{}", "{}", "[]", "oidc_entra", true)))
                    .isInstanceOf(ConsortiumValidationException.class);
            assertThatThrownBy(() -> service.createBlueprint(ds, adminId, new CreateBlueprintCommand(
                    "bad-json", "Bad JSON", null, EntityKind.LEA, "[1,2]", "{}", "[]", "oidc_entra", true)))
                    .isInstanceOf(ConsortiumValidationException.class);
            assertThatThrownBy(() -> service.createBlueprint(ds, adminId, new CreateBlueprintCommand(
                    "bad-maps", "Bad Maps", null, EntityKind.LEA, "{}", "{}", "{\"not\":\"array\"}", "oidc_entra", true)))
                    .isInstanceOf(ConsortiumValidationException.class);

            // Register district with auto-filled hostname, databaseName, and jdbcUrl
            HostedDistrictView registered = service.registerDistrict(ds, adminId, new RegisterDistrictCommand(
                    "maple-grove",
                    "Maple Grove Community Schools",
                    "81040",
                    EntityKind.LEA,
                    null,
                    null,
                    null,
                    bp.id(),
                    "lead@maplegrove.mi.test",
                    "Taylor Brooks",
                    true,
                    true,
                    true));
            assertThat(registered.slug()).isEqualTo("maple-grove");
            assertThat(registered.hostname()).isEqualTo("maple-grove.sis.huron.local");
            assertThat(registered.databaseName()).isEqualTo("hsis_lea_maple_grove");
            assertThat(registered.jdbcUrl()).contains("sql01.huron.local:1433").contains("databaseName=hsis_lea_maple_grove");
            assertThat(registered.status()).isEqualTo(DistrictLifecycleStatus.PLANNED);
            assertThat(registered.lastHealthStatus()).isEqualTo(HealthStatus.NOT_PROVISIONED);
            assertThat(registered.blueprintName()).isEqualTo("K-12 Comprehensive District");

            // Invalid slugs, email, and duplicates rejected
            assertThatThrownBy(() -> service.registerDistrict(ds, adminId, new RegisterDistrictCommand(
                    "-bad-start", "Bad", null, EntityKind.LEA, null, null, null, null, null, null, false, false, false)))
                    .isInstanceOf(ConsortiumValidationException.class);
            assertThatThrownBy(() -> service.registerDistrict(ds, adminId, new RegisterDistrictCommand(
                    "bad_underscore", "Bad", null, EntityKind.LEA, null, null, null, null, null, null, false, false, false)))
                    .isInstanceOf(ConsortiumValidationException.class);
            assertThatThrownBy(() -> service.registerDistrict(ds, adminId, new RegisterDistrictCommand(
                    "maple-grove", "Dup Slug", null, EntityKind.LEA, "other.sis.huron.local", "hsis_other", null, null, null, null, false, false, false)))
                    .isInstanceOf(ConsortiumValidationException.class);
            assertThatThrownBy(() -> service.registerDistrict(ds, adminId, new RegisterDistrictCommand(
                    "pine-ridge", "Bad Email", null, EntityKind.LEA, null, null, null, null, "not-an-email", null, false, false, false)))
                    .isInstanceOf(ConsortiumValidationException.class);

            // Snapshot reflects fleet summary, assigned blueprint count, and filters
            ConsortiumConsoleSnapshot all = service.loadConsole(ds, adminId, null, null);
            assertThat(all.summary().totalDistricts()).isEqualTo(1);
            assertThat(all.summary().plannedDistricts()).isEqualTo(1);
            assertThat(all.blueprints()).hasSize(1);
            assertThat(all.blueprints().getFirst().assignedDistrictCount()).isEqualTo(1);

            ConsortiumConsoleSnapshot filteredHit = service.loadConsole(ds, adminId, "planned", "81040");
            assertThat(filteredHit.districts()).hasSize(1);
            ConsortiumConsoleSnapshot filteredMiss = service.loadConsole(ds, adminId, "live", null);
            assertThat(filteredMiss.districts()).isEmpty();
            assertThat(filteredMiss.summary().totalDistricts()).isEqualTo(1);
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    @Test
    void dryRunAndLiveProvisioningMigratesTargetDbAndHandlesUnreachableTargetGracefully() throws Exception {
        String consortiumDb = SharedSqlServer.createDatabase("con_svc_prov");
        String targetDb = SharedSqlServer.createDatabase("con_svc_target");
        try {
            DataSource ds = migrateFreshDistrict(consortiumDb, "con-hub", "Wayne Regional Consortium");
            JdbcClient db = JdbcClient.create(ds);

            long adminId = createUser(db, "admin@wayne-isd.test", "Sam Consortium", "active");
            assignRole(db, adminId, "district_admin", null);

            ConsortiumBlueprintView bp = service.createBlueprint(ds, adminId, new CreateBlueprintCommand(
                    "lea-blueprint",
                    "Standard K-12 Blueprint",
                    "Default terminology, modules, and mapping bundle",
                    EntityKind.LEA,
                    "{\"buildingSingular\":\"Campus\",\"markingPeriodSingular\":\"Quarter\"}",
                    "{\"ai_assistant\":true,\"county_hub\":true}",
                    "[{\"profileName\":\"Consortium Student CSV\",\"importKind\":\"csv_students\",\"columnMap\":{\"sis_id\":\"StudentNo\",\"first_name\":\"FirstName\"}}]",
                    "oidc_entra",
                    true));

            HostedDistrictView targetDistrict = service.registerDistrict(ds, adminId, new RegisterDistrictCommand(
                    "cedar-springs",
                    "Cedar Springs Public Schools",
                    "82111",
                    EntityKind.LEA,
                    "cedar-springs.sis.consortium.local",
                    targetDb,
                    SharedSqlServer.jdbcUrl(targetDb),
                    bp.id(),
                    "super.admin@cedarsprings.mi.test",
                    "Dana Principal",
                    true,
                    true,
                    true));

            // 1. DBA Staging / Dry-Run Mode
            ProvisioningRunView dryRun = service.provisionDistrict(ds, adminId, targetDistrict.id(), false);
            assertThat(dryRun.runKind()).isEqualTo("provision_db");
            assertThat(dryRun.status()).isEqualTo("dry_run");
            assertThat(dryRun.summaryText()).contains(targetDb);

            ConsortiumConsoleSnapshot afterDryRun = service.loadConsole(ds, adminId, null, "cedar-springs");
            assertThat(afterDryRun.districts().getFirst().status()).isEqualTo(DistrictLifecycleStatus.ONBOARDING);

            // 2. Live Provisioning / Migration Mode against the fresh target DB
            ProvisioningRunView liveRun = service.provisionDistrict(ds, adminId, targetDistrict.id(), true);
            assertThat(liveRun.runKind()).isEqualTo("provision_db");
            assertThat(liveRun.status()).isEqualTo("succeeded");
            assertThat(liveRun.schemaVersionAfter()).isNotBlank().startsWith("V");

            HostedDistrictView afterLive = service.loadConsole(ds, adminId, null, "cedar-springs")
                    .districts().getFirst();
            assertThat(afterLive.status()).isEqualTo(DistrictLifecycleStatus.ONBOARDING);
            assertThat(afterLive.lastHealthStatus()).isEqualTo(HealthStatus.HEALTHY);
            assertThat(afterLive.provisionedAt()).isNotNull();
            assertThat(afterLive.schemaVersion()).isNotBlank().startsWith("V");
            assertThat(afterLive.staffCountSnapshot()).isGreaterThanOrEqualTo(1);

            // Verify target DB contents were migrated and seeded cleanly
            DataSource targetDs = new DriverManagerDataSource(
                    SharedSqlServer.jdbcUrl(targetDb), SharedSqlServer.username(), SharedSqlServer.password());
            JdbcClient targetJdbc = JdbcClient.create(targetDs);

            String seededName = targetJdbc.sql("SELECT TOP (1) name FROM dbo.districts").query(String.class).single();
            assertThat(seededName).isEqualTo("Cedar Springs Public Schools");

            String seededTerms = targetJdbc.sql("SELECT TOP (1) terminology_json FROM dbo.districts").query(String.class).single();
            assertThat(seededTerms).contains("Campus");

            Boolean aiEnabled = targetJdbc.sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'ai_assistant'")
                    .query(Boolean.class).single();
            assertThat(aiEnabled).isTrue();

            Long adminRoleAssignments = targetJdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.user_role_assignments AS ura
                    JOIN dbo.users AS u ON u.id = ura.user_id
                    JOIN dbo.roles AS r ON r.id = ura.role_id
                    WHERE u.email = N'super.admin@cedarsprings.mi.test'
                      AND r.role_key = N'district_admin'
                      AND ura.active = 1
                    """).query(Long.class).single();
            assertThat(adminRoleAssignments).isEqualTo(1L);

            Long mappingProfileCount = targetJdbc.sql("""
                    SELECT COUNT(*) FROM dbo.onboarding_mapping_profiles
                    WHERE profile_name = N'Consortium Student CSV' AND import_kind = N'csv_students'
                    """).query(Long.class).single();
            assertThat(mappingProfileCount).isEqualTo(1L);

            // 3. Unreachable target DB fails gracefully without throwing 500
            HostedDistrictView missingDbDistrict = service.registerDistrict(ds, adminId, new RegisterDistrictCommand(
                    "remote-planned",
                    "Remote Planned District",
                    "82222",
                    EntityKind.LEA,
                    "remote-planned.sis.consortium.local",
                    "hydrogen_nonexistent_db_999999",
                    SharedSqlServer.jdbcUrl("hydrogen_nonexistent_db_999999"),
                    null,
                    null,
                    null,
                    false,
                    false,
                    false));

            ProvisioningRunView failedRun = service.provisionDistrict(ds, adminId, missingDbDistrict.id(), true);
            assertThat(failedRun.runKind()).isEqualTo("provision_db");
            assertThat(failedRun.status()).isEqualTo("failed");
            assertThat(failedRun.summaryText()).contains("download the DBA Provisioning SQL script");

            HostedDistrictView afterFailed = service.loadConsole(ds, adminId, null, "remote-planned")
                    .districts().getFirst();
            assertThat(afterFailed.lastHealthStatus()).isEqualTo(HealthStatus.NOT_PROVISIONED);
        } finally {
            SharedSqlServer.dropDatabaseQuietly(targetDb);
            SharedSqlServer.dropDatabaseQuietly(consortiumDb);
        }
    }

    @Test
    void pushesBlueprintRefreshesHealthManagesLifecycleProgramLinksAndExportsScripts() throws Exception {
        String dbName = SharedSqlServer.createDatabase("con_svc_ops");
        try {
            DataSource ds = migrateFreshDistrict(dbName, "con-ops", "Oakwood Consortium");
            JdbcClient db = JdbcClient.create(ds);

            long adminId = createUser(db, "admin@oakwood.test", "Jordan Admin", "active");
            assignRole(db, adminId, "district_admin", null);

            // Seed one school & active student in current DB so live health probe captures real counts
            long localDistrictId = db.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC").query(Long.class).single();
            db.sql("INSERT INTO dbo.schools (district_id, name, state_school_code, active) VALUES (?, N'Oakwood High', N'82501', 1)")
                    .param(localDistrictId).update();
            long schoolId = db.sql("SELECT TOP (1) id FROM dbo.schools ORDER BY id DESC").query(Long.class).single();
            db.sql("""
                    INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                    VALUES (?, N'OAK-1001', N'Maya', N'Lin', N'11', N'active')
                    """).param(schoolId).update();

            // Register current DB as hosted district 1, and an offline CTE host as district 2
            HostedDistrictView d1 = service.registerDistrict(ds, adminId, new RegisterDistrictCommand(
                    "oakwood-lea",
                    "Oakwood Public Schools",
                    "82500",
                    EntityKind.LEA,
                    "oakwood-lea.sis.consortium.local",
                    dbName,
                    SharedSqlServer.jdbcUrl(dbName),
                    null,
                    "admin@oakwood.test",
                    "Jordan Admin",
                    true,
                    true,
                    true));
            HostedDistrictView d2 = service.registerDistrict(ds, adminId, new RegisterDistrictCommand(
                    "oakwood-cte",
                    "Oakwood Career Tech Center",
                    "82000",
                    EntityKind.CTE_CONSORTIUM,
                    "oakwood-cte.sis.consortium.local",
                    "hydrogen_missing_cte_999999",
                    SharedSqlServer.jdbcUrl("hydrogen_missing_cte_999999"),
                    null,
                    null,
                    null,
                    true,
                    false,
                    false));

            // Health refresh on reachable current DB
            ProvisioningRunView healthOk = service.refreshDistrictHealth(ds, adminId, d1.id());
            assertThat(healthOk.runKind()).isEqualTo("health_check");
            assertThat(healthOk.status()).isEqualTo("succeeded");

            HostedDistrictView d1Healthy = service.loadConsole(ds, adminId, null, "oakwood-lea")
                    .districts().getFirst();
            assertThat(d1Healthy.lastHealthStatus()).isEqualTo(HealthStatus.HEALTHY);
            assertThat(d1Healthy.schemaVersion()).isNotBlank().startsWith("V");
            assertThat(d1Healthy.studentCountSnapshot()).isEqualTo(1);
            assertThat(d1Healthy.staffCountSnapshot()).isGreaterThanOrEqualTo(1);

            // Health refresh on unreachable planned DB marks NOT_PROVISIONED
            ProvisioningRunView healthFail = service.refreshDistrictHealth(ds, adminId, d2.id());
            assertThat(healthFail.runKind()).isEqualTo("health_check");
            assertThat(healthFail.status()).isEqualTo("failed");
            HostedDistrictView d2NotProv = service.loadConsole(ds, adminId, null, "oakwood-cte")
                    .districts().getFirst();
            assertThat(d2NotProv.lastHealthStatus()).isEqualTo(HealthStatus.NOT_PROVISIONED);

            // Push blueprint to current DB and verify mapping profile & terminology applied
            ConsortiumBlueprintView bp = service.createBlueprint(ds, adminId, new CreateBlueprintCommand(
                    "oakwood-k12",
                    "Oakwood Standard K-12",
                    "Standard terminology and CSV profile",
                    EntityKind.LEA,
                    "{\"buildingSingular\":\"Building\",\"homeroomLabel\":\"Advisory\"}",
                    "{\"outreach\":true}",
                    "[{\"profileName\":\"Oakwood Roster CSV\",\"importKind\":\"csv_students\",\"columnMap\":{\"sis_id\":\"LocalId\"}}]",
                    "oidc_entra",
                    true));
            ProvisioningRunView pushRun = service.pushBlueprintToDistrict(ds, adminId, d1.id(), bp.id());
            assertThat(pushRun.runKind()).isEqualTo("push_blueprint");
            assertThat(pushRun.status()).isEqualTo("succeeded");

            Long syncedProfiles = db.sql("""
                    SELECT COUNT(*) FROM dbo.onboarding_mapping_profiles
                    WHERE profile_name = N'Oakwood Roster CSV' AND import_kind = N'csv_students'
                    """).query(Long.class).single();
            assertThat(syncedProfiles).isEqualTo(1L);

            // Lifecycle status transitions: LIVE -> SUSPENDED -> LIVE (logs suspend & resume runs)
            HostedDistrictView live = service.updateDistrictStatus(ds, adminId, d1.id(), DistrictLifecycleStatus.LIVE);
            assertThat(live.status()).isEqualTo(DistrictLifecycleStatus.LIVE);

            HostedDistrictView suspended = service.updateDistrictStatus(ds, adminId, d1.id(), DistrictLifecycleStatus.SUSPENDED);
            assertThat(suspended.status()).isEqualTo(DistrictLifecycleStatus.SUSPENDED);

            HostedDistrictView resumed = service.updateDistrictStatus(ds, adminId, d1.id(), DistrictLifecycleStatus.LIVE);
            assertThat(resumed.status()).isEqualTo(DistrictLifecycleStatus.LIVE);

            // Shared regional program links
            assertThatThrownBy(() -> service.createProgramLink(ds, adminId, new CreateProgramLinkCommand(
                    d1.id(), d1.id(), ProgramKind.CTE, "Self Link", null, null)))
                    .isInstanceOf(ConsortiumValidationException.class);

            RegionalProgramLinkView link = service.createProgramLink(ds, adminId, new CreateProgramLinkCommand(
                    d1.id(), d2.id(), ProgramKind.CTE, "Regional Robotics & Welding CTE", "82950", "AM/PM sessions"));
            assertThat(link.sendingDistrictName()).isEqualTo("Oakwood Public Schools");
            assertThat(link.hostDistrictName()).isEqualTo("Oakwood Career Tech Center");
            assertThat(link.programKind()).isEqualTo(ProgramKind.CTE);
            assertThat(link.active()).isTrue();

            service.toggleProgramLink(ds, adminId, link.id(), false);
            ConsortiumConsoleSnapshot afterToggle = service.loadConsole(ds, adminId, null, null);
            assertThat(afterToggle.programLinks()).hasSize(1);
            assertThat(afterToggle.programLinks().getFirst().active()).isFalse();

            // Deployment script exports + audit run entries
            String sqlScript = service.exportDistrictSqlScript(ds, adminId, d1.id());
            assertThat(sqlScript).contains("CREATE DATABASE").contains("READ_COMMITTED_SNAPSHOT ON").contains(dbName);

            String psScript = service.exportDistrictPowerShellScript(ds, adminId, d1.id());
            assertThat(psScript).contains("oakwood-lea.sis.consortium.local").contains("/actuator/health");

            String fleetScript = service.exportFleetUpgradeScript(ds, adminId);
            assertThat(fleetScript).contains("oakwood-lea").contains("Invoke-RestMethod");

            ConsortiumConsoleSnapshot finalSnap = service.loadConsole(ds, adminId, null, null);
            List<String> runKinds = finalSnap.recentRuns().stream().map(ProvisioningRunView::runKind).toList();
            assertThat(runKinds).contains("health_check", "push_blueprint", "suspend", "resume", "export_scripts");
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    private static DataSource migrateFreshDistrict(String dbName, String slug, String name) {
        TenantDescriptor tenant = new TenantDescriptor(
                slug, name, Set.of(slug + ".test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        DataSource ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient.create(ds)
                .sql("INSERT INTO dbo.districts (slug, name) VALUES (?, ?)")
                .params(slug, name)
                .update();
        return ds;
    }

    private static long createUser(JdbcClient db, String email, String displayName, String status) {
        db.sql("INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, ?)")
                .params(email, displayName, status)
                .update();
        return db.sql("SELECT id FROM dbo.users WHERE email = ?").param(email).query(Long.class).single();
    }

    private static void assignRole(JdbcClient db, long userId, String roleKey, Long schoolId) {
        long roleId = db.sql("SELECT id FROM dbo.roles WHERE role_key = ?").param(roleKey).query(Long.class).single();
        if (schoolId == null) {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(userId, roleId).update();
        } else {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                    .params(userId, roleId, schoolId).update();
        }
    }
}
