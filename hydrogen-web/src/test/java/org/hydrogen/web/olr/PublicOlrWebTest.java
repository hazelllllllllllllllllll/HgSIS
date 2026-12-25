package org.hydrogen.web.olr;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.olr.AnnualDataConfirmationService;
import org.hydrogen.domain.olr.PublicOlrService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenAuthentication;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurFilter;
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
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Live SQL Server HTTP integration test for Wave 2 Track 2B:
 * <ol>
 *   <li>Closed campaign notice on {@code GET /register} when public OLR is disabled;</li>
 *   <li>Admin campaign settings at {@code /pre-enrollment/olr-settings} (teacher gets {@code 403},
 *       registrar/admin enables public OLR + allowed schools + welcome message);</li>
 *   <li>Public multilingual {@code GET /register?lang=es} and {@code ?lang=ar} ({@code 200}, RTL,
 *       strict security headers, strict Orbit Flat UI contract, zero banned words);</li>
 *   <li>CSRF-protected {@code POST /register} persisting a {@code public_olr} row in
 *       {@code dbo.pre_enrollment_packets} with {@code created_by_user_id IS NULL}, one-time
 *       resume token, and session-scoped sibling pre-fill;</li>
 *   <li>{@code POST /register/resume} showing status &amp; missing checklist items with valid token
 *       and zero PII with a bad token;</li>
 *   <li>Per-IP POST rate limiter window enforcement and {@link AccessLogRouteSweep#assertNoViolations}.</li>
 * </ol>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = PublicOlrWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class PublicOlrWebTest {

    private static final String HOST = "olr-web.test";
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");

    private static final Pattern CSRF_INPUT =
            Pattern.compile("name=\"_csrf\"\\s+value=\"([^\"]+)\"");
    private static final Pattern PACKET_CODE =
            Pattern.compile("id=\"olr-confirmed-packet\"[^>]*>([^<]+)</code>");
    private static final Pattern RESUME_TOKEN_CODE =
            Pattern.compile("id=\"olr-confirmed-token\"[^>]*>([^<]+)</code>");
    private static final Pattern SIBLING_LINK =
            Pattern.compile("/register\\?siblingGroup=([^\"&]+)");

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;

    private static long schoolA;
    private static long schoolB;
    private static long registrarUser;
    private static long teacherUser;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("olr_web");
        tenant = new TenantDescriptor(
                "olr-web",
                "Cedar Creek Schools",
                Set.of(HOST),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(6);

        JdbcClient jdbc = JdbcClient.create(ds);
        long districtId = insert(jdbc,
                "INSERT INTO dbo.districts (slug, name) VALUES (N'olr-web', N'Cedar Creek Schools')",
                "districts");
        insert(jdbc,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-2027', '2026-08-25', '2027-06-15', 1)",
                "school_years");
        schoolA = insert(jdbc,
                "INSERT INTO dbo.schools (district_id, name, active) VALUES ("
                        + districtId + ", N'Birchwood Elementary', 1)",
                "schools");
        schoolB = insert(jdbc,
                "INSERT INTO dbo.schools (district_id, name, active) VALUES ("
                        + districtId + ", N'Cedar High School', 1)",
                "schools");

        registrarUser = userWithRole(jdbc, "registrar@olr-web.test", "registrar", schoolA);
        teacherUser = userWithRole(jdbc, "teacher@olr-web.test", "teacher", schoolA);
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void routeSweepPassesAndRateLimiterEnforcesWindow() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        OlrSecurityConfig.OlrPostRateLimiter limiter = new OlrSecurityConfig.OlrPostRateLimiter(
                Clock.fixed(Instant.parse("2026-09-01T12:00:00Z"), ZoneOffset.UTC),
                30,
                Duration.ofMinutes(15));
        for (int i = 0; i < 30; i++) {
            assertThat(limiter.tryAcquire("198.51.100.42")).as("attempt %d", i + 1).isTrue();
        }
        assertThat(limiter.tryAcquire("198.51.100.42")).isFalse();
        assertThat(limiter.tryAcquire("198.51.100.99")).isTrue();
    }

    @Test
    void fullPublicOlrAdminSettingsMultilingualSubmitAndResumeWorkflow() throws Exception {
        HttpClient publicClient = newBrowserClient();

        // 1. Public /register shows warm closed notice when campaign is disabled by default.
        HttpResponse<String> closedResp = getPublic(publicClient, "/register");
        assertThat(closedResp.statusCode()).isEqualTo(200);
        assertSecurityHeaders(closedResp);
        assertThat(closedResp.body())
                .contains("Registration window is currently closed")
                .doesNotContain("Submit registration packet");
        assertStrictUiContract(closedResp.body());

        // 2. Teacher gets 403 on /pre-enrollment/olr-settings (GET and POST).
        assertThat(getAsUser(teacherUser, "/pre-enrollment/olr-settings").statusCode()).isEqualTo(403);
        assertThat(postAsUser(teacherUser, "/pre-enrollment/olr-settings", "publicOlrEnabled=true").statusCode())
                .isEqualTo(403);

        // 3. Registrar views /pre-enrollment/olr-settings and enables public OLR.
        HttpResponse<String> settingsPage = getAsUser(registrarUser, "/pre-enrollment/olr-settings");
        assertThat(settingsPage.statusCode()).isEqualTo(200);
        assertThat(settingsPage.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(settingsPage.body())
                .contains("Online registration settings")
                .contains("Birchwood Elementary")
                .contains("Cedar High School")
                .contains("Annual Data Confirmation completion by school");
        assertStrictUiContract(settingsPage.body());

        HttpResponse<String> saved = postAsUser(
                registrarUser,
                "/pre-enrollment/olr-settings",
                "publicOlrEnabled=true"
                        + "&allowedSchoolIds=" + schoolA
                        + "&welcomeMessage=" + enc("Welcome Cedar Creek families! Bring proof of residency after submitting.")
                        + "&dataConfirmationEnabled=true"
                        + "&gateScheduleUntilConfirmed=false");
        assertThat(saved.statusCode()).isEqualTo(302);
        assertThat(saved.headers().firstValue("Location"))
                .hasValueSatisfying(loc -> assertThat(loc).contains("/pre-enrollment/olr-settings?notice="));

        // 4. Open GET /register renders the new two-lane account chooser (no account vs existing Family Access).
        HttpResponse<String> chooserEn = getPublic(publicClient, "/register?lang=en");
        assertThat(chooserEn.statusCode()).isEqualTo(200);
        assertSecurityHeaders(chooserEn);
        assertThat(chooserEn.body())
                .contains("How would you like to register?")
                .contains("Continue without an account")
                .contains("Sign in with Family Access")
                .contains("/register/new?lang=en")
                .contains("/sign-in?next=/portal/enroll")
                .contains("Welcome Cedar Creek families!");
        assertStrictUiContract(chooserEn.body());

        // 4b. Multilingual public GET /register/new?lang=es and ?lang=ar (200, RTL for Arabic, strict UI contract).
        HttpResponse<String> spanishPage = getPublic(publicClient, "/register/new?lang=es");
        assertThat(spanishPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders(spanishPage);
        assertThat(spanishPage.body())
                .contains("lang=\"es\"")
                .contains("Inscribir a un nuevo estudiante")
                .contains("Birchwood Elementary")
                .doesNotContain("Cedar High School")
                .contains("Welcome Cedar Creek families!")
                .contains("/sign-in?next=/portal/enroll");
        assertStrictUiContract(spanishPage.body());

        HttpResponse<String> arabicPage = getPublic(publicClient, "/register/new?lang=ar");
        assertThat(arabicPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders(arabicPage);
        assertThat(arabicPage.body())
                .contains("lang=\"ar\"")
                .contains("dir=\"rtl\"")
                .contains("olr-rtl")
                .contains("تسجيل طالب جديد");
        assertStrictUiContract(arabicPage.body());

        // 5. Missing CSRF token on POST /register is rejected (403).
        HttpResponse<String> missingCsrf = postPublic(
                publicClient,
                "/register",
                "schoolId=" + schoolA + "&studentFirstName=Maya&studentLastName=Rios");
        assertThat(missingCsrf.statusCode()).isEqualTo(403);

        // 6. Fetch fresh English form with CSRF token and submit a valid public packet.
        HttpResponse<String> enForm = getPublic(publicClient, "/register/new?lang=en");
        assertThat(enForm.statusCode()).isEqualTo(200);
        String csrf = extractRequired(CSRF_INPUT, enForm.body(), "CSRF token");

        String formPayload = "_csrf=" + enc(csrf)
                + "&lang=en"
                + "&schoolId=" + schoolA
                + "&gradeLevel=01"
                + "&studentFirstName=Maya"
                + "&studentLastName=Rios"
                + "&birthDate=2019-06-14"
                + "&gender=F"
                + "&homeLanguage=Spanish"
                + "&streetLine1=" + enc("742 Evergreen Terrace")
                + "&city=Plymouth"
                + "&stateCode=MI"
                + "&postalCode=48170"
                + "&requestedEntryDate=2026-09-02"
                + "&guardianFirstName=Elena"
                + "&guardianLastName=Rios"
                + "&guardianRelationship=Mother"
                + "&guardianEmail=" + enc("elena.rios@example.test")
                + "&guardianPhone=" + enc("734-555-0192")
                + "&interpreterNeeded=true"
                + "&eSignedName=" + enc("Elena Rios")
                + "&attestationAccepted=true";

        HttpResponse<String> submittedResp = postPublic(publicClient, "/register", formPayload);
        assertThat(submittedResp.statusCode()).isEqualTo(200);
        assertSecurityHeaders(submittedResp);
        assertStrictUiContract(submittedResp.body());
        assertThat(submittedResp.body())
                .contains("We received your registration packet")
                .contains("Register another sibling");

        String packetNumber = extractRequired(PACKET_CODE, submittedResp.body(), "packet number").trim();
        String resumeToken = extractRequired(RESUME_TOKEN_CODE, submittedResp.body(), "resume token").trim();
        String siblingGroup = extractRequired(SIBLING_LINK, submittedResp.body(), "siblingGroup").trim();
        assertThat(packetNumber).startsWith("OLR-");
        assertThat(resumeToken).startsWith("olr_");

        // 7. Verify database persistence: submission_channel = 'public_olr', created_by_user_id IS NULL.
        JdbcClient jdbc = JdbcClient.create(ds);
        record PacketRow(String channel, Long createdBy, String lang, String hash, String signedName) {}
        PacketRow persisted = jdbc.sql("""
                        SELECT submission_channel, created_by_user_id, preferred_language,
                               resume_token_hash_sha256, e_signed_name
                        FROM dbo.pre_enrollment_packets
                        WHERE packet_number = ?
                        """)
                .param(packetNumber)
                .query((rs, n) -> new PacketRow(
                        rs.getString("submission_channel"),
                        rs.getObject("created_by_user_id", Long.class),
                        rs.getString("preferred_language"),
                        rs.getString("resume_token_hash_sha256"),
                        rs.getString("e_signed_name")))
                .single();
        assertThat(persisted.channel()).isEqualTo("public_olr");
        assertThat(persisted.createdBy()).isNull();
        assertThat(persisted.lang()).isEqualTo("en");
        assertThat(persisted.hash()).hasSize(64).isNotEqualTo(resumeToken);
        assertThat(persisted.signedName()).isEqualTo("Elena Rios");

        // 8. Sibling pre-fill in the same browser session pre-fills household + guardian fields.
        HttpResponse<String> siblingForm = getPublic(
                publicClient, "/register?siblingGroup=" + enc(siblingGroup) + "&lang=en");
        assertThat(siblingForm.statusCode()).isEqualTo(200);
        assertThat(siblingForm.body())
                .contains("742 Evergreen Terrace")
                .contains("Elena")
                .contains("Rios")
                .contains("734-555-0192");

        // 9. Save-and-resume lookup with VALID token shows packet status & missing checklist items.
        HttpResponse<String> resumeGet = getPublic(publicClient, "/register/resume?lang=en");
        assertThat(resumeGet.statusCode()).isEqualTo(200);
        assertSecurityHeaders(resumeGet);
        assertStrictUiContract(resumeGet.body());
        String resumeCsrf = extractRequired(CSRF_INPUT, resumeGet.body(), "resume CSRF token");

        HttpResponse<String> resumeValid = postPublic(
                publicClient,
                "/register/resume",
                "_csrf=" + enc(resumeCsrf)
                        + "&lang=en"
                        + "&packetNumber=" + enc(packetNumber)
                        + "&resumeToken=" + enc(resumeToken));
        assertThat(resumeValid.statusCode()).isEqualTo(200);
        assertSecurityHeaders(resumeValid);
        assertStrictUiContract(resumeValid.body());
        assertThat(resumeValid.body())
                .contains(packetNumber)
                .contains("Maya Rios")
                .contains("Birchwood Elementary")
                .contains("Proof of Residency");

        // 10. Save-and-resume lookup with INVALID token returns generic message and ZERO student PII.
        String resumeCsrf2 = extractRequired(CSRF_INPUT, resumeValid.body(), "resume CSRF token 2");
        HttpResponse<String> resumeBad = postPublic(
                publicClient,
                "/register/resume",
                "_csrf=" + enc(resumeCsrf2)
                        + "&lang=en"
                        + "&packetNumber=" + enc(packetNumber)
                        + "&resumeToken=" + enc("olr_wrong_token_value"));
        assertThat(resumeBad.statusCode()).isEqualTo(200);
        assertSecurityHeaders(resumeBad);
        assertThat(resumeBad.body())
                .contains("We couldn't find a matching registration packet")
                .doesNotContain("Maya")
                .doesNotContain("Rios")
                .doesNotContain("Birchwood Elementary");

        // 11. Attach a custom "1:1 Device Take-Home Program" Digital Form template to OLR, submit an opt-in
        //     packet on /register/new, and verify responses persist and promote cleanly to digital_form_submissions.
        long tplId = jdbc.sql("""
                        INSERT INTO dbo.digital_form_templates (
                            template_key, category, signer_audience, version_number,
                            fields_schema_json, labels_json, active, created_by_user_id
                        )
                        VALUES (
                            N'device_1to1_take_home', N'aup', N'guardian', 1,
                            N'[{"key":"participate_take_home","type":"yes_no","required":true},{"key":"protection_plan","type":"select","required":true,"options":["Standard ($25/yr)","Decline Plan"]},{"key":"care_agreement","type":"attestation","required":true}]',
                            N'{"en":{"title":"1:1 Device Take-Home Program","body":"Enroll in take-home laptop program.","fields":{"participate_take_home":"Take device home daily","protection_plan":"Protection plan","care_agreement":"Agree to device care policy"}}}',
                            1, ?
                        );
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .param(registrarUser)
                .query(Long.class)
                .single();

        HttpResponse<String> attachSaved = postAsUser(
                registrarUser,
                "/pre-enrollment/olr-settings",
                "publicOlrEnabled=true"
                        + "&allowedSchoolIds=" + schoolA
                        + "&dataConfirmationEnabled=true"
                        + "&attachedTemplateIds=" + tplId
                        + "&cfMode_" + tplId + "=optional"
                        + "&cfGrades_" + tplId + "=" + enc("06,07,08"));
        assertThat(attachSaved.statusCode()).isEqualTo(302);

        HttpResponse<String> formWithCustom = getPublic(publicClient, "/register/new?lang=en");
        assertThat(formWithCustom.statusCode()).isEqualTo(200);
        assertThat(formWithCustom.body())
                .contains("1:1 Device Take-Home Program")
                .contains("Take device home daily")
                .contains("Standard ($25/yr)")
                .contains("06, 07, 08");
        assertStrictUiContract(formWithCustom.body());

        String csrfCustom = extractRequired(CSRF_INPUT, formWithCustom.body(), "CSRF custom");
        HttpResponse<String> customSubmitted = postPublic(
                publicClient,
                "/register/new",
                "_csrf=" + enc(csrfCustom)
                        + "&lang=en"
                        + "&schoolId=" + schoolA
                        + "&gradeLevel=06"
                        + "&studentFirstName=Noah"
                        + "&studentLastName=Patel"
                        + "&birthDate=2014-05-09"
                        + "&guardianFirstName=Priya"
                        + "&guardianLastName=Patel"
                        + "&guardianEmail=" + enc("priya.patel@example.test")
                        + "&eSignedName=" + enc("Priya Patel")
                        + "&attestationAccepted=true"
                        + "&cf_" + tplId + "_opt=yes"
                        + "&cf_" + tplId + "_participate_take_home=yes"
                        + "&cf_" + tplId + "_protection_plan=" + enc("Standard ($25/yr)")
                        + "&cf_" + tplId + "_care_agreement=true");
        assertThat(customSubmitted.statusCode()).isEqualTo(200);
        assertThat(customSubmitted.body()).contains("We received your registration packet");

        Long noahPacketId = jdbc.sql(
                        "SELECT TOP 1 id FROM dbo.pre_enrollment_packets WHERE student_first_name = N'Noah' ORDER BY id DESC")
                .query(Long.class)
                .single();
        var savedResponses = new org.hydrogen.domain.olr.OlrCustomFormService().listPacketFormResponses(ds, noahPacketId);
        assertThat(savedResponses).hasSize(1);
        assertThat(savedResponses.getFirst().optedIn()).isTrue();
        assertThat(savedResponses.getFirst().formTitle()).isEqualTo("1:1 Device Take-Home Program");
        assertThat(savedResponses.getFirst().answers())
                .extracting(org.hydrogen.domain.olr.OlrModels.PacketFormAnswerLine::displayValue)
                .contains("Yes", "Standard ($25/yr)", "Agreed / Checked");
    }

    // ---- Assertions & HTTP helpers ---------------------------------------------------------------------

    private static void assertSecurityHeaders(HttpResponse<String> resp) {
        assertThat(resp.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
        assertThat(resp.headers().firstValue("X-Frame-Options")).contains("DENY");
        assertThat(resp.headers().firstValue("Content-Security-Policy"))
                .hasValueSatisfying(csp -> assertThat(csp)
                        .contains("default-src 'self'")
                        .contains("style-src 'self'")
                        .contains("script-src 'self'")
                        .contains("form-action 'self'")
                        .contains("frame-ancestors 'none'"));
    }

    private static void assertStrictUiContract(String html) {
        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count())
                .as("exactly one <h1>")
                .isEqualTo(1L);
        assertThat(html).doesNotContainPattern("(?i)\\sstyle\\s*=");
        assertThat(html).doesNotContainPattern("(?i)\\son[a-z]+\\s*=");
        assertThat(html).doesNotContainPattern("(?i)<svg[\\s>]");
        assertThat(html).doesNotContain("#007278").doesNotContain("#077568").doesNotContain("--ui-teal");
        assertThat(html).doesNotContain("app-button--raised").doesNotContain("app-button--outlined");
        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower).as("banned word: %s", banned).doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String extractRequired(Pattern pattern, String text, String label) {
        Matcher m = pattern.matcher(text);
        assertThat(m.find()).as("expected %s in response body", label).isTrue();
        return m.group(1);
    }

    private static HttpClient newBrowserClient() {
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        return HttpClient.newBuilder()
                .cookieHandler(cookies)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    private HttpResponse<String> getPublic(HttpClient client, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postPublic(HttpClient client, String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> getAsUser(long userId, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Test-User", Long.toString(userId))
                .GET()
                .build();
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postAsUser(long userId, String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Test-User", Long.toString(userId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String enc(String v) {
        return URLEncoder.encode(v == null ? "" : v, StandardCharsets.UTF_8);
    }

    private static long userWithRole(JdbcClient jdbc, String email, String roleKey, Long schoolId) {
        long uid = insert(jdbc,
                "INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + email + "')",
                "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                        + "SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(uid, schoolId, roleKey)
                .update();
        return uid;
    }

    private static long insert(JdbcClient jdbc, String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT CAST(IDENT_CURRENT(?) AS BIGINT)").param("dbo." + table).query(Long.class).single();
    }

    // ---- Test Application ------------------------------------------------------------------------------

    @Configuration(proxyBeanMethods = false)
    @EnableWebSecurity
    @EnableAutoConfiguration(excludeName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration"
    })
    @Import({
        PublicOlrService.class,
        AnnualDataConfirmationService.class,
        OlrSecurityConfig.class,
        PublicOlrController.class,
        OlrAdminController.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class,
        PrivacyBlurFilter.class
    })
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String h) {
                    return HOST.equals(h) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String s) {
                    return "olr-web".equals(s) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return List.of(tenant);
                }
            };
        }

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            return new TenantPoolManager(10, 4);
        }

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            return OpsDataSourceProvider.multi(ds);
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
        @Order(10)
        SecurityFilterChain testAdminSecurityFilterChain(HttpSecurity http) throws Exception {
            OncePerRequestFilter testActorFilter = new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(
                        HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                        throws ServletException, IOException {
                    String hdr = req.getHeader("X-Test-User");
                    if (hdr != null && !hdr.isBlank()) {
                        long uid = Long.parseLong(hdr.trim());
                        req.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, uid);
                        var ctx = SecurityContextHolder.createEmptyContext();
                        ctx.setAuthentication(new HydrogenAuthentication(new AuthUser(
                                uid, "olr-web", "u" + uid + "@olr-web.test", "User " + uid,
                                AuthMethod.EMAIL_OTP, true, Instant.now())));
                        SecurityContextHolder.setContext(ctx);
                    }
                    try {
                        chain.doFilter(req, res);
                    } finally {
                        SecurityContextHolder.clearContext();
                    }
                }
            };

            return http
                    .securityMatcher("/pre-enrollment/**")
                    .csrf(c -> c.disable())
                    .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                    .addFilterBefore(testActorFilter, AnonymousAuthenticationFilter.class)
                    .build();
        }
    }
}
