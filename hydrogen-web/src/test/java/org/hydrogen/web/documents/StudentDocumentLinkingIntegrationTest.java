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
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
import org.hydrogen.domain.documents.StudentDocumentLinkService;
import org.hydrogen.domain.documents.StudentDocumentModels;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentSummary;
import org.hydrogen.domain.documents.StudentDocumentModels.UploadDocumentRequest;
import org.hydrogen.domain.documents.StudentDocumentService;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.health.HealthDomainConfig;
import org.hydrogen.domain.preenrollment.PreEnrollmentDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.sped.SpedDomainConfig;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.health.SchoolHealthController;
import org.hydrogen.web.preenrollment.PreEnrollmentController;
import org.hydrogen.web.security.HydrogenAuthentication;
import org.hydrogen.web.sped.SpedController;
import org.hydrogen.web.sped.SpedWeb;
import org.hydrogen.web.students.StudentFrame;
import org.hydrogen.web.students.StudentGuardiansController;
import org.hydrogen.web.students.StudentWeb;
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
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Live SQL Server end-to-end integration tests for cross-module student document linking ({@code T1-03}, {@code V082}):
 * <ul>
 *   <li>Uploading verification proofs onto a pre-enrollment packet via {@code POST /pre-enrollment/{id}/documents};</li>
 *   <li>Atomic packet promotion transferring packet documents onto {@code promoted_student_id} with immutable
 *       {@code promote} chain-of-custody events;</li>
 *   <li>Linked document surfacing and strict tier gating on Health, Special Education, and Guardians tabs for
 *       authorized vs. unauthorized roles;</li>
 *   <li>FERPA {@link AccessLogRouteSweep#assertNoViolations(RequestMappingHandlerMapping)}, zero student names in
 *       {@code <title>}, zero banned words, and zero inline styles.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = StudentDocumentLinkingIntegrationTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.documents.kek=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            "hydrogen.health.clinical-notes.kek=BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
            "hydrogen.sped.clinical-notes.kek=c3BlZC13ZWItdGVzdC1vbmx5LWtlay0zMi1ieXRlcyE="
        })
class StudentDocumentLinkingIntegrationTest {

    private static final String HOST = "doclink-w.test";
    private static final String SLUG = "doclink-w";
    private static final byte[] VALID_PDF =
            "%PDF-1.4\n%hydrogen-doc-linking-test\n%%EOF\n".getBytes(StandardCharsets.US_ASCII);
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static TenantPoolManager testPools;

    private static long schoolA;
    private static long registrar;
    private static long nurse;
    private static long spedDirector;
    private static long teacher;
    private static long clerk;
    private static long linkedStudentId;
    private static long linkedPlanId;
    private static long linkedGuardianId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    StudentDocumentService documentService;

