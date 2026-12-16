package org.hydrogen.web.search;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.awaitility.Awaitility;
import org.hydrogen.core.state.MichiganStateCompliancePack;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.enrollment.EnrollmentService;
import org.hydrogen.domain.enrollment.NewStudent;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.search.StudentPhotoService;
import org.hydrogen.domain.search.UnifiedSearchService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.ShellNavigation;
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
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end web tests for {@link UnifiedSearchController} ({@code GET /search/suggest} and
 * {@code /students/{studentId}/photo*}) plus static CSP, CSS token, and copy-hygiene checks across
 * Track U2 assets and templates.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = UnifiedSearchAndPhotoWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=false", "spring.main.banner-mode=off"})
class UnifiedSearchAndPhotoWebTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final LocalDate ENTRY = LocalDate.of(2026, 9, 2);

    private static final long DISTRICT_ADMIN = 1L;
    private static final long SCHOOL_A_REGISTRAR = 2L;
    private static final long SCHOOL_B_REGISTRAR = 3L;
    private static final long VIEW_ONLY_STAFF = 4L;

    /** Valid 1x1 transparent PNG (67 bytes). */
    private static final byte[] VALID_PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries", "Metro",
            "SharePoint", "Office", "Windows");

    private static String DB_A;
    private static TenantPoolManager testPools;
    private static DriverManagerDataSource dsA;
    private static StudentService students;
    private static long schoolA;
    private static long schoolB;
    private static long studentAId;
    private static long studentBId;
    private static long sectionAId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    RequestMappingHandlerMapping handlerMapping;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        DB_A = SharedSqlServer.createDatabase("unified_search_web");
        new HydrogenMigrator().migrateAllDistricts(List.of(district("district-a", DB_A)), 1);

        execute(DB_A, """
                INSERT INTO dbo.districts (slug, name) VALUES (N'district-a', N'District A');
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                    VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1);
                INSERT INTO dbo.schools (district_id, name)
                    VALUES (1, N'Alder Ridge High'), (1, N'Birchwood Middle');
                INSERT INTO dbo.users (email, display_name) VALUES
                    (N'admin@a.test', N'Dana Admin'),
                    (N'reg.a@a.test', N'Riley RegistrarA'),
                    (N'reg.b@a.test', N'Blake RegistrarB'),
                    (N'viewer.a@a.test', N'Val ViewerA');
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT 1, id, NULL FROM dbo.roles WHERE role_key = N'district_admin';
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT 2, r.id, s.id FROM dbo.roles r, dbo.schools s
                    WHERE r.role_key = N'registrar' AND s.name = N'Alder Ridge High';
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT 3, r.id, s.id FROM dbo.roles r, dbo.schools s
                    WHERE r.role_key = N'registrar' AND s.name = N'Birchwood Middle';
                INSERT INTO dbo.roles (role_key, name, reach, built_in)
                    VALUES (N'photo_viewer_only', N'Photo Viewer Only', N'open_enrollments', 0);
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                    SELECT 4, r.id, s.id FROM dbo.roles r, dbo.schools s
                    WHERE r.role_key = N'photo_viewer_only' AND s.name = N'Alder Ridge High';
                """);

        dsA = new DriverManagerDataSource(jdbcUrl(DB_A), SharedSqlServer.username(), SharedSqlServer.password());
        AppLockService locks = new AppLockService();
        MichiganStateCompliancePack pack = new MichiganStateCompliancePack();
        EnrollmentService enrollments = new EnrollmentService(pack, locks);
        students = new StudentService(pack, locks, enrollments);

        schoolA = Long.parseLong(scalar(DB_A, "SELECT id FROM dbo.schools WHERE name = N'Alder Ridge High'"));
        schoolB = Long.parseLong(scalar(DB_A, "SELECT id FROM dbo.schools WHERE name = N'Birchwood Middle'"));

        studentAId = students.create(
                dsA,
                DISTRICT_ADMIN,
                NewStudent.builder("Maya", "Quillfeather", LocalDate.of(2010, 4, 12))
                        .sisId("A-2001")
                        .stateStudentId("9940300001")
                        .preferredFirstName("Mia")
                        .school(schoolA)
                        .grade("11")
                        .entry(ENTRY)
                        .build(),
                true).studentId();

        studentBId = students.create(
                dsA,
                DISTRICT_ADMIN,
                NewStudent.builder("Tobias", "Marrowby", LocalDate.of(2012, 8, 22))
                        .sisId("B-3001")
                        .stateStudentId("9940300002")
                        .school(schoolB)
                        .grade("07")
                        .entry(ENTRY)
                        .build(),
                true).studentId();

        execute(DB_A, """
                INSERT INTO dbo.courses (district_id, school_id, course_code, title)
                    VALUES (1, %d, N'BIO101', N'Biology Foundations');
                INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, room, active)
                    SELECT sy.id, %d, c.id, N'01', N'204', 1
                    FROM dbo.school_years sy, dbo.courses c
                    WHERE sy.is_current = 1 AND c.course_code = N'BIO101';
                """.formatted(schoolA, schoolA));
        sectionAId = Long.parseLong(scalar(DB_A, "SELECT TOP 1 id FROM dbo.sections ORDER BY id DESC"));
    }

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(DB_A);
    }

    @Test
    void everyUnifiedSearchAndPhotoRoutePassesFerpaAuditSweep() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        List<String> routes = handlerMapping.getHandlerMethods().keySet().stream()
                .flatMap(info -> info.getPathPatternsCondition().getPatternValues().stream())
                .toList();
        assertThat(routes).contains(
                "/search/suggest",
                "/students/{studentId}/photo",
                "/students/{studentId}/photo/delete");
    }

    @Test
    void suggestReturnsStudentsClassesAndScreensRespectsSchoolScopeAndLogsFerpaAudit() throws Exception {
        // 1. District admin searches student by name -> sees full rich metadata and no-store headers.
        HttpResponse<String> studentResp = getJson("/search/suggest?q=Quillfeather&scope=all", DISTRICT_ADMIN);
        assertThat(studentResp.statusCode()).isEqualTo(200);
        assertThat(studentResp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(studentResp.headers().firstValue("Vary")).hasValue("Cookie");
        assertThat(studentResp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");

        JsonNode studentJson = JSON.readTree(studentResp.body());
        assertThat(studentJson.path("students").isArray()).isTrue();
        assertThat(studentJson.path("students").size()).isEqualTo(1);
        JsonNode hit = studentJson.path("students").get(0);
        assertThat(hit.path("studentId").asLong()).isEqualTo(studentAId);
        assertThat(hit.path("displayName").asString()).contains("Quillfeather");
        assertThat(hit.path("initials").asString()).isNotBlank();
        assertThat(hit.path("dateOfBirth").asString()).isEqualTo("04/12/2010");
        assertThat(hit.path("localId").asString()).isEqualTo("A-2001");
        assertThat(hit.path("stateId").asString()).isEqualTo("9940300001");
        assertThat(hit.path("gradeLevel").asString()).isEqualTo("11");
        assertThat(hit.path("schoolName").asString()).isEqualTo("Alder Ridge High");
        assertThat(hit.path("photoUrl").asString()).isEqualTo("/students/" + studentAId + "/photo");
        assertThat(hit.path("studentHref").asString()).isEqualTo("/students/" + studentAId + "/record");

        // 2. Class search returns seeded Biology Foundations section.
        HttpResponse<String> classResp = getJson("/search/suggest?q=Biology&scope=all", DISTRICT_ADMIN);
        assertThat(classResp.statusCode()).isEqualTo(200);
        JsonNode classJson = JSON.readTree(classResp.body());
        assertThat(classJson.path("classes").size()).isGreaterThanOrEqualTo(1);
        assertThat(classJson.path("classes").get(0).path("sectionId").asLong()).isEqualTo(sectionAId);
        assertThat(classJson.path("classes").get(0).path("courseCode").asString()).isEqualTo("BIO101");

        // 3. Permitted screens search returns Attendance for district admin.
        HttpResponse<String> screenResp = getJson("/search/suggest?q=Attendance&scope=all", DISTRICT_ADMIN);
        assertThat(screenResp.statusCode()).isEqualTo(200);
        JsonNode screenJson = JSON.readTree(screenResp.body());
        assertThat(screenJson.path("screens").size()).isGreaterThanOrEqualTo(1);

        // 4. School B registrar CANNOT see School A's student!
        HttpResponse<String> crossSchool = getJson("/search/suggest?q=Quillfeather&scope=students", SCHOOL_B_REGISTRAR);
        assertThat(crossSchool.statusCode()).isEqualTo(200);
        JsonNode crossJson = JSON.readTree(crossSchool.body());
        assertThat(crossJson.path("students")).isEmpty();

        // School B registrar CAN see School B's student.
        HttpResponse<String> ownSchool = getJson("/search/suggest?q=Marrowby&scope=students", SCHOOL_B_REGISTRAR);
        assertThat(ownSchool.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(ownSchool.body()).path("students").size()).isEqualTo(1);
        assertThat(JSON.readTree(ownSchool.body()).path("students").get(0).path("studentId").asLong())
                .isEqualTo(studentBId);

        // 5. Unauthenticated request is rejected with 401.
        HttpResponse<String> unauth = getJson("/search/suggest?q=Quillfeather", null);
        assertThat(unauth.statusCode()).isEqualTo(401);

        // 6. FERPA access_log_entries recorded for /search/suggest.
        Awaitility.await().atMost(Duration.ofSeconds(15))
                .until(() -> accessRows(DB_A, "/search/suggest").contains("unified_search|200|" + DISTRICT_ADMIN));
        assertThat(accessRows(DB_A, "/search/suggest")).contains("unified_search|200|" + SCHOOL_B_REGISTRAR);
    }

    @Test
    void photoLifecycleUploadViewDeleteAndAuthorizationWorkEndToEnd() throws Exception {
        // Initially no photo -> 404 with no-store headers.
        HttpResponse<byte[]> initial = getBytes("/students/" + studentAId + "/photo", SCHOOL_A_REGISTRAR);
        assertThat(initial.statusCode()).isEqualTo(404);
        assertThat(initial.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(initial.headers().firstValue("Vary")).hasValue("Cookie");
        assertThat(initial.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");

        // Upload valid PNG as School A registrar -> 303 redirect with success notice.
        HttpResponse<String> upload = postMultipartPhoto(
                "/students/" + studentAId + "/photo",
                "portrait.png",
                "image/png",
                VALID_PNG,
                "/students/" + studentAId + "/record",
                SCHOOL_A_REGISTRAR);
        assertThat(upload.statusCode()).isEqualTo(303);
        assertThat(upload.headers().firstValue("Location"))
                .hasValue("/students/" + studentAId + "/record?notice=Student+photo+updated.");

        // GET returns 200 image/png with exact bytes and hardened headers.
        HttpResponse<byte[]> fetched = getBytes("/students/" + studentAId + "/photo", SCHOOL_A_REGISTRAR);
        assertThat(fetched.statusCode()).isEqualTo(200);
        assertThat(fetched.headers().firstValue("Content-Type")).hasValue("image/png");
        assertThat(fetched.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(fetched.headers().firstValue("Vary")).hasValue("Cookie");
        assertThat(fetched.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
        assertThat(fetched.headers().firstValue("Content-Security-Policy")).hasValue("default-src 'none'; sandbox");
        assertThat(fetched.body()).isEqualTo(VALID_PNG);

        // Search suggest now reports hasPhoto = true for student A.
        JsonNode afterUpload = JSON.readTree(getJson("/search/suggest?q=Quillfeather&scope=students", SCHOOL_A_REGISTRAR).body());
        assertThat(afterUpload.path("students").get(0).path("hasPhoto").asBoolean()).isTrue();

        // Cross-school registrar (School B) gets 403 on School A's student photo.
        HttpResponse<byte[]> crossView = getBytes("/students/" + studentAId + "/photo", SCHOOL_B_REGISTRAR);
        assertThat(crossView.statusCode()).isEqualTo(403);

        // Non-existent student gets 404.
        HttpResponse<byte[]> missingStudent = getBytes("/students/9999999/photo", DISTRICT_ADMIN);
        assertThat(missingStudent.statusCode()).isEqualTo(404);

        // Staff with School A view reach but WITHOUT students.photos_manage can view (200) but cannot upload/delete (403).
        assertThat(getBytes("/students/" + studentAId + "/photo", VIEW_ONLY_STAFF).statusCode()).isEqualTo(200);
        assertThat(postMultipartPhoto(
                "/students/" + studentAId + "/photo", "p.png", "image/png", VALID_PNG, null, VIEW_ONLY_STAFF).statusCode())
                .isEqualTo(403);
        assertThat(postForm("/students/" + studentAId + "/photo/delete", "", VIEW_ONLY_STAFF).statusCode())
                .isEqualTo(403);

        // Disguised SVG payload is rejected safely with ?error= redirect and does not overwrite valid PNG.
        HttpResponse<String> badUpload = postMultipartPhoto(
                "/students/" + studentAId + "/photo",
                "evil.svg",
                "image/svg+xml",
                "<svg xmlns=\"http://www.w3.org/2000/svg\"/>".getBytes(StandardCharsets.UTF_8),
                "https://evil.example/steal",
                SCHOOL_A_REGISTRAR);
        assertThat(badUpload.statusCode()).isEqualTo(303);
        assertThat(badUpload.headers().firstValue("Location").orElse(""))
                .startsWith("/students/" + studentAId + "/record?error=");
        assertThat(getBytes("/students/" + studentAId + "/photo", SCHOOL_A_REGISTRAR).body()).isEqualTo(VALID_PNG);

        // Delete photo -> 303 redirect with removed notice -> GET returns 404.
        HttpResponse<String> deleted = postForm(
                "/students/" + studentAId + "/photo/delete",
                "next=" + URLEncoder.encode("/students/" + studentAId + "/record", StandardCharsets.UTF_8),
                SCHOOL_A_REGISTRAR);
        assertThat(deleted.statusCode()).isEqualTo(303);
        assertThat(deleted.headers().firstValue("Location"))
                .hasValue("/students/" + studentAId + "/record?notice=Student+photo+removed.");
        assertThat(getBytes("/students/" + studentAId + "/photo", SCHOOL_A_REGISTRAR).statusCode()).isEqualTo(404);

        // Verify FERPA access log entries for photo endpoints.
        String photoPath = "/students/" + studentAId + "/photo";
        String deletePath = "/students/" + studentAId + "/photo/delete";
        Awaitility.await().atMost(Duration.ofSeconds(15))
                .until(() -> accessRows(DB_A, deletePath).contains("deleted_student_photo|303|" + SCHOOL_A_REGISTRAR));
        assertThat(accessRows(DB_A, photoPath)).contains(
                "uploaded_student_photo|303|" + SCHOOL_A_REGISTRAR,
                "viewed_student_photo|200|" + SCHOOL_A_REGISTRAR,
                "viewed_student_photo|403|" + SCHOOL_B_REGISTRAR);
    }

    @Test
    void unifiedSearchAssetsAndTemplatesMeetStrictCspCssAndCopyHygiene() throws IOException {
        Path jsPath = Path.of("src/main/resources/static/js/unified_search.js");
        Path cssPath = Path.of("src/main/resources/static/css/unified_search.css");
        Path shellPath = Path.of("src/main/jte/layout/b3c_shell.jte");
        Path headerPath = Path.of("src/main/jte/layout/student_header.jte");

        String js = Files.readString(jsPath);
        String css = Files.readString(cssPath);
        String shell = Files.readString(shellPath);
        String header = Files.readString(headerPath);

        // JS strict CSP hygiene: no raw HTML injection, no inline style mutations, no eval, no external URLs.
        assertThat(js)
                .doesNotContain("innerHTML")
                .doesNotContain("outerHTML")
                .doesNotContain("insertAdjacentHTML")
                .doesNotContain("document.write")
                .doesNotContain(".style.")
                .doesNotContain("eval(")
                .doesNotContain("new Function")
                .doesNotContain("onerror=")
                .doesNotContain("http://")
                .doesNotContain("https://")
                .contains("document.createElement")
                .contains("textContent")
                .contains("hydrogen:load")
                .contains("data-photo-fallback");

        // CSS hygiene: zero raw hex colors, zero teal, zero box-shadow, zero gradients, zero external URLs.
        assertThat(css)
                .doesNotContainPattern("#[0-9a-fA-F]{3,8}\\b")
                .doesNotContainIgnoringCase("007278")
                .doesNotContainIgnoringCase("box-shadow")
                .doesNotContainIgnoringCase("gradient")
                .doesNotContain("http://")
                .doesNotContain("https://")
                .contains("border-radius: 0")
                .contains("var(--ui-")
                .contains("body.dark-mode")
                .contains("body.a11y-contrast")
                .contains("body.is-privacy-blurred");

        // Shell template preserves existing assets and wires unified search CSS + JS with CSP nonce.
        assertThat(shell)
                .contains("<link rel=\"stylesheet\" href=\"/css/b3c.css\">")
                .contains("<link rel=\"stylesheet\" href=\"/css/unified_search.css\">")
                .contains("<script src=\"/js/hydrogen_shell.js\" defer nonce=\"${cspNonce}\"></script>")
                .contains("<script src=\"/js/hydrogen_nav.js\" defer nonce=\"${cspNonce}\"></script>")
                .contains("<script src=\"/js/unified_search.js\" defer nonce=\"${cspNonce}\"></script>")
                .doesNotContain("<svg")
                .doesNotContain("style=");

        // Student header preserves exactly 1 <h1>, zero inline style/onerror/<svg, and renders photo + uploader.
        assertThat(Pattern.compile("<h1[\\s>]").matcher(header).results().count()).isEqualTo(1);
        assertThat(header)
                .contains("class=\"b3c-photo\"")
                .contains("b3c-photo__img")
                .contains("data-photo-fallback")
                .contains("b3c-photo-edit")
                .doesNotContain("onerror=")
                .doesNotContain("style=")
                .doesNotContain("<svg")
                .doesNotContain("<script");

        // Copy hygiene: zero banned words across all four files.
        for (var entry : List.of(
                new String[] {"unified_search.js", js},
                new String[] {"unified_search.css", css},
                new String[] {"b3c_shell.jte", shell},
                new String[] {"student_header.jte", header})) {
            String lower = entry[1].toLowerCase(Locale.ROOT);
            for (String banned : BANNED_WORDS) {
                assertThat(lower)
                        .as("%s must not contain banned word '%s'", entry[0], banned)
                        .doesNotContain(banned.toLowerCase(Locale.ROOT));
            }
        }
    }

    // ---- HTTP & DB Helpers -----------------------------------------------------------------------------

    private HttpResponse<String> getJson(String pathAndQuery, Long user) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + pathAndQuery))
                .header("X-Forwarded-Host", "district-a.test")
                .header("Accept", "application/json");
        if (user != null) {
            req.header("X-Test-User", Long.toString(user));
        }
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(String pathAndQuery, Long user) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + pathAndQuery))
                .header("X-Forwarded-Host", "district-a.test");
        if (user != null) {
            req.header("X-Test-User", Long.toString(user));
        }
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> postForm(String path, String formBody, Long user) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "district-a.test")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody));
        if (user != null) {
            req.header("X-Test-User", Long.toString(user));
        }
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postMultipartPhoto(
            String path,
            String filename,
            String contentType,
            byte[] fileBytes,
            String next,
            Long user) throws Exception {
        String boundary = "----HydrogenTestBoundary987654321";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (next != null) {
            out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.write("Content-Disposition: form-data; name=\"next\"\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            out.write(next.getBytes(StandardCharsets.UTF_8));
            out.write("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"photo\"; filename=\"" + filename + "\"\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(fileBytes);
        out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "district-a.test")
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()));
        if (user != null) {
            req.header("X-Test-User", Long.toString(user));
        }
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static List<String> accessRows(String database, String path) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                var statement = connection.prepareStatement(
                        "SELECT action, http_status, user_id FROM dbo.access_log_entries WHERE path = ?")) {
            statement.setString(1, path);
            List<String> rows = new ArrayList<>();
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    rows.add(rs.getString(1) + "|" + rs.getInt(2) + "|" + rs.getString(3));
                }
            }
            return rows;
        }
    }

    private static String scalar(String database, String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static void execute(String database, String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                jdbcUrl(database), SharedSqlServer.username(), SharedSqlServer.password());
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    private static TenantDescriptor district(String slug, String database) {
        return new TenantDescriptor(slug, "District " + slug, Set.of(slug + ".test"), jdbcUrl(database), null,
                SharedSqlServer.username(), SharedSqlServer.password(), null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    static class TestUserFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            String user = request.getHeader("X-Test-User");
            if (user != null) {
                request.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, Long.parseLong(user));
            }
            chain.doFilter(request, response);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
            PrivacyBlurFilter.class,
            AccessLogWebConfig.class,
            AccessLogRepository.class,
            EnrollmentDomainConfig.class,
            StudentScopeService.class,
            HomeReachService.class,
            ShellNavigation.class,
            StudentPhotoService.class,
            UnifiedSearchService.class,
            UnifiedSearchController.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(16, 4);
            return testPools;
        }

        @Bean
        TenantRegistry tenantRegistry() {
            List<TenantDescriptor> tenants = List.of(district("district-a", DB_A));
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
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry) {
            return new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of("127.0.0.1/32")));
        }

        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE + 30)
        TestUserFilter testUserFilter() {
            return new TestUserFilter();
        }
    }
}
