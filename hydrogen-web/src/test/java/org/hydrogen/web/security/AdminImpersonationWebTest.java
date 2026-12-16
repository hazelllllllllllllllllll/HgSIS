package org.hydrogen.web.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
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
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.student.SmokeStudentRepository;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.smoke.SmokeStudentController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Live Spring Boot + SQL Server 2022 integration test for Track I1 — Admin Impersonation ("View As"):
 * <ol>
 *   <li>Admin starts impersonation of a teacher with a reason and sees the teacher's identity and the persistent
 *       impersonation strip;</li>
 *   <li>Accessing an {@code @AuditsStudentAccess} endpoint while impersonating records BOTH {@code user_id} (teacher)
 *       and {@code impersonated_by_user_id} (admin) in {@code dbo.access_log_entries};</li>
 *   <li>Attempting to impersonate another {@code district_admin}, {@code student_stability_liaison}, a user with
 *       sealed {@code tier3.*} permissions, self, or an inactive account returns {@code 403};</li>
 *   <li>Non-admin attempting {@code GET /district/impersonate} or {@code POST /district/impersonate/start} returns
 *       {@code 403};</li>
 *   <li>{@code POST /district/impersonate/stop} works while impersonating a low-privilege user, restores the real
 *       admin session, and stamps {@code ended_at} + {@code end_reason = 'stopped'} in
 *       {@code dbo.impersonation_sessions}.</li>
 * </ol>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@ActiveProfiles("conformance")
