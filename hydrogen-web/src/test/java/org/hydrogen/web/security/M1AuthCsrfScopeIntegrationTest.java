package org.hydrogen.web.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.Base32;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.auth.TotpCodes;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.district.RolesController;
import org.hydrogen.web.students.QuickJumpController;
import org.hydrogen.web.students.StudentEnrollmentsController;
import org.hydrogen.web.students.StudentGuardiansController;
import org.hydrogen.web.students.StudentWeb;
import org.hydrogen.web.students.StudentsController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.RootController;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Full M1 vertical integration test: real Spring Security + Spring Session JDBC + CSRF + Root redirect +
 * Role Editor + Student/Guardian/Enrollment/QuickJump + StudentScopeService against SQL Server 2022.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = M1AuthCsrfScopeIntegrationTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class M1AuthCsrfScopeIntegrationTest {

    private static String DB_A;
    private static String DB_B;
    private static String DB_OPS;
    private static TenantPoolManager testPools;
    private static DistrictSessionRepository testSessionRepo;
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.US_ASCII));

    private static final Pattern TOTP_SECRET = Pattern.compile("data-totp-secret=\"([A-Z2-7]+)\"");
    private static final Pattern RECOVERY_CODE = Pattern.compile("data-recovery-code>([a-z2-7]{4}-[a-z2-7]{4}-[a-z2-7]{4})<");

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();
    static final Map<String, Deque<String>> RECOVERY_CODES = new ConcurrentHashMap<>();

    @Value("${local.server.port}")
    int port;

    private static long schoolAId;
    private static long schoolBId;
    private static long studentAId;
    private static long studentBId;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws Exception {
        OTP_CODES.clear();
        DB_A = SharedSqlServer.createDatabase("m1_int_a");
        DB_B = SharedSqlServer.createDatabase("m1_int_b");
        DB_OPS = SharedSqlServer.createDatabase("m1_int_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district("district-a", DB_A), district("district-b", DB_B)), 2);
        migrator.migrateOps(SharedSqlServer.dataSource(DB_OPS));

        execute(DB_A, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'district-a', N'District A');
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1);
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Alder Ridge High School'), (1, N'Cedar Creek Elementary');
                INSERT INTO dbo.users (email, display_name) VALUES
                    (N'admin@a.test', N'Dana Admin'),
                    (N'registrar.a@a.test', N'Riley Registrar');
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, NULL FROM dbo.users u, dbo.roles r
                    WHERE u.email = N'admin@a.test' AND r.role_key = N'district_admin';
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, s.id FROM dbo.users u, dbo.roles r, dbo.schools s
                    WHERE u.email = N'registrar.a@a.test' AND r.role_key = N'registrar' AND s.name = N'Alder Ridge High School';
                INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, last_name, birth_date, grade_level, status)
                    SELECT s.id, N'A-1001', N'9940281741', N'Maya', N'Hernandez', '2010-03-14', N'11', N'active'
                    FROM dbo.schools s WHERE s.name = N'Alder Ridge High School';
                INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, last_name, birth_date, grade_level, status)
                    SELECT s.id, N'A-2001', N'9940281742', N'Liam', N'Brooks', '2015-06-21', N'05', N'active'
                    FROM dbo.schools s WHERE s.name = N'Cedar Creek Elementary';
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte)
                    SELECT st.id, st.school_id, sy.id, st.grade_level, '2026-08-25', N'active', 1, N'home', 1.00
                    FROM dbo.students st CROSS JOIN dbo.school_years sy;
                """);
        execute(DB_B, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'district-b', N'District B');
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1);
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Birchwood Middle School');
                INSERT INTO dbo.users (email, display_name) VALUES (N'admin@b.test', N'Devon Admin');
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, NULL FROM dbo.users u, dbo.roles r
                    WHERE u.email = N'admin@b.test' AND r.role_key = N'district_admin';
                """);

        schoolAId = queryLong(DB_A, "SELECT id FROM dbo.schools WHERE name = N'Alder Ridge High School'");
        schoolBId = queryLong(DB_A, "SELECT id FROM dbo.schools WHERE name = N'Cedar Creek Elementary'");
        studentAId = queryLong(DB_A, "SELECT id FROM dbo.students WHERE sis_id = N'A-1001'");
        studentBId = queryLong(DB_A, "SELECT id FROM dbo.students WHERE sis_id = N'A-2001'");
    }

    @AfterAll
    static void cleanup() {
        if (testSessionRepo != null) {
            testSessionRepo.close();
            testSessionRepo = null;
        }
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(DB_A);
        SharedSqlServer.dropDatabaseQuietly(DB_B);
        SharedSqlServer.dropDatabaseQuietly(DB_OPS);
    }

    @Test
    void rootRedirectsAnonymousToSignInAndAuthenticatedToHome() throws Exception {
        Browser browser = new Browser("district-a.test", "198.51.100.10");

        HttpResponse<String> anonRoot = browser.get("/");
        assertThat(anonRoot.statusCode()).isEqualTo(302);
        assertThat(anonRoot.headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l).endsWith("/sign-in"));

        browser.signInWithOtp("admin@a.test");
        HttpResponse<String> authedRoot = browser.get("/");
        assertThat(authedRoot.statusCode()).isEqualTo(302);
        assertThat(authedRoot.headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l).endsWith("/home"));
    }

    @Test
    void schoolARegistrarSeesSchoolAStudentGets403OnSchoolBAndCsrfIsEnforcedOnEveryPost() throws Exception {
        Browser registrar = new Browser("district-a.test", "198.51.100.20");
        registrar.signInWithOtp("registrar.a@a.test");

        // Sees School A student with signed-in user chrome & sign-out form.
        HttpResponse<String> recordA = registrar.get("/students/" + studentAId + "/record");
        assertThat(recordA.statusCode()).isEqualTo(200);
        assertThat(recordA.body()).contains("Hernandez, Maya").contains("Riley Registrar").contains("action=\"/sign-out\"");

        // Gets 403 Forbidden on School B student and never leaks student data.
        HttpResponse<String> recordB = registrar.get("/students/" + studentBId + "/record");
        assertThat(recordB.statusCode()).isEqualTo(403);
        assertThat(recordB.body()).doesNotContain("Brooks").doesNotContain("A-2001");

        // Search and Quick Jump hide School B student.
        HttpResponse<String> list = registrar.get("/students");
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body()).contains("Hernandez").doesNotContain("Brooks");
        HttpResponse<String> jumpB = registrar.get("/quick-jump?q=A-2001");
        assertThat(jumpB.statusCode()).isEqualTo(303);
        assertThat(jumpB.headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l).doesNotContain("/students/" + studentBId));

        // POST without CSRF token gets 403 Forbidden.
        HttpResponse<String> editPage = registrar.get("/students/" + studentAId + "/edit");
        assertThat(editPage.statusCode()).isEqualTo(200);
        String csrfToken = extractCsrf(editPage.body());
        assertThat(csrfToken).isNotBlank();

        Map<String, String> editForm = new LinkedHashMap<>();
        editForm.put("firstName", "Maya");
        editForm.put("lastName", "Hernandez");
        editForm.put("preferredFirstName", "Mia");
        editForm.put("sisId", "A-1001");
        editForm.put("stateStudentId", "9940281741");
        editForm.put("birthDate", "2010-03-14");

        HttpResponse<String> forged = registrar.post("/students/" + studentAId + "/edit", editForm);
        assertThat(forged.statusCode()).isEqualTo(403);

        // POST with valid CSRF token succeeds (303) and saves the edit.
        editForm.put("_csrf", csrfToken);
        HttpResponse<String> saved = registrar.post("/students/" + studentAId + "/edit", editForm);
        assertThat(saved.statusCode()).isEqualTo(303);
        assertThat(registrar.get("/students/" + studentAId + "/record").body()).contains("Mia");

        // School-A registrar posting with valid CSRF to School-B student still gets 403 from StudentScope.
        Map<String, String> forgedScope = new LinkedHashMap<>();
        forgedScope.put("_csrf", csrfToken);
        forgedScope.put("firstName", "Hacked");
        forgedScope.put("lastName", "Brooks");
        forgedScope.put("sisId", "A-2001");
        assertThat(registrar.post("/students/" + studentBId + "/edit", forgedScope).statusCode()).isEqualTo(403);

        // School-A registrar cannot create a student at School B even with valid CSRF.
        HttpResponse<String> newPage = registrar.get("/students/new");
        assertThat(newPage.statusCode()).isEqualTo(200);
        assertThat(newPage.body()).contains("Alder Ridge High School").doesNotContain("Cedar Creek Elementary");
        Map<String, String> createInB = new LinkedHashMap<>();
        createInB.put("_csrf", extractCsrf(newPage.body()));
        createInB.put("firstName", "Sneaky");
        createInB.put("lastName", "Student");
        createInB.put("birthDate", "2014-01-01");
        createInB.put("schoolId", Long.toString(schoolBId));
        createInB.put("gradeLevel", "05");
        createInB.put("entryDate", "2026-09-01");
        createInB.put("fte", "1.00");
        createInB.put("role", "home");
        assertThat(registrar.post("/students", createInB).statusCode()).isEqualTo(403);

        // Creating at School A with valid CSRF succeeds.
        createInB.put("schoolId", Long.toString(schoolAId));
        HttpResponse<String> created = registrar.post("/students", createInB);
        assertThat(created.statusCode()).isEqualTo(303);
        assertThat(created.headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l).matches("/students/\\d+/record\\?notice=created"));
    }

    @Test
    void districtAdminRoleEditorFormsRequireCsrfAndSucceedWithToken() throws Exception {
        Browser admin = new Browser("district-a.test", "198.51.100.30");
        admin.signInWithOtp("admin@a.test");

        HttpResponse<String> rolesPage = admin.get("/district/roles");
        assertThat(rolesPage.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(rolesPage.body());
        assertThat(csrf).isNotBlank();

        // Missing CSRF rejected with 403.
        assertThat(admin.post("/district/roles", Map.of("name", "No Csrf Role", "reach", "none")).statusCode()).isEqualTo(403);

        // Valid CSRF creates role (303).
        HttpResponse<String> created = admin.post("/district/roles", Map.of(
                "_csrf", csrf,
                "name", "Csrf Verified Role",
                "description", "Created via CSRF-protected form",
                "reach", "open_enrollments"));
        assertThat(created.statusCode()).isEqualTo(303);

        // Sign-out without CSRF gets 403; with CSRF succeeds (302) and invalidates session.
        assertThat(admin.post("/sign-out", Map.of()).statusCode()).isEqualTo(403);
        HttpResponse<String> signedOut = admin.post("/sign-out", Map.of("_csrf", csrf));
        assertThat(signedOut.statusCode()).isEqualTo(302);
        assertThat(admin.get("/students").statusCode()).isEqualTo(302);
    }

    @Test
    void schoolScopedRegistrarCannotMutateOtherSchoolEnrollmentsOrDuplicateOutOfScopeStudents() throws Exception {
        // Seed a shared-time student enrolled at BOTH School A (0.60) and School B (0.40), plus an attendance_clerk.
        execute(DB_A, """
                INSERT INTO dbo.users (email, display_name) VALUES (N'clerk.a@a.test', N'Casey Clerk');
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT u.id, r.id, s.id FROM dbo.users u, dbo.roles r, dbo.schools s
                    WHERE u.email = N'clerk.a@a.test' AND r.role_key = N'attendance_clerk' AND s.name = N'Alder Ridge High School';
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, birth_date, grade_level, status)
                    SELECT s.id, N'A-SHARED', N'Sam', N'SharedTime', '2010-05-05', N'11', N'active'
                    FROM dbo.schools s WHERE s.name = N'Alder Ridge High School';
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte)
                    SELECT st.id, sc.id, sy.id, N'11', '2026-08-25', N'active', 1, N'home', 0.60
                    FROM dbo.students st, dbo.schools sc, dbo.school_years sy
                    WHERE st.sis_id = N'A-SHARED' AND sc.name = N'Alder Ridge High School' AND sy.is_current = 1;
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte)
                    SELECT st.id, sc.id, sy.id, N'11', '2026-08-25', N'active', 0, N'operating_shared_time', 0.40
                    FROM dbo.students st, dbo.schools sc, dbo.school_years sy
                    WHERE st.sis_id = N'A-SHARED' AND sc.name = N'Cedar Creek Elementary' AND sy.is_current = 1;
                """);
        long sharedStudentId = queryLong(DB_A, "SELECT id FROM dbo.students WHERE sis_id = N'A-SHARED'");
        long enrollAId = queryLong(DB_A,
                "SELECT id FROM dbo.enrollments WHERE student_id = " + sharedStudentId + " AND school_id = " + schoolAId);
        long enrollBId = queryLong(DB_A,
                "SELECT id FROM dbo.enrollments WHERE student_id = " + sharedStudentId + " AND school_id = " + schoolBId);

        Browser registrar = new Browser("district-a.test", "198.51.100.40");
        registrar.signInWithOtp("registrar.a@a.test");

        HttpResponse<String> enrollPage = registrar.get("/students/" + sharedStudentId + "/enrollments");
        assertThat(enrollPage.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(enrollPage.body());

        // C1: School-A registrar CANNOT change, withdraw, or transfer the School-B enrollment -> 403
        assertThat(registrar.post("/students/" + sharedStudentId + "/enrollments/" + enrollBId, Map.of(
                "_csrf", csrf, "gradeLevel", "12", "fte", "0.25", "role", "operating_shared_time")).statusCode())
                .isEqualTo(403);
        assertThat(registrar.post("/students/" + sharedStudentId + "/enrollments/" + enrollBId + "/withdraw", Map.of(
                "_csrf", csrf, "date", "2026-10-01", "exitCode", "01")).statusCode())
                .isEqualTo(403);
        assertThat(registrar.post("/students/" + sharedStudentId + "/enrollments/" + enrollBId + "/transfer", Map.of(
                "_csrf", csrf, "schoolId", Long.toString(schoolAId), "date", "2026-10-01")).statusCode())
                .isEqualTo(403);
        // C1: School-A registrar CANNOT transfer School-A enrollment INTO School B -> 403
        assertThat(registrar.post("/students/" + sharedStudentId + "/enrollments/" + enrollAId + "/transfer", Map.of(
                "_csrf", csrf, "schoolId", Long.toString(schoolBId), "date", "2026-10-01")).statusCode())
                .isEqualTo(403);

        // I2: School-A registrar trying to create a student matching out-of-scope School-B student (Liam Brooks, 2015-06-21)
        // is refused (422) with a non-PII message instead of silently creating a duplicate.
        HttpResponse<String> newPage = registrar.get("/students/new");
        assertThat(newPage.statusCode()).isEqualTo(200);
        Map<String, String> dupForm = new LinkedHashMap<>();
        dupForm.put("_csrf", extractCsrf(newPage.body()));
        dupForm.put("firstName", "Liam");
        dupForm.put("lastName", "Brooks");
        dupForm.put("birthDate", "2015-06-21");
        dupForm.put("schoolId", Long.toString(schoolAId));
        dupForm.put("gradeLevel", "05");
        dupForm.put("entryDate", "2026-09-01");
        dupForm.put("fte", "1.00");
        dupForm.put("role", "home");
        HttpResponse<String> dupResp = registrar.post("/students", dupForm);
        assertThat(dupResp.statusCode()).isEqualTo(422);
        assertThat(dupResp.body())
                .contains("outside your assigned schools")
                .doesNotContain("9940281742")
                .doesNotContain("A-2001")
                .doesNotContain("Cedar Creek Elementary");

        // I1: Attendance clerk (has students.edit_details, lacks enrollment_codes.record) cannot create students or mutate enrollments -> 403
        Browser clerk = new Browser("district-a.test", "198.51.100.41");
        clerk.signInWithOtp("clerk.a@a.test");
        assertThat(clerk.get("/students/new").statusCode()).isEqualTo(403);
        HttpResponse<String> clerkEnrollPage = clerk.get("/students/" + sharedStudentId + "/enrollments");
        assertThat(clerkEnrollPage.statusCode()).isEqualTo(200);
        assertThat(clerk.post("/students/" + sharedStudentId + "/enrollments/" + enrollAId + "/withdraw", Map.of(
                "_csrf", extractCsrf(clerkEnrollPage.body()), "date", "2026-10-01", "exitCode", "01")).statusCode())
                .isEqualTo(403);
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input in HTML").isTrue();
        return m.group(1);
    }

    private final class Browser {
        private final String host;
        private final String clientIp;
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

        Browser(String host, String clientIp) {
            this.host = host;
            this.clientIp = clientIp;
        }

        void signInWithOtp(String email) throws Exception {
            HttpResponse<String> page = get("/sign-in");
            assertThat(page.statusCode()).isEqualTo(200);
            String csrf = extractCsrf(page.body());
            HttpResponse<String> requested = post("/sign-in/email", Map.of("_csrf", csrf, "email", email));
            assertThat(requested.statusCode()).isEqualTo(200);
            String key = email.toLowerCase();
            String code = OTP_CODES.get(key);
            assertThat(code).as("OTP code delivered for " + email).isNotBlank();
            HttpResponse<String> verified = post("/sign-in/email/verify", Map.of(
                    "_csrf", extractCsrf(requested.body()),
                    "email", email,
                    "code", code));
            assertThat(verified.statusCode()).isEqualTo(302);
            String loc = verified.headers().firstValue("Location").orElse("");
            if (loc.endsWith("/sign-in/verify-2fa")) {
                HttpResponse<String> mfaPage = get("/sign-in/verify-2fa");
                assertThat(mfaPage.statusCode()).isEqualTo(200);
                String mfaCsrf = extractCsrf(mfaPage.body());
                Matcher secretMatcher = TOTP_SECRET.matcher(mfaPage.body());
                if (secretMatcher.find()) {
                    byte[] secret = Base32.decode(secretMatcher.group(1));
                    HttpResponse<String> enrolled = post("/sign-in/verify-2fa/enrol", Map.of(
                            "_csrf", mfaCsrf,
                            "code", TotpCodes.at(secret, Instant.now())));
                    assertThat(enrolled.statusCode()).isEqualTo(200);
                    Deque<String> codes = new ArrayDeque<>();
                    Matcher recMatcher = RECOVERY_CODE.matcher(enrolled.body());
                    while (recMatcher.find()) {
                        codes.addLast(recMatcher.group(1));
                    }
                    assertThat(codes).isNotEmpty();
                    RECOVERY_CODES.put(key, codes);
                } else {
                    Deque<String> codes = RECOVERY_CODES.get(key);
                    assertThat(codes).as("Recovery codes for " + email).isNotNull().isNotEmpty();
                    HttpResponse<String> step2 = post("/sign-in/verify-2fa", Map.of(
                            "_csrf", mfaCsrf,
                            "code", codes.removeFirst()));
                    assertThat(step2.statusCode()).isEqualTo(302);
                }
            }
        }

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", host)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            form.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&")
                    .append(URLEncoder.encode(k, StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", host)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        private void addCookies(HttpRequest.Builder req) {
            if (!cookies.isEmpty()) {
                String header = cookies.entrySet().stream()
                        .map(e -> e.getKey() + "=" + e.getValue())
                        .reduce((a, b) -> a + "; " + b)
                        .orElse("");
                req.header("Cookie", header);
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

    private static long queryLong(String database, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void execute(String database, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    private static TenantDescriptor district(String slug, String database) {
        return new TenantDescriptor(slug, "District " + slug, Set.of(slug + ".test"), jdbcUrl(database), null,
                SharedSqlServer.username(), SharedSqlServer.password(), null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class, HydrogenSessionConfig.class, SignInController.class, RootController.class,
        RolesController.class, RoleService.class, RoleRepository.class, StudentScopeService.class,
        EnrollmentDomainConfig.class, StudentWeb.class, StudentsController.class, StudentGuardiansController.class,
        StudentEnrollmentsController.class, QuickJumpController.class,
        PrivacyBlurController.class, PrivacyBlurFilter.class, AccessLogWebConfig.class, AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        SmartInitializingSingleton captureSessionRepository(DistrictSessionRepository sessionRepository) {
            return () -> testSessionRepo = sessionRepository;
        }

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
        }

        @Bean
        TenantRegistry tenantRegistry() {
            List<TenantDescriptor> tenants = List.of(district("district-a", DB_A), district("district-b", DB_B));
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return tenants.stream().filter(t -> t.hostnames().contains(normalizedHost)).findFirst();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return tenants.stream().filter(t -> t.slug().equals(slug)).findFirst();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return tenants;
                }
            };
        }

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            DataSource ops = SharedSqlServer.dataSource(DB_OPS);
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
            return (district, email, code) -> OTP_CODES.put(email.toLowerCase(), code);
        }
    }
}
