package org.hydrogen.web.hallpass;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.LocalDate;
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
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.hallpass.HallPassDomainConfig;
import org.hydrogen.domain.hallpass.HallPassModels;
import org.hydrogen.domain.health.HealthClinicalNoteService;
import org.hydrogen.domain.health.HealthDomainConfig;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.health.ClinicEPassController;
import org.hydrogen.web.health.ClinicOperationsController;
import org.hydrogen.web.portals.PortalChromeLoader;
import org.hydrogen.web.portals.StudentPortalHallPassController;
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
 * Full Spring Security + SQL Server Spring Session + JTE HTTP integration test for Digital Hall Pass and
 * Clinic E-Pass ({@code T2-01}, {@code V085}):
 * <ul>
 *   <li>{@link AccessLogRouteSweep#assertNoViolations} and {@link AuditsStudentAccess} audit coverage on every
 *       hall pass, clinic E-Pass, and student portal hall pass handler;</li>
 *   <li>Admin destinations and encounter guards ({@code /hall-pass/destinations}, {@code /hall-pass/guards}),
 *       CSRF enforcement, teacher console ({@code /hall-pass}), and classroom kiosk ({@code /hall-pass/kiosk})
 *       with silent neutral encounter-guard rejection;</li>
 *   <li>Instant campus freeze and lift over HTTP;</li>
 *   <li>Nurse {@code Receive in Clinic} and {@code Return to Class} ({@code /health/clinic/epass/{passId}/receive},
 *       {@code /return}) with zero clinical or Tier-3 note leakage to teacher, kiosk, or student portal HTML;</li>
 *   <li>Student Portal self-pass ({@code /portal/students/{studentId}/hall-pass}) allowed for the student and
 *       strictly {@code 403 Forbidden} for guardians;</li>
 *   <li>{@code Cache-Control: private, no-store}, {@code Vary: Cookie}, strict nonce-based CSP, zero student names
 *       in {@code <title>}, single {@code <h1>}, zero inline styles/handlers/{@code <svg>}, and zero banned words.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(
        classes = HallPassWebIntegrationTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "hydrogen.health.clinical-notes.kek=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class HallPassWebIntegrationTest {

    private static final String HOST = "hallpass-web.test";
    private static final String SLUG = "hallpass-web";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
    private static final String SECRET_GUARD_NOTE = "CONFIDENTIAL_WEB_GUARD_NOTE_7741";
    private static final String SECRET_CLINIC_COMPLAINT = "acute_migraine_secret";
    private static final String SECRET_CLINIC_ASSESSMENT = "CONFIDENTIAL_HTTP_ASSESSMENT_8844";
    private static final String SECRET_TIER3_NOTE = "TIER3_HTTP_CLINICAL_SECRET_9911";

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static TenantPoolManager testPools;

    private static long schoolA;
    private static long sectionA;
    private static long districtAdmin;
    private static long schoolAdmin;
    private static long teacher;
    private static long nurse;
    private static long student1;
    private static long student2;
    private static long student1User;
    private static long guardianUser;

    private static long restroomDestId;
    private static long libraryDestId;
    private static long clinicDestId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    HealthClinicalNoteService clinicalNoteService;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() {
        db = SharedSqlServer.createDatabase("t201_hp_web");
        dbOps = SharedSqlServer.createDatabase("t201_hp_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        LocalDate today = LocalDate.now();
        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'" + SLUG + "', N'Lakewood District')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Lakewood High School', N'07101')");
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '"
                + today.minusMonths(2) + "', '" + today.plusMonths(8) + "', 1)");
        long termId = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + yearId + ", N'Full Year', '" + today.minusMonths(2) + "', '" + today.plusMonths(8) + "')");
        long courseId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + districtId + ", " + schoolA + ", N'ENG10', N'English 10', 1.00)");
        sectionA = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) VALUES ("
                + yearId + ", " + termId + ", " + schoolA + ", " + courseId + ", N'01', N'204', 1)");

        districtAdmin = userWithRole("dadmin@hp-web.test", "District Admin", "district_admin", null);
        schoolAdmin = userWithRole("sadmin@hp-web.test", "Principal Rivera", "school_admin", schoolA);
        teacher = userWithRole("teacher@hp-web.test", "Ms. Alvarez", "teacher", schoolA);
        nurse = userWithRole("nurse@hp-web.test", "RN Kim", "school_nurse", null);

        student1User = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'maya.student@hp-web.test', N'Maya Lin', N'active')");
        guardianUser = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'parent@hp-web.test', N'Grace Lin', N'active')");

        student1 = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'HPW-101', N'9960100101', N'9960100101', N'Maya', N'Lin', '2011-05-14', N'10', N'active')");
        student2 = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolA + ", N'HPW-102', N'9960100102', N'9960100102', N'Jordan', N'Vega', '2011-08-19', N'10', N'active')");

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionA, teacher).update();
        for (long sid : new long[] {student1, student2}) {
            jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status) "
                            + "VALUES (?, ?, ?, N'10', ?, 1, N'home', 1.00, N'active')")
                    .params(sid, schoolA, yearId, java.sql.Date.valueOf(today.minusMonths(2))).update();
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                    .params(sid, sectionA, java.sql.Date.valueOf(today.minusMonths(1))).update();
        }

        new PortalAccessService().linkStudentAccount(ds, districtAdmin, student1, student1User);

        long guardianId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile) VALUES ("
                + guardianUser + ", N'Grace', N'Lin', N'parent@hp-web.test', N'734-555-0142')");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) VALUES (?, ?, N'Mother', 1, 1)")
                .params(student1, guardianId).update();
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
    void routeSweepAndAuditsStudentAccessCoverAllHallPassClinicAndPortalRoutes() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
        assertThat(AccessLogRouteSweep.protectedHandlerCount(handlerMapping)).isGreaterThanOrEqualTo(4);

        Set<Class<?>> hallPassControllers = Set.of(
                HallPassController.class,
                HallPassKioskController.class,
                ClinicEPassController.class,
                StudentPortalHallPassController.class);
        int auditedHandlers = 0;
        for (var entry : handlerMapping.getHandlerMethods().entrySet()) {
            var hm = entry.getValue();
            if (hallPassControllers.contains(hm.getBeanType())) {
                AuditsStudentAccess marker = AnnotatedElementUtils.findMergedAnnotation(hm.getMethod(), AuditsStudentAccess.class);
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
        assertThat(auditedHandlers).isGreaterThanOrEqualTo(15);
    }

    @Test
    @Order(2)
    void adminDestinationsGuardsTeacherConsoleKioskSilentNeutralAndFreezeWorkEndToEnd() throws Exception {
        Browser admin = new Browser("198.51.100.20");
        admin.signInWithOtp("sadmin@hp-web.test");

        // 1. Admin destinations page: 200, no-store, strict CSP, zero banned words, single <h1>, CSRF enforced.
        HttpResponse<String> destPage = admin.get("/hall-pass/destinations?schoolId=" + schoolA);
        assertThat(destPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /hall-pass/destinations", destPage);
        assertPageHygiene("GET /hall-pass/destinations", destPage.body());

        // Missing CSRF token is refused with 403.
        HttpResponse<String> noCsrfDest = admin.post("/hall-pass/destinations", Map.of(
                "schoolId", Long.toString(schoolA),
                "code", "NO-CSRF",
                "name", "Blocked Destination",
                "category", "restroom",
                "maxConcurrentOccupancy", "1",
                "maxDurationMinutes", "5",
                "active", "true"));
        assertThat(noCsrfDest.statusCode()).isEqualTo(403);

        // Create Restroom, Media Center, and Health Room destinations with valid CSRF.
        String adminCsrf = extractCsrf(destPage.body());
        HttpResponse<String> createRr = admin.post("/hall-pass/destinations", Map.ofEntries(
                Map.entry("_csrf", adminCsrf),
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("code", "RR-NORTH"),
                Map.entry("name", "North Restroom"),
                Map.entry("category", "restroom"),
                Map.entry("maxConcurrentOccupancy", "2"),
                Map.entry("maxDurationMinutes", "8"),
                Map.entry("allowStudentSelfRequest", "true"),
                Map.entry("isClinicHandoff", "false"),
                Map.entry("active", "true"),
                Map.entry("sortOrder", "10")));
        assertThat(createRr.statusCode()).isEqualTo(302);
        assertThat(location(createRr)).contains("notice=");

        HttpResponse<String> destPage2 = admin.get(location(createRr));
        assertThat(destPage2.statusCode()).isEqualTo(200);
        adminCsrf = extractCsrf(destPage2.body());
        HttpResponse<String> createLib = admin.post("/hall-pass/destinations", Map.ofEntries(
                Map.entry("_csrf", adminCsrf),
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("code", "LIB-WEST"),
                Map.entry("name", "West Media Center"),
                Map.entry("category", "library"),
                Map.entry("maxConcurrentOccupancy", "4"),
                Map.entry("maxDurationMinutes", "15"),
                Map.entry("allowStudentSelfRequest", "true"),
                Map.entry("isClinicHandoff", "false"),
                Map.entry("active", "true"),
                Map.entry("sortOrder", "20")));
        assertThat(createLib.statusCode()).isEqualTo(302);

        HttpResponse<String> destPage3 = admin.get(location(createLib));
        adminCsrf = extractCsrf(destPage3.body());
        HttpResponse<String> createClinic = admin.post("/hall-pass/destinations", Map.ofEntries(
                Map.entry("_csrf", adminCsrf),
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("code", "CLINIC-1"),
                Map.entry("name", "Health Room"),
                Map.entry("category", "clinic"),
                Map.entry("maxConcurrentOccupancy", "5"),
                Map.entry("maxDurationMinutes", "20"),
                Map.entry("allowStudentSelfRequest", "true"),
                Map.entry("isClinicHandoff", "true"),
                Map.entry("active", "true"),
                Map.entry("sortOrder", "30")));
        assertThat(createClinic.statusCode()).isEqualTo(302);

        HttpResponse<String> destAfter = admin.get(location(createClinic));
        assertThat(destAfter.statusCode()).isEqualTo(200);
        assertThat(destAfter.body())
                .contains("North Restroom")
                .contains("West Media Center")
                .contains("Health Room");
        assertPageHygiene("GET /hall-pass/destinations (populated)", destAfter.body());

        restroomDestId = destIdByCode("RR-NORTH");
        libraryDestId = destIdByCode("LIB-WEST");
        clinicDestId = destIdByCode("CLINIC-1");

        // 2. Admin encounter guards page: create confidential guard between student1 and student2.
        HttpResponse<String> guardsPage = admin.get("/hall-pass/guards?schoolId=" + schoolA);
        assertThat(guardsPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /hall-pass/guards", guardsPage);
        assertPageHygiene("GET /hall-pass/guards", guardsPage.body());

        HttpResponse<String> createGuard = admin.post("/hall-pass/guards", Map.of(
                "_csrf", extractCsrf(guardsPage.body()),
                "schoolId", Long.toString(schoolA),
                "studentAId", Long.toString(student1),
                "studentBId", Long.toString(student2),
                "reasonCode", "safety_separation",
                "adminNotes", SECRET_GUARD_NOTE,
                "startsOn", LocalDate.now().minusDays(1).toString()));
        assertThat(createGuard.statusCode()).isEqualTo(302);
        assertThat(location(createGuard)).contains("notice=");
        HttpResponse<String> guardsAfter = admin.get(location(createGuard));
        assertThat(guardsAfter.statusCode()).isEqualTo(200);
        assertThat(guardsAfter.body()).contains(SECRET_GUARD_NOTE);
        assertPageHygiene("GET /hall-pass/guards (populated)", guardsAfter.body());

        // 3. Teacher is denied admin routes (/destinations, /guards, /freeze) and uses console + kiosk cleanly.
        Browser teacherBrowser = new Browser("198.51.100.21");
        teacherBrowser.signInWithOtp("teacher@hp-web.test");

        assertThat(teacherBrowser.get("/hall-pass/destinations?schoolId=" + schoolA).statusCode()).isEqualTo(403);
        assertThat(teacherBrowser.get("/hall-pass/guards?schoolId=" + schoolA).statusCode()).isEqualTo(403);

        HttpResponse<String> console = teacherBrowser.get("/hall-pass?schoolId=" + schoolA);
        assertThat(console.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /hall-pass", console);
        assertPageHygiene("GET /hall-pass", console.body());
        assertThat(console.body()).doesNotContain(SECRET_GUARD_NOTE);

        // Teacher cannot freeze campus.
        assertThat(teacherBrowser.post("/hall-pass/freeze", Map.of(
                "_csrf", extractCsrf(console.body()),
                "schoolId", Long.toString(schoolA),
                "freezeKind", "hold",
                "reason", "Unauthorized")).statusCode()).isEqualTo(403);

        // Teacher issues pass for student1 to North Restroom.
        HttpResponse<String> issuedS1 = teacherBrowser.post("/hall-pass/issue", Map.of(
                "_csrf", extractCsrf(console.body()),
                "schoolId", Long.toString(schoolA),
                "studentId", Long.toString(student1),
                "destinationId", Long.toString(restroomDestId),
                "originSectionId", Long.toString(sectionA),
                "originRoom", "204",
                "initiatedByRole", "teacher"));
        assertThat(issuedS1.statusCode()).isEqualTo(302);
        assertThat(location(issuedS1)).contains("notice=");

        HttpResponse<String> consoleActive = teacherBrowser.get(location(issuedS1));
        assertThat(consoleActive.statusCode()).isEqualTo(200);
        assertThat(consoleActive.body())
                .contains("Lin, Maya")
                .contains("North Restroom")
                .contains("data-pii-blur")
                .doesNotContain(SECRET_GUARD_NOTE);
        assertPageHygiene("GET /hall-pass (active)", consoleActive.body());

        long s1PassId = jdbc.sql("SELECT MAX(id) FROM dbo.hall_passes WHERE student_id = ? AND status = N'active'")
                .param(student1).query(Long.class).single();

        // 4. Classroom Kiosk: silent neutral message when guarded student2 requests a DIFFERENT destination.
        HttpResponse<String> kiosk = teacherBrowser.get("/hall-pass/kiosk?schoolId=" + schoolA + "&room=204");
        assertThat(kiosk.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /hall-pass/kiosk", kiosk);
        assertPageHygiene("GET /hall-pass/kiosk", kiosk.body());

        HttpResponse<String> kioskBlocked = teacherBrowser.post("/hall-pass/kiosk/issue", Map.of(
                "_csrf", extractCsrf(kiosk.body()),
                "schoolId", Long.toString(schoolA),
                "studentId", Long.toString(student2),
                "destinationId", Long.toString(libraryDestId),
                "room", "204"));
        assertThat(kioskBlocked.statusCode()).isEqualTo(302);
        String blockedLocation = location(kioskBlocked);
        assertThat(blockedLocation).contains("unavailable=");
        String decodedLoc = URLDecoder.decode(blockedLocation, StandardCharsets.UTF_8);
        assertThat(decodedLoc)
                .contains(HallPassModels.NEUTRAL_UNAVAILABLE_MESSAGE)
                .doesNotContainIgnoringCase("guard")
                .doesNotContainIgnoringCase("encounter")
                .doesNotContainIgnoringCase("Maya")
                .doesNotContainIgnoringCase("Lin")
                .doesNotContainIgnoringCase("North Restroom")
                .doesNotContain(SECRET_GUARD_NOTE);

        HttpResponse<String> kioskAfterBlocked = teacherBrowser.get(blockedLocation);
        assertThat(kioskAfterBlocked.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /hall-pass/kiosk (unavailable)", kioskAfterBlocked);
        assertPageHygiene("GET /hall-pass/kiosk (unavailable)", kioskAfterBlocked.body());
        assertThat(kioskAfterBlocked.body())
                .contains(HallPassModels.NEUTRAL_UNAVAILABLE_MESSAGE)
                .doesNotContain(SECRET_GUARD_NOTE);

        // Return student1 via Kiosk.
        HttpResponse<String> kioskReturn = teacherBrowser.post(
                "/hall-pass/kiosk/" + s1PassId + "/return",
                Map.of(
                        "_csrf", extractCsrf(kioskAfterBlocked.body()),
                        "schoolId", Long.toString(schoolA),
                        "room", "204"));
        assertThat(kioskReturn.statusCode()).isEqualTo(302);
        assertThat(location(kioskReturn)).contains("notice=");

        // 5. Instant Campus Freeze blocks teacher issuance over HTTP, then lift restores it.
        HttpResponse<String> adminConsole = admin.get("/hall-pass?schoolId=" + schoolA);
        assertThat(adminConsole.statusCode()).isEqualTo(200);
        HttpResponse<String> freezeResp = admin.post("/hall-pass/freeze", Map.of(
                "_csrf", extractCsrf(adminConsole.body()),
                "schoolId", Long.toString(schoolA),
                "freezeKind", "hold",
                "reason", "Building safety drill"));
        assertThat(freezeResp.statusCode()).isEqualTo(302);

        HttpResponse<String> frozenConsole = teacherBrowser.get("/hall-pass?schoolId=" + schoolA);
        assertThat(frozenConsole.statusCode()).isEqualTo(200);
        assertThat(frozenConsole.body()).contains("Campus Pass Freeze Active").contains("Building safety drill");

        HttpResponse<String> blockedByFreeze = teacherBrowser.post("/hall-pass/issue", Map.of(
                "_csrf", extractCsrf(frozenConsole.body()),
                "schoolId", Long.toString(schoolA),
                "studentId", Long.toString(student2),
                "destinationId", Long.toString(restroomDestId),
                "originRoom", "204"));
        assertThat(blockedByFreeze.statusCode()).isEqualTo(302);
        assertThat(location(blockedByFreeze)).contains("error=");

        HttpResponse<String> adminFrozenConsole = admin.get("/hall-pass?schoolId=" + schoolA);
        HttpResponse<String> liftResp = admin.post("/hall-pass/freeze/lift", Map.of(
                "_csrf", extractCsrf(adminFrozenConsole.body()),
                "schoolId", Long.toString(schoolA)));
        assertThat(liftResp.statusCode()).isEqualTo(302);
        assertThat(location(liftResp)).contains("notice=");
    }

    @Test
    @Order(3)
    void clinicEPassReceiveReturnAndTier3PrivacyBoundaryOverHttp() throws Exception {
        Browser teacherBrowser = new Browser("198.51.100.22");
        teacherBrowser.signInWithOtp("teacher@hp-web.test");

        // 1. Teacher issues Clinic E-Pass for student1 to Health Room.
        HttpResponse<String> console = teacherBrowser.get("/hall-pass?schoolId=" + schoolA);
        assertThat(console.statusCode()).isEqualTo(200);
        HttpResponse<String> issueClinic = teacherBrowser.post("/hall-pass/issue", Map.of(
                "_csrf", extractCsrf(console.body()),
                "schoolId", Long.toString(schoolA),
                "studentId", Long.toString(student1),
                "destinationId", Long.toString(clinicDestId),
                "originSectionId", Long.toString(sectionA),
                "originRoom", "204",
                "initiatedByRole", "teacher"));
        assertThat(issueClinic.statusCode()).isEqualTo(302);
        assertThat(location(issueClinic)).contains("notice=");

        long clinicPassId = jdbc.sql("""
                SELECT MAX(id) FROM dbo.hall_passes
                WHERE student_id = ? AND status = N'active' AND clinic_arrival_status = N'pending_clinic'
                """).param(student1).query(Long.class).single();

        HttpResponse<String> teacherEnRoute = teacherBrowser.get(location(issueClinic));
        assertThat(teacherEnRoute.statusCode()).isEqualTo(200);
        assertThat(teacherEnRoute.body()).contains("En route to Health Room");

        // Teacher is denied Receive in Clinic (403).
        assertThat(teacherBrowser.post(
                "/health/clinic/epass/" + clinicPassId + "/receive",
                Map.of("_csrf", extractCsrf(teacherEnRoute.body()), "schoolId", Long.toString(schoolA)))
                .statusCode()).isEqualTo(403);

        // 2. Nurse opens /health/clinic, sees Expected Clinic Arrivals, and taps Receive in Clinic.
        Browser nurseBrowser = new Browser("198.51.100.23");
        nurseBrowser.signInWithOtp("nurse@hp-web.test");

        HttpResponse<String> clinicPage = nurseBrowser.get("/health/clinic?schoolId=" + schoolA);
        assertThat(clinicPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /health/clinic", clinicPage);
        assertPageHygiene("GET /health/clinic", clinicPage.body());
        assertThat(clinicPage.body())
                .contains("Expected Clinic Arrivals")
                .contains("En route to Health Room")
                .contains("/health/clinic/epass/" + clinicPassId + "/receive");

        HttpResponse<String> receiveResp = nurseBrowser.post(
                "/health/clinic/epass/" + clinicPassId + "/receive",
                Map.of(
                        "_csrf", extractCsrf(clinicPage.body()),
                        "schoolId", Long.toString(schoolA)));
        assertThat(receiveResp.statusCode()).isEqualTo(302);
        assertThat(location(receiveResp)).contains("notice=");

        Long visitId = jdbc.sql("SELECT clinic_visit_id FROM dbo.hall_passes WHERE id = ?")
                .param(clinicPassId).query(Long.class).single();
        assertThat(visitId).isNotNull().isPositive();

        // 3. Nurse records confidential clinical assessment/vitals AND encrypted Tier-3 clinical note.
        new ActorContextConnection(ds).runAs(nurse, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.health_clinic_visits
                       SET chief_complaint_code = ?,
                           assessment_summary = ?,
                           temperature_f = 101.40,
                           pulse_bpm = 110,
                           spo2_pct = 96
                     WHERE id = ?
                    """)) {
                ps.setString(1, SECRET_CLINIC_COMPLAINT);
                ps.setString(2, SECRET_CLINIC_ASSESSMENT);
                ps.setLong(3, visitId);
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
        });
        clinicalNoteService.createNote(
                ds, SLUG, nurse, student1, "nurse_assessment", "RN Private Note", SECRET_TIER3_NOTE);

        // 4. Verify Teacher console, Classroom Kiosk, AND Student Portal show neutral arrival status and ZERO clinical data!
        HttpResponse<String> teacherArrived = teacherBrowser.get("/hall-pass?schoolId=" + schoolA);
        assertThat(teacherArrived.statusCode()).isEqualTo(200);
        assertThat(teacherArrived.body()).contains("Checked in at Health Room");
        assertNoClinicalSecrets("Teacher /hall-pass", teacherArrived.body());

        HttpResponse<String> kioskArrived = teacherBrowser.get("/hall-pass/kiosk?schoolId=" + schoolA + "&room=204");
        assertThat(kioskArrived.statusCode()).isEqualTo(200);
        assertThat(kioskArrived.body()).contains("Checked in at Health Room");
        assertNoClinicalSecrets("Kiosk /hall-pass/kiosk", kioskArrived.body());

        Browser studentBrowser = new Browser("198.51.100.24");
        studentBrowser.signInWithOtp("maya.student@hp-web.test");
        HttpResponse<String> studentArrived = studentBrowser.get("/portal/students/" + student1 + "/hall-pass");
        assertThat(studentArrived.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /portal/students/{id}/hall-pass (arrived)", studentArrived);
        assertPageHygiene("GET /portal/students/{id}/hall-pass (arrived)", studentArrived.body());
        assertThat(studentArrived.body()).contains("Checked in at Health Room");
        assertNoClinicalSecrets("Student portal /hall-pass", studentArrived.body());

        // 5. Nurse sees Return to Class action and completes the Clinic E-Pass handoff.
        HttpResponse<String> clinicAfterReceive = nurseBrowser.get(location(receiveResp));
        assertThat(clinicAfterReceive.statusCode()).isEqualTo(200);
        assertThat(clinicAfterReceive.body())
                .contains("Checked in at Health Room")
                .contains("/health/clinic/epass/" + clinicPassId + "/return");

        HttpResponse<String> returnResp = nurseBrowser.post(
                "/health/clinic/epass/" + clinicPassId + "/return",
                Map.of(
                        "_csrf", extractCsrf(clinicAfterReceive.body()),
                        "schoolId", Long.toString(schoolA)));
        assertThat(returnResp.statusCode()).isEqualTo(302);
        assertThat(location(returnResp)).contains("notice=");

        String passState = jdbc.sql("SELECT status + N'|' + clinic_arrival_status FROM dbo.hall_passes WHERE id = ?")
                .param(clinicPassId).query(String.class).single();
        assertThat(passState).isEqualTo("completed|returned_from_clinic");
    }

    @Test
    @Order(4)
    void studentPortalSelfPassWorksForStudentReturns403ForGuardianAndLogsFerpaAccess() throws Exception {
        // 1. Guardian (with normal educational_rights on minor student1) is strictly REFUSED (403) on Hall Pass tab.
        Browser guardianBrowser = new Browser("198.51.100.25");
        guardianBrowser.signInWithOtp("parent@hp-web.test");

        HttpResponse<String> guardianGet = guardianBrowser.get("/portal/students/" + student1 + "/hall-pass");
        assertThat(guardianGet.statusCode()).isEqualTo(403);
        assertSecurityHeaders("GET guardian /hall-pass (403)", guardianGet);

        HttpResponse<String> guardianPost = guardianBrowser.post(
                "/portal/students/" + student1 + "/hall-pass/request",
                Map.of("destinationId", Long.toString(restroomDestId), "originRoom", "204"));
        assertThat(guardianPost.statusCode()).isEqualTo(403);

        // 2. Student opens their own Student Portal Hall Pass tab and requests a self-service pass.
        Browser studentBrowser = new Browser("198.51.100.26");
        studentBrowser.signInWithOtp("maya.student@hp-web.test");

        HttpResponse<String> portalHallPass = studentBrowser.get("/portal/students/" + student1 + "/hall-pass");
        assertThat(portalHallPass.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /portal/students/{id}/hall-pass", portalHallPass);
        assertPageHygiene("GET /portal/students/{id}/hall-pass", portalHallPass.body());
        assertThat(portalHallPass.body())
                .contains("Request a hall pass")
                .contains("North Restroom")
                .doesNotContain(SECRET_GUARD_NOTE);

        // Missing CSRF token is refused with 403.
        HttpResponse<String> noCsrfSelf = studentBrowser.post(
                "/portal/students/" + student1 + "/hall-pass/request",
                Map.of("destinationId", Long.toString(restroomDestId), "originRoom", "Room 204"));
        assertThat(noCsrfSelf.statusCode()).isEqualTo(403);

        HttpResponse<String> selfRequest = studentBrowser.post(
                "/portal/students/" + student1 + "/hall-pass/request",
                Map.of(
                        "_csrf", extractCsrf(portalHallPass.body()),
                        "destinationId", Long.toString(restroomDestId),
                        "originRoom", "Room 204"));
        assertThat(selfRequest.statusCode()).isEqualTo(302);
        assertThat(location(selfRequest)).contains("notice=");

        HttpResponse<String> activePortal = studentBrowser.get(location(selfRequest));
        assertThat(activePortal.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /portal/students/{id}/hall-pass (active)", activePortal);
        assertPageHygiene("GET /portal/students/{id}/hall-pass (active)", activePortal.body());
        assertThat(activePortal.body())
                .contains("Active hall pass")
                .contains("North Restroom")
                .contains("Room 204")
                .contains("/js/hallpass-timer.js");

        // 3. FERPA access log captured hall pass, clinic E-Pass, and student portal hall pass actions.
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            int logged = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.access_log_entries
                    WHERE action LIKE N'%hall_pass%'
                       OR action LIKE N'%clinic_epass%'
                    """).query(Integer.class).single();
            assertThat(logged).isGreaterThanOrEqualTo(6);
        });
    }

    // ---- Assertions & Helpers ------------------------------------------------------------------------------

    private static void assertSecurityHeaders(String label, HttpResponse<String> response) {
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

    private static void assertPageHygiene(String label, String html) {
        assertThat(html.stripLeading()).as(label + " DOCTYPE").startsWith("<!DOCTYPE html>");

        // Zero student names in <title>.
        Matcher titleMatcher = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
        assertThat(titleMatcher.find()).as(label + " <title>").isTrue();
        String title = titleMatcher.group(1);
        for (String namePart : List.of("Maya", "Lin", "Jordan", "Vega")) {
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

    private static void assertNoClinicalSecrets(String label, String html) {
        String lower = html.toLowerCase(Locale.ROOT);
        for (String secret : List.of(
                SECRET_CLINIC_COMPLAINT,
                SECRET_CLINIC_ASSESSMENT,
                SECRET_TIER3_NOTE,
                "101.4")) {
            assertThat(lower)
                    .as(label + " must never leak clinical secret '%s'", secret)
                    .doesNotContain(secret.toLowerCase(Locale.ROOT));
        }
    }

    private static String location(HttpResponse<String> response) {
        return response.headers().firstValue("Location").orElseThrow();
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input in HTML").isTrue();
        return m.group(1);
    }

    private static long destIdByCode(String code) {
        return jdbc.sql("SELECT id FROM dbo.hall_pass_destinations WHERE school_id = ? AND code = ?")
                .params(schoolA, code).query(Long.class).single();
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

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                SLUG, "Lakewood District", Set.of(HOST),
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
            URI target = path.startsWith("http://") || path.startsWith("https://")
                    ? URI.create(path)
                    : URI.create("http://127.0.0.1:" + port + path);
            HttpRequest.Builder req = HttpRequest.newBuilder(target)
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            addCookies(req);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws Exception {
            StringBuilder body = new StringBuilder();
            form.forEach((k, v) -> body.append(body.isEmpty() ? "" : "&")
                    .append(URLEncoder.encode(k, StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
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
        HealthDomainConfig.class,
        HallPassDomainConfig.class,
        PortalsDomainConfig.class,
        PortalChromeLoader.class,
        HallPassController.class,
        HallPassKioskController.class,
        ClinicOperationsController.class,
        ClinicEPassController.class,
        StudentPortalHallPassController.class,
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
        OtpDelivery otpDelivery() {
            return (district, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
