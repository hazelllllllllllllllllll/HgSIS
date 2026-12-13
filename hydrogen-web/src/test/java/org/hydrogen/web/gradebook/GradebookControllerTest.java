package org.hydrogen.web.gradebook;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.grading.gradebook.GradebookDomainConfig;
import org.hydrogen.domain.grading.gradebook.TermMarkSyncService;
import org.hydrogen.domain.roles.StudentScopeService;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end Spring MVC + JTE + real SQL Server ({@link SharedSqlServer}) tests for {@link GradebookController}:
 * route audit sweep, auth/cross-school 403, host-teacher hosted-section grading without home profile links,
 * Privacy Blur + no-store headers, categories/assignments/scores form & JSON batch saves, optimistic conflict 409,
 * staged term-mark sync + posted lock 409 refusal + unlock, static JS/CSS verification, and copy hygiene.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = GradebookControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=false", "spring.main.banner-mode=off"})
class GradebookControllerTest {

    private static final String HOST = "gb-web.test";
    private static final String BLUR_COOKIE = "hydrogen_privacy_blur=1";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static TenantPoolManager testPools;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;

    private static long schoolA;
    private static long schoolB;
    private static long schoolCenter;
    private static long schoolYear;
    private static long periodQ1;

    private static long teacherA;
    private static long teacherHost;
    private static long adminB;
    private static long adminA;
    private static long viewerA;

    private static long sectionA;
    private static long sectionHosted;
    private static long sectionB;

    private static long student1;
    private static long student2;

    @Value("${local.server.port}")
    int port;

