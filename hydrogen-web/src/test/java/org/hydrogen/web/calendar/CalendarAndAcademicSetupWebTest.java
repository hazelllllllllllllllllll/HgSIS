package org.hydrogen.web.calendar;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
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
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.calendar.CalendarDomainConfig;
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
import org.junit.jupiter.api.Test;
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
 * tests for Pilot Wave 1 Track 1A ({@code V040}):
 * {@code /district/calendar}, {@code /district/calendar/years}, {@code /district/grading-setup}, and
 * {@code /district/attendance-codes}, plus {@link AccessLogRouteSweep}, CSP, zero-teal, zero-hex,
 * zero-{@code <td>}-input, and banned-word hygiene checks.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = CalendarAndAcademicSetupWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class CalendarAndAcademicSetupWebTest {

    private static final String HOST = "cal-web.test";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));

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
    private static final Pattern GATED_INLINE_EDIT_ROW = Pattern.compile(
            "<tr[^>]*class=\"[^\"]*b3c-inline-(?:subrow|panel)[^\"]*\"[^>]*>.*?</tr>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern GATED_INLINE_FIELD = Pattern.compile(
            "<div[^>]*\\bdata-inline-field\\b[^>]*>.*?</div>"
                    + "|<label[^>]*\\bdata-inline-field\\b[^>]*>.*?</label>"
                    + "|<select\\b[^>]*\\bdata-inline-field\\b[^>]*>.*?</select>"
                    + "|<textarea\\b[^>]*\\bdata-inline-field\\b[^>]*>.*?</textarea>"
                    + "|<input\\b[^>]*\\bdata-inline-field\\b[^>]*>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static DriverManagerDataSource ds;

    private static long schoolId;
    private static long schoolYearId;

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
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("cal_web_e2e");
        dbOpsName = SharedSqlServer.createDatabase("cal_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient jdbc = JdbcClient.create(ds);

        // Allow email-OTP sign-in for privileged test users in this web integration test (V063 defaults to 1).
        jdbc.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1").update();

        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'cal-web', N'Grand River Schools')");
        schoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Grand River High', N'05501')");
        schoolYearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-07-01', '2027-06-30', 1)");

        createUserWithRole(jdbc, "admin@cal-web.test", "Alex Admin", "district_admin", null);
        createUserWithRole(jdbc, "pupil@cal-web.test", "Pat PupilAccountant", "pupil_accountant", null);
        createUserWithRole(jdbc, "teacher@cal-web.test", "Taylor Teacher", "teacher", schoolId);
    }

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
        SharedSqlServer.dropDatabaseQuietly(dbOpsName);
    }

    @Test
    void allCalendarAndAcademicRoutesPassAccessLogSweep() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
    }

    @Test
    void track1aCssAndJteTemplatesPassStrictHygieneChecks() throws Exception {
        Path cssPath = Path.of("src/main/resources/static/css/calendar_admin.css");
        String css = Files.readString(cssPath, StandardCharsets.UTF_8);
        String cssLower = css.toLowerCase(Locale.ROOT);
        assertThat(RAW_HEX_COLOR.matcher(css).find()).as("zero raw hex colors in calendar_admin.css").isFalse();
        assertThat(cssLower)
                .doesNotContain("007278")
                .doesNotContain("--ui-teal")
                .doesNotContain("tier--3")
                .doesNotContain("gradient")
                .doesNotContain("http://")
                .doesNotContain("https://");
        for (String banned : BANNED_WORDS) {
            assertThat(cssLower).doesNotContain(banned.toLowerCase(Locale.ROOT));
        }

        List<String> templates = List.of(
                "pivots.jte", "index.jte", "years.jte", "grading_setup.jte", "attendance_codes.jte");
        for (String name : templates) {
            Path p = Path.of("src/main/jte/calendar", name);
            String src = Files.readString(p, StandardCharsets.UTF_8);
            String lower = src.toLowerCase(Locale.ROOT);
            assertThat(INLINE_STYLE_ATTR.matcher(src).find()).as("zero inline style= in %s", name).isFalse();
            assertThat(INLINE_EVENT_ATTR.matcher(src).find()).as("zero inline on*= in %s", name).isFalse();
            assertThat(INLINE_SCRIPT_TAG.matcher(src).find()).as("zero inline <script> in %s", name).isFalse();
            assertThat(TD_VISIBLE_INPUT.matcher(withoutGatedInlineEditors(src)).find())
                    .as("zero un-gated visible inputs in <td> in %s", name)
                    .isFalse();
            assertThat(lower)
                    .as("valid buttons, zero teal, same-origin in %s", name)
                    .doesNotContain("app-button--raised")
                    .doesNotContain("app-button--outlined")
                    .doesNotContain("007278")
                    .doesNotContain("--ui-teal")
                    .doesNotContain("tier--3")
                    .doesNotContain("http://")
                    .doesNotContain("https://");
            for (String banned : BANNED_WORDS) {
                assertThat(lower).as("%s must not contain banned word '%s'", name, banned)
                        .doesNotContain(banned.toLowerCase(Locale.ROOT));
            }
        }
    }

    @Test
    void endToEndRbacCsrfCalendarYearsGradingSetupAndAttendanceCodes() throws Exception {
        Browser admin = signedIn("admin@cal-web.test");
        Browser pupilAccountant = signedIn("pupil@cal-web.test");
        Browser teacher = signedIn("teacher@cal-web.test");

        // 1. RBAC: teacher is 403 on all 4 administrative screens.
        assertThat(teacher.get("/district/calendar").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/district/calendar/years").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/district/grading-setup").statusCode()).isEqualTo(403);
        assertThat(teacher.get("/district/attendance-codes").statusCode()).isEqualTo(403);

        // Pupil accountant has calendar.view (200 on GET /district/calendar) but NOT calendar.manage (403 on POST).
        HttpResponse<String> pupilView = pupilAccountant.get("/district/calendar");
        assertThat(pupilView.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(pupilView);
        String pupilCsrf = extractCsrf(pupilView.body());
        assertThat(pupilAccountant.post("/district/calendar/days/snow-day", Map.of(
                "_csrf", pupilCsrf,
                "schoolYearId", String.valueOf(schoolYearId),
                "startDate", "2027-01-14",
                "dayType", "forgiven_weather")).statusCode()).isEqualTo(403);

        // 2. District Calendar: GET, CSRF rejection, bulk generate, snow day, and rendered HTML hygiene.
        HttpResponse<String> calPage = admin.get("/district/calendar?schoolYearId=" + schoolYearId + "&month=2027-01");
        assertThat(calPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(calPage);
        assertRenderedHtmlHygiene(calPage.body());
        String csrf = extractCsrf(calPage.body());

        // Missing CSRF is rejected with 403.
        assertThat(admin.post("/district/calendar/days/snow-day", Map.of(
                "schoolYearId", String.valueOf(schoolYearId),
                "startDate", "2027-01-14",
                "dayType", "forgiven_weather")).statusCode()).isEqualTo(403);

        // Bulk generate January 2027 weekdays.
        assertThat(admin.post("/district/calendar/days/generate", Map.of(
                "_csrf", csrf,
                "schoolYearId", String.valueOf(schoolYearId),
                "startsOn", "2027-01-04",
                "endsOn", "2027-01-29",
                "defaultFullDayMinutes", "375",
                "month", "2027-01")).statusCode()).isEqualTo(303);

        // Mark snow day on 2027-01-14.
        assertThat(admin.post("/district/calendar/days/snow-day", Map.of(
                "_csrf", csrf,
                "schoolYearId", String.valueOf(schoolYearId),
                "startDate", "2027-01-14",
                "dayType", "forgiven_weather",
                "forgivenReason", "Lake-effect snowstorm",
                "month", "2027-01")).statusCode()).isEqualTo(303);

        HttpResponse<String> calAfterSnow = admin.get("/district/calendar?schoolYearId=" + schoolYearId + "&month=2027-01");
        assertThat(calAfterSnow.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(calAfterSnow.body());
        assertThat(calAfterSnow.body()).contains("Lake-effect snowstorm").contains("Snow day");

        // 3. School Years & Terms: GET, create school year, create term.
        HttpResponse<String> yearsPage = admin.get("/district/calendar/years");
        assertThat(yearsPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(yearsPage);
        assertRenderedHtmlHygiene(yearsPage.body());

        assertThat(admin.post("/district/calendar/years", Map.of(
                "_csrf", csrf,
                "name", "2027-28",
                "startsOn", "2027-07-01",
                "endsOn", "2028-06-30")).statusCode()).isEqualTo(303);

        assertThat(admin.post("/district/calendar/terms", Map.of(
                "_csrf", csrf,
                "schoolYearId", String.valueOf(schoolYearId),
                "name", "Semester 1",
                "code", "S1",
                "termKind", "semester",
                "startsOn", "2026-09-01",
                "endsOn", "2027-01-22",
                "current", "true")).statusCode()).isEqualTo(303);

        HttpResponse<String> yearsAfter = admin.get("/district/calendar/years");
        assertThat(yearsAfter.statusCode()).isEqualTo(200);
        assertThat(yearsAfter.body()).contains("2027-28").contains("Semester 1");

        // 4. Grading Setup: create period, post -> lock -> unlock with reason, save valid contiguous scale.
        HttpResponse<String> gradingPage = admin.get("/district/grading-setup?schoolYearId=" + schoolYearId);
        assertThat(gradingPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(gradingPage);
        assertRenderedHtmlHygiene(gradingPage.body());

        assertThat(admin.post("/district/grading-setup/periods", Map.of(
                "_csrf", csrf,
                "schoolYearId", String.valueOf(schoolYearId),
                "code", "MP1",
                "name", "Marking Period 1",
                "startsOn", "2026-09-01",
                "endsOn", "2026-11-06",
                "gradesDueDate", "2026-11-10")).statusCode()).isEqualTo(303);

        long periodId = JdbcClient.create(ds)
                .sql("SELECT id FROM dbo.grading_periods WHERE school_year_id = ? AND code = N'MP1'")
                .param(schoolYearId).query(Long.class).single();

        assertThat(admin.post("/district/grading-setup/periods/" + periodId + "/status", Map.of(
                "_csrf", csrf, "action", "lock", "schoolYearId", String.valueOf(schoolYearId))).statusCode()).isEqualTo(303);
        assertThat(admin.post("/district/grading-setup/periods/" + periodId + "/status", Map.of(
                "_csrf", csrf, "action", "unlock",
                "unlockReason", "Approved late transfer grade",
                "schoolYearId", String.valueOf(schoolYearId))).statusCode()).isEqualTo(303);

        // Save valid contiguous 3-band scale
        List<Map.Entry<String, String>> scaleForm = List.of(
                Map.entry("_csrf", csrf),
                Map.entry("schoolYearId", String.valueOf(schoolYearId)),
                Map.entry("name", "Compact Mastery Scale"),
                Map.entry("scaleType", "letter"),
                Map.entry("isDefault", "true"),
                Map.entry("bandLetter", "A"), Map.entry("bandMin", "85.00"), Map.entry("bandMax", "100.00"),
                Map.entry("bandGpa", "4.000"), Map.entry("bandHonorsGpa", "4.500"), Map.entry("bandApGpa", "5.000"),
                Map.entry("bandEarnsCreditIdx", "0"),
                Map.entry("bandLetter", "B"), Map.entry("bandMin", "65.00"), Map.entry("bandMax", "84.99"),
                Map.entry("bandGpa", "3.000"), Map.entry("bandHonorsGpa", "3.500"), Map.entry("bandApGpa", "4.000"),
                Map.entry("bandEarnsCreditIdx", "1"),
                Map.entry("bandLetter", "E"), Map.entry("bandMin", "0.00"), Map.entry("bandMax", "64.99"),
                Map.entry("bandGpa", "0.000"), Map.entry("bandHonorsGpa", "0.000"), Map.entry("bandApGpa", "0.000"));
        assertThat(admin.postEntries("/district/grading-setup/scales", scaleForm).statusCode()).isEqualTo(303);

        HttpResponse<String> gradingAfter = admin.get("/district/grading-setup?schoolYearId=" + schoolYearId);
        assertThat(gradingAfter.statusCode()).isEqualTo(200);
        assertRenderedHtmlHygiene(gradingAfter.body());
        assertThat(gradingAfter.body()).contains("Marking Period 1").contains("Compact Mastery Scale");

        // 5. Attendance Codes: GET, create code, toggle inactive, delete unreferenced code.
        HttpResponse<String> codesPage = admin.get("/district/attendance-codes");
        assertThat(codesPage.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(codesPage);
        assertRenderedHtmlHygiene(codesPage.body());
        assertThat(codesPage.body()).contains("Absent (unexcused)").contains("Present");

        assertThat(admin.post("/district/attendance-codes", Map.ofEntries(
                Map.entry("_csrf", csrf),
                Map.entry("code", "FT"),
                Map.entry("label", "Field trip"),
                Map.entry("category", "school_related"),
                Map.entry("sortOrder", "95"),
                Map.entry("countsAsPresent", "true"),
                Map.entry("countsForCountDay", "true"),
                Map.entry("active", "true"))).statusCode()).isEqualTo(303);

        long ftId = JdbcClient.create(ds)
                .sql("SELECT id FROM dbo.attendance_codes WHERE code = N'FT'")
                .query(Long.class).single();
        assertThat(admin.post("/district/attendance-codes/" + ftId + "/toggle", Map.of(
                "_csrf", csrf, "active", "false")).statusCode()).isEqualTo(303);
        assertThat(admin.post("/district/attendance-codes/" + ftId + "/delete", Map.of(
                "_csrf", csrf)).statusCode()).isEqualTo(303);
    }

    private static void assertRenderedHtmlHygiene(String html) {
        String lower = html.toLowerCase(Locale.ROOT);
        assertThat(Pattern.compile("<header[\\s>]").matcher(html).results().count()).isEqualTo(1);
        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count()).isEqualTo(1);
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).as("zero inline style=").isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).as("zero inline on*=").isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(html).find()).as("zero inline <script>").isFalse();
        assertThat(TD_VISIBLE_INPUT.matcher(withoutGatedInlineEditors(html)).find())
                .as("zero un-gated visible inputs in <td>")
                .isFalse();
        assertThat(lower)
                .doesNotContain("007278")
                .doesNotContain("--ui-teal")
                .doesNotContain("tier--3");
        for (String banned : BANNED_WORDS) {
            assertThat(lower).as("rendered HTML must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String withoutGatedInlineEditors(String markup) {
        String withoutRows = GATED_INLINE_EDIT_ROW.matcher(markup).replaceAll("");
        return GATED_INLINE_FIELD.matcher(withoutRows).replaceAll("");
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
            return postEntries(path, new ArrayList<>(form.entrySet()));
        }

        HttpResponse<String> postEntries(String path, List<Map.Entry<String, String>> entries) throws Exception {
            StringBuilder body = new StringBuilder();
            for (Map.Entry<String, String> entry : entries) {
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

    private static long createUserWithRole(
            JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long userId = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        long roleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = ?")
                .param(roleKey).query(Long.class).single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(userId, roleId, schoolId).update();
        return userId;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "cal-web",
                "Grand River Schools",
                Set.of(HOST),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        CalendarDomainConfig.class,
        CalendarWebSupport.class,
        CalendarSetupController.class,
        AcademicSetupController.class,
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
