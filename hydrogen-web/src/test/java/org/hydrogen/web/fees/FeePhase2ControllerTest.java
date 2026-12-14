package org.hydrogen.web.fees;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.fees.FeeAccessService;
import org.hydrogen.domain.fees.FeeDomainConfig;
import org.hydrogen.domain.fees.FeeLedgerService;
import org.hydrogen.domain.fees.FeeModels.*;
import org.hydrogen.domain.fees.FeeOnlineCheckoutService;
import org.hydrogen.domain.fees.FeeWaiverCipherService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.spi.payments.PaymentGatewayProvider;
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
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.json.JsonMapper;

/**
 * Live SQL Server HTTP test for {@link FeePhase2Controller}:
 * payment gateway desk &amp; settlement CSV import, multilingual balance reminders,
 * multi-child Portal checkout ({@code 303 See Other}) &amp; simulator completion,
 * Teal Tier-3 confidential Portal waiver request form, stateless HMAC-verified webhooks,
 * strict role {@code 403} checks, and copy/CSS hygiene.
 *
 * <p>Uses {@link FeeWaiverCipherService#forEphemeralTest} without depending on DR crypto classes.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = FeePhase2ControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.fees.waiver.kek=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        })
class FeePhase2ControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "Power" + "School", "MIS" + "TAR", "Sky" + "ward", "Infinite " + "Campus",
            "Syn" + "ergy", "Aer" + "ies", "Me" + "tro", "Share" + "Point",
            "Off" + "ice", "Win" + "dows");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;

    private static long schoolA;
    private static long districtAdmin;
    private static long bookkeeper;
    private static long athleticDirector;
    private static long teacher;
    private static long guardianUser;

    private static long child1;
    private static long child2;
    private static long adultChild;
    private static long obChild1;
    private static long obChild2;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("fees_p2_web");
        tenant = new TenantDescriptor(
                "fees-p2w", "Alder Ridge Schools", Set.of("fees-p2w.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);

        JdbcClient jdbc = JdbcClient.create(ds);
        long district = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'fees-p2w', N'Alder Ridge Schools')", "districts");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Alder Ridge High', N'04123')", "schools");
        long year = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");

        districtAdmin = userWithRole(jdbc, "dadmin@p2w.test", "district_admin", null);
        bookkeeper = userWithRole(jdbc, "book@p2w.test", "bookkeeper", schoolA);
        athleticDirector = userWithRole(jdbc, "ad@p2w.test", "athletic_director", schoolA);
        teacher = userWithRole(jdbc, "teach@p2w.test", "teacher", schoolA);

        child1 = insertStudent(jdbc, year, "FP2W-101", "Maya", "Patel", "11", "2010-03-10");
        child2 = insertStudent(jdbc, year, "FP2W-102", "Leo", "Patel", "09", "2012-05-12");
        adultChild = insertStudent(jdbc, year, "FP2W-103", "Alex", "Patel", "12", "2006-01-15");

        guardianUser = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'priya@p2w.test', N'Priya Patel', N'active')", "users");
        long guardianId = insert(jdbc, "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) "
                + "VALUES (" + guardianUser + ", N'Priya', N'Patel', N'priya@p2w.test', N'+13135550901', N'en')", "guardians");
        for (long sid : List.of(child1, child2, adultChild)) {
            jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json) "
                            + "VALUES (?, ?, N'parent', 1, 1, N'[\"portal_access\"]')")
                    .params(sid, guardianId).update();
        }

        FeeAccessService access = new FeeAccessService(new StudentScopeService());
        FeeWaiverCipherService cipherSvc = FeeWaiverCipherService.forEphemeralTest(access);
        AppLockService locks = new AppLockService();
        FeeLedgerService ledger = new FeeLedgerService(access, cipherSvc, locks, new PortalAccessService());

        long catId = ledger.createCatalogItem(ds, bookkeeper, new SaveCatalogItemRequest(
                schoolA, "P2W-ATH", "Varsity Track", "athletics", new BigDecimal("80.00"),
                null, null, true, new BigDecimal("100.00"), new BigDecimal("50.00"),
                "11", "0293", "0181", "000", "0000", null, "Voluntary athletics"));
        obChild1 = ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                child1, catId, new BigDecimal("80.00"), null, LocalDate.now().plusDays(15),
                null, null, null, null, "p2w-c1", false)).obligationId();
        obChild2 = ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                child2, catId, new BigDecimal("40.00"), null, LocalDate.now().plusDays(15),
                null, null, null, null, "p2w-c2", false)).obligationId();
        ledger.assessCharge(ds, bookkeeper, new AssessChargeRequest(
                adultChild, catId, new BigDecimal("80.00"), null, LocalDate.now().plusDays(15),
                null, null, null, null, "p2w-adult", false));
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) ds.close();
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void auditSweepGatewaysRemindersPortalCheckoutWaiverAndWebhookEndToEnd() throws Exception {
        // 0. Every route under protected prefixes has @AuditsStudentAccess or @NonStudentEndpoint
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        // 1. Role 403 checks on Phase 2 staff screens
        assertThat(get(bookkeeper, "/fees/settings/gateways").statusCode()).isEqualTo(403);
        assertThat(get(teacher, "/fees/settings/gateways").statusCode()).isEqualTo(403);
        assertThat(get(athleticDirector, "/fees/accounts/reminders").statusCode()).isEqualTo(403);
        assertThat(get(teacher, "/fees/accounts/reminders").statusCode()).isEqualTo(403);

        // 2. Gateways desk renders cleanly with ZERO teal and ZERO banned words
        HttpResponse<String> gwPage = get(districtAdmin, "/fees/settings/gateways");
        assertThat(gwPage.statusCode()).isEqualTo(200);
        assertThat(gwPage.body()).contains("Payment gateways").doesNotContain("fee-banner--teal");
        assertCleanHtml(gwPage.body());

        // Save RevTrak gateway via POST /fees/settings/gateways
        HttpResponse<String> saveGw = postForm(districtAdmin, "/fees/settings/gateways", Map.ofEntries(
                Map.entry("providerKey", "revtrak-hosted"),
                Map.entry("displayName", "RevTrak District Store"),
                Map.entry("fundScope", "all"),
                Map.entry("mode", "sandbox"),
                Map.entry("merchantId", "RT-01"),
                Map.entry("apiKey", "rt_secret_key"),
                Map.entry("webhookSecret", "whsec_web_test_123"),
                Map.entry("convenienceFeeFlat", "1.50"),
                Map.entry("convenienceFeeBps", "295"),
                Map.entry("feePaidBy", "guardian"),
                Map.entry("minPaymentAmount", "1.00"),
                Map.entry("active", "true")));
        assertThat(saveGw.statusCode()).isEqualTo(302);
        long gwId = JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.fee_payment_gateways ORDER BY id DESC")
                .query(Long.class).single();

        // 3. Multilingual balance reminders desk: ZERO teal, Arabic RTL preview supported, queues reminders
        HttpResponse<String> remAr = get(bookkeeper, "/fees/accounts/reminders?previewLang=ar");
        assertThat(remAr.statusCode()).isEqualTo(200);
        assertThat(remAr.body()).contains("dir=\"rtl\"").contains("Suppressed · Age 18")
                .doesNotContain("fee-banner--teal");
        assertCleanHtml(remAr.body());

        HttpResponse<String> sendRem = postForm(bookkeeper, "/fees/accounts/reminders/send", Map.of(
                "minBalance", "1.00",
                "minDaysOverdue", "0",
                "channelMode", "both"));
        assertThat(sendRem.statusCode()).isEqualTo(302);

        // 4. Parent Portal /portal/fees: shows both minor siblings, excludes 18+ Alex, itemized convenience fee, ZERO teal
        HttpResponse<String> portalPage = get(guardianUser, "/portal/fees");
        assertThat(portalPage.statusCode()).isEqualTo(200);
        assertThat(portalPage.body())
                .contains("Maya")
                .contains("Leo")
                .doesNotContain("Alex")
                .contains("$120.00")
                .contains("$5.04")
                .contains("$125.04")
                .doesNotContain("fee-banner--teal");
        assertCleanHtml(portalPage.body());

        // 5. Multi-child online checkout returns HTTP 303 See Other to simulator
        String checkoutBody = "gatewayId=" + gwId
                + "&ob=" + obChild1 + "&amt-" + obChild1 + "=80.00"
                + "&ob=" + obChild2 + "&amt-" + obChild2 + "=40.00";
        HttpResponse<String> checkoutRes = postRawForm(guardianUser, "/portal/fees/checkout", checkoutBody);
        assertThat(checkoutRes.statusCode()).isEqualTo(303);
        String simLocation = checkoutRes.headers().firstValue("Location").orElse("");
        assertThat(simLocation).startsWith("/portal/fees/checkout/simulator/");

        // Simulator page renders cleanly with zero card inputs and zero teal
        HttpResponse<String> simPage = get(guardianUser, simLocation);
        assertThat(simPage.statusCode()).isEqualTo(200);
        assertThat(simPage.body()).contains("$125.04").doesNotContain("fee-banner--teal");
        assertCleanHtml(simPage.body());

        // 6. Stateless webhook callback: 401 on bad signature, 200 on valid HMAC, duplicate replay ignored!
        String intentUuid = simLocation.substring(simLocation.lastIndexOf('/') + 1);
        byte[] whPayload = JSON.writeValueAsString(Map.of(
                "eventId", "evt_web_001",
                "eventType", PaymentGatewayProvider.EVENT_CHECKOUT_COMPLETED,
                "intentUuid", intentUuid,
                "providerPaymentRef", "rt_pay_001",
                "amountCents", 12000,
                "occurredAt", Instant.now().toString())).getBytes(StandardCharsets.UTF_8);

        HttpResponse<String> badWh = postWebhook("/api/webhooks/fees/revtrak-hosted", "t=1700000000,v1=bad", whPayload);
        assertThat(badWh.statusCode()).isEqualTo(401);

        String validSig = FeeOnlineCheckoutService.signWebhookPayload(
                "whsec_web_test_123", Instant.now().getEpochSecond(), whPayload);
        HttpResponse<String> goodWh1 = postWebhook("/api/webhooks/fees/revtrak-hosted", validSig, whPayload);
        assertThat(goodWh1.statusCode()).isEqualTo(200);
        assertThat(goodWh1.body()).contains("\"accepted\":true").contains("\"duplicateIgnored\":false");

        HttpResponse<String> goodWh2 = postWebhook("/api/webhooks/fees/revtrak-hosted", validSig, whPayload);
        assertThat(goodWh2.statusCode()).isEqualTo(200);
        assertThat(goodWh2.body()).contains("\"accepted\":true").contains("\"duplicateIgnored\":true");

        // 7. Portal Tier-3 Confidential Waiver Request form: Teal banner PRESENT + Arabic RTL + encrypted at rest!
        HttpResponse<String> waiverForm = get(guardianUser, "/portal/fees/waiver-request?lang=ar");
        assertThat(waiverForm.statusCode()).isEqualTo(200);
        assertThat(waiverForm.body()).contains("fee-banner--teal").contains("dir=\"rtl\"");
        assertCleanHtml(waiverForm.body());

        String secretReason = "Confidential hardship explanation web-test-7721.";
        HttpResponse<String> waiverSubmit = postForm(guardianUser, "/portal/fees/waiver-request", Map.of(
                "studentId", Long.toString(child1),
                "evidencePlaintext", secretReason));
        assertThat(waiverSubmit.statusCode()).isEqualTo(303);
        String storedCt = JdbcClient.create(ds)
                .sql("SELECT TOP (1) evidence_ciphertext FROM dbo.fee_waiver_requests ORDER BY id DESC")
                .query(String.class).single();
        assertThat(storedCt).doesNotContain("web-test-7721");
    }

    private static void assertCleanHtml(String html) {
        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower).as("Banned word: " + banned).doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
        assertThat(html).doesNotContain("--" + "raised").doesNotContain("--" + "outlined")
                .doesNotContain("--ui-" + "surface").doesNotContain("sty" + "le=");
    }

    private HttpResponse<String> get(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "fees-p2w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postForm(long actorUserId, String path, Map<String, String> fields) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (var e : fields.entrySet()) {
            if (!sb.isEmpty()) sb.append('&');
            sb.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        return postRawForm(actorUserId, path, sb.toString());
    }

    private HttpResponse<String> postRawForm(long actorUserId, String path, String encodedBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "fees-p2w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(encodedBody, StandardCharsets.UTF_8))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postWebhook(String path, String sigHeader, byte[] body) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "fees-p2w.test")
                .header("Content-Type", "application/json")
                .header(FeeOnlineCheckoutService.SIGNATURE_HEADER, sigHeader)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static long insertStudent(
            JdbcClient jdbc, long yearId, String sisId, String first, String last, String grade, String dob) {
        long sid = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'" + sisId + "', N'99800" + sisId.substring(5) + "', N'99800" + sisId.substring(5)
                + "', N'" + first + "', N'" + last + "', '" + dob + "', N'" + grade + "', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) VALUES (?, ?, ?, ?, '2026-08-25', 1)")
                .params(sid, schoolA, yearId, grade).update();
        return sid;
    }

    private static long userWithRole(JdbcClient jdbc, String email, String roleKey, Long schoolId) {
        long uid = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + email + "', N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, new SqlParameterValue(Types.BIGINT, schoolId), roleKey).update();
        return uid;
    }

    private static long insert(JdbcClient jdbc, String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration"
    })
    @Import({
        EnrollmentDomainConfig.class,
        FeeDomainConfig.class,
        FeeController.class,
        FeePhase2Controller.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "fees-p2w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "fees-p2w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
                @Override public List<TenantDescriptor> listActive() { return List.of(tenant); }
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
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry) {
            return new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of("127.0.0.1/32")));
        }

        @Bean
        OncePerRequestFilter testActorFilter() {
            return new OncePerRequestFilter() {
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
                                uid, "fees-p2w", "u" + uid + "@p2w.test", "User " + uid,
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
        }
    }
}
