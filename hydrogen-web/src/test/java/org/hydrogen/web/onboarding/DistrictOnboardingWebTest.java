package org.hydrogen.web.onboarding;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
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
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.onboarding.LegacyImportModels.ImportKind;
import org.hydrogen.domain.onboarding.LegacyImportModels.TargetField;
import org.hydrogen.domain.onboarding.LegacyImportService;
import org.hydrogen.domain.roles.StudentScopeService;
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
 * tests for District Onboarding Track O3:
 * <ul>
 *   <li>{@link AccessLogRouteSweep}, RBAC (teacher 403, district_admin 200), CSRF enforcement, and no-store headers;</li>
 *   <li>7-stage Launchpad, Sandbox Mode load + clear cycle, Implementation Plan, and Printable Handoff Sheet;</li>
 *   <li>OneRoster 1.1/1.2 CSV Zip upload -&gt; dry-run -&gt; commit;</li>
 *   <li>Flexible CSV upload -&gt; interactive column mapping -&gt; profile JSON export -&gt; dry-run -&gt; commit;</li>
 *   <li>Michigan CEPI MSDS XML import -&gt; dry-run -&gt; commit;</li>
 *   <li>Strict CSP, zero raw hex, zero teal, zero un-gated {@code <td>} inputs, icon verification, and copy hygiene.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = DistrictOnboardingWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class DistrictOnboardingWebTest {

    private static final String HOST = "onb-web.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "hydrogen-onboarding-web-test-key".getBytes(StandardCharsets.UTF_8));

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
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

    @Autowired
    LegacyImportService importService;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void setUpDatabase() throws Exception {
        dbName = SharedSqlServer.createDatabase("onb_web");
        dbOpsName = SharedSqlServer.createDatabase("onb_web_ops");
        tenant = new TenantDescriptor(
                "oakridge-onb",
                "Oakridge Public Schools",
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
        db.sql("INSERT INTO dbo.districts (slug, name, state_district_code) VALUES (N'oakridge-onb', N'Oakridge Public Schools', N'82010')")
                .update();
        long distId = db.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC").query(Long.class).single();
        db.sql("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (?, N'Oakridge High', N'05101')")
                .param(distId).update();
        long schoolId = db.sql("SELECT TOP (1) id FROM dbo.schools ORDER BY id ASC").query(Long.class).single();
        db.sql("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)")
                .update();

        seedUser(db, "admin@onb.test", "Dana Admin", "district_admin", null);
        seedUser(db, "teacher@onb.test", "Morgan Teacher", "teacher", schoolId);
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
    void routeSweepAndStaticAssetsPassCspZeroHexTealIconAndCopyHygieneChecks() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        Path cssPath = Path.of("src/main/resources/static/css/onboarding.css");
        String css = Files.readString(cssPath, StandardCharsets.UTF_8);
        String cssLower = css.toLowerCase(Locale.ROOT);
        assertThat(RAW_HEX_COLOR.matcher(css).find())
                .as("onboarding.css must contain ZERO raw hex colors")
                .isFalse();
        assertThat(cssLower)
                .doesNotContain("007278")
                .doesNotContain("077568")
                .doesNotContain("--ui-teal")
                .doesNotContain("teal")
                .doesNotContain("box-shadow")
                .doesNotContain("gradient")
                .doesNotContain("http://")
                .doesNotContain("https://");
        assertNoBannedWords("onboarding.css", css);

        String iconsCss = Files.readString(Path.of("src/main/resources/static/css/ui/icons.css"), StandardCharsets.UTF_8);
        List<String> templateNames = List.of(
                "pivots.jte",
                "index.jte",
                "import_hub.jte",
                "import_map.jte",
                "import_review.jte",
                "handoff_print.jte");
        for (String name : templateNames) {
            Path jtePath = Path.of("src/main/jte/onboarding", name);
            String jte = Files.readString(jtePath, StandardCharsets.UTF_8);
            String lower = jte.toLowerCase(Locale.ROOT);
            assertThat(INLINE_STYLE_ATTR.matcher(jte).find()).as(name + " zero inline style=").isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(jte).find()).as(name + " zero inline on*=").isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(jte).find()).as(name + " zero inline <script>").isFalse();
            assertThat(TD_VISIBLE_INPUT.matcher(jte).find()).as(name + " zero visible inputs in <td>").isFalse();
            assertThat(lower).as(name + " zero <svg or teal")
                    .doesNotContain("<svg")
                    .doesNotContain("007278")
                    .doesNotContain("--ui-teal")
                    .doesNotContain("teal");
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
        assertThat(anon.get("/district/onboarding").statusCode()).isIn(302, 401);
        assertThat(anon.get("/district/onboarding/import").statusCode()).isIn(302, 401);
        assertThat(anon.get("/district/onboarding/handoff").statusCode()).isIn(302, 401);

        // 2. Teacher gets 403 Forbidden on all onboarding routes
        Browser teacher = signedIn("teacher@onb.test");
        assertThat(teacher.get("/district/onboarding").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/district/onboarding/import").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/district/onboarding/handoff").statusCode()).isEqualTo(403);

        // 3. District Admin gets 200 with strict no-store headers and clean HTML
        Browser admin = signedIn("admin@onb.test");
        HttpResponse<String> launchpad = admin.get("/district/onboarding");
        assertThat(launchpad.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(launchpad);
        assertRenderedHtmlHygiene(launchpad.body());
        assertThat(launchpad.body())
                .contains("District Onboarding")
                .contains("Launch Progress")
                .contains("Critical Blockers")
                .contains("/district/onboarding/import")
                .contains("/district/onboarding/handoff");

        HttpResponse<String> hub = admin.get("/district/onboarding/import");
        assertThat(hub.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(hub);
        assertRenderedHtmlHygiene(hub.body());
        assertThat(hub.body())
                .contains("OneRoster 1.1/1.2 CSV Zip")
                .contains("Michigan CEPI MSDS XML")
                .contains("Flexible Legacy CSV")
                .contains("Saved Regional Mapping Profiles");

        HttpResponse<String> handoff = admin.get("/district/onboarding/handoff");
        assertThat(handoff.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(handoff);
        assertRenderedHtmlHygiene(handoff.body());
        assertThat(handoff.body())
                .contains("District Handoff Summary")
                .contains("data-print-now")
                .contains("/js/printing_preview.js");

        // 4. CSRF enforced on all state-changing POSTs
        assertThat(admin.post("/district/onboarding/plan", Map.of("implementationLead", "No CSRF")).statusCode())
                .isEqualTo(403);
        assertThat(admin.post("/district/onboarding/sandbox/load", Map.of()).statusCode())
                .isEqualTo(403);

        // 5. Shell navigation wiring & moduleHref checks
        ShellNavigation.NavigationView baseline = ShellNavigation.baseline();
        ShellNavigation.NavArea districtArea = baseline.areas().stream()
                .filter(a -> "district".equals(a.id()))
                .findFirst()
                .orElseThrow();
        assertThat(districtArea.settings()).extracting(ShellNavigation.NavLink::href)
                .contains("/district/onboarding");
        assertThat(districtArea.utilities()).extracting(ShellNavigation.NavLink::href)
                .contains("/district/onboarding/import");
        assertThat(UiShellContext.moduleHref("District Onboarding")).isEqualTo("/district/onboarding");
        assertThat(UiShellContext.moduleHref("Legacy Data Import")).isEqualTo("/district/onboarding/import");
    }

    @Test
    @Order(3)
    void sandboxLoadClearPlanAndPrintableHandoffWorkEndToEnd() throws Exception {
        Browser admin = signedIn("admin@onb.test");

        HttpResponse<String> initial = admin.get("/district/onboarding");
        assertThat(initial.statusCode()).isEqualTo(200);
        assertThat(initial.body()).contains("Try Sandbox Mode");
        String csrf = extractCsrf(initial.body());

        // Load Sandbox sample data
        HttpResponse<String> loadResp = admin.post("/district/onboarding/sandbox/load", Map.of("_csrf", csrf));
        assertThat(loadResp.statusCode()).isEqualTo(303);
        assertThat(loadResp.headers().firstValue("Location")).hasValue("/district/onboarding?notice=sandbox_loaded");

        HttpResponse<String> inSandbox = admin.get("/district/onboarding");
        assertThat(inSandbox.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(inSandbox.body());
        assertThat(inSandbox.body())
                .contains("Sandbox Mode Active")
                .contains("Clear Sample Data &amp; Start Real Import");

        // Clear Sandbox sample data
        HttpResponse<String> clearResp = admin.post("/district/onboarding/sandbox/clear",
                Map.of("_csrf", extractCsrf(inSandbox.body())));
        assertThat(clearResp.statusCode()).isEqualTo(303);
        assertThat(clearResp.headers().firstValue("Location")).hasValue("/district/onboarding?notice=sandbox_cleared");

        HttpResponse<String> afterClear = admin.get("/district/onboarding");
        assertThat(afterClear.statusCode()).isEqualTo(200);
        assertThat(afterClear.body()).contains("Try Sandbox Mode");

        // Save Implementation Plan & Handoff Notes
        HttpResponse<String> planResp = admin.post("/district/onboarding/plan", Map.of(
                "_csrf", extractCsrf(afterClear.body()),
                "targetGoLiveDate", "2026-08-24",
                "implementationLead", "Jordan Rivera",
                "handoffNotes", "Cutover scheduled after final Friday roster verification."));
        assertThat(planResp.statusCode()).isEqualTo(303);
        assertThat(planResp.headers().firstValue("Location")).hasValue("/district/onboarding?notice=plan_saved");

        // Printable Handoff Sheet reflects plan, counts, and Day-1 links
        HttpResponse<String> handoff = admin.get("/district/onboarding/handoff");
        assertThat(handoff.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(handoff);
        assertRenderedHtmlHygiene(handoff.body());
        assertThat(handoff.body())
                .contains("Oakridge Public Schools")
                .contains("2026-08-24")
                .contains("Jordan Rivera")
                .contains("Cutover scheduled after final Friday roster verification.")
                .contains("/printing?tab=first-day")
                .contains("/portals/invitations")
                .contains("data-print-now");
    }

    @Test
    @Order(4)
    void oneRosterZipFlexibleCsvWithProfileExportAndMsdsXmlWorkEndToEnd() throws Exception {
        Browser admin = signedIn("admin@onb.test");
        HttpResponse<String> hubPage = admin.get("/district/onboarding/import");
        assertThat(hubPage.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(hubPage.body());

        // 1. Download CSV Template
        HttpResponse<String> templateResp = admin.get("/district/onboarding/import/templates/csv_students.csv");
        assertThat(templateResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(templateResp);
        assertThat(templateResp.headers().firstValue("Content-Type").orElse("")).contains("text/csv");
        assertThat(templateResp.body()).isNotBlank();

        // 2. OneRoster 1.1/1.2 CSV Zip upload -> Dry-Run Review -> Commit
        byte[] oneRosterZip = buildSampleOneRosterZip();
        HttpResponse<String> zipUpload = admin.postMultipart(
                "/district/onboarding/import/upload",
                Map.of("_csrf", csrf, "kind", ImportKind.ONEROSTER_ZIP.dbValue()),
                "file",
                "oakridge-oneroster.zip",
                "application/zip",
                oneRosterZip);
        assertThat(zipUpload.statusCode()).isEqualTo(303);
        String zipLocation = zipUpload.headers().firstValue("Location").orElseThrow();
        assertThat(zipLocation).contains("/district/onboarding/import/").contains("/review");
        long zipJobId = extractJobIdFromPath(zipLocation);

        HttpResponse<String> zipReview = admin.get("/district/onboarding/import/" + zipJobId + "/review");
        assertThat(zipReview.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(zipReview);
        assertRenderedHtmlHygiene(zipReview.body());
        assertThat(zipReview.body()).contains("Will Create").contains("Commit Valid Rows");

        HttpResponse<String> zipCommit = admin.post(
                "/district/onboarding/import/" + zipJobId + "/commit",
                Map.of("_csrf", extractCsrf(zipReview.body())));
        assertThat(zipCommit.statusCode()).isEqualTo(303);
        HttpResponse<String> zipAfterCommit = admin.get("/district/onboarding/import/" + zipJobId + "/review");
        assertThat(zipAfterCommit.statusCode()).isEqualTo(200);
        assertThat(zipAfterCommit.body()).contains("Committed");

        // 3. Flexible CSV upload -> Interactive Column Mapping -> Profile Save & JSON Export -> Commit
        String csvContent = "ExtStudentID,GivenName,FamilyName,DOB,GradeCode,BuildingCode,StateUIC\n"
                + "CSV-9001,Elena,Morales,2012-03-14,09,05101,9940100901\n"
                + "CSV-9002,Devon,Brooks,2011-11-02,10,05101,9940100902\n";
        HttpResponse<String> csvUpload = admin.postMultipart(
                "/district/onboarding/import/upload",
                Map.of("_csrf", extractCsrf(zipAfterCommit.body()), "kind", ImportKind.CSV_STUDENTS.dbValue()),
                "file",
                "custom-students.csv",
                "text/csv",
                csvContent.getBytes(StandardCharsets.UTF_8));
        assertThat(csvUpload.statusCode()).isEqualTo(303);
        String mapLocation = csvUpload.headers().firstValue("Location").orElseThrow();
        assertThat(mapLocation).endsWith("/map");
        long csvJobId = extractJobIdFromPath(mapLocation);

        HttpResponse<String> mapPage = admin.get(mapLocation);
        assertThat(mapPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(mapPage);
        assertRenderedHtmlHygiene(mapPage.body());
        assertThat(mapPage.body())
                .contains("onb-map-grid")
                .contains("onb-map-row")
                .contains("ExtStudentID")
                .contains("Elena");

        // Build column mapping using the live TargetField keys for CSV_STUDENTS
        List<TargetField> studentFields = importService.targetFieldsFor(ImportKind.CSV_STUDENTS);
        Map<String, String> mapForm = new LinkedHashMap<>();
        mapForm.put("_csrf", extractCsrf(mapPage.body()));
        mapForm.put("saveProfileName", "County Student Export");
        List<String> csvHeaders = List.of("ExtStudentID", "GivenName", "FamilyName", "DOB", "GradeCode", "BuildingCode", "StateUIC");
        for (int i = 0; i < csvHeaders.size(); i++) {
            String h = csvHeaders.get(i);
            mapForm.put("hdr_" + i, h);
            mapForm.put("col_" + i, matchTargetFieldKey(studentFields, h));
        }

        HttpResponse<String> mapSubmit = admin.post(mapLocation, mapForm);
        assertThat(mapSubmit.statusCode()).isEqualTo(303);
        String csvReviewLocation = mapSubmit.headers().firstValue("Location").orElseThrow();
        assertThat(csvReviewLocation).contains("/district/onboarding/import/" + csvJobId + "/review");

        HttpResponse<String> csvReview = admin.get("/district/onboarding/import/" + csvJobId + "/review");
        assertThat(csvReview.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(csvReview.body());
        assertThat(csvReview.body()).contains("Commit Valid Rows");

        // Export saved mapping profile JSON from Import Hub
        HttpResponse<String> hubWithProfile = admin.get("/district/onboarding/import");
        assertThat(hubWithProfile.statusCode()).isEqualTo(200);
        assertThat(hubWithProfile.body()).contains("County Student Export");
        Matcher profLink = Pattern.compile("/district/onboarding/profiles/(\\d+)\\.json").matcher(hubWithProfile.body());
        assertThat(profLink.find()).as("Export JSON profile link present").isTrue();
        HttpResponse<String> profileJson = admin.get(profLink.group(0));
        assertThat(profileJson.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(profileJson);
        assertThat(profileJson.headers().firstValue("Content-Type").orElse("")).contains("application/json");
        assertThat(profileJson.body()).contains("County Student Export");

        // Commit Flexible CSV job
        HttpResponse<String> csvCommit = admin.post(
                "/district/onboarding/import/" + csvJobId + "/commit",
                Map.of("_csrf", extractCsrf(csvReview.body())));
        assertThat(csvCommit.statusCode()).isEqualTo(303);
        HttpResponse<String> csvAfterCommit = admin.get("/district/onboarding/import/" + csvJobId + "/review");
        assertThat(csvAfterCommit.statusCode()).isEqualTo(200);
        assertThat(csvAfterCommit.body()).contains("Committed");

        // 4. Michigan CEPI MSDS XML import -> Dry-Run -> Commit
        String msdsXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <StudentRecordMaintenanceGroup>
                  <StudentRecordMaintenance>
                    <SubmittingEntity>
                      <SubmittingEntityTypeCode>D</SubmittingEntityTypeCode>
                      <SubmittingEntityCode>82010</SubmittingEntityCode>
                    </SubmittingEntity>
                    <PersonalCore>
                      <UIC>9940550011</UIC>
                      <LastName>Haddad</LastName>
                      <FirstName>Nadia</FirstName>
                      <DateOfBirth>2011-05-19</DateOfBirth>
                      <Gender>F</Gender>
                    </PersonalCore>
                    <SchoolDemographics>
                      <OperatingISDESANumber>82</OperatingISDESANumber>
                      <OperatingDistrictNumber>82010</OperatingDistrictNumber>
                      <SchoolFacilityNumber>05101</SchoolFacilityNumber>
                      <StudentIdNumber>MSDS-501</StudentIdNumber>
                      <GradeOrSetting>10</GradeOrSetting>
                    </SchoolDemographics>
                  </StudentRecordMaintenance>
                </StudentRecordMaintenanceGroup>
                """;
        HttpResponse<String> xmlUpload = admin.postMultipart(
                "/district/onboarding/import/upload",
                Map.of("_csrf", extractCsrf(csvAfterCommit.body()), "kind", ImportKind.MSDS_XML.dbValue()),
                "file",
                "oakridge-msds.xml",
                "application/xml",
                msdsXml.getBytes(StandardCharsets.UTF_8));
        assertThat(xmlUpload.statusCode()).isEqualTo(303);
        String xmlLocation = xmlUpload.headers().firstValue("Location").orElseThrow();
        assertThat(xmlLocation).contains("/review");
        long xmlJobId = extractJobIdFromPath(xmlLocation);

        HttpResponse<String> xmlReview = admin.get("/district/onboarding/import/" + xmlJobId + "/review");
        assertThat(xmlReview.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(xmlReview);
        assertRenderedHtmlHygiene(xmlReview.body());

        HttpResponse<String> xmlCommit = admin.post(
                "/district/onboarding/import/" + xmlJobId + "/commit",
                Map.of("_csrf", extractCsrf(xmlReview.body())));
        assertThat(xmlCommit.statusCode()).isEqualTo(303);
        HttpResponse<String> xmlAfterCommit = admin.get("/district/onboarding/import/" + xmlJobId + "/review");
        assertThat(xmlAfterCommit.statusCode()).isEqualTo(200);
        assertThat(xmlAfterCommit.body()).contains("Committed");
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static String matchTargetFieldKey(List<TargetField> fields, String csvHeader) {
        String h = csvHeader.toLowerCase(Locale.ROOT);
        for (TargetField f : fields) {
            String k = f.key().toLowerCase(Locale.ROOT);
            if (h.contains("extstudentid") && (k.contains("sis") || k.contains("local") || k.equals("student_id"))) {
                return f.key();
            }
            if (h.contains("givenname") && k.contains("first")) {
                return f.key();
            }
            if (h.contains("familyname") && k.contains("last")) {
                return f.key();
            }
            if (h.contains("dob") && (k.contains("birth") || k.contains("dob"))) {
                return f.key();
            }
            if (h.contains("grade") && k.contains("grade")) {
                return f.key();
            }
            if (h.contains("building") && (k.contains("school") || k.contains("building"))) {
                return f.key();
            }
            if (h.contains("uic") && (k.contains("uic") || k.contains("state"))) {
                return f.key();
            }
        }
        return "";
    }

    private static byte[] buildSampleOneRosterZip() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            writeZipEntry(zos, "orgs.csv",
                    "sourcedId,status,dateLastModified,name,type,identifier,parentSourcedId\n"
                            + "org-dist-1,active,2026-08-01,Oakridge Public Schools,district,82010,\n"
                            + "org-sch-1,active,2026-08-01,Oakridge High,school,05101,org-dist-1\n");
            writeZipEntry(zos, "academicSessions.csv",
                    "sourcedId,status,dateLastModified,title,type,startDate,endDate,parentSourcedId,schoolYear\n"
                            + "yr-2026,active,2026-08-01,2026-27,schoolYear,2026-08-25,2027-06-12,,2027\n"
                            + "term-f1,active,2026-08-01,Fall Semester,semester,2026-08-25,2027-01-22,yr-2026,2027\n");
            writeZipEntry(zos, "users.csv",
                    "sourcedId,status,dateLastModified,enabledUser,orgSourcedIds,role,username,userIds,givenName,familyName,middleName,identifier,email,sms,phone,agentSourcedIds,grades,password\n"
                            + "usr-t1,active,2026-08-01,true,org-sch-1,teacher,t.patel,,Priya,Patel,,T-101,priya.patel@onb.test,,,,, \n"
                            + "usr-s1,active,2026-08-01,true,org-sch-1,student,s.lin,,Maya,Lin,,OR-1001,maya.lin@onb.test,,,,09,\n");
            writeZipEntry(zos, "courses.csv",
                    "sourcedId,status,dateLastModified,schoolYearSourcedId,title,courseCode,grades,orgSourcedId,subjects,subjectCodes\n"
                            + "crs-1,active,2026-08-01,yr-2026,Algebra I,MATH-101,09,org-sch-1,Mathematics,\n");
            writeZipEntry(zos, "classes.csv",
                    "sourcedId,status,dateLastModified,title,grades,courseSourcedId,classCode,classType,location,schoolSourcedId,termSourcedIds,subjects,subjectCodes,periods\n"
                            + "cls-1,active,2026-08-01,Algebra I Sec 01,09,crs-1,01,scheduled,Room 204,org-sch-1,term-f1,Mathematics,,1\n");
            writeZipEntry(zos, "enrollments.csv",
                    "sourcedId,status,dateLastModified,classSourcedId,schoolSourcedId,userSourcedId,role,primary,beginDate,endDate\n"
                            + "enr-t1,active,2026-08-01,cls-1,org-sch-1,usr-t1,teacher,true,2026-08-25,2027-01-22\n"
                            + "enr-s1,active,2026-08-01,cls-1,org-sch-1,usr-s1,student,false,2026-08-25,2027-01-22\n");
        }
        return baos.toByteArray();
    }

    private static void writeZipEntry(ZipOutputStream zos, String name, String content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    private static long extractJobIdFromPath(String location) {
        Matcher m = Pattern.compile("/district/onboarding/import/(\\d+)/").matcher(location);
        assertThat(m.find()).as("Job ID in redirect location '%s'", location).isTrue();
        return Long.parseLong(m.group(1));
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
                .doesNotContain("007278")
                .doesNotContain("--ui-teal")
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

        HttpResponse<String> postMultipart(
                String path,
                Map<String, String> fields,
                String fileFieldName,
                String fileName,
                String contentType,
                byte[] fileBytes) throws Exception {
            String boundary = "----HydrogenBoundary" + System.nanoTime();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (var entry : fields.entrySet()) {
                out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(("Content-Disposition: form-data; name=\"" + entry.getKey() + "\"\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                out.write("\r\n".getBytes(StandardCharsets.UTF_8));
            }
            out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Disposition: form-data; name=\"" + fileFieldName + "\"; filename=\"" + fileName + "\"\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(fileBytes);
            out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()));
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
    @ComponentScan(basePackages = "org.hydrogen.domain.onboarding")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        DistrictOnboardingController.class,
        LegacyImportController.class,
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
