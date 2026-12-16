package org.hydrogen.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.api.ApiDomainConfig;
import org.hydrogen.domain.api.MobileApiV1Service;
import org.hydrogen.domain.api.OAuthPkceService;
import org.hydrogen.domain.api.OAuthPkceService.IssuedAuthorizationCode;
import org.hydrogen.domain.api.OAuthPkceService.IssuedTokenPair;
import org.hydrogen.domain.attendance.AttendanceDomainConfig;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalsDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.search.StudentPhotoService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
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
 * Live SQL Server integration tests for {@link MobileApiV1Controller} using OAuth2 PKCE ({@code S256}) Bearer tokens.
 *
 * <p>Verifies:
 * <ul>
 *   <li>{@code GET /api/v1/me} returns profile, effective roles, and linked students;</li>
 *   <li>Missing scope returns {@code 403 insufficient_scope} with {@code WWW-Authenticate};</li>
 *   <li>Zero cross-student / cross-guardian IDOR across schedule, grades, attendance, photo, services, and messages;</li>
 *   <li>Schedule, grades, attendance, photo, services (including ACP/shelter stop redaction), messages, and
 *       announcements return {@code 200} with {@code X-FERPA-Redisclosure-Prohibited: true},
 *       {@code Cache-Control: private, no-store}, and {@code X-Content-Type-Options: nosniff};</li>
 *   <li>Teacher {@code POST /api/v1/sections/{id}/attendance} persists marks while student and guardian tokens receive
 *       {@code 403}.</li>
 * </ul>
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = MobileApiV1WebTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class MobileApiV1WebTest {

    private static final String HOST = "mobile-api.test";
    private static final String REDIRECT = "hgsis://oauth/callback";
    private static final String VERIFIER = "pkce-s256-verifier-for-mobile-api-v1-integration-test-0123456789";
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));

    // Minimal valid 1x1 PNG binary (passes StudentPhotoService magic-byte validation).
    private static final byte[] PNG_BYTES = new byte[] {
        (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
        0x08, 0x02, 0x00, 0x00, 0x00, (byte) 0x90, 0x77, 0x53, (byte) 0xDE,
        0x00, 0x00, 0x00, 0x0C, 0x49, 0x44, 0x41, 0x54,
        0x08, (byte) 0xD7, 0x63, (byte) 0xF8, (byte) 0xCF, (byte) 0xC0, 0x00, 0x00,
        0x03, 0x01, 0x01, 0x00, 0x18, (byte) 0xDD, (byte) 0x8D, (byte) 0xB0,
        0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
        (byte) 0xAE, 0x42, 0x60, (byte) 0x82
    };

    private static String db;
    private static String dbOps;
    private static TenantPoolManager testPools;

    private static long teacherUserId;
    private static long guardianAUserId;
    private static long studentAUserId;
    private static long studentAId;
    private static long studentBId;
    private static long sectionId;
    private static long threadAId;
    private static long threadBId;

    private static String guardianAFullToken;
    private static String guardianAMeOnlyToken;
    private static String studentAFullToken;
    private static String guardianBFullToken;
    private static String teacherFullToken;

    @Value("${local.server.port}")
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping handlerMapping;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws Exception {
        db = SharedSqlServer.createDatabase("m1_mobile_api");
        dbOps = SharedSqlServer.createDatabase("m1_mobile_api_ops");

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(List.of(district()), 1);
        migrator.migrateOps(new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbOps), SharedSqlServer.username(), SharedSqlServer.password()));

        DriverManagerDataSource ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient jdbc = JdbcClient.create(ds);

        long distId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'mobile-api', N'Oakridge Schools')");
        long schoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Oakridge High')");
        long yearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert(jdbc, "INSERT INTO dbo.terms (school_year_id, school_id, name, starts_on, ends_on, code, term_kind, is_current) "
                + "VALUES (" + yearId + ", " + schoolId + ", N'Semester 1', '2026-08-25', '2027-01-22', N'S1', N'semester', 1)");
        long bellScheduleId = insert(jdbc, "INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, schedule_kind, is_default, active) "
                + "VALUES (" + schoolId + ", " + yearId + ", N'Regular Day', N'regular', 1, 1)");
        long period1Id = insert(jdbc, "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, is_attendance_period, sort_order) "
                + "VALUES (" + bellScheduleId + ", 1, N'P1', N'Period 1', '08:00:00', '08:50:00', 50, 0, 1, 1)");
        long courseId = insert(jdbc, "INSERT INTO dbo.courses (district_id, course_code, title) "
                + "VALUES (" + distId + ", N'ALG101', N'Algebra I')");
        sectionId = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, room, takes_attendance, active) "
                + "VALUES (" + yearId + ", " + termId + ", " + schoolId + ", " + courseId + ", N'01', " + period1Id + ", N'Room 104', 1, 1)");

        teacherUserId = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'ms.taylor@oakridge.test', N'Ms. Taylor')");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                + "SELECT ?, id, ? FROM dbo.roles WHERE role_key = N'teacher'")
                .params(teacherUserId, schoolId).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionId, teacherUserId).update();

        guardianAUserId = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'parent.a@oakridge.test', N'Pat Alvarez')");
        long guardianBUserId = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'parent.b@oakridge.test', N'Jordan Brooks')");
        studentAUserId = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'maya.a@oakridge.test', N'Maya Alvarez')");

        studentAId = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status) "
                + "VALUES (" + schoolId + ", N'STU-101', N'Maya', N'Alvarez', N'10', '2011-05-10', N'active')");
        studentBId = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status) "
                + "VALUES (" + schoolId + ", N'STU-202', N'Eli', N'Brooks', N'10', '2011-06-12', N'active')");

        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status) "
                + "VALUES (?, ?, ?, N'10', '2026-08-25', 1, N'home', 1.00, N'active'), "
                + "(?, ?, ?, N'10', '2026-08-25', 1, N'home', 1.00, N'active')")
                .params(studentAId, schoolId, yearId, studentBId, schoolId, yearId).update();

        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) "
                + "VALUES (?, ?, '2025-08-25', N'active'), (?, ?, '2025-08-25', N'active')")
                .params(studentAId, sectionId, studentBId, sectionId).update();

        // Link student A portal account & guardians
        new PortalAccessService().linkStudentAccount(ds, teacherUserId, studentAId, studentAUserId);

        long guardianAId = insert(jdbc, "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) "
                + "VALUES (" + guardianAUserId + ", N'Pat', N'Alvarez', N'parent.a@oakridge.test')");
        long guardianBId = insert(jdbc, "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) "
                + "VALUES (" + guardianBUserId + ", N'Jordan', N'Brooks', N'parent.b@oakridge.test')");

        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json) "
                + "VALUES (?, ?, N'Mother', 1, 1, N'[]'), (?, ?, N'Father', 1, 1, N'[]')")
                .params(studentAId, guardianAId, studentBId, guardianBId).update();

        // Grades: Q1 grading period + 1 published assignment + 1 draft unpublished assignment
        long gpId = insert(jdbc, "INSERT INTO dbo.grading_periods (school_year_id, school_id, term_id, code, name, starts_on, ends_on, status) "
                + "VALUES (" + yearId + ", " + schoolId + ", " + termId + ", N'Q1', N'Quarter 1', '2026-08-25', '2026-11-01', N'open')");
        long catId = insert(jdbc, "INSERT INTO dbo.assignment_categories (section_id, name, weight_percent, drop_lowest, sort_order, active) "
                + "VALUES (" + sectionId + ", N'Homework', 100.000, 0, 1, 1)");
        long pubAssignmentId = insert(jdbc, "INSERT INTO dbo.assignments (section_id, grading_period_id, category_id, title, points_possible, due_date, published, counts_in_grade, extra_credit, sort_order, active) "
                + "VALUES (" + sectionId + ", " + gpId + ", " + catId + ", N'Linear Equations HW', 100.00, '2026-09-10', 1, 1, 0, 1, 1)");
        long draftAssignmentId = insert(jdbc, "INSERT INTO dbo.assignments (section_id, grading_period_id, category_id, title, points_possible, due_date, published, counts_in_grade, extra_credit, sort_order, active) "
                + "VALUES (" + sectionId + ", " + gpId + ", " + catId + ", N'Unpublished Secret Quiz', 50.00, '2026-09-12', 0, 1, 0, 2, 1)");
        jdbc.sql("INSERT INTO dbo.gradebook_scores (assignment_id, student_id, raw_score, status_code) VALUES (?, ?, 94.00, N'scored'), (?, ?, 10.00, N'scored')")
                .params(pubAssignmentId, studentAId, draftAssignmentId, studentAId).update();

        // Attendance rollup seed for Student A
        jdbc.sql("INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status, minutes_present, minutes_scheduled, attendance_ratio) "
                + "VALUES (?, ?, '2026-09-08', N'present', 360, 360, 1.0000), "
                + "(?, ?, '2026-09-09', N'tardy', 350, 360, 0.9722), "
                + "(?, ?, '2026-09-10', N'absent_excused', 0, 360, 0.0000)")
                .params(studentAId, schoolId, studentAId, schoolId, studentAId, schoolId).update();

        // Photo for Student A
        new StudentPhotoService().uploadPhoto(ds, teacherUserId, studentAId, "image/png", PNG_BYTES, "upload");

        // Transportation, Cafeteria, Fees for Student A (standard) and Student B (shelter_suppressed!)
        long amRouteId = insert(jdbc, "INSERT INTO dbo.transport_routes (school_year_id, school_id, route_code, route_name, leg_type, active) "
                + "VALUES (" + yearId + ", " + schoolId + ", N'BUS-12A', N'North Loop AM', N'am', 1)");
        long pmRouteId = insert(jdbc, "INSERT INTO dbo.transport_routes (school_year_id, school_id, route_code, route_name, leg_type, active) "
                + "VALUES (" + yearId + ", " + schoolId + ", N'BUS-12P', N'North Loop PM', N'pm', 1)");
        long amStopId = insert(jdbc, "INSERT INTO dbo.transport_stops (route_id, stop_sequence, description, street_address, is_curb_to_curb, active) "
                + "VALUES (" + amRouteId + ", 1, N'Maple & 4th St', N'400 Maple Ave', 0, 1)");
        long pmStopId = insert(jdbc, "INSERT INTO dbo.transport_stops (route_id, stop_sequence, description, street_address, is_curb_to_curb, active) "
                + "VALUES (" + pmRouteId + ", 1, N'Oak & Main', N'123 Secret Shelter Rd', 0, 1)");

        jdbc.sql("INSERT INTO dbo.student_transport_profiles (student_id, school_year_id, eligibility_status, default_am_mode, default_pm_mode) "
                + "VALUES (?, ?, N'eligible', N'bus', N'bus'), (?, ?, N'eligible', N'bus', N'bus')")
                .params(studentAId, yearId, studentBId, yearId).update();
        jdbc.sql("INSERT INTO dbo.student_transport_assignments (student_id, school_year_id, leg_type, route_id, stop_id, days_mask, effective_from, active) "
                + "VALUES (?, ?, N'am', ?, ?, 31, '2025-08-25', 1), (?, ?, N'pm', ?, ?, 31, '2025-08-25', 1), "
                + "(?, ?, N'pm', ?, ?, 31, '2025-08-25', 1)")
                .params(studentAId, yearId, amRouteId, amStopId,
                        studentAId, yearId, pmRouteId, pmStopId,
                        studentBId, yearId, pmRouteId, pmStopId).update();

        // Mark Student B's household as shelter_suppressed to prove stop label redaction
        long shelteredHouseholdId = insert(jdbc, "INSERT INTO dbo.households (street_line_1, city, state_code, postal_code, address_confidentiality_mode) "
                + "VALUES (N'999 Confidential Ln', N'Lansing', N'MI', N'48933', N'shelter_suppressed')");
        jdbc.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)")
                .params(shelteredHouseholdId, studentBId).update();

        long cafAcctA = insert(jdbc, "INSERT INTO dbo.cafeteria_accounts (account_type, student_id, school_id, balance_cents, balance_dollars, status) "
                + "VALUES (N'student', " + studentAId + ", " + schoolId + ", 2450, 24.50, N'active')");
        jdbc.sql("INSERT INTO dbo.cafeteria_ledger_transactions (account_id, entry_type, amount_cents, amount_dollars, balance_after_cents, balance_after_dollars) "
                + "VALUES (?, N'deposit_online', 2500, 25.00, 2500, 25.00), (?, N'pos_sale', -50, -0.50, 2450, 24.50)")
                .params(cafAcctA, cafAcctA).update();

        long feeCatId = insert(jdbc, "INSERT INTO dbo.fee_catalog_items (school_id, item_code, title, fee_category, default_amount, fund_code, gl_revenue_account) "
                + "VALUES (" + schoolId + ", N'LAB-CHEM', N'Science Lab Fee', N'course_lab', 35.00, N'11', N'11-0181-0000-000-0000-00000')");
        long feeAcctA = insert(jdbc, "INSERT INTO dbo.fee_student_accounts (student_id, current_balance) VALUES (" + studentAId + ", 35.00)");
        jdbc.sql("INSERT INTO dbo.fee_student_obligations (account_id, student_id, school_id, school_year_id, fee_catalog_id, description, fee_category, fund_code, gl_revenue_account, assessed_amount, remaining_balance, status) "
                + "VALUES (?, ?, ?, ?, ?, N'Science Lab Fee', N'course_lab', N'11', N'11-0181-0000-000-0000-00000', 35.00, 35.00, N'open')")
                .params(feeAcctA, studentAId, schoolId, yearId, feeCatId).update();

        // Announcements (1 published district-wide, 1 draft that must NOT appear)
        insert(jdbc, "INSERT INTO dbo.outreach_broadcasts (school_id, title, body_text, channels_json, priority, audience_filter_json, status, sent_at, created_by_user_id) "
                + "VALUES (NULL, N'Fall Open House', N'Join us Thursday at 6 PM.', N'[\"email\"]', N'routine', N'{\"origin\":\"broadcast\"}', N'completed', SYSUTCDATETIME(), " + teacherUserId + ")");
        insert(jdbc, "INSERT INTO dbo.outreach_broadcasts (school_id, title, body_text, channels_json, priority, audience_filter_json, status, created_by_user_id) "
                + "VALUES (NULL, N'Unpublished Draft Notice', N'Do not show drafts.', N'[\"email\"]', N'routine', N'{\"origin\":\"broadcast\"}', N'draft', " + teacherUserId + ")");

        // Message threads: threadA for Guardian A (Student A), threadB for Guardian B (Student B)
        threadAId = insert(jdbc, "INSERT INTO dbo.outreach_broadcasts (school_id, title, body_text, channels_json, priority, audience_filter_json, status, sent_at, created_by_user_id) "
                + "VALUES (" + schoolId + ", N'Algebra Progress Note', N'Maya is doing great in Algebra I!', N'[\"email\"]', N'routine', N'{\"origin\":\"broadcast\",\"sectionId\":" + sectionId + "}', N'completed', SYSUTCDATETIME(), " + teacherUserId + ")");
        jdbc.sql("INSERT INTO dbo.outreach_deliveries (broadcast_id, student_id, guardian_id, channel, destination_e164_or_email, status, sent_at) "
                + "VALUES (?, ?, ?, N'email', N'parent.a@oakridge.test', N'delivered', SYSUTCDATETIME())")
                .params(threadAId, studentAId, guardianAId).update();

        threadBId = insert(jdbc, "INSERT INTO dbo.outreach_broadcasts (school_id, title, body_text, channels_json, priority, audience_filter_json, status, sent_at, created_by_user_id) "
                + "VALUES (" + schoolId + ", N'Private Note for Eli', N'Confidential message for Guardian B only.', N'[\"email\"]', N'routine', N'{\"origin\":\"broadcast\",\"sectionId\":" + sectionId + "}', N'completed', SYSUTCDATETIME(), " + teacherUserId + ")");
        jdbc.sql("INSERT INTO dbo.outreach_deliveries (broadcast_id, student_id, guardian_id, channel, destination_e164_or_email, status, sent_at) "
                + "VALUES (?, ?, ?, N'email', N'parent.b@oakridge.test', N'delivered', SYSUTCDATETIME())")
                .params(threadBId, studentBId, guardianBId).update();

        // Register mobile OAuth2 PKCE public client with all supported API scopes
        OAuthPkceService oauth = new OAuthPkceService();
        oauth.registerClient(ds, teacherUserId, "hgsis-mobile", "HgSIS Mobile", "public", null,
                List.of(REDIRECT), OAuthPkceService.SUPPORTED_API_SCOPES);

        String allScopes = String.join(" ", OAuthPkceService.SUPPORTED_API_SCOPES);
        guardianAFullToken = mintToken(oauth, ds, guardianAUserId, allScopes);
        guardianAMeOnlyToken = mintToken(oauth, ds, guardianAUserId, OAuthPkceService.SCOPE_ME_READ);
        studentAFullToken = mintToken(oauth, ds, studentAUserId, allScopes);
        guardianBFullToken = mintToken(oauth, ds, guardianBUserId, allScopes);
        teacherFullToken = mintToken(oauth, ds, teacherUserId, allScopes);
    }

    @AfterAll
    static void cleanup() {
        if (testPools != null) {
            testPools.close();
            testPools = null;
        }
        SharedSqlServer.dropDatabaseQuietly(db);
        SharedSqlServer.dropDatabaseQuietly(dbOps);
    }

    @Test
    void mobileApiV1EnforcesScopesFerpaReachZeroIdorAndTeacherAttendanceSubmission() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        // 1) GET /api/v1/me returns profile, roles, linked students, and FERPA security headers
        HttpResponse<String> meGuardian = get("/api/v1/me", guardianAFullToken);
        assertThat(meGuardian.statusCode()).isEqualTo(200);
        assertSecurityHeaders(meGuardian);
        assertThat(meGuardian.body())
                .contains("\"email\":\"parent.a@oakridge.test\"")
                .contains("\"guardian\"")
                .contains("\"districtSlug\":\"mobile-api\"")
                .contains("\"studentId\":" + studentAId)
                .contains("Maya Alvarez")
                .doesNotContain("Eli Brooks")
                .doesNotContain("\"studentId\":" + studentBId);

        HttpResponse<String> meTeacher = get("/api/v1/me", teacherFullToken);
        assertThat(meTeacher.statusCode()).isEqualTo(200);
        assertThat(meTeacher.body()).contains("\"teacher\"");

        HttpResponse<String> meStudent = get("/api/v1/me", studentAFullToken);
        assertThat(meStudent.statusCode()).isEqualTo(200);
        assertThat(meStudent.body()).contains("\"student\"").contains("Maya Alvarez");

        // 2) Missing scope -> 403 insufficient_scope with WWW-Authenticate header
        for (String path : List.of(
                "/api/v1/students/" + studentAId + "/schedule",
                "/api/v1/students/" + studentAId + "/grades",
                "/api/v1/students/" + studentAId + "/attendance",
                "/api/v1/students/" + studentAId + "/photo",
                "/api/v1/students/" + studentAId + "/services",
                "/api/v1/messages",
                "/api/v1/announcements")) {
            HttpResponse<String> denied = get(path, guardianAMeOnlyToken);
            assertThat(denied.statusCode()).as(path).isEqualTo(403);
            assertThat(denied.body()).contains("insufficient_scope");
            assertThat(denied.headers().firstValue("WWW-Authenticate"))
                    .hasValueSatisfying(v -> assertThat(v).contains("insufficient_scope"));
        }

        // 3) Cross-student IDOR protection -> 404 without leaking Student B's PII
        for (String crossStudentPath : List.of(
                "/api/v1/students/" + studentBId + "/schedule",
                "/api/v1/students/" + studentBId + "/grades",
                "/api/v1/students/" + studentBId + "/attendance",
                "/api/v1/students/" + studentBId + "/photo",
                "/api/v1/students/" + studentBId + "/services")) {
            HttpResponse<String> idor = get(crossStudentPath, guardianAFullToken);
            assertThat(idor.statusCode()).as("Guardian A -> Student B: " + crossStudentPath).isEqualTo(404);
            assertThat(idor.body()).doesNotContain("Eli").doesNotContain("STU-202");

            HttpResponse<String> studentIdor = get(crossStudentPath, studentAFullToken);
            assertThat(studentIdor.statusCode()).as("Student A -> Student B: " + crossStudentPath).isEqualTo(404);
        }

        // 4) Schedule, grades (published only), attendance, photo, services, announcements -> 200 with headers
        HttpResponse<String> schedule = get("/api/v1/students/" + studentAId + "/schedule", guardianAFullToken);
        assertThat(schedule.statusCode()).isEqualTo(200);
        assertSecurityHeaders(schedule);
        assertThat(schedule.body())
                .contains("ALG101")
                .contains("Algebra I")
                .contains("Period 1")
                .contains("Room 104")
                .contains("Ms. Taylor")
                .contains("Semester 1");

        HttpResponse<String> grades = get("/api/v1/students/" + studentAId + "/grades", guardianAFullToken);
        assertThat(grades.statusCode()).isEqualTo(200);
        assertSecurityHeaders(grades);
        assertThat(grades.body())
                .contains("ALG101")
                .contains("Quarter 1")
                .contains("94.00")
                .contains("Linear Equations HW")
                .doesNotContain("Unpublished Secret Quiz");

        HttpResponse<String> attendance = get("/api/v1/students/" + studentAId + "/attendance", guardianAFullToken);
        assertThat(attendance.statusCode()).isEqualTo(200);
        assertSecurityHeaders(attendance);
        assertThat(attendance.body())
                .contains("\"presentCount\":1")
                .contains("\"tardyCount\":1")
                .contains("\"excusedCount\":1");

        HttpResponse<byte[]> photo = getBytes("/api/v1/students/" + studentAId + "/photo", guardianAFullToken);
        assertThat(photo.statusCode()).isEqualTo(200);
        assertThat(photo.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).startsWith("image/png"));
        assertThat(photo.headers().firstValue("Content-Security-Policy")).hasValue("default-src 'none'; sandbox");
        assertThat(photo.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
        assertThat(photo.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(photo.headers().firstValue("X-FERPA-Redisclosure-Prohibited")).hasValue("true");
        assertThat(photo.body()).isEqualTo(PNG_BYTES);

        HttpResponse<String> servicesA = get("/api/v1/students/" + studentAId + "/services", guardianAFullToken);
        assertThat(servicesA.statusCode()).isEqualTo(200);
        assertSecurityHeaders(servicesA);
        assertThat(servicesA.body())
                .contains("\"amRouteCode\":\"BUS-12A\"")
                .contains("\"amStopLabel\":\"Maple & 4th St\"")
                .contains("\"pmRouteCode\":\"BUS-12P\"")
                .contains("\"balanceCents\":2450")
                .contains("\"recentTransactionsCount\":2")
                .contains("\"openBalanceCents\":3500")
                .contains("\"openChargeCount\":1")
                .doesNotContain("400 Maple Ave")
                .doesNotContain("123 Secret Shelter Rd");

        // Sheltered household student B: stop label MUST be redacted (zero sheltered address leakage)
        HttpResponse<String> servicesB = get("/api/v1/students/" + studentBId + "/services", guardianBFullToken);
        assertThat(servicesB.statusCode()).isEqualTo(200);
        assertSecurityHeaders(servicesB);
        assertThat(servicesB.body())
                .contains("\"pmRouteCode\":\"BUS-12P\"")
                .contains("\"pmStopLabel\":\"Confidential stop\"")
                .doesNotContain("Oak & Main")
                .doesNotContain("123 Secret Shelter Rd")
                .doesNotContain("999 Confidential Ln");

        HttpResponse<String> announcements = get("/api/v1/announcements", guardianAFullToken);
        assertThat(announcements.statusCode()).isEqualTo(200);
        assertSecurityHeaders(announcements);
        assertThat(announcements.body())
                .contains("Fall Open House")
                .doesNotContain("Unpublished Draft Notice")
                .doesNotContain("Private Note for Eli");

        // 5) Messages: participant-scoped threads & replies; zero cross-guardian leakage
        HttpResponse<String> threadsA = get("/api/v1/messages", guardianAFullToken);
        assertThat(threadsA.statusCode()).isEqualTo(200);
        assertSecurityHeaders(threadsA);
        assertThat(threadsA.body())
                .contains("Algebra Progress Note")
                .doesNotContain("Private Note for Eli");

        assertThat(get("/api/v1/messages/" + threadBId, guardianAFullToken).statusCode()).isEqualTo(404);
        assertThat(postJson("/api/v1/messages/" + threadBId, "{\"body\":\"Unauthorized reply\"}", guardianAFullToken)
                .statusCode()).isEqualTo(404);

        HttpResponse<String> replyOk = postJson(
                "/api/v1/messages/" + threadAId, "{\"body\":\"Thanks Ms. Taylor!\"}", guardianAFullToken);
        assertThat(replyOk.statusCode()).isEqualTo(201);
        assertSecurityHeaders(replyOk);
        assertThat(replyOk.body()).contains("Thanks Ms. Taylor!");

        HttpResponse<String> threadDetail = get("/api/v1/messages/" + threadAId, guardianAFullToken);
        assertThat(threadDetail.statusCode()).isEqualTo(200);
        assertThat(threadDetail.body())
                .contains("Maya is doing great in Algebra I!")
                .contains("Thanks Ms. Taylor!");

        // Mobile reply must NEVER leak into public announcements
        assertThat(get("/api/v1/announcements", guardianBFullToken).body()).doesNotContain("Thanks Ms. Taylor!");

        // 6) Teacher POST /api/v1/sections/{id}/attendance persists marks; student & guardian tokens get 403
        String attendanceJson = """
                {
                  "attendanceDate": "2026-09-14",
                  "marks": [
                    { "studentId": %d, "code": "P" },
                    { "studentId": %d, "code": "T", "comment": "Arrived 5 min late" }
                  ]
                }
                """.formatted(studentAId, studentBId);

        HttpResponse<String> studentDenied = postJson("/api/v1/sections/" + sectionId + "/attendance", attendanceJson, studentAFullToken);
        assertThat(studentDenied.statusCode()).isEqualTo(403);

        HttpResponse<String> guardianDenied = postJson("/api/v1/sections/" + sectionId + "/attendance", attendanceJson, guardianAFullToken);
        assertThat(guardianDenied.statusCode()).isEqualTo(403);

        HttpResponse<String> teacherOk = postJson("/api/v1/sections/" + sectionId + "/attendance", attendanceJson, teacherFullToken);
        assertThat(teacherOk.statusCode()).isEqualTo(200);
        assertSecurityHeaders(teacherOk);
        assertThat(teacherOk.body())
                .contains("\"sectionId\":" + sectionId)
                .contains("\"attendanceDate\":\"2026-09-14\"")
                .contains("\"savedCount\":2");

        // Verify persisted rows in dbo.attendance_records & dbo.attendance_submissions
        DriverManagerDataSource ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient jdbc = JdbcClient.create(ds);
        Long savedMarks = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.attendance_records
                WHERE section_id = ? AND attendance_date = '2026-09-14'
                """).param(sectionId).query(Long.class).single();
        assertThat(savedMarks).isEqualTo(2L);

        Long submissions = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.attendance_submissions
                WHERE section_id = ? AND attendance_date = '2026-09-14' AND submitted_by_user_id = ?
                """).params(sectionId, teacherUserId).query(Long.class).single();
        assertThat(submissions).isEqualTo(1L);

        // 7) Verify FERPA access log captured audited mobile API hits
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(countAccessLogs("/api/v1/me", guardianAUserId, 200)).isGreaterThanOrEqualTo(1L);
            assertThat(countAccessLogs("/api/v1/students/" + studentAId + "/grades", guardianAUserId, 200))
                    .isGreaterThanOrEqualTo(1L);
            assertThat(countAccessLogs("/api/v1/sections/" + sectionId + "/attendance", teacherUserId, 200))
                    .isGreaterThanOrEqualTo(1L);
        });
    }

    private static void assertSecurityHeaders(HttpResponse<?> resp) {
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().allValues("Vary")).anyMatch(v -> v.toLowerCase().contains("authorization"));
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
        assertThat(resp.headers().firstValue("X-FERPA-Redisclosure-Prohibited")).hasValue("true");
    }

    private HttpResponse<String> get(String path, String bearerToken) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Forwarded-Proto", "https")
                .header("Accept", "application/json");
        if (bearerToken != null) {
            req.header("Authorization", "Bearer " + bearerToken);
        }
        return HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> getBytes(String path, String bearerToken) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Forwarded-Proto", "https")
                .header("Accept", "*/*");
        if (bearerToken != null) {
            req.header("Authorization", "Bearer " + bearerToken);
        }
        return HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> postJson(String path, String jsonBody, String bearerToken) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("X-Forwarded-Proto", "https")
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        if (bearerToken != null) {
            req.header("Authorization", "Bearer " + bearerToken);
        }
        return HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String mintToken(OAuthPkceService oauth, DataSource ds, long userId, String scope) throws Exception {
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(VERIFIER.getBytes(StandardCharsets.US_ASCII)));
        IssuedAuthorizationCode code = oauth.issueAuthorizationCode(
                ds, "mobile-api", userId, "code", "hgsis-mobile", REDIRECT, scope, challenge, "S256", null);
        IssuedTokenPair pair = oauth.exchangeAuthorizationCode(
                ds, "mobile-api", "hgsis-mobile", null, code.rawCode(), REDIRECT, VERIFIER);
        return pair.accessToken();
    }

    private static long countAccessLogs(String path, long userId, int status) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                var ps = c.prepareStatement(
                        "SELECT COUNT(*) FROM dbo.access_log_entries WHERE path = ? AND user_id = ? AND http_status = ?")) {
            ps.setString(1, path);
            ps.setLong(2, userId);
            ps.setInt(3, status);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor("mobile-api", "Oakridge Schools", Set.of(HOST),
                SharedSqlServer.jdbcUrl(db), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        ApiSecurityConfig.class, HydrogenSecurityConfig.class, HydrogenSessionConfig.class, SignInController.class,
        StudentScopeService.class, PortalsDomainConfig.class, AttendanceDomainConfig.class, StudentPhotoService.class,
        ApiDomainConfig.class, MobileApiV1Service.class, OAuthController.class, ApiV1Controller.class,
        MobileApiV1Controller.class, AccessLogWebConfig.class, AccessLogRepository.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            testPools = new TenantPoolManager(12, 4);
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
    }
}
