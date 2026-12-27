package org.hydrogen.domain.district;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.district.DistrictSettingsModels.ModuleSwitchRow;
import org.hydrogen.domain.district.ModuleEntitlementService.ControlDistrictRow;
import org.hydrogen.domain.district.ModuleEntitlementService.ControlMeta;
import org.hydrogen.domain.district.ModuleEntitlementService.ModuleSnapshot;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.home.ModularHomeService;
import org.hydrogen.domain.home.ModularHomeService.ModuleKpiCard;
import org.hydrogen.domain.home.ModularHomeService.ModularHomeView;
import org.hydrogen.domain.home.ModularHomeService.QuickAction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server integration tests for Modular Vendor Licensing &amp; Crossover Mode
 * ({@code control/V002} + {@code district/V103}):
 * <ul>
 *   <li>V103 defaults: standalone &amp; catalog modules licensed by default in Full SIS mode;</li>
 *   <li>Vendor {@code applyBundle("behavior_hallpass")} revokes unpaid modules, enters Crossover Mode,
 *       and persists authoritative control-plane entitlements;</li>
 *   <li>District admin {@code listLicensedModules} hides unlicensed modules, blocks self-enabling an
 *       unpaid module, and allows pausing &amp; re-enabling a licensed module;</li>
 *   <li>Upgrading back to {@code full_sis} unlocks all 21 catalog modules and restores Core SIS;</li>
 *   <li>{@link ModularHomeService#loadHome} renders strictly scoped KPI cards &amp; quick actions for
 *       active Crossover Mode modules only.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ModuleEntitlementLiveSqlTest {

    private static String controlDbName;
    private static String districtDbName;
    private static DataSource controlDs;
    private static DataSource districtDs;
    private static JdbcClient controlDb;
    private static JdbcClient districtDb;

    private static ModuleEntitlementService entitlementService;
    private static DistrictSettingsService settingsService;
    private static ModularHomeService modularHomeService;

    private static long controlDistrictId;
    private static long adminId;

    @BeforeAll
    static void setup() {
        controlDbName = SharedSqlServer.createDatabase("mod_ent_ctrl");
        districtDbName = SharedSqlServer.createDatabase("mod_ent_dist");

        controlDs = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(controlDbName), SharedSqlServer.username(), SharedSqlServer.password());
        districtDs = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(districtDbName), SharedSqlServer.username(), SharedSqlServer.password());

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateControl(controlDs);

        TenantDescriptor tenant = new TenantDescriptor(
                "crossover-test",
                "Cedar Creek Public Schools",
                Set.of("crossover-test.test"),
                SharedSqlServer.jdbcUrl(districtDbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        migrator.migrateAllDistricts(List.of(tenant), 1);

        controlDb = JdbcClient.create(controlDs);
        districtDb = JdbcClient.create(districtDs);

        controlDb.sql("""
                        INSERT INTO dbo.districts (slug, display_name, jdbc_url, username, password, status)
                        VALUES (N'crossover-test', N'Cedar Creek Public Schools', ?, ?, ?, N'active')
                        """)
                .params(SharedSqlServer.jdbcUrl(districtDbName), SharedSqlServer.username(), SharedSqlServer.password())
                .update();
        controlDistrictId = controlDb.sql("SELECT id FROM dbo.districts WHERE slug = N'crossover-test'")
                .query(Long.class)
                .single();

        districtDb.sql("INSERT INTO dbo.districts (slug, name) VALUES (N'crossover-test', N'Cedar Creek Public Schools')")
                .update();
        long districtId = districtDb.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC")
                .query(Long.class)
                .single();

        districtDb.sql("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (?, N'Cedar Creek High', N'09101')")
                .param(districtId)
                .update();

        districtDb.sql("INSERT INTO dbo.users (email, display_name, status) VALUES (N'admin@crossover-test.test', N'Jordan Admin', N'active')")
                .update();
        adminId = districtDb.sql("SELECT id FROM dbo.users WHERE email = N'admin@crossover-test.test'")
                .query(Long.class)
                .single();

        long adminRoleId = districtDb.sql("SELECT id FROM dbo.roles WHERE role_key = N'district_admin'")
                .query(Long.class)
                .single();
        districtDb.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                .params(adminId, adminRoleId)
                .update();

        entitlementService = new ModuleEntitlementService();
        settingsService = new DistrictSettingsService();
        modularHomeService = new ModularHomeService();
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(districtDbName);
        SharedSqlServer.dropDatabaseQuietly(controlDbName);
    }

    @Test
    @Order(1)
    void v103SeedsDefaultLicensedFullSisState() {
        ModuleSnapshot initial = entitlementService.loadModuleSnapshot(districtDs);
        assertThat(initial.bundleKey()).isEqualTo("full_sis");
        assertThat(initial.isCoreSisActive()).isTrue();
        assertThat(initial.isCrossoverMode()).isFalse();

        // V103 explicitly seeds the 6 standalone-ready keys with licensed=1, enabled=1
        for (String key : List.of(
                ModuleCatalog.CORE_SIS,
                ModuleCatalog.MTSS,
                ModuleCatalog.BEHAVIOR,
                ModuleCatalog.HALL_PASS,
                ModuleCatalog.TV_SIGNAGE,
                ModuleCatalog.FORMS)) {
            assertThat(initial.isLicensed(key)).as("V103 licensed %s", key).isTrue();
            assertThat(initial.isActive(key)).as("V103 active %s", key).isTrue();
        }

        // Control registry sees the district row cleanly
        List<ControlDistrictRow> controlRows = entitlementService.listControlDistricts(controlDs);
        assertThat(controlRows).hasSize(1);
        assertThat(controlRows.getFirst().slug()).isEqualTo("crossover-test");
        assertThat(controlRows.getFirst().id()).isEqualTo(controlDistrictId);

        // Full catalog baseline has 21 distinct sellable modules
        assertThat(ModuleCatalog.MODULES).hasSize(21);
        assertThat(ModuleCatalog.ALL_MODULE_KEYS).hasSize(21);
    }

    @Test
    @Order(2)
    void applyBehaviorHallPassBundleEntersCrossoverModeAndRevokesUnpaidModules() {
        ModuleSnapshot snap = entitlementService.applyBundle(
                controlDs,
                controlDistrictId,
                districtDs,
                "behavior_hallpass",
                "Year 1 Crossover Pilot",
                "vendor-operator");

        assertThat(snap.bundleKey()).isEqualTo("behavior_hallpass");
        assertThat(snap.bundleLabel()).isEqualTo("Behavior & Hall Pass");
        assertThat(snap.isCrossoverMode()).isTrue();
        assertThat(snap.isCoreSisActive()).isFalse();

        // Only behavior, hall_pass, outreach are licensed & active among the 21 catalog modules
        Set<String> licensedCatalog = ModuleCatalog.normalizeModuleKeys(snap.licensedModules());
        Set<String> activeCatalog = ModuleCatalog.normalizeModuleKeys(snap.activeModules());
        assertThat(licensedCatalog).containsExactlyInAnyOrder(
                ModuleCatalog.BEHAVIOR, ModuleCatalog.HALL_PASS, ModuleCatalog.OUTREACH);
        assertThat(activeCatalog).containsExactlyInAnyOrder(
                ModuleCatalog.BEHAVIOR, ModuleCatalog.HALL_PASS, ModuleCatalog.OUTREACH);

        // Revoked modules are both unlicensed and disabled
        for (String revoked : List.of(
                ModuleCatalog.CORE_SIS,
                ModuleCatalog.CAFETERIA,
                ModuleCatalog.TV_SIGNAGE,
                ModuleCatalog.MTSS,
                ModuleCatalog.SPECIAL_ED)) {
            assertThat(snap.isLicensed(revoked)).as("revoked licensed %s", revoked).isFalse();
            assertThat(snap.isActive(revoked)).as("revoked active %s", revoked).isFalse();
        }

        // Authoritative control-plane metadata persisted in control.dbo.district_module_entitlements
        ControlMeta meta = entitlementService.loadControlMeta(controlDs, controlDistrictId);
        assertThat(meta.notes()).isEqualTo("Year 1 Crossover Pilot");
        assertThat(meta.updatedAt()).isNotNull();

        Integer controlLicensedCount = controlDb.sql("""
                        SELECT COUNT(*)
                        FROM dbo.district_module_entitlements
                        WHERE district_id = ? AND licensed = 1
                        """)
                .param(controlDistrictId)
                .query(Integer.class)
                .single();
        assertThat(controlLicensedCount).isEqualTo(3);
    }

    @Test
    @Order(3)
    void districtAdminSeesOnlyLicensedModulesCannotSelfEnableUnpaidAndCanPauseResumeLicensed() {
        List<ModuleSwitchRow> licensedRows = settingsService.listLicensedModules(districtDs, adminId);
        List<String> licensedCatalogKeys = licensedRows.stream()
                .map(ModuleSwitchRow::moduleKey)
                .filter(ModuleCatalog::isKnownModule)
                .toList();
        assertThat(licensedCatalogKeys).containsExactlyInAnyOrder(
                ModuleCatalog.BEHAVIOR, ModuleCatalog.HALL_PASS, ModuleCatalog.OUTREACH);
        assertThat(licensedRows)
                .extracting(ModuleSwitchRow::moduleKey)
                .doesNotContain(ModuleCatalog.CORE_SIS, ModuleCatalog.CAFETERIA, ModuleCatalog.TV_SIGNAGE);

        // Attempting to self-enable an unpaid module fails cleanly
        ServiceResult<Boolean> unpaidAttempt =
                settingsService.setModuleEnabled(districtDs, adminId, ModuleCatalog.CAFETERIA, true);
        assertThat(unpaidAttempt.ok()).isFalse();
        assertThat(unpaidAttempt.problems())
                .anyMatch(p -> p.message().toLowerCase().contains("not included"));
        assertThat(entitlementService.loadModuleSnapshot(districtDs).isActive(ModuleCatalog.CAFETERIA)).isFalse();

        // Pausing a licensed module succeeds without losing license
        ServiceResult<Boolean> paused =
                settingsService.setModuleEnabled(districtDs, adminId, ModuleCatalog.HALL_PASS, false);
        assertThat(paused.ok()).isTrue();
        assertThat(paused.value()).isFalse();
        ModuleSnapshot afterPause = entitlementService.loadModuleSnapshot(districtDs);
        assertThat(afterPause.isLicensed(ModuleCatalog.HALL_PASS)).isTrue();
        assertThat(afterPause.isActive(ModuleCatalog.HALL_PASS)).isFalse();

        // Re-enabling the licensed module succeeds
        ServiceResult<Boolean> resumed =
                settingsService.setModuleEnabled(districtDs, adminId, ModuleCatalog.HALL_PASS, true);
        assertThat(resumed.ok()).isTrue();
        assertThat(resumed.value()).isTrue();
        ModuleSnapshot afterResume = entitlementService.loadModuleSnapshot(districtDs);
        assertThat(afterResume.isLicensed(ModuleCatalog.HALL_PASS)).isTrue();
        assertThat(afterResume.isActive(ModuleCatalog.HALL_PASS)).isTrue();
    }

    @Test
    @Order(4)
    void upgradingToFullSisUnlocksAll21ModulesAndRestoresCoreSis() {
        ModuleSnapshot upgraded = entitlementService.applyBundle(
                controlDs,
                controlDistrictId,
                districtDs,
                "full_sis",
                "Upgraded to Full SIS Suite",
                "vendor-operator");

        assertThat(upgraded.bundleKey()).isEqualTo("full_sis");
        assertThat(upgraded.bundleLabel()).isEqualTo("Full SIS Suite");
        assertThat(upgraded.isCoreSisActive()).isTrue();
        assertThat(upgraded.isCrossoverMode()).isFalse();

        Set<String> licensedCatalog = ModuleCatalog.normalizeModuleKeys(upgraded.licensedModules());
        Set<String> activeCatalog = ModuleCatalog.normalizeModuleKeys(upgraded.activeModules());
        assertThat(licensedCatalog).containsExactlyInAnyOrderElementsOf(ModuleCatalog.ALL_MODULE_KEYS);
        assertThat(activeCatalog).containsExactlyInAnyOrderElementsOf(ModuleCatalog.ALL_MODULE_KEYS);

        Integer controlLicensedCount = controlDb.sql("""
                        SELECT COUNT(*)
                        FROM dbo.district_module_entitlements
                        WHERE district_id = ? AND licensed = 1
                        """)
                .param(controlDistrictId)
                .query(Integer.class)
                .single();
        assertThat(controlLicensedCount).isEqualTo(21);
    }

    @Test
    @Order(5)
    void modularHomeServiceReturnsStrictlyScopedCardsAndQuickActionsForBehaviorAndHallPass() {
        ModularHomeView home = modularHomeService.loadHome(
                districtDs,
                null,
                null,
                Set.of(ModuleCatalog.BEHAVIOR, ModuleCatalog.HALL_PASS),
                "Behavior & Hall Pass",
                "External Host SIS");

        assertThat(home.bundleLabel()).isEqualTo("Behavior & Hall Pass");
        assertThat(home.showStudentSearch()).isTrue();
        assertThat(home.activeModuleLabels()).containsExactly("Behavior & PBIS", "Hall Pass");

        assertThat(home.kpiCards())
                .extracting(ModuleKpiCard::moduleKey)
                .containsExactlyInAnyOrder(ModuleCatalog.BEHAVIOR, ModuleCatalog.HALL_PASS)
                .doesNotContain(ModuleCatalog.MTSS, ModuleCatalog.CAFETERIA, ModuleCatalog.TV_SIGNAGE);

        assertThat(home.quickActions())
                .extracting(QuickAction::href)
                .containsExactlyInAnyOrder("/discipline", "/hall-pass")
                .doesNotContain("/counseling/mtss", "/cafeteria", "/signage");
    }
}
