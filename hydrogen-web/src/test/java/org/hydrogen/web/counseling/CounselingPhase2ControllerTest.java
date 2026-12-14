package org.hydrogen.web.counseling;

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
import org.hydrogen.domain.counseling.CounselingDomainConfig;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Live SQL Server HTTP test for {@link CounselingPhase2Controller} and Phase 2 role-smart landing:
 * EWS console + refresh + thresholds + student ABC evidence drilldown, MTSS / IRIP workbench + detail
 * with pure server-rendered flat SVG trend chart + probe/fidelity/Child Find posts, zero-egress IRIP PDF,
 * Arabic RTL family print view, {@code interventionist} role-smart landing + Tier-3 stealth block,
 * {@link AccessLogRouteSweep}, zero inline styles, zero teal leakage, zero title PII, and zero banned words.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = CounselingPhase2ControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.counseling.confidential-notes.kek=CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC="
        })
class CounselingPhase2ControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;

    private static long schoolA;
    private static long schoolAdmin;
    private static long counselorA;
    private static long interventionistA;
    private static long stuReader;

    @Value("${local.server.port}")
    int port;

    @Autowired
    RequestMappingHandlerMapping requestMappingHandlerMapping;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("counseling_p2_web");
        tenant = new TenantDescriptor(
                "cns-p2w", "Counseling District P2W", Set.of("cns-p2w.test"),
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
        long district = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'cns-p2w', N'Counseling District P2W')", "districts");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Alder Ridge Elementary', N'05401')", "schools");
        long year = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");

        schoolAdmin = userWithRole(jdbc, "sadmin@cnsp2w.test", "school_admin", schoolA);
        counselorA = userWithRole(jdbc, "counselor@cnsp2w.test", "counselor", schoolA);
        interventionistA = userWithRole(jdbc, "interv@cnsp2w.test", "interventionist", schoolA);

        stuReader = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'P2W-1', N'Maya', N'Chen', '2018-05-12', N'02', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) VALUES (?, ?, ?, N'02', '2026-08-25', 1)")
                .params(stuReader, schoolA, year).update();

        // Caseload rule A-G for counselorA.
        jdbc.sql("""
                        INSERT INTO dbo.counselor_caseload_rules (school_id, school_year_id, counselor_user_id, rule_name, priority, last_name_start, last_name_end, active)
                        VALUES (?, ?, ?, N'Last name A-G', 1, N'A', N'G', 1)
                        """)
                .params(schoolA, year, counselorA).update();

        // Seed 10 attendance days (3 unexcused absences = 30.0%) so EWS flags high_risk.
        LocalDate base = LocalDate.of(2026, 9, 1);
        for (int i = 0; i < 10; i++) {
            String st = i >= 7 ? "absent_unexcused" : "present";
            jdbc.sql("INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status, minutes_present, minutes_scheduled, attendance_ratio) VALUES (?, ?, ?, ?, ?, 360, ?)")
                    .params(stuReader, schoolA, base.plusDays(i), st, i >= 7 ? 0 : 360, i >= 7 ? 0.0 : 1.0)
                    .update();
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
    void routeSweepPassesWithZeroAuditViolations() {
        AccessLogRouteSweep.assertNoViolations(requestMappingHandlerMapping);
    }

    @Test
    void exercisesEwsMtssSvgTrendChartIripPdfRtlPrintAndInterventionistLanding() throws Exception {
        // 1. Interventionist role-smart landing: GET /counseling -> 302 redirect to /counseling/mtss.
        HttpResponse<String> landing = get(interventionistA, "/counseling");
        assertThat(landing.statusCode()).isEqualTo(302);
        assertThat(landing.headers().firstValue("Location").orElse("")).endsWith("/counseling/mtss");

        // 2. Interventionist is blocked on Tier-3 confidential notes (404 stealth boundary, never 200).
        HttpResponse<String> tier3Check = get(interventionistA, "/students/" + stuReader + "/counseling/notes");
        assertThat(tier3Check.statusCode()).isIn(403, 404);

        // 3. School admin saves EWS thresholds & triggers refresh; counselor inspects EWS console & student drilldown.
        HttpResponse<String> thResp = post(schoolAdmin, "/counseling/ews/thresholds",
                "schoolId=" + schoolA + "&chronicAbsenceHighBps=1000&chronicAbsenceModBps=500"
                        + "&unexcusedStreakDays=3&tardyCount20d=5&behaviorMajorHigh=2"
                        + "&behaviorRemovalDaysHigh=1.00&failingCoursesHigh=2&failingCoursesMod=1&gpaDropThreshold=0.500");
        assertThat(thResp.statusCode()).isEqualTo(302);

        HttpResponse<String> refreshResp = post(schoolAdmin, "/counseling/ews/refresh", "schoolId=" + schoolA);
        assertThat(refreshResp.statusCode()).isEqualTo(302);

        HttpResponse<String> ewsPage = get(counselorA, "/counseling/ews?schoolId=" + schoolA);
        assertThat(ewsPage.statusCode()).isEqualTo(200);
        assertThat(ewsPage.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(ewsPage.body()).contains("Chen, Maya").contains("High risk");
        assertPhase2HtmlHygiene(ewsPage.body(), "Maya", "Chen");

        HttpResponse<String> stuEws = get(counselorA, "/students/" + stuReader + "/counseling/ews");
        assertThat(stuEws.statusCode()).isEqualTo(200);
        assertThat(stuEws.body()).contains("A · Attendance evidence");
        assertPhase2HtmlHygiene(stuEws.body(), "Maya", "Chen");

        // 4. Interventionist creates Michigan Read by Grade Three IRIP plan, logs probes, fidelity, and Child Find referral.
        HttpResponse<String> mtssWorkbench = get(interventionistA, "/counseling/mtss");
        assertThat(mtssWorkbench.statusCode()).isEqualTo(200);
        assertPhase2HtmlHygiene(mtssWorkbench.body(), "Maya", "Chen");

        HttpResponse<String> createResp = post(interventionistA, "/counseling/mtss/plans",
                "studentId=" + stuReader + "&tier=tier_2&domain=reading_irip"
                        + "&goalStatement=" + enc("Increase fluency to 80 WCPM")
                        + "&strategySummary=" + enc("Daily small-group phonics")
                        + "&classroomSupportsSummary=" + enc("Decodable text sets")
                        + "&metricName=" + enc("Oral Reading Fluency")
                        + "&metricUnit=WCPM&baselineScore=42.00&targetScore=80.00"
                        + "&monitoringCadenceDays=14&startsOn=2026-09-14&targetEndOn=2027-01-22"
                        + "&iripIdentifiedOn=2026-09-14&iripFocusArea=fluency&iripReadAtHomeProvided=true");
        assertThat(createResp.statusCode()).isEqualTo(302);
        String location = createResp.headers().firstValue("Location").orElseThrow();
        assertThat(location).contains("/counseling/mtss/");
        long planId = Long.parseLong(location.replaceAll(".*/counseling/mtss/(\\d+).*", "$1"));

        // Record two probes and one fidelity session.
        assertThat(post(interventionistA, "/counseling/mtss/" + planId + "/probes",
                "recordedOn=2026-09-28&scoreValue=50.50&observationNote=" + enc("Good blending")).statusCode())
                .isEqualTo(302);
        assertThat(post(interventionistA, "/counseling/mtss/" + planId + "/probes",
                "recordedOn=2026-10-12&scoreValue=62.75&observationNote=" + enc("Stronger phrasing")).statusCode())
                .isEqualTo(302);
        assertThat(post(interventionistA, "/counseling/mtss/" + planId + "/fidelity",
                "sessionDate=2026-10-10&plannedMinutes=30&deliveredMinutes=30&studentAttendance=present&fidelityMet=true&notes=" + enc("Completed"))
                .statusCode()).isEqualTo(302);

        // Verify MTSS detail renders flat SVG trend chart, aimline, square probe rects, and accessible data table.
        HttpResponse<String> detailPage = get(interventionistA, "/counseling/mtss/" + planId);
        assertThat(detailPage.statusCode()).isEqualTo(200);
        assertThat(detailPage.body())
                .contains("<svg class=\"cns-svg\" viewBox=\"0 0 640 240\"")
                .contains("class=\"cns-svg__aimline\"")
                .contains("class=\"cns-svg__actual\"")
                .contains("<rect class=\"cns-svg__pt")
                .contains("50.50")
                .contains("62.75")
                .contains("100.00%");
        assertPhase2HtmlHygiene(detailPage.body(), "Maya", "Chen");

        // Submit Child Find referral with frozen evidence snapshot.
        assertThat(post(interventionistA, "/counseling/mtss/" + planId + "/child-find-referral",
                "referralType=iep_evaluation&concernSummary=" + enc("Requesting literacy evaluation"))
                .statusCode()).isEqualTo(302);

        // Verify IRIP PDF returns valid %PDF-.
        HttpResponse<byte[]> pdfResp = getBytes(interventionistA, "/counseling/mtss/" + planId + "/irip.pdf");
        assertThat(pdfResp.statusCode()).isEqualTo(200);
        assertThat(pdfResp.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(new String(pdfResp.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // Verify Arabic RTL print view has dir="rtl", lang="ar", zero title PII, zero inline style.
        HttpResponse<String> rtlPrint = get(interventionistA, "/counseling/mtss/" + planId + "/irip-print?lang=ar");
        assertThat(rtlPrint.statusCode()).isEqualTo(200);
        assertThat(rtlPrint.body()).contains("lang=\"ar\"").contains("dir=\"rtl\"");
        assertPhase2HtmlHygiene(rtlPrint.body(), "Maya", "Chen");

        // Verify student MTSS sub-tab.
        HttpResponse<String> stuMtss = get(counselorA, "/students/" + stuReader + "/counseling/mtss");
        assertThat(stuMtss.statusCode()).isEqualTo(200);
        assertThat(stuMtss.body()).contains("Increase fluency to 80 WCPM");
        assertPhase2HtmlHygiene(stuMtss.body(), "Maya", "Chen");

        // Verify FERPA access log captured Phase 2 counseling actions.
        JdbcClient jdbc = JdbcClient.create(ds);
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            int logged = jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action IN (N'viewed_student_ews', N'edited_mtss_plan', N'logged_mtss_progress', N'downloaded_mtss_packet_pdf', N'submitted_sped_referral')")
                    .query(Integer.class).single();
            assertThat(logged).isGreaterThanOrEqualTo(4);
        });
    }

    private static void assertPhase2HtmlHygiene(String html, String first, String last) {
        Matcher m = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(m.find()).isTrue();
        String title = m.group(1);
        assertThat(title).doesNotContain(first).doesNotContain(last);

        // Zero inline style="..." attributes (strict CSP).
        assertThat(html).doesNotContain("style=\"");
        // Zero Teal on Phase 2 EWS/MTSS screens (Teal Lock: Tier-3 confidential notes only).
        assertThat(html).doesNotContain("cns-banner--teal").doesNotContain("cns-fig--teal");
        // Zero forbidden button classes.
        assertThat(html).doesNotContain("app-button--raised").doesNotContain("app-button--outlined");

        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as("HTML must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private HttpResponse<String> get(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "cns-p2w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "cns-p2w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> post(long actorUserId, String path, String formBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "cns-p2w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static long userWithRole(JdbcClient jdbc, String email, String roleKey, Long schoolId) {
        long uid = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + email + "', N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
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
        CounselingDomainConfig.class,
        CounselingController.class,
        CounselingPhase2Controller.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "cns-p2w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "cns-p2w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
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
                                uid, "cns-p2w", "u" + uid + "@cnsp2w.test", "User " + uid,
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
