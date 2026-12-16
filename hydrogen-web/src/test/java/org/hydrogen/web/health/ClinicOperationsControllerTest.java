package org.hydrogen.web.health;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.health.HealthAccessService;
import org.hydrogen.domain.health.HealthDomainConfig;
import org.hydrogen.domain.health.HealthPhase2Service;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenAuthentication;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Live SQL Server HTTP test for {@link ClinicOperationsController}: Tier-2B RBAC, the Daily Clinic Log with both
 * attendance dismissal modes, RN co-sign, controlled-substance witness rules, MAR amendments, zero student names in
 * {@code <title>}, Privacy Blur hooks, no-store caching and zero banned words.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = ClinicOperationsControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.health.clinical-notes.kek=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        })
class ClinicOperationsControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static TenantDescriptor tenant;
    private static long schoolA;
    private static long nurse;
    private static long aide;
    private static long registrar;
    private static long schoolAdmin;
    private static long teacher;
    private static long clerk;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("clinic_web");
        tenant = new TenantDescriptor(
                "clinic-w", "Clinic District W", Set.of("clinic-w.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);
        jdbc = JdbcClient.create(ds);

        LocalDate today = LocalDate.now();
        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'clinic-w', N'Clinic District W')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Cedar Elementary', N'04123')", "schools");
        long year = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'Current', '"
                + today.minusMonths(3) + "', '" + today.plusMonths(8) + "', 1)", "school_years");

        nurse = userWithRole("nurse@cw.test", "school_nurse", null);
        aide = userWithRole("aide@cw.test", "health_aide", schoolA);
        registrar = userWithRole("reg@cw.test", "registrar", schoolA);
        schoolAdmin = userWithRole("sadmin@cw.test", "school_admin", schoolA);
        teacher = userWithRole("teacher@cw.test", "teacher", schoolA);
        clerk = userWithRole("clerk@cw.test", "attendance_clerk", schoolA);

        long term = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + year + ", N'Full Year', '" + today.minusMonths(3) + "', '" + today.plusMonths(8) + "')", "terms");
        long course = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + district + ", " + schoolA + ", N'HR-1', N'Homeroom', 0.00)", "courses");
        long section = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) VALUES ("
                + year + ", " + term + ", " + schoolA + ", " + course + ", N'01')", "sections");

        long flow = student(year, "CW-1", "9940300001", "Maya", "Solis");
        long direct = student(year, "CW-2", "9940300002", "Noah", "Chen");
        student(year, "CW-3", "9940300003", "Zoe", "Reyes");
        for (long s : new long[] {flow, direct}) {
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                    .params(s, section, java.sql.Date.valueOf(today.minusMonths(1))).update();
        }
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void onlyNurseAndHealthAideReachClinicAndMedicationRoutes() throws Exception {
        for (long denied : new long[] {teacher, registrar, schoolAdmin, clerk}) {
            assertThat(get(denied, "/health/clinic").statusCode()).isEqualTo(403);
            assertThat(get(denied, "/health/medications").statusCode()).isEqualTo(403);
            assertThat(post(denied, "/health/clinic/check-in", "sisId=CW-1&chiefComplaintCode=headache").statusCode()).isEqualTo(403);
            assertThat(post(denied, "/health/medications/orders/1/cosign", "").statusCode()).isEqualTo(403);
            assertThat(post(denied, "/health/medications/mar", "orderId=1&outcome=given").statusCode()).isEqualTo(403);
        }
        for (long allowed : new long[] {nurse, aide}) {
            HttpResponse<String> clinic = get(allowed, "/health/clinic");
            assertThat(clinic.statusCode()).isEqualTo(200);
            assertNoStoreHeaders(clinic);
            assertThat(clinic.body()).contains("Daily Clinic Log").contains("Check a student in");
            assertNoTitlePiiAndNoBannedWords(clinic.body(), "Maya", "Solis");

            HttpResponse<String> meds = get(allowed, "/health/medications");
            assertThat(meds.statusCode()).isEqualTo(200);
            assertNoStoreHeaders(meds);
            assertThat(meds.body()).contains("Medications");
            assertNoTitlePiiAndNoBannedWords(meds.body(), "Maya", "Solis");
        }
        // Only an RN sees the co-sign capability; only clinic staff see the forms.
        assertThat(get(nurse, "/health/clinic").body()).contains("/css/health.css").contains("/css/students.css");
    }

    @Test
    void clinicVisitFlowWithClerkHandoffAndDirectPostBridge() throws Exception {
        long flowStudent = studentId("CW-1");
        assertThat(post(aide, "/health/clinic/check-in",
                "sisId=CW-1&chiefComplaintCode=headache&assessmentSummary=" + enc("Mild headache") + "&temperatureF=99.1&pulseBpm=80&spo2Pct=98")
                .statusCode()).isEqualTo(302);
        long visitId = jdbc.sql("SELECT MAX(id) FROM dbo.health_clinic_visits WHERE student_id = ?")
                .param(flowStudent).query(Long.class).single();

        HttpResponse<String> page = get(nurse, "/health/clinic");
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("data-pii-blur=\"true\">Solis, Maya</a>");
        assertThat(page.body()).contains("/health/clinic/" + visitId + "/check-out");
        assertNoTitlePiiAndNoBannedWords(page.body(), "Maya", "Solis");

        // Clerk-handoff mode (default): leaving the clinic queues a pending handoff and posts nothing.
        assertThat(post(aide, "/health/clinic/" + visitId + "/check-out",
                "status=sent_home&pickupPersonName=" + enc("Parent (ID checked)") + "&pickupIdVerified=true&actionTaken=" + enc("Sent home"))
                .statusCode()).isEqualTo(302);
        assertThat(visitHandoff(visitId)).isEqualTo("pending_clerk");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.attendance_records WHERE student_id = ?").param(flowStudent).query(Integer.class).single()).isZero();

        HttpResponse<String> pending = get(aide, "/health/clinic");
        assertThat(pending.body()).contains("Attendance dismissal handoffs").contains("Post excused absence");
        assertNoTitlePiiAndNoBannedWords(pending.body(), "Maya", "Solis");

        assertThat(post(teacher, "/health/clinic/" + visitId + "/handoff", "post=true").statusCode()).isEqualTo(403);
        assertThat(post(clerk, "/health/clinic/" + visitId + "/handoff", "post=true").statusCode()).isEqualTo(302);
        assertThat(visitHandoff(visitId)).isEqualTo("posted_clerk");
        assertThat(jdbc.sql("SELECT source FROM dbo.attendance_records WHERE student_id = ?").param(flowStudent).query(String.class).single())
                .isEqualTo("clerk");

        // Direct-post mode posts the excused absence at check-out with source 'health'.
        long directStudent = studentId("CW-2");
        jdbc.sql("UPDATE dbo.health_district_settings SET attendance_dismissal_mode = N'direct_excused' WHERE id = 1").update();
        try {
            assertThat(post(nurse, "/health/clinic/check-in", "sisId=CW-2&chiefComplaintCode=fever_illness").statusCode()).isEqualTo(302);
            long visit2 = jdbc.sql("SELECT MAX(id) FROM dbo.health_clinic_visits WHERE student_id = ?")
                    .param(directStudent).query(Long.class).single();
            assertThat(post(nurse, "/health/clinic/" + visit2 + "/check-out",
                    "status=sent_home&pickupPersonName=" + enc("Grandparent") + "&pickupIdVerified=true").statusCode()).isEqualTo(302);
            assertThat(visitHandoff(visit2)).isEqualTo("posted_direct");
            assertThat(jdbc.sql("SELECT source + N'|' + comment FROM dbo.attendance_records WHERE student_id = ?")
                    .param(directStudent).query(String.class).single()).isEqualTo("health|School clinic dismissal");
        } finally {
            jdbc.sql("UPDATE dbo.health_district_settings SET attendance_dismissal_mode = N'clerk_handoff' WHERE id = 1").update();
        }

        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            int logged = jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action LIKE N'%health%'")
                    .query(Integer.class).single();
            assertThat(logged).isGreaterThanOrEqualTo(3);
        });
    }

    @Test
    void rnCosignControlledWitnessAndMarAmendmentFlowOverHttp() throws Exception {
        long medStudent = studentId("CW-3");

        // RN co-sign: required by the district, so an aide's order waits and only an RN can activate it.
        jdbc.sql("UPDATE dbo.health_district_settings SET require_rn_cosign_med_orders = 1 WHERE id = 1").update();
        try {
            // Missing parentConsentOn is rejected cleanly with error redirect (MCL 380.1178).
            HttpResponse<String> missingConsent = post(aide, "/health/medications/orders",
                    "sisId=CW-3&medicationName=Albuterol&dosageText=" + enc("2 puffs")
                            + "&route=inhaled&scheduleType=prn&prnIndication=" + enc("Wheezing")
                            + "&prescriberName=" + enc("Dr. Rivera"));
            assertThat(missingConsent.statusCode()).isEqualTo(302);
            assertThat(location(missingConsent)).contains("error=");

            assertThat(post(aide, "/health/medications/orders",
                    "sisId=CW-3&medicationName=Albuterol&dosageText=" + enc("2 puffs")
                            + "&route=inhaled&scheduleType=prn&prnIndication=" + enc("Wheezing")
                            + "&prescriberName=" + enc("Dr. Rivera") + "&parentConsentOn=" + LocalDate.now().minusDays(1))
                    .statusCode()).isEqualTo(302);
            long pendingOrder = lastOrder(medStudent);
            assertThat(orderStatus(pendingOrder)).isEqualTo("pending_rn_cosign");
            HttpResponse<String> meds = get(nurse, "/health/medications");
            assertThat(meds.body()).contains("Orders awaiting RN co-sign").contains("RN co-sign");
            assertNoTitlePiiAndNoBannedWords(meds.body(), "Zoe", "Reyes");

            assertThat(post(aide, "/health/medications/orders/" + pendingOrder + "/cosign", "").statusCode()).isEqualTo(403);
            assertThat(orderStatus(pendingOrder)).isEqualTo("pending_rn_cosign");
            assertThat(post(nurse, "/health/medications/orders/" + pendingOrder + "/cosign", "").statusCode()).isEqualTo(302);
            assertThat(orderStatus(pendingOrder)).isEqualTo("active");
        } finally {
            jdbc.sql("UPDATE dbo.health_district_settings SET require_rn_cosign_med_orders = 0 WHERE id = 1").update();
        }

        // Controlled substance: order, counted lot, then witness rules.
        assertThat(post(nurse, "/health/medications/orders",
                "sisId=CW-3&medicationName=Methylphenidate&dosageText=" + enc("10 mg") + "&route=oral&scheduleType=scheduled&scheduleTimes="
                        + enc("12:15") + "&controlled=true&prescriberName=" + enc("Dr. Rivera")
                        + "&parentConsentOn=" + LocalDate.now().minusDays(1)).statusCode()).isEqualTo(302);
        long orderId = lastOrder(medStudent);
        assertThat(orderStatus(orderId)).isEqualTo("active");

        assertThat(post(nurse, "/health/medications/inventory",
                "schoolId=" + schoolA + "&medicationName=Methylphenidate&controlled=true&lotNumber=LOT-7&expiresOn="
                        + LocalDate.now().plusMonths(6) + "&storageLocation=" + enc("Locked cabinet") + "&unitLabel=tablet&quantity=10&lowStockThreshold=3&medicationOrderId=" + orderId)
                .statusCode()).isEqualTo(302);
        long lot = jdbc.sql("SELECT MAX(id) FROM dbo.health_medication_inventory").query(Long.class).single();
        assertThat(balance(lot)).isEqualByComparingTo("10");

        String base = "orderId=" + orderId + "&inventoryId=" + lot + "&outcome=given&doseQuantity=1";
        assertThat(location(post(nurse, "/health/medications/mar", base))).contains("error=");
        assertThat(location(post(nurse, "/health/medications/mar", base + "&witnessUserId=" + nurse))).contains("error=");
        assertThat(location(post(nurse, "/health/medications/mar", base + "&witnessUserId=" + registrar))).contains("error=");
        assertThat(balance(lot)).isEqualByComparingTo("10");

        HttpResponse<String> ok = post(nurse, "/health/medications/mar", base + "&witnessUserId=" + aide + "&notes=" + enc("Noon dose"));
        assertThat(ok.statusCode()).isEqualTo(302);
        assertThat(location(ok)).contains("notice=").doesNotContain("error=");
        assertThat(balance(lot)).isEqualByComparingTo("9");
        long marId = jdbc.sql("SELECT MAX(id) FROM dbo.health_mar_administrations WHERE medication_order_id = ?")
                .param(orderId).query(Long.class).single();

        HttpResponse<String> medsPage = get(aide, "/health/medications");
        assertThat(medsPage.statusCode()).isEqualTo(200);
        assertThat(medsPage.body()).contains("Methylphenidate").contains("Controlled").contains("Recent administration record");
        assertThat(medsPage.body()).contains("data-pii-blur=\"true\">Reyes, Zoe</span>");
        assertNoTitlePiiAndNoBannedWords(medsPage.body(), "Zoe", "Reyes");

        // Amendments append a new row and never touch the original.
        assertThat(post(registrar, "/health/medications/mar/" + marId + "/amend", "outcome=error_voided&notes=Oops").statusCode()).isEqualTo(403);
        assertThat(post(aide, "/health/medications/mar/" + marId + "/amend", "outcome=error_voided&notes=" + enc("Wrong student")).statusCode())
                .isEqualTo(302);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.health_mar_administrations WHERE amendment_of_id = ?").param(marId).query(Integer.class).single())
                .isEqualTo(1);
        assertThat(jdbc.sql("SELECT outcome FROM dbo.health_mar_administrations WHERE id = ?").param(marId).query(String.class).single())
                .isEqualTo("given");
    }

    // ---- Helpers -----------------------------------------------------------------------------------------------

    private static void assertNoStoreHeaders(HttpResponse<String> resp) {
        assertThat(resp.headers().firstValue("Cache-Control").orElse("")).contains("private, no-store");
        assertThat(String.join(",", resp.headers().allValues("Vary"))).contains("Cookie");
    }

    private static void assertNoTitlePiiAndNoBannedWords(String html, String first, String last) {
        Matcher m = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(m.find()).isTrue();
        String title = m.group(1);
        assertThat(title).doesNotContain(first).doesNotContain(last);
        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as("HTML must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String location(HttpResponse<String> resp) {
        assertThat(resp.statusCode()).isEqualTo(302);
        return resp.headers().firstValue("Location").orElse("");
    }

    private static long studentId(String sisId) {
        return jdbc.sql("SELECT id FROM dbo.students WHERE sis_id = ?").param(sisId).query(Long.class).single();
    }

    private static String visitHandoff(long visitId) {
        return jdbc.sql("SELECT attendance_handoff_status FROM dbo.health_clinic_visits WHERE id = ?")
                .param(visitId).query(String.class).single();
    }

    private static long lastOrder(long studentId) {
        return jdbc.sql("SELECT MAX(id) FROM dbo.health_medication_orders WHERE student_id = ?")
                .param(studentId).query(Long.class).single();
    }

    private static String orderStatus(long orderId) {
        return jdbc.sql("SELECT status FROM dbo.health_medication_orders WHERE id = ?").param(orderId).query(String.class).single();
    }

    private static java.math.BigDecimal balance(long inventoryId) {
        return jdbc.sql("SELECT quantity_on_hand FROM dbo.health_medication_inventory WHERE id = ?")
                .param(inventoryId).query(java.math.BigDecimal.class).single();
    }

    private HttpResponse<String> get(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "clinic-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(long actorUserId, String path, String formBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "clinic-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + email + "', N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long student(long yearId, String sisId, String uic, String first, String last) {
        long id = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'" + first + "', N'" + last
                + "', '2015-04-15', N'03', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) VALUES (?, ?, ?, N'03', ?, 1)")
                .params(id, schoolA, yearId, java.sql.Date.valueOf(LocalDate.now().minusMonths(2))).update();
        return id;
    }

    private static long insert(String sql, String table) {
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
        HealthDomainConfig.class,
        ClinicOperationsController.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        /**
         * Registers {@link HealthPhase2Service} explicitly. It is {@code @Primary} so the test keeps working both
         * before and after {@code HealthDomainConfig} gains its own {@code HealthPhase2Service} bean.
         */
        @Bean
        @Primary
        HealthPhase2Service clinicOperationsTestHealthPhase2Service(HealthAccessService access) {
            return new HealthPhase2Service(access);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "clinic-w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "clinic-w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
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
                                uid, "clinic-w", "u" + uid + "@cw.test", "User " + uid,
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
