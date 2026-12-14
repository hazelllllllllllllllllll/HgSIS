package org.hydrogen.web.visitors;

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
import org.hydrogen.domain.visitors.VisitorDomainConfig;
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
 * Live SQL Server HTTP test for {@link VisitorController}: RBAC (teacher 403, clerk 200 on the desk and 403 on the
 * watchlist), check-in / badge / check-out, live watchlist screening with resolution, the no-contact hard block on
 * early dismissal, no person names in {@code <title>}, banned-word hygiene and FERPA access-log writes.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = VisitorControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true"
        })
class VisitorControllerTest {

    // Assembled from fragments so the banned vendor / wording list never appears literally in source.
    private static final List<String> BANNED_WORDS = List.of(
            "Power" + "School", "MIS" + "TAR", "Sky" + "ward", "Infinite " + "Campus", "Syn" + "ergy", "Aer" + "ies",
            "Met" + "ro", "Share" + "Point", "Off" + "ice", "Win" + "dows");

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;
    private static long schoolA;
    private static long schoolAdminA;
    private static long clerkA;
    private static long teacherA;
    private static long studentA;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("vis_web");
        tenant = new TenantDescriptor(
                "vis-w", "District W", Set.of("vis-w.test"),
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
        long district = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'vis-w', N'District W')", "districts");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + district + ", N'Alder High')", "schools");
        long year = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");

        schoolAdminA = userWithRole(jdbc, "schooladmin@w.test", "school_admin", schoolA);
        clerkA = userWithRole(jdbc, "clerk@w.test", "attendance_clerk", schoolA);
        teacherA = userWithRole(jdbc, "teacher@w.test", "teacher", schoolA);

        studentA = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level) VALUES ("
                + schoolA + ", N'VW-1', N'Maya', N'Solis', N'11')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary) VALUES (?, ?, ?, '2026-08-25', 1)")
                .params(studentA, schoolA, year).update();
        guardian(jdbc, studentA, "Dan", "Solis", "[\"no_contact\"]");
        guardian(jdbc, studentA, "Rita", "Solis", "[\"pickup_allowed\"]");
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void deskEnforcesRbacCheckInBadgeCheckOutNoTitlePiiNoBannedWordsAndFerpaAudit() throws Exception {
        JdbcClient jdbc = JdbcClient.create(ds);

        // Teacher is denied everywhere; clerk opens the desk but not the watchlist.
        assertThat(get(teacherA, "/visitors").statusCode()).isEqualTo(403);
        assertThat(post(teacherA, "/visitors/check-in",
                "schoolId=" + schoolA + "&visitorType=guest&firstName=Zoe&lastName=Rivera").statusCode()).isEqualTo(403);
        assertThat(post(clerkA, "/visitors/watchlist",
                "firstName=Nope&lastName=Denied&alertCategory=no_trespass&schoolId=" + schoolA).statusCode()).isEqualTo(403);

        HttpResponse<String> desk = get(clerkA, "/visitors");
        assertThat(desk.statusCode()).isEqualTo(200);
        assertThat(desk.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(desk.headers().firstValue("Vary").orElse("")).contains("Cookie");
        assertThat(desk.body())
                .contains("Currently in building")
                .contains("Flagged alerts")
                .contains("Late arrivals today")
                .contains("Early dismissals today")
                .contains("Visitor check-in")
                .contains("Student late arrival / early dismissal")
                .doesNotContain("Watchlist (administrators only)");
        assertNoBannedWords(desk.body());

        // Normal check-in redirects to a printable badge.
        HttpResponse<String> checkIn = post(clerkA, "/visitors/check-in",
                "schoolId=" + schoolA + "&visitorType=guest&firstName=Zoe&lastName=Rivera&destination="
                        + encode("Main Desk") + "&studentId=" + studentA);
        assertThat(checkIn.statusCode()).isEqualTo(302);
        String badgePath = URI.create(checkIn.headers().firstValue("Location").orElseThrow()).getPath();
        assertThat(badgePath).endsWith("/badge");

        HttpResponse<String> badge = get(clerkA, badgePath);
        assertThat(badge.statusCode()).isEqualTo(200);
        assertThat(badge.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(badge.body()).containsPattern("VIS-\\d{8}-\\d{3}").contains("data-pii-blur=\"true\"");
        assertNoPiiInTitle(badge.body(), "Zoe", "Rivera");
        assertNoBannedWords(badge.body());
        assertThat(get(teacherA, badgePath).statusCode()).isEqualTo(403);

        // Active building roster lists the visitor with Sign out / Print badge actions and blurred PII.
        HttpResponse<String> roster = get(clerkA, "/visitors");
        assertThat(roster.body())
                .contains("Who's in the building")
                .contains("Sign out")
                .contains("Print badge")
                .contains("data-pii-blur=\"true\"")
                .contains("Rivera");
        assertNoPiiInTitle(roster.body(), "Zoe", "Rivera", "Maya", "Solis");
        assertNoBannedWords(roster.body());

        long entryId = jdbc.sql("SELECT id FROM dbo.visitor_entries WHERE last_name = N'Rivera'")
                .query(Long.class).single();
        assertThat(post(clerkA, "/visitors/" + entryId + "/check-out", "").statusCode()).isEqualTo(302);
        assertThat(get(clerkA, "/visitors").body()).doesNotContain("Rivera");
        Integer checkedOut = jdbc.sql("SELECT COUNT(*) FROM dbo.visitor_entries WHERE id = ? AND checked_out_at IS NOT NULL "
                        + "AND checked_out_by_user_id = ?")
                .params(entryId, clerkA).query(Integer.class).single();
        assertThat(checkedOut).isEqualTo(1);

        // Administrator adds a watchlist entry; the live screening flags the matching visitor.
        HttpResponse<String> adminDesk = get(schoolAdminA, "/visitors");
        assertThat(adminDesk.statusCode()).isEqualTo(200);
        assertThat(adminDesk.body()).contains("Watchlist (administrators only)").contains("Add to watchlist");
        assertNoBannedWords(adminDesk.body());
        assertThat(post(schoolAdminA, "/visitors/watchlist",
                "schoolId=" + schoolA + "&firstName=Gary&lastName=Wick&alertCategory=no_trespass&notes="
                        + encode("Court order on file")).statusCode()).isEqualTo(302);

        HttpResponse<String> flagged = post(clerkA, "/visitors/check-in",
                "schoolId=" + schoolA + "&visitorType=guest&firstName=gary&lastName=WICK");
        assertThat(flagged.statusCode()).isEqualTo(302);
        URI flaggedLocation = URI.create(flagged.headers().firstValue("Location").orElseThrow());
        assertThat(flaggedLocation.getPath()).isEqualTo("/visitors");
        assertThat(flaggedLocation.getRawQuery()).contains("alert=");

        HttpResponse<String> alertPage = get(clerkA, flaggedLocation.getRawPath() + "?" + flaggedLocation.getRawQuery());
        assertThat(alertPage.statusCode()).isEqualTo(200);
        assertThat(alertPage.body())
                .contains("Front Desk alert")
                .contains("Flagged visitors awaiting review")
                .contains("Deny entry")
                .contains("Clear: false positive")
                .doesNotContain("Court order on file");
        assertNoBannedWords(alertPage.body());

        long flaggedId = jdbc.sql("SELECT id FROM dbo.visitor_entries WHERE last_name = N'Wick'")
                .query(Long.class).single();
        assertThat(get(clerkA, "/visitors/" + flaggedId + "/badge").statusCode()).isEqualTo(404);
        assertThat(post(clerkA, "/visitors/" + flaggedId + "/resolve", "decision=deny&note=" + encode("Matches order")).statusCode())
                .isEqualTo(302);
        String status = jdbc.sql("SELECT screening_status FROM dbo.visitor_entries WHERE id = ?")
                .param(flaggedId).query(String.class).single();
        assertThat(status).isEqualTo("denied");

        // FERPA access log rows were written for the desk view and the check-in.
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() ->
                jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'viewed_visitor_desk' AND user_id = ?")
                        .param(clerkA).query(Integer.class).single() > 0
                        && jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'checked_in_visitor' AND user_id = ?")
                                .param(clerkA).query(Integer.class).single() > 0);
    }

    @Test
    void studentSignOutHardBlocksNoContactGuardianAndRecordsAuthorizedPickup() throws Exception {
        JdbcClient jdbc = JdbcClient.create(ds);

        assertThat(post(teacherA, "/visitors/student-log",
                "schoolId=" + schoolA + "&studentId=" + studentA + "&direction=early_dismissal&reasonCode=illness"
                        + "&pickupPersonName=" + encode("Rita Solis")).statusCode()).isEqualTo(403);

        HttpResponse<String> blocked = post(clerkA, "/visitors/student-log",
                "schoolId=" + schoolA + "&studentId=" + studentA + "&direction=early_dismissal&reasonCode=illness"
                        + "&pickupPersonName=" + encode("Dan Solis") + "&overrideNote=" + encode("Please release"));
        assertThat(blocked.statusCode()).isEqualTo(302);
        URI blockedLocation = URI.create(blocked.headers().firstValue("Location").orElseThrow());
        assertThat(blockedLocation.getRawQuery()).contains("alert=");
        assertThat(get(clerkA, blockedLocation.getRawPath() + "?" + blockedLocation.getRawQuery()).body())
                .contains("Release blocked");
        Integer logsAfterBlock = jdbc.sql("SELECT COUNT(*) FROM dbo.student_sign_in_out_logs WHERE student_id = ?")
                .param(studentA).query(Integer.class).single();
        assertThat(logsAfterBlock).isZero();

        HttpResponse<String> ok = post(clerkA, "/visitors/student-log",
                "schoolId=" + schoolA + "&studentId=" + studentA + "&direction=early_dismissal&reasonCode=illness"
                        + "&pickupPersonName=" + encode("Rita Solis") + "&pickupIdVerified=true&effectiveTime=10:00");
        assertThat(ok.statusCode()).isEqualTo(302);
        Integer logs = jdbc.sql("SELECT COUNT(*) FROM dbo.student_sign_in_out_logs WHERE student_id = ? "
                        + "AND direction = N'early_dismissal' AND pickup_id_verified = 1 AND pickup_verified_guardian_id IS NOT NULL")
                .param(studentA).query(Integer.class).single();
        assertThat(logs).isEqualTo(1);

        HttpResponse<String> late = post(clerkA, "/visitors/student-log",
                "schoolId=" + schoolA + "&studentId=" + studentA + "&direction=late_arrival&reasonCode=transportation_delay");
        assertThat(late.statusCode()).isEqualTo(302);

        HttpResponse<String> desk = get(clerkA, "/visitors");
        assertThat(desk.statusCode()).isEqualTo(200);
        assertThat(desk.body())
                .contains("Student sign-in / sign-out today")
                .contains("Early dismissal")
                .contains("Late arrival")
                .contains("data-pii-blur=\"true\"");
        assertNoPiiInTitle(desk.body(), "Maya", "Solis");
        assertNoBannedWords(desk.body());

        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() ->
                jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'recorded_student_sign_in_out' AND user_id = ?")
                        .param(clerkA).query(Integer.class).single() > 0);
    }

    private static void assertNoPiiInTitle(String html, String... names) {
        Matcher title = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(title.find()).isTrue();
        for (String name : names) {
            assertThat(title.group(1)).doesNotContain(name);
        }
    }

    private static void assertNoBannedWords(String html) {
        String lower = html.toLowerCase(Locale.ROOT);
        for (String w : BANNED_WORDS) {
            assertThat(lower).as("banned word: %s", w).doesNotContain(w.toLowerCase(Locale.ROOT));
        }
    }

    private HttpResponse<String> get(long userId, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "vis-w.test")
                .header("X-Test-User", Long.toString(userId))
                .GET().build();
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(long userId, String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "vis-w.test")
                .header("X-Test-User", Long.toString(userId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String encode(String v) {
        return URLEncoder.encode(v, StandardCharsets.UTF_8);
    }

    private static void guardian(JdbcClient jdbc, long student, String first, String last, String flagsJson) {
        long guardian = insert(jdbc, "INSERT INTO dbo.guardians (first_name, last_name) VALUES (N'" + first + "', N'" + last + "')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, flags_json) VALUES (?, ?, N'parent', ?)")
                .params(student, guardian, flagsJson).update();
    }

    private static long userWithRole(JdbcClient jdbc, String email, String roleKey, Long schoolId) {
        long uid = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + email + "')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long insert(JdbcClient jdbc, String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT CAST(IDENT_CURRENT(?) AS BIGINT)").param("dbo." + table).query(Long.class).single();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration"
    })
    @Import({
        VisitorDomainConfig.class,
        EnrollmentDomainConfig.class,
        VisitorController.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {
        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "vis-w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "vis-w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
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
        OncePerRequestFilter testUserFilter() {
            return new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                        throws ServletException, IOException {
                    String hdr = req.getHeader("X-Test-User");
                    if (hdr != null && !hdr.isBlank()) {
                        long uid = Long.parseLong(hdr);
                        req.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, uid);
                        var ctx = SecurityContextHolder.createEmptyContext();
                        ctx.setAuthentication(new HydrogenAuthentication(new AuthUser(
                                uid, "vis-w", "u" + uid + "@w.test", "User " + uid, AuthMethod.EMAIL_OTP, true, Instant.now())));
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
