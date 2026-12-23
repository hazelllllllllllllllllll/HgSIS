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
import org.hydrogen.domain.attendance.CountDayWorksheetService;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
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
 * Live SQL Server end-to-end web tests for Wave 2 T1-04 Track 4D (Michigan CEPI Completeness):
 * <ul>
 *   <li>SY 2026-27 collections ({@code early_roster}, {@code gad}, {@code rep_fall}, {@code rep_eoy},
 *       {@code cteis}) plus REP tab-delimited and CTEIS CSV exports;</li>
 *   <li>Request-for-UIC XML batch export ({@code POST /state-reporting/cepi/uic/xml-batch}) and
 *       XXE-hardened response XML import ({@code POST /state-reporting/cepi/uic/xml-response});</li>
 *   <li>GAD 4/5/6-year cohort audit ({@code GET /gad}, {@code POST /gad/sync}, {@code POST /gad/{id}/update});</li>
 *   <li>Form DS-4061 / Worksheet A &amp; B review, calculation, certification, and aggregate PDF/CSV packet
 *       downloads ({@code /worksheets/**}) marked {@code @NonStudentEndpoint};</li>
 *   <li>RBAC (teacher 403, admin 200), CSRF enforcement, {@code Cache-Control: private, no-store},
 *       {@link AccessLogRouteSweep}, strict CSP/UI/copy hygiene, and {@code data-pii-blur}.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = CepiCompletenessWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class CepiCompletenessWebTest {

    private static final String HOST = "cepi-completeness.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));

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
    private static long schoolId;
    private static long auditId;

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
    static void setUpDatabase() {
        dbName = SharedSqlServer.createDatabase("cepi_comp_web");
        dbOpsName = SharedSqlServer.createDatabase("cepi_comp_web_ops");
        tenant = new TenantDescriptor(
                "lakeshore-mi",
                "Lakeshore Public Schools",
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

        db.sql("INSERT INTO dbo.districts (slug, name, state_district_code) VALUES (N'lakeshore-mi', N'Lakeshore Public Schools', N'82140')")
                .update();
        long distId = db.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC").query(Long.class).single();
        db.sql("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (?, N'Lakeshore High School', N'05400')")
                .param(distId).update();
        schoolId = db.sql("SELECT TOP (1) id FROM dbo.schools ORDER BY id ASC").query(Long.class).single();
        db.sql("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)")
                .update();
        long syId = db.sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY id ASC").query(Long.class).single();

        adminUserId = seedUser(db, "admin@comp.test", "Jordan Admin", "district_admin", null, "910001");
        seedUser(db, "registrar@comp.test", "Riley Registrar", "registrar", schoolId, "910003");
        seedUser(db, "teacher@comp.test", "Alex Teacher", "teacher", schoolId, "910002");

        db.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1").update();

        // Student 1: High-school student with 10-digit UIC (resident Gen-Ed 1.0000 FTE)
        db.sql("""
                INSERT INTO dbo.students
                    (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, birth_date, gender, status)
                VALUES (?, N'ST-COMP-001', N'1000000011', N'1000000011', N'Nora', N'Alvarez', N'11', '2010-03-15', N'F', N'active')
                """).param(schoolId).update();
        long student1Id = db.sql("SELECT id FROM dbo.students WHERE sis_id = N'ST-COMP-001'").query(Long.class).single();
        db.sql("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, end_date, status,
                     is_primary, enrollment_role, fte, entry_code, residency_code)
                VALUES (?, ?, ?, N'11', '2026-08-25', NULL, N'active', 1, N'home', 1.00, N'10', N'14')
                """).params(student1Id, schoolId, syId).update();

        // Student 2: Missing UIC high-school student (exercises Request-for-UIC XML export/import + GAD + SpEd Sec 52)
        db.sql("""
                INSERT INTO dbo.students
                    (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, birth_date, gender, status)
                VALUES (?, N'ST-XML-001', NULL, NULL, N'Caleb', N'Osei', N'09', '2011-05-14', N'M', N'active')
                """).param(schoolId).update();
        long student2Id = db.sql("SELECT id FROM dbo.students WHERE sis_id = N'ST-XML-001'").query(Long.class).single();
        db.sql("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, end_date, status,
                     is_primary, enrollment_role, fte, entry_code, residency_code)
                VALUES (?, ?, ?, N'09', '2026-08-25', NULL, N'active', 1, N'home', 1.00, N'10', N'14')
                """).params(student2Id, schoolId, syId).update();
        db.sql("""
                INSERT INTO dbo.support_plans
                    (student_id, school_id, plan_type, status, primary_disability_code,
                     primary_program_service_code, lre_code, lre_gen_ed_pct)
                VALUES (?, ?, N'iep', N'active', N'10', N'194', N'110', 40.00)
                """).params(student2Id, schoolId).update();

        // Seed Fall Count Day audit totaling 2.0000 FTE (1.4000 Gen-Ed + 0.6000 SpEd Sec 52)
        db.sql("""
                INSERT INTO dbo.count_day_audits
                    (school_year_id, cycle_kind, count_date, status, total_students, present_count,
                     returned_count, pending_return_count, ineligible_count, total_claimed_fte, created_by_user_id)
                VALUES (?, N'fall_october', '2026-10-07', N'in_review', 2, 2, 0, 0, 0, 2.0000, ?)
                """).params(syId, adminUserId).update();
        auditId = db.sql("SELECT TOP (1) id FROM dbo.count_day_audits ORDER BY id DESC").query(Long.class).single();
        db.sql("""
                INSERT INTO dbo.count_day_student_determinations
                    (audit_id, student_id, school_id, grade_level, claimed_fte, audit_status)
                VALUES (?, ?, ?, N'11', 1.0000, N'present_on_count_day'),
                       (?, ?, ?, N'09', 1.0000, N'present_on_count_day')
                """).params(auditId, student1Id, schoolId, auditId, student2Id, schoolId).update();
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
    void routeSweepAndAllCepiTemplatesPassStrictStaticHygiene() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        Path cssPath = Path.of("src/main/resources/static/css/cepi_workbench.css");
        String css = Files.readString(cssPath, StandardCharsets.UTF_8);
        String cssLower = css.toLowerCase(Locale.ROOT);
        assertThat(RAW_HEX_COLOR.matcher(css).find()).as("cepi_workbench.css zero raw hex").isFalse();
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

        String controllerSource = Files.readString(
                Path.of("src/main/java/org/hydrogen/web/cepi/CepiWorkbenchController.java"),
                StandardCharsets.UTF_8);
        assertNoBannedWords("CepiWorkbenchController.java", controllerSource);

        String iconsCss = Files.readString(
                Path.of("src/main/resources/static/css/ui/icons.css"),
                StandardCharsets.UTF_8);
        List<String> templateNames = List.of(
                "pivots.jte",
                "index.jte",
                "uic.jte",
                "gad.jte",
                "worksheets.jte",
                "section25e.jte",
                "eem.jte");
        for (String name : templateNames) {
            String jte = Files.readString(Path.of("src/main/jte/cepi", name), StandardCharsets.UTF_8);
            String lower = jte.toLowerCase(Locale.ROOT);
            assertThat(INLINE_STYLE_ATTR.matcher(jte).find()).as(name + " zero inline style=").isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(jte).find()).as(name + " zero inline on*=").isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(jte).find()).as(name + " zero inline <script>").isFalse();
            assertThat(TD_VISIBLE_INPUT.matcher(jte).find()).as(name + " zero visible inputs in <td>").isFalse();
            assertThat(lower)
                    .as(name + " zero <svg, disallowed hues, or legacy button variants")
                    .doesNotContain("<svg")
                    .doesNotContain(DISALLOWED_HEX_A)
                    .doesNotContain(DISALLOWED_HEX_B)
                    .doesNotContain(DISALLOWED_HUE_TOKEN)
                    .doesNotContain(DISALLOWED_HUE_WORD)
                    .doesNotContain("app-button--raised")
                    .doesNotContain("app-button--outlined");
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
    void rbacCsrfHeadersAndAuditAnnotationsEnforcedOnNewRoutes() throws Exception {
        // 1. Unauthenticated denied
        Browser anon = new Browser();
        assertThat(anon.get("/state-reporting/cepi/gad").statusCode()).isIn(302, 401);
        assertThat(anon.get("/state-reporting/cepi/worksheets").statusCode()).isIn(302, 401);
        assertThat(anon.get("/state-reporting/cepi/worksheets/" + auditId + "/packet.pdf").statusCode()).isIn(302, 401);
        assertThat(anon.get("/state-reporting/cepi/worksheets/" + auditId + "/packet.csv").statusCode()).isIn(302, 401);
        assertThat(anon.get("/state-reporting/cepi/exports/rep-tab?collectionType=rep_fall").statusCode()).isIn(302, 401);
        assertThat(anon.get("/state-reporting/cepi/exports/cteis.csv").statusCode()).isIn(302, 401);

        // 2. Teacher gets 403 on all new CEPI routes
        Browser teacher = signedIn("teacher@comp.test");
        assertThat(teacher.get("/state-reporting/cepi/gad").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/state-reporting/cepi/worksheets").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/state-reporting/cepi/worksheets/" + auditId + "/packet.pdf").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/state-reporting/cepi/worksheets/" + auditId + "/packet.csv").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/state-reporting/cepi/exports/rep-tab?collectionType=rep_fall").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/state-reporting/cepi/exports/cteis.csv").statusCode()).isEqualTo(403);

        // 3. Registrar denied on REP tab / CTEIS CSV exports (requires cepi_xml_export)
        Browser registrar = signedIn("registrar@comp.test");
        assertThat(registrar.get("/state-reporting/cepi/exports/rep-tab?collectionType=rep_fall").statusCode()).isEqualTo(403);
        assertThat(registrar.get("/state-reporting/cepi/exports/cteis.csv").statusCode()).isEqualTo(403);

        // 4. Admin sees SY 2026-27 collections + new tabs on index, GAD, and Worksheets
        Browser admin = signedIn("admin@comp.test");
        HttpResponse<String> indexResp = admin.get("/state-reporting/cepi");
        assertThat(indexResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(indexResp);
        assertRenderedHtmlHygiene(indexResp.body());
        assertThat(indexResp.body())
                .contains("value=\"early_roster\"")
                .contains("value=\"gad\"")
                .contains("value=\"rep_fall\"")
                .contains("value=\"rep_eoy\"")
                .contains("value=\"cteis\"")
                .contains("/state-reporting/cepi/gad")
                .contains("/state-reporting/cepi/worksheets")
                .contains("/state-reporting/cepi/exports/rep-tab")
                .contains("/state-reporting/cepi/exports/cteis.csv");

        HttpResponse<String> gadResp = admin.get("/state-reporting/cepi/gad");
        assertThat(gadResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(gadResp);
        assertRenderedHtmlHygiene(gadResp.body());
        assertThat(gadResp.body()).contains("Graduation &amp; Dropout (GAD) Cohort Audit");

        HttpResponse<String> wsResp = admin.get("/state-reporting/cepi/worksheets");
        assertThat(wsResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(wsResp);
        assertRenderedHtmlHygiene(wsResp.body());
        assertThat(wsResp.body())
                .contains("Form DS-4061 &amp; Worksheet A / B Certification")
                .doesNotContain("Alvarez")
                .doesNotContain("Osei")
                .doesNotContain("1000000011");

        // 5. CSRF enforced on all new state-changing POST routes
        assertThat(admin.post("/state-reporting/cepi/uic/xml-batch", Map.of()).statusCode()).isEqualTo(403);
        assertThat(admin.post("/state-reporting/cepi/uic/xml-response", Map.of("xmlText", "<x/>")).statusCode()).isEqualTo(403);
        assertThat(admin.post("/state-reporting/cepi/gad/sync", Map.of()).statusCode()).isEqualTo(403);
        assertThat(admin.post("/state-reporting/cepi/gad/1/update", Map.of("outcome", "graduated")).statusCode()).isEqualTo(403);
        assertThat(admin.post("/state-reporting/cepi/worksheets/calculate", Map.of("auditId", String.valueOf(auditId))).statusCode()).isEqualTo(403);
        assertThat(admin.post("/state-reporting/cepi/worksheets/1/certify", Map.of()).statusCode()).isEqualTo(403);

        // 6. FERPA access_log_entries recorded for cepi_gad_view
        long gadViewAuditCount = JdbcClient.create(districtDs)
                .sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'cepi_gad_view'")
                .query(Long.class)
                .single();
        assertThat(gadViewAuditCount).isGreaterThanOrEqualTo(1L);
    }

    @Test
    @Order(3)
    void requestForUicXmlBatchExportAndResponseImportEndToEnd() throws Exception {
        Browser admin = signedIn("admin@comp.test");
        HttpResponse<String> uicPage = admin.get("/state-reporting/cepi/uic");
        assertThat(uicPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(uicPage);
        assertRenderedHtmlHygiene(uicPage.body());
        assertThat(uicPage.body())
                .contains("/state-reporting/cepi/uic/xml-batch")
                .contains("/state-reporting/cepi/uic/xml-response");

        String csrf = extractCsrf(uicPage.body());
        HttpResponse<String> xmlBatchResp = admin.post(
                "/state-reporting/cepi/uic/xml-batch",
                Map.of("_csrf", csrf));
        assertThat(xmlBatchResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(xmlBatchResp);
        assertThat(xmlBatchResp.headers().firstValue("Content-Type").orElse("")).contains("application/xml");
        assertThat(xmlBatchResp.headers().firstValue("Content-Disposition").orElse("")).contains("attachment");
        assertThat(xmlBatchResp.headers().firstValue("X-Content-SHA256").orElse("")).isNotBlank();
        String batchIdHeader = xmlBatchResp.headers().firstValue("X-CEPI-UIC-Batch-Id").orElseThrow();
        assertThat(xmlBatchResp.body())
                .contains("<RequestForUICGroup")
                .contains("ST-XML-001");

        String responseXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <RequestForUICResponse SubmittingEntityCode="82140">
                  <StudentResponse>
                    <LocalStudentId>ST-XML-001</LocalStudentId>
                    <Status>MATCHED</Status>
                    <UIC>1000000099</UIC>
                    <MatchConfidence>exact</MatchConfidence>
                  </StudentResponse>
                </RequestForUICResponse>
                """;
        HttpResponse<String> importResp = admin.post(
                "/state-reporting/cepi/uic/xml-response",
                Map.of(
                        "_csrf", csrf,
                        "batchId", batchIdHeader,
                        "xmlText", responseXml));
        assertThat(importResp.statusCode()).isEqualTo(303);
        String importLoc = importResp.headers().firstValue("Location").orElseThrow();
        assertThat(importLoc).startsWith("/state-reporting/cepi/uic?notice=uic_xml_imported&matched=1&conflicts=0&errors=0");

        HttpResponse<String> uicAfterImport = admin.get(importLoc);
        assertThat(uicAfterImport.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(uicAfterImport);
        assertRenderedHtmlHygiene(uicAfterImport.body());
        assertThat(uicAfterImport.body())
                .contains("data-toast")
                .contains("1 matched, 0 conflicts, 0 errors")
                .contains("1000000099")
                .contains("data-pii-blur");

        String persistedUic = JdbcClient.create(districtDs)
                .sql("SELECT uic FROM dbo.students WHERE sis_id = N'ST-XML-001'")
                .query(String.class)
                .single();
        assertThat(persistedUic).isEqualTo("1000000099");

        long xmlExportLogs = JdbcClient.create(districtDs)
                .sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'cepi_uic_xml_export'")
                .query(Long.class)
                .single();
        long xmlImportLogs = JdbcClient.create(districtDs)
                .sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'cepi_uic_xml_import'")
                .query(Long.class)
                .single();
        assertThat(xmlExportLogs).isGreaterThanOrEqualTo(1L);
        assertThat(xmlImportLogs).isGreaterThanOrEqualTo(1L);
    }

    @Test
    @Order(4)
    void gadCohortSyncUpdateAndSy2026CollectionsEndToEnd() throws Exception {
        Browser admin = signedIn("admin@comp.test");
        HttpResponse<String> gadPage = admin.get("/state-reporting/cepi/gad");
        assertThat(gadPage.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(gadPage.body());

        // 1. Sync cohorts from active high-school enrollments
        HttpResponse<String> syncResp = admin.post("/state-reporting/cepi/gad/sync", Map.of("_csrf", csrf));
        assertThat(syncResp.statusCode()).isEqualTo(303);
        String syncLoc = syncResp.headers().firstValue("Location").orElseThrow();
        assertThat(syncLoc).startsWith("/state-reporting/cepi/gad?notice=gad_synced&synced=");

        HttpResponse<String> afterSync = admin.get(syncLoc);
        assertThat(afterSync.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(afterSync);
        assertRenderedHtmlHygiene(afterSync.body());
        assertThat(afterSync.body())
                .contains("data-toast")
                .contains("data-pii-blur")
                .contains("Alvarez");

        // 2. Open edit form and update cohort row with verified transfer evidence
        long cohortRowId = extractFirstGadRowId(afterSync.body());
        HttpResponse<String> editPage = admin.get("/state-reporting/cepi/gad?editId=" + cohortRowId);
        assertThat(editPage.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(editPage.body());
        assertThat(editPage.body()).contains("Update GAD Cohort Outcome");

        Map<String, String> updateForm = new LinkedHashMap<>();
        updateForm.put("_csrf", extractCsrf(editPage.body()));
        updateForm.put("exitStatusCode", "08");
        updateForm.put("outcome", "transfer_verified");
        updateForm.put("transferEvidenceRef", "Transcript-2026-88");
        updateForm.put("verified", "true");
        updateForm.put("notes", "Verified receiving district confirmation");
        HttpResponse<String> updateResp = admin.post("/state-reporting/cepi/gad/" + cohortRowId + "/update", updateForm);
        assertThat(updateResp.statusCode()).isEqualTo(303);
        assertThat(updateResp.headers().firstValue("Location")).hasValue("/state-reporting/cepi/gad?notice=gad_updated");

        HttpResponse<String> afterUpdate = admin.get("/state-reporting/cepi/gad?notice=gad_updated");
        assertThat(afterUpdate.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(afterUpdate.body());
        assertThat(afterUpdate.body())
                .contains("Transfer Verified")
                .contains("Transcript-2026-88")
                .contains("Verified");

        long gadManageLogs = JdbcClient.create(districtDs)
                .sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'cepi_gad_manage'")
                .query(Long.class)
                .single();
        assertThat(gadManageLogs).isGreaterThanOrEqualTo(2L);

        // 3. Generate SY 2026-27 early_roster and gad collections + download REP tab and CTEIS CSV
        HttpResponse<String> indexPage = admin.get("/state-reporting/cepi");
        String idxCsrf = extractCsrf(indexPage.body());

        HttpResponse<String> earlyRosterRun = admin.post(
                "/state-reporting/cepi/runs",
                Map.of("_csrf", idxCsrf, "collectionType", "early_roster", "notes", "SY 2026-27 Early Roster"));
        assertThat(earlyRosterRun.statusCode()).isEqualTo(303);
        assertThat(earlyRosterRun.headers().firstValue("Location").orElse(""))
                .startsWith("/state-reporting/cepi?runId=")
                .contains("notice=run_generated");

        HttpResponse<String> gadRun = admin.post(
                "/state-reporting/cepi/runs",
                Map.of("_csrf", idxCsrf, "collectionType", "gad", "notes", "SY 2026-27 GAD Submission"));
        assertThat(gadRun.statusCode()).isEqualTo(303);
        assertThat(gadRun.headers().firstValue("Location").orElse(""))
                .startsWith("/state-reporting/cepi?runId=")
                .contains("notice=run_generated");

        HttpResponse<String> repTab = admin.get("/state-reporting/cepi/exports/rep-tab?collectionType=rep_fall");
        assertThat(repTab.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(repTab);
        assertThat(repTab.headers().firstValue("Content-Disposition").orElse("")).contains("attachment");

        HttpResponse<String> cteisCsv = admin.get("/state-reporting/cepi/exports/cteis.csv");
        assertThat(cteisCsv.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(cteisCsv);
        assertThat(cteisCsv.headers().firstValue("Content-Type").orElse("")).contains("text/csv");
        assertThat(cteisCsv.headers().firstValue("Content-Disposition").orElse("")).contains("attachment");
    }

    @Test
    @Order(5)
    void form4061WorksheetsCalculateCertifyAndDownloadPacketEndToEnd() throws Exception {
        Browser admin = signedIn("admin@comp.test");
        HttpResponse<String> wsPage = admin.get("/state-reporting/cepi/worksheets?auditId=" + auditId);
        assertThat(wsPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(wsPage);
        assertRenderedHtmlHygiene(wsPage.body());

        // 1. Calculate & save DS-4061, Worksheet A, and Worksheet B
        HttpResponse<String> calcResp = admin.post(
                "/state-reporting/cepi/worksheets/calculate",
                Map.of(
                        "_csrf", extractCsrf(wsPage.body()),
                        "auditId", String.valueOf(auditId)));
        assertThat(calcResp.statusCode()).isEqualTo(303);
        assertThat(calcResp.headers().firstValue("Location"))
                .hasValue("/state-reporting/cepi/worksheets?auditId=" + auditId + "&notice=worksheets_calculated");

        HttpResponse<String> afterCalc = admin.get(
                "/state-reporting/cepi/worksheets?auditId=" + auditId + "&notice=worksheets_calculated");
        assertThat(afterCalc.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(afterCalc);
        assertRenderedHtmlHygiene(afterCalc.body());
        assertThat(afterCalc.body())
                .contains("data-toast")
                .contains("Form DS-4061 Summary")
                .contains("Worksheet A")
                .contains("Worksheet B")
                .contains("2.0000")
                .contains("1.4000")
                .contains("0.6000")
                .doesNotContain("Alvarez")
                .doesNotContain("Osei");

        // 2. Certify first worksheet row
        long worksheetId = extractFirstCertifyWorksheetId(afterCalc.body());
        HttpResponse<String> certResp = admin.post(
                "/state-reporting/cepi/worksheets/" + worksheetId + "/certify",
                Map.of(
                        "_csrf", extractCsrf(afterCalc.body()),
                        "auditId", String.valueOf(auditId)));
        assertThat(certResp.statusCode()).isEqualTo(303);
        assertThat(certResp.headers().firstValue("Location"))
                .hasValue("/state-reporting/cepi/worksheets?auditId=" + auditId + "&notice=worksheet_certified");

        HttpResponse<String> afterCert = admin.get(
                "/state-reporting/cepi/worksheets?auditId=" + auditId + "&notice=worksheet_certified");
        assertThat(afterCert.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(afterCert.body());
        assertThat(afterCert.body()).contains("Certified");

        // 3. Download aggregate PDF and CSV packets
        HttpResponse<byte[]> pdfResp = admin.getBytes("/state-reporting/cepi/worksheets/" + auditId + "/packet.pdf");
        assertThat(pdfResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(pdfResp);
        assertThat(pdfResp.headers().firstValue("Content-Type").orElse("")).contains("application/pdf");
        assertThat(pdfResp.headers().firstValue("Content-Disposition").orElse("")).contains("attachment");
        assertThat(pdfResp.headers().firstValue("X-Content-SHA256").orElse("")).isNotBlank();
        assertThat(pdfResp.body().length).isGreaterThan(100);
        String pdfHeader = new String(pdfResp.body(), 0, 5, StandardCharsets.US_ASCII);
        assertThat(pdfHeader).isEqualTo("%PDF-");

        HttpResponse<String> csvResp = admin.get("/state-reporting/cepi/worksheets/" + auditId + "/packet.csv");
        assertThat(csvResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(csvResp);
        assertThat(csvResp.headers().firstValue("Content-Type").orElse("")).contains("text/csv");
        assertThat(csvResp.headers().firstValue("Content-Disposition").orElse("")).contains("attachment");
        assertThat(csvResp.headers().firstValue("X-Content-SHA256").orElse("")).isNotBlank();
        assertThat(csvResp.body())
                .contains("DS-4061")
                .contains("WORKSHEET_A")
                .contains("WORKSHEET_B")
                .contains("2.0000")
                .doesNotContain("Alvarez")
                .doesNotContain("Osei");
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static long extractFirstGadRowId(String html) {
        Matcher m = Pattern.compile("/state-reporting/cepi/gad/(\\d+)/update").matcher(html);
        assertThat(m.find()).as("GAD update action URL present").isTrue();
        return Long.parseLong(m.group(1));
    }

    private static long extractFirstCertifyWorksheetId(String html) {
        Matcher m = Pattern.compile("/state-reporting/cepi/worksheets/(\\d+)/certify").matcher(html);
        assertThat(m.find()).as("Worksheet certify action URL present").isTrue();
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
                .doesNotContain("<svg")
                .doesNotContain(DISALLOWED_HEX_A)
                .doesNotContain(DISALLOWED_HEX_B)
                .doesNotContain(DISALLOWED_HUE_TOKEN)
                .doesNotContain("app-button--raised")
                .doesNotContain("app-button--outlined")
                .doesNotContain("tier--3");

        Matcher titleMatcher = TITLE_TAG.matcher(html);
        assertThat(titleMatcher.find()).as("<title> present").isTrue();
        String title = titleMatcher.group(1);
        assertThat(title)
                .as("<title> must be PII-free")
                .doesNotContain("Alvarez")
                .doesNotContain("Osei")
                .doesNotContain("ST-COMP-")
                .doesNotContain("ST-XML-")
                .doesNotContain("1000000011")
                .doesNotContain("1000000099");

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

        HttpResponse<byte[]> getBytes(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "*/*");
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
    @ComponentScan(basePackages = "org.hydrogen.domain.cepi")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        CepiWorkbenchController.class,
        CountDayWorksheetService.class,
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
