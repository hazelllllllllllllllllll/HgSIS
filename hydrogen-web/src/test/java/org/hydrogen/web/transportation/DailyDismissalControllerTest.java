package org.hydrogen.web.transportation;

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
import java.sql.Date;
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
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.transportation.TransportationDomainConfig;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Live SQL Server HTTP test for {@link DailyDismissalController}: {@code /dismissal} focus-mode tablet board,
 * one-tap Release/Boarded/Undo transitions, {@code no_contact} 403 block, Front Desk override &amp; Single-Day
 * Bus Pass PDF, Homeroom sheet, Portal FERPA Age-18 gate, {@code bus_driver} depot view, no-title PII,
 * zero banned words, and FERPA access logging.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = DailyDismissalControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.transportation.confidential.kek=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        })
class DailyDismissalControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "Power" + "School", "MIS" + "TAR", "Sky" + "ward", "Infinite " + "Campus",
            "Syn" + "ergy", "Aer" + "ies", "Met" + "ro", "Share" + "Point", "Off" + "ice", "Win" + "dows");

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;
    private static long schoolA;
    private static long coordinator;
    private static long schoolAdmin;
    private static long teacher;
    private static long driver1;
    private static long driver2;
    private static long parentMinorUser;
    private static long parentAdultUser;
    private static long allowedGuardianId;
    private static long blockedGuardianId;
    private static long studentMinor;
    private static long studentAdult;
    private static long route14Id;
    private static long route08Id;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("dsm_web");
        tenant = new TenantDescriptor(
                "dsm-w", "Oakridge District", Set.of("dsm-w.test"),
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
        long district = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'dsm-w', N'Oakridge District')", "districts");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Oakridge Elementary', N'04210')", "schools");
        long year = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");

        // Configure late cutoff (23:55) so portal submission succeeds regardless of wall-clock run hour.
        jdbc.sql("""
                INSERT INTO dbo.transport_school_settings (
                    school_id, dismissal_cutoff_time, allow_portal_dismissal_changes,
                    auto_approve_non_bus_portal_changes, release_bell_time, carline_tags_enabled,
                    aftercare_label, desk_phone_override
                ) VALUES (?, '23:55:00', 1, 1, '15:15:00', 1, N'Kids Club', N'313-555-0199')
                """).param(schoolA).update();

        coordinator = userWithRole(jdbc, "coord@dw.test", "transportation_coordinator", null);
        schoolAdmin = userWithRole(jdbc, "sadmin@dw.test", "school_admin", schoolA);
        teacher = userWithRole(jdbc, "teacher@dw.test", "teacher", schoolA);
        driver1 = userWithRole(jdbc, "driver1@dw.test", "bus_driver", null);
        driver2 = userWithRole(jdbc, "driver2@dw.test", "bus_driver", null);
        parentMinorUser = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'pm@dw.test', N'Priya Patel', N'active')", "users");
        parentAdultUser = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'pa@dw.test', N'Sam Jordan', N'active')", "users");

        studentMinor = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'DW-1', N'9960200001', N'9960200001', N'Maya', N'Patel', '2018-04-15', N'02', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary) VALUES (?, ?, ?, N'02', '2026-08-25', N'active', 1)")
                .params(studentMinor, schoolA, year).update();

        studentAdult = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'DW-2', N'9960200002', N'9960200002', N'Alex', N'Jordan', '2005-01-10', N'12', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary) VALUES (?, ?, ?, N'12', '2026-08-25', N'active', 1)")
                .params(studentAdult, schoolA, year).update();

        // Car-rider profile + guardians (1 allowed, 1 no_contact/do_not_release).
        jdbc.sql("""
                INSERT INTO dbo.student_transport_profiles (student_id, school_year_id, eligibility_status, default_am_mode, default_pm_mode, carline_tag_code)
                VALUES (?, ?, N'eligible', N'carline', N'carline', N'TAG-42')
                """).params(studentMinor, year).update();

        allowedGuardianId = insert(jdbc, "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) "
                + "VALUES (" + parentMinorUser + ", N'Priya', N'Patel', N'pm@dw.test')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) "
                        + "VALUES (?, ?, N'Mother', 1, N'[\"has_portal_access\",\"pickup_allowed\"]')")
                .params(studentMinor, allowedGuardianId).update();

        blockedGuardianId = insert(jdbc, "INSERT INTO dbo.guardians (first_name, last_name, email) "
                + "VALUES (N'Victor', N'Restricted', N'blocked@dw.test')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) "
                        + "VALUES (?, ?, N'Non-Custodial', 0, N'[\"no_contact\",\"do_not_release\"]')")
                .params(studentMinor, blockedGuardianId).update();

        long adultG = insert(jdbc, "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) "
                + "VALUES (" + parentAdultUser + ", N'Sam', N'Jordan', N'pa@dw.test')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) "
                        + "VALUES (?, ?, N'Parent', 1, N'[\"has_portal_access\",\"pickup_allowed\"]')")
                .params(studentAdult, adultG).update();

        // PM routes for driver1 & driver2.
        route14Id = insert(jdbc, "INSERT INTO dbo.transport_routes (school_id, school_year_id, route_code, route_name, bus_number, leg_type, vehicle_category, capacity, driver_user_id, active) "
                + "VALUES (" + schoolA + ", " + year + ", N'R-14', N'Maple PM', N'14', N'pm', N'regular_vocational', 48, " + driver1 + ", 1)", "transport_routes");
        route08Id = insert(jdbc, "INSERT INTO dbo.transport_routes (school_id, school_year_id, route_code, route_name, bus_number, leg_type, vehicle_category, capacity, driver_user_id, active) "
                + "VALUES (" + schoolA + ", " + year + ", N'R-08', N'Pine PM', N'08', N'pm', N'regular_vocational', 48, " + driver2 + ", 1)", "transport_routes");

        // Homeroom section for teacher containing studentMinor.
        long bellSchedId = insert(jdbc, "INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, schedule_kind, is_default, active) "
                + "VALUES (" + schoolA + ", " + year + ", N'Regular', N'regular', 1, 1)", "bell_schedules");
        long bellId = insert(jdbc, "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, sort_order) "
                + "VALUES (" + bellSchedId + ", 1, N'HR', N'Homeroom', '08:00:00', '08:25:00', 25, 1, 1)", "bell_periods");
        long courseId = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title, active) "
                + "VALUES (" + district + ", " + schoolA + ", N'HR-2', N'Homeroom 2A', 1)", "courses");
        long termId = insert(jdbc, "INSERT INTO dbo.terms (school_year_id, school_id, name, starts_on, ends_on) "
                + "VALUES (" + year + ", " + schoolA + ", N'Fall', '2026-08-25', '2027-01-22')", "terms");
        long secId = insert(jdbc, "INSERT INTO dbo.sections (school_id, school_year_id, term_id, course_id, section_number, bell_period_id, active) "
                + "VALUES (" + schoolA + ", " + year + ", " + termId + ", " + courseId + ", N'01', " + bellId + ", 1)", "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(secId, teacher).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentMinor, secId).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void exercisesDismissalBoardTransitionsOverridePdfHomeroomPortalAndDriverViews() throws Exception {
        // 1. Live Dismissal Board renders in focus mode (.frame--focus), no-store, no banned words, no title PII.
        HttpResponse<String> boardResp = get(schoolAdmin, "/dismissal?schoolId=" + schoolA + "&view=carline");
        assertThat(boardResp.statusCode()).isEqualTo(200);
        assertThat(boardResp.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(boardResp.body()).contains("frame--focus").contains("TAG-42").contains("Patel, Maya");
        assertNoTitlePiiAndNoBannedWords(boardResp.body(), "Maya", "Patel");

        // bus_driver is forbidden from /dismissal and /dismissal/homeroom.
        assertThat(get(driver1, "/dismissal?schoolId=" + schoolA).statusCode()).isEqualTo(403);
        assertThat(get(driver1, "/dismissal/homeroom").statusCode()).isEqualTo(403);

        // 2. Release with no_contact guardian returns 403; release with allowed guardian + undo succeed!
        assertThat(post(schoolAdmin, "/dismissal/release",
                "schoolId=" + schoolA + "&studentId=" + studentMinor + "&pickupGuardianId=" + blockedGuardianId)
                .statusCode()).isEqualTo(403);
        assertThat(post(schoolAdmin, "/dismissal/release",
                "schoolId=" + schoolA + "&studentId=" + studentMinor + "&pickupGuardianId=" + allowedGuardianId)
                .statusCode()).isEqualTo(302);
        assertThat(post(schoolAdmin, "/dismissal/undo",
                "schoolId=" + schoolA + "&studentId=" + studentMinor)
                .statusCode()).isEqualTo(302);

        // 3. Front Desk Override form + Single-Day Bus Pass issuance + Bus Pass PDF (%PDF-) + Boarded transition!
        HttpResponse<String> ovForm = get(schoolAdmin, "/dismissal/override?schoolId=" + schoolA);
        assertThat(ovForm.statusCode()).isEqualTo(200);
        assertThat(ovForm.body()).contains("frame--focus").contains("R-14");
        assertNoTitlePiiAndNoBannedWords(ovForm.body(), "Maya", "Patel");

        HttpResponse<String> ovPost = post(schoolAdmin, "/dismissal/override",
                "schoolId=" + schoolA + "&studentId=" + studentMinor + "&targetMode=bus&routeId=" + route14Id
                        + "&reasonNote=" + enc("Riding bus 14 today"));
        assertThat(ovPost.statusCode()).isEqualTo(302);

        JdbcClient jdbc = JdbcClient.create(ds);
        long passExId = jdbc.sql("SELECT MAX(id) FROM dbo.transport_daily_dismissal_exceptions WHERE student_id = ?")
                .param(studentMinor).query(Long.class).single();

        HttpResponse<byte[]> pdfResp = getBytes(schoolAdmin, "/dismissal/passes/" + passExId + "/pdf");
        assertThat(pdfResp.statusCode()).isEqualTo(200);
        assertThat(pdfResp.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(new String(pdfResp.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        assertThat(post(schoolAdmin, "/dismissal/board",
                "schoolId=" + schoolA + "&studentId=" + studentMinor + "&routeId=" + route14Id)
                .statusCode()).isEqualTo(302);

        // 4. Homeroom teacher view renders cleanly.
        HttpResponse<String> hrResp = get(teacher, "/dismissal/homeroom");
        assertThat(hrResp.statusCode()).isEqualTo(200);
        assertThat(hrResp.body()).contains("Patel, Maya").contains("R-14");
        assertNoTitlePiiAndNoBannedWords(hrResp.body(), "Maya", "Patel");

        // 5. Driver depot view shows added bus-pass rider on R-14 and returns 403 on unassigned R-08!
        HttpResponse<String> drvResp = get(driver1, "/transportation/driver?routeId=" + route14Id);
        assertThat(drvResp.statusCode()).isEqualTo(200);
        assertThat(drvResp.body()).contains("Patel, Maya").contains("Added via bus pass");
        assertNoTitlePiiAndNoBannedWords(drvResp.body(), "Maya", "Patel");
        assertThat(get(driver1, "/transportation/driver?routeId=" + route08Id).statusCode()).isEqualTo(403);

        // 6. Parent Portal: minor guardian allowed (GET 200 & POST 302); unwaived 18+ guardian gets 403!
        HttpResponse<String> portalGet = get(parentMinorUser, "/portal/students/" + studentMinor + "/dismissal");
        assertThat(portalGet.statusCode()).isEqualTo(200);
        assertNoTitlePiiAndNoBannedWords(portalGet.body(), "Maya", "Patel");

        assertThat(post(parentMinorUser, "/portal/students/" + studentMinor + "/dismissal",
                "targetMode=aftercare&reasonNote=" + enc("Kids Club today"))
                .statusCode()).isEqualTo(302);

        assertThat(get(parentAdultUser, "/portal/students/" + studentAdult + "/dismissal").statusCode())
                .isEqualTo(403);

        // 7. FERPA access log captures Phase 2 dismissal actions.
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            int logged = jdbc.sql("""
                            SELECT COUNT(*) FROM dbo.access_log_entries
                            WHERE action LIKE N'%dismissal%' OR action LIKE N'%bus_pass%' OR action LIKE N'%driver%'
                            """).query(Integer.class).single();
            assertThat(logged).isGreaterThanOrEqualTo(5);
        });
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

    private HttpResponse<String> get(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "dsm-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "dsm-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> post(long actorUserId, String path, String formBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "dsm-w.test")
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
        TransportationDomainConfig.class,
        TransportationController.class,
        DailyDismissalController.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "dsm-w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "dsm-w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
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
                                uid, "dsm-w", "u" + uid + "@dw.test", "User " + uid,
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
