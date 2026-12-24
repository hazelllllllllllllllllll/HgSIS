package org.hydrogen.web.preenrollment;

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
import org.hydrogen.domain.preenrollment.PreEnrollmentDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.security.HydrogenAuthentication;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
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
 * End-to-end MVC + JTE + SQL Server tests for {@link PreEnrollmentController}:
 * RBAC enforcement, packet creation, checklist verification, atomic approval &amp; student promotion,
 * zero student name in {@code <title>}, zero banned words, and FERPA access logging.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = PreEnrollmentControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true"
        })
class PreEnrollmentControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static long schoolA;
    private static long registrarA;
    private static long teacherA;
    private static long clerkA;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("preenr_web");
        tenant = new TenantDescriptor(
                "preenr-w", "PreEnr Web", Set.of("preenr-w.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(tenant.jdbcUrl());
        ds.setUsername(tenant.username());
        ds.setPassword(tenant.password());
        ds.setMaximumPoolSize(6);
        JdbcClient jdbc = JdbcClient.create(ds);

        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'preenr-w', N'PreEnr Web')", "districts");
        insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-2027', '2026-08-25', '2027-06-15', 1)", "school_years");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Alder High')", "schools");

        registrarA = userWithRole(jdbc, "reg@w.test", "registrar", schoolA);
        teacherA = userWithRole(jdbc, "teacher@w.test", "teacher", schoolA);
        clerkA = userWithRole(jdbc, "clerk@w.test", "attendance_clerk", schoolA);
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void fullWorkflowEnforcesRbacNoTitlePiiNoBannedWordsAndAtomicEnrollment() throws Exception {
        // Teacher and attendance clerk receive 403.
        assertThat(get(teacherA, "/pre-enrollment").statusCode()).isEqualTo(403);
        assertThat(get(clerkA, "/pre-enrollment").statusCode()).isEqualTo(403);
        assertThat(get(teacherA, "/pre-enrollment/new").statusCode()).isEqualTo(403);

        // Registrar opens queue and new form.
        HttpResponse<String> queue = get(registrarA, "/pre-enrollment");
        assertThat(queue.statusCode()).isEqualTo(200);
        assertThat(queue.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertNoBannedWords(queue.body());

        // Registrar creates intake packet.
        HttpResponse<String> created = post(registrarA, "/pre-enrollment",
                "schoolId=" + schoolA
                        + "&studentFirstName=Elena&studentLastName=Morales"
                        + "&birthDate=2012-04-15&gradeLevel=09"
                        + "&requestedEntryDate=2026-09-25&entryCode=E1"
                        + "&streetLine1=" + encode("412 Maple Street")
                        + "&city=Plymouth&stateCode=MI&postalCode=48170"
                        + "&guardianFirstName=Sofia&guardianLastName=Morales&guardianRelationship=Mother"
                        + "&submitImmediately=true");
        assertThat(created.statusCode()).isEqualTo(302);
        String packetPath = URI.create(created.headers().firstValue("Location").orElseThrow()).getPath();

        // Verify required checklist docs.
        for (String key : List.of("residency_proof", "birth_certificate", "immunization_mcir")) {
            HttpResponse<String> chk = post(registrarA, packetPath + "/checklist",
                    "itemKey=" + key + "&status=verified&notes=Verified");
            assertThat(chk.statusCode()).isEqualTo(302);
        }

        // Approve and enroll into live SIS.
        HttpResponse<String> approved = post(registrarA, packetPath + "/approve",
                "reviewNotes=" + encode("All required docs verified"));
        assertThat(approved.statusCode()).isEqualTo(302);

        // Packet view shows Enrolled banner, SIS link, data-pii-blur, ZERO student name in <title>, zero banned words.
        HttpResponse<String> show = get(registrarA, packetPath);
        assertThat(show.statusCode()).isEqualTo(200);
        assertThat(show.body())
                .contains("<strong>Enrolled.</strong>")
                .contains("data-pii-blur")
                .contains("Open student record");
        Matcher title = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(show.body());
        assertThat(title.find()).isTrue();
        assertThat(title.group(1)).doesNotContain("Elena").doesNotContain("Morales");
        assertNoBannedWords(show.body());

        // FERPA access log recorded the view.
        JdbcClient jdbc = JdbcClient.create(ds);
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() ->
                jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'viewed_pre_enrollment_packet' AND user_id = ?")
                        .param(registrarA).query(Integer.class).single() > 0);
    }

    private static void assertNoBannedWords(String html) {
        String lower = html.toLowerCase(Locale.ROOT);
        for (String w : BANNED_WORDS) {
            assertThat(lower).as("banned word: %s", w).doesNotContain(w.toLowerCase(Locale.ROOT));
        }
    }

    private HttpResponse<String> get(long userId, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "preenr-w.test")
                .header("X-Test-User", Long.toString(userId))
                .GET().build();
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(long userId, String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "preenr-w.test")
                .header("X-Test-User", Long.toString(userId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String encode(String v) {
        return URLEncoder.encode(v, StandardCharsets.UTF_8);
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
        PreEnrollmentDomainConfig.class,
        EnrollmentDomainConfig.class,
        PreEnrollmentController.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {
        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "preenr-w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "preenr-w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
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
                                uid, "preenr-w", "u" + uid + "@w.test", "User " + uid, AuthMethod.EMAIL_OTP, true, Instant.now())));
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
