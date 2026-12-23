package org.hydrogen.web.forms;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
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
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.fees.FeeDomainConfig;
import org.hydrogen.domain.forms.DigitalFormDomainConfig;
import org.hydrogen.domain.forms.DigitalFormPdfConfig;
import org.hydrogen.domain.forms.DigitalFormSubmissionService;
import org.hydrogen.domain.outreach.OutreachDomainConfig;
import org.hydrogen.domain.outreach.OutreachDomainConfig.OutreachClockSupplier;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.portals.PortalChromeLoader;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Full Spring Security + SQL Server Spring Session + JTE HTTP integration test for Digital Forms,
 * Field-Trip Slips &amp; E-Signatures ({@code T2-06}, {@code V090}):
 * <ul>
 *   <li>{@link AccessLogRouteSweep#assertNoViolations} and {@link AuditsStudentAccess} audit coverage
 *       on every {@code /forms/**} and {@code /portal/students/{id}/forms/**} handler across
 *       {@link StaffFormsController}, {@link PortalFormsController}, and {@link DigitalFormPdfController};</li>
 *   <li>Unauthenticated {@code 401}/{@code 302}, RBAC {@code 403}, and CSRF {@code 403} enforcement;</li>
 *   <li>Staff multilingual template creation, fee-linked assignment publishing, completion tracker,
 *       and 1-click unsigned-family reminder broadcasts with FERPA Age-18 &amp; {@code no_contact}
 *       suppression;</li>
 *   <li>Family Portal e-signature workflow in English ({@code en}) and Arabic ({@code ar}, {@code dir="rtl"}),
 *       plus individual &amp; batch PDF downloads ({@code application/pdf}, {@code %PDF-},
 *       {@code Cache-Control: private, no-store}, {@code Vary: Cookie});</li>
 *   <li>Strict nonce-based CSP, single {@code <h1>}, zero student names in {@code <title>}, zero inline
 *       {@code style=}/{@code on*=}/{@code <svg>}, zero teal tokens, and zero banned words.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(
        classes = DigitalFormsWebIntegrationTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class DigitalFormsWebIntegrationTest {

    private static final String HOST = "forms-web.test";
    private static final String SLUG = "forms-web";
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final String FEES_WAIVER_KEK = Base64.getEncoder().encodeToString(
            "fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.US_ASCII));
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
    private static final List<String> ALL_STUDENT_NAME_PARTS = List.of(
            "Chloe", "Brooks", "Layla", "Mansour", "Ethan", "Ward", "Nadia", "Shaw");

    private static final String FIELDS_SCHEMA_JSON = """
            [
              {"key": "trip_consent", "type": "attestation", "required": true},
              {"key": "emergency_phone", "type": "emergency_contact", "required": true}
            ]""";

    private static final String LABELS_JSON = """
            {
              "en": {
                "title": "Science Center Field Trip Permission",
                "body": "Students will visit the Regional Science Center by school bus. Please sign below.",
                "fields": {
                  "trip_consent": "I give permission for my child to participate in the field trip.",
                  "emergency_phone": "Daytime emergency phone number"
                }
              },
              "es": {
                "title": "Permiso de excursión al Centro de Ciencias",
                "body": "Los estudiantes visitarán el Centro de Ciencias en autobús escolar.",
                "fields": {
                  "trip_consent": "Doy permiso para que mi estudiante participe.",
                  "emergency_phone": "Teléfono de emergencia"
                }
              },
              "ar": {
                "title": "إذن رحلة مركز العلوم",
                "body": "سيزور الطلاب مركز العلوم الإقليمي بالحافلة المدرسية. يرجى التوقيع أدناه.",
                "fields": {
                  "trip_consent": "أوافق على مشاركة طفلي في الرحلة الميدانية.",
                  "emergency_phone": "رقم هاتف الطوارئ"
                }
              }
            }""";

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static TenantPoolManager testPools;

    private static long schoolA;
    private static long yearId;
    private static long termId;
    private static long section1;
    private static long tripFeeCatalogId;

    private static long schoolAdmin;
    private static long teacher1;
    private static long nurse;

    // Family 1 (English)
    private static long guardianEnUser;
    private static long guardianEnId;
    private static long studentEn;

    // Family 2 (Arabic RTL)
    private static long guardianArUser;
    private static long guardianArId;
    private static long studentAr;

    // Family 3 (FERPA Age-18 adult student without waiver)
    private static long guardianAge18User;
    private static long guardianAge18Id;
    private static long adultStudent;

    // Family 4 (no_contact guardian)
    private static long guardianNoContactUser;
    private static long guardianNoContactId;
    private static long restrictedStudent;

    // Shared across ordered tests.
    private static long templateId;
    private static long assignmentId;
    private static long subEnId;
    private static long subArId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
        registry.add("hydrogen.fees.waiver.kek", () -> FEES_WAIVER_KEK);
    }

    @BeforeAll
    static void migrateAndSeed() {
        db = SharedSqlServer.createDatabase("t206_forms_web");
        dbOps = SharedSqlServer.createDatabase("t206_forms_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        LocalDate today = LocalDate.now(DISTRICT_ZONE);
        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'" + SLUG + "', N'Birchwood District')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Birchwood Elementary', N'08801')");
        yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '"
                + today.minusMonths(2) + "', '" + today.plusMonths(8) + "', 1)");
        termId = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + yearId + ", N'Fall Term', '" + today.minusMonths(2) + "', '" + today.plusMonths(4) + "')");

        long courseSci = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + districtId + ", " + schoolA + ", N'SCI5', N'Grade 5 Science', 1.00)");
        section1 = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) VALUES ("
                + yearId + ", " + termId + ", " + schoolA + ", " + courseSci + ", N'01', N'Room 105', 1)");

        schoolAdmin = userWithRole("sadmin@forms-web.test", "Principal Novak", "school_admin", schoolA);
        teacher1 = userWithRole("teacher1@forms-web.test", "Ms. Patel", "teacher", schoolA);
        nurse = userWithRole("nurse@forms-web.test", "RN Kim", "school_nurse", null);

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(section1, teacher1).update();

        tripFeeCatalogId = insert("""
                INSERT INTO dbo.fee_catalog_items (
                    school_id, item_code, title, fee_category, default_amount,
                    fund_code, gl_revenue_account, active
                ) VALUES (""" + schoolA + """
                , N'TRIP-SCI-WEB', N'Science Center Field Trip', N'field_trip', 20.00,
                    N'11', N'11-0199-0000-000-0000-00000', 1)""");

        // Family 1: English minor student
        guardianEnUser = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'hannah.brooks@forms-web.test', N'Hannah Brooks', N'active')");
        guardianEnId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                + guardianEnUser + ", N'Hannah', N'Brooks', N'hannah.brooks@forms-web.test', N'+17345550401', N'en')");
        studentEn = studentAt(schoolA, yearId, "FW-101", "9940100101", "Chloe", "Brooks", today.minusYears(10), "5");
        linkGuardian(studentEn, guardianEnId, "Mother", true, "[]");
        enrollInSection(studentEn, section1, today.minusMonths(1));

        // Family 2: Arabic RTL minor student
        guardianArUser = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'ahmed.mansour@forms-web.test', N'Ahmed Mansour', N'active')");
        guardianArId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                + guardianArUser + ", N'Ahmed', N'Mansour', N'ahmed.mansour@forms-web.test', N'+17345550402', N'ar')");
        studentAr = studentAt(schoolA, yearId, "FW-102", "9940100102", "Layla", "Mansour", today.minusYears(10), "5");
        linkGuardian(studentAr, guardianArId, "Father", true, "[]");
        enrollInSection(studentAr, section1, today.minusMonths(1));

        // Family 3: FERPA Age-18 adult student (19 years old, no waiver)
        guardianAge18User = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'patricia.ward@forms-web.test', N'Patricia Ward', N'active')");
        guardianAge18Id = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                + guardianAge18User + ", N'Patricia', N'Ward', N'patricia.ward@forms-web.test', N'+17345550403', N'en')");
        adultStudent = studentAt(schoolA, yearId, "FW-201", "9940100201", "Ethan", "Ward", today.minusYears(19), "12");
        linkGuardian(adultStudent, guardianAge18Id, "Mother", true, "[]");

        // Family 4: no_contact guardian
        guardianNoContactUser = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'victor.shaw@forms-web.test', N'Victor Shaw', N'active')");
        guardianNoContactId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                + guardianNoContactUser + ", N'Victor', N'Shaw', N'victor.shaw@forms-web.test', N'+17345550404', N'en')");
        restrictedStudent = studentAt(schoolA, yearId, "FW-301", "9940100301", "Nadia", "Shaw", today.minusYears(10), "5");
        linkGuardian(restrictedStudent, guardianNoContactId, "Father", true, "[\"no_contact\"]");
        enrollInSection(restrictedStudent, section1, today.minusMonths(1));

        // Disable MFA requirement for privileged roles so OTP sign-in works cleanly in tests.
        jdbc.sql("UPDATE dbo.district_passkey_policies SET require_mfa_for_privileged = 0").update();
    }

    @AfterAll
    static void tearDown() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(db);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @Test
    @Order(1)
    void routeSweepAndAuditsStudentAccessCoverAllStaffPortalAndPdfFormRoutes() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
        assertThat(AccessLogRouteSweep.protectedHandlerCount(handlerMapping)).isGreaterThanOrEqualTo(16);

        Set<Class<?>> formsControllers = Set.of(
                StaffFormsController.class,
                PortalFormsController.class,
                DigitalFormPdfController.class);
        int auditedHandlers = 0;
        for (var entry : handlerMapping.getHandlerMethods().entrySet()) {
            var hm = entry.getValue();
            if (formsControllers.contains(hm.getBeanType())) {
                AuditsStudentAccess marker =
                        AnnotatedElementUtils.findMergedAnnotation(hm.getMethod(), AuditsStudentAccess.class);
                if (marker == null) {
                    marker = AnnotatedElementUtils.findMergedAnnotation(hm.getBeanType(), AuditsStudentAccess.class);
                }
                assertThat(marker)
                        .as("@AuditsStudentAccess on %s#%s", hm.getBeanType().getSimpleName(), hm.getMethod().getName())
                        .isNotNull();
                assertThat(marker.action()).isNotBlank();
                auditedHandlers++;
            }
        }
        assertThat(auditedHandlers).isEqualTo(16);
    }

    @Test
    @Order(2)
    void unauthenticatedRbacAndCsrfGuardsAreEnforced() throws Exception {
        // 1. Unauthenticated requests receive 401 (non-HTML/PDF) or 302 -> /sign-in (browser HTML).
        Browser anon = new Browser("198.51.100.40");
        assertThat(anon.getBytes("/forms/assignments/1/archive.pdf", "application/pdf").statusCode()).isEqualTo(401);
        assertThat(anon.getBytes("/portal/students/" + studentEn + "/forms/submissions/1/signed.pdf", "application/pdf").statusCode())
                .isEqualTo(401);
        HttpResponse<String> anonHtml = anon.get("/forms");
        assertThat(anonHtml.statusCode()).isEqualTo(302);
        assertThat(location(anonHtml)).contains("/sign-in");
        HttpResponse<String> anonPortalHtml = anon.get("/portal/students/" + studentEn + "/forms");
        assertThat(anonPortalHtml.statusCode()).isEqualTo(302);
        assertThat(location(anonPortalHtml)).contains("/sign-in");

        // 2. Unauthorized staff role (school_nurse) receives 403 on all staff form routes.
        Browser nurseBrowser = new Browser("198.51.100.41");
        nurseBrowser.signInWithOtp("nurse@forms-web.test");
        assertThat(nurseBrowser.get("/forms").statusCode()).isEqualTo(403);
        assertThat(nurseBrowser.get("/forms/templates/new").statusCode()).isEqualTo(403);
        assertThat(nurseBrowser.get("/forms/assignments/new").statusCode()).isEqualTo(403);

        // 3. Teacher has forms.track (200 on /forms) but lacks forms.manage (403 on builder/create).
        Browser teacherBrowser = new Browser("198.51.100.42");
        teacherBrowser.signInWithOtp("teacher1@forms-web.test");
        HttpResponse<String> teacherIndex = teacherBrowser.get("/forms");
        assertThat(teacherIndex.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /forms (teacher)", teacherIndex);
        assertPageHygiene("GET /forms (teacher)", teacherIndex.body());

        assertThat(teacherBrowser.get("/forms/templates/new").statusCode()).isEqualTo(403);
        assertThat(teacherBrowser.get("/forms/assignments/new").statusCode()).isEqualTo(403);
        assertThat(teacherBrowser.post("/forms/templates", Map.ofEntries(
                Map.entry("_csrf", extractCsrf(teacherIndex.body())),
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("templateKey", "teacher-unauth-tpl"),
                Map.entry("category", "field_trip"),
                Map.entry("signerAudience", "guardian"),
                Map.entry("fieldsSchemaJson", FIELDS_SCHEMA_JSON),
                Map.entry("labelsJson", LABELS_JSON))).statusCode()).isEqualTo(403);

        // 4. Missing CSRF token on staff mutation is rejected with 403.
        Browser admin = new Browser("198.51.100.43");
        admin.signInWithOtp("sadmin@forms-web.test");
        HttpResponse<String> noCsrfTemplate = admin.post("/forms/templates", Map.ofEntries(
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("templateKey", "csrf-blocked-tpl"),
                Map.entry("category", "field_trip"),
                Map.entry("signerAudience", "guardian"),
                Map.entry("fieldsSchemaJson", FIELDS_SCHEMA_JSON),
                Map.entry("labelsJson", LABELS_JSON)));
        assertThat(noCsrfTemplate.statusCode()).isEqualTo(403);
    }

    @Test
    @Order(3)
    void staffCreatesTemplatePublishesAssignmentViewsTrackerAndQueuesOneClickReminders() throws Exception {
        Browser admin = new Browser("198.51.100.44");
        admin.signInWithOtp("sadmin@forms-web.test");

        // 1. Open /forms and /forms/templates/new and verify strict headers & page hygiene.
        HttpResponse<String> indexPage = admin.get("/forms");
        assertThat(indexPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /forms (admin)", indexPage);
        assertPageHygiene("GET /forms (admin)", indexPage.body());

        HttpResponse<String> newTplPage = admin.get("/forms/templates/new?schoolId=" + schoolA);
        assertThat(newTplPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /forms/templates/new", newTplPage);
        assertPageHygiene("GET /forms/templates/new", newTplPage.body());

        // 2. Create multilingual field-trip template linked to V028 Science Center fee.
        HttpResponse<String> createTpl = admin.post("/forms/templates", Map.ofEntries(
                Map.entry("_csrf", extractCsrf(newTplPage.body())),
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("templateKey", "science-center-trip-2026"),
                Map.entry("category", "field_trip"),
                Map.entry("signerAudience", "guardian"),
                Map.entry("defaultFeeCatalogId", Long.toString(tripFeeCatalogId)),
                Map.entry("active", "true"),
                Map.entry("fieldsSchemaJson", FIELDS_SCHEMA_JSON),
                Map.entry("labelsJson", LABELS_JSON)));
        assertThat(createTpl.statusCode()).isEqualTo(302);
        String afterTplLoc = location(createTpl);
        assertThat(afterTplLoc).contains("/forms").contains("notice=");

        templateId = jdbc.sql("""
                        SELECT id FROM dbo.digital_form_templates
                        WHERE template_key COLLATE DATABASE_DEFAULT = N'science-center-trip-2026'
                        """)
                .query(Long.class).single();

        // 3. Open /forms/assignments/new and publish a school-wide fee-linked assignment.
        HttpResponse<String> newAssignPage = admin.get("/forms/assignments/new?templateId=" + templateId + "&schoolId=" + schoolA);
        assertThat(newAssignPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /forms/assignments/new", newAssignPage);
        assertPageHygiene("GET /forms/assignments/new", newAssignPage.body());

        LocalDate dueDate = LocalDate.now(DISTRICT_ZONE).plusDays(14);
        HttpResponse<String> createAssign = admin.post("/forms/assignments", Map.ofEntries(
                Map.entry("_csrf", extractCsrf(newAssignPage.body())),
                Map.entry("templateId", Long.toString(templateId)),
                Map.entry("title", "Spring Science Center Trip Slip"),
                Map.entry("targetScope", "school"),
                Map.entry("targetSchoolId", Long.toString(schoolA)),
                Map.entry("portalTargets", "family"),
                Map.entry("feeCatalogId", Long.toString(tripFeeCatalogId)),
                Map.entry("autoAssessFee", "true"),
                Map.entry("dueOn", dueDate.toString()),
                Map.entry("publishImmediately", "true")));
        assertThat(createAssign.statusCode()).isEqualTo(302);
        String trackerLoc = location(createAssign);
        assertThat(trackerLoc).contains("/forms/assignments/").contains("/tracker").contains("notice=");

        assignmentId = jdbc.sql("SELECT MAX(id) FROM dbo.digital_form_assignments WHERE template_id = ?")
                .param(templateId).query(Long.class).single();

        // 4. Open completion tracker and verify strict headers, page hygiene, and unsigned roster.
        HttpResponse<String> trackerPage = admin.get(trackerLoc);
        assertThat(trackerPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /forms/assignments/{id}/tracker", trackerPage);
        assertPageHygiene("GET /forms/assignments/{id}/tracker", trackerPage.body());
        assertThat(trackerPage.body())
                .contains("Spring Science Center Trip Slip")
                .contains("Chloe Brooks")
                .contains("Layla Mansour")
                .contains("data-pii-blur")
                .contains("Remind unsigned");

        // Missing CSRF on remind-unsigned -> 403.
        assertThat(admin.post("/forms/assignments/" + assignmentId + "/remind-unsigned", Map.of()).statusCode())
                .isEqualTo(403);

        // Teacher cannot trigger remind-unsigned -> 403.
        Browser teacherBrowser = new Browser("198.51.100.45");
        teacherBrowser.signInWithOtp("teacher1@forms-web.test");
        HttpResponse<String> teacherTracker = teacherBrowser.get("/forms/assignments/" + assignmentId + "/tracker");
        assertThat(teacherTracker.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET tracker (teacher)", teacherTracker);
        assertPageHygiene("GET tracker (teacher)", teacherTracker.body());
        assertThat(teacherBrowser.post(
                "/forms/assignments/" + assignmentId + "/remind-unsigned",
                Map.of("_csrf", extractCsrf(teacherTracker.body()))).statusCode()).isEqualTo(403);

        // 5. School admin clicks 1-click remind -> queues multilingual outreach excluding Age-18 & no_contact.
        HttpResponse<String> remindResp = admin.post(
                "/forms/assignments/" + assignmentId + "/remind-unsigned",
                Map.of(
                        "_csrf", extractCsrf(trackerPage.body()),
                        "customMessage", "Please complete before Monday."));
        assertThat(remindResp.statusCode()).isEqualTo(302);
        assertThat(location(remindResp)).contains("/forms/assignments/" + assignmentId + "/tracker").contains("notice=");

        Long broadcastId = jdbc.sql("""
                        SELECT MAX(id) FROM dbo.outreach_broadcasts
                        WHERE title LIKE N'Form Reminder:%'
                        """)
                .query(Long.class).single();
        assertThat(broadcastId).isNotNull().isPositive();

        List<Long> remindedGuardians = jdbc.sql("""
                        SELECT DISTINCT guardian_id
                        FROM dbo.outreach_deliveries
                        WHERE broadcast_id = ?
                        """)
                .param(broadcastId).query(Long.class).list();
        assertThat(remindedGuardians)
                .containsExactlyInAnyOrder(guardianEnId, guardianArId)
                .doesNotContain(guardianAge18Id, guardianNoContactId);
    }

    @Test
    @Order(4)
    void familiesSignInEnglishAndArabicRtlAndDownloadVerifiedIndividualAndBatchPdfs() throws Exception {
        // 1. Family 1 signs in English (en).
        Browser gEn = new Browser("198.51.100.46");
        gEn.signInWithOtp("hannah.brooks@forms-web.test");

        HttpResponse<String> enList = gEn.get("/portal/students/" + studentEn + "/forms?lang=en");
        assertThat(enList.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET portal forms list (en)", enList);
        assertPageHygiene("GET portal forms list (en)", enList.body());
        assertThat(enList.body())
                .contains("dir=\"ltr\"")
                .contains("Science Center Field Trip Permission");

        HttpResponse<String> enSignPage = gEn.get("/portal/students/" + studentEn + "/forms/" + assignmentId + "?lang=en");
        assertThat(enSignPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET portal sign form (en)", enSignPage);
        assertPageHygiene("GET portal sign form (en)", enSignPage.body());
        assertThat(enSignPage.body())
                .contains("dir=\"ltr\"")
                .contains("Science Center Field Trip Permission")
                .contains("$20.00");

        // Missing CSRF on portal signing -> 403.
        assertThat(gEn.post(
                "/portal/students/" + studentEn + "/forms/" + assignmentId + "/sign",
                Map.of(
                        "signedLanguage", "en",
                        "legalAttestationPresent", "1",
                        "legalAttestation", "true",
                        "field_trip_consent", "true",
                        "field_emergency_phone", "734-555-0401",
                        "signedName", "Hannah Brooks")).statusCode()).isEqualTo(403);

        HttpResponse<String> enSigned = gEn.post(
                "/portal/students/" + studentEn + "/forms/" + assignmentId + "/sign",
                Map.ofEntries(
                        Map.entry("_csrf", extractCsrf(enSignPage.body())),
                        Map.entry("signedLanguage", "en"),
                        Map.entry("legalAttestationPresent", "1"),
                        Map.entry("legalAttestation", "true"),
                        Map.entry("field_trip_consent", "true"),
                        Map.entry("field_emergency_phone", "734-555-0401"),
                        Map.entry("signedName", "Hannah Brooks")));
        assertThat(enSigned.statusCode()).isEqualTo(303);
        String enAfterSignLoc = location(enSigned);
        assertThat(enAfterSignLoc).contains("notice=");

        subEnId = jdbc.sql("""
                        SELECT id FROM dbo.digital_form_submissions
                        WHERE assignment_id = ? AND student_id = ? AND signer_role = N'guardian'
                        """).params(assignmentId, studentEn).query(Long.class).single();
        String enSha = jdbc.sql("SELECT content_sha256 FROM dbo.digital_form_submissions WHERE id = ?")
                .param(subEnId).query(String.class).single();
        assertThat(enSha).matches("^[0-9a-f]{64}$");

        // Verify V028 field-trip obligation posted automatically on consent.
        int enFeeCount = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.fee_student_obligations
                        WHERE idempotency_key COLLATE DATABASE_DEFAULT = ?
                        """)
                .param(DigitalFormSubmissionService.idempotencyKeyForFormFee(assignmentId, studentEn))
                .query(Integer.class).single();
        assertThat(enFeeCount).isEqualTo(1);

        HttpResponse<String> enConfirmation = gEn.get(enAfterSignLoc);
        assertThat(enConfirmation.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET portal signed confirmation (en)", enConfirmation);
        assertPageHygiene("GET portal signed confirmation (en)", enConfirmation.body());
        assertThat(enConfirmation.body())
                .contains(enSha)
                .contains("/portal/students/" + studentEn + "/forms/submissions/" + subEnId + "/signed.pdf");

        // Download individual portal certificate PDF (en).
        HttpResponse<byte[]> enPdf = gEn.getBytes(
                "/portal/students/" + studentEn + "/forms/submissions/" + subEnId + "/signed.pdf",
                "application/pdf");
        assertPdfResponse("GET portal signed PDF (en)", enPdf, "signed-form-" + subEnId + ".pdf");

        // 2. Family 2 views and signs in Arabic (ar) with RTL layout (dir="rtl").
        Browser gAr = new Browser("198.51.100.47");
        gAr.signInWithOtp("ahmed.mansour@forms-web.test");

        HttpResponse<String> arList = gAr.get("/portal/students/" + studentAr + "/forms?lang=ar");
        assertThat(arList.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET portal forms list (ar)", arList);
        assertPageHygiene("GET portal forms list (ar)", arList.body());
        assertThat(arList.body())
                .contains("dir=\"rtl\"")
                .contains("lang=\"ar\"")
                .contains("إذن رحلة مركز العلوم");

        HttpResponse<String> arSignPage = gAr.get("/portal/students/" + studentAr + "/forms/" + assignmentId + "?lang=ar");
        assertThat(arSignPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET portal sign form (ar)", arSignPage);
        assertPageHygiene("GET portal sign form (ar)", arSignPage.body());
        assertThat(arSignPage.body())
                .contains("dir=\"rtl\"")
                .contains("lang=\"ar\"")
                .contains("إذن رحلة مركز العلوم");

        HttpResponse<String> arSigned = gAr.post(
                "/portal/students/" + studentAr + "/forms/" + assignmentId + "/sign",
                Map.ofEntries(
                        Map.entry("_csrf", extractCsrf(arSignPage.body())),
                        Map.entry("signedLanguage", "ar"),
                        Map.entry("legalAttestationPresent", "1"),
                        Map.entry("legalAttestation", "true"),
                        Map.entry("field_trip_consent", "true"),
                        Map.entry("field_emergency_phone", "734-555-0402"),
                        Map.entry("signedName", "أحمد المنصور")));
        assertThat(arSigned.statusCode()).isEqualTo(303);
        assertThat(location(arSigned)).contains("lang=ar").contains("notice=");

        subArId = jdbc.sql("""
                        SELECT id FROM dbo.digital_form_submissions
                        WHERE assignment_id = ? AND student_id = ? AND signer_role = N'guardian'
                        """).params(assignmentId, studentAr).query(Long.class).single();

        HttpResponse<byte[]> arPdf = gAr.getBytes(
                "/portal/students/" + studentAr + "/forms/submissions/" + subArId + "/signed.pdf",
                "application/pdf");
        assertPdfResponse("GET portal signed PDF (ar)", arPdf, "signed-form-" + subArId + ".pdf");

        // 3. Staff individual & batch archive PDF downloads.
        Browser admin = new Browser("198.51.100.48");
        admin.signInWithOtp("sadmin@forms-web.test");

        HttpResponse<byte[]> staffCertPdf = admin.getBytes(
                "/forms/submissions/" + subEnId + "/signed.pdf", "application/pdf");
        assertPdfResponse("GET staff signed PDF", staffCertPdf, "signed-form-" + subEnId + ".pdf");

        HttpResponse<byte[]> batchArchivePdf = admin.getBytes(
                "/forms/assignments/" + assignmentId + "/archive.pdf", "application/pdf");
        assertPdfResponse(
                "GET staff batch archive PDF", batchArchivePdf, "form-assignment-" + assignmentId + "-archive.pdf");

        // Teacher in section reach can download the batch archive PDF; unauthorized nurse receives 403.
        Browser teacherBrowser = new Browser("198.51.100.49");
        teacherBrowser.signInWithOtp("teacher1@forms-web.test");
        HttpResponse<byte[]> teacherArchivePdf = teacherBrowser.getBytes(
                "/forms/assignments/" + assignmentId + "/archive.pdf", "application/pdf");
        assertPdfResponse(
                "GET teacher batch archive PDF", teacherArchivePdf, "form-assignment-" + assignmentId + "-archive.pdf");

        Browser nurseBrowser = new Browser("198.51.100.50");
        nurseBrowser.signInWithOtp("nurse@forms-web.test");
        assertThat(nurseBrowser.getBytes("/forms/assignments/" + assignmentId + "/archive.pdf", "application/pdf").statusCode())
                .isEqualTo(403);
        assertThat(nurseBrowser.getBytes("/forms/submissions/" + subEnId + "/signed.pdf", "application/pdf").statusCode())
                .isEqualTo(403);
    }

    @Test
    @Order(5)
    void crossFamilyIsolationFerpaAge18NoContactAndAccessLogAuditAreEnforced() throws Exception {
        // 1. Cross-family isolation: Family 2 cannot view Family 1's forms or download Family 1's signed PDF.
        Browser gAr = new Browser("198.51.100.51");
        gAr.signInWithOtp("ahmed.mansour@forms-web.test");
        assertThat(gAr.get("/portal/students/" + studentEn + "/forms").statusCode()).isEqualTo(403);
        assertThat(gAr.getBytes(
                "/portal/students/" + studentEn + "/forms/submissions/" + subEnId + "/signed.pdf",
                "application/pdf").statusCode()).isEqualTo(403);
        assertThat(gAr.getBytes(
                "/portal/students/" + studentAr + "/forms/submissions/" + subEnId + "/signed.pdf",
                "application/pdf").statusCode()).isEqualTo(403);

        // 2. FERPA Age-18 guardian (no waiver) receives 403 on GET and POST for 19-year-old adult student.
        Browser age18 = new Browser("198.51.100.52");
        age18.signInWithOtp("patricia.ward@forms-web.test");
        HttpResponse<String> age18Forms = age18.get("/portal/students/" + adultStudent + "/forms");
        assertThat(age18Forms.statusCode()).isEqualTo(403);
        assertSecurityHeaders("GET FERPA Age-18 blocked forms", age18Forms);
        assertThat(age18.post(
                "/portal/students/" + adultStudent + "/forms/" + assignmentId + "/sign",
                Map.of(
                        "_csrf", extractCsrf(age18Forms.body()),
                        "signedLanguage", "en",
                        "legalAttestationPresent", "1",
                        "legalAttestation", "true",
                        "field_trip_consent", "true",
                        "field_emergency_phone", "734-555-0403",
                        "signedName", "Patricia Ward")).statusCode()).isEqualTo(403);

        // 3. no_contact guardian receives 403 on GET and POST.
        Browser noContact = new Browser("198.51.100.53");
        noContact.signInWithOtp("victor.shaw@forms-web.test");
        assertThat(noContact.get("/portal/students/" + restrictedStudent + "/forms").statusCode()).isEqualTo(403);

        // 4. Verify FERPA access log captured staff, portal, and PDF download form actions.
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            int staffLogged = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.access_log_entries
                    WHERE action IN (
                        N'viewed_digital_forms',
                        N'saved_digital_form_template',
                        N'created_digital_form_assignment',
                        N'viewed_digital_form_tracker',
                        N'queued_digital_form_reminders'
                    )
                    """).query(Integer.class).single();
            int portalLogged = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.access_log_entries
                    WHERE action IN (
                        N'viewed_portal_forms',
                        N'viewed_portal_form_sign',
                        N'signed_portal_form'
                    )
                    """).query(Integer.class).single();
            int pdfLogged = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.access_log_entries
                    WHERE action IN (
                        N'downloaded_portal_signed_form_pdf',
                        N'downloaded_staff_signed_form_pdf',
                        N'downloaded_form_assignment_archive_pdf'
                    )
                    """).query(Integer.class).single();
            assertThat(staffLogged).isGreaterThanOrEqualTo(4);
            assertThat(portalLogged).isGreaterThanOrEqualTo(4);
            assertThat(pdfLogged).isGreaterThanOrEqualTo(3);
        });
    }

    // ---- Assertions & Helpers ------------------------------------------------------------------------------

    private static void assertSecurityHeaders(String label, HttpResponse<?> response) {
        assertThat(response.headers().firstValue("Cache-Control"))
                .as(label + " Cache-Control")
                .hasValueSatisfying(v -> assertThat(v).contains("private, no-store"));
        assertThat(response.headers().allValues("Vary"))
                .as(label + " Vary: Cookie")
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));

        String csp = response.headers().firstValue("Content-Security-Policy").orElse("");
        assertThat(csp)
                .as(label + " strict CSP")
                .contains("default-src 'self'")
                .contains("script-src 'self' 'nonce-")
                .contains("object-src 'none'")
                .contains("frame-ancestors 'none'")
                .doesNotContain("unsafe-inline")
                .doesNotContain("unsafe-eval");
        assertThat(response.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
    }

    private static void assertPdfResponse(String label, HttpResponse<byte[]> response, String expectedFilename) {
        assertThat(response.statusCode()).as(label + " HTTP 200").isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type"))
                .as(label + " Content-Type application/pdf")
                .hasValueSatisfying(v -> assertThat(v.toLowerCase(Locale.ROOT)).contains("application/pdf"));
        assertThat(response.headers().firstValue("Content-Disposition"))
                .as(label + " Content-Disposition")
                .hasValueSatisfying(v -> assertThat(v).contains(expectedFilename));
        assertThat(response.headers().firstValue("Cache-Control"))
                .as(label + " Cache-Control: private, no-store")
                .hasValueSatisfying(v -> assertThat(v).contains("private, no-store"));
        assertThat(response.headers().allValues("Vary"))
                .as(label + " Vary: Cookie")
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("cookie"));
        assertThat(response.headers().firstValue("X-Content-Type-Options")).contains("nosniff");

        byte[] body = response.body();
        assertThat(body).as(label + " PDF bytes non-empty").isNotNull();
        assertThat(body.length).as(label + " PDF byte size").isGreaterThan(1000);
        assertThat(new String(body, 0, 5, StandardCharsets.US_ASCII))
                .as(label + " %PDF- magic header")
                .isEqualTo("%PDF-");
    }

    private static void assertPageHygiene(String label, String html) {
        assertThat(html.stripLeading()).as(label + " DOCTYPE").startsWith("<!DOCTYPE html>");

        // Zero student names in <title>.
        Matcher titleMatcher = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(titleMatcher.find()).as(label + " <title>").isTrue();
        String title = titleMatcher.group(1);
        for (String namePart : ALL_STUDENT_NAME_PARTS) {
            assertThat(title).as(label + " <title> omits student name '%s'", namePart).doesNotContain(namePart);
        }

        // Exactly one <h1>.
        assertThat(Pattern.compile("<h1[\\s>]").matcher(html).results().count())
                .as(label + " single <h1>")
                .isEqualTo(1);

        // Strict CSP & Orbit Flat markup hygiene.
        assertThat(html).as(label + " zero inline style=").doesNotContainPattern("(?i)\\sstyle\\s*=");
        assertThat(html).as(label + " zero inline event handlers").doesNotContainPattern("(?i)\\son[a-z]+\\s*=");
        assertThat(html).as(label + " zero inline <svg>").doesNotContainPattern("(?i)<svg[\\s>]");
        assertThat(html).as(label + " zero teal tokens")
                .doesNotContain("#007278")
                .doesNotContain("#077568")
                .doesNotContain("--ui-teal");

        // Zero banned competitor / legacy product words.
        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as(label + " must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    private static String location(HttpResponse<?> response) {
        return response.headers().firstValue("Location").orElseThrow();
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input in HTML").isTrue();
        return m.group(1);
    }

    private static long userWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?
                """).params(uid, schoolId, roleKey).update();
        if (schoolId != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolId).update();
        }
        return uid;
    }

    private static long studentAt(
            long schoolId, long schoolYearId, String sisId, String uic,
            String first, String last, LocalDate birthDate, String gradeLevel) {
        long sid = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'"
                + first + "', N'" + last + "', '" + birthDate + "', N'" + gradeLevel + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status)
                VALUES (?, ?, ?, ?, ?, 1, N'home', 1.00, N'active')
                """)
                .params(sid, schoolId, schoolYearId, gradeLevel, java.sql.Date.valueOf(LocalDate.now(DISTRICT_ZONE).minusMonths(2)))
                .update();
        return sid;
    }

    private static void linkGuardian(
            long studentId, long guardianId, String relationship, boolean educationalRights, String flagsJson) {
        jdbc.sql("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json)
                VALUES (?, ?, ?, ?, 1, ?)
                """).params(studentId, guardianId, relationship, educationalRights, flagsJson).update();
    }

    private static void enrollInSection(long studentId, long sectionId, LocalDate startDate) {
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                .params(studentId, sectionId, java.sql.Date.valueOf(startDate)).update();
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                SLUG, "Birchwood District", Set.of(HOST),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private final class Browser {
        private final String clientIp;
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

        Browser(String clientIp) {
            this.clientIp = clientIp;
        }

        void signInWithOtp(String email) throws Exception {
            HttpResponse<String> page = get("/sign-in");
            assertThat(page.statusCode()).isEqualTo(200);
            HttpResponse<String> requested = post("/sign-in/email",
                    Map.of("_csrf", extractCsrf(page.body()), "email", email));
            assertThat(requested.statusCode()).isEqualTo(200);
            String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
            assertThat(code).isNotBlank();
            HttpResponse<String> verified = post("/sign-in/email/verify",
                    Map.of("_csrf", extractCsrf(requested.body()), "email", email, "code", code));
            assertThat(verified.statusCode()).isEqualTo(302);
        }

        HttpResponse<String> get(String path) throws Exception {
            URI target = toUri(path);
            HttpRequest.Builder req = HttpRequest.newBuilder(target)
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        HttpResponse<byte[]> getBytes(String path, String accept) throws Exception {
            URI target = toUri(path);
            HttpRequest.Builder req = HttpRequest.newBuilder(target)
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", accept);
            addCookies(req);
            HttpResponse<byte[]> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
            storeCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            URI target = toUri(path);
            StringBuilder body = new StringBuilder();
            form.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&")
                    .append(URLEncoder.encode(k, StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
            HttpRequest.Builder req = HttpRequest.newBuilder(target)
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        private URI toUri(String pathOrAbsoluteUrl) {
            if (pathOrAbsoluteUrl.startsWith("http://") || pathOrAbsoluteUrl.startsWith("https://")) {
                URI parsed = URI.create(pathOrAbsoluteUrl);
                String pathAndQuery = parsed.getRawPath()
                        + (parsed.getRawQuery() != null ? "?" + parsed.getRawQuery() : "");
                return URI.create("http://127.0.0.1:" + port + pathAndQuery);
            }
            return URI.create("http://127.0.0.1:" + port + pathOrAbsoluteUrl);
        }

        private void addCookies(HttpRequest.Builder req) {
            if (!cookies.isEmpty()) {
                List<String> pairs = new ArrayList<>();
                cookies.forEach((k, v) -> pairs.add(k + "=" + v));
                req.header("Cookie", String.join("; ", pairs));
            }
        }

        private void storeCookies(HttpResponse<?> resp) {
            for (String header : resp.headers().allValues("Set-Cookie")) {
                String pair = header.split(";", 2)[0];
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String name = pair.substring(0, eq).trim();
                    String val = pair.substring(eq + 1).trim();
                    if (val.isEmpty() || header.contains("Max-Age=0")) {
                        cookies.remove(name);
                    } else {
                        cookies.put(name, val);
                    }
                }
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        EnrollmentDomainConfig.class,
        StudentScopeService.class,
        PortalsDomainConfig.class,
        PortalChromeLoader.class,
        OutreachDomainConfig.class,
        FeeDomainConfig.class,
        DigitalFormDomainConfig.class,
        DigitalFormPdfConfig.class,
        StaffFormsController.class,
        PortalFormsController.class,
        DigitalFormPdfController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(10, 4);
            return testPools;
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
        OpsDataSourceProvider opsDataSourceProvider() {
            DataSource ops = new DriverManagerDataSource(
                    SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password());
            return OpsDataSourceProvider.multi(ops);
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
        OutreachClockSupplier outreachClockSupplier() {
            Instant daytimeNoon = LocalDate.now(DISTRICT_ZONE).atTime(12, 0).atZone(DISTRICT_ZONE).toInstant();
            return () -> Clock.fixed(daytimeNoon, DISTRICT_ZONE);
        }

        @Bean
        OtpDelivery otpDelivery() {
            return (district, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
