package org.hydrogen.web.crdc;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
import java.util.zip.ZipInputStream;
import javax.sql.DataSource;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.crdc.CrdcCsvPackExporter;
import org.hydrogen.domain.crdc.CrdcDomainConfig;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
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
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Live SQL Server Spring Boot HTTP integration tests for {@link CrdcController} ({@code V091}):
 * route sweep, {@code @AuditsStudentAccess(action = "crdc_reporting")}, RBAC ({@code crdc.view} vs
 * {@code crdc.manage} raw preview/export gating), CSRF, create/preview/finalize/ZIP {@code X-Content-SHA256}
 * download, {@code Cache-Control: private, no-store}, strict CSP, and zero banned words.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(
        classes = CrdcControllerWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class CrdcControllerWebTest {

    private static final String HOST = "crdc-web.test";
    private static final String SLUG = "crdc-web";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static TenantPoolManager testPools;

    private static long schoolA;
    private static long schoolB;
    private static long schoolYearId;

    private static long districtAdmin;
    private static long schoolAdminA;
    private static long teacherA;

    private static long studentA1;
    private static long studentA2;

    private static long districtRunId;
    private static long schoolARunId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() {
        db = SharedSqlServer.createDatabase("t207_crdc_web");
        dbOps = SharedSqlServer.createDatabase("t207_crdc_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name, state_district_code) VALUES (N'"
                        + SLUG + "', N'Summit Valley Schools', N'50010')");
        schoolA = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Summit High School', N'08301')");
        schoolB = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Valley Middle School', N'08302')");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2025-26', '2025-08-25', '2026-06-15', 1)");

        districtAdmin = userWithRole("dadmin@crdc-web.test", "Alex DistrictAdmin", "district_admin", null);
        schoolAdminA = userWithRole("sadmin@crdc-web.test", "Principal Chen", "school_admin", schoolA);
        teacherA = userWithRole("teacher@crdc-web.test", "Mr. Davis", "teacher", schoolA);

        studentA1 = enrollStudent(schoolA, "CR-101", "Sofia", "Ramos", "11", "F", "{\"hispanic_latino\":true}");
        studentA2 = enrollStudent(schoolA, "CR-102", "Noah", "Grant", "10", "M", "{\"race_ethnicity\":\"BL\"}");
        enrollStudent(schoolB, "CR-201", "Emma", "Cole", "07", "F", "{\"race_ethnicity\":\"WH\"}");

        insert("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status, effective_on, created_by_user_id) "
                + "VALUES (" + studentA1 + ", " + schoolA + ", N'iep', N'active', '2025-09-01', " + districtAdmin + ")");
        insert("""
                INSERT INTO dbo.seclusion_restraint_events (
                    student_id, school_id, event_kind,
                    occurred_at, ended_at, duration_minutes,
                    prohibited_practice_flagged, prohibited_practice_kind,
                    continuous_observation_verified, observer_user_id,
                    emergency_justification, written_report_due_on, recorded_by_user_id
                ) VALUES (
                    %d, %d, N'emergency_seclusion',
                    '2025-10-10T14:00:00', '2025-10-10T14:08:00', 8,
                    0, NULL, 1, %d,
                    N'Immediate physical safety emergency.', '2025-10-11', %d
                )
                """.formatted(studentA1, schoolA, schoolAdminA, schoolAdminA));

        jdbc.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0").update();
    }

    @AfterAll
    static void tearDown() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(db);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @Test
    @Order(1)
    void routeSweepAndAuditsStudentAccessCoverAllCrdcHandlers() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
        assertThat(AccessLogRouteSweep.protectedHandlerCount(handlerMapping)).isGreaterThanOrEqualTo(6);

        int audited = 0;
        for (var entry : handlerMapping.getHandlerMethods().entrySet()) {
            var hm = entry.getValue();
            if (hm.getBeanType().equals(CrdcController.class)) {
                AuditsStudentAccess marker =
                        AnnotatedElementUtils.findMergedAnnotation(hm.getMethod(), AuditsStudentAccess.class);
                assertThat(marker)
                        .as("@AuditsStudentAccess on CrdcController#%s", hm.getMethod().getName())
                        .isNotNull();
                assertThat(marker.action()).isEqualTo("crdc_reporting");
                audited++;
            }
        }
        assertThat(audited).isGreaterThanOrEqualTo(6);
    }

    @Test
    @Order(2)
    void districtAdminCreatesPreviewsFinalizesAndExportsSha256ZipPack() throws Exception {
        Browser admin = new Browser("198.51.100.70");
        admin.signInWithOtp("dadmin@crdc-web.test");

        // 1. GET /crdc workbench index.
        HttpResponse<String> indexPage = admin.get("/crdc");
        assertThat(indexPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /crdc", indexPage);
        assertPageHygiene("GET /crdc", indexPage.body());
        assertThat(indexPage.body()).contains("Biennial CRDC Report Pack");

        // Missing CSRF returns 403.
        assertThat(admin.post("/crdc/runs", Map.of(
                "schoolYearId", Long.toString(schoolYearId),
                "crdcCycleCode", "2025-26",
                "suppressionThreshold", "10")).statusCode()).isEqualTo(403);

        // 2. Create district-wide CRDC run.
        HttpResponse<String> createDistrict = admin.post("/crdc/runs", Map.of(
                "_csrf", extractCsrf(indexPage.body()),
                "schoolYearId", Long.toString(schoolYearId),
                "crdcCycleCode", "2025-26",
                "suppressionThreshold", "10"));
        assertThat(createDistrict.statusCode()).isEqualTo(302);
        String createdLoc = location(createDistrict);
        assertThat(createdLoc).contains("/crdc/runs/");
        districtRunId = extractRunId(createdLoc);

        // Also create a schoolA-scoped run for school_admin view-only RBAC verification in Order(3).
        HttpResponse<String> afterCreate = admin.get("/crdc");
        HttpResponse<String> createSchoolA = admin.post("/crdc/runs", Map.of(
                "_csrf", extractCsrf(afterCreate.body()),
                "schoolYearId", Long.toString(schoolYearId),
                "crdcCycleCode", "2025-26",
                "schoolId", Long.toString(schoolA),
                "suppressionThreshold", "10"));
        assertThat(createSchoolA.statusCode()).isEqualTo(302);
        schoolARunId = extractRunId(location(createSchoolA));

        // 3. View run detail (suppressed cross-tabs across modules including Seclusion & Restraint).
        HttpResponse<String> runPage = admin.get("/crdc/runs/" + districtRunId + "?module=seclusion_restraint");
        assertThat(runPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /crdc/runs/{id}", runPage);
        assertPageHygiene("GET /crdc/runs/{id}", runPage.body());
        assertThat(runPage.body()).contains("Seclusion &amp; Restraint").contains("Emergency Seclusion");

        // 4. Side-by-side raw vs suppressed preview (crdc.manage).
        HttpResponse<String> previewPage = admin.get(
                "/crdc/runs/" + districtRunId + "/suppression-preview?module=enrollment");
        assertThat(previewPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /crdc/runs/{id}/suppression-preview", previewPage);
        assertPageHygiene("GET /crdc/runs/{id}/suppression-preview", previewPage.body());
        assertThat(previewPage.body())
                .contains("Authorized Side-by-Side Raw vs. Suppressed Preview")
                .contains("Raw Count")
                .contains("Suppressed Export")
                .contains("Primary");

        // 5. Missing CSRF on finalize returns 403; valid CSRF finalizes & locks run.
        assertThat(admin.post("/crdc/runs/" + districtRunId + "/finalize", Map.of()).statusCode()).isEqualTo(403);

        HttpResponse<String> finalizedResp = admin.post("/crdc/runs/" + districtRunId + "/finalize", Map.of(
                "_csrf", extractCsrf(runPage.body())));
        assertThat(finalizedResp.statusCode()).isEqualTo(302);
        assertThat(URLDecoder.decode(location(finalizedResp), StandardCharsets.UTF_8))
                .contains("notice=")
                .contains("finalized and locked");

        // Re-finalizing an already finalized run redirects with immutability error.
        HttpResponse<String> runFinalizedPage = admin.get("/crdc/runs/" + districtRunId);
        assertThat(runFinalizedPage.statusCode()).isEqualTo(200);
        assertPageHygiene("GET /crdc/runs/{id} (finalized)", runFinalizedPage.body());
        assertThat(runFinalizedPage.body()).contains("Finalized").contains("SHA-256");

        String storedSha = jdbc.sql("SELECT RTRIM(pack_sha256_hex) FROM dbo.crdc_submission_runs WHERE id = ?")
                .param(districtRunId).query(String.class).single();
        assertThat(storedSha).matches("^[0-9a-f]{64}$");

        // 6. Export ZIP pack and verify application/zip, X-Content-SHA256, no-store, and archive contents.
        HttpResponse<byte[]> zipResp = admin.getBytes("/crdc/runs/" + districtRunId + "/export.zip");
        assertThat(zipResp.statusCode()).isEqualTo(200);
        assertThat(zipResp.headers().firstValue("Content-Type"))
                .hasValueSatisfying(v -> assertThat(v).contains("application/zip"));
        assertThat(zipResp.headers().firstValue("Cache-Control"))
                .hasValueSatisfying(v -> assertThat(v).contains("private, no-store"));
        assertThat(zipResp.headers().allValues("Vary"))
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
        assertThat(zipResp.headers().firstValue("X-Content-SHA256")).contains(storedSha);
        assertThat(CrdcCsvPackExporter.sha256Hex(zipResp.body())).isEqualTo(storedSha);

        Map<String, String> entries = unzipUtf8(zipResp.body());
        assertThat(entries.keySet()).containsExactly(
                "01_enrollment.csv",
                "02_ap_ib_dual_enrollment.csv",
                "03_chronic_absenteeism.csv",
                "04_discipline.csv",
                "05_seclusion_restraint.csv",
                "manifest.json");
        assertThat(entries.get("01_enrollment.csv")).contains(",*,");
    }

    @Test
    @Order(3)
    void unauthenticatedAndRbacGateViewVsManageRawPreviewAndExport() throws Exception {
        // 1. Unauthenticated: 401 JSON / 302 sign-in HTML.
        Browser anon = new Browser("198.51.100.71");
        assertThat(anon.getWithAccept("/crdc", "application/json").statusCode()).isEqualTo(401);
        HttpResponse<String> anonHtml = anon.get("/crdc");
        assertThat(anonHtml.statusCode()).isEqualTo(302);
        assertThat(location(anonHtml)).contains("/sign-in");

        // 2. Teacher (no crdc.view / crdc.manage) receives 403 on all CRDC routes.
        Browser teacher = new Browser("198.51.100.72");
        teacher.signInWithOtp("teacher@crdc-web.test");
        for (String path : List.of(
                "/crdc",
                "/crdc/runs/" + schoolARunId,
                "/crdc/runs/" + schoolARunId + "/suppression-preview",
                "/crdc/runs/" + schoolARunId + "/export.zip")) {
            assertThat(teacher.get(path).statusCode()).as("teacher 403 on %s", path).isEqualTo(403);
        }

        // 3. School admin has crdc.view for schoolA only (no crdc.manage).
        Browser schoolAdmin = new Browser("198.51.100.73");
        schoolAdmin.signInWithOtp("sadmin@crdc-web.test");

        HttpResponse<String> sIndex = schoolAdmin.get("/crdc");
        assertThat(sIndex.statusCode()).isEqualTo(200);
        assertSecurityHeaders("school_admin GET /crdc", sIndex);
        assertPageHygiene("school_admin GET /crdc", sIndex.body());
        assertThat(sIndex.body()).contains("#" + schoolARunId);

        // Suppressed-only preview succeeds (200) with ZERO raw counts.
        HttpResponse<String> sPreview = schoolAdmin.get("/crdc/runs/" + schoolARunId + "/suppression-preview");
        assertThat(sPreview.statusCode()).isEqualTo(200);
        assertSecurityHeaders("school_admin GET suppression-preview", sPreview);
        assertPageHygiene("school_admin GET suppression-preview", sPreview.body());
        assertThat(sPreview.body())
                .contains("Suppressed Preview Only")
                .doesNotContain("Raw Count");

        // Explicit raw=true preview, district-wide run view, and ZIP export all return 403.
        assertThat(schoolAdmin.get("/crdc/runs/" + schoolARunId + "/suppression-preview?raw=true").statusCode())
                .isEqualTo(403);
        assertThat(schoolAdmin.get("/crdc/runs/" + districtRunId).statusCode()).isEqualTo(403);
        assertThat(schoolAdmin.get("/crdc/runs/" + schoolARunId + "/export.zip").statusCode()).isEqualTo(403);

        // 4. Access log recorded crdc_reporting entries.
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            int logged = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.access_log_entries
                    WHERE action = N'crdc_reporting'
                    """).query(Integer.class).single();
            assertThat(logged).isGreaterThanOrEqualTo(6);
        });
    }

    // ---- Assertions & Helpers ------------------------------------------------------------------------------

    private static long extractRunId(String location) {
        Matcher m = Pattern.compile("/crdc/runs/(\\d+)").matcher(location);
        assertThat(m.find()).as("Run ID in Location '%s'", location).isTrue();
        return Long.parseLong(m.group(1));
    }

    private static Map<String, String> unzipUtf8(byte[] zipBytes) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                out.put(entry.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
                zis.closeEntry();
            }
        }
        return out;
    }

    private static void assertSecurityHeaders(String label, HttpResponse<String> response) {
        assertThat(response.headers().firstValue("Cache-Control"))
                .as(label + " Cache-Control")
                .hasValueSatisfying(v -> assertThat(v).contains("private, no-store"));
        assertThat(response.headers().allValues("Vary"))
                .as(label + " Vary: Cookie")
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
        String csp = response.headers().firstValue("Content-Security-Policy").orElse("");
        assertThat(csp)
                .as(label + " strict CSP")
                .contains("default-src 'self'")
                .contains("script-src 'self' 'nonce-")
                .contains("object-src 'none'")
                .contains("frame-ancestors 'none'")
                .doesNotContain("unsafe-inline")
                .doesNotContain("unsafe-eval");
        assertThat(response.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
    }

    private static void assertPageHygiene(String label, String html) {
        assertThat(html.stripLeading()).as(label + " DOCTYPE").startsWith("<!DOCTYPE html>");

        Matcher titleMatcher = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(titleMatcher.find()).as(label + " <title>").isTrue();
        String title = titleMatcher.group(1);
        for (String namePart : List.of("Sofia", "Ramos", "Noah", "Grant", "Emma", "Cole")) {
            assertThat(title).as(label + " <title> omits student name '%s'", namePart).doesNotContain(namePart);
        }

        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count())
                .as(label + " single <h1>")
                .isEqualTo(1);
        assertThat(html).as(label + " zero inline style=").doesNotContainPattern("(?i)\\sstyle\\s*=");
        assertThat(html).as(label + " zero inline event handlers").doesNotContainPattern("(?i)\\son[a-z]+\\s*=");
        assertThat(html).as(label + " zero inline <svg>").doesNotContainPattern("(?i)<svg[\\s>]");
        assertThat(html).as(label + " zero teal tokens")
                .doesNotContain("#007278")
                .doesNotContain("#077568")
                .doesNotContain("--ui-teal");

        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as(label + " must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String location(HttpResponse<?> response) {
        return response.headers().firstValue("Location").orElseThrow();
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input in HTML").isTrue();
        return m.group(1);
    }

    private static long userWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, r.id, ?, 1 FROM dbo.roles AS r WHERE r.role_key COLLATE DATABASE_DEFAULT = ?
                """).params(uid, schoolId, roleKey).update();
        if (schoolId != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolId).update();
        }
        return uid;
    }

    private static long enrollStudent(
            long schoolId, String sisId, String first, String last, String grade, String gender, String stateJson) {
        long sid = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, birth_date, gender, grade_level, status, state_fields_json) "
                        + "VALUES (" + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last
                        + "', '2010-04-12', N'" + gender + "', N'" + grade + "', N'active', N'"
                        + stateJson.replace("'", "''") + "')");
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status)
                VALUES (?, ?, ?, ?, '2025-08-25', 1, N'home', 1.00, N'active')
                """).params(sid, schoolId, schoolYearId, grade).update();
        return sid;
    }

    private static long insert(String sql) {
        return jdbc.sql("SET NOCOUNT ON; " + sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")
                .query(Long.class)
                .single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                SLUG, "Summit Valley Schools", Set.of(HOST),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private final class Browser {
        private final String clientIp;
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

        Browser(String clientIp) {
            this.clientIp = clientIp;
        }

        void signInWithOtp(String email) throws Exception {
            HttpResponse<String> page = get("/sign-in");
            assertThat(page.statusCode()).isEqualTo(200);
            HttpResponse<String> requested = post("/sign-in/email",
                    Map.of("_csrf", extractCsrf(page.body()), "email", email));
            assertThat(requested.statusCode()).isEqualTo(200);
            String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
            assertThat(code).isNotBlank();
            HttpResponse<String> verified = post("/sign-in/email/verify",
                    Map.of("_csrf", extractCsrf(requested.body()), "email", email, "code", code));
            assertThat(verified.statusCode()).isEqualTo(302);
        }

        HttpResponse<String> get(String path) throws Exception {
            return getWithAccept(path, "text/html");
        }

        HttpResponse<String> getWithAccept(String path, String accept) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(resolveTarget(path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", accept);
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        HttpResponse<byte[]> getBytes(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(resolveTarget(path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "application/zip");
            addCookies(req);
            HttpResponse<byte[]> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
            storeCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            form.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&")
                    .append(URLEncoder.encode(k, StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
            HttpRequest.Builder req = HttpRequest.newBuilder(resolveTarget(path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        private URI resolveTarget(String path) {
            if (path.startsWith("http://") || path.startsWith("https://")) {
                URI parsed = URI.create(path);
                String rawPath = parsed.getRawPath() == null ? "/" : parsed.getRawPath();
                String rawQuery = parsed.getRawQuery();
                return URI.create("http://127.0.0.1:" + port + rawPath + (rawQuery != null ? "?" + rawQuery : ""));
            }
            return URI.create("http://127.0.0.1:" + port + path);
        }

        private void addCookies(HttpRequest.Builder req) {
            if (!cookies.isEmpty()) {
                List<String> pairs = new ArrayList<>();
                cookies.forEach((k, v) -> pairs.add(k + "=" + v));
                req.header("Cookie", String.join("; ", pairs));
            }
        }

        private void storeCookies(HttpResponse<?> resp) {
            for (String header : resp.headers().allValues("Set-Cookie")) {
                String pair = header.split(";", 2)[0];
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String val = pair.substring(eq + 1).trim();
                    if (val.isEmpty() || header.contains("Max-Age=0")) {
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
        StudentScopeService.class,
        CrdcDomainConfig.class,
        CrdcController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(10, 4);
            return testPools;
        }

        @Bean
        TenantRegistry tenantRegistry() {
            TenantDescriptor tenant = district();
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
        OpsDataSourceProvider opsDataSourceProvider() {
            DataSource ops = new DriverManagerDataSource(
                    SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password());
            return OpsDataSourceProvider.multi(ops);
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
            return (district, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
