package org.hydrogen.web.substitute;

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
import org.hydrogen.domain.attendance.AttendanceDomainConfig;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.substitute.SubstituteDomainConfig;
import org.hydrogen.domain.substitute.SubstituteModels.SubstituteActor;
import org.hydrogen.domain.substitute.SubstitutePhase2Models;
import org.hydrogen.domain.substitute.SubstitutePhase2Models.PeriodNoteInput;
import org.hydrogen.domain.substitute.SubstituteSyncAndPayrollService;
import org.hydrogen.web.audit.AccessLogInterceptor;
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

/**
 * Live SQL Server HTTP test for {@link SubstitutePhase2Controller}: CSV dry-run preview &amp; commit,
 * webhook creation with one-time secret display + HMAC-SHA256 ingestion, payroll reconciliation &amp; CSV download,
 * End-of-Day feedback &amp; acknowledgement, RBAC 403 guards, no-title PII, zero banned words, and FERPA audit logging.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = SubstitutePhase2ControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class SubstitutePhase2ControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "Power" + "School", "MIS" + "TAR", "Sky" + "ward", "Infinite " + "Campus",
            "Syn" + "ergy", "Aer" + "ies", "Met" + "ro", "Share" + "Point", "Off" + "ice", "Win" + "dows");

    private static final byte[] MASTER_KEY = new byte[AuthSecrets.KEY_BYTES];
    static {
        for (int i = 0; i < MASTER_KEY.length; i++) {
            MASTER_KEY[i] = (byte) (i * 7 + 3);
        }
    }

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;
    private static long schoolA;
    private static long schoolAdmin;
    private static long teacher;
    private static long subAccount;
    private static long sectionId;
    private static long studentId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    SubstituteSyncAndPayrollService phase2;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("sub_p2_web");
        tenant = new TenantDescriptor(
                "sp2-w", "Oakridge District", Set.of("sp2-w.test"),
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
        long district = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'sp2-w', N'Oakridge District')", "districts");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Oakridge Elementary', N'04210')", "schools");
        long year = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");

        schoolAdmin = userWithRole(jdbc, "sadmin@sp2w.test", "School Admin", "school_admin", schoolA);
        teacher = userWithRole(jdbc, "teacher@sp2w.test", "Elena Ortiz", "teacher", schoolA);
        subAccount = userWithRole(jdbc, "sub@sp2w.test", "Dana Sub", "substitute", schoolA);

        long bellSched = insert(jdbc, "INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, schedule_kind, is_default, active) "
                + "VALUES (" + schoolA + ", " + year + ", N'Regular', N'regular', 1, 1)", "bell_schedules");
        long p1 = insert(jdbc, "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, sort_order) "
                + "VALUES (" + bellSched + ", 1, N'P1', N'Period 1', '08:30:00', '09:30:00', 60, 0, 1)", "bell_periods");
        long termId = insert(jdbc, "INSERT INTO dbo.terms (school_year_id, school_id, name, starts_on, ends_on) "
                + "VALUES (" + year + ", " + schoolA + ", N'Fall', '2026-08-25', '2027-01-22')", "terms");
        long courseId = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title, active) "
                + "VALUES (" + district + ", " + schoolA + ", N'ELA-4', N'Grade 4 ELA', 1)", "courses");
        sectionId = insert(jdbc, "INSERT INTO dbo.sections (school_id, school_year_id, term_id, course_id, section_number, bell_period_id, active) "
                + "VALUES (" + schoolA + ", " + year + ", " + termId + ", " + courseId + ", N'01', " + p1 + ", 1)", "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionId, teacher).update();

        studentId = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) "
                + "VALUES (" + schoolA + ", N'SP2W-1', N'9970200001', N'9970200001', N'Maya', N'Patel', '2017-04-15', N'04', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary) "
                        + "VALUES (?, ?, ?, N'04', '2026-08-25', N'active', 1)")
                .params(studentId, schoolA, year).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentId, sectionId).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void exercisesImportWebhooksPayrollFeedbackAndSecurityGuards() throws Exception {
        LocalDate today = phase2.today();

        // 1. Coverage Desk renders Phase 2 native pivots cleanly.
        HttpResponse<String> deskResp = get(schoolAdmin, "/substitutes?schoolId=" + schoolA);
        assertThat(deskResp.statusCode()).isEqualTo(200);
        assertThat(deskResp.body()).contains("/substitutes/import").contains("/substitutes/payroll").contains("/substitutes/feedback");
        assertNoTitlePiiAndNoBannedWords(deskResp.body(), "Elena", "Ortiz");

        // 2. Teacher without substitutes.import gets 403 on import, webhooks, and payroll.
        assertThat(get(teacher, "/substitutes/import").statusCode()).isEqualTo(403);
        assertThat(get(teacher, "/substitutes/webhooks").statusCode()).isEqualTo(403);
        assertThat(get(teacher, "/substitutes/payroll").statusCode()).isEqualTo(403);

        // 3. Absence CSV dry-run preview & commit!
        HttpResponse<String> impGet = get(schoolAdmin, "/substitutes/import?schoolId=" + schoolA);
        assertThat(impGet.statusCode()).isEqualTo(200);
        assertNoTitlePiiAndNoBannedWords(impGet.body(), "Elena", "Ortiz");

        String csv = "Confirmation #,Teacher Email,Absence Date,End Date,Duration,Substitute First Name,Substitute Last Name,Substitute Email,Status\n"
                + "FL-9001,teacher@sp2w.test," + today + "," + today + ",Full Day,Dana,Sub,sub@sp2w.test,Filled\n";

        HttpResponse<String> prevResp = post(schoolAdmin, "/substitutes/import/preview",
                "schoolId=" + schoolA + "&preset=frontline&csvText=" + enc(csv));
        assertThat(prevResp.statusCode()).isEqualTo(200);
        assertThat(prevResp.body()).contains("FL-9001").contains("Commit coverage import");
        assertNoTitlePiiAndNoBannedWords(prevResp.body(), "Elena", "Ortiz");

        HttpResponse<String> commitResp = post(schoolAdmin, "/substitutes/import/commit",
                "schoolId=" + schoolA + "&preset=frontline&csvText=" + enc(csv));
        assertThat(commitResp.statusCode()).isEqualTo(200);
        assertThat(commitResp.body()).contains("Import committed").contains("FL-9001");
        assertNoTitlePiiAndNoBannedWords(commitResp.body(), "Elena", "Ortiz");

        // 4. Webhooks: create returns one-time secret with no-store; GET never echoes secret; HMAC endpoint validates!
        HttpResponse<String> whCreate = post(schoolAdmin, "/substitutes/webhooks/settings",
                "action=create&schoolId=" + schoolA + "&vendor=frontline&label=" + enc("Frontline Feed"));
        assertThat(whCreate.statusCode()).isEqualTo(200);
        assertThat(whCreate.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(whCreate.body()).contains("Copy this signing secret now");
        assertNoTitlePiiAndNoBannedWords(whCreate.body(), "Elena", "Ortiz");

        Matcher secMatcher = Pattern.compile("sub-secret-box\"[^>]*>\\s*<span>([0-9a-f]{64})</span>").matcher(whCreate.body());
        assertThat(secMatcher.find()).isTrue();
        String secretHex = secMatcher.group(1);

        HttpResponse<String> whGet = get(schoolAdmin, "/substitutes/webhooks");
        assertThat(whGet.statusCode()).isEqualTo(200);
        assertThat(whGet.body()).contains("Frontline Feed").doesNotContain(secretHex);

        JdbcClient jdbc = JdbcClient.create(ds);
        long endpointId = jdbc.sql("SELECT MAX(id) FROM dbo.substitute_inbound_webhooks").query(Long.class).single();
        long epoch = Instant.now().getEpochSecond();
        byte[] whBody = ("{\"schoolId\":" + schoolA + ",\"absences\":[{\"jobId\":\"WH-101\",\"teacherEmail\":\"teacher@sp2w.test\",\"startsOn\":\""
                + today.plusDays(1) + "\",\"span\":\"am_half\",\"subFirstName\":\"Alex\",\"subLastName\":\"Guest\"}]}")
                .getBytes(StandardCharsets.UTF_8);
        String goodSig = SubstituteSyncAndPayrollService.signWebhookPayload(secretHex, epoch, whBody);

        // Bad signature -> 401; valid signature -> 200!
        assertThat(postJson("/webhooks/substitutes/imports/" + endpointId, Long.toString(epoch), "sha256=0000", whBody)
                .statusCode()).isEqualTo(401);
        HttpResponse<String> whOk = postJson("/webhooks/substitutes/imports/" + endpointId, Long.toString(epoch), goodSig, whBody);
        assertThat(whOk.statusCode()).isEqualTo(200);
        assertThat(whOk.body()).contains("\"created\":1");

        // 5. Payroll page & formula-safe CSV export!
        HttpResponse<String> payGet = get(schoolAdmin, "/substitutes/payroll?from=" + today + "&to=" + today.plusDays(2) + "&schoolId=" + schoolA);
        assertThat(payGet.statusCode()).isEqualTo(200);
        assertThat(payGet.body()).contains("FL-9001").contains("WH-101");
        assertNoTitlePiiAndNoBannedWords(payGet.body(), "Elena", "Ortiz");

        HttpResponse<String> payCsv = get(schoolAdmin, "/substitutes/payroll.csv?from=" + today + "&to=" + today.plusDays(2) + "&schoolId=" + schoolA);
        assertThat(payCsv.statusCode()).isEqualTo(200);
        assertThat(payCsv.headers().firstValue("Content-Type")).isPresent();
        assertThat(payCsv.headers().firstValue("Content-Type").get()).contains("text/csv");
        assertThat(payCsv.headers().firstValue("Content-Disposition").orElse("")).contains("attachment");
        assertThat(payCsv.body()).contains("AssignmentID").contains("FL-9001").contains("WH-101");

        // 6. End-of-Day feedback page & acknowledge!
        long assignId = jdbc.sql("SELECT id FROM dbo.substitute_assignments WHERE external_job_id = N'FL-9001'")
                .query(Long.class).single();
        long noteId = phase2.recordPeriodNote(ds, SubstituteActor.user(subAccount, "Dana Sub"), new PeriodNoteInput(
                assignId, sectionId, today, SubstitutePhase2Models.RATING_MINOR_ISSUES,
                "Finished chapter 3.", "Maya was very helpful.",
                true, "Brief disruption at bell.", List.of(studentId)));

        HttpResponse<String> fbTeacher = get(teacher, "/substitutes/feedback");
        assertThat(fbTeacher.statusCode()).isEqualTo(200);
        assertThat(fbTeacher.body()).contains("Finished chapter 3.").contains("Patel, Maya");
        assertNoTitlePiiAndNoBannedWords(fbTeacher.body(), "Maya", "Patel");

        assertThat(post(teacher, "/substitutes/feedback/" + noteId + "/acknowledge", "").statusCode()).isEqualTo(302);
        // Substitute-only account gets 403 on feedback dashboard!
        assertThat(get(subAccount, "/substitutes/feedback").statusCode()).isEqualTo(403);

        // 7. FERPA access log captures feedback actions.
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            int logged = jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action LIKE N'%sub_feedback%'")
                    .query(Integer.class).single();
            assertThat(logged).isGreaterThanOrEqualTo(2);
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
                .header("X-Forwarded-Host", "sp2-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(long actorUserId, String path, String formBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "sp2-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(String path, String ts, String sig, byte[] body) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "sp2-w.test")
                .header("X-Hydrogen-Timestamp", ts)
                .header("X-Hydrogen-Signature", sig)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static long userWithRole(JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')", "users");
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
        AttendanceDomainConfig.class,
        SubstituteDomainConfig.class,
        SubstituteDeskController.class,
        SubstitutePhase2Controller.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        AuthSecrets authSecrets() {
            return new AuthSecrets(MASTER_KEY);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "sp2-w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "sp2-w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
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
                                uid, "sp2-w", "u" + uid + "@sp2w.test", "User " + uid,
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
