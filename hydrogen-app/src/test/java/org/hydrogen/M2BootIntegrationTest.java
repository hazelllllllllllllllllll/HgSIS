package org.hydrogen;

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
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Full-application Spring Boot {@code WEB} + {@code WORKER} smoke test for M2 (Scheduling, Attendance,
 * Smart Home, Shell Navigation, Cross-Campus FERPA Boundary, and Multi-Tenant Isolation) booting the real
 * {@link HydrogenApplication} against {@link SharedSqlServer}.
 */
@ActiveProfiles("conformance")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = HydrogenApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.main.banner-mode=off",
            "hydrogen.worker.scheduler.polling-interval-ms=60000"
        })
class M2BootIntegrationTest {

    private static final String HOST_A = "district-a.localtest.me";
    private static final String HOST_B = "district-b.localtest.me";
    private static final List<String> ALL_SEEDED_LAST_NAMES = List.of(
            "Hernandez", "Plainwell", "Brooks", "Patel", "Solheim");

    private static String dbPrefix;
    private static DevSeedRunner seededRunner;
    private static TenantPoolManager appPools;

    @Value("${local.server.port}")
    int port;

    @Autowired
    void captureLifecycleBeans(DevSeedRunner runner, TenantPoolManager pools) {
        seededRunner = runner;
        appPools = pools;
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        if (dbPrefix == null) {
            dbPrefix = SharedSqlServer.uniqueIdentifier("m2boot") + "_";
        }
        registry.add("HYDROGEN_SQL_URL", SharedSqlServer::serverJdbcUrl);
        registry.add("HYDROGEN_SQL_USER", SharedSqlServer::username);
        registry.add("HYDROGEN_SQL_PASSWORD", SharedSqlServer::password);
        registry.add("hydrogen.conformance.db-prefix", () -> dbPrefix);
        registry.add("hydrogen.conformance.seed-count", () -> "0");
    }

    @BeforeAll
    static void ensureSqlServerReady() {
        // Resolves external SQL Server URL (e.g. HYDROGEN_TEST_SQLSERVER_URL) or lazily starts the shared container.
        SharedSqlServer.serverJdbcUrl();
    }

