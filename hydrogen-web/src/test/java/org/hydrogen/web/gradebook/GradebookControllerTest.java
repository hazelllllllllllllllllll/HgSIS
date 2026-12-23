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
import java.util.LinkedHashMap;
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
    private static long aideA;
    private static long clerkA;
    private static long staffA;
    private static long adminDistrict;

    private static long sectionA;
    private static long sectionHosted;
    private static long sectionB;
    private static long sectionC;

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
        aideA = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'aidea@gb.test', N'Aide A')");
        clerkA = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'clerka@gb.test', N'Clerk A')");
        staffA = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'staffa@gb.test', N'Staff A')");
        adminDistrict = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'distadm@gb.test', N'District Admin')");

        assignRole(teacherA, "teacher", schoolA);
        assignRole(teacherHost, "teacher", schoolCenter);
        assignRole(adminA, "school_admin", schoolA);
        assignRole(adminB, "school_admin", schoolB);
        assignRole(aideA, "teacher", schoolA);
        // V004 roles only: an attendance clerk (holds sections.view_any) and a counselor stand in for other staff.
        assignRole(clerkA, "attendance_clerk", schoolA);
        assignRole(staffA, "counselor", schoolA);
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                + "SELECT ?, id, NULL FROM dbo.roles WHERE role_key = N'district_admin'").param(adminDistrict).update();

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
        sectionC = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", " + schoolA + ", " + courseMath + ", N'03', N'210', 1)");

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(sectionA, teacherA).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(sectionHosted, teacherHost).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(sectionC, teacherA).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'aide', '2026-08-25', 1)")
                .params(sectionA, aideA).update();

        student1 = createStudent(schoolA, "W-1001", "Maya", "Rivera", "10");
        student2 = createStudent(schoolA, "W-1002", "Leo", "Chen", "10");

        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(student1, sectionA).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(student2, sectionA).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(student1, sectionHosted).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(student1, sectionC).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(student2, sectionC).update();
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

        // An assigned aide can GET (200, read-only) but cannot POST (403)
        HttpResponse<String> viewResp = get("/gradebook/sections/" + sectionA, aideA, null);
        assertThat(viewResp.statusCode()).isEqualTo(200);
        assertThat(viewResp.body()).contains("Read-only");
        assertThat(postForm("/gradebook/sections/" + sectionA + "/scores",
                Map.of("gradingPeriodId", Long.toString(periodQ1)), aideA).statusCode()).isEqualTo(403);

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
                .contains("/js/islands/gradebook_grid.js")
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
        assertThat(termMarkSync.unlockGradingPeriod(ds, adminDistrict, periodQ1, "Registrar unlock")).isTrue();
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
        HttpResponse<String> jsResp = get("/js/islands/gradebook_grid.js", null, null);
        assertThat(jsResp.statusCode()).isEqualTo(200);
        assertThat(jsResp.body())
                .contains("ArrowDown")
                .contains("X-CSRF-TOKEN")
                .doesNotContain("innerHTML")
                .doesNotContain("eval(")
                .doesNotContain("https://");
        assertNoBannedWords("gradebook_grid.js", jsResp.body());

        String gbSrc = Files.readString(Path.of("frontend/src/islands/gradebook-grid/shorthand.ts"))
                + "\n"
                + Files.readString(Path.of("frontend/src/islands/gradebook-grid/GradebookGridIsland.tsx"));
        assertThat(gbSrc)
                .contains("MAX_HISTORY = 50")
                .contains("ArrowDown")
                .contains("X-CSRF-TOKEN")
                .contains("handlePaste")
                .contains("fillDownFrom")
                .doesNotContain("http://")
                .doesNotContain("https://");
        assertNoBannedWords("GradebookGridIsland.tsx", gbSrc);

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

    // ---- M3-2 audit hardening ---------------------------------------------------------------------------

    @Test
    void gradebookIndexListsOnlyAccessibleSectionsWithHardenedHeaders() throws Exception {
        assertThat(get("/gradebook", null, null).statusCode()).isEqualTo(401);

        HttpResponse<String> teacher = get("/gradebook", teacherA, BLUR_COOKIE);
        assertThat(teacher.statusCode()).isEqualTo(200);
        assertThat(teacher.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(teacher.headers().allValues("Vary")).anyMatch(v -> v.contains("Cookie"));
        assertThat(teacher.body())
                .contains("href=\"/gradebook/sections/" + sectionA + "\"")
                .contains("href=\"/gradebook/sections/" + sectionC + "\"")
                .contains("Can edit")
                .doesNotContain("/gradebook/sections/" + sectionB + "\"")
                .doesNotContain("/gradebook/sections/" + sectionHosted + "\"")
                .doesNotContain("Rivera")
                .doesNotContain("onclick=");
        assertNoBannedWords("GET /gradebook", teacher.body());

        HttpResponse<String> host = get("/gradebook", teacherHost, null);
        assertThat(host.body()).contains("/gradebook/sections/" + sectionHosted + "\"")
                .doesNotContain("/gradebook/sections/" + sectionA + "\"");

        HttpResponse<String> aide = get("/gradebook", aideA, null);
        assertThat(aide.body()).contains("/gradebook/sections/" + sectionA + "\"").contains("Read-only").doesNotContain("Can edit");

        for (long outsider : new long[] {clerkA, staffA}) {
            HttpResponse<String> none = get("/gradebook", outsider, null);
            assertThat(none.statusCode()).isEqualTo(200);
            assertThat(none.body()).contains("not assigned to any class").doesNotContain("/gradebook/sections/");
        }
        Awaitility.await().atMost(Duration.ofSeconds(15)).until(() ->
                jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'viewed_gradebook_index' AND path = N'/gradebook'")
                        .query(Integer.class).single() > 0);
    }

    @Test
    void staffAttendanceClerkAndAideAreRefusedWritesAndOutsidersAreRefusedReads() throws Exception {
        String scores = "/gradebook/sections/" + sectionA + "/scores";
        for (long outsider : new long[] {staffA, clerkA}) {
            assertThat(get("/gradebook/sections/" + sectionA, outsider, null).statusCode()).isEqualTo(403);
            assertThat(postForm(scores, Map.of("gradingPeriodId", Long.toString(periodQ1)), outsider).statusCode())
                    .isEqualTo(403);
            assertThat(postJson(scores, "{\"gradingPeriodId\": " + periodQ1 + ", \"cells\": []}", outsider).statusCode())
                    .isEqualTo(403);
        }
        // The aide reads but never writes: scores, categories, assignments, and term marks are all refused.
        HttpResponse<String> view = get("/gradebook/sections/" + sectionA, aideA, null);
        assertThat(view.statusCode()).isEqualTo(200);
        assertThat(view.body()).contains("Read-only").doesNotContain("New Assignment").doesNotContain("[updatedAt]");
        assertThat(postForm(scores, Map.of("gradingPeriodId", Long.toString(periodQ1)), aideA).statusCode()).isEqualTo(403);
        assertThat(postJson(scores, "{\"gradingPeriodId\": " + periodQ1 + ", \"cells\": []}", aideA).statusCode()).isEqualTo(403);
        assertThat(postForm("/gradebook/sections/" + sectionA + "/categories",
                Map.of("name", "Sneaky", "weightPercent", "10"), aideA).statusCode()).isEqualTo(403);
        assertThat(postForm("/gradebook/sections/" + sectionA + "/assignments",
                Map.of("gradingPeriodId", Long.toString(periodQ1), "title", "Sneaky", "pointsPossible", "5"), aideA).statusCode())
                .isEqualTo(403);
        assertThat(postForm("/gradebook/sections/" + sectionA + "/sync-term-marks",
                Map.of("gradingPeriodId", Long.toString(periodQ1), "mode", "submit"), aideA).statusCode()).isEqualTo(403);
    }

    @Test
    void hostileInputsAreRejectedQuicklyAndCleanlyNeverAsServerErrors() throws Exception {
        String base = "/gradebook/sections/" + sectionC;
        // Assignment / category forms: 0.001 rounds to 0.00, exponents and 40k strings are refused with 422.
        for (String points : List.of("0.001", "0", "1e20000000", "1e-20000000", "9".repeat(40_000))) {
            HttpResponse<String> r = postForm(base + "/assignments", Map.of(
                    "gradingPeriodId", Long.toString(periodQ1), "title", "Bad points", "pointsPossible", points), teacherA);
            assertThat(r.statusCode()).as("points " + points.length() + " chars").isEqualTo(422);
        }
        for (String weight : List.of("1e20000000", "1e-20000000", "9".repeat(40_000))) {
            HttpResponse<String> r = postForm(base + "/categories", Map.of(
                    "gradingPeriodId", Long.toString(periodQ1), "name", "Bad weight", "weightPercent", weight), teacherA);
            assertThat(r.statusCode()).as("weight " + weight.length() + " chars").isEqualTo(422);
        }
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.assignments WHERE section_id = ? AND title = N'Bad points'")
                .param(sectionC).query(Integer.class).single()).isZero();

        assertThat(postForm(base + "/assignments", Map.of("gradingPeriodId", Long.toString(periodQ1),
                "title", "Hostile Quiz", "pointsPossible", "10"), teacherA).statusCode()).isEqualTo(303);
        long asgn = assignmentId(sectionC, "Hostile Quiz");

        // JSON cells: scientific notation and a 40k late string are 422, not a hang or a 500.
        for (String input : List.of("1e20000000", "1e-20000000", "L " + "9".repeat(40_000), "1".repeat(40_000) + "L")) {
            HttpResponse<String> r = postJson(base + "/scores", """
                    {"gradingPeriodId": %d, "cells": [{"studentId": %d, "assignmentId": %d, "input": "%s"}]}
                    """.formatted(periodQ1, student1, asgn, input), teacherA);
            assertThat(r.statusCode()).as("input of " + input.length() + " chars").isEqualTo(422);
            assertThat(JSON.readTree(r.body()).path("ok").asBoolean()).isFalse();
        }
        // Invalid or overflowing ids are a 400, not an uncaught NumberFormatException.
        for (String bad : List.of("99999999999999999999", "1e30", "\"abc\"", "-1", "0", "1.5", "null", "true")) {
            HttpResponse<String> r = postJson(base + "/scores", """
                    {"gradingPeriodId": %d, "cells": [{"studentId": %s, "assignmentId": %d, "input": "5"}]}
                    """.formatted(periodQ1, bad, asgn), teacherA);
            assertThat(r.statusCode()).as("studentId " + bad).isEqualTo(400);
        }
        assertThat(postJson(base + "/scores", "{\"gradingPeriodId\": 99999999999999999999, \"cells\": []}", teacherA)
                .statusCode()).isEqualTo(400);
        assertThat(postJson(base + "/scores", "{\"gradingPeriodId\": " + periodQ1 + ", \"cells\": \"nope\"}", teacherA)
                .statusCode()).isEqualTo(400);
        assertThat(postJson(base + "/scores", "[1,2]", teacherA).statusCode()).isEqualTo(400);
        assertThat(postJson(base + "/scores", "{\"gradingPeriodId\": " + periodQ1 + ", \"cells\": [{\"studentId\": "
                + student1 + ", \"assignmentId\": " + asgn + ", \"expectedUpdatedAt\": \"yesterday\"}]}", teacherA)
                .statusCode()).isEqualTo(400);
        // Oversized form ids no longer parse as longs.
        assertThat(postForm(base + "/scores", Map.of("gradingPeriodId", Long.toString(periodQ1),
                "scores[99999999999999999999][" + asgn + "][value]", "5"), teacherA).statusCode()).isEqualTo(303);

        // Body size cap (512 KB) and cell cap (2,000).
        HttpResponse<String> huge = postJson(base + "/scores", """
                {"gradingPeriodId": %d, "cells": [{"studentId": %d, "assignmentId": %d, "input": "5", "comment": "%s"}]}
                """.formatted(periodQ1, student1, asgn, "x".repeat(600_000)), teacherA);
        assertThat(huge.statusCode()).isEqualTo(413);
        StringBuilder many = new StringBuilder("{\"gradingPeriodId\": " + periodQ1 + ", \"cells\": [");
        for (int i = 0; i < 2001; i++) {
            many.append(i == 0 ? "" : ",").append("{\"studentId\":").append(student1).append(",\"assignmentId\":")
                    .append(asgn + i).append(",\"input\":\"1\"}");
        }
        many.append("]}");
        assertThat(postJson(base + "/scores", many.toString(), teacherA).statusCode()).isEqualTo(413);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.gradebook_scores WHERE assignment_id = ?").param(asgn)
                .query(Integer.class).single()).isZero();
    }

    @Test
    void jsonBatchReturnsEveryCellAndStaleOrWipingWritesConflict() throws Exception {
        String base = "/gradebook/sections/" + sectionC;
        assertThat(postForm(base + "/assignments", Map.of("gradingPeriodId", Long.toString(periodQ1),
                "title", "Round Trip", "pointsPossible", "100"), teacherA).statusCode()).isEqualTo(303);
        long asgn = assignmentId(sectionC, "Round Trip");

        JsonNode first = JSON.readTree(postJson(base + "/scores", cellsJson(
                cell(student1, asgn, "85", "\"expectedUpdatedAt\": null")), teacherA).body());
        assertThat(first.path("ok").asBoolean()).isTrue();
        assertThat(first.path("savedCount").asInt()).isEqualTo(1);
        JsonNode firstCell = first.path("cells").get(0);
        assertThat(firstCell.path("display").asString()).isEqualTo("85");
        String stamp = firstCell.path("updatedAt").asString();
        assertThat(stamp).endsWith("Z");

        // 85.0 over 85 is unchanged, and the response still reports the cell (value + stamp) plus the empty one.
        HttpResponse<String> again = postJson(base + "/scores", cellsJson(
                cell(student1, asgn, "85.0", "\"expectedUpdatedAt\": \"" + stamp + "\""),
                cell(student2, asgn, "", "\"expectedUpdatedAt\": null")), teacherA);
        assertThat(again.statusCode()).isEqualTo(200);
        JsonNode parsed = JSON.readTree(again.body());
        assertThat(parsed.path("savedCount").asInt()).isZero();
        assertThat(parsed.path("unchangedCount").asInt()).isEqualTo(2);
        assertThat(parsed.path("cells")).hasSize(2);
        assertThat(parsed.path("cells").get(0).path("display").asString()).isEqualTo("85");
        assertThat(parsed.path("cells").get(0).path("updatedAt").asString()).isEqualTo(stamp);
        assertThat(parsed.path("cells").get(1).path("display").asString()).isEmpty();
        assertThat(parsed.path("cells").get(1).path("updatedAt").isNull()).isTrue();

        // "expectedUpdatedAt": null means the cell was blank on screen; a row now exists, so this is a 409 (no wipe/overwrite).
        HttpResponse<String> blindInsert = postJson(base + "/scores", cellsJson(
                cell(student1, asgn, "50", "\"expectedUpdatedAt\": null")), teacherA);
        assertThat(blindInsert.statusCode()).isEqualTo(409);
        HttpResponse<String> blankWipe = postJson(base + "/scores", cellsJson(
                cell(student1, asgn, "", "\"expectedUpdatedAt\": null")), teacherA);
        assertThat(blankWipe.statusCode()).isEqualTo(409);
        // A stale stamp conflicts; the stored value is unchanged.
        HttpResponse<String> stale = postJson(base + "/scores", cellsJson(
                cell(student1, asgn, "10", "\"expectedUpdatedAt\": \"2020-01-01T00:00:00Z\"")), teacherA);
        assertThat(stale.statusCode()).isEqualTo(409);
        assertThat(jdbc.sql("SELECT raw_score FROM dbo.gradebook_scores WHERE assignment_id = ? AND student_id = ?")
                .params(asgn, student1).query(java.math.BigDecimal.class).single()).isEqualByComparingTo("85.00");

        // Clearing with the right stamp deletes and reports an explicit empty cell.
        JsonNode cleared = JSON.readTree(postJson(base + "/scores", cellsJson(
                cell(student1, asgn, "", "\"expectedUpdatedAt\": \"" + stamp + "\"")), teacherA).body());
        assertThat(cleared.path("deletedCount").asInt()).isEqualTo(1);
        assertThat(cleared.path("cells").get(0).path("display").asString()).isEmpty();
        assertThat(cleared.path("cells").get(0).path("updatedAt").isNull()).isTrue();

        // The grid island adopts the server's value and stamp and never blanks a cell it did not hear about.
        String gbIslandSrc = Files.readString(Path.of("frontend/src/islands/gradebook-grid/shorthand.ts"))
                + "\n"
                + Files.readString(Path.of("frontend/src/islands/gradebook-grid/GradebookGridIsland.tsx"));
        assertThat(gbIslandSrc)
                .doesNotContain("input.setAttribute('data-updated-at', '');")
                .doesNotContain("(.+?)")
                .contains("lateRemainder")
                .contains("never blank");
    }

    @Test
    void noJsFormCarriesVersionStampsAndRefusesToWipeConcurrentEdits() throws Exception {
        String base = "/gradebook/sections/" + sectionC;
        assertThat(postForm(base + "/assignments", Map.of("gradingPeriodId", Long.toString(periodQ1),
                "title", "Form Quiz", "pointsPossible", "50"), teacherA).statusCode()).isEqualTo(303);
        long asgn = assignmentId(sectionC, "Form Quiz");
        String cellS1 = "scores[" + student1 + "][" + asgn + "]";
        String cellS2 = "scores[" + student2 + "][" + asgn + "]";

        // Page renders a version stamp field for every editable cell (blank for cells with no score yet).
        HttpResponse<String> page = get(base + "?gradingPeriodId=" + periodQ1, teacherA, null);
        assertThat(page.body()).contains("name=\"" + cellS1 + "[updatedAt]\"").contains("name=\"" + cellS2 + "[updatedAt]\"");

        // Teacher A opens the page (both cells blank) while another session scores student 2.
        assertThat(postJson(base + "/scores", cellsJson(cell(student2, asgn, "7", "\"expectedUpdatedAt\": null")), teacherA)
                .statusCode()).isEqualTo(200);

        // A stale blank cell (stamp "") must not delete the new score; the whole form is refused.
        Map<String, String> staleBlank = new LinkedHashMap<>();
        staleBlank.put("gradingPeriodId", Long.toString(periodQ1));
        staleBlank.put(cellS1 + "[value]", "40");
        staleBlank.put(cellS1 + "[updatedAt]", "");
        staleBlank.put(cellS2 + "[value]", "");
        staleBlank.put(cellS2 + "[updatedAt]", "");
        HttpResponse<String> refused = postForm(base + "/scores", staleBlank, teacherA);
        assertThat(refused.statusCode()).isEqualTo(409);
        assertThat(jdbc.sql("SELECT raw_score FROM dbo.gradebook_scores WHERE assignment_id = ? AND student_id = ?")
                .params(asgn, student2).query(java.math.BigDecimal.class).single()).isEqualByComparingTo("7.00");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.gradebook_scores WHERE assignment_id = ? AND student_id = ?")
                .params(asgn, student1).query(Integer.class).single()).as("batch rolled back").isZero();

        // An unreadable stamp is a 400; a fresh page's stamps let the same edit through.
        Map<String, String> garbled = new LinkedHashMap<>(staleBlank);
        garbled.put(cellS1 + "[updatedAt]", "garbage");
        assertThat(postForm(base + "/scores", garbled, teacherA).statusCode()).isEqualTo(400);

        HttpResponse<String> fresh = get(base + "?gradingPeriodId=" + periodQ1, teacherA, null);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "name=\"" + java.util.regex.Pattern.quote(cellS2) + "\\[updatedAt\\]\"\\s+value=\"([^\"]*)\"").matcher(fresh.body());
        assertThat(m.find()).isTrue();
        String s2Stamp = m.group(1);
        assertThat(s2Stamp).isNotBlank();
        Map<String, String> good = new LinkedHashMap<>();
        good.put("gradingPeriodId", Long.toString(periodQ1));
        good.put(cellS1 + "[value]", "40");
        good.put(cellS1 + "[updatedAt]", "");
        good.put(cellS2 + "[value]", "8");
        good.put(cellS2 + "[updatedAt]", s2Stamp);
        assertThat(postForm(base + "/scores", good, teacherA).statusCode()).isEqualTo(303);
        assertThat(jdbc.sql("SELECT raw_score FROM dbo.gradebook_scores WHERE assignment_id = ? AND student_id = ?")
                .params(asgn, student2).query(java.math.BigDecimal.class).single()).isEqualByComparingTo("8.00");
    }

    @Test
    void everyVisibleStudentNameIsCoveredByPrivacyBlur() throws Exception {
        for (String tab : List.of("scores", "marks")) {
            HttpResponse<String> resp = get("/gradebook/sections/" + sectionA + "?gradingPeriodId=" + periodQ1 + "&tab=" + tab,
                    teacherA, BLUR_COOKIE);
            assertThat(resp.statusCode()).isEqualTo(200);
            // aria-label is spoken, not shown; every rendered occurrence of a name must sit inside a data-pii-blur element.
            String visible = resp.body().replaceAll("aria-label=\"[^\"]*\"", "");
            for (String name : List.of("Rivera, Maya", "Chen, Leo")) {
                long all = java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(name)).matcher(visible).results().count();
                long blurred = java.util.regex.Pattern.compile("data-pii-blur[^>]*>" + java.util.regex.Pattern.quote(name))
                        .matcher(visible).results().count();
                assertThat(all).as(tab + " " + name).isPositive();
                assertThat(blurred).as(tab + " " + name + " blurred").isEqualTo(all);
            }
        }
    }

    private static long assignmentId(long section, String title) {
        return jdbc.sql("SELECT id FROM dbo.assignments WHERE section_id = ? AND title = ?")
                .params(section, title).query(Long.class).single();
    }

    private static String cell(long student, long assignment, String input, String extra) {
        return "{\"studentId\": " + student + ", \"assignmentId\": " + assignment + ", \"input\": \"" + input + "\""
                + (extra == null || extra.isBlank() ? "" : ", " + extra) + "}";
    }

    private static String cellsJson(String... cells) {
        return "{\"gradingPeriodId\": " + periodQ1 + ", \"cells\": [" + String.join(",", cells) + "]}";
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
