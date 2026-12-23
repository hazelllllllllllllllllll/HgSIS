package org.hydrogen.web.lockers;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.fees.FeeDomainConfig;
import org.hydrogen.domain.lockers.LockerParkingDomainConfig;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.parking.ParkingAdminController;
import org.hydrogen.web.portals.PortalChromeLoader;
import org.hydrogen.web.portals.PortalController;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.students.StudentWeb;
import org.hydrogen.web.students.StudentsController;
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
 * Full Spring Security + SQL Server Spring Session + JTE HTTP RBAC integration tests for Lockers and
 * Parking Permits ({@code T2-03}, {@code V087}):
 * <ul>
 *   <li>{@link AccessLogRouteSweep#assertNoViolations} and {@link AuditsStudentAccess} audit coverage on
 *       every {@link LockerAdminController} and {@link ParkingAdminController} handler;</li>
 *   <li>Authentication ({@code 401} API / {@code 302} sign-in), school reach ({@code 403} on out-of-scope
 *       school), role separation ({@code 403} for teacher, read-only for {@code attendance_clerk}), and CSRF
 *       enforcement ({@code 403} when missing);</li>
 *   <li>End-to-end HTTP workflows for {@code /lockers}, {@code /lockers/mass-assign}, {@code /lockers/rotate},
 *       {@code /lockers/lookup}, {@code /parking}, {@code /parking/lots}, permit issuance/revocation;</li>
 *   <li>Read-only Student Profile ({@code /students/{id}/record}) and Portal ({@code /portal/students/{id}}
 *       + {@code /household}) cards with FERPA Age-18 gating and zero staff-note / combo-history leakage;</li>
 *   <li>{@code Cache-Control: private, no-store}, {@code Vary: Cookie}, strict nonce CSP, zero student names
 *       in {@code <title>}, single {@code <h1>}, zero inline {@code style=}/{@code on*=}/{@code <svg>},
 *       zero teal tokens, and zero banned words.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SpringBootTest(
        classes = LockerAndParkingWebRbacTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "gg.jte.use-precompiled-templates=true",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=50",
            "hydrogen.auth.otp.max-per-ip=100",
            "hydrogen.fees.waiver.kek=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class LockerAndParkingWebRbacTest {

    private static final String HOST = "lockers-web.test";
    private static final String SLUG = "lockers-web";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");
    private static final String STAFF_SECRET_NOTE = "STAFF_LOCKER_SECRET_NOTE_8821";
    private static final String OLD_ROTATED_COMBO = "09-18-27";
    private static final String ACTIVE_COMBO = "15-25-35";

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    private static String db;
    private static String dbOps;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static TenantPoolManager testPools;

    private static long schoolA;
    private static long schoolB;
    private static long schoolYearId;
    private static long homeroomSectionA;
    private static long parkingCatalogId;

    private static long districtAdmin;
    private static long schoolAdminA;
    private static long attendanceClerkA;
    private static long teacherA;
    private static long adultStudentUser;
    private static long guardianUser;
    private static long guardianId;

    private static long studentAlvarez;
    private static long studentBrooks;
    private static long adultStudent;

    private static long locker410Id;
    private static long seniorLotId;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    PortalAccessService portalAccessService;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() {
        db = SharedSqlServer.createDatabase("t203_lp_web");
        dbOps = SharedSqlServer.createDatabase("t203_lp_web_ops");
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'" + SLUG + "', N'Oakridge District')");
        schoolA = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Oakridge High School', N'08101')");
        schoolB = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Maple Middle School', N'08102')");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert(
                "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) "
                        + "VALUES (" + schoolYearId + ", N'Full Year', '2026-08-25', '2027-06-15')");
        long hrCourseId = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) "
                        + "VALUES (" + districtId + ", " + schoolA + ", N'HR09', N'Grade 9 Advisory', 0.00)");
        homeroomSectionA = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, is_homeroom, active) "
                        + "VALUES (" + schoolYearId + ", " + termId + ", " + schoolA + ", " + hrCourseId
                        + ", N'HR-01', N'104', 1, 1)");

        districtAdmin = userWithRole("dadmin@lp-web.test", "District Admin", "district_admin", null);
        schoolAdminA = userWithRole("sadmin@lp-web.test", "Principal Rivera", "school_admin", schoolA);
        attendanceClerkA = userWithRole("clerk@lp-web.test", "Dana Clerk", "attendance_clerk", schoolA);
        teacherA = userWithRole("teacher@lp-web.test", "Ms. Patel", "teacher", schoolA);

        adultStudentUser = insert(
                "INSERT INTO dbo.users (email, display_name, status) "
                        + "VALUES (N'diego18@lp-web.test', N'Diego Morales', N'active')");
        guardianUser = insert(
                "INSERT INTO dbo.users (email, display_name, status) "
                        + "VALUES (N'parent@lp-web.test', N'Grace Morales', N'active')");
        guardianId = insert(
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile) "
                        + "VALUES (" + guardianUser + ", N'Grace', N'Morales', N'parent@lp-web.test', N'734-555-0188')");

        studentAlvarez = enrollStudent(schoolA, "LPW-0901", "9970100101", "Maya", "Alvarez", "09", "2012-04-12");
        studentBrooks = enrollStudent(schoolA, "LPW-0902", "9970100102", "Liam", "Brooks", "09", "2012-06-14");
        adultStudent = enrollStudent(schoolA, "LPW-1801", "9970100103", "Diego", "Morales", "12", "2008-12-13");

        for (long sid : new long[] {studentAlvarez, studentBrooks}) {
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                    .params(sid, homeroomSectionA).update();
        }

        new PortalAccessService().linkStudentAccount(ds, districtAdmin, adultStudent, adultStudentUser);
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) "
                        + "VALUES (?, ?, N'Mother', 1, 1)")
                .params(adultStudent, guardianId).update();

        int feesUpdated = jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'fees'").update();
        if (feesUpdated == 0) {
            jdbc.sql("INSERT INTO dbo.district_modules (module_key, enabled) VALUES (N'fees', 1)").update();
        }
        parkingCatalogId = insert("""
                INSERT INTO dbo.fee_catalog_items (
                    school_id, item_code, title, fee_category, default_amount,
                    waiver_eligible, waiver_tier_a_pct, waiver_tier_b_pct,
                    fund_code, function_code, object_code, program_code, grant_code,
                    gl_revenue_account, michigan_fee_basis_note, active
                ) VALUES (
                    %d, N'PKG-WEB-26', N'Annual Campus Parking Permit', N'parking', 40.00,
                    1, 100.00, 50.00,
                    N'11', N'0110', N'0199', N'000', N'0000',
                    N'11-0199-0000-000-0000-00000', N'Optional campus parking permit fee.', 1
                )
                """.formatted(schoolA));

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
    void routeSweepAndAuditsStudentAccessCoverAllLockerParkingStudentAndPortalRoutes() {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
        assertThat(AccessLogRouteSweep.protectedHandlerCount(handlerMapping)).isGreaterThanOrEqualTo(4);

        Set<Class<?>> controllers = Set.of(LockerAdminController.class, ParkingAdminController.class);
        int auditedHandlers = 0;
        for (var entry : handlerMapping.getHandlerMethods().entrySet()) {
            var hm = entry.getValue();
            if (controllers.contains(hm.getBeanType())) {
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
        assertThat(auditedHandlers).isGreaterThanOrEqualTo(14);
    }

    @Test
    @Order(2)
    void unauthenticatedRoleSchoolReachAndCsrfEnforcementWorkAcrossLockersAndParking() throws Exception {
        // 1. Unauthenticated requests: 401 for non-HTML clients, 302 to /sign-in for browser HTML requests.
        Browser anon = new Browser("198.51.100.40");
        assertThat(anon.getWithAccept("/lockers", "application/json").statusCode()).isEqualTo(401);
        assertThat(anon.getWithAccept("/parking", "application/json").statusCode()).isEqualTo(401);
        HttpResponse<String> anonHtml = anon.get("/lockers");
        assertThat(anonHtml.statusCode()).isEqualTo(302);
        assertThat(location(anonHtml)).contains("/sign-in");

        // 2. Teacher (unauthorized role) gets 403 across every locker and parking route.
        Browser teacher = new Browser("198.51.100.41");
        teacher.signInWithOtp("teacher@lp-web.test");
        for (String path : List.of(
                "/lockers?schoolId=" + schoolA,
                "/lockers/mass-assign?schoolId=" + schoolA,
                "/lockers/rotate?schoolId=" + schoolA,
                "/lockers/lookup?schoolId=" + schoolA,
                "/parking?schoolId=" + schoolA,
                "/parking/lots?schoolId=" + schoolA)) {
            assertThat(teacher.get(path).statusCode()).as("teacher 403 on %s", path).isEqualTo(403);
        }

        // 3. Attendance clerk has view-only access (200 on view routes, 403 on manage routes & POSTs).
        Browser clerk = new Browser("198.51.100.42");
        clerk.signInWithOtp("clerk@lp-web.test");
        HttpResponse<String> clerkLockers = clerk.get("/lockers?schoolId=" + schoolA);
        assertThat(clerkLockers.statusCode()).isEqualTo(200);
        assertSecurityHeaders("clerk GET /lockers", clerkLockers);
        assertPageHygiene("clerk GET /lockers", clerkLockers.body());
        assertThat(clerk.get("/lockers/lookup?schoolId=" + schoolA).statusCode()).isEqualTo(200);
        assertThat(clerk.get("/parking?schoolId=" + schoolA).statusCode()).isEqualTo(200);
        assertThat(clerk.get("/parking/lots?schoolId=" + schoolA).statusCode()).isEqualTo(200);
        assertThat(clerk.get("/lockers/mass-assign?schoolId=" + schoolA).statusCode()).isEqualTo(403);
        assertThat(clerk.get("/lockers/rotate?schoolId=" + schoolA).statusCode()).isEqualTo(403);

        // 4. School admin scoped to schoolA gets 403 on out-of-scope schoolB.
        Browser admin = new Browser("198.51.100.43");
        admin.signInWithOtp("sadmin@lp-web.test");
        for (String path : List.of(
                "/lockers?schoolId=" + schoolB,
                "/lockers/mass-assign?schoolId=" + schoolB,
                "/lockers/rotate?schoolId=" + schoolB,
                "/lockers/lookup?schoolId=" + schoolB,
                "/parking?schoolId=" + schoolB,
                "/parking/lots?schoolId=" + schoolB)) {
            assertThat(admin.get(path).statusCode()).as("schoolA admin 403 on %s", path).isEqualTo(403);
        }

        // 5. Missing CSRF token returns 403 on locker and parking mutations.
        assertThat(admin.post("/lockers", Map.of(
                "schoolId", Long.toString(schoolA),
                "building", "Main",
                "hallway", "North",
                "lockerNumber", "NO-CSRF",
                "currentCombination", "10-20-30")).statusCode()).isEqualTo(403);
        assertThat(admin.post("/lockers/mass-assign/commit", Map.of(
                "schoolId", Long.toString(schoolA),
                "gradeLevel", "09")).statusCode()).isEqualTo(403);
        assertThat(admin.post("/parking/lots", Map.of(
                "schoolId", Long.toString(schoolA),
                "lotCode", "NOCSRF",
                "name", "Blocked Lot",
                "capacity", "5")).statusCode()).isEqualTo(403);
    }

    @Test
    @Order(3)
    void lockerConsoleMassAssignRotateLookupAndOutOfServiceWorkOverHttp() throws Exception {
        Browser admin = new Browser("198.51.100.44");
        admin.signInWithOtp("sadmin@lp-web.test");

        HttpResponse<String> indexPage = admin.get("/lockers?schoolId=" + schoolA);
        assertThat(indexPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /lockers", indexPage);
        assertPageHygiene("GET /lockers", indexPage.body());

        // 1. Create lockers 101, 102 (Main/North) and 410 (Arts/West with staff note & initial combo).
        String csrf = extractCsrf(indexPage.body());
        HttpResponse<String> c101 = admin.post("/lockers", Map.of(
                "_csrf", csrf,
                "schoolId", Long.toString(schoolA),
                "building", "Main",
                "hallway", "North",
                "lockerNumber", "101",
                "currentCombination", "10-20-30",
                "combinationSlot", "1"));
        assertThat(c101.statusCode()).isEqualTo(302);
        assertThat(location(c101)).contains("notice=");

        HttpResponse<String> after101 = admin.get(location(c101));
        csrf = extractCsrf(after101.body());
        HttpResponse<String> c102 = admin.post("/lockers", Map.of(
                "_csrf", csrf,
                "schoolId", Long.toString(schoolA),
                "building", "Main",
                "hallway", "North",
                "lockerNumber", "102",
                "currentCombination", "11-21-31",
                "combinationSlot", "1"));
        assertThat(c102.statusCode()).isEqualTo(302);

        HttpResponse<String> after102 = admin.get(location(c102));
        csrf = extractCsrf(after102.body());
        HttpResponse<String> c410 = admin.post("/lockers", Map.of(
                "_csrf", csrf,
                "schoolId", Long.toString(schoolA),
                "building", "Arts",
                "hallway", "West",
                "lockerNumber", "410",
                "currentCombination", OLD_ROTATED_COMBO,
                "combinationSlot", "1",
                "notes", STAFF_SECRET_NOTE));
        assertThat(c410.statusCode()).isEqualTo(302);

        locker410Id = jdbc.sql("SELECT id FROM dbo.school_lockers WHERE school_id = ? AND locker_number = N'410'")
                .param(schoolA).query(Long.class).single();

        // 2. Mass-assign preview & commit for grade 09 + homeroomSectionA in Main/North.
        HttpResponse<String> massPage = admin.get(
                "/lockers/mass-assign?schoolId=" + schoolA
                        + "&gradeLevel=09&homeroomSectionId=" + homeroomSectionA
                        + "&building=Main&hallway=North");
        assertThat(massPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /lockers/mass-assign", massPage);
        assertPageHygiene("GET /lockers/mass-assign", massPage.body());
        assertThat(massPage.body())
                .contains("Maya Alvarez")
                .contains("Liam Brooks")
                .contains("101")
                .contains("102");

        HttpResponse<String> massCommit = admin.post("/lockers/mass-assign/commit", Map.of(
                "_csrf", extractCsrf(massPage.body()),
                "schoolId", Long.toString(schoolA),
                "gradeLevel", "09",
                "homeroomSectionId", Long.toString(homeroomSectionA),
                "building", "Main",
                "hallway", "North"));
        assertThat(massCommit.statusCode()).isEqualTo(302);
        assertThat(location(massCommit)).contains("notice=");

        // 3. Assign locker 410 individually to adultStudent and verify out-of-service guard while assigned.
        HttpResponse<String> afterMass = admin.get("/lockers?schoolId=" + schoolA);
        HttpResponse<String> assign410 = admin.post("/lockers/assign", Map.of(
                "_csrf", extractCsrf(afterMass.body()),
                "schoolId", Long.toString(schoolA),
                "lockerId", Long.toString(locker410Id),
                "studentId", Long.toString(adultStudent)));
        assertThat(assign410.statusCode()).isEqualTo(302);
        assertThat(location(assign410)).contains("notice=");

        HttpResponse<String> afterAssign = admin.get(location(assign410));
        HttpResponse<String> oosBlocked = admin.post("/lockers/" + locker410Id + "/out-of-service", Map.of(
                "_csrf", extractCsrf(afterAssign.body()),
                "schoolId", Long.toString(schoolA),
                "outOfService", "true",
                "reason", "Needs paint"));
        assertThat(oosBlocked.statusCode()).isEqualTo(302);
        assertThat(location(oosBlocked)).contains("error=");

        // 4. Rotate locker 410 combination from OLD_ROTATED_COMBO to ACTIVE_COMBO via /lockers/rotate.
        HttpResponse<String> rotatePage = admin.get("/lockers/rotate?schoolId=" + schoolA);
        assertThat(rotatePage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /lockers/rotate", rotatePage);
        assertPageHygiene("GET /lockers/rotate", rotatePage.body());

        HttpResponse<String> rotated = admin.post("/lockers/rotate", Map.of(
                "_csrf", extractCsrf(rotatePage.body()),
                "schoolId", Long.toString(schoolA),
                "lockerId", Long.toString(locker410Id),
                "nextCombination", ACTIVE_COMBO,
                "nextSlot", "2"));
        assertThat(rotated.statusCode()).isEqualTo(302);
        assertThat(location(rotated)).contains("notice=");

        HttpResponse<String> rotateAfter = admin.get(location(rotated));
        assertThat(rotateAfter.statusCode()).isEqualTo(200);
        assertThat(rotateAfter.body()).contains(ACTIVE_COMBO).contains(OLD_ROTATED_COMBO);
        assertPageHygiene("GET /lockers/rotate (after)", rotateAfter.body());

        // 5. Quick lookup by student last name finds locker 101 for Maya Alvarez.
        HttpResponse<String> lookup = admin.get("/lockers/lookup?schoolId=" + schoolA + "&q=Alvarez");
        assertThat(lookup.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /lockers/lookup", lookup);
        assertPageHygiene("GET /lockers/lookup", lookup.body());
        assertThat(lookup.body()).contains("101").contains("Maya Alvarez");
    }

    @Test
    @Order(4)
    void parkingLotsPermitsIssueRevokeAndCapacityWorkOverHttp() throws Exception {
        Browser admin = new Browser("198.51.100.45");
        admin.signInWithOtp("sadmin@lp-web.test");

        // 1. Open /parking/lots and create Senior Lot (capacity = 2, default parking fee catalog).
        HttpResponse<String> lotsPage = admin.get("/parking/lots?schoolId=" + schoolA);
        assertThat(lotsPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /parking/lots", lotsPage);
        assertPageHygiene("GET /parking/lots", lotsPage.body());

        HttpResponse<String> createLot = admin.post("/parking/lots", Map.of(
                "_csrf", extractCsrf(lotsPage.body()),
                "schoolId", Long.toString(schoolA),
                "lotCode", "SEN-LOT",
                "name", "Senior West Lot",
                "capacity", "2",
                "defaultFeeCatalogId", Long.toString(parkingCatalogId),
                "active", "true"));
        assertThat(createLot.statusCode()).isEqualTo(302);
        assertThat(location(createLot)).contains("notice=");

        HttpResponse<String> lotsAfter = admin.get(location(createLot));
        assertThat(lotsAfter.statusCode()).isEqualTo(200);
        assertThat(lotsAfter.body()).contains("SEN-LOT").contains("Senior West Lot");
        assertPageHygiene("GET /parking/lots (populated)", lotsAfter.body());

        seniorLotId = jdbc.sql("SELECT id FROM dbo.parking_lots WHERE school_id = ? AND lot_code = N'SEN-LOT'")
                .param(schoolA).query(Long.class).single();

        // 2. Open /parking and issue permit SEN-101 to adultStudent with optional parking fee charge.
        HttpResponse<String> parkingPage = admin.get("/parking?schoolId=" + schoolA);
        assertThat(parkingPage.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /parking", parkingPage);
        assertPageHygiene("GET /parking", parkingPage.body());

        HttpResponse<String> issue1 = admin.post("/parking/permits/issue", Map.ofEntries(
                Map.entry("_csrf", extractCsrf(parkingPage.body())),
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("lotId", Long.toString(seniorLotId)),
                Map.entry("studentId", Long.toString(adultStudent)),
                Map.entry("permitNumber", "SEN-101"),
                Map.entry("licensePlate", "MI-1818"),
                Map.entry("vehicleMake", "Honda"),
                Map.entry("vehicleModel", "Civic"),
                Map.entry("vehicleColor", "Silver"),
                Map.entry("vehicleYear", "2021"),
                Map.entry("assessFee", "true")));
        assertThat(issue1.statusCode()).isEqualTo(302);
        String issue1Loc = URLDecoder.decode(location(issue1), StandardCharsets.UTF_8);
        assertThat(issue1Loc).contains("notice=").contains("Parking fee charge posted");

        // 3. Issue 2nd permit SEN-102 to studentAlvarez (lot reaches 2/2 capacity).
        HttpResponse<String> afterIssue1 = admin.get(location(issue1));
        assertThat(afterIssue1.statusCode()).isEqualTo(200);
        assertThat(afterIssue1.body()).contains("SEN-101").contains("MI-1818");
        assertPageHygiene("GET /parking (1 permit)", afterIssue1.body());

        HttpResponse<String> issue2 = admin.post("/parking/permits/issue", Map.ofEntries(
                Map.entry("_csrf", extractCsrf(afterIssue1.body())),
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("lotId", Long.toString(seniorLotId)),
                Map.entry("studentId", Long.toString(studentAlvarez)),
                Map.entry("permitNumber", "SEN-102"),
                Map.entry("licensePlate", "MI-2022"),
                Map.entry("vehicleMake", "Ford"),
                Map.entry("vehicleModel", "Escape"),
                Map.entry("vehicleColor", "Blue"),
                Map.entry("vehicleYear", "2020"),
                Map.entry("assessFee", "true")));
        assertThat(issue2.statusCode()).isEqualTo(302);
        assertThat(location(issue2)).contains("notice=");

        // 4. Attempting a 3rd permit SEN-103 beyond lot capacity (2) is rejected with capacity error.
        HttpResponse<String> afterIssue2 = admin.get(location(issue2));
        HttpResponse<String> issue3OverCap = admin.post("/parking/permits/issue", Map.ofEntries(
                Map.entry("_csrf", extractCsrf(afterIssue2.body())),
                Map.entry("schoolId", Long.toString(schoolA)),
                Map.entry("lotId", Long.toString(seniorLotId)),
                Map.entry("studentId", Long.toString(studentBrooks)),
                Map.entry("permitNumber", "SEN-103"),
                Map.entry("licensePlate", "MI-3033"),
                Map.entry("assessFee", "false")));
        assertThat(issue3OverCap.statusCode()).isEqualTo(302);
        assertThat(URLDecoder.decode(location(issue3OverCap), StandardCharsets.UTF_8))
                .contains("error=")
                .containsIgnoringCase("capacity");

        // 5. Revoke SEN-102 with unpaid fee voiding.
        long permit2Id = jdbc.sql("SELECT id FROM dbo.student_parking_permits WHERE permit_number = N'SEN-102'")
                .query(Long.class).single();
        HttpResponse<String> revokeResp = admin.post("/parking/permits/" + permit2Id + "/revoke", Map.of(
                "_csrf", extractCsrf(afterIssue2.body()),
                "schoolId", Long.toString(schoolA),
                "reason", "Surrendered parking pass",
                "voidUnpaidFee", "true"));
        assertThat(revokeResp.statusCode()).isEqualTo(302);
        assertThat(URLDecoder.decode(location(revokeResp), StandardCharsets.UTF_8))
                .contains("notice=")
                .contains("Unpaid parking fee voided");

        // 6. Plate search finds SEN-101 cleanly.
        HttpResponse<String> plateSearch = admin.get("/parking?schoolId=" + schoolA + "&q=MI-1818");
        assertThat(plateSearch.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /parking?q=MI-1818", plateSearch);
        assertPageHygiene("GET /parking?q=MI-1818", plateSearch.body());
        assertThat(plateSearch.body()).contains("SEN-101").contains("MI-1818").doesNotContain("SEN-102");
    }

    @Test
    @Order(5)
    void studentProfileAndPortalCardsRenderWithFerpaAge18GatingAndZeroSecretLeakage() throws Exception {
        // 1. Student Profile (/students/{id}/record) displays read-only Locker & Parking Permit card
        //    and strictly omits staff notes & historical rotated combinations.
        Browser admin = new Browser("198.51.100.46");
        admin.signInWithOtp("sadmin@lp-web.test");
        HttpResponse<String> profile = admin.get("/students/" + adultStudent + "/record");
        assertThat(profile.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /students/{id}/record", profile);
        assertPageHygiene("GET /students/{id}/record", profile.body());
        assertThat(profile.body())
                .contains("Locker &amp; Parking Permit")
                .contains("410")
                .contains(ACTIVE_COMBO)
                .contains("SEN-101")
                .contains("MI-1818")
                .contains("2021 Silver Honda Civic")
                .doesNotContain(STAFF_SECRET_NOTE)
                .doesNotContain(OLD_ROTATED_COMBO);

        // 2. Adult student (age 18) sees Locker & Parking strip on /portal/students/{id} and full card on /household.
        Browser studentBrowser = new Browser("198.51.100.47");
        studentBrowser.signInWithOtp("diego18@lp-web.test");

        HttpResponse<String> stuOverview = studentBrowser.get("/portal/students/" + adultStudent);
        assertThat(stuOverview.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /portal/students/{id} (student)", stuOverview);
        assertPageHygiene("GET /portal/students/{id} (student)", stuOverview.body());
        assertThat(stuOverview.body())
                .contains("Locker &amp; Parking")
                .contains("410")
                .contains(ACTIVE_COMBO)
                .contains("SEN-101")
                .contains("MI-1818")
                .doesNotContain(STAFF_SECRET_NOTE)
                .doesNotContain(OLD_ROTATED_COMBO);

        HttpResponse<String> stuHousehold = studentBrowser.get("/portal/students/" + adultStudent + "/household");
        assertThat(stuHousehold.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /portal/students/{id}/household (student)", stuHousehold);
        assertPageHygiene("GET /portal/students/{id}/household (student)", stuHousehold.body());
        assertThat(stuHousehold.body())
                .contains("Locker &amp; Parking Permit")
                .contains("410")
                .contains(ACTIVE_COMBO)
                .contains("SEN-101")
                .contains("MI-1818")
                .contains("2021 Silver Honda Civic")
                .doesNotContain(STAFF_SECRET_NOTE)
                .doesNotContain(OLD_ROTATED_COMBO);

        // 3. Guardian is blocked (403) by FERPA Age-18 Transfer of Rights on both overview & household with ZERO leaks.
        Browser guardianBrowser = new Browser("198.51.100.48");
        guardianBrowser.signInWithOtp("parent@lp-web.test");

        for (String portalPath : List.of(
                "/portal/students/" + adultStudent,
                "/portal/students/" + adultStudent + "/household")) {
            HttpResponse<String> blocked = guardianBrowser.get(portalPath);
            assertThat(blocked.statusCode()).as("FERPA Age-18 403 on %s", portalPath).isEqualTo(403);
            assertSecurityHeaders("FERPA 403 " + portalPath, blocked);
            assertThat(blocked.body())
                    .doesNotContain(ACTIVE_COMBO)
                    .doesNotContain("SEN-101")
                    .doesNotContain("MI-1818")
                    .doesNotContain(STAFF_SECRET_NOTE)
                    .doesNotContain(OLD_ROTATED_COMBO);
        }

        // 4. After adult student grants FERPA consent, guardian views Locker & Parking card cleanly (still no secrets).
        portalAccessService.grantAdultFerpaConsent(
                ds, adultStudentUser, adultStudent, guardianId, "student_consent",
                LocalDate.of(2027, 6, 30), "Adult student approved portal sharing");

        HttpResponse<String> parentOverview = guardianBrowser.get("/portal/students/" + adultStudent);
        assertThat(parentOverview.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /portal/students/{id} (consented parent)", parentOverview);
        assertPageHygiene("GET /portal/students/{id} (consented parent)", parentOverview.body());
        assertThat(parentOverview.body())
                .contains("410")
                .contains(ACTIVE_COMBO)
                .contains("SEN-101")
                .contains("MI-1818")
                .doesNotContain(STAFF_SECRET_NOTE)
                .doesNotContain(OLD_ROTATED_COMBO);

        HttpResponse<String> parentHousehold = guardianBrowser.get("/portal/students/" + adultStudent + "/household");
        assertThat(parentHousehold.statusCode()).isEqualTo(200);
        assertSecurityHeaders("GET /portal/students/{id}/household (consented parent)", parentHousehold);
        assertPageHygiene("GET /portal/students/{id}/household (consented parent)", parentHousehold.body());
        assertThat(parentHousehold.body())
                .contains("Locker &amp; Parking Permit")
                .contains("410")
                .contains(ACTIVE_COMBO)
                .contains("SEN-101")
                .contains("MI-1818")
                .doesNotContain(STAFF_SECRET_NOTE)
                .doesNotContain(OLD_ROTATED_COMBO);

        // 5. FERPA access log captured locker and parking web events.
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            int logged = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.access_log_entries
                    WHERE action LIKE N'%locker%'
                       OR action LIKE N'%parking%'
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
        for (String namePart : List.of("Maya", "Alvarez", "Liam", "Brooks", "Diego", "Morales")) {
            assertThat(title).as(label + " <title> omits student name '%s'", namePart).doesNotContain(namePart);
        }

        // Single <h1>.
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

        // Zero banned words.
        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as(label + " must not contain banned word '%s'", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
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

    private static long userWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key COLLATE DATABASE_DEFAULT = ?
                """).params(uid, schoolId, roleKey).update();
        if (schoolId != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolId).update();
        }
        return uid;
    }

    private static long enrollStudent(
            long schoolId, String sisId, String uic, String first, String last, String grade, String birthDate) {
        long sid = insert(
                "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'"
                        + first + "', N'" + last + "', '" + birthDate + "', N'" + grade + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status)
                VALUES (?, ?, ?, ?, '2026-08-25', 1, N'home', 1.00, N'active')
                """).params(sid, schoolId, schoolYearId, grade).update();
        return sid;
    }

    private static long insert(String sql) {
        return jdbc.sql("SET NOCOUNT ON; " + sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")
                .query(Long.class)
                .single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                SLUG, "Oakridge District", Set.of(HOST),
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
            return getWithAccept(path, "text/html");
        }

        HttpResponse<String> getWithAccept(String path, String accept) throws Exception {
            URI target = resolveTarget(path);
            HttpRequest.Builder req = HttpRequest.newBuilder(target)
                    .header("X-Forwarded-Host", HOST)
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", accept);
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
            HttpRequest.Builder req = HttpRequest.newBuilder(resolveTarget(path))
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

        private URI resolveTarget(String path) {
            if (path.startsWith("http://") || path.startsWith("https://")) {
                URI parsed = URI.create(path);
                String rawPath = parsed.getRawPath() == null ? "/" : parsed.getRawPath();
                String rawQuery = parsed.getRawQuery();
                return URI.create("http://127.0.0.1:" + port + rawPath + (rawQuery != null ? "?" + rawQuery : ""));
            }
            return URI.create("http://127.0.0.1:" + port + path);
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
        FeeDomainConfig.class,
        PortalsDomainConfig.class,
        PortalChromeLoader.class,
        PortalController.class,
        LockerParkingDomainConfig.class,
        LockerAdminController.class,
        ParkingAdminController.class,
        StudentWeb.class,
        StudentsController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean
        PortalsDomainConfig.PortalClockOverride portalClockOverride() {
            return new PortalsDomainConfig.PortalClockOverride(
                    Clock.fixed(Instant.parse("2026-12-14T15:00:00Z"), PortalAccessService.DISTRICT_ZONE));
        }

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