    @AfterAll
    static void dropPrefixedDatabases() {
        if (appPools != null) {
            appPools.close();
            appPools = null;
        }
        if (seededRunner != null) {
            seededRunner.close();
            seededRunner = null;
        }
        if (dbPrefix != null) {
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + DevSeedRunner.CONTROL_DB);
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + DevSeedRunner.OPS_DB);
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + "district_a");
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + "district_b");
        }
    }

    @Test
    void rootRedirectsAnonymousToSignInAndSignedInToHomeWithoutJsessionId() throws Exception {
        Browser browser = new Browser(HOST_A);

        HttpResponse<String> anon = browser.get("/");
        assertThat(anon.statusCode()).isEqualTo(302);
        String anonLoc = anon.headers().firstValue("Location").orElseThrow();
        assertThat(anonLoc).endsWith("/sign-in").doesNotContain("jsessionid");

        browser.signIn("admin@a.test");
        HttpResponse<String> authed = browser.get("/");
        assertThat(authed.statusCode()).isEqualTo(302);
        String authedLoc = authed.headers().firstValue("Location").orElseThrow();
        assertThat(authedLoc).endsWith("/home").doesNotContain("jsessionid");

        HttpResponse<String> rolesShortcut = browser.get("/roles");
        assertThat(rolesShortcut.statusCode()).isEqualTo(302);
        assertThat(rolesShortcut.headers().firstValue("Location").orElseThrow()).endsWith("/district/roles");
    }

    @Test
    void smartHomeRendersForAllFourRolesWithZeroStudentNamesAndLiveShellNavigation() throws Exception {
        for (String email : List.of("teacher.a@a.test", "clerk.a@a.test", "registrar.a@a.test", "admin@a.test")) {
            Browser browser = new Browser(HOST_A);
            browser.signIn(email);

            HttpResponse<String> home = browser.get("/home");
            assertThat(home.statusCode()).as("GET /home for %s", email).isEqualTo(200);
            String html = home.body();
            assertThat(html).contains("data-b3c-shell").contains("data-b3c-tabstrip");
            // Permission-filtered module navigation in shell: each role sees only its authorized modules.
            if ("admin@a.test".equals(email)) {
                assertThat(html).contains("href=\"/students\"")
                        .contains("href=\"/attendance/clerk\"")
                        .contains("href=\"/scheduling\"")
                        .contains("href=\"/district/roles\"");
            } else if ("registrar.a@a.test".equals(email)) {
                assertThat(html).contains("href=\"/students\"")
                        .contains("href=\"/attendance/clerk\"")
                        .contains("href=\"/scheduling\"")
                        .doesNotContain("href=\"/district/roles\"");
            } else if ("clerk.a@a.test".equals(email)) {
                assertThat(html).contains("href=\"/students\"")
                        .contains("href=\"/attendance/clerk\"")
                        .doesNotContain("href=\"/scheduling\"")
                        .doesNotContain("href=\"/district/roles\"");
            } else if ("teacher.a@a.test".equals(email)) {
                assertThat(html).contains("href=\"/gradebook\"")
                        .doesNotContain("href=\"/attendance/clerk\"")
                        .doesNotContain("href=\"/scheduling\"")
                        .doesNotContain("href=\"/district/roles\"");
            }
            for (String studentLastName : ALL_SEEDED_LAST_NAMES) {
                assertThat(html)
                        .as("Smart Home for %s must never print student name %s", email, studentLastName)
                        .doesNotContain(studentLastName);
            }
        }
    }

    @Test
    void m2RoutesEnforceAuthorizationAndStudentRecordTreeLinksScheduleAndAttendance() throws Exception {
        long algSectionId = sectionId(dbPrefix + "district_a", "ALG2", "01");
        long hostedSectionId = sectionId(dbPrefix + "district_a", "ROBOT1", "01");

        Browser admin = new Browser(HOST_A);
        admin.signIn("admin@a.test");
        Browser registrar = new Browser(HOST_A);
        registrar.signIn("registrar.a@a.test");
        Browser clerk = new Browser(HOST_A);
        clerk.signIn("clerk.a@a.test");
        Browser teacher = new Browser(HOST_A);
        teacher.signIn("teacher.a@a.test");
        Browser staff = new Browser(HOST_A);
        staff.signIn("staff.a@a.test");

        // Scheduling master schedule
        HttpResponse<String> schedAdmin = admin.get("/scheduling");
        assertThat(schedAdmin.statusCode()).isEqualTo(200);
        assertThat(schedAdmin.body()).contains("ALG2").contains("ROBOT1").doesNotContain("SCI7");
        assertThat(registrar.get("/scheduling").statusCode()).isEqualTo(200);
        assertThat(teacher.get("/scheduling").statusCode()).isEqualTo(403);
        assertThat(staff.get("/scheduling").statusCode()).isEqualTo(403);

        // Clerk attendance desk & excuses
        assertThat(clerk.get("/attendance/clerk").statusCode()).isEqualTo(200);
        assertThat(clerk.get("/attendance/excuses").statusCode()).isEqualTo(200);
        assertThat(admin.get("/attendance/clerk").statusCode()).isEqualTo(200);
        assertThat(admin.get("/attendance/excuses").statusCode()).isEqualTo(200);
        assertThat(teacher.get("/attendance/clerk").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/attendance/excuses").statusCode()).isEqualTo(403);

        // Teacher attendance roll-call
        HttpResponse<String> teacherSheet = teacher.get("/attendance/sections/" + algSectionId);
        assertThat(teacherSheet.statusCode()).isEqualTo(200);
        assertThat(teacherSheet.body()).contains("Maya Hernandez").contains("Noor Plainwell");
        assertThat(clerk.get("/attendance/sections/" + algSectionId).statusCode()).isEqualTo(200);
        assertThat(teacher.get("/attendance/sections/" + hostedSectionId).statusCode()).isEqualTo(403);
        assertThat(staff.get("/attendance/sections/" + algSectionId).statusCode()).isEqualTo(403);

        // Student schedule & attendance tabs + record tree wiring
        HttpResponse<String> studentRecord = registrar.get("/students/1/record");
        assertThat(studentRecord.statusCode()).isEqualTo(200);
        assertThat(studentRecord.body())
                .contains("href=\"/students/1/schedule\"")
                .contains("href=\"/students/1/attendance\"");

        HttpResponse<String> studentSchedule = registrar.get("/students/1/schedule");
        assertThat(studentSchedule.statusCode()).isEqualTo(200);
        assertThat(studentSchedule.body())
                .contains("ALG2")
                .contains("ROBOT1")
                .contains("href=\"/students/1/attendance\"");

        HttpResponse<String> studentAttendance = registrar.get("/students/1/attendance");
        assertThat(studentAttendance.statusCode()).isEqualTo(200);
        assertThat(studentAttendance.body())
                .contains("ALG2")
                .contains("href=\"/students/1/schedule\"");

        // Cross-school denial: Alder Ridge registrar & teacher cannot open Cedar Creek student 3
        assertThat(registrar.get("/students/3/schedule").statusCode()).isEqualTo(403);
        assertThat(registrar.get("/students/3/attendance").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/students/3/attendance").statusCode()).isEqualTo(403);
        assertThat(staff.get("/students/1/schedule").statusCode()).isEqualTo(403);
        assertThat(staff.get("/students/1/attendance").statusCode()).isEqualTo(403);

        // Cross-district isolation: District B sees SCI7 and never District A's ALG2/ROBOT1
        Browser adminB = new Browser(HOST_B);
        adminB.signIn("admin@b.test");
        HttpResponse<String> schedB = adminB.get("/scheduling");
        assertThat(schedB.statusCode()).isEqualTo(200);
        assertThat(schedB.body()).contains("SCI7").doesNotContain("ALG2").doesNotContain("ROBOT1");
    }

    @Test
    void hostSchoolStaffAccessHostedSectionWithoutGainingHomeSchoolProfileAccess() throws Exception {
        long hostedSectionId = sectionId(dbPrefix + "district_a", "ROBOT1", "01");

        // Host Registrar at Lakeview Career Center can see visiting student 1 on the hosted roster ONLY
        Browser hostRegistrar = new Browser(HOST_A);
        hostRegistrar.signIn("host.registrar@a.test");
        HttpResponse<String> hostedRoster = hostRegistrar.get("/scheduling/sections/" + hostedSectionId);
        assertThat(hostedRoster.statusCode()).isEqualTo(200);
        assertThat(hostedRoster.body())
                .contains("Hernandez, Maya")
                .doesNotContain("/students/1/record")
                .doesNotContain("/students/1/schedule");
        assertThat(hostRegistrar.get("/students/1/record").statusCode()).isEqualTo(403);
        assertThat(hostRegistrar.get("/students/1/schedule").statusCode()).isEqualTo(403);
        assertThat(hostRegistrar.get("/students/1/attendance").statusCode()).isEqualTo(403);

        // Host Teacher at Lakeview Career Center can take attendance on the hosted section without home profile access
        Browser hostTeacher = new Browser(HOST_A);
        hostTeacher.signIn("host.teacher@a.test");
        HttpResponse<String> hostedAtt = hostTeacher.get("/attendance/sections/" + hostedSectionId);
        assertThat(hostedAtt.statusCode()).isEqualTo(200);
        assertThat(hostedAtt.body()).contains("Maya Hernandez");
        assertThat(hostTeacher.get("/students/1/record").statusCode()).isEqualTo(403);
        assertThat(hostTeacher.get("/students/1/schedule").statusCode()).isEqualTo(403);
        assertThat(hostTeacher.get("/students/1/attendance").statusCode()).isEqualTo(403);
    }

    @Test
    void quickDevSignInRendersDistrictButtonsEnforcesCsrfAndIsolatesTenants() throws Exception {
        Browser browser = new Browser(HOST_A);
        HttpResponse<String> signInPage = browser.get("/sign-in");
        assertThat(signInPage.statusCode()).isEqualTo(200);
        String html = signInPage.body();
        assertThat(html)
                .contains("Development sign-in")
                .contains("action=\"/_conformance/dev-sign-in\"")
                .contains("value=\"admin@a.test\"")
                .contains("value=\"teacher.a@a.test\"")
                .contains("value=\"clerk.a@a.test\"")
                .doesNotContain("admin@b.test");
        String csrf = extractCsrf(html);

        // CSRF is still enforced on the dev sign-in endpoint.
        HttpResponse<String> noCsrf = browser.post("/_conformance/dev-sign-in", Map.of("email", "admin@a.test"));
        assertThat(noCsrf.statusCode()).isEqualTo(403);

        // Cross-district email is rejected on District A.
        HttpResponse<String> crossDistrict = browser.post(
                "/_conformance/dev-sign-in", Map.of("_csrf", csrf, "email", "admin@b.test"));
        assertThat(crossDistrict.statusCode()).isEqualTo(302);
        assertThat(crossDistrict.headers().firstValue("Location").orElseThrow()).endsWith("/sign-in?error=1");
        assertThat(browser.get("/home").statusCode()).isEqualTo(302);

        // Valid District A quick sign-in creates a real session and lands on /home.
        HttpResponse<String> ok = browser.post(
                "/_conformance/dev-sign-in", Map.of("_csrf", csrf, "email", "teacher.a@a.test"));
        assertThat(ok.statusCode()).isEqualTo(302);
        assertThat(ok.headers().firstValue("Location").orElseThrow()).endsWith("/home");
        HttpResponse<String> home = browser.get("/home");
        assertThat(home.statusCode()).isEqualTo(200);
        assertThat(home.body()).contains("Morgan Teacher");
    }

    private static long sectionId(String database, String courseCode, String sectionNumber) throws Exception {
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT sec.id FROM dbo.sections sec
                        JOIN dbo.courses c ON c.id = sec.course_id
                        WHERE c.course_code = N'""" + courseCode + "' AND sec.section_number = N'" + sectionNumber + "'")) {
            assertThat(rs.next()).as("section %s %s in %s", courseCode, sectionNumber, database).isTrue();
            return rs.getLong(1);
        }
    }

    private final class Browser {
        private final String host;
        private final HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        private final Map<String, String> cookies = new LinkedHashMap<>();

        Browser(String host) {
            this.host = host;
        }

        void signIn(String email) throws Exception {
            HttpResponse<String> signInPage = get("/sign-in");
            assertThat(signInPage.statusCode()).isEqualTo(200);
            String csrf1 = extractCsrf(signInPage.body());

            HttpResponse<String> requested = post("/sign-in/email", Map.of("_csrf", csrf1, "email", email));
            assertThat(requested.statusCode()).isEqualTo(200);
            String csrf2 = extractCsrf(requested.body());

            HttpResponse<String> otpResp = get("/_conformance/otp?email="
                    + URLEncoder.encode(email, StandardCharsets.UTF_8), "text/plain");
            assertThat(otpResp.statusCode()).isEqualTo(200);
            String code = otpResp.body().trim();
            assertThat(code).matches("\\d{6}");

            HttpResponse<String> verified = post("/sign-in/email/verify",
                    Map.of("_csrf", csrf2, "email", email, "code", code));
            assertThat(verified.statusCode()).isEqualTo(302);
        }

        HttpResponse<String> get(String path) throws Exception {
            return get(path, "text/html");
        }

        HttpResponse<String> get(String path, String accept) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", host)
                    .header("Accept", accept);
            applyCookies(req);
            HttpResponse<String> response = client.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(response);
            return response;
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
                    .header("X-Forwarded-Host", host)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            applyCookies(req);
            HttpResponse<String> response = client.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(response);
            return response;
        }

        private void applyCookies(HttpRequest.Builder req) {
            if (!cookies.isEmpty()) {
                StringBuilder header = new StringBuilder();
                for (var entry : cookies.entrySet()) {
                    if (!header.isEmpty()) {
                        header.append("; ");
                    }
                    header.append(entry.getKey()).append('=').append(entry.getValue());
                }
                req.header("Cookie", header.toString());
            }
        }

        private void storeCookies(HttpResponse<?> response) {
            for (String setCookie : response.headers().allValues("Set-Cookie")) {
                String pair = setCookie.split(";", 2)[0];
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

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("hidden _csrf input").isTrue();
        return m.group(1);
    }
}
