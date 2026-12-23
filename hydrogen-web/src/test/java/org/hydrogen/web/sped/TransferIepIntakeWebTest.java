package org.hydrogen.web.sped;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.sped.SpedDomainConfig;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels;
import org.hydrogen.domain.sped.intake.TransferIepIntakeConfig;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.ShellNavigation;
import org.hydrogen.web.ui.shell.UiShellFilter;
import org.hydrogen.web.ui.shell.UiShellRegistry;
import org.hydrogen.web.ui.shell.UiShellRepository;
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
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * End-to-end Spring Boot + Spring Security (CSRF + SQL Server Spring Session) + JTE + real SQL Server
 * web integration tests for {@link TransferIepIntakeController} ({@code T2-09}, {@code V093}):
 * <ul>
 *   <li>Boots cleanly with zero AI provider JARs (deterministic fallback active);</li>
 *   <li>Tier 1 classroom teacher receives {@code 403 Forbidden} across all {@code /sped/transfer-intake/**} routes;</li>
 *   <li>Parsing writes ONLY to {@code dbo.transfer_iep_intake_drafts} and creates ZERO {@code dbo.support_plans} rows;</li>
 *   <li>Commit without {@code staffAttested=true} fails closed with HTTP {@code 422} and creates ZERO plans;</li>
 *   <li>Explicit attested commit creates a {@code transferred_in} plan and opens directly in the Split-Screen IEP Studio;</li>
 *   <li>Enforces CSRF, {@code Cache-Control: private, no-store}, {@code Vary: Cookie}, {@code X-Content-Type-Options: nosniff},
 *       {@link AccessLogRouteSweep}, strict CSP zero-inline hygiene, Teal Lock, Orbit 0px flat UI, single {@code <h1>},
 *       zero student names in {@code <title>}, {@code data-pii-blur}, and zero banned words.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = TransferIepIntakeWebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class TransferIepIntakeWebTest {

    private static final String HOST = "transfer-intake.test";
    private static final String DISTRICT_SLUG = "transfer-intake";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final String CLINICAL_KEK = Base64.getEncoder().encodeToString(
            "11223344556677889900aabbccddeeff".getBytes(StandardCharsets.US_ASCII));
    private static final String STABILITY_KEK = Base64.getEncoder().encodeToString(
            "ffeeddccbbaa00998877665544332211".getBytes(StandardCharsets.US_ASCII));

    private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
    private static final Pattern INLINE_STYLE_ATTR = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_EVENT_ATTR = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_SCRIPT_TAG =
            Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern SVG_TAG = Pattern.compile("<svg\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern H1_TAG = Pattern.compile("<h1\\b", Pattern.CASE_INSENSITIVE);

    private static final String SAMPLE_PASTED_IEP = """
            INDIVIDUALIZED EDUCATION PROGRAM
            Primary Disability Category: Specific Learning Disability (SLD)
            Effective Date: 2026-09-01
            Annual Review Due: 2027-08-31
            Reevaluation Due: 2029-08-31
            Least Restrictive Environment (LRE): 85% General Education (GEN_ED_80_PLUS)

            PLAAFP:
            Academic: Demonstrates strong verbal reasoning and needs structured decoding scaffolds for informational passages.
            Functional: Transitions smoothly between periods with a checklist.

            Measurable Annual Goals:
            1. Reading: Identify central idea across grade-level passages with 85% accuracy over 4 probes by 2027-06-01.

            Accommodations:
            - Extended time (1.5x) on assessments and quizzes
            - Text-to-speech audio support for grade-level reading

            Related Services:
            - Speech-Language Therapy (SLP): 45 minutes per week in small group
            """;

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String dbName;
    private static String dbOpsName;
    private static TenantPoolManager testPools;
    private static DriverManagerDataSource ds;

    private static long schoolId;
    private static long schoolYearId;
    private static long caseManagerUserId;
    private static long directorUserId;
    private static long teacherUserId;

    private static long studentCommitId;
    private static long studentDiscardId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
        registry.add("hydrogen.sped.clinical-notes.kek", () -> CLINICAL_KEK);
        registry.add("hydrogen.sped.stability-liaison.kek", () -> STABILITY_KEK);
    }

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("sped_transfer_web");
        dbOpsName = SharedSqlServer.createDatabase("sped_transfer_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient jdbc = JdbcClient.create(ds);
        jdbc.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0 WHERE id = 1").update();

        long districtId = insert(jdbc,
                "INSERT INTO dbo.districts (slug, name) VALUES (N'transfer-intake', N'Pinecrest Public Schools')");
        schoolId = insert(jdbc,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Pinecrest High School', N'04110')");
        schoolYearId = insert(jdbc,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '"
                        + TODAY.minusDays(90) + "', '" + TODAY.plusDays(180) + "', 1)");

        directorUserId = createUserWithRole(jdbc, "director@transfer-intake.test", "Dana Director", "sped_director", null);
        caseManagerUserId = createUserWithRole(jdbc, "cm@transfer-intake.test", "Casey Manager", "case_manager", schoolId);
        teacherUserId = createUserWithRole(jdbc, "teacher@transfer-intake.test", "Riley Teacher", "teacher", schoolId);

        studentCommitId = createEnrolledStudent(jdbc, "ST-TI-101", "Elena", "Morales");
        studentDiscardId = createEnrolledStudent(jdbc, "ST-TI-102", "Noah", "Kowalski");

        // Assign Tier 1 classroom teacher to studentCommitId's section
        long courseId = insert(jdbc,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                        + districtId + ", " + schoolId + ", N'ENG10', N'English 10')");
        long sectionId = insert(jdbc,
                "INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, active) VALUES ("
                        + schoolYearId + ", " + schoolId + ", " + courseId + ", N'01', 1)");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', ?, 1)")
                .params(sectionId, teacherUserId, Date.valueOf(TODAY.minusDays(30))).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                .params(studentCommitId, sectionId, Date.valueOf(TODAY.minusDays(30))).update();
    }

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
        SharedSqlServer.dropDatabaseQuietly(dbOpsName);
    }

    @Test
    void routeSweepPassesAndCssEnforcesOrbitFlatAndTealLock() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        // Verify stylesheet on disk/HTTP enforces strict 0px Orbit Flat UI and Teal Lock
        Path cssPath = Path.of("src/main/resources/static/css/transfer_intake.css");
        String css = Files.readString(cssPath, StandardCharsets.UTF_8);
        String cssLower = css.toLowerCase(Locale.ROOT);
        assertThat(cssLower)
                .doesNotContain("#007278")
                .doesNotContain("#077568")
                .doesNotContain("--ui-teal")
                .doesNotContain("box-shadow")
                .doesNotContain("text-shadow")
                .doesNotContain("gradient");
    }

    @Test
    void parseReviewAttestedCommitOpensTransferredInDraftInSplitScreenIepStudio() throws Exception {
        JdbcClient jdbc = JdbcClient.create(ds);
        Browser cm = signedIn("cm@transfer-intake.test");

        // 1. GET /sped/transfer-intake
        HttpResponse<String> indexResp = cm.get("/sped/transfer-intake");
        assertThat(indexResp.statusCode()).isEqualTo(200);
        assertSecurityHeaders(indexResp);
        assertHtmlHygiene(indexResp.body(), "Elena", "Morales");
        assertThat(indexResp.body())
                .contains("Deterministic local parser active")
                .contains("Human review required before plan creation");

        // 2. CSRF enforcement: POST without _csrf token must fail with 403
        HttpResponse<String> missingCsrf = cm.post("/sped/transfer-intake/parse", Map.of(
                "studentId", String.valueOf(studentCommitId),
                "pastedText", SAMPLE_PASTED_IEP));
        assertThat(missingCsrf.statusCode()).isEqualTo(403);

        // 3. POST /sped/transfer-intake/parse with valid CSRF -> stages pending_review draft ONLY
        String csrf = extractCsrf(indexResp.body());
        HttpResponse<String> parseResp = cm.post("/sped/transfer-intake/parse", Map.of(
                "_csrf", csrf,
                "studentId", String.valueOf(studentCommitId),
                "sourceFilename", "Transfer_IEP_Morales.txt",
                "pastedText", SAMPLE_PASTED_IEP));
        assertThat(parseResp.statusCode()).isEqualTo(303);
        String reviewLocation = resolveLocationPath(parseResp.headers().firstValue("Location").orElseThrow());
        assertThat(reviewLocation).startsWith("/sped/transfer-intake/");

        // HARD NEVER-AUTO-COMMIT PROOF: zero support_plans created during parse!
        int plansAfterParse = jdbc.sql("SELECT COUNT(*) FROM dbo.support_plans WHERE student_id = ?")
                .param(studentCommitId).query(Integer.class).single();
        assertThat(plansAfterParse).isZero();

        // 4. GET /sped/transfer-intake/{draftId} -> side-by-side review screen
        HttpResponse<String> reviewResp = cm.get(reviewLocation);
        assertThat(reviewResp.statusCode()).isEqualTo(200);
        assertSecurityHeaders(reviewResp);
        assertHtmlHygiene(reviewResp.body(), "Elena", "Morales");
        assertThat(reviewResp.body())
                .contains("data-pii-blur")
                .contains("Source document excerpt")
                .contains("staffAttested")
                .contains("Not yet committed to support plans");

        // 5. POST /sped/transfer-intake/{draftId}/commit WITHOUT staffAttested=true -> 422 & zero plans created
        String reviewCsrf = extractCsrf(reviewResp.body());
        HttpResponse<String> unattestedCommit = cm.post(reviewLocation + "/commit", Map.of(
                "_csrf", reviewCsrf,
                "planType", "iep",
                "primaryDisabilityCode", "SLD",
                "effectiveOn", "2026-09-01",
                "annualReviewDueOn", "2027-08-31",
                "reevalDueOn", "2029-08-31",
                "lreCode", "GEN_ED_80_PLUS",
                "lreGenEdPct", "85.00"));
        assertThat(unattestedCommit.statusCode()).isEqualTo(422);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.support_plans WHERE student_id = ?")
                .param(studentCommitId).query(Integer.class).single()).isZero();

        // 6. POST /sped/transfer-intake/{draftId}/commit WITH staffAttested=true -> redirects to IEP Writing Studio
        Map<String, String> commitForm = new LinkedHashMap<>();
        commitForm.put("_csrf", extractCsrf(unattestedCommit.body()));
        commitForm.put("staffAttested", "true");
        commitForm.put("planType", "iep");
        commitForm.put("primaryDisabilityCode", "SLD");
        commitForm.put("effectiveOn", "2026-09-01");
        commitForm.put("annualReviewDueOn", "2027-08-31");
        commitForm.put("reevalDueOn", "2029-08-31");
        commitForm.put("lreCode", "GEN_ED_80_PLUS");
        commitForm.put("lreGenEdPct", "85.00");
        commitForm.put("plaafpAcademic", "Strong verbal reasoning; requires structured decoding scaffolds.");
        commitForm.put("goalDomain", "Reading");
        commitForm.put("goalText", "Identify central idea across grade-level passages with 85% accuracy.");
        commitForm.put("accCategory", "testing");
        commitForm.put("accDescription", "Extended time (1.5x) on assessments and quizzes");
        commitForm.put("accScope", "all");
        commitForm.put("accHostVisible", "true");
        commitForm.put("svcType", "Speech-Language Therapy");
        commitForm.put("svcProviderRole", "SLP");
        commitForm.put("svcMinutes", "45.00");
        commitForm.put("svcFrequency", "week");
        commitForm.put("svcSetting", "small_group");

        HttpResponse<String> commitResp = cm.post(reviewLocation + "/commit", commitForm);
        assertThat(commitResp.statusCode()).isEqualTo(303);
        String studioLocation = resolveLocationPath(commitResp.headers().firstValue("Location").orElseThrow());
        assertThat(studioLocation).matches("/students/" + studentCommitId + "/sped/plans/\\d+/write");

        // 7. Follow redirect into Split-Screen IEP Studio and verify committed draft opens cleanly
        HttpResponse<String> studioResp = cm.get(studioLocation);
        assertThat(studioResp.statusCode()).isEqualTo(200);
        assertSecurityHeaders(studioResp);
        assertThat(studioResp.body())
                .contains("IEP Writing Studio")
                .contains("Transferred-in IEP draft created");

        // Verify Tier 3 clinical notes were NEVER written
        int clinicalCount = jdbc.sql("SELECT COUNT(*) FROM dbo.plan_clinical_notes WHERE student_id = ?")
                .param(studentCommitId).query(Integer.class).single();
        assertThat(clinicalCount).isZero();
    }

    @Test
    void tier1TeacherReceives403AndDirectorCanUploadPdfAndDiscardDraft() throws Exception {
        JdbcClient jdbc = JdbcClient.create(ds);

        // Director uploads a real %PDF-1.4 file via multipart/form-data
        Browser director = signedIn("director@transfer-intake.test");
        HttpResponse<String> dirIndex = director.get("/sped/transfer-intake");
        assertThat(dirIndex.statusCode()).isEqualTo(200);
        String dirCsrf = extractCsrf(dirIndex.body());

        byte[] minimalPdf = buildSimplePdf("Primary Disability Category: OHI\nEffective Date: 2026-09-15");
        HttpResponse<String> uploadResp = director.postMultipart(
                "/sped/transfer-intake/parse",
                dirCsrf,
                Map.of("studentId", String.valueOf(studentDiscardId)),
                "pdfFile",
                "Incoming_Transfer.pdf",
                "application/pdf",
                minimalPdf);
        assertThat(uploadResp.statusCode()).isEqualTo(303);
        String draftPath = resolveLocationPath(uploadResp.headers().firstValue("Location").orElseThrow());
        long draftId = Long.parseLong(draftPath.substring(draftPath.lastIndexOf('/') + 1));

        // Tier 1 teacher MUST receive 403 on EVERY Transfer IEP intake route
        Browser teacher = signedIn("teacher@transfer-intake.test");
        HttpResponse<String> teacherIndex = teacher.get("/sped/transfer-intake");
        assertThat(teacherIndex.statusCode()).isEqualTo(403);
        assertSecurityHeaders(teacherIndex);

        HttpResponse<String> teacherReview = teacher.get(draftPath);
        assertThat(teacherReview.statusCode()).isEqualTo(403);
        assertSecurityHeaders(teacherReview);

        // Grab a valid session CSRF from an allowed teacher page (/ui/privacy-blur or /students)
        HttpResponse<String> teacherStudent = teacher.get("/students/" + studentCommitId + "/sped");
        String teacherCsrf = extractCsrfOrEmpty(teacherStudent.body());
        if (!teacherCsrf.isEmpty()) {
            assertThat(teacher.post("/sped/transfer-intake/parse", Map.of(
                    "_csrf", teacherCsrf,
                    "studentId", String.valueOf(studentCommitId),
                    "pastedText", SAMPLE_PASTED_IEP)).statusCode()).isEqualTo(403);
            assertThat(teacher.post(draftPath + "/commit", Map.of(
                    "_csrf", teacherCsrf,
                    "staffAttested", "true")).statusCode()).isEqualTo(403);
            assertThat(teacher.post(draftPath + "/discard", Map.of(
                    "_csrf", teacherCsrf)).statusCode()).isEqualTo(403);
        }

        // Director discards the draft cleanly
        HttpResponse<String> reviewPage = director.get(draftPath);
        assertThat(reviewPage.statusCode()).isEqualTo(200);
        HttpResponse<String> discardResp = director.post(draftPath + "/discard", Map.of(
                "_csrf", extractCsrf(reviewPage.body())));
        assertThat(discardResp.statusCode()).isEqualTo(303);

        String status = jdbc.sql("SELECT review_status FROM dbo.transfer_iep_intake_drafts WHERE id = ?")
                .param(draftId).query(String.class).single();
        assertThat(status).isEqualTo(TransferIepDraftModels.STATUS_DISCARDED);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.support_plans WHERE student_id = ?")
                .param(studentDiscardId).query(Integer.class).single()).isZero();
    }

    // ---- Assertions & HTTP Helpers ---------------------------------------------------------------------

    private static void assertSecurityHeaders(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().firstValue("Vary")).hasValue("Cookie");
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    private static void assertHtmlHygiene(String html, String... studentNameParts) {
        String title = extractTitle(html);
        for (String part : studentNameParts) {
            assertThat(title).as("Zero student names in <title>").doesNotContain(part);
        }
        assertThat(INLINE_STYLE_ATTR.matcher(html).find()).as("Zero inline style=").isFalse();
        assertThat(INLINE_EVENT_ATTR.matcher(html).find()).as("Zero inline on*= handlers").isFalse();
        assertThat(INLINE_SCRIPT_TAG.matcher(html).find()).as("Zero inline <script>").isFalse();
        assertThat(SVG_TAG.matcher(html).find()).as("Zero inline <svg>").isFalse();

        Matcher h1 = H1_TAG.matcher(html);
        int h1Count = 0;
        while (h1.find()) {
            h1Count++;
        }
        assertThat(h1Count).as("Single <h1> per page").isEqualTo(1);

        String lower = html.toLowerCase(Locale.ROOT);
        assertThat(lower).doesNotContain("#007278").doesNotContain("#077568").doesNotContain("--ui-teal");
        for (String banned : BANNED_WORDS) {
            assertThat(html).as("Zero banned word '%s'", banned).doesNotContain(banned);
        }
    }

    private static String extractTitle(String html) {
        Matcher m = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(m.find()).as("<title> present").isTrue();
        return m.group(1);
    }

    private static String extractCsrf(String html) {
        String token = extractCsrfOrEmpty(html);
        assertThat(token).as("CSRF hidden field present").isNotEmpty();
        return token;
    }

    private static String extractCsrfOrEmpty(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"|value=\"([^\"]+)\"[^>]*name=\"_csrf\"")
                .matcher(html);
        if (!m.find()) {
            return "";
        }
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    private static String resolveLocationPath(String location) {
        if (location.startsWith("http://") || location.startsWith("https://")) {
            URI uri = URI.create(location);
            String query = uri.getRawQuery();
            return query == null || query.isEmpty() ? uri.getRawPath() : uri.getRawPath() + "?" + query;
        }
        return location;
    }

    private static byte[] buildSimplePdf(String text) {
        StringBuilder stream = new StringBuilder("BT\n/F1 12 Tf\n72 720 Td\n");
        String[] lines = text.split("\n");
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                stream.append("T*\n");
            }
            String esc = lines[i].replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)");
            stream.append("(").append(esc).append(") Tj\n");
        }
        stream.append("ET\n");
        byte[] content = stream.toString().getBytes(StandardCharsets.ISO_8859_1);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            out.write("%PDF-1.4\n".getBytes(StandardCharsets.US_ASCII));
            out.write("1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n".getBytes(StandardCharsets.US_ASCII));
            out.write("2 0 obj << /Type /Pages /Kids [3 0 R] /Count 1 >> endobj\n".getBytes(StandardCharsets.US_ASCII));
            out.write("3 0 obj << /Type /Page /Parent 2 0 R /Contents 4 0 R >> endobj\n".getBytes(StandardCharsets.US_ASCII));
            out.write(("4 0 obj << /Length " + content.length + " >>\nstream\n").getBytes(StandardCharsets.US_ASCII));
            out.write(content);
            out.write("\nendstream\nendobj\n%%EOF\n".getBytes(StandardCharsets.US_ASCII));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    private Browser signedIn(String email) throws Exception {
        Browser browser = new Browser();
        HttpResponse<String> signIn = browser.get("/sign-in");
        assertThat(signIn.statusCode()).isEqualTo(200);
        OTP_CODES.remove(email.toLowerCase(Locale.ROOT));
        HttpResponse<String> sent = browser.post("/sign-in/email",
                Map.of("_csrf", extractCsrf(signIn.body()), "email", email));
        assertThat(sent.statusCode()).isEqualTo(200);
        String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
        assertThat(code).as("OTP for %s", email).isNotBlank();
        HttpResponse<String> verified = browser.post("/sign-in/email/verify",
                Map.of("_csrf", extractCsrf(sent.body()), "email", email, "code", code));
        assertThat(verified.statusCode()).isIn(302, 303);
        return browser;
    }

    private final class Browser {
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final String clientIp = "198.51.100." + (int) (Math.random() * 200 + 10);

        HttpResponse<String> get(String pathOrUrl) throws Exception {
            String path = resolveLocationPath(pathOrUrl);
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.GET().build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            for (Map.Entry<String, String> entry : form.entrySet()) {
                if (!body.isEmpty()) {
                    body.append('&');
                }
                body.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
            }
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        HttpResponse<String> postMultipart(
                String path,
                String csrfToken,
                Map<String, String> fields,
                String fileField,
                String filename,
                String contentType,
                byte[] fileBytes) throws Exception {
            String boundary = "----HydrogenTransferIepBoundary9941";
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Map<String, String> allFields = new LinkedHashMap<>();
            allFields.put("_csrf", csrfToken);
            allFields.putAll(fields);
            for (Map.Entry<String, String> entry : allFields.entrySet()) {
                out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(("Content-Disposition: form-data; name=\"" + entry.getKey() + "\"\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write((entry.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
            }
            out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Disposition: form-data; name=\"" + fileField + "\"; filename=\"" + filename + "\"\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(fileBytes);
            out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("X-CSRF-TOKEN", csrfToken)
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()));
            applyCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            captureCookies(resp);
            return resp;
        }

        private void applyCookies(HttpRequest.Builder req) {
            if (!cookies.isEmpty()) {
                List<String> pairs = new ArrayList<>();
                cookies.forEach((k, v) -> pairs.add(k + "=" + v));
                req.header("Cookie", String.join("; ", pairs));
            }
        }

        private void captureCookies(HttpResponse<?> resp) {
            for (String setCookie : resp.headers().allValues("Set-Cookie")) {
                String pair = setCookie.split(";", 2)[0].trim();
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String val = pair.substring(eq + 1).trim();
                    if (val.isEmpty() || setCookie.contains("Max-Age=0")) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, val);
                    }
                }
            }
        }
    }

    private static long createEnrolledStudent(JdbcClient jdbc, String sisId, String first, String last) {
        String digits = sisId.replaceAll("\\D", "");
        String uic = "95" + "0".repeat(Math.max(0, 8 - digits.length())) + digits;
        if (uic.length() > 10) {
            uic = uic.substring(0, 10);
        }
        long sid = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, birth_date, status)
                VALUES (%d, N'%s', N'%s', N'%s', N'%s', N'%s', N'10', '%s', N'active')
                """.formatted(schoolId, sisId, uic, uic,
                        first, last, TODAY.minusYears(15)));
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                VALUES (?, ?, ?, N'10', 1, N'home', 1.00, ?, N'active')
                """).params(sid, schoolId, schoolYearId, Date.valueOf(TODAY.minusDays(60))).update();
        return sid;
    }

    private static long createUserWithRole(
            JdbcClient jdbc, String email, String displayName, String roleKey, Long assignedSchoolId) {
        long userId = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        long roleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = ?")
                .param(roleKey).query(Long.class).single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(userId, roleId, assignedSchoolId).update();
        return userId;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                DISTRICT_SLUG,
                "Pinecrest Public Schools",
                Set.of(HOST),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        SpedDomainConfig.class,
        TransferIepIntakeConfig.class,
        EnrollmentDomainConfig.class,
        StudentScopeService.class,
        HomeReachService.class,
        ShellNavigation.class,
        UiShellRegistry.class,
        UiShellRepository.class,
        UiShellFilter.class,
        SpedWeb.class,
        SpedController.class,
        SpedStudioController.class,
        TransferIepIntakeController.class,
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

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            DataSource ops = new DriverManagerDataSource(
                    SharedSqlServer.jdbcUrl(dbOpsName), SharedSqlServer.username(), SharedSqlServer.password());
            return OpsDataSourceProvider.multi(ops);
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
        TrustedProxyMatcher trustedProxyMatcher() {
            return new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128"));
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry, TrustedProxyMatcher proxies) {
            return new DistrictRoutingFilter(registry, proxies);
        }

        @Bean
        OtpDelivery otpDelivery() {
            return (districtSlug, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
