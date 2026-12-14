package org.hydrogen;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Full-application boot test for the whole M3 to M5 build (gradebook, transcripts, portals/API, Data Workspace, Ask AI,
 * reports, custom fields, outreach and Special Ed) on the real {@link HydrogenApplication}, against
 * {@link SharedSqlServer}, across District A and District B.
 *
 * <p>It proves, end to end: all nine left-rail modules are live links; each module's root route answers {@code 200}
 * for the roles that may use it and {@code 403} for the ones that may not; Ask AI is unavailable with the provider
 * JAR physically absent; transcripts and Special Ed honour the host-school boundary; the Data Workspace runs real
 * SQL as {@code sis_query} scoped to the person's schools; the demo seed is idempotent; and sign-in works on the
 * first click even while the sign-in page's own fetches are still in flight.
 */
@ActiveProfiles("conformance")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = HydrogenApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.main.banner-mode=off",
            "hydrogen.worker.scheduler.polling-interval-ms=60000"
        })
class M3ToM5BootIntegrationTest {

    private static final String HOST_A = "district-a.localtest.me";
    private static final String HOST_B = "district-b.localtest.me";

    /** The nine left-rail modules and the root route each one opens. */
    private static final Map<String, String> MODULE_ROOTS = orderedMap(
            "Home", "/home",
            "Students", "/students",
            "Attendance", "/attendance/clerk",
            "Gradebook", "/gradebook",
            "Scheduling", "/scheduling",
            "Special Ed", "/sped",
            "Outreach", "/outreach",
            "Data", "/data",
            "Roles", "/district/roles");

    private static String dbPrefix;
    private static DevSeedRunner seededRunner;
    private static TenantPoolManager appPools;

    @Value("${local.server.port}")
    int port;

    @Autowired
    void captureLifecycleBeans(DevSeedRunner runner, TenantPoolManager pools) {
        seededRunner = runner;
        appPools = pools;
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        if (dbPrefix == null) {
            dbPrefix = SharedSqlServer.uniqueIdentifier("m3m5boot") + "_";
        }
        registry.add("HYDROGEN_SQL_URL", SharedSqlServer::serverJdbcUrl);
        registry.add("HYDROGEN_SQL_USER", SharedSqlServer::username);
        registry.add("HYDROGEN_SQL_PASSWORD", SharedSqlServer::password);
        registry.add("hydrogen.conformance.db-prefix", () -> dbPrefix);
        registry.add("hydrogen.conformance.seed-count", () -> "0");
    }

    @BeforeAll
    static void ensureSqlServerReady() {
        SharedSqlServer.serverJdbcUrl();
    }

