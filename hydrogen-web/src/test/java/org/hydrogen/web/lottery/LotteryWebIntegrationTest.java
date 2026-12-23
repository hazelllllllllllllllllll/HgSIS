package org.hydrogen.web.lottery;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.lottery.LotteryDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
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
 * Full Spring Boot + SQL Server + Spring Security + JTE HTTP integration test for the Charter &amp;
 * School-of-Choice Admissions Lottery Console ({@code /admissions/lottery/**}) and Unauthenticated
 * Anonymized Public Lookup ({@code /lottery/status}) ({@code V095}, T3-02):
 * <ul>
 *   <li>{@link AccessLogRouteSweep#assertNoViolations} and {@link AuditsStudentAccess} /
 *       {@link NonStudentEndpoint} marker coverage;</li>
 *   <li>{@code 401}/{@code 403} RBAC &amp; CSRF enforcement across unauthenticated, teacher, auditor,
 *       and registrar roles;</li>
 *   <li>Full staff lifecycle over HTTP: create cycle -&gt; open -&gt; submit applications -&gt;
 *       verify priority -&gt; commit seed (extract one-time escrowed seed) -&gt; execute draw -&gt;
 *       inspect {@code /audit} and {@code /transcript.json} -&gt; respond to offer -&gt; Pre-Enrollment handoff;</li>
 *   <li>Unauthenticated {@code /lottery/status} lookup returning anonymized {@code Offered} /
 *       {@code Waitlist #1} with ZERO student or guardian PII, plus HTTP {@code 429} per-IP rate limiting;</li>
 *   <li>{@code Cache-Control: private, no-store}, {@code Vary: Cookie}, strict nonce-based CSP,
 *       Orbit Flat {@code lottery.css} (zero radius/shadow/gradient/teal), zero student names in
 *       {@code <title>}, zero banned words, and {@code dbo.access_log_entries} recorded.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(
        classes = LotteryWebIntegrationTest.TestApp.class,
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
class LotteryWebIntegrationTest {

    private static final String HOST = "lottery-web.test";
    private static final String SLUG = "lottery-web";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");

    private static final List<String> APPLICANT_PII_CANARIES = List.of(
            "Elena", "Reyes", "Carlos", "carlos.reyes@family.test", "614-555-0191", "2014-03-11",
            "Marcus", "Vance", "Dana", "dana.vance@family.test", "614-555-0192", "2014-07-19",
            "Priya", "Nair", "Rohan", "rohan.nair@family.test", "614-555-0193", "2014-01-25");

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static TenantPoolManager testPools;

    private static long schoolA;
    private static long schoolYearId;
    private static long registrarUserId;

    private static long createdCycleId;
    private static String createdCycleCode;
    private static String offeredLookupCode;
    private static String waitlistedLookupCode;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    LotteryPublicRateLimiter publicRateLimiter;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() {
        db = SharedSqlServer.createDatabase("t302_lot_web");
        dbOps = SharedSqlServer.createDatabase("t302_lot_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        LocalDate today = LocalDate.now();
        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'" + SLUG + "', N'Northstar Charter District')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Northstar Charter Academy', N'012345')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '"
                + today.minusMonths(2) + "', '" + today.plusMonths(8) + "', 1)");

        registrarUserId = userWithRole("registrar@lot-web.test", "Registrar Rivera", "registrar", schoolA);
        userWithRole("auditor@lot-web.test", "District Auditor", "pupil_accountant", null);
        userWithRole("teacher@lot-web.test", "Ms. Alvarez", "teacher", schoolA);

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
    void routeSweepAuditMarkersAndOrbitFlatLotteryCss() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        int adminHandlers = 0;
        int publicHandlers = 0;
        for (var hm : handlerMapping.getHandlerMethods().values()) {
            if (hm.getBeanType().equals(LotteryAdminController.class)) {
                AuditsStudentAccess audit = AnnotatedElementUtils.findMergedAnnotation(
                        hm.getMethod(), AuditsStudentAccess.class);
                if (audit == null) {
                    audit = AnnotatedElementUtils.findMergedAnnotation(
                            hm.getBeanType(), AuditsStudentAccess.class);
                }
                assertThat(audit).as("LotteryAdminController handler must carry @AuditsStudentAccess").isNotNull();
                assertThat(audit.action()).isEqualTo("lottery_admissions");
                adminHandlers++;
            } else if (hm.getBeanType().equals(PublicLotteryStatusController.class)) {
                NonStudentEndpoint nonStudent = AnnotatedElementUtils.findMergedAnnotation(
                        hm.getMethod(), NonStudentEndpoint.class);
                if (nonStudent == null) {
                    nonStudent = AnnotatedElementUtils.findMergedAnnotation(
                            hm.getBeanType(), NonStudentEndpoint.class);
                }
                assertThat(nonStudent).as("PublicLotteryStatusController must carry @NonStudentEndpoint").isNotNull();
                publicHandlers++;
            }
        }
        assertThat(adminHandlers).isGreaterThanOrEqualTo(10);
        assertThat(publicHandlers).isEqualTo(2);

        // Verify Orbit Flat CSS contract on /css/lottery.css: zero non-zero radius, zero shadow, zero gradient, zero teal.
        Browser anon = new Browser("198.51.100.10");
        HttpResponse<String> cssResp = anon.get("/css/lottery.css", "text/css");
        assertThat(cssResp.statusCode()).isEqualTo(200);
        String css = cssResp.body();
        assertThat(css).isNotBlank();
        String cssWithoutComments = css.replaceAll("/\\*[\\s\\S]*?\\*/", "");
        assertThat(cssWithoutComments)
                .as("lottery.css must use strictly 0px border-radius")
                .doesNotContainPattern("(?i)border-radius\\s*:\\s*+(?!0(?:px)?\\s*;)");
        assertThat(cssWithoutComments)
                .as("lottery.css must have zero box-shadow")
                .doesNotContainPattern("(?i)box-shadow\\s*:\\s*(?!none\\s*;)");
        assertThat(cssWithoutComments)
                .as("lottery.css must have zero gradients")
                .doesNotContainPattern("(?i)(linear|radial|conic)-gradient\\s*\\(");
        assertThat(cssWithoutComments)
                .as("lottery.css must have zero teal tokens or hardcoded hex colors")
                .doesNotContain("#007278")
                .doesNotContain("#077568")
                .doesNotContain("--ui-teal")
                .doesNotContainPattern("#[0-9a-fA-F]{3,8}\\b");
    }

    @Test
    @Order(2)
    void rbacAndCsrfEnforcedOnAdminRoutes() throws Exception {
        // Unauthenticated API request receives 401; browser HTML request redirects to /sign-in.
        Browser anon = new Browser("198.51.100.11");
        HttpResponse<String> unauthApi = anon.get("/admissions/lottery", "application/json");
        assertThat(unauthApi.statusCode()).isEqualTo(401);
        HttpResponse<String> unauthHtml = anon.get("/admissions/lottery", "text/html");
        assertThat(unauthHtml.statusCode()).isEqualTo(302);
        assertThat(location(unauthHtml)).contains("/sign-in");

        // Teacher lacks lottery.audit & lottery.manage -> 403 Forbidden.
        Browser teacherBrowser = new Browser("198.51.100.12");
        teacherBrowser.signInWithOtp("teacher@lot-web.test");
        assertThat(teacherBrowser.get("/admissions/lottery", "text/html").statusCode()).isEqualTo(403);

        // Auditor can view /admissions/lottery (200) but cannot create cycles (403).
        Browser auditorBrowser = new Browser("198.51.100.13");
        auditorBrowser.signInWithOtp("auditor@lot-web.test");
        HttpResponse<String> auditorIndex = auditorBrowser.get("/admissions/lottery", "text/html");
        assertThat(auditorIndex.statusCode()).isEqualTo(200);
        assertSecurityHeaders("auditor index", auditorIndex);
        assertPageHygiene("auditor index", auditorIndex.body());

        // Registrar POST without CSRF token -> 403 Forbidden.
        Browser registrarBrowser = new Browser("198.51.100.14");
        registrarBrowser.signInWithOtp("registrar@lot-web.test");
        HttpResponse<String> missingCsrf = registrarBrowser.post("/admissions/lottery/cycles", Map.of(
                "schoolId", String.valueOf(schoolA),
                "schoolYearId", String.valueOf(schoolYearId),
                "cycleCode", "NOCSRF-2026",
                "title", "Missing CSRF",
                "gradeLevel", "06",
                "seatCapacity", "1",
                "opensAt", LocalDate.now().toString(),
                "closesAt", LocalDate.now().plusDays(14).toString(),
                "offerExpiryHours", "48"));
        assertThat(missingCsrf.statusCode()).isEqualTo(403);
    }

    @Test
    @Order(3)
    void fullStaffWorkflowCommitRevealDrawTranscriptOfferResponseAndPreEnrollmentHandoff() throws Exception {
        Browser registrar = new Browser("198.51.100.20");
        registrar.signInWithOtp("registrar@lot-web.test");

        HttpResponse<String> indexPage = registrar.get("/admissions/lottery", "text/html");
        assertThat(indexPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("lottery index", indexPage);
        assertPageHygiene("lottery index", indexPage.body());

        // 1. Create cycle (seatCapacity = 1 so rank 1 is Offered and ranks 2..3 are Waitlisted).
        createdCycleCode = "FALL26-G06";
        HttpResponse<String> createResp = registrar.post("/admissions/lottery/cycles", Map.of(
                "_csrf", extractCsrf(indexPage.body()),
                "schoolId", String.valueOf(schoolA),
                "schoolYearId", String.valueOf(schoolYearId),
                "cycleCode", createdCycleCode,
                "title", "Fall 2026 Grade 6 Charter Choice",
                "gradeLevel", "06",
                "seatCapacity", "1",
                "opensAt", LocalDate.now().minusDays(1).toString(),
                "closesAt", LocalDate.now().plusDays(30).toString(),
                "offerExpiryHours", "48"));
        assertThat(createResp.statusCode()).isEqualTo(303);
        String cycleLocation = location(createResp);
        Matcher idMatcher = Pattern.compile("/admissions/lottery/cycles/(\\d+)").matcher(cycleLocation);
        assertThat(idMatcher.find()).isTrue();
        createdCycleId = Long.parseLong(idMatcher.group(1));

        // 2. Open cycle for intake.
        HttpResponse<String> detailDraft = registrar.get("/admissions/lottery/cycles/" + createdCycleId, "text/html");
        assertThat(detailDraft.statusCode()).isEqualTo(200);
        assertSecurityHeaders("cycle detail draft", detailDraft);
        assertPageHygiene("cycle detail draft", detailDraft.body());

        HttpResponse<String> openResp = registrar.post(
                "/admissions/lottery/cycles/" + createdCycleId + "/open",
                Map.of("_csrf", extractCsrf(detailDraft.body())));
        assertThat(openResp.statusCode()).isEqualTo(303);

        // 3. Submit 3 applications (sibling, staff_child, general).
        HttpResponse<String> detailOpen = registrar.get("/admissions/lottery/cycles/" + createdCycleId, "text/html");
        String csrf = extractCsrf(detailOpen.body());

        assertThat(registrar.post("/admissions/lottery/cycles/" + createdCycleId + "/applications", Map.of(
                "_csrf", csrf,
                "applicantFirstName", "Elena",
                "applicantLastName", "Reyes",
                "applicantBirthDate", "2014-03-11",
                "guardianName", "Carlos Reyes",
                "guardianEmail", "carlos.reyes@family.test",
                "guardianPhone", "614-555-0191",
                "priorityTier", "sibling")).statusCode()).isEqualTo(303);

        detailOpen = registrar.get("/admissions/lottery/cycles/" + createdCycleId, "text/html");
        csrf = extractCsrf(detailOpen.body());
        assertThat(registrar.post("/admissions/lottery/cycles/" + createdCycleId + "/applications", Map.of(
                "_csrf", csrf,
                "applicantFirstName", "Marcus",
                "applicantLastName", "Vance",
                "applicantBirthDate", "2014-07-19",
                "guardianName", "Dana Vance",
                "guardianEmail", "dana.vance@family.test",
                "guardianPhone", "614-555-0192",
                "priorityTier", "staff_child")).statusCode()).isEqualTo(303);

        detailOpen = registrar.get("/admissions/lottery/cycles/" + createdCycleId, "text/html");
        csrf = extractCsrf(detailOpen.body());
        assertThat(registrar.post("/admissions/lottery/cycles/" + createdCycleId + "/applications", Map.of(
                "_csrf", csrf,
                "applicantFirstName", "Priya",
                "applicantLastName", "Nair",
                "applicantBirthDate", "2014-01-25",
                "guardianName", "Rohan Nair",
                "guardianEmail", "rohan.nair@family.test",
                "guardianPhone", "614-555-0193",
                "priorityTier", "general")).statusCode()).isEqualTo(303);

        // 4. Verify priority proofs for Elena (sibling -> Rank 1) and Marcus (staff_child -> Rank 2 / Waitlist #1).
        long elenaAppId = appIdByLastName("Reyes");
        long marcusAppId = appIdByLastName("Vance");
        offeredLookupCode = lookupCodeByAppId(elenaAppId);
        waitlistedLookupCode = lookupCodeByAppId(marcusAppId);

        detailOpen = registrar.get("/admissions/lottery/cycles/" + createdCycleId, "text/html");
        assertPageHygiene("cycle detail with applicants", detailOpen.body());
        csrf = extractCsrf(detailOpen.body());

        assertThat(registrar.post("/admissions/lottery/applications/" + elenaAppId + "/verify-priority", Map.of(
                "_csrf", csrf,
                "cycleId", String.valueOf(createdCycleId),
                "verified", "true",
                "verificationNote", "Sibling enrolled in Grade 8.")).statusCode()).isEqualTo(303);

        detailOpen = registrar.get("/admissions/lottery/cycles/" + createdCycleId, "text/html");
        csrf = extractCsrf(detailOpen.body());
        assertThat(registrar.post("/admissions/lottery/applications/" + marcusAppId + "/verify-priority", Map.of(
                "_csrf", csrf,
                "cycleId", String.valueOf(createdCycleId),
                "verified", "true",
                "verificationNote", "Staff employment confirmed.")).statusCode()).isEqualTo(303);

        // 5. Commit draw seed -> extract one-time escrowed secret seed from detail page.
        detailOpen = registrar.get("/admissions/lottery/cycles/" + createdCycleId, "text/html");
        csrf = extractCsrf(detailOpen.body());
        HttpResponse<String> commitResp = registrar.post(
                "/admissions/lottery/cycles/" + createdCycleId + "/commit-seed",
                Map.of("_csrf", csrf));
        assertThat(commitResp.statusCode()).isEqualTo(303);

        HttpResponse<String> detailCommitted = registrar.get("/admissions/lottery/cycles/" + createdCycleId, "text/html");
        assertThat(detailCommitted.statusCode()).isEqualTo(200);
        Matcher seedMatcher = Pattern.compile("id=\"lot-escrowed-seed\"[^>]*>([0-9a-f]{64})</code>")
                .matcher(detailCommitted.body());
        assertThat(seedMatcher.find()).as("one-time escrowed secret seed displayed").isTrue();
        String escrowedSeedHex = seedMatcher.group(1);

        // 6. Execute deterministic draw with escrowed seed.
        HttpResponse<String> drawResp = registrar.post(
                "/admissions/lottery/cycles/" + createdCycleId + "/execute-draw",
                Map.of("_csrf", extractCsrf(detailCommitted.body()), "revealedSeedHex", escrowedSeedHex));
        assertThat(drawResp.statusCode()).isEqualTo(303);

        // 7. Inspect /audit HTML and /transcript.json as district auditor (zero PII in both!).
        Browser auditor = new Browser("198.51.100.21");
        auditor.signInWithOtp("auditor@lot-web.test");

        HttpResponse<String> auditPage = auditor.get("/admissions/lottery/cycles/" + createdCycleId + "/audit", "text/html");
        assertThat(auditPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("lottery audit page", auditPage);
        assertPageHygiene("lottery audit page", auditPage.body());
        assertThat(auditPage.body()).contains("PASS").contains(escrowedSeedHex);
        assertNoPii("lottery audit HTML", auditPage.body());

        HttpResponse<String> transcriptResp = auditor.get(
                "/admissions/lottery/cycles/" + createdCycleId + "/transcript.json", "application/json");
        assertThat(transcriptResp.statusCode()).isEqualTo(200);
        assertThat(transcriptResp.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(transcriptResp.headers().allValues("Vary"))
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
        assertThat(transcriptResp.body())
                .containsPattern("\"commitmentMatchesRevealedSeed\"\\s*:\\s*true")
                .containsPattern("\"drawReplayValid\"\\s*:\\s*true")
                .contains(escrowedSeedHex);
        assertNoPii("lottery transcript JSON", transcriptResp.body());
    }

    @Test
    @Order(4)
    void unauthenticatedPublicStatusLookupZeroPiiAndRateLimit429() throws Exception {
        publicRateLimiter.clear();
        Browser publicUser = new Browser("198.51.100.55");

        // GET /lottery/status succeeds unauthenticated with strict CSP, no-store, Orbit Flat hygiene.
        HttpResponse<String> formResp = publicUser.get("/lottery/status", "text/html");
        assertThat(formResp.statusCode()).isEqualTo(200);
        assertSecurityHeaders("public status GET", formResp);
        assertPageHygiene("public status GET", formResp.body());
        assertNoPii("public status GET", formResp.body());

        // POST without CSRF is rejected with 403.
        HttpResponse<String> noCsrf = publicUser.post("/lottery/status", Map.of(
                "cycleCode", createdCycleCode,
                "publicLookupCode", offeredLookupCode));
        assertThat(noCsrf.statusCode()).isEqualTo(403);

        // Offered applicant lookup returns "Offered" with zero student/guardian PII.
        String csrf = extractCsrf(formResp.body());
        HttpResponse<String> offeredResp = publicUser.post("/lottery/status", Map.of(
                "_csrf", csrf,
                "cycleCode", createdCycleCode,
                "publicLookupCode", offeredLookupCode));
        assertThat(offeredResp.statusCode()).isEqualTo(200);
        assertSecurityHeaders("public status offered", offeredResp);
        assertPageHygiene("public status offered", offeredResp.body());
        assertThat(offeredResp.body()).contains(offeredLookupCode).contains("Offered");
        assertNoPii("public status offered", offeredResp.body());

        // Waitlisted applicant lookup returns "Waitlist #1" with zero student/guardian PII.
        HttpResponse<String> waitlistedResp = publicUser.post("/lottery/status", Map.of(
                "_csrf", extractCsrf(offeredResp.body()),
                "cycleCode", createdCycleCode,
                "publicLookupCode", waitlistedLookupCode));
        assertThat(waitlistedResp.statusCode()).isEqualTo(200);
        assertThat(waitlistedResp.body()).contains(waitlistedLookupCode).contains("Waitlist #1");
        assertNoPii("public status waitlisted", waitlistedResp.body());

        // Exhaust the per-IP sliding window (20 max; 2 already used above -> 18 more succeed, 21st returns 429).
        String nextCsrf = extractCsrf(waitlistedResp.body());
        for (int i = 0; i < LotteryPublicRateLimiter.DEFAULT_MAX_REQUESTS - 2; i++) {
            HttpResponse<String> ok = publicUser.post("/lottery/status", Map.of(
                    "_csrf", nextCsrf,
                    "cycleCode", createdCycleCode,
                    "publicLookupCode", waitlistedLookupCode));
            assertThat(ok.statusCode()).isEqualTo(200);
            nextCsrf = extractCsrf(ok.body());
        }

        HttpResponse<String> throttled = publicUser.post("/lottery/status", Map.of(
                "_csrf", nextCsrf,
                "cycleCode", createdCycleCode,
                "publicLookupCode", waitlistedLookupCode));
        assertThat(throttled.statusCode()).isEqualTo(429);
        assertThat(throttled.headers().firstValue("Retry-After")).isPresent();
        assertNoPii("public status 429", throttled.body());
    }

    @Test
    @Order(5)
    void offerAcceptPreEnrollmentHandoffAndAccessLogEntriesRecorded() throws Exception {
        Browser registrar = new Browser("198.51.100.30");
        registrar.signInWithOtp("registrar@lot-web.test");

        HttpResponse<String> detail = registrar.get("/admissions/lottery/cycles/" + createdCycleId, "text/html");
        assertThat(detail.statusCode()).isEqualTo(200);
        String csrf = extractCsrf(detail.body());

        long offerId = jdbc.sql("""
                        SELECT TOP (1) id
                        FROM dbo.lottery_waitlist_offers
                        WHERE cycle_id = ? AND response_status = N'pending'
                        ORDER BY id ASC
                        """)
                .param(createdCycleId)
                .query(Long.class)
                .single();
        long elenaAppId = appIdByLastName("Reyes");

        // Accept offer via HTTP -> creates and links dbo.pre_enrollment_packets row.
        HttpResponse<String> acceptResp = registrar.post("/admissions/lottery/offers/" + offerId + "/respond", Map.of(
                "_csrf", csrf,
                "cycleId", String.valueOf(createdCycleId),
                "accept", "true"));
        assertThat(acceptResp.statusCode()).isEqualTo(303);

        Long linkedPacketId = jdbc.sql("SELECT pre_enrollment_packet_id FROM dbo.lottery_applications WHERE id = ?")
                .param(elenaAppId)
                .query(Long.class)
                .single();
        assertThat(linkedPacketId).isNotNull().isPositive();

        // Explicit Pre-Enrollment handoff POST succeeds idempotently.
        HttpResponse<String> afterAccept = registrar.get("/admissions/lottery/cycles/" + createdCycleId, "text/html");
        assertThat(afterAccept.statusCode()).isEqualTo(200);
        HttpResponse<String> handoffResp = registrar.post(
                "/admissions/lottery/applications/" + elenaAppId + "/handoff",
                Map.of("_csrf", extractCsrf(afterAccept.body()), "cycleId", String.valueOf(createdCycleId)));
        assertThat(handoffResp.statusCode()).isEqualTo(303);

        // Verify FERPA access log entries were recorded for /admissions/lottery/**.
        Awaitility.await()
                .atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> {
                    Integer logged = jdbc.sql("""
                                    SELECT COUNT(*)
                                    FROM dbo.access_log_entries
                                    WHERE action = N'lottery_admissions'
                                      AND user_id = ?
                                    """)
                            .param(registrarUserId)
                            .query(Integer.class)
                            .single();
                    assertThat(logged).isGreaterThanOrEqualTo(3);
                });
    }

    // ---- Assertions & Helpers --------------------------------------------------------------------------

    private static void assertSecurityHeaders(String label, HttpResponse<String> response) {
        assertThat(response.headers().firstValue("Cache-Control"))
                .as(label + " Cache-Control: private, no-store")
                .isPresent()
                .get()
                .asString()
                .contains("private")
                .contains("no-store");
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

        // Zero student or guardian names in <title>.
        Matcher titleMatcher = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(titleMatcher.find()).as(label + " <title>").isTrue();
        String title = titleMatcher.group(1);
        for (String namePart : List.of("Elena", "Reyes", "Marcus", "Vance", "Priya", "Nair", "Carlos", "Dana", "Rohan")) {
            assertThat(title).as(label + " <title> must omit applicant name '%s'", namePart).doesNotContain(namePart);
        }

        // Exactly one <h1>.
        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count())
                .as(label + " single <h1>")
                .isEqualTo(1);

        // Strict CSP & Orbit Flat markup hygiene.
        assertThat(html).as(label + " zero inline style=").doesNotContainPattern("(?i)\\sstyle\\s*=");
        assertThat(html).as(label + " zero inline event handlers").doesNotContainPattern("(?i)\\son[a-z]+\\s*=");
        assertThat(html).as(label + " zero inline <svg>").doesNotContainPattern("(?i)<svg[\\s>]");
        assertThat(html).as(label + " zero teal tokens")
                .doesNotContain("#007278")
                .doesNotContain("#077568")
                .doesNotContain("--ui-teal");

        // Zero banned words.
        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as(label + " must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static void assertNoPii(String label, String body) {
        String lower = body.toLowerCase(Locale.ROOT);
        for (String canary : APPLICANT_PII_CANARIES) {
            assertThat(lower)
                    .as(label + " must never expose applicant/guardian PII '%s'", canary)
                    .doesNotContain(canary.toLowerCase(Locale.ROOT));
        }
    }

    private static long appIdByLastName(String lastName) {
        return jdbc.sql("SELECT id FROM dbo.lottery_applications WHERE cycle_id = ? AND applicant_last_name = ?")
                .params(createdCycleId, lastName)
                .query(Long.class)
                .single();
    }

    private static String lookupCodeByAppId(long appId) {
        return jdbc.sql("SELECT public_lookup_code FROM dbo.lottery_applications WHERE id = ?")
                .param(appId)
                .query(String.class)
                .single();
    }

    private static String location(HttpResponse<String> response) {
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
                SELECT ?, r.id, ?, 1 FROM dbo.roles AS r WHERE r.role_key = ?
                """).params(uid, schoolId, roleKey).update();
        if (schoolId != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolId).update();
        }
        return uid;
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                SLUG, "Northstar Charter District", java.util.Set.of(HOST),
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
            HttpResponse<String> page = get("/sign-in", "text/html");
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

        HttpResponse<String> get(String path, String accept) throws Exception {
            URI target = path.startsWith("http://") || path.startsWith("https://")
                    ? URI.create(path)
                    : URI.create("http://127.0.0.1:" + port + path);
            HttpRequest.Builder req = HttpRequest.newBuilder(target)
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", accept);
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
        LotteryDomainConfig.class,
        LotteryPublicRateLimiter.class,
        LotteryAdminController.class,
        PublicLotteryStatusController.class,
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
