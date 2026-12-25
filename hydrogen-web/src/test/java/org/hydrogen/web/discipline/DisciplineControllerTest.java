package org.hydrogen.web.discipline;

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
import org.hydrogen.domain.discipline.DisciplineDomainConfig;
import org.hydrogen.domain.discipline.SeclusionRestraintDomainConfig;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.filter.OncePerRequestFilter;

/** Live SQL Server HTTP test for {@link DisciplineController}: RBAC, IDEA MDR UI, FERPA audit &amp; Privacy Blur. */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = DisciplineControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true"
        })
class DisciplineControllerTest {

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;
    private static long schoolA;
    private static long schoolAdminA;
    private static long spedDirector;
    private static long teacherA;
    private static long studentA;

    @Value("${local.server.port}")
    int port;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("disc_web");
        tenant = new TenantDescriptor(
                "disc-w", "District W", Set.of("disc-w.test"),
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
        long district = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'disc-w', N'District W')", "districts");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + district + ", N'Alder High')", "schools");
        long year = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");

        schoolAdminA = userWithRole(jdbc, "schooladmin@w.test", "school_admin", schoolA);
        spedDirector = userWithRole(jdbc, "sped@w.test", "sped_director", null);
        teacherA = userWithRole(jdbc, "teacher@w.test", "teacher", schoolA);

        studentA = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level) VALUES ("
                + schoolA + ", N'DW-1', N'Maya', N'Solis', N'11')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary) VALUES (?, ?, ?, '2026-08-25', 1)")
                .params(studentA, schoolA, year).update();
        jdbc.sql("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status, effective_on, case_manager_user_id, created_by_user_id) "
                + "VALUES (?, ?, N'iep', N'active', '2026-08-25', ?, ?)")
                .params(studentA, schoolA, spedDirector, spedDirector).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void fullWorkflowEnforcesRbacNoTitlePiiNoBannedWordsAndFerpaAudit() throws Exception {
        // Teacher receives 403 across all discipline routes.
        assertThat(get(teacherA, "/discipline").statusCode()).isEqualTo(403);
        assertThat(get(teacherA, "/discipline/new").statusCode()).isEqualTo(403);
        assertThat(get(teacherA, "/students/" + studentA + "/discipline").statusCode()).isEqualTo(403);

        // School admin logs incident via POST /discipline.
        HttpResponse<String> created = post(schoolAdminA, "/discipline",
                "schoolId=" + schoolA
                        + "&primaryStudentId=" + studentA
                        + "&occurredOn=2026-09-22"
                        + "&locationCode=classroom"
                        + "&behaviorCode=fighting"
                        + "&severity=major"
                        + "&summary=" + encode("Classroom altercation requiring intervention."));
        assertThat(created.statusCode()).isEqualTo(302);
        String location = created.headers().firstValue("Location").orElseThrow();
        String incidentPath = URI.create(location).getPath();

        // Incident detail opens, records 11.00-day removal -> triggers IDEA MDR alert banner + stay-put hold!
        HttpResponse<String> actResp = post(schoolAdminA, incidentPath + "/actions",
                "studentId=" + studentA + "&actionType=out_of_school_suspension&removalDays=11.00&startsOn=2026-09-23");
        assertThat(actResp.statusCode()).isEqualTo(302);

        HttpResponse<String> show = get(spedDirector, incidentPath);
        assertThat(show.statusCode()).isEqualTo(200);
        assertThat(show.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(show.body())
                .contains("IDEA Manifestation Determination Review (MDR) required")
                .contains("Pending MDR Hold")
                .contains("/students/" + studentA + "/sped")
                .doesNotContain("/complete-mdr")
                .contains("data-pii-blur");
        assertNoBannedWords(show.body());

        // P0-19: Bypass route POST /discipline/{id}/actions/{actionId}/complete-mdr is REMOVED (404/405).
        long actionId = JdbcClient.create(ds)
                .sql("SELECT TOP 1 id FROM dbo.discipline_actions WHERE student_id = ? ORDER BY id DESC")
                .param(studentA).query(Long.class).single();
        HttpResponse<String> bypassResp = post(schoolAdminA, incidentPath + "/actions/" + actionId + "/complete-mdr",
                "completedOn=2026-09-24");
        assertThat(bypassResp.statusCode()).isIn(404, 405);

        // Student tab opens with zero student name in <title>.
        HttpResponse<String> stuTab = get(spedDirector, "/students/" + studentA + "/discipline");
        assertThat(stuTab.statusCode()).isEqualTo(200);
        assertThat(stuTab.body()).contains("11.00").contains("IDEA 10-day removal threshold reached");
        Matcher title = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(stuTab.body());
        assertThat(title.find()).isTrue();
        assertThat(title.group(1)).doesNotContain("Maya").doesNotContain("Solis");
        assertNoBannedWords(stuTab.body());

        // Console opens cleanly.
        HttpResponse<String> console = get(schoolAdminA, "/discipline");
        assertThat(console.statusCode()).isEqualTo(200);
        assertThat(console.body()).contains("IDEA MDR").contains("/discipline/settings");
        assertNoBannedWords(console.body());

        // V099: Behavior quick-chips, conditional Visual Form Designer triggers, 20-second referral,
        // and admin manual custom form attachment.
        assertThat(get(teacherA, "/discipline/settings").statusCode()).isEqualTo(403);
        HttpResponse<String> settingsPage = get(schoolAdminA, "/discipline/settings");
        assertThat(settingsPage.statusCode()).isEqualTo(200);
        assertThat(settingsPage.body())
                .contains("Teacher Referral Quick-Chips")
                .contains("Conditional Custom Forms")
                .contains("preset=bullying_investigation");
        assertNoBannedWords(settingsPage.body());

        // Create a school-scoped custom quick-chip for Alder High.
        HttpResponse<String> chipCreated = post(schoolAdminA, "/discipline/settings/chips",
                "schoolId=" + schoolA
                        + "&severityTier=major"
                        + "&label=" + encode("Hallway Bullying Report")
                        + "&msdsBehaviorCode=bullying_harassment"
                        + "&sortOrder=15");
        assertThat(chipCreated.statusCode()).isEqualTo(302);

        // Seed an active behavior Digital Form template and wire a behavior trigger for bullying_harassment.
        JdbcClient jdbcForV099 = JdbcClient.create(ds);
        long bullyingTplId = insert(jdbcForV099,
                "INSERT INTO dbo.digital_form_templates (template_key, category, signer_audience, version_number, active, fields_schema_json, labels_json, created_by_user_id) "
                        + "VALUES (N'bullying_investigation', N'general', N'guardian', 1, 1, "
                        + "N'[{\"key\":\"witnesses\",\"type\":\"text\",\"required\":false},{\"key\":\"safety_plan_started\",\"type\":\"yes_no\",\"required\":true}]', "
                        + "N'{\"en\":{\"title\":\"Bullying Investigation Addendum\",\"body\":\"Record witness details.\",\"fieldLabels\":{\"witnesses\":\"Witnesses\",\"safety_plan_started\":\"Immediate safety plan started?\"}}}', "
                        + schoolAdminA + ")",
                "digital_form_templates");

        HttpResponse<String> triggerCreated = post(schoolAdminA, "/discipline/settings/triggers",
                "schoolId=" + schoolA
                        + "&templateId=" + bullyingTplId
                        + "&triggerKind=behavior"
                        + "&triggerValue=bullying_harassment"
                        + "&requiredOnIntake=false");
        assertThat(triggerCreated.statusCode()).isEqualTo(302);

        // /discipline/new renders custom quick-chip, conditional form drawer, and already-tried chips.
        HttpResponse<String> intakeForm = get(schoolAdminA, "/discipline/new");
        assertThat(intakeForm.statusCode()).isEqualTo(200);
        assertThat(intakeForm.body())
                .contains("Hallway Bullying Report")
                .contains("Bullying Investigation Addendum")
                .contains("discipline_intake.js")
                .contains("Verbal redirect");
        assertNoBannedWords(intakeForm.body());

        // Submit referral with alreadyTried + triggered custom form values.
        HttpResponse<String> v099Incident = post(schoolAdminA, "/discipline",
                "schoolId=" + schoolA
                        + "&primaryStudentId=" + studentA
                        + "&occurredOn=2026-09-25"
                        + "&locationCode=hallway"
                        + "&behaviorCode=bullying_harassment"
                        + "&severity=major"
                        + "&alreadyTried=" + encode("Verbal redirect")
                        + "&alreadyTried=" + encode("1-on-1 check-in")
                        + "&summary=" + encode("Repeated hallway intimidation reported by peers.")
                        + "&df_" + bullyingTplId + "_witnesses=" + encode("Two eighth-grade bystanders")
                        + "&df_" + bullyingTplId + "_safety_plan_started=yes");
        assertThat(v099Incident.statusCode()).isEqualTo(302);
        String v099Path = URI.create(v099Incident.headers().firstValue("Location").orElseThrow()).getPath();

        HttpResponse<String> v099Show = get(schoolAdminA, v099Path);
        assertThat(v099Show.statusCode()).isEqualTo(200);
        assertThat(v099Show.body())
                .contains("Bullying Investigation Addendum")
                .contains("Two eighth-grade bystanders")
                .contains("Already tried: Verbal redirect, 1-on-1 check-in")
                .contains("discipline_resolution.js");
        assertNoBannedWords(v099Show.body());

        // Admin manually attaches another form on /discipline/{id}/forms.
        HttpResponse<String> manualAttach = post(schoolAdminA, v099Path + "/forms",
                "templateId=" + bullyingTplId
                        + "&df_" + bullyingTplId + "_witnesses=" + encode("Follow-up counselor interview")
                        + "&df_" + bullyingTplId + "_safety_plan_started=yes");
        assertThat(manualAttach.statusCode()).isEqualTo(302);
        HttpResponse<String> afterAttach = get(schoolAdminA, v099Path);
        assertThat(afterAttach.statusCode()).isEqualTo(200);
        assertThat(afterAttach.body()).contains("Follow-up counselor interview");

        // P0-20: Seclusion & Restraint route enforces RBAC, logs event, streams PDF & annual CSV.
        assertThat(get(teacherA, "/discipline/seclusion-restraint").statusCode()).isEqualTo(403);
        HttpResponse<String> srConsole = get(schoolAdminA, "/discipline/seclusion-restraint");
        assertThat(srConsole.statusCode()).isEqualTo(200);
        assertThat(srConsole.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertNoBannedWords(srConsole.body());

        HttpResponse<String> srCreated = post(schoolAdminA, "/discipline/seclusion-restraint",
                "studentId=" + studentA
                        + "&schoolId=" + schoolA
                        + "&eventKind=emergency_restraint"
                        + "&occurredAt=2026-09-24T14:00"
                        + "&endedAt=2026-09-24T14:05"
                        + "&continuousObservationVerified=true"
                        + "&observerUserId=" + schoolAdminA
                        + "&emergencyJustification=" + encode("Prevented imminent harm."));
        assertThat(srCreated.statusCode()).isEqualTo(302);

        long srEventId = JdbcClient.create(ds)
                .sql("SELECT TOP 1 id FROM dbo.seclusion_restraint_events WHERE student_id = ? ORDER BY id DESC")
                .param(studentA).query(Long.class).single();
        HttpResponse<byte[]> srPdf = getBytes(spedDirector, "/discipline/seclusion-restraint/" + srEventId + "/report.pdf");
        assertThat(srPdf.statusCode()).isEqualTo(200);
        assertThat(srPdf.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(new String(srPdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        HttpResponse<String> srCsv = get(spedDirector, "/discipline/seclusion-restraint/export.csv");
        assertThat(srCsv.statusCode()).isEqualTo(200);
        assertThat(srCsv.body()).contains("school_id,school_name,subgroup_category");

        // FERPA access log recorded the view.
        JdbcClient jdbc = JdbcClient.create(ds);
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() ->
                jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'viewed_student_discipline' AND user_id = ?")
                        .param(spedDirector).query(Integer.class).single() > 0);
    }

    private static void assertNoBannedWords(String html) {
        String lower = html.toLowerCase(Locale.ROOT);
        for (String w : BANNED_WORDS) {
            assertThat(lower).as("banned word: %s", w).doesNotContain(w.toLowerCase(Locale.ROOT));
        }
    }

    private HttpResponse<String> get(long userId, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "disc-w.test")
                .header("X-Test-User", Long.toString(userId))
                .GET().build();
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(long userId, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "disc-w.test")
                .header("X-Test-User", Long.toString(userId))
                .GET().build();
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> post(long userId, String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "disc-w.test")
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
        DisciplineDomainConfig.class,
        SeclusionRestraintDomainConfig.class,
        EnrollmentDomainConfig.class,
        DisciplineController.class,
        DisciplineBehaviorSettingsController.class,
        SeclusionRestraintController.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {
        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override public Optional<TenantDescriptor> findByHost(String h) { return "disc-w.test".equals(h) ? Optional.of(tenant) : Optional.empty(); }
                @Override public Optional<TenantDescriptor> findBySlug(String s) { return "disc-w".equals(s) ? Optional.of(tenant) : Optional.empty(); }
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
                                uid, "disc-w", "u" + uid + "@w.test", "User " + uid, AuthMethod.EMAIL_OTP, true, Instant.now())));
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