    @AfterAll
    static void dropPrefixedDatabases() {
        if (appPools != null) {
            appPools.close();
            appPools = null;
        }
        if (seededRunner != null) {
            seededRunner.close();
            seededRunner = null;
        }
        if (dbPrefix != null) {
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + DevSeedRunner.CONTROL_DB);
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + DevSeedRunner.OPS_DB);
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + "district_a");
            SharedSqlServer.dropDatabaseQuietly(dbPrefix + "district_b");
        }
    }

    // ---- shell: all nine modules are live links, and each root enforces who may open it -----------------------

    @Test
    void allNineModulesAreLiveLinksAndEachRootAnswers200ForItsRolesAnd403ForTheOthers() throws Exception {
        Map<String, Integer> expectedAdmin = expectations(200, 200, 200, 200, 200, 200, 200, 200, 200);
        // Home, Students and Gradebook list whatever the person can reach, so they never refuse anyone who is signed in.
        Map<String, Integer> expectedRegistrar = expectations(200, 200, 200, 200, 200, 403, 200, 200, 403);
        Map<String, Integer> expectedClerk = expectations(200, 200, 200, 200, 403, 403, 200, 200, 403);
        Map<String, Integer> expectedTeacher = expectations(200, 200, 403, 200, 403, 403, 403, 403, 403);
        Map<String, Integer> expectedStaff = expectations(200, 200, 403, 200, 403, 403, 403, 403, 403);

        for (var persona : new Persona[] {
            new Persona("admin@a.test", expectedAdmin),
            new Persona("registrar.a@a.test", expectedRegistrar),
            new Persona("clerk.a@a.test", expectedClerk),
            new Persona("teacher.a@a.test", expectedTeacher),
            new Persona("staff.a@a.test", expectedStaff)
        }) {
            BootTestBrowser browser = new BootTestBrowser(port, HOST_A);
            browser.quickSignIn(persona.email());

            HttpResponse<String> home = browser.get("/home");
            assertThat(home.statusCode()).as("GET /home for %s", persona.email()).isEqualTo(200);
            for (var module : MODULE_ROOTS.entrySet()) {
                if ("admin@a.test".equals(persona.email())) {
                    assertThat(home.body())
                            .as("%s must see %s as a live link", persona.email(), module.getKey())
                            .contains("href=\"" + module.getValue() + "\"");
                } else if (persona.expected().get(module.getKey()) == 403) {
                    assertThat(home.body())
                            .as("%s must not see unauthorized module %s in shell navigation", persona.email(), module.getKey())
                            .doesNotContain("href=\"" + module.getValue() + "\"");
                }
            }
            assertThat(home.body())
                    .as("%s must always have live Home navigation", persona.email())
                    .contains("href=\"/home\"");
            assertThat(home.body())
                    .as("no module may be shown as disabled words any more")
                    .doesNotContain("b3c-menu-off")
                    .doesNotContain("Not available in this build");

            for (var module : MODULE_ROOTS.entrySet()) {
                assertThat(browser.get(module.getValue()).statusCode())
                        .as("%s opening %s (%s)", persona.email(), module.getKey(), module.getValue())
                        .isEqualTo(persona.expected().get(module.getKey()));
            }
        }

        // District B has its own world and the same nine live modules.
        BootTestBrowser adminB = new BootTestBrowser(port, HOST_B);
        adminB.quickSignIn("admin@b.test");
        for (var module : MODULE_ROOTS.entrySet()) {
            assertThat(adminB.get(module.getValue()).statusCode())
                    .as("District B admin opening %s", module.getKey())
                    .isEqualTo(200);
        }
    }

    @Test
    void studentRecordLinksEveryLiveTabAndEachTabOpensForTheRolesThatMayUseIt() throws Exception {
        BootTestBrowser registrar = new BootTestBrowser(port, HOST_A);
        registrar.quickSignIn("registrar.a@a.test");
        HttpResponse<String> record = registrar.get("/students/1/record");
        assertThat(record.statusCode()).isEqualTo(200);
        assertThat(record.body())
                .contains("href=\"/students/1/record")
                .contains("href=\"/students/1/guardians")
                .contains("href=\"/students/1/enrollments")
                .contains("href=\"/students/1/schedule")
                .contains("href=\"/students/1/attendance")
                .contains("href=\"/students/1/transcript")
                .contains("href=\"/students/1/sped")
                .contains("href=\"/students/1/history");
        for (String tab : List.of("record", "guardians", "enrollments", "schedule", "attendance", "transcript", "history")) {
            assertThat(registrar.get("/students/1/" + tab).statusCode()).as("registrar on /students/1/%s", tab).isEqualTo(200);
        }
    }

    // ---- gradebook seed ------------------------------------------------------------------------------------

    @Test
    void gradebookShowsTheSeededWeightedCategoriesAssignmentsAndScoresToTheTeacherAndOnlyInTheirDistrict() throws Exception {
        long algSectionId = sectionId(dbPrefix + "district_a", "ALG2", "01");

        BootTestBrowser teacher = new BootTestBrowser(port, HOST_A);
        teacher.quickSignIn("teacher.a@a.test");
        HttpResponse<String> index = teacher.get("/gradebook");
        assertThat(index.statusCode()).isEqualTo(200);
        assertThat(index.body()).contains("ALG2").contains("/gradebook/sections/" + algSectionId);

        HttpResponse<String> book = teacher.get("/gradebook/sections/" + algSectionId);
        assertThat(book.statusCode()).isEqualTo(200);
        assertThat(book.body())
                .contains("Homework").contains("Assessments")
                .contains("HW 1: Linear functions").contains("HW 2: Systems of equations").contains("Unit 1 Test: Functions")
                .contains("Hernandez").contains("Plainwell")
                .contains("Q1");

        // The Rails-era boundary still holds: the English teacher section is not the Algebra one, and a host-school
        // teacher cannot open a gradebook for a section they do not teach.
        BootTestBrowser hostTeacher = new BootTestBrowser(port, HOST_A);
        hostTeacher.quickSignIn("host.teacher@a.test");
        assertThat(hostTeacher.get("/gradebook/sections/" + algSectionId).statusCode()).isEqualTo(403);

        BootTestBrowser adminB = new BootTestBrowser(port, HOST_B);
        adminB.quickSignIn("admin@b.test");
        HttpResponse<String> indexB = adminB.get("/gradebook");
        assertThat(indexB.statusCode()).isEqualTo(200);
        assertThat(indexB.body()).contains("SCI7").doesNotContain("ALG2");
    }

    // ---- Ask AI: provider JAR physically omitted -----------------------------------------------------------

    @Test
    void askAiIsUnavailableBecauseNoProviderJarIsOnTheClasspath() throws Exception {
        assertThat(isOnClasspath("org.hydrogen.ai.bedrock.BedrockAiProvider"))
                .as("hydrogen-app must not ship the Bedrock provider JAR")
                .isFalse();

        BootTestBrowser admin = new BootTestBrowser(port, HOST_A);
        admin.quickSignIn("admin@a.test");
        HttpResponse<String> drawer = admin.get("/ai");
        assertThat(drawer.statusCode()).isEqualTo(200);
        assertThat(drawer.body()).contains("Ask AI unavailable").contains("data-ai-unavailable");

        HttpResponse<String> post = admin.postWithTokenFrom("/ai", "/ai/conversations", Map.of("prompt", "How many students are enrolled?"));
        assertThat(post.statusCode()).as("POST /ai/conversations with no provider").isEqualTo(503);
    }

    // ---- transcripts ---------------------------------------------------------------------------------------

    @Test
    void transcriptAndPdfServeTheSeededPostedEntryToTheHomeRegistrarAndRefuseTheHostSchoolRegistrar() throws Exception {
        BootTestBrowser registrar = new BootTestBrowser(port, HOST_A);
        registrar.quickSignIn("registrar.a@a.test");

        HttpResponse<String> transcript = registrar.get("/students/1/transcript");
        assertThat(transcript.statusCode()).isEqualTo(200);
        assertThat(transcript.body())
                .contains("Geometry")
                .contains("Cumulative GPA")
                .contains("3.7");

        HttpResponse<byte[]> pdf = registrar.getBytes("/students/1/transcript/pdf");
        assertThat(pdf.statusCode()).isEqualTo(200);
        assertThat(pdf.headers().firstValue("Content-Type").orElse("")).startsWith("application/pdf");
        assertThat(new String(pdf.body(), 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");

        BootTestBrowser hostRegistrar = new BootTestBrowser(port, HOST_A);
        hostRegistrar.quickSignIn("host.registrar@a.test");
        assertThat(hostRegistrar.get("/students/1/transcript").statusCode()).isEqualTo(403);
        assertThat(hostRegistrar.getBytes("/students/1/transcript/pdf").statusCode()).isEqualTo(403);

        BootTestBrowser clerk = new BootTestBrowser(port, HOST_A);
        clerk.quickSignIn("clerk.a@a.test");
        assertThat(clerk.get("/students/1/transcript").statusCode()).isEqualTo(403);
    }

    // ---- Special Ed ----------------------------------------------------------------------------------------

    @Test
    void specialEdShowsTheFullPlanToTheDirectorOnlyTheHostAccommodationToTheHostTeacherAndNothingToTheClerk() throws Exception {
        BootTestBrowser director = new BootTestBrowser(port, HOST_A);
        director.quickSignIn("sped@a.test");
        HttpResponse<String> full = director.get("/students/1/sped");
        assertThat(full.statusCode()).isEqualTo(200);
        assertThat(full.body())
                .contains("Extended time 1.5x on assessments")
                .contains("Home-school counseling check-in")
                .contains("Mathematics")
                .contains("Specially designed instruction");
        HttpResponse<String> caseload = director.get("/sped");
        assertThat(caseload.statusCode()).isEqualTo(200);
        assertThat(caseload.body()).contains("Hernandez");

        BootTestBrowser hostTeacher = new BootTestBrowser(port, HOST_A);
        hostTeacher.quickSignIn("host.teacher@a.test");
        HttpResponse<String> accommodationsOnly = hostTeacher.get("/students/1/sped");
        assertThat(accommodationsOnly.statusCode()).isEqualTo(200);
        assertThat(accommodationsOnly.body())
                .contains("Extended time 1.5x on assessments")
                .doesNotContain("Home-school counseling check-in")
                .doesNotContain("Specially designed instruction")
                .doesNotContain("solve multi-step linear equations");

        BootTestBrowser clerk = new BootTestBrowser(port, HOST_A);
        clerk.quickSignIn("clerk.a@a.test");
        assertThat(clerk.get("/students/1/sped").statusCode()).isEqualTo(403);
    }

    // ---- Data Workspace ------------------------------------------------------------------------------------

    @Test
    void dataWorkspaceRunsSelectStarAsSisQueryScopedToThePersonsSchoolsAndListsTheSavedQuery() throws Exception {
        BootTestBrowser registrar = new BootTestBrowser(port, HOST_A);
        registrar.quickSignIn("registrar.a@a.test");
        HttpResponse<String> workspace = registrar.get("/data");
        assertThat(workspace.statusCode()).isEqualTo(200);
        assertThat(workspace.body()).contains("Active students by grade");

        HttpResponse<String> ran = registrar.postWithTokenFrom("/data", "/data/run", Map.of("sql", "SELECT * FROM reporting.students_v"));
        assertThat(ran.statusCode()).isEqualTo(200);
        // Alder Ridge's registrar reaches Alder Ridge's students, not Cedar Creek's Liam Brooks.
        assertThat(ran.body()).contains("Hernandez").contains("Plainwell").doesNotContain("Brooks");

        BootTestBrowser adminB = new BootTestBrowser(port, HOST_B);
        adminB.quickSignIn("admin@b.test");
        HttpResponse<String> ranB = adminB.postWithTokenFrom("/data", "/data/run", Map.of("sql", "SELECT * FROM reporting.students_v"));
        assertThat(ranB.statusCode()).isEqualTo(200);
        assertThat(ranB.body()).contains("Patel").doesNotContain("Hernandez");

        // A statement the allowlist does not accept never reaches the database.
        HttpResponse<String> refused = registrar.postWithTokenFrom("/data", "/data/run", Map.of("sql", "DELETE FROM dbo.students"));
        assertThat(refused.statusCode()).isBetween(400, 499);
    }

    // ---- reports, custom fields, outreach ------------------------------------------------------------------

    @Test
    void reportsCustomFieldsAndOutreachOpenAndShowTheSeededDemoRows() throws Exception {
        BootTestBrowser admin = new BootTestBrowser(port, HOST_A);
        admin.quickSignIn("admin@a.test");

        HttpResponse<String> reports = admin.get("/reports");
        assertThat(reports.statusCode()).isEqualTo(200);

        HttpResponse<String> fields = admin.get("/district/custom-fields");
        assertThat(fields.statusCode()).isEqualTo(200);
        assertThat(fields.body()).contains("bus_route");

        HttpResponse<String> outreach = admin.get("/outreach");
        assertThat(outreach.statusCode()).isEqualTo(200);
        assertThat(outreach.body()).contains("Welcome back: first-semester schedule reminder");

        BootTestBrowser adminB = new BootTestBrowser(port, HOST_B);
        adminB.quickSignIn("admin@b.test");
        assertThat(adminB.get("/outreach").body()).doesNotContain("Welcome back: first-semester schedule reminder");
        assertThat(adminB.get("/district/custom-fields").body()).doesNotContain("bus_route");
    }

    // ---- seed idempotency ----------------------------------------------------------------------------------

    @Test
    void seedingAgainChangesNoRow() throws Exception {
        List<String> tables = List.of(
                "users", "user_role_assignments", "students", "enrollments", "sections", "student_schedules",
                "grading_periods", "assignment_categories", "assignments", "gradebook_scores", "transcript_entries",
                "support_plans", "plan_accommodations", "plan_goals", "plan_service_minutes", "saved_queries",
                "custom_field_definitions", "outreach_broadcasts");
        Map<String, Long> before = rowCounts(dbPrefix + "district_a", tables);
        Map<String, Long> beforeB = rowCounts(dbPrefix + "district_b", tables);

        seededRunner.seed();

        assertThat(rowCounts(dbPrefix + "district_a", tables)).isEqualTo(before);
        assertThat(rowCounts(dbPrefix + "district_b", tables)).isEqualTo(beforeB);

        // And the demo rows are really there.
        assertThat(before.get("grading_periods")).isEqualTo(1L);
        assertThat(before.get("assignment_categories")).isEqualTo(2L);
        assertThat(before.get("assignments")).isEqualTo(3L);
        assertThat(before.get("gradebook_scores")).isEqualTo(6L);
        assertThat(before.get("transcript_entries")).isEqualTo(1L);
        assertThat(before.get("support_plans")).isEqualTo(1L);
        assertThat(before.get("plan_accommodations")).isEqualTo(2L);
        assertThat(before.get("plan_goals")).isEqualTo(1L);
        assertThat(before.get("plan_service_minutes")).isEqualTo(1L);
        assertThat(before.get("saved_queries")).isEqualTo(1L);
        assertThat(before.get("custom_field_definitions")).isEqualTo(1L);
        assertThat(before.get("outreach_broadcasts")).isEqualTo(1L);
        assertThat(beforeB.get("saved_queries")).isEqualTo(1L);
        assertThat(beforeB.get("support_plans")).isZero();
    }

    // ---- sign-in is reliable on the first click ------------------------------------------------------------

    @Test
    void staticFilesNeverLoadOrWriteTheSession() throws Exception {
        BootTestBrowser browser = new BootTestBrowser(port, HOST_A);
        browser.quickSignIn("admin@a.test");
        assertThat(browser.get("/home").statusCode()).isEqualTo(200);
        String before = sessionRows();

        for (String path : List.of("/css/b3c.css", "/css/ui/frame.css", "/js/hydrogen_shell.js")) {
            HttpResponse<String> asset = browser.getWithCookieHeader(path, browser.cookieHeader());
            assertThat(asset.statusCode()).as("GET %s", path).isEqualTo(200);
            assertThat(asset.headers().allValues("Set-Cookie")).as("%s must not set a session cookie", path).isEmpty();
        }

        assertThat(sessionRows()).as("fetching static files must not touch any session row").isEqualTo(before);
        assertThat(browser.get("/home").statusCode()).isEqualTo(200);
    }

    @Test
    void firstClickSignInSurvivesRequestsStillInFlightUnderTheOldSessionId() throws Exception {
        // The sign-in page's last fetches (styles, fonts, a second tab) can still be running under the old session id
        // while the quick sign-in changes it. Run several rounds: each must land on a signed-in /home.
        for (int round = 0; round < 6; round++) {
            BootTestBrowser browser = new BootTestBrowser(port, HOST_A);
            HttpResponse<String> page = browser.get("/sign-in");
            assertThat(page.statusCode()).isEqualTo(200);
            String csrf = BootTestBrowser.csrf(page.body());
            String oldCookie = browser.cookieHeader();

            List<CompletableFuture<HttpResponse<String>>> stale = new ArrayList<>();
            for (String path : List.of("/css/b3c.css", "/css/ui/frame.css", "/sign-in", "/css/fonts/selawik-400.woff2", "/sign-in")) {
                stale.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        return browser.getWithCookieHeader(path, oldCookie);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }));
            }
            HttpResponse<String> signedIn = browser.post("/_conformance/dev-sign-in", Map.of("_csrf", csrf, "email", "admin@a.test"));
            for (var future : stale) {
                future.join();
            }
            assertThat(signedIn.statusCode()).as("round %d", round).isEqualTo(302);
            assertThat(browser.get("/home").statusCode())
                    .as("round %d: /home right after the sign-in must not bounce to /sign-in", round)
                    .isEqualTo(200);
        }
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private record Persona(String email, Map<String, Integer> expected) {}

    private static Map<String, Integer> expectations(int... statuses) {
        Map<String, Integer> byModule = new LinkedHashMap<>();
        int i = 0;
        for (String module : MODULE_ROOTS.keySet()) {
            byModule.put(module, statuses[i++]);
        }
        return byModule;
    }

    private static Map<String, String> orderedMap(String... keysAndValues) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            map.put(keysAndValues[i], keysAndValues[i + 1]);
        }
        return map;
    }

    private static boolean isOnClasspath(String className) {
        try {
            Class.forName(className, false, M3ToM5BootIntegrationTest.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    private static Map<String, Long> rowCounts(String database, List<String> tables) throws Exception {
        Map<String, Long> counts = new LinkedHashMap<>();
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement()) {
            for (String table : tables) {
                try (ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM dbo." + table)) {
                    rs.next();
                    counts.put(table, rs.getLong(1));
                }
            }
        }
        return counts;
    }

    /** Every session row's id, last access and expiry, so a test can see whether anything wrote to one. */
    private static String sessionRows() throws Exception {
        StringBuilder rows = new StringBuilder();
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(dbPrefix + DevSeedRunner.OPS_DB), SharedSqlServer.username(),
                        SharedSqlServer.password());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT session_id, last_access_time, expiry_time FROM dbo.spring_session ORDER BY primary_id")) {
            while (rs.next()) {
                rows.append(rs.getString(1)).append('|').append(rs.getLong(2)).append('|').append(rs.getLong(3)).append('\n');
            }
        }
        return rows.toString();
    }

    private static long sectionId(String database, String courseCode, String sectionNumber) throws Exception {
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT sec.id FROM dbo.sections sec
                        JOIN dbo.courses c ON c.id = sec.course_id
                        WHERE c.course_code = N'""" + courseCode + "' AND sec.section_number = N'" + sectionNumber + "'")) {
            assertThat(rs.next()).as("section %s %s in %s", courseCode, sectionNumber, database).isTrue();
            return rs.getLong(1);
        }
    }
}
