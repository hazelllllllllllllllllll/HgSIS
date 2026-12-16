package org.hydrogen.web.cepi;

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
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiDashboardSnapshot;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CollectionRunDetail;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.ValidationIssueView;
import org.hydrogen.domain.cepi.CepiWorkbenchService;
import org.hydrogen.domain.home.HomeReachService;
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
 * tests for Michigan CEPI State Reporting Workbench Track A2:
 * <ul>
 *   <li>{@link AccessLogRouteSweep}, RBAC (teacher 403, district_admin 200), CSRF enforcement,
 *       no-store headers, and FERPA {@code dbo.access_log_entries} recording;</li>
 *   <li>EEM entity sync from district buildings and manual upsert;</li>
 *   <li>Generating {@code fall_general}, {@code tsdl}, and {@code rep} collection runs, resolving
 *       validation findings, downloading SHA-256 verified XML, and certifying a clean run;</li>
 *   <li>UIC missing scan, request CSV export, and matched UIC CSV import;</li>
 *   <li>Section 25e mid-year transfer claim creation and status transitions;</li>
 *   <li>Strict CSP, zero raw hex, zero disallowed hues, zero visible {@code <td>} inputs, icon
 *       verification, PII-free {@code <title>}, {@code data-pii-blur}, and copy-hygiene enforcement.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = CepiWorkbenchWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class CepiWorkbenchWebTest {

    private static final String HOST = "cepi-web.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "hydrogen-cepi-workbench-test-key".getBytes(StandardCharsets.UTF_8));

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
    private static final Pattern TITLE_TAG = Pattern.compile("<title>(.*?)</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final ConcurrentHashMap<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static TenantDescriptor tenant;
    private static DataSource districtDs;
    private static long adminUserId;
    private static long studentOneId;
    private static long schoolId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    CepiWorkbenchService cepiService;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void setUpDatabase() throws Exception {
        dbName = SharedSqlServer.createDatabase("cepi_web");
        dbOpsName = SharedSqlServer.createDatabase("cepi_web_ops");
        tenant = new TenantDescriptor(
                "oakridge-mi",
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

        districtDs = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient db = JdbcClient.create(districtDs);

        db.sql("INSERT INTO dbo.districts (slug, name, state_district_code) VALUES (N'oakridge-mi', N'Oakridge Public Schools', N'82140')")
                .update();
        long distId = db.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC").query(Long.class).single();
        db.sql("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (?, N'Oakridge High School', N'05400')")
                .param(distId).update();
        schoolId = db.sql("SELECT TOP (1) id FROM dbo.schools ORDER BY id ASC").query(Long.class).single();
        db.sql("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)")
                .update();
        long syId = db.sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY id ASC").query(Long.class).single();

        adminUserId = seedUser(db, "admin@cepi.test", "Jordan Admin", "district_admin", null, "900001");
        seedUser(db, "registrar@cepi.test", "Riley Registrar", "registrar", schoolId, "900003");
        seedUser(db, "teacher@cepi.test", "Alex Teacher", "teacher", schoolId, "900002");
        db.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1").update();

        // Student 1: complete student with valid 10-digit UIC
        db.sql("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, birth_date, gender, status) "
                        + "VALUES (?, N'ST-CEPI-001', N'1000000001', N'1000000001', N'Maya', N'Patel', N'10', '2011-04-12', N'F', N'active')")
                .param(schoolId).update();
        studentOneId = db.sql("SELECT id FROM dbo.students WHERE sis_id = N'ST-CEPI-001'").query(Long.class).single();
        db.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, end_date, status) "
                        + "VALUES (?, ?, ?, N'10', '2026-08-25', NULL, N'active')")
                .params(studentOneId, schoolId, syId).update();

        // Student 2: missing UIC initially to exercise validation issue + UIC scan/export/import flow
        db.sql("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, birth_date, gender, status) "
                        + "VALUES (?, N'ST-CEPI-002', NULL, NULL, N'Liam', N'Brooks', N'09', '2012-08-19', N'M', N'active')")
                .param(schoolId).update();
        long studentTwoId = db.sql("SELECT id FROM dbo.students WHERE sis_id = N'ST-CEPI-002'").query(Long.class).single();
        db.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, end_date, status) "
                        + "VALUES (?, ?, ?, N'09', '2026-08-25', NULL, N'active')")
                .params(studentTwoId, schoolId, syId).update();
    }

    private static long seedUser(
            JdbcClient db,
            String email,
            String name,
            String roleKey,
            Long assignedSchoolId,
            String stateStaffId) {
        db.sql("INSERT INTO dbo.users (email, display_name, status, state_staff_id) VALUES (?, ?, N'active', ?)")
                .params(email, name, stateStaffId).update();
        long uid = db.sql("SELECT id FROM dbo.users WHERE email = ?").param(email).query(Long.class).single();
        long rid = db.sql("SELECT id FROM dbo.roles WHERE role_key = ?").param(roleKey).query(Long.class).single();
        if (assignedSchoolId == null) {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(uid, rid).update();
        } else {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                    .params(uid, rid, assignedSchoolId).update();
        }
        db.sql("INSERT INTO dbo.auth_identities (user_id, provider, email) VALUES (?, N'email_otp', ?)")
                .params(uid, email).update();
        return uid;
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

        Path cssPath = Path.of("src/main/resources/static/css/cepi_workbench.css");
        String css = Files.readString(cssPath, StandardCharsets.UTF_8);
        String cssLower = css.toLowerCase(Locale.ROOT);
        assertThat(RAW_HEX_COLOR.matcher(css).find())
                .as("cepi_workbench.css must contain ZERO raw hex colors")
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
        assertNoBannedWords("cepi_workbench.css", css);

        Path controllerPath = Path.of("src/main/java/org/hydrogen/web/cepi/CepiWorkbenchController.java");
        assertNoBannedWords("CepiWorkbenchController.java", Files.readString(controllerPath, StandardCharsets.UTF_8));

        String iconsCss = Files.readString(Path.of("src/main/resources/static/css/ui/icons.css"), StandardCharsets.UTF_8);
        List<String> templateNames = List.of(
                "pivots.jte",
                "index.jte",
                "uic.jte",
                "section25e.jte",
                "eem.jte");
        for (String name : templateNames) {
            Path jtePath = Path.of("src/main/jte/cepi", name);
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
    void rbacCsrfHeadersAndFerpaAuditEnforced() throws Exception {
        // 1. Unauthenticated access denied
        Browser anon = new Browser();
        assertThat(anon.get("/state-reporting/cepi").statusCode()).isIn(302, 401);
        assertThat(anon.get("/state-reporting/cepi/uic").statusCode()).isIn(302, 401);
        assertThat(anon.get("/state-reporting/cepi/uic/export.csv").statusCode()).isIn(302, 401);
        assertThat(anon.get("/state-reporting/cepi/section-25e").statusCode()).isIn(302, 401);
        assertThat(anon.get("/state-reporting/cepi/eem").statusCode()).isIn(302, 401);

        // 2. Teacher gets 403 Forbidden on all CEPI routes
        Browser teacher = signedIn("teacher@cepi.test");
        assertThat(teacher.get("/state-reporting/cepi").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/state-reporting/cepi/uic").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/state-reporting/cepi/uic/export.csv").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/state-reporting/cepi/section-25e").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/state-reporting/cepi/eem").statusCode()).isEqualTo(403);

        // 3. District Admin gets 200 with strict no-store headers and clean HTML
        Browser admin = signedIn("admin@cepi.test");
        HttpResponse<String> indexResp = admin.get("/state-reporting/cepi");
        assertThat(indexResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(indexResp);
        assertRenderedHtmlHygiene(indexResp.body());
        assertThat(indexResp.body())
                .contains("Michigan CEPI State Reporting Workbench")
                .contains("Collection Runs")
                .contains("Certified Runs")
                .contains("Open Validation Errors")
                .contains("Missing UICs / Sec 25e")
                .contains("/state-reporting/cepi/uic")
                .contains("/state-reporting/cepi/section-25e")
                .contains("/state-reporting/cepi/eem");

        HttpResponse<String> uicResp = admin.get("/state-reporting/cepi/uic");
        assertThat(uicResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(uicResp);
        assertRenderedHtmlHygiene(uicResp.body());
        assertThat(uicResp.body())
                .contains("UIC Resolution Queue")
                .contains("data-no-boost");

        HttpResponse<String> sec25eResp = admin.get("/state-reporting/cepi/section-25e");
        assertThat(sec25eResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(sec25eResp);
        assertRenderedHtmlHygiene(sec25eResp.body());
        assertThat(sec25eResp.body())
                .contains("Section 25e Mid-Year Transfer Claims")
                .contains("data-student-picker");

        HttpResponse<String> eemResp = admin.get("/state-reporting/cepi/eem");
        assertThat(eemResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(eemResp);
        assertRenderedHtmlHygiene(eemResp.body());
        assertThat(eemResp.body()).contains("Educational Entity Master (EEM) Catalog");

        // 4. CSRF enforced on state-changing POSTs
        assertThat(admin.post("/state-reporting/cepi/runs", Map.of("collectionType", "fall_general")).statusCode())
                .isEqualTo(403);
        assertThat(admin.post("/state-reporting/cepi/uic/scan", Map.of()).statusCode())
                .isEqualTo(403);
        assertThat(admin.post("/state-reporting/cepi/eem/sync-schools", Map.of()).statusCode())
                .isEqualTo(403);
        assertThat(admin.post("/state-reporting/cepi/section-25e", Map.of("studentId", String.valueOf(studentOneId))).statusCode())
                .isEqualTo(403);

        // 5. FERPA access_log_entries recorded for cepi_state_reporting
        long auditCount = JdbcClient.create(districtDs)
                .sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'cepi_state_reporting'")
                .query(Long.class)
                .single();
        assertThat(auditCount).isGreaterThanOrEqualTo(4L);
    }

    @Test
    @Order(3)
    void eemSyncUpsertUicWorkflowRunsResolveXmlCertifyAndSection25eEndToEnd() throws Exception {
        Browser admin = signedIn("admin@cepi.test");

        // 1. EEM sync from district buildings + manual upsert
        HttpResponse<String> eemPage = admin.get("/state-reporting/cepi/eem");
        assertThat(eemPage.statusCode()).isEqualTo(200);
        HttpResponse<String> syncEem = admin.post(
                "/state-reporting/cepi/eem/sync-schools",
                Map.of("_csrf", extractCsrf(eemPage.body())));
        assertThat(syncEem.statusCode()).isEqualTo(303);
        String syncLoc = syncEem.headers().firstValue("Location").orElseThrow();
        assertThat(syncLoc).startsWith("/state-reporting/cepi/eem?notice=eem_synced");

        HttpResponse<String> eemAfterSync = admin.get(syncLoc);
        assertThat(eemAfterSync.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(eemAfterSync.body());
        assertThat(eemAfterSync.body())
                .contains("data-toast")
                .contains("05400");

        Map<String, String> eemUpsertForm = new LinkedHashMap<>();
        eemUpsertForm.put("_csrf", extractCsrf(eemAfterSync.body()));
        eemUpsertForm.put("entityCode", "05499");
        eemUpsertForm.put("entityName", "Oakridge Career Academy");
        eemUpsertForm.put("entityType", "school_building");
        eemUpsertForm.put("parentDistrictCode", "82140");
        eemUpsertForm.put("schoolId", String.valueOf(schoolId));
        eemUpsertForm.put("gradeRange", "09-12");
        eemUpsertForm.put("active", "true");
        HttpResponse<String> upsertEem = admin.post("/state-reporting/cepi/eem", eemUpsertForm);
        assertThat(upsertEem.statusCode()).isEqualTo(303);
        assertThat(upsertEem.headers().firstValue("Location")).hasValue("/state-reporting/cepi/eem?notice=eem_saved");

        HttpResponse<String> eemAfterUpsert = admin.get("/state-reporting/cepi/eem?notice=eem_saved");
        assertThat(eemAfterUpsert.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(eemAfterUpsert.body());
        assertThat(eemAfterUpsert.body())
                .contains("05499")
                .contains("Oakridge Career Academy");

        // 2. Generate initial Fall General run (Student 2 still lacks UIC -> produces validation issue)
        HttpResponse<String> indexPage = admin.get("/state-reporting/cepi");
        assertThat(indexPage.statusCode()).isEqualTo(200);
        HttpResponse<String> genFallInitial = admin.post(
                "/state-reporting/cepi/runs",
                Map.of(
                        "_csrf", extractCsrf(indexPage.body()),
                        "collectionType", "fall_general",
                        "notes", "Initial Fall MSDS pre-flight check"));
        assertThat(genFallInitial.statusCode()).isEqualTo(303);
        String fallInitialLoc = genFallInitial.headers().firstValue("Location").orElseThrow();
        assertThat(fallInitialLoc).startsWith("/state-reporting/cepi?runId=").contains("notice=run_generated");
        long initialFallRunId = extractRunIdFromLocation(fallInitialLoc);

        HttpResponse<String> fallInitialView = admin.get(fallInitialLoc);
        assertThat(fallInitialView.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(fallInitialView);
        assertRenderedHtmlHygiene(fallInitialView.body());
        assertThat(fallInitialView.body())
                .contains("data-toast")
                .contains("SHA-256")
                .contains("/state-reporting/cepi/runs/" + initialFallRunId + "/xml");

        // P1-09: Verify ERROR-severity findings CANNOT be manually resolved via POST .../resolve
        CepiDashboardSnapshot initialSnap = cepiService.loadDashboard(districtDs, adminUserId, initialFallRunId);
        CollectionRunDetail initialDetail = initialSnap.selectedRun();
        assertThat(initialDetail).isNotNull();
        Optional<ValidationIssueView> errorIssue = initialDetail.issues().stream()
                .filter(i -> !i.resolved() && "error".equalsIgnoreCase(i.severity()))
                .findFirst();
        assertThat(errorIssue).isPresent();
        HttpResponse<String> resolveErrorResp = admin.post(
                "/state-reporting/cepi/runs/" + initialFallRunId + "/issues/" + errorIssue.get().id() + "/resolve",
                Map.of(
                        "_csrf", extractCsrf(fallInitialView.body()),
                        "reason", "Attempted manual error override"));
        assertThat(resolveErrorResp.statusCode()).isEqualTo(303);
        assertThat(resolveErrorResp.headers().firstValue("Location").orElse(""))
                .startsWith("/state-reporting/cepi?runId=" + initialFallRunId + "&error=");

        // 3. UIC scan -> export CSV -> import matched UIC for Student 2
        HttpResponse<String> uicPage = admin.get("/state-reporting/cepi/uic");
        assertThat(uicPage.statusCode()).isEqualTo(200);
        HttpResponse<String> scanResp = admin.post(
                "/state-reporting/cepi/uic/scan",
                Map.of("_csrf", extractCsrf(uicPage.body())));
        assertThat(scanResp.statusCode()).isEqualTo(303);
        String scanLoc = scanResp.headers().firstValue("Location").orElseThrow();
        assertThat(scanLoc).startsWith("/state-reporting/cepi/uic?notice=uic_scanned");

        HttpResponse<String> uicAfterScan = admin.get(scanLoc);
        assertThat(uicAfterScan.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(uicAfterScan.body());
        assertThat(uicAfterScan.body())
                .contains("ST-CEPI-002")
                .contains("data-pii-blur");

        HttpResponse<String> uicCsv = admin.get("/state-reporting/cepi/uic/export.csv");
        assertThat(uicCsv.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(uicCsv);
        assertThat(uicCsv.headers().firstValue("Content-Type").orElse("")).contains("text/csv");
        assertThat(uicCsv.headers().firstValue("Content-Disposition").orElse("")).contains("cepi-uic-request.csv");
        assertThat(uicCsv.body()).contains("ST-CEPI-002");

        HttpResponse<String> importResp = admin.post(
                "/state-reporting/cepi/uic/import",
                Map.of(
                        "_csrf", extractCsrf(uicAfterScan.body()),
                        "csvText", "local_id,uic\nST-CEPI-002,1000000002\n"));
        assertThat(importResp.statusCode()).isEqualTo(303);
        String importLoc = importResp.headers().firstValue("Location").orElseThrow();
        assertThat(importLoc).startsWith("/state-reporting/cepi/uic?notice=uic_imported&matched=");

        HttpResponse<String> uicAfterImport = admin.get(importLoc);
        assertThat(uicAfterImport.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(uicAfterImport.body());
        assertThat(uicAfterImport.body())
                .contains("data-toast")
                .contains("1000000002");

        // 4. Generate clean fall_general + tsdl + rep runs, download verified XML, and certify a clean run
        HttpResponse<String> freshIndex = admin.get("/state-reporting/cepi");
        String csrf = extractCsrf(freshIndex.body());

        HttpResponse<String> genFallClean = admin.post(
                "/state-reporting/cepi/runs",
                Map.of("_csrf", csrf, "collectionType", "fall_general", "notes", "Clean Fall General after UIC import"));
        assertThat(genFallClean.statusCode()).isEqualTo(303);
        long cleanFallRunId = extractRunIdFromLocation(genFallClean.headers().firstValue("Location").orElseThrow());

        HttpResponse<String> genTsdl = admin.post(
                "/state-reporting/cepi/runs",
                Map.of("_csrf", csrf, "collectionType", "tsdl", "notes", "TSDL submission check"));
        assertThat(genTsdl.statusCode()).isEqualTo(303);
        long tsdlRunId = extractRunIdFromLocation(genTsdl.headers().firstValue("Location").orElseThrow());

        HttpResponse<String> genRep = admin.post(
                "/state-reporting/cepi/runs",
                Map.of("_csrf", csrf, "collectionType", "rep", "notes", "REP personnel submission check"));
        assertThat(genRep.statusCode()).isEqualTo(303);
        long repRunId = extractRunIdFromLocation(genRep.headers().firstValue("Location").orElseThrow());

        // Download verified XML for fall_general, tsdl, and rep (district_admin allowed; registrar DENIED 403!)
        Browser registrar = signedIn("registrar@cepi.test");
        for (long runId : List.of(cleanFallRunId, tsdlRunId, repRunId)) {
            HttpResponse<String> xmlResp = admin.get("/state-reporting/cepi/runs/" + runId + "/xml");
            assertThat(xmlResp.statusCode()).isEqualTo(200);
            assertNoStoreHeaders(xmlResp);
            assertThat(xmlResp.headers().firstValue("Content-Type").orElse("")).contains("application/xml");
            assertThat(xmlResp.headers().firstValue("Content-Disposition").orElse("")).contains("attachment");
            assertThat(xmlResp.headers().firstValue("X-Content-SHA256").orElse("")).isNotBlank();
            assertThat(xmlResp.body()).contains("<");
            if (runId == cleanFallRunId) {
                assertThat(xmlResp.body())
                        .contains("<FallGeneralCollectionGroup")
                        .contains("<StudentResidency>14</StudentResidency>");
            } else if (runId == tsdlRunId) {
                assertThat(xmlResp.body()).contains("<TSDLGroup");
            }

            HttpResponse<String> registrarXml = registrar.get("/state-reporting/cepi/runs/" + runId + "/xml");
            assertThat(registrarXml.statusCode()).isEqualTo(403);
            assertNoStoreHeaders(registrarXml);
        }

        // Certify a clean run (preferring cleanFallRunId if 0 open errors, otherwise tsdl/rep)
        long certifiableRunId = cleanFallRunId;
        for (long candidate : List.of(cleanFallRunId, tsdlRunId, repRunId)) {
            CepiDashboardSnapshot snap = cepiService.loadDashboard(districtDs, adminUserId, candidate);
            if (snap.selectedRun() != null && snap.selectedRun().run().openErrorCount() == 0) {
                certifiableRunId = candidate;
                break;
            }
        }
        HttpResponse<String> preCertView = admin.get("/state-reporting/cepi?runId=" + certifiableRunId);
        assertThat(preCertView.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(preCertView.body());

        HttpResponse<String> certResp = admin.post(
                "/state-reporting/cepi/runs/" + certifiableRunId + "/certify",
                Map.of("_csrf", extractCsrf(preCertView.body())));
        assertThat(certResp.statusCode()).isEqualTo(303);
        assertThat(certResp.headers().firstValue("Location"))
                .hasValue("/state-reporting/cepi?runId=" + certifiableRunId + "&notice=run_certified");

        HttpResponse<String> postCertView = admin.get("/state-reporting/cepi?runId=" + certifiableRunId + "&notice=run_certified");
        assertThat(postCertView.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(postCertView.body());
        assertThat(postCertView.body())
                .contains("data-toast")
                .contains("Certified");

        // 5. Section 25e claim create + status update
        HttpResponse<String> sec25ePage = admin.get("/state-reporting/cepi/section-25e");
        assertThat(sec25ePage.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(sec25ePage.body());
        assertThat(sec25ePage.body())
                .contains("data-student-picker")
                .contains("ST-CEPI-001");

        Map<String, String> sec25eForm = new LinkedHashMap<>();
        sec25eForm.put("_csrf", extractCsrf(sec25ePage.body()));
        sec25eForm.put("studentId", String.valueOf(studentOneId));
        sec25eForm.put("priorDistrictCode", "82010");
        sec25eForm.put("priorDistrictName", "Lakeshore Public Schools");
        sec25eForm.put("enrollmentDate", "2026-11-05");
        sec25eForm.put("claimedFte", "0.75");
        sec25eForm.put("notes", "Verified mid-year resident transfer");
        HttpResponse<String> createClaim = admin.post("/state-reporting/cepi/section-25e", sec25eForm);
        assertThat(createClaim.statusCode()).isEqualTo(303);
        assertThat(createClaim.headers().firstValue("Location"))
                .hasValue("/state-reporting/cepi/section-25e?notice=sec25e_created");

        HttpResponse<String> sec25eAfterCreate = admin.get("/state-reporting/cepi/section-25e?notice=sec25e_created");
        assertThat(sec25eAfterCreate.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(sec25eAfterCreate.body());
        assertThat(sec25eAfterCreate.body())
                .contains("data-toast")
                .contains("82010")
                .contains("Lakeshore Public Schools")
                .contains("0.75")
                .contains("data-pii-blur");

        long claimId = extractFirstClaimStatusId(sec25eAfterCreate.body());
        HttpResponse<String> updateClaim = admin.post(
                "/state-reporting/cepi/section-25e/" + claimId + "/status",
                Map.of(
                        "_csrf", extractCsrf(sec25eAfterCreate.body()),
                        "status", "approved"));
        assertThat(updateClaim.statusCode()).isEqualTo(303);
        assertThat(updateClaim.headers().firstValue("Location"))
                .hasValue("/state-reporting/cepi/section-25e?notice=sec25e_updated");

        HttpResponse<String> sec25eAfterUpdate = admin.get("/state-reporting/cepi/section-25e?notice=sec25e_updated");
        assertThat(sec25eAfterUpdate.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(sec25eAfterUpdate.body());
        assertThat(sec25eAfterUpdate.body()).contains("Approved");

        // 6. Verify FERPA access_log_entries recorded across the workflow
        long totalAuditRows = JdbcClient.create(districtDs)
                .sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'cepi_state_reporting'")
                .query(Long.class)
                .single();
        assertThat(totalAuditRows).isGreaterThanOrEqualTo(15L);
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static long extractRunIdFromLocation(String location) {
        Matcher m = Pattern.compile("[?&]runId=(\\d+)").matcher(location);
        assertThat(m.find()).as("runId query parameter present in '%s'", location).isTrue();
        return Long.parseLong(m.group(1));
    }

    private static long extractFirstClaimStatusId(String html) {
        Matcher m = Pattern.compile("/state-reporting/cepi/section-25e/(\\d+)/status").matcher(html);
        assertThat(m.find()).as("Section 25e status action URL present").isTrue();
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
                .doesNotContain(DISALLOWED_HEX_A)
                .doesNotContain(DISALLOWED_HUE_TOKEN)
                .doesNotContain("tier--3");

        Matcher titleMatcher = TITLE_TAG.matcher(html);
        assertThat(titleMatcher.find()).as("<title> present").isTrue();
        String title = titleMatcher.group(1);
        assertThat(title)
                .as("<title> must be PII-free")
                .doesNotContain("Patel")
                .doesNotContain("Brooks")
                .doesNotContain("ST-CEPI-")
                .doesNotContain("1000000001")
                .doesNotContain("1000000002");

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
    @ComponentScan(basePackages = "org.hydrogen.domain.cepi")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        CepiWorkbenchController.class,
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