    @Autowired
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    TermMarkSyncService termMarkSync;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("gb_web");
        new HydrogenMigrator().migrateAllDistricts(List.of(district()), 1);
        ds = new DriverManagerDataSource(jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        long distId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'gb-web', N'Gradebook Web District')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Canton High')");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Salem High')");
        schoolCenter = insert("INSERT INTO dbo.schools (district_id, name, entity_type) VALUES ("
                + distId + ", N'Ford Career Center', N'unique_education_provider')");

        schoolYear = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        long termS1 = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current) "
                + "VALUES (" + schoolYear + ", N'Semester 1', '2026-09-01', '2027-01-20', N'S1', 1)");
        periodQ1 = insert("INSERT INTO dbo.grading_periods (school_year_id, term_id, code, name, starts_on, ends_on) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", N'Q1', N'Quarter 1', '2026-09-01', '2026-11-06')");

        teacherA = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'ta@gb.test', N'Ms. Teacher A')");
        teacherHost = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'thost@gb.test', N'Mr. Host Teacher')");
        adminA = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'adma@gb.test', N'Admin A')");
        adminB = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'admb@gb.test', N'Admin B')");
        viewerA = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'viewa@gb.test', N'Viewer A')");

        assignRole(teacherA, "teacher", schoolA);
        assignRole(teacherHost, "teacher", schoolCenter);
        assignRole(adminA, "school_admin", schoolA);
        assignRole(adminB, "school_admin", schoolB);

        jdbc.sql("INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order) "
                + "VALUES (N'gradebook.view', N'Classes', N'View gradebook', N'Read-only view', 0, N'', 91)").update();
        long viewerRoleId = insert("INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by) "
                + "VALUES (N'gb_viewer', N'Gradebook Viewer', 0, N'none', N'either', N'school_admins')");
        jdbc.sql("INSERT INTO dbo.role_permissions (role_id, permission_key) VALUES (?, N'gradebook.view')")
                .param(viewerRoleId).update();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) VALUES (?, ?, ?)")
                .params(viewerA, viewerRoleId, schoolA).update();

        long courseMath = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + distId + ", " + schoolA + ", N'ALG1', N'Algebra 1', 1.00)");
        long courseCte = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + distId + ", " + schoolA + ", N'ROBOT', N'Robotics Lab', 1.00)");
        long courseArt = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + distId + ", " + schoolB + ", N'ART1', N'Studio Art', 1.00)");

        sectionA = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", " + schoolA + ", " + courseMath + ", N'01', N'204', 1)");
        sectionHosted = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, host_school_id, course_id, section_number, room, active) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", " + schoolA + ", " + schoolCenter + ", " + courseCte + ", N'CTE1', N'Lab B', 1)");
        sectionB = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, active) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", " + schoolB + ", " + courseArt + ", N'01', 1)");

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(sectionA, teacherA).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(sectionHosted, teacherHost).update();

        student1 = createStudent(schoolA, "W-1001", "Maya", "Rivera", "10");
        student2 = createStudent(schoolA, "W-1002", "Leo", "Chen", "10");

        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(student1, sectionA).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(student2, sectionA).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(student1, sectionHosted).update();
    }

    @AfterAll
    static void dropDb() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void everyGradebookRoutePassesFerpaAccessLogRouteSweep() {
        assertThat(AccessLogRouteSweep.protectedHandlerCount(handlerMapping)).isGreaterThanOrEqualTo(5);
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
    }

    @Test
    void enforcesAuthCrossSchoolDenialReadOnlyViewNoStoreHeadersAndPrivacyBlur() throws Exception {
        // Unauthenticated -> 401
        assertThat(get("/gradebook/sections/" + sectionA, null, null).statusCode()).isEqualTo(401);

        // Cross-school denial -> 403
        assertThat(get("/gradebook/sections/" + sectionB, teacherA, null).statusCode()).isEqualTo(403);
        assertThat(get("/gradebook/sections/" + sectionA, adminB, null).statusCode()).isEqualTo(403);
        assertThat(postForm("/gradebook/sections/" + sectionA + "/categories",
                Map.of("name", "Hack", "weightPercent", "50", "dropLowest", "0"), adminB).statusCode()).isEqualTo(403);

        // Read-only viewer can GET (200) but cannot POST (403)
        HttpResponse<String> viewResp = get("/gradebook/sections/" + sectionA, viewerA, null);
        assertThat(viewResp.statusCode()).isEqualTo(200);
        assertThat(viewResp.body()).contains("Read-only");
        assertThat(postForm("/gradebook/sections/" + sectionA + "/scores",
                Map.of("gradingPeriodId", Long.toString(periodQ1)), viewerA).statusCode()).isEqualTo(403);

        // Assigned teacher GET with Privacy Blur + strict no-store headers + CSP-safe markup
        HttpResponse<String> blurredResp = get("/gradebook/sections/" + sectionA, teacherA, BLUR_COOKIE);
        assertThat(blurredResp.statusCode()).isEqualTo(200);
        assertThat(blurredResp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(blurredResp.headers().firstValue("Vary")).hasValue("Cookie");
        String html = blurredResp.body();
        assertThat(html)
                .contains("is-privacy-blurred")
                .contains("data-pii-blur")
                .contains("Rivera, Maya")
                .contains("/js/gradebook_grid.js")
                .contains("/css/gradebook.css")
                .doesNotContain("onclick=")
                .doesNotContain("style=");
        assertThat(html.indexOf("is-privacy-blurred")).isLessThan(html.indexOf("<script"));
        assertNoBannedWords("GET /gradebook/sections", html);

        // FERPA access log records viewed_gradebook
        Awaitility.await().atMost(Duration.ofSeconds(15)).until(() ->
                jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'viewed_gradebook' AND path = ?")
                        .param("/gradebook/sections/" + sectionA).query(Integer.class).single() > 0);
    }

    @Test
    void hostTeacherGradesHostedSectionWithoutProfileLinks() throws Exception {
        HttpResponse<String> resp = get("/gradebook/sections/" + sectionHosted, teacherHost, null);
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body())
                .contains("Robotics Lab")
                .contains("Ford Career Center")
                .contains("Rivera, Maya")
                // Host teacher does NOT have home-school student profile scope -> no /students/<id> profile link!
                .doesNotContain("href=\"/students/" + student1 + "\"");

        // Host teacher can create an assignment and save a score on their hosted section
        HttpResponse<String> asgnResp = postForm("/gradebook/sections/" + sectionHosted + "/assignments", Map.of(
                "gradingPeriodId", Long.toString(periodQ1),
                "title", "Safety Quiz",
                "pointsPossible", "20",
                "publishedToPortal", "true"), teacherHost);
        assertThat(asgnResp.statusCode()).isEqualTo(303);

        long asgnId = jdbc.sql("SELECT id FROM dbo.assignments WHERE section_id = ? AND title = N'Safety Quiz'")
                .param(sectionHosted).query(Long.class).single();

        HttpResponse<String> scoreResp = postForm("/gradebook/sections/" + sectionHosted + "/scores", Map.of(
                "gradingPeriodId", Long.toString(periodQ1),
                "scores[" + student1 + "][" + asgnId + "][value]", "19"), teacherHost);
        assertThat(scoreResp.statusCode()).isEqualTo(303);

        // Confirm host teacher is STILL forbidden from home school's sectionA!
        assertThat(get("/gradebook/sections/" + sectionA, teacherHost, null).statusCode()).isEqualTo(403);
    }

    @Test
    void fullGradebookWorkflowCategoriesAssignmentsJsonScoresAndPostedTermMarkLock() throws Exception {
        // 1. Add category via POST /categories
        HttpResponse<String> catResp = postForm("/gradebook/sections/" + sectionA + "/categories", Map.of(
                "gradingPeriodId", Long.toString(periodQ1),
                "name", "Assessments",
                "weightPercent", "100",
                "dropLowest", "0"), teacherA);
        assertThat(catResp.statusCode()).isEqualTo(303);
        long catId = jdbc.sql("SELECT id FROM dbo.assignment_categories WHERE section_id = ? AND name = N'Assessments'")
                .param(sectionA).query(Long.class).single();

        // 2. Add assignment via POST /assignments
        HttpResponse<String> asgnResp = postForm("/gradebook/sections/" + sectionA + "/assignments", Map.of(
                "gradingPeriodId", Long.toString(periodQ1),
                "categoryId", Long.toString(catId),
                "title", "Chapter 1 Test",
                "pointsPossible", "50",
                "dueDate", "2026-10-05",
                "publishedToPortal", "true"), teacherA);
        assertThat(asgnResp.statusCode()).isEqualTo(303);
        long asgnId = jdbc.sql("SELECT id FROM dbo.assignments WHERE section_id = ? AND title = N'Chapter 1 Test'")
                .param(sectionA).query(Long.class).single();

        // 3. Save scores via JSON optimistic batch endpoint (percentage + shorthand)
        String jsonBody = """
                {
                  "gradingPeriodId": %d,
                  "cells": [
                    {"studentId": %d, "assignmentId": %d, "input": "94%%"},
                    {"studentId": %d, "assignmentId": %d, "input": "M"}
                  ]
                }
                """.formatted(periodQ1, student1, asgnId, student2, asgnId);
        HttpResponse<String> jsonResp = postJson("/gradebook/sections/" + sectionA + "/scores", jsonBody, teacherA);
        assertThat(jsonResp.statusCode()).isEqualTo(200);
        JsonNode parsed = JSON.readTree(jsonResp.body());
        assertThat(parsed.path("ok").asBoolean()).isTrue();
        assertThat(parsed.path("savedCount").asInt()).isEqualTo(2);
        assertThat(parsed.path("grades").path(Long.toString(student1)).path("letterGrade").asString()).isEqualTo("A");
        assertThat(parsed.path("grades").path(Long.toString(student2)).path("letterGrade").asString()).isEqualTo("E");

        // Optimistic concurrency conflict returns 409 JSON
        String staleJson = """
                {
                  "gradingPeriodId": %d,
                  "cells": [
                    {"studentId": %d, "assignmentId": %d, "input": "10", "expectedUpdatedAt": "2020-01-01T00:00:00Z"}
                  ]
                }
                """.formatted(periodQ1, student1, asgnId);
        HttpResponse<String> conflictResp = postJson("/gradebook/sections/" + sectionA + "/scores", staleJson, teacherA);
        assertThat(conflictResp.statusCode()).isEqualTo(409);
        assertThat(JSON.readTree(conflictResp.body()).path("conflict").asBoolean()).isTrue();

        // 4. Sync draft term marks -> 303
        HttpResponse<String> draftResp = postForm("/gradebook/sections/" + sectionA + "/sync-term-marks", Map.of(
                "gradingPeriodId", Long.toString(periodQ1),
                "mode", "draft"), teacherA);
        assertThat(draftResp.statusCode()).isEqualTo(303);

        // 5. Submit / post term marks -> 303
        HttpResponse<String> submitResp = postForm("/gradebook/sections/" + sectionA + "/sync-term-marks", Map.of(
                "gradingPeriodId", Long.toString(periodQ1),
                "mode", "submit"), teacherA);
        assertThat(submitResp.statusCode()).isEqualTo(303);

        // 6. Attempt second sync once posted -> 409 Conflict (refused overwrite!)
        HttpResponse<String> lockedResp = postForm("/gradebook/sections/" + sectionA + "/sync-term-marks", Map.of(
                "gradingPeriodId", Long.toString(periodQ1),
                "mode", "draft"), teacherA);
        assertThat(lockedResp.statusCode()).isEqualTo(409);
        assertThat(lockedResp.body()).contains("posted term mark");

        // 7. Unlock period -> sync succeeds again!
        assertThat(termMarkSync.unlockGradingPeriod(ds, adminA, periodQ1, "Registrar unlock")).isTrue();
        HttpResponse<String> unlockedResp = postForm("/gradebook/sections/" + sectionA + "/sync-term-marks", Map.of(
                "gradingPeriodId", Long.toString(periodQ1),
                "mode", "submit"), teacherA);
        assertThat(unlockedResp.statusCode()).isEqualTo(303);

        // Check all three tabs render cleanly with zero banned words
        for (String tab : List.of("scores", "categories", "marks")) {
            HttpResponse<String> tabResp = get(
                    "/gradebook/sections/" + sectionA + "?gradingPeriodId=" + periodQ1 + "&tab=" + tab,
                    teacherA, null);
            assertThat(tabResp.statusCode()).isEqualTo(200);
            assertNoBannedWords("GET tab=" + tab, tabResp.body());
        }
    }

    @Test
    void staticAssetsAndTemplatesAreServedAndCleanOfBannedWordsAndExternalUrls() throws Exception {
        HttpResponse<String> jsResp = get("/js/gradebook_grid.js", null, null);
        assertThat(jsResp.statusCode()).isEqualTo(200);
        assertThat(jsResp.body())
                .contains("MAX_HISTORY = 50")
                .contains("ArrowDown")
                .contains("X-CSRF-TOKEN")
                .contains("handlePaste")
                .contains("fillDownFrom")
                .doesNotContain("http://")
                .doesNotContain("https://");
        assertNoBannedWords("gradebook_grid.js", jsResp.body());

        HttpResponse<String> cssResp = get("/css/gradebook.css", null, null);
        assertThat(cssResp.statusCode()).isEqualTo(200);
        assertThat(cssResp.body())
                .contains("--ui-")
                .contains("min-height: 44px")
                .doesNotContain("http://")
                .doesNotContain("https://");
        assertNoBannedWords("gradebook.css", cssResp.body());

        String template = Files.readString(Path.of("src/main/jte/gradebook/section.jte"));
        assertNoBannedWords("section.jte", template);
    }

    private static void assertNoBannedWords(String where, String content) {
        String lower = content.toLowerCase(Locale.ROOT);
        List<String> hits = new ArrayList<>();
        for (String word : BANNED_WORDS) {
            if (lower.contains(word.toLowerCase(Locale.ROOT))) {
                hits.add(where + " contains \"" + word + "\"");
            }
        }
        assertThat(hits).as("banned words in " + where).isEmpty();
    }

    private HttpResponse<String> get(String path, Long userId, String cookie) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("Accept", "text/html");
        if (userId != null) {
            req.header("X-Test-User", Long.toString(userId));
        }
        if (cookie != null) {
            req.header("Cookie", cookie);
        }
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postForm(String path, Map<String, String> params, Long userId) throws Exception {
        StringBuilder body = new StringBuilder();
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (!body.isEmpty()) {
                body.append('&');
            }
            body.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("Accept", "text/html")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (userId != null) {
            req.header("X-Test-User", Long.toString(userId));
        }
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(String path, String json, Long userId) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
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

    private static long createStudent(long schoolId, String sisId, String first, String last, String grade) {
        long sid = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) VALUES ("
                + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last + "', N'" + grade + "', N'active')");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte) "
                + "VALUES (?, ?, ?, ?, '2026-08-25', N'active', 1, N'home', 1.00)")
                .params(sid, schoolId, schoolYear, grade).update();
        return sid;
    }

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "gb-web", "Gradebook Web District", Set.of(HOST), jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        GradebookDomainConfig.class,
        StudentScopeService.class,
        GradebookWeb.class,
        GradebookController.class,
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

        @Bean(GradebookDomainConfig.CLOCK_BEAN)
        Clock gradebookClock() {
            return Clock.fixed(Instant.parse("2026-10-01T12:00:00Z"), ZoneOffset.UTC);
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
