package org.hydrogen.web.registrar;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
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
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.FeederRuleRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.MissingChildAlertRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.MissingChildFlagRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordsTransferDashboard;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordsTransferRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverDashboard;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverDecisionRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.WithdrawWizardSnapshot;
import org.hydrogen.domain.registrar.RegistrarLifecycleService;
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
 * tests for Wave B Track B2 Registrar Lifecycle Web UI:
 * <ul>
 *   <li>Year-End Rollover with feeder rules, preview generation, inline overrides + Orbit Bottom App Bar,
 *       execution, and rollback ({@code /registrar/rollover/**});</li>
 *   <li>MCL 380.1135 14-day Records Transfer Tracker ({@code /registrar/records-requests/**});</li>
 *   <li>Holistic Transfer-Out / Withdrawal Clearance Wizard &amp; 1-Click Michigan CA-60 PDF
 *       ({@code /students/{id}/withdraw-wizard}, {@code /students/{id}/ca60.pdf});</li>
 *   <li>RBAC 403, CSRF 403, strict {@code private, no-store} headers, CSP hygiene, zero raw hex,
 *       icon verification, and copy hygiene.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = RegistrarLifecycleWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class RegistrarLifecycleWebTest {

    private static final String HOST = "registrar-web.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "hydrogen-registrar-web-test-key!".getBytes(StandardCharsets.UTF_8));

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
    private static final Pattern JS_STYLE_MUTATION = Pattern.compile("\\.style\\.[a-zA-Z]");
    private static final Pattern RAW_HEX_COLOR = Pattern.compile("#[0-9a-fA-F]{3,8}\\b");
    private static final Pattern ICON_REF = Pattern.compile(
            "@template\\.layout\\.icon\\(\\s*name\\s*=\\s*\"([a-z0-9_]+)\"|data-icon=\"([a-z0-9_]+)\"");
    private static final Pattern TITLE_TAG = Pattern.compile("<title>([^<]+)</title>", Pattern.CASE_INSENSITIVE);

    private static final ConcurrentHashMap<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static TenantDescriptor tenant;
    private static DriverManagerDataSource ds;

    private static long elemSchoolId;
    private static long middleSchoolId;
    private static long sourceYearId;
    private static long targetYearId;
    private static long adminUserId;
    private static long studentOneId;
    private static long studentTwoId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    RegistrarLifecycleService lifecycleService;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void setUpDatabase() throws Exception {
        dbName = SharedSqlServer.createDatabase("reg_web");
        dbOpsName = SharedSqlServer.createDatabase("reg_web_ops");
        tenant = new TenantDescriptor(
                "registrar-a",
                "Maple Grove Public Schools",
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

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient db = JdbcClient.create(ds);

        // Allow email OTP sign-in for privileged test fixtures (V063 defaults require_mfa_for_privileged = 1).
        db.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1").update();

        long districtId = insert(db,
                "INSERT INTO dbo.districts (slug, name, state_district_code) VALUES (N'registrar-a', N'Maple Grove Public Schools', N'82010')");
        elemSchoolId = insert(db,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (" + districtId + ", N'Maple Grove Elementary', N'04501')");
        middleSchoolId = insert(db,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (" + districtId + ", N'Maple Grove Middle School', N'04502')");

        sourceYearId = insert(db,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        targetYearId = insert(db,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2027-28', '2027-08-24', '2028-06-14', 0)");
        long termId = insert(db,
                "INSERT INTO dbo.terms (school_year_id, school_id, name, code, term_kind, is_current, starts_on, ends_on) "
                        + "VALUES (" + sourceYearId + ", NULL, N'Fall 2026', N'S1', N'semester', 1, '2026-08-25', '2027-01-22')");

        adminUserId = seedUser(db, "admin@reg.test", "Jordan Registrar", "district_admin", null);
        long teacherUserId = seedUser(db, "teacher@reg.test", "Morgan Teacher", "teacher", elemSchoolId);
        seedUserWithoutRole(db, "staff@reg.test", "Taylor Staff");

        long bellId = insert(db,
                "INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES ("
                        + elemSchoolId + ", " + sourceYearId + ", N'Elementary Bell', 1)");
        long periodId = insert(db,
                "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_attendance_period, sort_order) "
                        + "VALUES (" + bellId + ", 1, N'P1', N'Homeroom', '08:15:00', '09:10:00', 55, 1, 10)");
        long courseId = insert(db,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                        + districtId + ", " + elemSchoolId + ", N'ELA5', N'Grade 5 Reading')");
        long sectionId = insert(db,
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, takes_attendance, active) "
                        + "VALUES (" + sourceYearId + ", " + termId + ", " + elemSchoolId + ", " + courseId + ", N'01', " + periodId + ", 1, 1)");
        db.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(sectionId, teacherUserId).update();

        studentOneId = createStudent(db, elemSchoolId, sourceYearId, "REG-101", "9950181901", "Elena", "Martinez", "05");
        studentTwoId = createStudent(db, elemSchoolId, sourceYearId, "REG-102", "9950181902", "Caleb", "Foster", "05");

        db.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentOneId, sectionId).update();
        db.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentTwoId, sectionId).update();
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

        Path cssPath = Path.of("src/main/resources/static/css/registrar_lifecycle.css");
        String css = Files.readString(cssPath, StandardCharsets.UTF_8);
        String cssLower = css.toLowerCase(Locale.ROOT);
        assertThat(RAW_HEX_COLOR.matcher(css).find())
                .as("registrar_lifecycle.css must contain zero raw hex colors")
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
        assertNoBannedWords("registrar_lifecycle.css", css);

        Path jsPath = Path.of("src/main/resources/static/js/registrar_rollover.js");
        String js = Files.readString(jsPath, StandardCharsets.UTF_8);
        assertThat(JS_STYLE_MUTATION.matcher(js).find())
                .as("registrar_rollover.js must never mutate element.style.*")
                .isFalse();
        assertThat(js)
                .contains("__hydrogenBound_registrarRollover")
                .contains("hydrogen:load")
                .contains("is-visible");
        assertNoBannedWords("registrar_rollover.js", js);

        Path controllerPath = Path.of("src/main/java/org/hydrogen/web/registrar/RegistrarLifecycleController.java");
        assertNoBannedWords("RegistrarLifecycleController.java", Files.readString(controllerPath, StandardCharsets.UTF_8));

        String iconsCss = Files.readString(Path.of("src/main/resources/static/css/ui/icons.css"), StandardCharsets.UTF_8);
        for (String name : List.of("pivots.jte", "rollover.jte", "records_requests.jte", "withdraw_wizard.jte")) {
            Path jtePath = Path.of("src/main/jte/registrar", name);
            String jte = Files.readString(jtePath, StandardCharsets.UTF_8);
            String lower = jte.toLowerCase(Locale.ROOT);
            assertThat(INLINE_STYLE_ATTR.matcher(jte).find()).as(name + " zero inline style=").isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(jte).find()).as(name + " zero inline on*=").isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(jte).find()).as(name + " zero inline <script>").isFalse();
            assertThat(lower)
                    .as(name + " zero <svg or disallowed hues")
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
    void rbacCsrfAndNoStoreHeadersAreEnforced() throws Exception {
        Browser anon = new Browser();
        assertThat(anon.get("/registrar/rollover").statusCode()).isIn(302, 401);
        assertThat(anon.get("/registrar/records-requests").statusCode()).isIn(302, 401);
        assertThat(anon.get("/students/" + studentOneId + "/withdraw-wizard").statusCode()).isIn(302, 401);
        assertThat(anon.getBytes("/students/" + studentOneId + "/ca60.pdf").statusCode()).isIn(302, 401);

        Browser staff = signedIn("staff@reg.test");
        HttpResponse<String> staffRollover = staff.get("/registrar/rollover");
        assertThat(staffRollover.statusCode()).isEqualTo(403);
        assertNoStoreHeaders(staffRollover);
        assertThat(staff.get("/registrar/records-requests").statusCode()).isEqualTo(403);
        assertThat(staff.get("/students/" + studentOneId + "/withdraw-wizard").statusCode()).isEqualTo(403);
        assertThat(staff.getBytes("/students/" + studentOneId + "/ca60.pdf").statusCode()).isEqualTo(403);

        Browser teacher = signedIn("teacher@reg.test");
        assertThat(teacher.get("/registrar/rollover").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/registrar/records-requests").statusCode()).isEqualTo(403);
        assertThat(teacher.getBytes("/students/" + studentOneId + "/ca60.pdf").statusCode()).isEqualTo(403);
        HttpResponse<String> teacherWithdrawView = teacher.get("/students/" + studentOneId + "/withdraw-wizard");
        assertThat(teacherWithdrawView.statusCode()).isEqualTo(200);
        assertThat(teacherWithdrawView.body()).contains("read-only access");
        assertThat(teacher.post("/students/" + studentOneId + "/withdraw-wizard", Map.of(
                "_csrf", extractCsrf(teacherWithdrawView.body()),
                "exitDate", "2026-11-10",
                "exitCode", "08")).statusCode()).isEqualTo(403);

        Browser admin = signedIn("admin@reg.test");
        assertThat(admin.post("/registrar/rollover/preview", Map.of(
                "sourceYearId", Long.toString(sourceYearId),
                "targetYearId", Long.toString(targetYearId))).statusCode()).isEqualTo(403);
        assertThat(admin.post("/registrar/records-requests", Map.of(
                "direction", "outbound",
                "schoolId", Long.toString(elemSchoolId),
                "partnerDistrictName", "No CSRF District")).statusCode()).isEqualTo(403);
        assertThat(admin.post("/students/" + studentTwoId + "/withdraw-wizard", Map.of(
                "exitDate", "2026-11-10",
                "exitCode", "08")).statusCode()).isEqualTo(403);
    }

    @Test
    @Order(3)
    void yearEndRolloverFeederRulesPreviewOverridesExecuteAndRollbackLifecycle() throws Exception {
        Browser admin = signedIn("admin@reg.test");

        // 1. Load Year-End Rollover dashboard
        HttpResponse<String> initial = admin.get("/registrar/rollover");
        assertThat(initial.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(initial);
        assertRenderedHtmlHygiene(initial.body());
        assertThat(initial.body())
                .contains("Year-End Rollover")
                .contains("Students in Run")
                .contains("Promoting")
                .contains("Graduating")
                .contains("Retained / Hold")
                .contains("School Feeder Progression Rules");

        // 2. Save feeder rule (Elementary Gr 05 -> Middle School Gr 06) and test delete on a spare rule
        HttpResponse<String> savedRule = admin.post("/registrar/rollover/feeder-rules", Map.of(
                "_csrf", extractCsrf(initial.body()),
                "fromSchoolId", Long.toString(elemSchoolId),
                "fromGrade", "05",
                "toSchoolId", Long.toString(middleSchoolId),
                "toGrade", "06"));
        assertThat(savedRule.statusCode()).isEqualTo(303);
        assertThat(savedRule.headers().firstValue("Location").orElse("")).contains("notice=feeder_saved");

        HttpResponse<String> afterRule = admin.get("/registrar/rollover");
        HttpResponse<String> spareRule = admin.post("/registrar/rollover/feeder-rules", Map.of(
                "_csrf", extractCsrf(afterRule.body()),
                "fromSchoolId", Long.toString(elemSchoolId),
                "fromGrade", "04",
                "toSchoolId", Long.toString(elemSchoolId),
                "toGrade", "05"));
        assertThat(spareRule.statusCode()).isEqualTo(303);

        RolloverDashboard dashWithRules = lifecycleService.loadRolloverDashboard(ds, adminUserId, null, null, null, null);
        FeederRuleRow spare = dashWithRules.feederRules().stream()
                .filter(r -> "04".equals(r.fromGrade()))
                .findFirst()
                .orElseThrow();

        HttpResponse<String> deletedRule = admin.post(
                "/registrar/rollover/feeder-rules/" + spare.id() + "/delete",
                Map.of("_csrf", extractCsrf(afterRule.body())));
        assertThat(deletedRule.statusCode()).isEqualTo(303);
        assertThat(deletedRule.headers().firstValue("Location").orElse("")).contains("notice=feeder_deleted");

        // 3. Create preview run
        HttpResponse<String> previewResp = admin.post("/registrar/rollover/preview", Map.of(
                "_csrf", extractCsrf(afterRule.body()),
                "sourceYearId", Long.toString(sourceYearId),
                "targetYearId", Long.toString(targetYearId)));
        assertThat(previewResp.statusCode()).isEqualTo(303);
        String previewLoc = previewResp.headers().firstValue("Location").orElse("");
        assertThat(previewLoc).startsWith("/registrar/rollover").contains("notice=preview_created");

        HttpResponse<String> previewPage = admin.get(previewLoc);
        assertThat(previewPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(previewPage);
        assertRenderedHtmlHygiene(previewPage.body());
        assertThat(previewPage.body())
                .contains("data-rollover-form")
                .contains("data-rollover-app-bar")
                .contains("data-no-row-select")
                .contains("data-pii-blur")
                .contains("Save overrides")
                .contains("Discard")
                .contains("/js/registrar_rollover.js")
                .contains("Martinez");

        // 4. Post per-student override via indexed form parameters
        RolloverDashboard previewDash = lifecycleService.loadRolloverDashboard(ds, adminUserId, null, null, null, null);
        assertThat(previewDash.selectedRun()).isNotNull();
        long runId = previewDash.selectedRun().id();
        RolloverDecisionRow studentOneDecision = previewDash.decisions().stream()
                .filter(d -> d.studentId() == studentOneId)
                .findFirst()
                .orElseThrow();

        HttpResponse<String> overrideResp = admin.post(
                "/registrar/rollover/" + runId + "/overrides",
                Map.of(
                        "_csrf", extractCsrf(previewPage.body()),
                        "decisions[" + studentOneDecision.id() + "][action]", "retain",
                        "decisions[" + studentOneDecision.id() + "][targetSchoolId]", Long.toString(elemSchoolId),
                        "decisions[" + studentOneDecision.id() + "][targetGrade]", "05",
                        "decisions[" + studentOneDecision.id() + "][note]", "Parent requested retention"));
        assertThat(overrideResp.statusCode()).isEqualTo(303);
        assertThat(overrideResp.headers().firstValue("Location").orElse("")).contains("notice=overrides_saved");

        RolloverDashboard afterOverride = lifecycleService.loadRolloverDashboard(ds, adminUserId, runId, null, null, null);
        RolloverDecisionRow updatedRow = afterOverride.decisions().stream()
                .filter(d -> d.id() == studentOneDecision.id())
                .findFirst()
                .orElseThrow();
        assertThat(updatedRow.action()).isEqualToIgnoringCase("retain");
        assertThat(updatedRow.manualOverride()).isTrue();
        assertThat(updatedRow.note()).isEqualTo("Parent requested retention");

        // 5. Execute rollover run
        HttpResponse<String> execResp = admin.post(
                "/registrar/rollover/" + runId + "/execute",
                Map.of("_csrf", extractCsrf(previewPage.body())));
        assertThat(execResp.statusCode()).isEqualTo(303);
        assertThat(execResp.headers().firstValue("Location").orElse("")).contains("notice=rollover_executed");

        RolloverDashboard afterExec = lifecycleService.loadRolloverDashboard(ds, adminUserId, runId, null, null, null);
        assertThat(afterExec.selectedRun().status()).isEqualToIgnoringCase("executed");

        // 6. Roll back executed rollover run
        HttpResponse<String> execPage = admin.get("/registrar/rollover?runId=" + runId);
        assertThat(execPage.statusCode()).isEqualTo(200);
        assertThat(execPage.body()).contains("Roll Back Run");

        HttpResponse<String> rollbackResp = admin.post(
                "/registrar/rollover/" + runId + "/rollback",
                Map.of("_csrf", extractCsrf(execPage.body())));
        assertThat(rollbackResp.statusCode()).isEqualTo(303);
        assertThat(rollbackResp.headers().firstValue("Location").orElse("")).contains("notice=rollover_rolled_back");

        RolloverDashboard afterRollback = lifecycleService.loadRolloverDashboard(ds, adminUserId, runId, null, null, null);
        assertThat(afterRollback.selectedRun().status()).isEqualToIgnoringCase("rolled_back");
    }

    @Test
    @Order(4)
    void mcl3801135RecordsTransferTrackerCreateAndUpdateLifecycle() throws Exception {
        Browser admin = signedIn("admin@reg.test");

        HttpResponse<String> page = admin.get("/registrar/records-requests");
        assertThat(page.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(page);
        assertRenderedHtmlHygiene(page.body());
        assertThat(page.body())
                .contains("Open Inbound")
                .contains("Open Outbound")
                .contains("Completed")
                .contains("data-student-picker")
                .contains("data-pii-blur");

        HttpResponse<String> created = admin.post("/registrar/records-requests", Map.of(
                "_csrf", extractCsrf(page.body()),
                "direction", "outbound",
                "schoolId", Long.toString(elemSchoolId),
                "studentId", Long.toString(studentOneId),
                "partnerDistrictName", "Harbor View Public Schools",
                "partnerDistrictCode", "82099",
                "partnerContactEmail", "records@harborview.edu",
                "requestedDate", LocalDate.now().toString(),
                "trackingNote", "Outbound CA-60 transfer requested"));
        assertThat(created.statusCode()).isEqualTo(303);
        assertThat(created.headers().firstValue("Location"))
                .hasValue("/registrar/records-requests?notice=records_request_created");

        HttpResponse<String> afterCreate = admin.get("/registrar/records-requests?notice=records_request_created");
        assertThat(afterCreate.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(afterCreate);
        assertRenderedHtmlHygiene(afterCreate.body());
        assertThat(afterCreate.body())
                .contains("Harbor View Public Schools")
                .contains("/students/" + studentOneId + "/ca60.pdf")
                .contains("CA-60 PDF")
                .contains("data-no-boost")
                .contains("data-no-row-select");

        RecordsTransferDashboard recDash = lifecycleService.loadRecordsDashboard(ds, adminUserId, null, null, null);
        RecordsTransferRow createdRow = recDash.requests().stream()
                .filter(r -> "Harbor View Public Schools".equals(r.partnerDistrictName()))
                .findFirst()
                .orElseThrow();

        HttpResponse<String> updated = admin.post(
                "/registrar/records-requests/" + createdRow.id() + "/status",
                Map.of(
                        "_csrf", extractCsrf(afterCreate.body()),
                        "status", "sent",
                        "trackingNote", "CA-60 packet transmitted via secure exchange"));
        assertThat(updated.statusCode()).isEqualTo(303);
        assertThat(updated.headers().firstValue("Location"))
                .hasValue("/registrar/records-requests?notice=records_request_updated");

        RecordsTransferDashboard recDashAfter = lifecycleService.loadRecordsDashboard(ds, adminUserId, null, null, null);
        RecordsTransferRow updatedRow = recDashAfter.requests().stream()
                .filter(r -> r.id() == createdRow.id())
                .findFirst()
                .orElseThrow();
        assertThat(updatedRow.status()).isEqualToIgnoringCase("sent");
    }

    @Test
    @Order(5)
    void holisticTransferOutWizardAndOneClickCa60PdfLifecycle() throws Exception {
        Browser admin = signedIn("admin@reg.test");

        // 1. Load holistic transfer-out clearance wizard
        HttpResponse<String> wizardPage = admin.get("/students/" + studentTwoId + "/withdraw-wizard");
        assertThat(wizardPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(wizardPage);
        assertRenderedHtmlHygiene(wizardPage.body());
        assertThat(wizardPage.body())
                .contains("Schedule &amp; Enrollment")
                .contains("Equipment &amp; Devices")
                .contains("Fees &amp; Cafeteria")
                .contains("Support / Health / Bus")
                .contains("Pending equipment or balances never block a statutory withdrawal")
                .contains("Download Michigan CA-60 PDF")
                .contains("/students/" + studentTwoId + "/ca60.pdf")
                .contains("data-no-boost")
                .contains("data-pii-blur");

        // 2. 1-Click Michigan CA-60 PDF download
        HttpResponse<byte[]> pdfResp = admin.getBytes("/students/" + studentTwoId + "/ca60.pdf");
        assertThat(pdfResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(pdfResp);
        assertThat(pdfResp.headers().firstValue("Content-Type").orElse("")).startsWith("application/pdf");
        assertThat(pdfResp.headers().firstValue("Content-Disposition").orElse(""))
                .contains("attachment")
                .contains("ca60-student-" + studentTwoId + ".pdf");
        assertThat(pdfResp.body().length).isGreaterThan(100);
        assertThat(new String(pdfResp.body(), 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");

        // 3. Execute holistic withdrawal with schedule drop & outbound 14-day records request
        HttpResponse<String> withdrawResp = admin.post(
                "/students/" + studentTwoId + "/withdraw-wizard",
                Map.of(
                        "_csrf", extractCsrf(wizardPage.body()),
                        "exitDate", "2026-11-10",
                        "exitCode", "08",
                        "dropActiveSections", "true",
                        "flagUnreturnedAssets", "true",
                        "createOutboundRecordsRequest", "true",
                        "destinationDistrictName", "Northshore Public Schools",
                        "destinationDistrictCode", "82055",
                        "destinationContactEmail", "records@northshore.edu",
                        "note", "Family relocated to neighboring district"));
        assertThat(withdrawResp.statusCode()).isEqualTo(303);
        String afterWithdrawLoc = withdrawResp.headers().firstValue("Location").orElse("");
        assertThat(afterWithdrawLoc)
                .startsWith("/students/" + studentTwoId + "/withdraw-wizard?notice=withdraw_completed");

        HttpResponse<String> afterWithdrawPage = admin.get(afterWithdrawLoc);
        assertThat(afterWithdrawPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(afterWithdrawPage);
        assertRenderedHtmlHygiene(afterWithdrawPage.body());
        assertThat(afterWithdrawPage.body())
                .contains("role=\"status\"")
                .contains("data-toast");

        WithdrawWizardSnapshot postSnap = lifecycleService.loadWithdrawWizard(ds, adminUserId, studentTwoId);
        assertThat(postSnap.activeSectionCount()).isZero();
        assertThat(postSnap.status()).isEqualToIgnoringCase("withdrawn");
    }

    @Test
    @Order(6)
    void missingChildHoldBlocksCa60AndOutboundTransferWith409AndTracksIdentityVerification() throws Exception {
        Browser teacher = signedIn("teacher@reg.test");
        Browser admin = signedIn("admin@reg.test");

        HttpResponse<String> recordsPage = admin.get("/registrar/records-requests");
        assertThat(recordsPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(recordsPage);
        assertRenderedHtmlHygiene(recordsPage.body());
        String adminCsrf = extractCsrf(recordsPage.body());

        // 1. CSRF & RBAC guards on new endpoints
        assertThat(admin.post("/registrar/missing-child/flag", Map.of(
                "studentId", Long.toString(studentOneId),
                "lawEnforcementAgency", "Michigan State Police",
                "agencyPhone", "517-555-0199",
                "caseReference", "MSP-NO-CSRF")).statusCode()).isEqualTo(403);
        assertThat(admin.post("/registrar/identity-verifications", Map.of(
                "studentId", Long.toString(studentTwoId),
                "proofKind", "birth_certificate")).statusCode()).isEqualTo(403);

        HttpResponse<String> teacherWithdraw = teacher.get("/students/" + studentOneId + "/withdraw-wizard");
        assertThat(teacher.post("/registrar/missing-child/flag", Map.of(
                "_csrf", extractCsrf(teacherWithdraw.body()),
                "studentId", Long.toString(studentOneId),
                "lawEnforcementAgency", "Michigan State Police",
                "agencyPhone", "517-555-0199",
                "caseReference", "MSP-TEACHER-BLOCK")).statusCode()).isEqualTo(403);

        // 2. Place missing-child hold on studentOneId
        HttpResponse<String> flagged = admin.post("/registrar/missing-child/flag", Map.of(
                "_csrf", adminCsrf,
                "studentId", Long.toString(studentOneId),
                "lawEnforcementAgency", "Michigan State Police",
                "agencyPhone", "517-555-0199",
                "caseReference", "MSP-WEB-2026",
                "flaggedOn", LocalDate.now().toString()));
        assertThat(flagged.statusCode()).isEqualTo(303);
        assertThat(flagged.headers().firstValue("Location"))
                .hasValue("/registrar/records-requests?notice=missing_child_flagged");

        HttpResponse<String> afterFlagPage = admin.get("/registrar/records-requests?notice=missing_child_flagged");
        assertThat(afterFlagPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(afterFlagPage);
        assertRenderedHtmlHygiene(afterFlagPage.body());
        assertThat(afterFlagPage.body())
                .contains("MCL 380.1134 Missing-Child Record Hold Active")
                .contains("Michigan State Police")
                .contains("MSP-WEB-2026");

        // 3. CA-60 PDF export returns HTTP 409 Conflict (never exports PDF!)
        HttpResponse<byte[]> blockedPdf = admin.getBytes("/students/" + studentOneId + "/ca60.pdf");
        assertThat(blockedPdf.statusCode()).isEqualTo(409);
        assertNoStoreHeaders(blockedPdf);
        String blockedPdfText = new String(blockedPdf.body(), StandardCharsets.UTF_8);
        assertThat(blockedPdfText).contains("MCL 380.1134").contains("MSP-WEB-2026");

        // 4. Outbound records request returns HTTP 409 Conflict and logs alert
        HttpResponse<String> blockedOutbound = admin.post("/registrar/records-requests", Map.of(
                "_csrf", extractCsrf(afterFlagPage.body()),
                "direction", "outbound",
                "schoolId", Long.toString(elemSchoolId),
                "studentId", Long.toString(studentOneId),
                "partnerDistrictName", "Blocked Transfer District",
                "partnerContactEmail", "records@blocked.test",
                "requestedDate", LocalDate.now().toString()));
        assertThat(blockedOutbound.statusCode()).isEqualTo(409);
        assertNoStoreHeaders(blockedOutbound);

        List<MissingChildAlertRow> alerts = lifecycleService.listMissingChildAlerts(ds, adminUserId);
        assertThat(alerts).hasSizeGreaterThanOrEqualTo(2);

        // 5. Log cancellation -> 303 See Other, and CA-60 PDF is unblocked
        List<MissingChildFlagRow> activeFlags = lifecycleService.listActiveMissingChildFlags(ds, adminUserId);
        MissingChildFlagRow flagRow = activeFlags.stream()
                .filter(f -> f.studentId() == studentOneId)
                .findFirst()
                .orElseThrow();
        HttpResponse<String> cancelled = admin.post(
                "/registrar/missing-child/" + flagRow.id() + "/cancel",
                Map.of(
                        "_csrf", extractCsrf(afterFlagPage.body()),
                        "cancellationReceivedOn", LocalDate.now().toString()));
        assertThat(cancelled.statusCode()).isEqualTo(303);
        assertThat(cancelled.headers().firstValue("Location"))
                .hasValue("/registrar/records-requests?notice=missing_child_cancelled");

        HttpResponse<byte[]> unblockedPdf = admin.getBytes("/students/" + studentOneId + "/ca60.pdf");
        assertThat(unblockedPdf.statusCode()).isEqualTo(200);
        assertThat(new String(unblockedPdf.body(), 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");

        // 6. Record MCL 380.1135 identity verification and verify rendered page hygiene
        HttpResponse<String> verifiedResp = admin.post("/registrar/identity-verifications", Map.of(
                "_csrf", extractCsrf(afterFlagPage.body()),
                "studentId", Long.toString(studentTwoId),
                "enrollmentDate", LocalDate.now().minusDays(10).toString(),
                "proofKind", "birth_certificate",
                "verifiedOn", LocalDate.now().toString(),
                "notes", "Certified birth certificate verified by registrar"));
        assertThat(verifiedResp.statusCode()).isEqualTo(303);
        assertThat(verifiedResp.headers().firstValue("Location"))
                .hasValue("/registrar/records-requests?notice=identity_verification_saved");

        HttpResponse<String> finalPage = admin.get("/registrar/records-requests?notice=identity_verification_saved");
        assertThat(finalPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(finalPage);
        assertRenderedHtmlHygiene(finalPage.body());
        assertThat(finalPage.body()).contains("Certified Birth Certificate");
    }

    // ---- helpers ----------------------------------------------------------------------------------------

    private static void assertNoStoreHeaders(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().allValues("Vary"))
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    private static void assertRenderedHtmlHygiene(String html) {
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).as("rendered HTML zero inline style=").isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).as("rendered HTML zero inline on*=").isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(html).find()).as("rendered HTML zero inline <script>").isFalse();
        Matcher titleMatcher = TITLE_TAG.matcher(html);
        if (titleMatcher.find()) {
            String title = titleMatcher.group(1);
            assertThat(title)
                    .as("<title> must remain PII-free")
                    .doesNotContain("Martinez")
                    .doesNotContain("Foster")
                    .doesNotContain("REG-101")
                    .doesNotContain("REG-102");
        }
        assertNoBannedWords("rendered HTML", html);
    }

    private static void assertNoBannedWords(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as("%s must not contain banned word '%s'", where, banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"\\s+value=\"([^\"]+)\"|value=\"([^\"]+)\"\\s+name=\"_csrf\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden field present").isTrue();
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private static long seedUser(JdbcClient db, String email, String name, String roleKey, Long schoolId) {
        long uid = seedUserWithoutRole(db, email, name);
        long rid = db.sql("SELECT id FROM dbo.roles WHERE role_key = ?").param(roleKey).query(Long.class).single();
        if (schoolId == null) {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(uid, rid).update();
        } else {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                    .params(uid, rid, schoolId).update();
        }
        return uid;
    }

    private static long seedUserWithoutRole(JdbcClient db, String email, String name) {
        long uid = insert(db, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + name + "', N'active')");
        db.sql("INSERT INTO dbo.auth_identities (user_id, provider, email) VALUES (?, N'email_otp', ?)")
                .params(uid, email).update();
        return uid;
    }

    private static long createStudent(
            JdbcClient db, long schoolId, long yearId, String sisId, String uic, String first, String last, String grade) {
        long sid = insert(db, "INSERT INTO dbo.students (school_id, sis_id, uic, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + first + "', N'" + last + "', N'" + grade + "', N'active')");
        db.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status) "
                + "VALUES (?, ?, ?, ?, 1, N'home', 1.00, '2026-08-25', N'active')")
                .params(sid, schoolId, yearId, grade).update();
        return sid;
    }

    private static long insert(JdbcClient db, String sql) {
        return db.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private Browser signedIn(String email) throws Exception {
        Browser browser = new Browser();
        HttpResponse<String> signInPage = browser.get("/sign-in");
        assertThat(signInPage.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(signInPage.body());
        OTP_CODES.remove(email.toLowerCase(Locale.ROOT));
        HttpResponse<String> sent = browser.post("/sign-in/email", Map.of("_csrf", csrf, "email", email));
        assertThat(sent.statusCode()).isEqualTo(200);
        String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
        assertThat(code).as("OTP code for %s", email).isNotBlank();
        HttpResponse<String> done = browser.post("/sign-in/email/verify", Map.of(
                "_csrf", extractCsrf(sent.body()),
                "email", email,
                "code", code));
        assertThat(done.statusCode()).isIn(302, 303);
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

        HttpResponse<byte[]> getBytes(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "application/pdf");
            applyCookies(req);
            HttpResponse<byte[]> resp = http.send(req.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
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
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        EnrollmentDomainConfig.class,
        RegistrarLifecycleService.class,
        RegistrarLifecycleController.class,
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
