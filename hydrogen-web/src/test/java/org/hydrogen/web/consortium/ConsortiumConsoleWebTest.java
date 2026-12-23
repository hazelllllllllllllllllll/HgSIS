package org.hydrogen.web.consortium;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.consortium.ConsortiumModels.EntityKind;
import org.hydrogen.domain.consortium.ConsortiumModels.ProgramKind;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.ShellNavigation;
import org.hydrogen.web.ui.shell.UiShellContext;
import org.hydrogen.web.ui.shell.UiShellFilter;
import org.hydrogen.web.ui.shell.UiShellRegistry;
import org.hydrogen.web.ui.shell.UiShellRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * End-to-end Spring Boot + Spring Security (CSRF + SQL Server Spring Session) + JTE + live SQL Server
 * tests for Consortium Console Track C3:
 * <ul>
 *   <li>{@link AccessLogRouteSweep}, RBAC (teacher 403, district_admin 200), CSRF enforcement, and no-store headers;</li>
 *   <li>Hosted district registration, fleet filtering, dry-run provisioning, health refresh, and lifecycle status;</li>
 *   <li>Downloadable SQL Server ({@code .sql}) and PowerShell ({@code .ps1}) deployment and fleet upgrade scripts;</li>
 *   <li>Regional blueprint creation &amp; push, shared regional program links &amp; toggles, and consortium settings;</li>
 *   <li>Strict CSP, zero raw hex, zero disallowed accent hues, zero un-gated {@code <td>} inputs, icon verification,
 *       and copy-hygiene enforcement.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = ConsortiumConsoleWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class ConsortiumConsoleWebTest {

    private static final String HOST = "consortium-web.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "hydrogen-consortium-web-test-key".getBytes(StandardCharsets.UTF_8));

    private static final List<String> BANNED_WORDS = List.of(
            "Power" + "School",
            "MI" + "STAR",
            "Sky" + "ward",
            "Infinite " + "Campus",
            "Syn" + "ergy",
            "Ae" + "ries",
            "Met" + "ro",
            "Share" + "Point",
            "Off" + "ice",
            "Win" + "dows");
    private static final String DISALLOWED_HEX_A = "0072" + "78";
    private static final String DISALLOWED_HEX_B = "0775" + "68";
    private static final String DISALLOWED_HUE_TOKEN = "--ui-" + "te" + "al";
    private static final String DISALLOWED_HUE_WORD = "te" + "al";

    private static final Pattern INLINE_STYLE_ATTR = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_EVENT_ATTR = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_SCRIPT_TAG =
            Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern RAW_HEX_COLOR = Pattern.compile("#[0-9a-fA-F]{3,8}\\b");
    private static final Pattern TD_VISIBLE_INPUT = Pattern.compile(
            "<td[^>]*>(?:(?!</td).)*(<select\\b|<textarea\\b|<input\\b(?![^>]*type\\s*=\\s*\"hidden\"))",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern ICON_REF = Pattern.compile(
            "@template\\.layout\\.icon\\(\\s*name\\s*=\\s*\"([a-z0-9_]+)\"|data-icon=\"([a-z0-9_]+)\"");

    private static final ConcurrentHashMap<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static TenantDescriptor tenant;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void setUpDatabase() throws Exception {
        dbName = SharedSqlServer.createDatabase("con_web");
        dbOpsName = SharedSqlServer.createDatabase("con_web_ops");
        tenant = new TenantDescriptor(
                "greatlakes-isd",
                "Great Lakes Regional ISD",
                Set.of(HOST),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(tenant), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password()));

        DataSource ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient db = JdbcClient.create(ds);
        db.sql("INSERT INTO dbo.districts (slug, name, state_district_code) VALUES (N'greatlakes-isd', N'Great Lakes Regional ISD', N'82000')")
                .update();
        long distId = db.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC").query(Long.class).single();
        db.sql("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (?, N'Regional Tech Center', N'05400')")
                .param(distId).update();
        long schoolId = db.sql("SELECT TOP (1) id FROM dbo.schools ORDER BY id ASC").query(Long.class).single();
        db.sql("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)")
                .update();
        db.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0").update();

        seedUser(db, "admin@con.test", "Jordan Admin", "district_admin", null);
        seedUser(db, "teacher@con.test", "Alex Teacher", "teacher", schoolId);
    }

    private static void seedUser(JdbcClient db, String email, String name, String roleKey, Long schoolId) {
        db.sql("INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active')")
                .params(email, name).update();
        long uid = db.sql("SELECT id FROM dbo.users WHERE email = ?").param(email).query(Long.class).single();
        long rid = db.sql("SELECT id FROM dbo.roles WHERE role_key = ?").param(roleKey).query(Long.class).single();
        if (schoolId == null) {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(uid, rid).update();
        } else {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                    .params(uid, rid, schoolId).update();
        }
        db.sql("INSERT INTO dbo.auth_identities (user_id, provider, email) VALUES (?, N'email_otp', ?)")
                .params(uid, email).update();
    }

    @AfterAll
    static void tearDown() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
        SharedSqlServer.dropDatabaseQuietly(dbOpsName);
    }

    @Test
    @Order(1)
    void routeSweepAndStaticAssetsPassCspZeroHexHueIconAndCopyHygieneChecks() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        Path cssPath = Path.of("src/main/resources/static/css/consortium.css");
        String css = Files.readString(cssPath, StandardCharsets.UTF_8);
        String cssLower = css.toLowerCase(Locale.ROOT);
        assertThat(RAW_HEX_COLOR.matcher(css).find())
                .as("consortium.css must contain ZERO raw hex colors")
                .isFalse();
        assertThat(cssLower)
                .doesNotContain(DISALLOWED_HEX_A)
                .doesNotContain(DISALLOWED_HEX_B)
                .doesNotContain(DISALLOWED_HUE_TOKEN)
                .doesNotContain(DISALLOWED_HUE_WORD)
                .doesNotContain("box-shadow")
                .doesNotContain("gradient")
                .doesNotContain("http://")
                .doesNotContain("https://");
        assertNoBannedWords("consortium.css", css);

        Path controllerPath = Path.of("src/main/java/org/hydrogen/web/consortium/ConsortiumConsoleController.java");
        assertNoBannedWords("ConsortiumConsoleController.java", Files.readString(controllerPath, StandardCharsets.UTF_8));

        String iconsCss = Files.readString(Path.of("src/main/resources/static/css/ui/icons.css"), StandardCharsets.UTF_8);
        List<String> templateNames = List.of(
                "pivots.jte",
                "index.jte",
                "blueprints.jte",
                "programs.jte",
                "settings.jte");
        for (String name : templateNames) {
            Path jtePath = Path.of("src/main/jte/consortium", name);
            String jte = Files.readString(jtePath, StandardCharsets.UTF_8);
            String lower = jte.toLowerCase(Locale.ROOT);
            assertThat(INLINE_STYLE_ATTR.matcher(jte).find()).as(name + " zero inline style=").isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(jte).find()).as(name + " zero inline on*=").isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(jte).find()).as(name + " zero inline <script>").isFalse();
            assertThat(TD_VISIBLE_INPUT.matcher(jte).find()).as(name + " zero visible inputs in <td>").isFalse();
            assertThat(lower).as(name + " zero <svg or disallowed hues")
                    .doesNotContain("<svg")
                    .doesNotContain(DISALLOWED_HEX_A)
                    .doesNotContain(DISALLOWED_HEX_B)
                    .doesNotContain(DISALLOWED_HUE_TOKEN)
                    .doesNotContain(DISALLOWED_HUE_WORD);
            assertNoBannedWords(name, jte);

            Matcher iconMatcher = ICON_REF.matcher(jte);
            while (iconMatcher.find()) {
                String iconName = iconMatcher.group(1) != null ? iconMatcher.group(1) : iconMatcher.group(2);
                assertThat(iconsCss)
                        .as("icon '%s' referenced in %s must exist in icons.css", iconName, name)
                        .contains("[data-icon=\"" + iconName + "\"]");
            }
        }
    }

    @Test
    @Order(2)
    void rbacCsrfHeadersAndNavigationWiringEnforced() throws Exception {
        // 1. Unauthenticated access denied
        Browser anon = new Browser();
        assertThat(anon.get("/consortium").statusCode()).isIn(302, 401);
        assertThat(anon.get("/consortium/blueprints").statusCode()).isIn(302, 401);
        assertThat(anon.get("/consortium/programs").statusCode()).isIn(302, 401);
        assertThat(anon.get("/consortium/settings").statusCode()).isIn(302, 401);
        assertThat(anon.get("/consortium/scripts/fleet-upgrade.ps1").statusCode()).isIn(302, 401);

        // 2. Teacher gets 403 Forbidden on all consortium routes
        Browser teacher = signedIn("teacher@con.test");
        assertThat(teacher.get("/consortium").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/consortium/blueprints").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/consortium/programs").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/consortium/settings").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/consortium/scripts/fleet-upgrade.ps1").statusCode()).isEqualTo(403);

        // 3. District Admin gets 200 with strict no-store headers and clean HTML
        Browser admin = signedIn("admin@con.test");
        HttpResponse<String> fleet = admin.get("/consortium");
        assertThat(fleet.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(fleet);
        assertRenderedHtmlHygiene(fleet.body());
        assertThat(fleet.body())
                .contains("Consortium Console")
                .contains("Hosted Districts")
                .contains("Live / Onboarding")
                .contains("Students Across Fleet")
                .contains("Healthy Connections")
                .contains("/consortium/blueprints")
                .contains("/consortium/programs")
                .contains("/consortium/settings");

        HttpResponse<String> blueprints = admin.get("/consortium/blueprints");
        assertThat(blueprints.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(blueprints);
        assertRenderedHtmlHygiene(blueprints.body());
        assertThat(blueprints.body()).contains("Regional Blueprints");

        HttpResponse<String> programs = admin.get("/consortium/programs");
        assertThat(programs.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(programs);
        assertRenderedHtmlHygiene(programs.body());
        assertThat(programs.body()).contains("Shared Regional Programs");

        HttpResponse<String> settings = admin.get("/consortium/settings");
        assertThat(settings.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(settings);
        assertRenderedHtmlHygiene(settings.body());
        assertThat(settings.body())
                .contains("Consortium Settings")
                .contains("/consortium/scripts/fleet-upgrade.ps1");

        // 4. CSRF enforced on all state-changing POSTs
        assertThat(admin.post("/consortium/settings", Map.of("consortiumName", "No CSRF")).statusCode())
                .isEqualTo(403);
        assertThat(admin.post("/consortium/districts", Map.of("slug", "nocsrf", "displayName", "No CSRF")).statusCode())
                .isEqualTo(403);
        assertThat(admin.post("/consortium/blueprints", Map.of("blueprintKey", "nocsrf", "displayName", "No CSRF")).statusCode())
                .isEqualTo(403);

        // 5. Shell navigation wiring & moduleHref checks
        ShellNavigation.NavigationView baseline = ShellNavigation.baseline();
        ShellNavigation.NavArea districtArea = baseline.areas().stream()
                .filter(a -> "district".equals(a.id()))
                .findFirst()
                .orElseThrow();
        assertThat(districtArea.settings()).extracting(ShellNavigation.NavLink::href)
                .contains("/consortium");
        assertThat(districtArea.settings()).extracting(ShellNavigation.NavLink::label)
                .contains("Consortium Console");
        assertThat(UiShellContext.moduleHref("Consortium Console")).isEqualTo("/consortium");

        ShellNavigation nav = new ShellNavigation();
        HomeReach consortiumOnly = new HomeReach(
                99L, false, Set.of(), false, Set.of(), ScopeFilter.NONE,
                Map.of("consortium.manage", new HomeReach.PermissionScope(true, Set.of())),
                Map.of(),
                Map.of("consortium.manage", new HomeReach.PermissionScope(true, Set.of())));
        ShellNavigation.NavigationView consortiumView = nav.forReach(consortiumOnly, false);
        assertThat(consortiumView.areas()).extracting(ShellNavigation.NavArea::id).contains("district");
        assertThat(consortiumView.areas().stream()
                .filter(a -> "district".equals(a.id()))
                .findFirst().orElseThrow().settings())
                .extracting(ShellNavigation.NavLink::href)
                .contains("/consortium");
    }

    @Test
    @Order(3)
    void settingsBlueprintsDistrictsProvisioningScriptsAndProgramsWorkEndToEnd() throws Exception {
        Browser admin = signedIn("admin@con.test");

        // 1. Update Consortium Settings
        HttpResponse<String> settingsPage = admin.get("/consortium/settings");
        assertThat(settingsPage.statusCode()).isEqualTo(200);
        HttpResponse<String> saveSettings = admin.post("/consortium/settings", Map.of(
                "_csrf", extractCsrf(settingsPage.body()),
                "consortiumName", "Great Lakes Regional ISD",
                "isdCode", "82000",
                "baseDomain", "sis.glrisd.org",
                "sqlServerHost", "sql-prod.glrisd.local:1433",
                "dbNamePrefix", "glrisd_lea_",
                "countyHubUrl", "https://hub.glrisd.org",
                "defaultSsoProvider", "oidc_entra",
                "defaultSsoIssuerUrl", "https://login.microsoftonline.com/common/v2.0",
                "defaultMidatahubEnabled", "true"));
        assertThat(saveSettings.statusCode()).isEqualTo(303);
        assertThat(saveSettings.headers().firstValue("Location")).hasValue("/consortium/settings?notice=settings_saved");

        HttpResponse<String> settingsAfter = admin.get("/consortium/settings?notice=settings_saved");
        assertThat(settingsAfter.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(settingsAfter.body());
        assertThat(settingsAfter.body())
                .contains("data-toast")
                .contains("Great Lakes Regional ISD")
                .contains("sis.glrisd.org")
                .contains("glrisd_lea_");

        // 2. Create Regional Blueprint
        HttpResponse<String> bpPage = admin.get("/consortium/blueprints");
        assertThat(bpPage.statusCode()).isEqualTo(200);
        HttpResponse<String> createBp = admin.post("/consortium/blueprints", Map.of(
                "_csrf", extractCsrf(bpPage.body()),
                "displayName", "K-12 Comprehensive District",
                "blueprintKey", "k12-comprehensive",
                "description", "Standard K-12 district defaults with MiDataHub and Entra OIDC.",
                "entityKind", EntityKind.LEA.dbValue(),
                "terminologyJson", "{\"buildingSingular\":\"School\"}",
                "modulesJson", "{\"attendance\":true,\"gradebook\":true}",
                "mappingProfilesJson", "[]",
                "ssoProvider", "oidc_entra",
                "midatahubEnabled", "true"));
        assertThat(createBp.statusCode()).isEqualTo(303);
        assertThat(createBp.headers().firstValue("Location")).hasValue("/consortium/blueprints?notice=blueprint_created");

        HttpResponse<String> bpAfter = admin.get("/consortium/blueprints?notice=blueprint_created");
        assertThat(bpAfter.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(bpAfter.body());
        assertThat(bpAfter.body())
                .contains("K-12 Comprehensive District")
                .contains("k12-comprehensive");

        // 3. Register two Hosted Districts (LEA + Regional CTE Center)
        HttpResponse<String> fleetInitial = admin.get("/consortium");
        assertThat(fleetInitial.statusCode()).isEqualTo(200);
        String blueprintId = extractOptionValueContaining(fleetInitial.body(), "K-12 Comprehensive District");

        Map<String, String> leaForm = new LinkedHashMap<>();
        leaForm.put("_csrf", extractCsrf(fleetInitial.body()));
        leaForm.put("displayName", "Riverbend Public Schools");
        leaForm.put("slug", "riverbend");
        leaForm.put("stateDistrictCode", "82140");
        leaForm.put("entityKind", EntityKind.LEA.dbValue());
        leaForm.put("blueprintId", blueprintId);
        leaForm.put("initialAdminName", "Casey Patel");
        leaForm.put("initialAdminEmail", "cpatel@riverbend.k12.mi.us");
        leaForm.put("hostname", "");
        leaForm.put("databaseName", "");
        leaForm.put("countyHubConnected", "true");
        leaForm.put("ssoConfigured", "true");
        leaForm.put("midatahubConfigured", "true");

        HttpResponse<String> regLea = admin.post("/consortium/districts", leaForm);
        assertThat(regLea.statusCode()).isEqualTo(303);
        assertThat(regLea.headers().firstValue("Location")).hasValue("/consortium?notice=district_registered");

        HttpResponse<String> fleetAfterLea = admin.get("/consortium?notice=district_registered");
        assertThat(fleetAfterLea.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(fleetAfterLea.body());
        assertThat(fleetAfterLea.body())
                .contains("data-toast")
                .contains("Riverbend Public Schools")
                .contains("riverbend.sis.glrisd.org")
                .contains("glrisd_lea_riverbend")
                .contains("82140")
                .contains("con-actions");

        long leaId = extractFirstDistrictActionId(fleetAfterLea.body());

        Map<String, String> cteForm = new LinkedHashMap<>();
        cteForm.put("_csrf", extractCsrf(fleetAfterLea.body()));
        cteForm.put("displayName", "Lakeshore Career Tech Center");
        cteForm.put("slug", "lakeshore-cte");
        cteForm.put("stateDistrictCode", "82990");
        cteForm.put("entityKind", EntityKind.CTE_CONSORTIUM.dbValue());
        cteForm.put("blueprintId", "");
        cteForm.put("initialAdminName", "Morgan Chen");
        cteForm.put("initialAdminEmail", "mchen@lakeshore-cte.org");
        cteForm.put("countyHubConnected", "true");
        cteForm.put("ssoConfigured", "true");
        cteForm.put("midatahubConfigured", "false");

        HttpResponse<String> regCte = admin.post("/consortium/districts", cteForm);
        assertThat(regCte.statusCode()).isEqualTo(303);

        // Search filter verification
        HttpResponse<String> filtered = admin.get("/consortium?q=riverbend");
        assertThat(filtered.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(filtered.body());
        assertThat(filtered.body())
                .contains("Riverbend Public Schools")
                .doesNotContain("lakeshore-cte.sis.glrisd.org");

        // 4. Dry-Run Provisioning
        HttpResponse<String> dryRun = admin.post(
                "/consortium/districts/" + leaId + "/provision",
                Map.of("_csrf", extractCsrf(filtered.body()), "liveApply", "false"));
        assertThat(dryRun.statusCode()).isEqualTo(303);
        assertThat(dryRun.headers().firstValue("Location")).hasValue("/consortium?notice=district_staged");

        // 5. Push Blueprint to Hosted District
        HttpResponse<String> bpWithDistricts = admin.get("/consortium/blueprints");
        assertThat(bpWithDistricts.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(bpWithDistricts.body());
        HttpResponse<String> pushBp = admin.post(
                "/consortium/districts/" + leaId + "/blueprint",
                Map.of("_csrf", extractCsrf(bpWithDistricts.body()), "blueprintId", blueprintId));
        assertThat(pushBp.statusCode()).isEqualTo(303);
        assertThat(pushBp.headers().firstValue("Location")).hasValue("/consortium/blueprints?notice=blueprint_pushed");

        // 6. Refresh Health & Status Transitions
        HttpResponse<String> fleetForActions = admin.get("/consortium");
        HttpResponse<String> refreshHealth = admin.post(
                "/consortium/districts/" + leaId + "/health",
                Map.of("_csrf", extractCsrf(fleetForActions.body())));
        assertThat(refreshHealth.statusCode()).isEqualTo(303);
        assertThat(refreshHealth.headers().firstValue("Location")).hasValue("/consortium?notice=health_refreshed");

        HttpResponse<String> markLive = admin.post(
                "/consortium/districts/" + leaId + "/status",
                Map.of("_csrf", extractCsrf(fleetForActions.body()), "status", "live"));
        assertThat(markLive.statusCode()).isEqualTo(303);
        assertThat(markLive.headers().firstValue("Location")).hasValue("/consortium?notice=status_updated");

        // 7. Download .sql, .ps1, and Fleet Upgrade .ps1 deployment scripts
        HttpResponse<String> sqlScript = admin.get("/consortium/districts/" + leaId + "/provision.sql");
        assertThat(sqlScript.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(sqlScript);
        assertThat(sqlScript.headers().firstValue("Content-Type").orElse("")).contains("text/plain");
        assertThat(sqlScript.headers().firstValue("Content-Disposition").orElse("")).contains("attachment");
        assertThat(sqlScript.body())
                .contains("CREATE DATABASE")
                .contains("glrisd_lea_riverbend");
        assertNoBannedWords("provision.sql", sqlScript.body());

        HttpResponse<String> ps1Script = admin.get("/consortium/districts/" + leaId + "/provision.ps1");
        assertThat(ps1Script.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(ps1Script);
        assertThat(ps1Script.headers().firstValue("Content-Type").orElse("")).contains("text/plain");
        assertThat(ps1Script.headers().firstValue("Content-Disposition").orElse("")).contains("attachment");
        assertThat(ps1Script.body())
                .contains("riverbend.sis.glrisd.org")
                .contains("glrisd_lea_riverbend");
        assertNoBannedWords("provision.ps1", ps1Script.body());

        HttpResponse<String> fleetScript = admin.get("/consortium/scripts/fleet-upgrade.ps1");
        assertThat(fleetScript.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(fleetScript);
        assertThat(fleetScript.headers().firstValue("Content-Type").orElse("")).contains("text/plain");
        assertThat(fleetScript.headers().firstValue("Content-Disposition").orElse("")).contains("attachment");
        assertThat(fleetScript.body()).contains("riverbend");
        assertNoBannedWords("fleet-upgrade.ps1", fleetScript.body());

        // 8. Create & Toggle Shared Regional Program Link
        HttpResponse<String> progPage = admin.get("/consortium/programs");
        assertThat(progPage.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(progPage.body());
        String sendingId = extractOptionValueContaining(progPage.body(), "Riverbend Public Schools");
        String hostId = extractOptionValueContaining(progPage.body(), "Lakeshore Career Tech Center");

        HttpResponse<String> createProg = admin.post("/consortium/programs", Map.of(
                "_csrf", extractCsrf(progPage.body()),
                "sendingDistrictId", sendingId,
                "hostDistrictId", hostId,
                "programKind", ProgramKind.CTE.dbValue(),
                "programName", "Regional Culinary & Robotics CTE",
                "hostBuildingCode", "05410",
                "notes", "AM and PM shared CTE sessions"));
        assertThat(createProg.statusCode()).isEqualTo(303);
        assertThat(createProg.headers().firstValue("Location")).hasValue("/consortium/programs?notice=program_created");

        HttpResponse<String> progAfter = admin.get("/consortium/programs?notice=program_created");
        assertThat(progAfter.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(progAfter.body());
        assertThat(progAfter.body())
                .contains("Regional Culinary &amp; Robotics CTE")
                .contains("05410");

        long linkId = extractFirstProgramToggleId(progAfter.body());
        HttpResponse<String> toggleProg = admin.post(
                "/consortium/programs/" + linkId + "/toggle",
                Map.of("_csrf", extractCsrf(progAfter.body()), "active", "false"));
        assertThat(toggleProg.statusCode()).isEqualTo(303);
        assertThat(toggleProg.headers().firstValue("Location")).hasValue("/consortium/programs?notice=program_deactivated");

        // 9. Settings page displays recent provisioning & export audit log entries
        HttpResponse<String> settingsAudit = admin.get("/consortium/settings");
        assertThat(settingsAudit.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(settingsAudit.body());
        assertThat(settingsAudit.body())
                .contains("Recent Provisioning &amp; Fleet Activity Log")
                .contains("export_scripts")
                .contains("Riverbend Public Schools");
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static long extractFirstDistrictActionId(String html) {
        Matcher m = Pattern.compile("/consortium/districts/(\\d+)/provision").matcher(html);
        assertThat(m.find()).as("District provision action URL present").isTrue();
        return Long.parseLong(m.group(1));
    }

    private static long extractFirstProgramToggleId(String html) {
        Matcher m = Pattern.compile("/consortium/programs/(\\d+)/toggle").matcher(html);
        assertThat(m.find()).as("Program toggle action URL present").isTrue();
        return Long.parseLong(m.group(1));
    }

    private static String extractOptionValueContaining(String html, String textFragment) {
        Matcher m = Pattern.compile("<option\\s+value=\"(\\d+)\"[^>]*>[^<]*" + Pattern.quote(textFragment))
                .matcher(html);
        assertThat(m.find()).as("Option containing '%s' present", textFragment).isTrue();
        return m.group(1);
    }

    private static void assertRenderedHtmlHygiene(String html) {
        String lower = html.toLowerCase(Locale.ROOT);
        assertThat(Pattern.compile("<header[\\s>]").matcher(html).results().count()).isEqualTo(1);
        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count()).isEqualTo(1);
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).as("zero inline style=").isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).as("zero inline on*=").isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(html).find()).as("zero inline <script>").isFalse();
        assertThat(TD_VISIBLE_INPUT.matcher(html).find()).as("zero visible inputs in <td>").isFalse();
        assertThat(lower)
                .doesNotContain(DISALLOWED_HEX_A)
                .doesNotContain(DISALLOWED_HUE_TOKEN)
                .doesNotContain("tier--3");
        assertNoBannedWords("rendered HTML", html);
    }

    private static void assertNoBannedWords(String where, String content) {
        String lower = content.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower).as("%s must not contain banned word '%s'", where, banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static void assertNoStoreHeaders(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().allValues("Vary"))
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"|value=\"([^\"]+)\"[^>]*name=\"_csrf\"")
                .matcher(html);
        assertThat(m.find()).as("CSRF hidden field present").isTrue();
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private Browser signedIn(String email) throws Exception {
        Browser browser = new Browser();
        HttpResponse<String> signIn = browser.get("/sign-in");
        assertThat(signIn.statusCode()).isEqualTo(200);
        OTP_CODES.remove(email.toLowerCase(Locale.ROOT));
        HttpResponse<String> sent = browser.post("/sign-in/email",
                Map.of("_csrf", extractCsrf(signIn.body()), "email", email));
        assertThat(sent.statusCode()).isEqualTo(200);
        String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
        assertThat(code).as("OTP for %s", email).isNotBlank();
        HttpResponse<String> verified = browser.post("/sign-in/email/verify",
                Map.of("_csrf", extractCsrf(sent.body()), "email", email, "code", code));
        assertThat(verified.statusCode()).isIn(302, 303);
        return browser;
    }

    private final class Browser {
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final String clientIp = "198.51.100." + (int) (Math.random() * 200 + 10);

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.GET().build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            for (var entry : form.entrySet()) {
                if (!body.isEmpty()) {
                    body.append('&');
                }
                body.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
            }
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        private void applyCookies(HttpRequest.Builder req) {
            if (!cookies.isEmpty()) {
                List<String> pairs = new ArrayList<>();
                cookies.forEach((k, v) -> pairs.add(k + "=" + v));
                req.header("Cookie", String.join("; ", pairs));
            }
        }

        private void captureCookies(HttpResponse<?> resp) {
            for (String setCookie : resp.headers().allValues("Set-Cookie")) {
                String pair = setCookie.split(";", 2)[0].trim();
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String val = pair.substring(eq + 1).trim();
                    if (val.isEmpty() || setCookie.contains("Max-Age=0")) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, val);
                    }
                }
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @ComponentScan(basePackages = "org.hydrogen.domain.consortium")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        ConsortiumConsoleController.class,
        AppLockService.class,
        StudentScopeService.class,
        HomeReachService.class,
        ShellNavigation.class,
        UiShellRegistry.class,
        UiShellRepository.class,
        UiShellFilter.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
        }

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            DataSource ops = new DriverManagerDataSource(
                    SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password());
            return OpsDataSourceProvider.multi(ops);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return tenant.hostnames().contains(normalizedHost) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return tenant.slug().equals(slug) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return List.of(tenant);
                }
            };
        }

        @Bean
        TrustedProxyMatcher trustedProxyMatcher() {
            return new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128"));
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry, TrustedProxyMatcher proxies) {
            return new DistrictRoutingFilter(registry, proxies);
        }

        @Bean
        OtpDelivery otpDelivery() {
            return (districtSlug, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