    @Autowired
    StudentDocumentLinkService documentLinkService;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("doc_link_web");
        tenant = new TenantDescriptor(
                SLUG, "Oakwood Public Schools", Set.of(HOST),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(tenant.jdbcUrl());
        ds.setUsername(tenant.username());
        ds.setPassword(tenant.password());
        ds.setMaximumPoolSize(8);

        JdbcClient jdbc = JdbcClient.create(ds);
        long districtId = insert(jdbc,
                "INSERT INTO dbo.districts (slug, name) VALUES (N'" + SLUG + "', N'Oakwood Public Schools')");
        long yearId = insert(jdbc,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        schoolA = insert(jdbc,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) "
                        + "VALUES (" + districtId + ", N'Oakwood High', N'05101')");

        registrar = userWithRole(jdbc, "reg@doclink.test", "Riley Registrar", "registrar", schoolA);
        nurse = userWithRole(jdbc, "nurse@doclink.test", "Nora Nurse", "school_nurse", null);
        spedDirector = userWithRole(jdbc, "sped@doclink.test", "Dana Director", "sped_director", null);
        teacher = userWithRole(jdbc, "teacher@doclink.test", "Tessa Teacher", "teacher", schoolA);
        clerk = userWithRole(jdbc, "clerk@doclink.test", "Clara Clerk", "attendance_clerk", schoolA);

        // Seed an active student with section enrollment (so teacher has Tier-1 reach), an active IEP plan,
        // and an active guardian link so Health, SPED, and Guardians tabs can all be exercised live.
        linkedStudentId = insert(jdbc, """
                INSERT INTO dbo.students (
                    school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status
                )
                VALUES (%d, N'DL-1001', N'8810203040', N'8810203040', N'Mateo', N'Vargas', '2012-03-14', N'09', N'active')
                """.formatted(schoolA));
        jdbc.sql("""
                INSERT INTO dbo.enrollments (
                    student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte
                )
                VALUES (?, ?, ?, N'09', '2026-08-25', N'active', 1, N'home', 1.00)
                """).params(linkedStudentId, schoolA, yearId).update();

        long courseId = insert(jdbc,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title) "
                        + "VALUES (" + districtId + ", " + schoolA + ", N'ENG9', N'English 9')");
        long sectionId = insert(jdbc,
                "INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, active) "
                        + "VALUES (" + yearId + ", " + schoolA + ", " + courseId + ", N'01', 1)");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, active) VALUES (?, ?, 1)")
                .params(sectionId, teacher).update();
        LocalDate today = LocalDate.now();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                .params(linkedStudentId, sectionId, java.sql.Date.valueOf(today.minusDays(5))).update();

        linkedPlanId = insert(jdbc, """
                INSERT INTO dbo.support_plans (
                    student_id, school_id, plan_type, status, effective_on, annual_review_due_on,
                    case_manager_user_id, primary_disability_code, lre_code
                )
                VALUES (%d, %d, N'iep', N'active', '2026-09-01', '2027-09-01', %d, N'SLD', N'LRE-80')
                """.formatted(linkedStudentId, schoolA, spedDirector));
        jdbc.sql("""
                INSERT INTO dbo.plan_accommodations (
                    support_plan_id, category, description, applies_to_host_schools, active, sort_order
                )
                VALUES (?, N'testing', N'Extended time on assessments', 1, 1, 10)
                """).param(linkedPlanId).update();

        linkedGuardianId = insert(jdbc, """
                INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_phone_kind)
                VALUES (N'Elena', N'Vargas', N'elena.vargas@family.test', N'734-555-0142', N'mobile')
                """);
        jdbc.sql("""
                INSERT INTO dbo.student_guardians (
                    student_id, guardian_id, relationship, educational_rights, lives_with, emergency_priority, flags_json
                )
                VALUES (?, ?, N'Mother', 1, 1, 1, N'[]')
                """).params(linkedStudentId, linkedGuardianId).update();
    }

    @AfterAll
    static void tearDown() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        if (ds != null) {
            ds.close();
            ds = null;
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void allCrossModuleDocumentRoutesPassFerpaAccessLogRouteSweep() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
        assertThat(AccessLogRouteSweep.protectedHandlerCount(handlerMapping)).isGreaterThan(0);
    }

    @Test
    void preEnrollmentProofUploadTransfersToPromotedStudentOnEnrollment() throws Exception {
        // 1. Registrar creates a pre-enrollment packet.
        HttpResponse<String> created = postForm(registrar, "/pre-enrollment",
                "schoolId=" + schoolA
                        + "&studentFirstName=Sofia&studentLastName=Keller"
                        + "&birthDate=2013-06-22&gradeLevel=08"
                        + "&requestedEntryDate=2026-09-10&entryCode=E1"
                        + "&streetLine1=" + enc("742 Evergreen Terrace")
                        + "&city=Oakwood&stateCode=MI&postalCode=48170"
                        + "&guardianFirstName=Hannah&guardianLastName=Keller&guardianRelationship=Mother"
                        + "&submitImmediately=true");
        assertThat(created.statusCode()).isEqualTo(302);
        String packetPath = URI.create(created.headers().firstValue("Location").orElseThrow()).getPath();
        long packetId = Long.parseLong(packetPath.substring(packetPath.lastIndexOf('/') + 1));

        // 2. Registrar uploads both a Tier-3 birth certificate and a Tier-2 immunization proof onto the packet.
        Map<String, String> birthFields = new LinkedHashMap<>();
        birthFields.put("categoryKey", "birth_certificate");
        birthFields.put("title", "PRE_ENR_CERTIFIED_BIRTH_CERT");
        birthFields.put("documentDate", "2026-08-20");
        HttpResponse<String> birthUpload = postMultipart(
                registrar, packetPath + "/documents", birthFields,
                "file", "birth_cert.pdf", "application/pdf", VALID_PDF);
        assertThat(birthUpload.statusCode()).isEqualTo(302);
        assertThat(birthUpload.headers().firstValue("Location").orElse("")).contains("notice=");

        Map<String, String> immFields = new LinkedHashMap<>();
        immFields.put("categoryKey", "immunization_record");
        immFields.put("title", "PRE_ENR_MCIR_IMM_PROOF");
        immFields.put("documentDate", "2026-08-21");
        HttpResponse<String> immUpload = postMultipart(
                registrar, packetPath + "/documents", immFields,
                "file", "mcir_proof.pdf", "application/pdf", VALID_PDF);
        assertThat(immUpload.statusCode()).isEqualTo(302);

        // Unauthorized teacher cannot upload documents onto a pre-enrollment packet.
        HttpResponse<String> teacherUpload = postMultipart(
                teacher, packetPath + "/documents", birthFields,
                "file", "birth_cert.pdf", "application/pdf", VALID_PDF);
        assertThat(teacherUpload.statusCode()).isEqualTo(403);

        // 3. Packet view renders both attached proofs before promotion, with no-store headers & zero title PII.
        HttpResponse<String> beforePromote = get(registrar, packetPath);
        assertThat(beforePromote.statusCode()).isEqualTo(200);
        assertThat(beforePromote.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(beforePromote.body())
                .contains("PRE_ENR_CERTIFIED_BIRTH_CERT")
                .contains("PRE_ENR_MCIR_IMM_PROOF");
        assertTitleHasNoStudentName(beforePromote.body(), "Sofia", "Keller");
        assertUiAndCopyHygiene(beforePromote.body());

        JdbcClient jdbc = JdbcClient.create(ds);
        Integer prePromoteUnassigned = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.student_documents
                WHERE pre_enrollment_packet_id = ? AND student_id IS NULL AND status = N'active'
                """).param(packetId).query(Integer.class).single();
        assertThat(prePromoteUnassigned).isEqualTo(2);

        // 4. Verify required checklist items and promote packet into live SIS.
        for (String key : List.of("residency_proof", "birth_certificate", "immunization_mcir")) {
            HttpResponse<String> chk = postForm(registrar, packetPath + "/checklist",
                    "itemKey=" + key + "&status=verified&notes=Verified");
            assertThat(chk.statusCode()).isEqualTo(302);
        }
        HttpResponse<String> approved = postForm(registrar, packetPath + "/approve",
                "reviewNotes=" + enc("Verified all proofs"));
        assertThat(approved.statusCode()).isEqualTo(302);

        Long promotedStudentId = jdbc.sql("SELECT promoted_student_id FROM dbo.pre_enrollment_packets WHERE id = ?")
                .param(packetId).query(Long.class).single();
        assertThat(promotedStudentId).isNotNull().isPositive();

        // 5. Verify both documents transferred automatically onto promoted_student_id with promote events.
        Integer promotedDocCount = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.student_documents
                WHERE pre_enrollment_packet_id = ? AND student_id = ? AND status = N'active'
                """).params(packetId, promotedStudentId).query(Integer.class).single();
        assertThat(promotedDocCount).isEqualTo(2);

        Integer promoteEventCount = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.student_document_events
                WHERE student_id = ? AND event_kind = N'promote'
                """).param(promotedStudentId).query(Integer.class).single();
        assertThat(promoteEventCount).isEqualTo(2);

        // 6. Promoted packet page deep-links into the student's cumulative folder, and Health tab shows the promoted MCIR proof.
        HttpResponse<String> afterPromote = get(registrar, packetPath);
        assertThat(afterPromote.statusCode()).isEqualTo(200);
        assertThat(afterPromote.body())
                .contains("/students/" + promotedStudentId + "/documents")
                .contains("PRE_ENR_CERTIFIED_BIRTH_CERT");

        HttpResponse<String> nurseHealth = get(nurse, "/students/" + promotedStudentId + "/health");
        assertThat(nurseHealth.statusCode()).isEqualTo(200);
        assertThat(nurseHealth.body())
                .contains("PRE_ENR_MCIR_IMM_PROOF")
                .contains("/students/" + promotedStudentId + "/documents?category=immunization_record");

        // 7. FERPA access log captured the pre-enrollment document upload action.
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() ->
                jdbc.sql("SELECT COUNT(*) FROM dbo.access_log_entries WHERE action = N'pre_enrollment_document_upload' AND user_id = ?")
                        .param(registrar).query(Integer.class).single() > 0);
    }

    @Test
    void healthSpedAndGuardiansTabsHonorTierGatingForLinkedDocuments() throws Exception {
        // Upload one document for each cross-module category onto linkedStudentId.
        DocumentSummary healthDoc = documentService.uploadDocument(ds, SLUG, registrar, new UploadDocumentRequest(
                linkedStudentId, null, schoolA,
                "immunization_record", null,
                "LINKED_HEALTH_IMM_2026", "immunization_2026.pdf", "application/pdf", VALID_PDF,
                LocalDate.of(2026, 8, 15), null,
                StudentDocumentModels.LINK_HEALTH_IMMUNIZATION, null));
        DocumentSummary spedDoc = documentService.uploadDocument(ds, SLUG, registrar, new UploadDocumentRequest(
                linkedStudentId, null, schoolA,
                "iep_consent", null,
                "LINKED_SPED_IEP_CONSENT_2026", "iep_signed_consent.pdf", "application/pdf", VALID_PDF,
                LocalDate.of(2026, 9, 1), null,
                StudentDocumentModels.LINK_SUPPORT_PLAN, linkedPlanId));
        DocumentSummary custodyDoc = documentService.uploadDocument(ds, SLUG, registrar, new UploadDocumentRequest(
                linkedStudentId, null, schoolA,
                "custody_court_order", null,
                "LINKED_CUSTODY_COURT_ORDER_2026", "custody_order_2026.pdf", "application/pdf", VALID_PDF,
                LocalDate.of(2026, 7, 1), LocalDate.of(2027, 7, 1),
                StudentDocumentModels.LINK_STUDENT_GUARDIAN, linkedGuardianId));

        assertThat(healthDoc.id()).isPositive();
        assertThat(spedDoc.id()).isPositive();
        assertThat(custodyDoc.id()).isPositive();

        // Direct link-service query check for linked entity lookup.
        assertThat(documentLinkService.listByLinkedEntity(
                ds, spedDirector, linkedStudentId, StudentDocumentModels.LINK_SUPPORT_PLAN, linkedPlanId))
                .extracting(DocumentSummary::title)
                .contains("LINKED_SPED_IEP_CONSENT_2026");

        // ---- Health Tab: school_nurse sees immunization doc; Tier-1 teacher does NOT ----
        HttpResponse<String> nurseHealth = get(nurse, "/students/" + linkedStudentId + "/health");
        assertThat(nurseHealth.statusCode()).isEqualTo(200);
        assertThat(nurseHealth.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(nurseHealth.body())
                .contains("LINKED_HEALTH_IMM_2026")
                .contains("/students/" + linkedStudentId + "/documents?category=immunization_record");
        assertTitleHasNoStudentName(nurseHealth.body(), "Mateo", "Vargas");
        assertUiAndCopyHygiene(nurseHealth.body());

        HttpResponse<String> teacherHealth = get(teacher, "/students/" + linkedStudentId + "/health");
        assertThat(teacherHealth.statusCode()).isEqualTo(200);
        assertThat(teacherHealth.body())
                .doesNotContain("LINKED_HEALTH_IMM_2026")
                .doesNotContain("Linked health documents");

        // ---- SPED Tab: sped_director sees IEP consent doc; Tier-1 teacher does NOT ----
        HttpResponse<String> directorSped = get(spedDirector, "/students/" + linkedStudentId + "/sped");
        assertThat(directorSped.statusCode()).isEqualTo(200);
        assertThat(directorSped.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(directorSped.body())
                .contains("LINKED_SPED_IEP_CONSENT_2026")
                .contains("/students/" + linkedStudentId + "/documents?category=iep_consent");
        assertTitleHasNoStudentName(directorSped.body(), "Mateo", "Vargas");
        assertUiAndCopyHygiene(directorSped.body());

        HttpResponse<String> teacherSped = get(teacher, "/students/" + linkedStudentId + "/sped");
        assertThat(teacherSped.statusCode()).isEqualTo(200);
        assertThat(teacherSped.body())
                .doesNotContain("LINKED_SPED_IEP_CONSENT_2026")
                .doesNotContain("Signed IEP")
                .doesNotContain("/documents?category=iep_consent");

        // ---- Guardians Tab: registrar sees Tier-3 custody order; attendance_clerk & teacher do NOT ----
        HttpResponse<String> registrarGuardians = get(registrar, "/students/" + linkedStudentId + "/guardians");
        assertThat(registrarGuardians.statusCode()).isEqualTo(200);
        assertThat(registrarGuardians.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(registrarGuardians.body())
                .contains("LINKED_CUSTODY_COURT_ORDER_2026")
                .contains("/students/" + linkedStudentId + "/documents?category=custody_court_order");
        assertTitleHasNoStudentName(registrarGuardians.body(), "Mateo", "Vargas");
        assertUiAndCopyHygiene(registrarGuardians.body());

        HttpResponse<String> clerkGuardians = get(clerk, "/students/" + linkedStudentId + "/guardians");
        assertThat(clerkGuardians.statusCode()).isEqualTo(200);
        assertThat(clerkGuardians.body())
                .doesNotContain("LINKED_CUSTODY_COURT_ORDER_2026")
                .doesNotContain("Custody &amp; Court Order Documents")
                .doesNotContain("/documents?category=custody_court_order");

        HttpResponse<String> teacherGuardians = get(teacher, "/students/" + linkedStudentId + "/guardians");
        assertThat(teacherGuardians.statusCode()).isIn(200, 403);
        assertThat(teacherGuardians.body())
                .doesNotContain("LINKED_CUSTODY_COURT_ORDER_2026")
                .doesNotContain("/documents?category=custody_court_order");
    }

    // ---- HTTP & Assertion Helpers ----------------------------------------------------------------------

    private HttpResponse<String> get(long userId, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Test-User", Long.toString(userId))
                .GET()
                .build();
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postForm(long userId, String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Test-User", Long.toString(userId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postMultipart(
            long userId,
            String path,
            Map<String, String> fields,
            String fileField,
            String filename,
            String contentType,
            byte[] fileBytes) throws Exception {
        String boundary = "----HydrogenDocLinkBoundary7MA4YWxkTrZu0gW";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Disposition: form-data; name=\"" + entry.getKey() + "\"\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
            out.write("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"" + fileField + "\"; filename=\"" + filename + "\"\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(fileBytes);
        out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Test-User", Long.toString(userId))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()))
                .build();
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static void assertTitleHasNoStudentName(String html, String firstName, String lastName) {
        Matcher matcher = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(matcher.find()).as("page has <title>").isTrue();
        assertThat(matcher.group(1)).doesNotContain(firstName).doesNotContain(lastName);
    }

    private static void assertUiAndCopyHygiene(String html) {
        String lower = html.toLowerCase(Locale.ROOT);
        for (String word : BANNED_WORDS) {
            assertThat(lower).as("banned word: %s", word).doesNotContain(word.toLowerCase(Locale.ROOT));
        }
        assertThat(lower).doesNotContain("style=\"");
        assertThat(lower).doesNotContain("<svg");
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static long userWithRole(
            JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        long roleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = ?")
                .param(roleKey).query(Long.class).single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(uid, roleId, schoolId).update();
        return uid;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    // ---- Test Spring Boot Application ------------------------------------------------------------------

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
        "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration"
    })
    @Import({
        EnrollmentDomainConfig.class,
        PreEnrollmentDomainConfig.class,
        HealthDomainConfig.class,
        SpedDomainConfig.class,
        StudentScopeService.class,
        StudentDocumentAccessService.class,
        StudentDocumentService.class,
        StudentDocumentLinkService.class,
        PreEnrollmentController.class,
        SchoolHealthController.class,
        SpedWeb.class,
        SpedController.class,
        StudentWeb.class,
        StudentFrame.ContextSupport.class,
        StudentGuardiansController.class,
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
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return HOST.equals(normalizedHost) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return SLUG.equals(slug) ? Optional.of(tenant) : Optional.empty();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return List.of(tenant);
                }
            };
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
        @Order(Ordered.HIGHEST_PRECEDENCE + 20)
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
                                uid, SLUG, "u" + uid + "@doclink.test", "User " + uid,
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
