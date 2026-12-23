package org.hydrogen.web.documents;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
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
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import org.hydrogen.domain.documents.StudentDocumentAccessService;
import org.hydrogen.domain.documents.StudentDocumentService;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenAuthentication;
import org.hydrogen.web.students.StudentFrame;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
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
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Live SQL Server HTTP test for {@link StudentDocumentsController} ({@code T1-03}, {@code V082}):
 * <ul>
 *   <li>Multipart upload with magic-byte validation and AES-256-GCM encryption;</li>
 *   <li>Sandboxed preview and download headers ({@code nosniff}, {@code private, no-store}, {@code Vary: Cookie},
 *       and {@code Content-Security-Policy: default-src 'none'; sandbox; frame-ancestors 'self'});</li>
 *   <li>Tier-3 confidential hiding from teachers and non-confidential staff;</li>
 *   <li>Superseding active versions and viewing superseded history;</li>
 *   <li>Active legal-hold archive rejection with {@code legal_hold_blocked} chain-of-custody event;</li>
 *   <li>Zero student names in {@code <title>}, strict Orbit Flat / CSP hygiene, and {@link AccessLogRouteSweep}.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = StudentDocumentsControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.documents.kek=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        })
class StudentDocumentsControllerTest {

    private static final byte[] SAMPLE_PDF = "%PDF-1.4\n1 0 obj\n<<>>\nendobj\n%%EOF\n"
            .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SAMPLE_PDF_V2 = "%PDF-1.4\n1 0 obj\n<< /V 2 >>\nendobj\n%%EOF\n"
            .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SAMPLE_PNG = new byte[] {
        (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
    };
    private static final byte[] DISALLOWED_SVG =
            "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>"
                    .getBytes(StandardCharsets.UTF_8);

    private static String dbName;
    private static HikariDataSource ds;
    private static TenantDescriptor tenant;
    private static long schoolA;
    private static long registrar;
    private static long counselor;
    private static long teacher;
    private static long studentA;
    private static long studentB;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("sdoc_web");
        tenant = new TenantDescriptor(
                "sdoc-w", "Documents District W", Set.of("sdoc-w.test"),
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
        long district = insert(jdbc,
                "INSERT INTO dbo.districts (slug, name) VALUES (N'sdoc-w', N'Documents District W')",
                "districts");
        schoolA = insert(jdbc,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + district + ", N'Birch Creek High', N'05210')",
                "schools");
        long year = insert(jdbc,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)",
                "school_years");

        registrar = userWithRole(jdbc, "registrar@sdoc.test", "registrar", schoolA);
        counselor = userWithRole(jdbc, "clerk@sdoc.test", "attendance_clerk", schoolA);
        teacher = userWithRole(jdbc, "teacher@sdoc.test", "teacher", schoolA);

        studentA = insert(jdbc,
                "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                        + schoolA + ", N'SD-101', N'9940300101', N'9940300101', N'Elena', N'Valdez', '2011-05-12', N'10', N'active')",
                "students");
        studentB = insert(jdbc,
                "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                        + schoolA + ", N'SD-102', N'9940300102', N'9940300102', N'Marcus', N'Hale', '2011-09-20', N'10', N'active')",
                "students");

        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) VALUES (?, ?, ?, N'10', '2026-08-25', 1)")
                .params(studentA, schoolA, year).update();
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary) VALUES (?, ?, ?, N'10', '2026-08-25', 1)")
                .params(studentB, schoolA, year).update();

        // Put studentA on teacher's active roster to prove roster reach alone does NOT grant Tier-3 document access.
        long term = insert(jdbc,
                "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                        + year + ", N'Full Year', '2026-08-25', '2027-06-11')",
                "terms");
        long course = insert(jdbc,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                        + district + ", " + schoolA + ", N'ENG10', N'English 10', 1.00)",
                "courses");
        long section = insert(jdbc,
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) VALUES ("
                        + year + ", " + term + ", " + schoolA + ", " + course + ", N'01')",
                "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(section, teacher).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentA, section).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void routeSweepPassesWithZeroUnannotatedStudentRoutes() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
        assertThat(AccessLogRouteSweep.protectedHandlerCount(handlerMapping)).isGreaterThanOrEqualTo(6);
    }

    @Test
    void uploadSandboxedPreviewDownloadTier3GatingLegalHoldAndHygieneWorkEndToEnd() throws Exception {
        JdbcClient jdbc = JdbcClient.create(ds);

        // 1. Registrar uploads a Tier-1 prior school records PDF and a Tier-3 birth certificate PNG.
        Map<String, String> t1Fields = new LinkedHashMap<>();
        t1Fields.put("categoryKey", "prior_school_records");
        t1Fields.put("title", "Prior Transcript Packet");
        t1Fields.put("documentDate", "2026-08-20");
        HttpResponse<String> uploadT1 = postMultipart(
                registrar, "/students/" + studentA + "/documents", t1Fields,
                "file", "prior-transcript.pdf", "application/pdf", SAMPLE_PDF);
        assertThat(uploadT1.statusCode()).isEqualTo(303);
        assertThat(uploadT1.headers().firstValue("Location").orElse("")).contains("notice=");

        long tier1DocId = jdbc.sql(
                        "SELECT TOP (1) id FROM dbo.student_documents WHERE student_id = ? AND category_key = N'prior_school_records' ORDER BY id DESC")
                .param(studentA).query(Long.class).single();

        Map<String, String> t3Fields = new LinkedHashMap<>();
        t3Fields.put("categoryKey", "birth_certificate");
        t3Fields.put("title", "Certified Birth Certificate");
        t3Fields.put("documentDate", "2011-05-18");
        HttpResponse<String> uploadT3 = postMultipart(
                registrar, "/students/" + studentA + "/documents", t3Fields,
                "file", "birth-cert.png", "image/png", SAMPLE_PNG);
        assertThat(uploadT3.statusCode()).isEqualTo(303);
        assertThat(uploadT3.headers().firstValue("Location").orElse("")).contains("notice=");

        long tier3DocId = jdbc.sql(
                        "SELECT TOP (1) id FROM dbo.student_documents WHERE student_id = ? AND category_key = N'birth_certificate' ORDER BY id DESC")
                .param(studentA).query(Long.class).single();

        // Disallowed SVG payload is rejected cleanly without storing a row.
        Map<String, String> badFields = new LinkedHashMap<>();
        badFields.put("categoryKey", "cumulative_other");
        badFields.put("title", "Bad Vector");
        HttpResponse<String> badUpload = postMultipart(
                registrar, "/students/" + studentA + "/documents", badFields,
                "file", "evil.svg", "image/svg+xml", DISALLOWED_SVG);
        assertThat(badUpload.statusCode()).isEqualTo(303);
        assertThat(badUpload.headers().firstValue("Location").orElse("")).contains("error=");
        int badCount = jdbc.sql("SELECT COUNT(*) FROM dbo.student_documents WHERE student_id = ? AND title = N'Bad Vector'")
                .param(studentA).query(Integer.class).single();
        assertThat(badCount).isZero();

        // 2. Registrar views the Cumulative Folder tab: sees both Tier-1 and Tier-3 documents, zero title PII, strict UI hygiene.
        HttpResponse<String> registrarTab = get(registrar, "/students/" + studentA + "/documents");
        assertThat(registrarTab.statusCode()).isEqualTo(200);
        assertThat(registrarTab.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(registrarTab.headers().firstValue("Vary").orElse("")).contains("Cookie");
        assertThat(registrarTab.body()).contains("Prior Transcript Packet");
        assertThat(registrarTab.body()).contains("Certified Birth Certificate");
        assertThat(registrarTab.body()).contains("Tier 1 · Standard");
        assertThat(registrarTab.body()).contains("Tier 3 · Confidential");
        assertStrictPageHygiene(registrarTab.body(), "Elena", "Valdez");

        // 3. Sandboxed Preview & Download responses emit strict security headers and exact decrypted bytes.
        HttpResponse<byte[]> previewPdf = getBytes(registrar, "/students/" + studentA + "/documents/" + tier1DocId + "/preview");
        assertThat(previewPdf.statusCode()).isEqualTo(200);
        assertThat(previewPdf.headers().firstValue("Content-Type").orElse("")).startsWith("application/pdf");
        assertThat(previewPdf.headers().firstValue("Content-Disposition").orElse("")).startsWith("inline");
        assertStrictSandboxHeaders(previewPdf);
        assertThat(previewPdf.body()).isEqualTo(SAMPLE_PDF);

        HttpResponse<byte[]> downloadPng = getBytes(registrar, "/students/" + studentA + "/documents/" + tier3DocId + "/download");
        assertThat(downloadPng.statusCode()).isEqualTo(200);
        assertThat(downloadPng.headers().firstValue("Content-Type").orElse("")).startsWith("image/png");
        assertThat(downloadPng.headers().firstValue("Content-Disposition").orElse("")).startsWith("attachment");
        assertStrictSandboxHeaders(downloadPng);
        assertThat(downloadPng.body()).isEqualTo(SAMPLE_PNG);

        // Cross-student IDOR attempt returns 404 without decrypting.
        HttpResponse<byte[]> wrongStudent = getBytes(registrar, "/students/" + studentB + "/documents/" + tier1DocId + "/download");
        assertThat(wrongStudent.statusCode()).isEqualTo(404);

        // 4. Tier-3 confidential hiding from teachers and non-confidential staff.
        // Teacher on student's roster has no document permissions -> 403 on tab, upload, preview, and download.
        assertThat(get(teacher, "/students/" + studentA + "/documents").statusCode()).isEqualTo(403);
        assertThat(getBytes(teacher, "/students/" + studentA + "/documents/" + tier3DocId + "/preview").statusCode()).isEqualTo(403);
        assertThat(getBytes(teacher, "/students/" + studentA + "/documents/" + tier3DocId + "/download").statusCode()).isEqualTo(403);
        assertThat(postMultipart(teacher, "/students/" + studentA + "/documents", t1Fields,
                "file", "teacher-attempt.pdf", "application/pdf", SAMPLE_PDF).statusCode()).isEqualTo(403);

        // Counselor holds students.documents_view (Tier 1) but NOT students.documents_confidential (Tier 3):
        // sees Tier-1 prior records, NEVER sees Tier-3 birth certificate, and gets 403 on direct Tier-3 preview/download.
        HttpResponse<String> counselorTab = get(counselor, "/students/" + studentA + "/documents");
        assertThat(counselorTab.statusCode()).isEqualTo(200);
        assertThat(counselorTab.body()).contains("Prior Transcript Packet");
        assertThat(counselorTab.body()).doesNotContain("Certified Birth Certificate");
        assertStrictPageHygiene(counselorTab.body(), "Elena", "Valdez");
        assertThat(getBytes(counselor, "/students/" + studentA + "/documents/" + tier1DocId + "/preview").statusCode()).isEqualTo(200);
        assertThat(getBytes(counselor, "/students/" + studentA + "/documents/" + tier3DocId + "/preview").statusCode()).isEqualTo(403);
        assertThat(getBytes(counselor, "/students/" + studentA + "/documents/" + tier3DocId + "/download").statusCode()).isEqualTo(403);

        // 5. Supersede Tier-1 document with version 2 and verify superseded visibility toggle.
        Map<String, String> supFields = new LinkedHashMap<>();
        supFields.put("title", "Prior Transcript Packet (Updated)");
        supFields.put("documentDate", "2026-08-26");
        HttpResponse<String> supResp = postMultipart(
                registrar, "/students/" + studentA + "/documents/" + tier1DocId + "/supersede", supFields,
                "file", "prior-transcript-v2.pdf", "application/pdf", SAMPLE_PDF_V2);
        assertThat(supResp.statusCode()).isEqualTo(303);
        assertThat(supResp.headers().firstValue("Location").orElse("")).contains("notice=");

        HttpResponse<String> withSuperseded = get(registrar, "/students/" + studentA + "/documents?includeSuperseded=true");
        assertThat(withSuperseded.statusCode()).isEqualTo(200);
        assertThat(withSuperseded.body()).contains("Prior Transcript Packet (Updated)");
        assertThat(withSuperseded.body()).contains("Superseded");

        long v2DocId = jdbc.sql(
                        "SELECT TOP (1) id FROM dbo.student_documents WHERE student_id = ? AND status = N'active' AND category_key = N'prior_school_records' ORDER BY id DESC")
                .param(studentA).query(Long.class).single();
        assertThat(v2DocId).isNotEqualTo(tier1DocId);

        // 6. Active legal hold renders hold banner and blocks archiving while recording legal_hold_blocked.
        jdbc.sql("""
                INSERT INTO dbo.student_legal_holds (student_id, hold_reason, matter_reference, hold_active, placed_on, placed_by_user_id)
                VALUES (?, N'Pending FERPA administrative review', N'MATTER-2026-01', 1, '2026-09-01', ?)
                """)
                .params(studentA, registrar).update();

        HttpResponse<String> holdTab = get(registrar, "/students/" + studentA + "/documents");
        assertThat(holdTab.statusCode()).isEqualTo(200);
        assertThat(holdTab.body()).contains("Active legal or FERPA destruction hold");

        HttpResponse<String> blockedArchive = postForm(
                registrar, "/students/" + studentA + "/documents/" + v2DocId + "/archive",
                "reason=" + enc("Duplicate copy"));
        assertThat(blockedArchive.statusCode()).isEqualTo(303);
        assertThat(blockedArchive.headers().firstValue("Location").orElse("")).contains("error=");

        String statusUnderHold = jdbc.sql("SELECT status FROM dbo.student_documents WHERE id = ?")
                .param(v2DocId).query(String.class).single();
        assertThat(statusUnderHold).isEqualTo("active");

        int blockedEvents = jdbc.sql(
                        "SELECT COUNT(*) FROM dbo.student_document_events WHERE document_id = ? AND event_kind = N'legal_hold_blocked'")
                .param(v2DocId).query(Integer.class).single();
        assertThat(blockedEvents).isGreaterThanOrEqualTo(1);

        // Releasing the hold allows archive to succeed.
        jdbc.sql("UPDATE dbo.student_legal_holds SET hold_active = 0, released_on = '2026-09-02' WHERE student_id = ?")
                .param(studentA).update();

        HttpResponse<String> allowedArchive = postForm(
                registrar, "/students/" + studentA + "/documents/" + v2DocId + "/archive",
                "reason=" + enc("Superseded duplicate"));
        assertThat(allowedArchive.statusCode()).isEqualTo(303);
        assertThat(allowedArchive.headers().firstValue("Location").orElse("")).contains("notice=");
        String statusAfterRelease = jdbc.sql("SELECT status FROM dbo.student_documents WHERE id = ?")
                .param(v2DocId).query(String.class).single();
        assertThat(statusAfterRelease).isEqualTo("archived");

        // 7. FERPA access log captured document routes asynchronously.
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            int logged = jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action LIKE N'student_documents%'")
                    .query(Integer.class).single();
            assertThat(logged).isGreaterThanOrEqualTo(5);
        });
    }

    private static void assertStrictSandboxHeaders(HttpResponse<?> response) {
        assertThat(response.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
        assertThat(response.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(response.headers().firstValue("Vary").orElse("")).contains("Cookie");
        assertThat(response.headers().firstValue("Content-Security-Policy"))
                .contains("default-src 'none'; sandbox; frame-ancestors 'self'");
    }

    private static void assertStrictPageHygiene(String html, String firstName, String lastName) {
        Matcher titleMatcher = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(titleMatcher.find()).isTrue();
        String title = titleMatcher.group(1);
        assertThat(title).doesNotContain(firstName).doesNotContain(lastName);

        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count()).isEqualTo(1);
        assertThat(html).doesNotContainPattern("(?i)\\sstyle\\s*=");
        assertThat(html).doesNotContainPattern("(?i)\\son[a-z]+\\s*=");
        assertThat(html).doesNotContainPattern("(?i)<svg[\\s>]");
        assertThat(html).doesNotContain("#007278").doesNotContain("#077568").doesNotContain("--ui-teal");
        assertThat(html).doesNotContain("app-button--raised").doesNotContain("app-button--outlined");
    }

    private HttpResponse<String> get(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "sdoc-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(long actorUserId, String path) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "sdoc-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> postForm(long actorUserId, String path, String formBody) throws Exception {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "sdoc-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postMultipart(
            long actorUserId,
            String path,
            Map<String, String> fields,
            String fileField,
            String filename,
            String contentType,
            byte[] fileBytes) throws Exception {
        String boundary = "----HydrogenDocBoundary7MA4YWxkTrZu0gW";
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (var entry : fields.entrySet()) {
            body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            body.write(("Content-Disposition: form-data; name=\"" + entry.getKey() + "\"\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            body.write((entry.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
        body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(("Content-Disposition: form-data; name=\"" + fileField + "\"; filename=\"" + filename + "\"\r\n")
                .getBytes(StandardCharsets.UTF_8));
        body.write(("Content-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(fileBytes);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", "sdoc-w.test")
                .header("X-Test-User", Long.toString(actorUserId))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static long userWithRole(JdbcClient jdbc, String email, String roleKey, Long schoolId) {
        long uid = insert(jdbc,
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                        + email + "', N'" + email + "', N'active')",
                "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
        if (schoolId != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolId).update();
        }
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
        StudentDocumentAccessService.class,
        StudentDocumentService.class,
        StudentDocumentsController.class,
        StudentFrame.ContextSupport.class,
        AccessLogWebConfig.class,
        PrivacyBlurFilter.class,
        StudentScopeService.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String h) {
                    return "sdoc-w.test".equals(h) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String s) {
                    return "sdoc-w".equals(s) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return List.of(tenant);
                }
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
                                uid, "sdoc-w", "u" + uid + "@sdoc.test", "User " + uid,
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