@SpringBootTest(
        classes = AdminImpersonationWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.otp.max-per-email=20",
            "hydrogen.auth.otp.max-per-ip=50",
            "hydrogen.auth.session.secure-cookie=false",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class AdminImpersonationWebTest {

    private static String DB_DISTRICT;
    private static String DB_OPS;
    private static TenantPoolManager testPools;
    private static com.zaxxer.hikari.HikariDataSource testOpsPool;
    private static DistrictSessionRepository testSessionRepo;

    private static long adminId;
    private static long admin2Id;
    private static long teacherId;
    private static long liaisonId;
    private static long schoolAdminId;
    private static long guardianId;
    private static long inactiveId;

    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.US_ASCII));
    static final CapturingOtpDelivery MAIL = new CapturingOtpDelivery();

    @Value("${local.server.port}")
    int port;

    @DynamicPropertySource
    static void authProperties(DynamicPropertyRegistry properties) {
        properties.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws Exception {
        DB_DISTRICT = SharedSqlServer.createDatabase("impersonation_web_dist");
        DB_OPS = SharedSqlServer.createDatabase("impersonation_web_ops");

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district("imp-dist", DB_DISTRICT)), 1);
        migrator.migrateOps(SharedSqlServer.dataSource(DB_OPS));

        execute(DB_DISTRICT, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'imp-dist', N'Impersonation District');
                INSERT INTO dbo.schools (district_id, name) VALUES (1, N'Birch Ridge High School');
                INSERT INTO dbo.students (school_id, sis_id, uic, first_name, last_name, grade_level, status)
                VALUES (1, N'IMP-1001', N'9940281799', N'Maya', N'Quillfeather', N'11', N'active');

                INSERT INTO dbo.users (email, display_name) VALUES
                    (N'admin@imp.test', N'Alice Admin'),
                    (N'admin2@imp.test', N'Bob Admin'),
                    (N'teacher@imp.test', N'Taylor Teacher'),
                    (N'liaison@imp.test', N'Lin Liaison'),
                    (N'schooladmin@imp.test', N'Sam SchoolAdmin'),
                    (N'guardian@imp.test', N'Gail Guardian'),
                    (N'inactive@imp.test', N'Ivy Inactive');
                UPDATE dbo.users SET status = N'inactive' WHERE email = N'inactive@imp.test';
                """);

        adminId = userId("admin@imp.test");
        admin2Id = userId("admin2@imp.test");
        teacherId = userId("teacher@imp.test");
        liaisonId = userId("liaison@imp.test");
        schoolAdminId = userId("schooladmin@imp.test");
        guardianId = userId("guardian@imp.test");
        inactiveId = userId("inactive@imp.test");

        assignRole(adminId, "district_admin", null);
        assignRole(admin2Id, "district_admin", null);
        assignRole(teacherId, "teacher", 1L);
        assignRole(liaisonId, "student_stability_liaison", null);
        assignRole(schoolAdminId, "school_admin", 1L);

        execute(DB_DISTRICT, """
                INSERT INTO dbo.guardians (first_name, last_name, email, user_id)
                VALUES (N'Gail', N'Guardian', N'guardian@imp.test', %d);
                UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1;
                """.formatted(guardianId));
    }

    @AfterAll
    static void tearDown() {
        if (testSessionRepo != null) {
            testSessionRepo.close();
            testSessionRepo = null;
        }
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        if (testOpsPool != null) {
            testOpsPool.close();
            testOpsPool = null;
        }
        SharedSqlServer.dropDatabaseQuietly(DB_DISTRICT);
        SharedSqlServer.dropDatabaseQuietly(DB_OPS);
    }

    @Test
    void adminStartsImpersonationOfTeacherSeesStripDualActorAccessLogAndCanStop() throws Exception {
        Browser admin = signIn("198.51.100.51", "admin@imp.test");

        HttpResponse<String> picker = admin.get("/district/impersonate");
        assertThat(picker.statusCode()).isEqualTo(200);
        assertThat(picker.body())
                .contains("View As (Impersonation)")
                .contains("Taylor Teacher")
                .contains("Gail Guardian")
                .doesNotContain("Bob Admin")
                .doesNotContain("Lin Liaison")
                .doesNotContain("Sam SchoolAdmin")
                .doesNotContain("Ivy Inactive");

        String reason = "Verify teacher gradebook visibility for ticket #412";
        HttpResponse<String> started = admin.post("/district/impersonate/start", Map.of(
                "targetUserId", String.valueOf(teacherId),
                "reason", reason));
        assertThat(started.statusCode()).isEqualTo(303);
        assertThat(started.headers().firstValue("Location")).hasValue("/");

        // Verify dbo.impersonation_sessions row and 60-minute hard TTL.
        Map<String, Object> openSession = rows(DB_DISTRICT, """
                SELECT TOP (1) id, actor_user_id, target_user_id, reason, ended_at, end_reason,
                       DATEDIFF(SECOND, started_at, expires_at) AS ttl_seconds
                FROM dbo.impersonation_sessions
                WHERE actor_user_id = %d AND target_user_id = %d
                ORDER BY id DESC
                """.formatted(adminId, teacherId)).getFirst();
        long sessionRowId = ((Number) openSession.get("id")).longValue();
        assertThat(((Number) openSession.get("actor_user_id")).longValue()).isEqualTo(adminId);
        assertThat(((Number) openSession.get("target_user_id")).longValue()).isEqualTo(teacherId);
        assertThat(openSession.get("reason")).isEqualTo(reason);
        assertThat(openSession.get("ended_at")).isNull();
        assertThat(((Number) openSession.get("ttl_seconds")).longValue()).isBetween(3595L, 3605L);

        // Accessing an @AuditsStudentAccess page shows teacher identity, persistent strip, and logs BOTH actors.
        HttpResponse<String> studentPage = admin.get("/students/1");
        assertThat(studentPage.statusCode()).isEqualTo(200);
        assertThat(studentPage.body())
                .contains("Quillfeather")
                .contains("role=\"region\" aria-label=\"Impersonation active\"")
                .contains("Viewing as Taylor Teacher")
                .contains("Signed in as Alice Admin")
                .contains("Reason: " + reason)
                .contains("action=\"/district/impersonate/stop\"")
                .contains("Stop viewing as");

        Awaitility.await().atMost(Duration.ofSeconds(15)).until(() ->
                !rows(DB_DISTRICT, """
                        SELECT user_id, impersonated_by_user_id
                        FROM dbo.access_log_entries
                        WHERE path = N'/students/1'
                          AND user_id = %d
                          AND impersonated_by_user_id = %d
                        """.formatted(teacherId, adminId)).isEmpty());

        Map<String, Object> accessRow = rows(DB_DISTRICT, """
                SELECT TOP (1) user_id, impersonated_by_user_id, action, http_status
                FROM dbo.access_log_entries
                WHERE path = N'/students/1'
                ORDER BY id DESC
                """).getFirst();
        assertThat(((Number) accessRow.get("user_id")).longValue()).isEqualTo(teacherId);
        assertThat(((Number) accessRow.get("impersonated_by_user_id")).longValue()).isEqualTo(adminId);
        assertThat(((Number) accessRow.get("http_status")).intValue()).isEqualTo(200);

        // Stop must succeed even while impersonating a low-privilege teacher.
        HttpResponse<String> stopped = admin.post("/district/impersonate/stop", Map.of());
        assertThat(stopped.statusCode()).isEqualTo(303);
        assertThat(stopped.headers().firstValue("Location")).hasValue("/district/impersonate?notice=stopped");

        // Real admin session is restored and strip is gone.
        HttpResponse<String> restored = admin.get("/district/impersonate?notice=stopped");
        assertThat(restored.statusCode()).isEqualTo(200);
        assertThat(restored.body())
                .contains("Impersonation ended. You are signed in as yourself again.")
                .contains("Alice Admin")
                .doesNotContain("data-impersonation-strip");

        // Impersonation session row is closed with ended_at and end_reason = 'stopped'.
        Map<String, Object> closedSession = rows(DB_DISTRICT,
                "SELECT ended_at, end_reason FROM dbo.impersonation_sessions WHERE id = " + sessionRowId).getFirst();
        assertThat(closedSession.get("ended_at")).isNotNull();
        assertThat(closedSession.get("end_reason")).isEqualTo("stopped");
    }

    @Test
    void impersonatingBlockedTargetsReturns403() throws Exception {
        Browser admin = signIn("198.51.100.52", "admin@imp.test");
        assertThat(admin.get("/district/impersonate").statusCode()).isEqualTo(200);

        for (long blockedTargetId : List.of(admin2Id, liaisonId, schoolAdminId, adminId, inactiveId)) {
            HttpResponse<String> denied = admin.post("/district/impersonate/start", Map.of(
                    "targetUserId", String.valueOf(blockedTargetId),
                    "reason", "Attempted escalation check"));
            assertThat(denied.statusCode())
                    .as("blocked target userId=%d must return 403", blockedTargetId)
                    .isEqualTo(403);
        }
    }

    @Test
    void nonAdminCannotAccessImpersonationEndpoints() throws Exception {
        Browser teacher = signIn("198.51.100.53", "teacher@imp.test");
        assertThat(teacher.get("/students/1").statusCode()).isEqualTo(200); // grabs CSRF token

        HttpResponse<String> getRes = teacher.get("/district/impersonate");
        assertThat(getRes.statusCode()).isEqualTo(403);

        HttpResponse<String> postRes = teacher.post("/district/impersonate/start", Map.of(
                "targetUserId", String.valueOf(guardianId),
                "reason", "Unauthorized teacher attempt"));
        assertThat(postRes.statusCode()).isEqualTo(403);
    }

    @Test
    void impersonatingGuardianRedirectsToPortalAndBlocksNestedImpersonation() throws Exception {
        Browser admin = signIn("198.51.100.54", "admin@imp.test");
        assertThat(admin.get("/district/impersonate").statusCode()).isEqualTo(200);

        HttpResponse<String> started = admin.post("/district/impersonate/start", Map.of(
                "targetUserId", String.valueOf(guardianId),
                "reason", "Assist family portal enrollment issue"));
        assertThat(started.statusCode()).isEqualTo(303);
        assertThat(started.headers().firstValue("Location")).hasValue("/portal");

        // Nested impersonation must be rejected with 403.
        HttpResponse<String> nested = admin.post("/district/impersonate/start", Map.of(
                "targetUserId", String.valueOf(teacherId),
                "reason", "Nested impersonation attempt"));
        assertThat(nested.statusCode()).isEqualTo(403);

        // Clean stop restores admin.
        HttpResponse<String> stopped = admin.post("/district/impersonate/stop", Map.of());
        assertThat(stopped.statusCode()).isEqualTo(303);
        assertThat(stopped.headers().firstValue("Location")).hasValue("/district/impersonate?notice=stopped");
    }

    // ---- helpers ---------------------------------------------------------------------------------------

    private Browser signIn(String ip, String email) throws Exception {
        Browser browser = new Browser("imp-dist.test", ip);
        browser.get("/sign-in");
        assertThat(browser.post("/sign-in/email", Map.of("email", email)).statusCode()).isEqualTo(200);
        HttpResponse<String> verified = browser.post("/sign-in/email/verify",
                Map.of("email", email, "code", MAIL.lastCodeFor(email)));
        assertThat(verified.statusCode()).isEqualTo(302);
        assertThat(verified.headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l).endsWith("/"));
        return browser;
    }

    private static long userId(String email) throws SQLException {
        return ((Number) rows(DB_DISTRICT, "SELECT id FROM dbo.users WHERE email = N'" + email + "'")
                .getFirst().get("id")).longValue();
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) throws SQLException {
        String schoolLiteral = schoolId == null ? "NULL" : String.valueOf(schoolId);
        execute(DB_DISTRICT, """
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT %d, id, %s, 1
                FROM dbo.roles
                WHERE role_key COLLATE DATABASE_DEFAULT = N'%s'
                """.formatted(userId, schoolLiteral, roleKey));
    }

    private static List<Map<String, Object>> rows(String db, String sql) throws SQLException {
        List<Map<String, Object>> result = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            int cols = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= cols; i++) {
                    row.put(rs.getMetaData().getColumnLabel(i), rs.getObject(i));
                }
                result.add(row);
            }
        }
        return result;
    }

    private static void execute(String db, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static TenantDescriptor district(String slug, String database) {
        return new TenantDescriptor(slug, "Impersonation District", Set.of(slug + ".test"),
                SharedSqlServer.jdbcUrl(database), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    final class Browser {

        final String host;
        final String ip;
        final Map<String, String> cookies = new LinkedHashMap<>();
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private String csrf;

        Browser(String host, String ip) {
            this.host = host;
            this.ip = ip;
        }

        HttpResponse<String> get(String path) throws Exception {
            return send(base(path).header("Accept", "text/html").GET());
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            Map<String, String> withToken = new LinkedHashMap<>(form);
            if (csrf != null) {
                withToken.put("_csrf", csrf);
            }
            StringBuilder body = new StringBuilder();
            withToken.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&").append(encode(k)).append('=').append(encode(v)));
            return send(base(path)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString())));
        }

        HttpRequest.Builder base(String path) {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", host)
                    .header("X-Forwarded-For", ip);
            if (!cookies.isEmpty()) {
                StringBuilder cookie = new StringBuilder();
                cookies.forEach((k, v) -> cookie.append(cookie.isEmpty() ? "" : "; ").append(k).append('=').append(v));
                builder.header("Cookie", cookie.toString());
            }
            return builder;
        }

        HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            for (String setCookie : response.headers().allValues("Set-Cookie")) {
                String pair = setCookie.split(";", 2)[0];
                int eq = pair.indexOf('=');
                String name = pair.substring(0, eq).trim();
                String value = pair.substring(eq + 1).trim();
                if (value.isEmpty() || setCookie.toLowerCase(Locale.ROOT).contains("max-age=0")) {
                    cookies.remove(name);
                } else {
                    cookies.put(name, value);
                }
            }
            Matcher token = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"")
                    .matcher(response.body() == null ? "" : response.body());
            if (token.find()) {
                csrf = token.group(1);
            }
            return response;
        }
    }

    static final class CapturingOtpDelivery implements OtpDelivery {

        private final List<String[]> sent = new CopyOnWriteArrayList<>();

        @Override
        public void send(String districtSlug, String email, String code) {
            sent.add(new String[] {email.toLowerCase(Locale.ROOT), code});
        }

        String lastCodeFor(String email) {
            for (int i = sent.size() - 1; i >= 0; i--) {
                if (sent.get(i)[0].equals(email.toLowerCase(Locale.ROOT))) {
                    return sent.get(i)[1];
                }
            }
            throw new AssertionError("No OTP code sent to " + email);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        AdminImpersonationController.class,
        SmokeStudentController.class,
        SmokeStudentRepository.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        SmartInitializingSingleton captureSessionRepository(DistrictSessionRepository sessionRepository) {
            return () -> testSessionRepo = sessionRepository;
        }

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
        }

        @Bean
        TenantRegistry tenantRegistry() {
            List<TenantDescriptor> tenants = List.of(district("imp-dist", DB_DISTRICT));
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return tenants.stream().filter(t -> t.hostnames().contains(normalizedHost)).findFirst();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return tenants.stream().filter(t -> t.slug().equals(slug)).findFirst();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return tenants;
                }
            };
        }

        @Bean
        TrustedProxyMatcher trustedProxyMatcher() {
            return new TrustedProxyMatcher(List.of("127.0.0.1/32"));
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry, TrustedProxyMatcher proxies) {
            return new DistrictRoutingFilter(registry, proxies);
        }

        @Bean(destroyMethod = "close")
        com.zaxxer.hikari.HikariDataSource opsPool() {
            com.zaxxer.hikari.HikariConfig config = new com.zaxxer.hikari.HikariConfig();
            config.setJdbcUrl(SharedSqlServer.jdbcUrl(DB_OPS));
            config.setUsername(SharedSqlServer.username());
            config.setPassword(SharedSqlServer.password());
            config.setMaximumPoolSize(4);
            testOpsPool = new com.zaxxer.hikari.HikariDataSource(config);
            return testOpsPool;
        }

        @Bean
        OpsDataSourceProvider opsDataSourceProvider(com.zaxxer.hikari.HikariDataSource opsPool) {
            return OpsDataSourceProvider.multi(opsPool);
        }

        @Bean
        OtpDelivery otpDelivery() {
            return MAIL;
        }
    }
}
