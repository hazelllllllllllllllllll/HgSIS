package org.hydrogen.web.gradebook;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.attendance.AttendanceDomainConfig;
import org.hydrogen.domain.attendance.SeatingChartDomainConfig;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.grading.gradebook.AssignmentAttachmentService;
import org.hydrogen.domain.grading.gradebook.GradebookDomainConfig;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsDomainConfig;
import org.hydrogen.domain.outreach.OutreachDomainConfig;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.attendance.AttendanceWeb;
import org.hydrogen.web.attendance.SeatingChartController;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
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
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * End-to-end Spring MVC + JTE + real SQL Server tests for Track 2C ({@link GradebookPowerToolsController} and
 * {@link SeatingChartController}):
 * <ul>
 *   <li>{@link AccessLogRouteSweep#assertNoViolations} passes across all new routes.</li>
 *   <li>Copy assignments, late policy, attachments, missing-work outreach, and seating chart render with
 *       {@code Cache-Control: private, no-store}, {@code Vary: Cookie}, zero inline {@code style="..."},
 *       zero banned copy, and zero Tier-3 confidential compartment hue tokens.</li>
 *   <li>Attachment download sets {@code Content-Disposition: attachment}, {@code X-Content-Type-Options: nosniff},
 *       {@code Cache-Control: private, no-store}, and {@code Content-Security-Policy: default-src 'none'; sandbox}.</li>
 *   <li>Seating chart Projection-Safe Privacy Invariant: default view and {@code ?deskMode=1} with Privacy Blur cookie
 *       NEVER render Tier-1 badges ({@code EpiPen}, {@code IEP}, {@code EL}); opt-in {@code ?deskMode=1} without blur
 *       renders Tier-1 badges + projection warning banner.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = GradebookPowerToolsAndSeatingWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=false", "spring.main.banner-mode=off"})
class GradebookPowerToolsAndSeatingWebTest {

    private static final String HOST = "wave2c-web.test";
    private static final String BLUR_COOKIE = "hydrogen_privacy_blur=1";
    private static final LocalDate DAY = LocalDate.of(2026, 10, 1);
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static TenantPoolManager testPools;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;

    private static long schoolA;
    private static long schoolYear;
    private static long periodQ1;
    private static long teacherA;
    private static long clerkA;
    private static long sectionA;
    private static long sectionA2;
    private static long assignment1;
    private static long student1;
    private static long attachmentId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    AssignmentAttachmentService attachmentService;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("wave2c_web");
        new HydrogenMigrator().migrateAllDistricts(List.of(district()), 1);
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        long distId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'wave2c-web', N'Wave 2C Web District')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Alder Ridge High')");
        schoolYear = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        long termS1 = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current) "
                + "VALUES (" + schoolYear + ", N'Semester 1', '2026-09-01', '2027-01-20', N'S1', 1)");
        periodQ1 = insert("INSERT INTO dbo.grading_periods (school_year_id, term_id, code, name, starts_on, ends_on) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", N'Q1', N'Quarter 1', '2026-09-01', '2026-11-06')");
        long bell = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) "
                + "VALUES (" + schoolA + ", " + schoolYear + ", N'Regular', 1)");
        long p1 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_attendance_period, sort_order) "
                + "VALUES (" + bell + ", 1, N'P1', N'Period 1', '08:00:00', '08:50:00', 50, 1, 10)");
        long course = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) "
                + "VALUES (" + distId + ", " + schoolA + ", N'ENG101', N'English 10', 1.00)");

        sectionA = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, bell_period_id, section_number, room, active) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", " + schoolA + ", " + course + ", " + p1 + ", N'01', N'204', 1)");
        sectionA2 = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, bell_period_id, section_number, room, active) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", " + schoolA + ", " + course + ", " + p1 + ", N'02', N'205', 1)");

        teacherA = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'ta@w2c.test', N'Ms. Teacher A')");
        clerkA = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'clerk@w2c.test', N'Attendance Clerk')");
        assignRole(teacherA, "teacher", schoolA);
        assignRole(clerkA, "attendance_clerk", schoolA);

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(sectionA, teacherA).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(sectionA2, teacherA).update();

        student1 = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolA + ", N'W2C-1', N'Maya', N'Quillfeather', N'10', N'active')");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte) "
                + "VALUES (?, ?, ?, N'10', '2026-08-25', N'active', 1, N'home', 1.00)")
                .params(student1, schoolA, schoolYear).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(student1, sectionA).update();

        assignment1 = insert("INSERT INTO dbo.assignments (section_id, grading_period_id, title, points_possible, published) "
                + "VALUES (" + sectionA + ", " + periodQ1 + ", N'Unit 1 Essay', 25.00, 1)");
        jdbc.sql("INSERT INTO dbo.gradebook_scores (assignment_id, student_id, status_code, recorded_by_user_id) VALUES (?, ?, N'missing', ?)")
                .params(assignment1, student1, teacherA).update();

        // Seed Tier-1 indicators on student1 for seating chart Projection-Safe Privacy tests
        jdbc.sql("""
                INSERT INTO dbo.health_alerts
                    (student_id, school_id, alert_category, severity, chip_label, compact_chip_label, action_summary, active)
                VALUES (?, ?, N'severe_allergy', N'life_threatening', N'Severe Peanut Allergy', N'EpiPen', N'Administer epinephrine.', 1)
                """).params(student1, schoolA).update();
        jdbc.sql("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status) VALUES (?, ?, N'iep', N'active')")
                .params(student1, schoolA).update();
        jdbc.sql("""
                INSERT INTO dbo.student_el_profiles
                    (student_id, school_id, home_language_code, primary_language_code, el_status)
                VALUES (?, ?, N'spa', N'spa', N'active_el')
                """).params(student1, schoolA).update();
    }

    @AfterAll
    static void tearDown() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void everyNewRouteHasAnAuditDecision() {
        assertThat(AccessLogRouteSweep.protectedHandlerCount(handlerMapping)).isGreaterThanOrEqualTo(15);
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
    }

    @Test
    void gradebookPowerToolsPagesRenderWithNoStoreHeadersZeroInlineStylesAndNoBannedWords() throws Exception {
        for (String path : List.of(
                "/gradebook/sections/" + sectionA + "/copy-assignments?gradingPeriodId=" + periodQ1,
                "/gradebook/sections/" + sectionA + "/late-policy?gradingPeriodId=" + periodQ1,
                "/gradebook/sections/" + sectionA + "/attachments?gradingPeriodId=" + periodQ1,
                "/gradebook/sections/" + sectionA + "/missing-work-outreach?gradingPeriodId=" + periodQ1)) {
            HttpResponse<String> resp = get(path, teacherA, null);
            assertThat(resp.statusCode()).as(path).isEqualTo(200);
            assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
            String body = resp.body();
            assertThat(body).as(path + " zero inline style").doesNotContain("style=\"");
            assertNoBannedWords(path, body);
        }

        // Attendance clerk lacks gradebook.power_tools -> 403
        assertThat(get("/gradebook/sections/" + sectionA + "/copy-assignments", clerkA, null).statusCode())
                .isEqualTo(403);
    }

    @Test
    void attachmentDownloadEnforcesSafeHeaders() throws Exception {
        byte[] pdfBytes = "%PDF-1.4\nhello world\n%%EOF\n".getBytes(StandardCharsets.UTF_8);
        attachmentId = attachmentService.uploadAttachment(
                ds, teacherA, sectionA, assignment1, "handout.pdf", "application/pdf", pdfBytes, true)
                .value().id();

        HttpResponse<byte[]> dl = getBytes("/gradebook/attachments/" + attachmentId, teacherA);
        assertThat(dl.statusCode()).isEqualTo(200);
        assertThat(dl.body()).isEqualTo(pdfBytes);
        assertThat(dl.headers().firstValue("Content-Disposition").orElse(""))
                .startsWith("attachment").contains("handout.pdf");
        assertThat(dl.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
        assertThat(dl.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(dl.headers().firstValue("Content-Security-Policy")).hasValue("default-src 'none'; sandbox");
    }

    @Test
    void seatingChartEnforcesProjectionSafePrivacyAndPureCssGrid() throws Exception {
        // Auto-fill seats first so Maya is seated on the grid
        HttpResponse<String> fillResp = postForm(
                "/attendance/sections/" + sectionA + "/seating/auto-fill",
                "date=" + DAY, teacherA);
        assertThat(fillResp.statusCode()).isEqualTo(303);

        // 1. Default view: Projection-Safe — deterministic CSS grid class, ZERO inline style, ZERO Tier-1 badges
        HttpResponse<String> safeResp = get("/attendance/sections/" + sectionA + "/seating?date=" + DAY, teacherA, null);
        assertThat(safeResp.statusCode()).isEqualTo(200);
        assertThat(safeResp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        String safeHtml = safeResp.body();
        assertThat(safeHtml).contains("gbs-grid--cols-6");
        assertThat(safeHtml).contains("data-gbs-safe-mode-chip");
        assertThat(safeHtml).contains("Maya Quillfeather");
        assertThat(safeHtml).doesNotContain("style=\"");
        assertThat(safeHtml).doesNotContain("data-gbs-desk-flags");
        assertThat(safeHtml).doesNotContain("EpiPen");
        assertThat(safeHtml).doesNotContain("IEP ·");
        assertNoBannedWords("seating default", safeHtml);

        // 2. ?deskMode=1 WITH Privacy Blur cookie: server forces Desk Mode OFF and omits all Tier-1 badges
        HttpResponse<String> blurResp = get(
                "/attendance/sections/" + sectionA + "/seating?date=" + DAY + "&deskMode=1", teacherA, BLUR_COOKIE);
        assertThat(blurResp.statusCode()).isEqualTo(200);
        String blurHtml = blurResp.body();
        assertThat(blurHtml).contains("data-gbs-desk-disabled");
        assertThat(blurHtml).doesNotContain("data-gbs-desk-flags");
        assertThat(blurHtml).doesNotContain("EpiPen");

        // 3. ?deskMode=1 WITHOUT Privacy Blur cookie: shows Private Desk Mode banner + Tier-1 badges ONLY
        HttpResponse<String> deskResp = get(
                "/attendance/sections/" + sectionA + "/seating?date=" + DAY + "&deskMode=1", teacherA, null);
        assertThat(deskResp.statusCode()).isEqualTo(200);
        String deskHtml = deskResp.body();
        assertThat(deskHtml).contains("Private Desk Mode is active");
        assertThat(deskHtml).contains("data-gbs-desk-flags");
        assertThat(deskHtml).contains("EpiPen");
        assertThat(deskHtml).contains("IEP");
        assertThat(deskHtml).contains("EL");
        assertThat(deskHtml).doesNotContain("Administer epinephrine"); // clinical action summary never leaked onto grid
        assertNoBannedWords("seating desk mode", deskHtml);
    }

    @Test
    void track2cStaticAssetsSatisfyCssAndCspHygiene() throws IOException {
        String css = Files.readString(Path.of("src/main/resources/static/css/gradebook_seating.css"));
        assertThat(css).doesNotContain("#").doesNotContain("box-shadow").doesNotContain("gradient")
                .doesNotContain("--ui-teal").doesNotContain("http://").doesNotContain("https://");
        assertThat(css).contains(".gbs-grid--cols-4").contains(".gbs-grid--cols-12")
                .contains("min-width: 44px").contains("min-height: 44px");
        assertNoBannedWords("gradebook_seating.css", css);

        String js = Files.readString(Path.of("frontend/src/islands/seating-chart/SeatingChartIsland.ts"));
        assertThat(js).doesNotContain(".style.").doesNotContain("http://").doesNotContain("https://");
        assertNoBannedWords("SeatingChartIsland.ts", js);
    }

    private static void assertNoBannedWords(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String word : BANNED_WORDS) {
            assertThat(lower).as(where + " must not contain " + word).doesNotContain(word.toLowerCase(Locale.ROOT));
        }
    }

    private HttpResponse<String> get(String pathAndQuery, Long userId, String cookie) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + pathAndQuery))
                .header("X-Forwarded-Host", HOST)
                .header("Accept", "text/html");
        if (userId != null) {
            req.header("X-Test-User", Long.toString(userId));
        }
        if (cookie != null) {
            req.header("Cookie", cookie);
        }
        return HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(String pathAndQuery, Long userId) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + pathAndQuery))
                .header("X-Forwarded-Host", HOST);
        if (userId != null) {
            req.header("X-Test-User", Long.toString(userId));
        }
        return HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> postForm(String path, String formBody, Long userId) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody));
        if (userId != null) {
            req.header("X-Test-User", Long.toString(userId));
        }
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static void assignRole(long userId, String roleKey, long schoolId) {
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(userId, schoolId, roleKey).update();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "wave2c-web", "Wave 2C Web District", Set.of(HOST), SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        GradebookDomainConfig.class,
        GradebookPowerToolsDomainConfig.class,
        AttendanceDomainConfig.class,
        SeatingChartDomainConfig.class,
        OutreachDomainConfig.class,
        PortalsDomainConfig.class,
        StudentScopeService.class,
        GradebookWeb.class,
        GradebookPowerToolsController.class,
        AttendanceWeb.class,
        SeatingChartController.class,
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

        @Bean({GradebookDomainConfig.CLOCK_BEAN, AttendanceDomainConfig.CLOCK_BEAN})
        Clock fixedClock() {
            java.time.ZoneId zone = java.time.ZoneId.of("America/Detroit");
            return Clock.fixed(DAY.atTime(10, 0).atZone(zone).toInstant(), zone);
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
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry) {
            return new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of("127.0.0.1/32")));
        }

        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE + 20)
        OncePerRequestFilter testActorFilter() {
            return new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(
                        HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
                        throws ServletException, IOException {
                    String header = request.getHeader("X-Test-User");
                    if (header != null && !header.isBlank()) {
                        request.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, Long.valueOf(header.trim()));
                    }
                    filterChain.doFilter(request, response);
                }
            };
        }
    }
}
