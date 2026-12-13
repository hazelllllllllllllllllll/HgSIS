package org.hydrogen.web.attendance;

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
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.attendance.AttendanceDomainConfig;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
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
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * End-to-end Spring MVC + JTE + SQL Server 2022 tests for Attendance web routes:
 * teacher roll-call, clerk lock precedence, office-only code rejection, clerk desk,
 * barcode check-in, sibling excuse batching, student attendance tab, FERPA auditing,
 * cache headers, and copy hygiene.
 */
@SpringBootTest(
        classes = AttendanceControllersTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=false", "spring.main.banner-mode=off"})
class AttendanceControllersTest {

    /** Unique per run: the shared container outlives the run; dropped in {@link #dropDatabase()}. */
    private static final String DB_NAME = "att_web_" + String.format("%08x", new java.security.SecureRandom().nextInt());
    private static final String HOST = "district-a.test";
    private static final LocalDate SCHOOL_DAY = LocalDate.of(2026, 9, 15);
    private static final LocalDate EXCUSE_DAY = LocalDate.of(2026, 9, 16);
    /** Wednesday 9/9: the barcode tests lock marks, so they keep off the days other tests edit. */
    private static final LocalDate BARCODE_DAY = LocalDate.of(2026, 9, 9);

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");

    /**
     * The same definition as main's {@code SharedSqlServer} fixture: with reuse enabled every module and build shares
     * one warm container. Started here, never stopped (no {@code @Container}, which would stop it after the class).
     */
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest").acceptLicense().withReuse(true);

    static {
        SQL_SERVER.start();
    }

    @Value("${local.server.port}")
    int port;

    @Autowired
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    AttendanceStatementCounter counter;

    @org.junit.jupiter.api.AfterAll
    static void dropDatabase() throws SQLException {
        execute(null, "IF DB_ID(N'" + DB_NAME + "') IS NOT NULL BEGIN ALTER DATABASE [" + DB_NAME
                + "] SET SINGLE_USER WITH ROLLBACK IMMEDIATE; DROP DATABASE [" + DB_NAME + "]; END");
    }

    private static long schoolA;
    private static long schoolB;
    private static long hostCenter;
    private static long clerkA;
    private static long teacherA;
    private static long otherTeacher;
    private static long sectionA;
    private static long sectionHost;
    private static long sectionB;
    private static long student1;
    private static long student2;
    private static long studentB;
    private static DriverManagerDataSource ds;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        execute(null, "CREATE DATABASE " + DB_NAME);
        new HydrogenMigrator().migrateAllDistricts(List.of(district()), 1);
        ds = new DriverManagerDataSource(jdbcUrl(DB_NAME), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
        JdbcClient jdbc = JdbcClient.create(ds);

        long distId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'district-a', N'District A')");
        schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Canton High')");
        schoolB = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Salem High')");
        hostCenter = insert(jdbc, "INSERT INTO dbo.schools (district_id, name, entity_type) VALUES ("
                + distId + ", N'Ford Career Center', N'unique_education_provider')");

        long yearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        long bellA = insert(jdbc, "INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) "
                + "VALUES (" + schoolA + ", " + yearId + ", N'Canton Regular', 1)");
        long bellHost = insert(jdbc, "INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) "
                + "VALUES (" + hostCenter + ", " + yearId + ", N'Center Blocks', 1)");
        long p1 = insert(jdbc, "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_attendance_period, sort_order) "
                + "VALUES (" + bellA + ", 1, N'P1', N'Period 1', '08:00:00', '08:50:00', 50, 1, 10)");
        long pHost = insert(jdbc, "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_attendance_period, sort_order) "
                + "VALUES (" + bellHost + ", 2, N'CTE', N'CTE Block', '12:00:00', '14:30:00', 150, 1, 20)");

        clerkA = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'clerk.a@a.test', N'Ms. Clerk A')");
        teacherA = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'teacher.a@a.test', N'Mr. Teacher A')");
        otherTeacher = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'teacher.b@a.test', N'Ms. Teacher B')");

        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = N'attendance_clerk'")
                .params(clerkA, schoolA).update();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = N'teacher'")
                .params(teacherA, schoolA).update();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = N'teacher'")
                .params(otherTeacher, schoolB).update();

        long courseMath = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                + distId + ", " + schoolA + ", N'ALG1', N'Algebra 1')");
        long courseCte = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                + distId + ", " + schoolA + ", N'ROBOT', N'Robotics Lab')");
        long courseB = insert(jdbc, "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                + distId + ", " + schoolB + ", N'ART1', N'Studio Art')");

        sectionA = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, bell_period_id, room, takes_attendance, active) "
                + "VALUES (" + yearId + ", " + schoolA + ", " + courseMath + ", N'01', " + p1 + ", N'204', 1, 1)");
        sectionHost = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, school_id, host_school_id, course_id, section_number, bell_period_id, room, takes_attendance, active) "
                + "VALUES (" + yearId + ", " + schoolA + ", " + hostCenter + ", " + courseCte + ", N'02', " + pHost + ", N'Lab B', 1, 1)");
        sectionB = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, takes_attendance, active) "
                + "VALUES (" + yearId + ", " + schoolB + ", " + courseB + ", N'01', 1, 1)");

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(sectionA, teacherA).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(sectionB, otherTeacher).update();

        student1 = createStudent(jdbc, schoolA, yearId, "W-1001", "Maya", "Rivera", "10");
        student2 = createStudent(jdbc, schoolA, yearId, "W-1002", "Leo", "Rivera", "11");
        studentB = createStudent(jdbc, schoolB, yearId, "W-2001", "Zoe", "Salem", "09");

        // Link student1 and student2 into the same household for sibling excuse tests.
        long hhId = insert(jdbc, "INSERT INTO dbo.households (street_line_1, city, state_code) VALUES (N'55 Oak Ln', N'Canton', N'MI')");
        jdbc.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?), (?, ?)")
                .params(hhId, student1, hhId, student2).update();

        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(student1, sectionA).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(student1, sectionHost).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(student2, sectionA).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentB, sectionB).update();
    }

    @Test
    void everyAttendanceControllerRoutePassesAccessLogSweep() {
        assertThat(AccessLogRouteSweep.protectedHandlerCount(handlerMapping)).isGreaterThanOrEqualTo(9);
        AccessLogRouteSweep.assertNoViolations(handlerMapping);
    }

    @Test
    void enforcesAuthScopeAndNoStoreHeadersAcrossAllAttendanceRoutes() throws Exception {
        // Unauthenticated -> 401
        assertThat(get("/attendance/sections/" + sectionA + "?date=" + SCHOOL_DAY, null).statusCode()).isEqualTo(401);
        assertThat(get("/attendance/clerk?date=" + SCHOOL_DAY, null).statusCode()).isEqualTo(401);
        assertThat(get("/attendance/excuses", null).statusCode()).isEqualTo(401);
        assertThat(get("/students/" + student1 + "/attendance", null).statusCode()).isEqualTo(401);

        // Teacher cannot open clerk desk, excuses, barcode endpoint, another teacher's section, or out-of-scope student.
        assertThat(get("/attendance/clerk?date=" + SCHOOL_DAY, teacherA).statusCode()).isEqualTo(403);
        assertThat(get("/attendance/excuses", teacherA).statusCode()).isEqualTo(403);
        assertThat(post("/attendance/barcode", "sisId=W-1001&date=" + SCHOOL_DAY, teacherA, "application/json").statusCode()).isEqualTo(403);
        assertThat(get("/attendance/sections/" + sectionB + "?date=" + SCHOOL_DAY, teacherA).statusCode()).isEqualTo(403);
        assertThat(get("/students/" + studentB + "/attendance", teacherA).statusCode()).isEqualTo(403);

        // Teacher CAN view own section and own roster student's attendance tab with no-store headers!
        HttpResponse<String> secResp = get("/attendance/sections/" + sectionA + "?date=" + SCHOOL_DAY, teacherA);
        assertThat(secResp.statusCode()).isEqualTo(200);
        assertThat(secResp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(secResp.headers().firstValue("Vary")).hasValue("Cookie");
        assertThat(secResp.body())
                .contains("/js/attendance_grid.js")
                .contains("Mark All Unmarked Present")
                .contains("data-attendance-radio")
                // P/A/T are shared .sx-button labels (44px tall on narrow screens from students.css); the page
                // carries no styling of its own, so a reskin restyles it through the shared stylesheets alone.
                .contains("class=\"sx-button")
                .doesNotContain("<style")
                .doesNotContain("style=")
                .doesNotContain("onclick=");
        assertNoBannedWords("GET /attendance/sections", secResp.body());

        HttpResponse<String> stuResp = get("/students/" + student1 + "/attendance", teacherA);
        assertThat(stuResp.statusCode()).isEqualTo(200);
        assertThat(stuResp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(stuResp.body()).contains("b3c-strip").contains("Rivera")
                // Household siblings are other students' records: a teacher never sees them here.
                .doesNotContain("Siblings");
        assertNoBannedWords("GET /students/attendance", stuResp.body());

        // School A clerk cannot filter to School B or view School B student!
        assertThat(get("/attendance/clerk?schoolId=" + schoolB, clerkA).statusCode()).isEqualTo(403);
        assertThat(get("/students/" + studentB + "/attendance", clerkA).statusCode()).isEqualTo(403);

        // Static JS served cleanly with zero banned words.
        HttpResponse<String> jsResp = get("/js/attendance_grid.js", null);
        assertThat(jsResp.statusCode()).isEqualTo(200);
        assertThat(jsResp.body()).contains("ArrowDown").contains("ArrowUp").contains("data-mark-all-present");
        assertNoBannedWords("attendance_grid.js", jsResp.body());
    }

    @Test
    void clerkLockSurvivesTeacherSubmitAndBarcodeAndSiblingExcusesWorkEndToEnd() throws Exception {
        // 1. Clerk records locked 'E' for student1 on SCHOOL_DAY.
        HttpResponse<String> clerkPost = post(
                "/attendance/clerk/mark",
                "studentId=" + student1 + "&date=" + SCHOOL_DAY + "&attendanceCode=E&lock=true&comment=Parent+call",
                clerkA,
                "text/html");
        assertThat(clerkPost.statusCode()).isEqualTo(303);

        // 2. Teacher opens section sheet -> sees "Locked by Attendance Desk" badge for student1.
        HttpResponse<String> sheetBefore = get("/attendance/sections/" + sectionA + "?date=" + SCHOOL_DAY, teacherA);
        assertThat(sheetBefore.statusCode()).isEqualTo(200);
        assertThat(sheetBefore.body()).contains("Locked by Attendance Desk")
                // The sheet may be on a classroom display: the desk's code, its label and its comment stay off it.
                .doesNotContain("Parent call")
                .doesNotContain("Absent (excused)");

        // 3. Teacher tries to submit desk-only code 'OSS' for student2 -> 422!
        HttpResponse<String> forbiddenCode = post(
                "/attendance/sections/" + sectionA,
                "date=" + SCHOOL_DAY + "&marks[" + student2 + "]=OSS",
                teacherA,
                "text/html");
        assertThat(forbiddenCode.statusCode()).isEqualTo(422);

        // 4. Teacher submits 'A' for student1 (locked!) and 'T' for student2 -> 303, locked=1, saved=1!
        HttpResponse<String> teacherPost = post(
                "/attendance/sections/" + sectionA,
                "date=" + SCHOOL_DAY + "&marks[" + student1 + "]=A&marks[" + student2 + "]=T",
                teacherA,
                "text/html");
        assertThat(teacherPost.statusCode()).isEqualTo(303);
        assertThat(teacherPost.headers().firstValue("Location"))
                .hasValue("/attendance/sections/" + sectionA + "?date=" + SCHOOL_DAY);

        // 5. Barcode check-in JSON endpoint for student2 at 08:15 (15 min into Period 1) -> 200 JSON!
        HttpResponse<String> barcode = post(
                "/attendance/barcode",
                "sisId=W-1002&schoolId=" + schoolA + "&date=" + SCHOOL_DAY + "&scanTime=08:15",
                clerkA,
                "application/json");
        assertThat(barcode.statusCode()).isEqualTo(200);
        assertThat(barcode.body())
                .contains("\"ok\":true")
                .contains("\"attendanceCode\":\"T\"")
                .contains("\"minutesPresent\":35");

        // 6. Sibling excuse submission + batch approval via HTTP!
        HttpResponse<String> submitExcuse = post(
                "/attendance/excuses",
                "studentId=" + student1 + "&siblingStudentIds=" + student2
                        + "&startDate=" + EXCUSE_DAY + "&endDate=" + EXCUSE_DAY
                        + "&reasonCategory=illness&reasonNote=Flu&submittedByName=Parent+Rivera",
                clerkA,
                "text/html");
        assertThat(submitExcuse.statusCode()).isEqualTo(303);

        Long excuseId = JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.absence_excuses WHERE student_id = ? AND start_date = ? ORDER BY id DESC")
                .params(student1, java.sql.Date.valueOf(EXCUSE_DAY))
                .query(Long.class)
                .single();

        HttpResponse<String> approveBatch = post(
                "/attendance/excuses/" + excuseId + "/approve",
                "applyBatch=true&attendanceCode=E",
                clerkA,
                "text/html");
        assertThat(approveBatch.statusCode()).isEqualTo(303);

        // Both siblings' excuses are now approved and clerk desk / student tab render cleanly!
        Long approvedCount = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.absence_excuses WHERE start_date = ? AND status = N'approved'")
                .param(java.sql.Date.valueOf(EXCUSE_DAY))
                .query(Long.class)
                .single();
        assertThat(approvedCount).isEqualTo(2L);

        HttpResponse<String> deskHtml = get("/attendance/clerk?date=" + SCHOOL_DAY, clerkA);
        assertThat(deskHtml.statusCode()).isEqualTo(200);
        assertThat(deskHtml.body()).contains("Attendance Desk").contains("Cross-Campus");
        assertNoBannedWords("GET /attendance/clerk", deskHtml.body());

        HttpResponse<String> excusesHtml = get("/attendance/excuses?studentId=" + student1, clerkA);
        assertThat(excusesHtml.statusCode()).isEqualTo(200);
        assertThat(excusesHtml.body()).contains("Sibling Batch (2)").contains("Leo Rivera");
        assertNoBannedWords("GET /attendance/excuses", excusesHtml.body());

        // Verify FERPA access log captured our audited actions.
        Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            List<String> actions = accessLogActions();
            assertThat(actions).contains(
                    "viewed_class_attendance",
                    "recorded_class_attendance",
                    "recorded_clerk_attendance",
                    "recorded_barcode_checkin",
                    "viewed_attendance_desk",
                    "viewed_student_attendance");
        });
    }

    // ---- review fixes -------------------------------------------------------------------------------

    @Test
    void theClassSheetShowsNothingAClassroomShouldNotSee() throws Exception {
        LocalDate day = SCHOOL_DAY.minusDays(1);
        JdbcClient jdbc = JdbcClient.create(ds);
        long codeA = jdbc.sql("SELECT id FROM dbo.attendance_codes WHERE code = N'A'").query(Long.class).single();
        long codeSr = jdbc.sql("SELECT id FROM dbo.attendance_codes WHERE code = N'SR'").query(Long.class).single();
        long codeOss = jdbc.sql("SELECT id FROM dbo.attendance_codes WHERE code = N'OSS'").query(Long.class).single();
        // student1 was absent in the CTE block earlier (another period); student2's mark here is OSS, locked by the desk
        // with a comment; then the lock is replaced by an unlocked SR to show a desk-set row.
        jdbc.sql("INSERT INTO dbo.attendance_records (student_id, section_id, school_id, attendance_date, attendance_code_id, "
                        + "minutes_present, minutes_possible, source, comment) VALUES (?, ?, ?, ?, ?, 0, 150, N'teacher', N'Skipped CTE')")
                .params(student1, sectionHost, hostCenter, java.sql.Date.valueOf(day), codeA).update();
        jdbc.sql("INSERT INTO dbo.attendance_records (student_id, section_id, school_id, attendance_date, attendance_code_id, "
                        + "minutes_present, minutes_possible, source, comment, clerk_locked, locked_by_user_id, locked_at) "
                        + "VALUES (?, ?, ?, ?, ?, 0, 50, N'clerk', N'Fight in hallway', 1, ?, SYSUTCDATETIME())")
                .params(student2, sectionA, schoolA, java.sql.Date.valueOf(day), codeOss, clerkA).update();

        String locked = get("/attendance/sections/" + sectionA + "?date=" + day, teacherA).body();
        assertThat(locked)
                .contains("Locked by Attendance Desk")
                .doesNotContain("Earlier today").doesNotContain("Skipped CTE").doesNotContain("Fight in hallway")
                .doesNotContain("Out-of-school").doesNotContain("OSS")
                .doesNotContain("href=\"/students/" + student1).doesNotContain("href=\"/students/" + student2)
                .doesNotContain("W-1001").doesNotContain("W-1002")
                .contains("Show IDs");

        jdbc.sql("UPDATE dbo.attendance_records SET attendance_code_id = ?, clerk_locked = 0, locked_by_user_id = NULL, "
                        + "locked_at = NULL WHERE student_id = ? AND section_id = ? AND attendance_date = ?")
                .params(codeSr, student2, sectionA, java.sql.Date.valueOf(day)).update();
        String deskSet = get("/attendance/sections/" + sectionA + "?date=" + day, teacherA).body();
        assertThat(deskSet).contains("Set by Attendance Desk").contains("data-desk-set=\"true\"")
                .doesNotContain("School related").doesNotContain(">SR<");

        // IDs appear only once the teacher turns them on, and never under privacy blur.
        Session teacher = new Session(teacherA);
        String sheetPage = teacher.get("/attendance/sections/" + sectionA + "?date=" + day).body();
        assertThat(sheetPage).doesNotContain("W-1001");
        HttpResponse<String> toggled = teacher.post("/attendance/sections/" + sectionA + "/ids",
                "date=" + day + "&show=true");
        assertThat(toggled.statusCode()).isEqualTo(303);
        assertThat(teacher.get("/attendance/sections/" + sectionA + "?date=" + day).body())
                .contains("W-1001").contains("Hide IDs");
        teacher.cookie(PrivacyBlurFilter.COOKIE_NAME, PrivacyBlurFilter.BLURRED_VALUE);
        assertThat(teacher.get("/attendance/sections/" + sectionA + "?date=" + day).body()).doesNotContain("W-1001");
        // Another user on the same browser does not inherit the choice.
        Session other = new Session(clerkA);
        other.cookie(AttendanceWeb.SHOW_IDS_COOKIE, Long.toString(teacherA));
        assertThat(other.get("/attendance/sections/" + sectionA + "?date=" + day).body()).doesNotContain("W-1001");
    }

    @Test
    void theClassSheetHasNoDeskLinksEvenForDeskStaff() throws Exception {
        for (long user : List.of(teacherA, clerkA)) {
            String sheet = get("/attendance/sections/" + sectionA + "?date=" + SCHOOL_DAY, user).body();
            assertThat(sheet).as("sheet for user %d", user)
                    .contains("data-attendance-sheet")
                    .doesNotContain("href=\"/attendance/clerk").doesNotContain("href=\"/attendance/excuses")
                    .doesNotContain("Absence Excuses");
        }
    }

    @Test
    void shortcutsAndTotalsComeFromTheDistrictsTeacherCodes() throws Exception {
        String sheet = get("/attendance/sections/" + sectionA + "?date=" + SCHOOL_DAY, teacherA).body();
        assertThat(sheet).contains("data-shortcut=\"P\"").contains("data-shortcut=\"A\"").contains("data-shortcut=\"T\"")
                .contains("data-default-code=\"P\"");
        String js = get("/js/attendance_grid.js", null).body();
        assertThat(js).doesNotContain("'P'").doesNotContain("'A'").doesNotContain("'T'").contains("data-shortcut");

        var options = TeacherAttendanceController.codeOptions(List.of(
                code("P", "Present", true), code("PR", "Present remote", false), code("A", "Absent", false),
                code("AA", "Absent again", false)));
        assertThat(options).extracting(TeacherAttendanceController.CodeOption::shortcut)
                .containsExactly("P", "R", "A", "B");
    }

    @Test
    void barcodeNoticesTravelInTheSessionNeverInTheRedirectUrl() throws Exception {
        Session clerk = new Session(clerkA);
        HttpResponse<String> scan = clerk.post("/attendance/barcode",
                "sisId=W-1001&schoolId=" + schoolA + "&date=" + BARCODE_DAY + "&scanTime=08:05");
        assertThat(scan.statusCode()).isEqualTo(303);
        String location = scan.headers().firstValue("Location").orElseThrow();
        assertThat(location).doesNotContain("notice").doesNotContain("W-1001").doesNotContain("Maya")
                .doesNotContain("Rivera");
        // A class sheet opened first (perhaps on a smart board) never shows the desk's notice.
        assertThat(clerk.get("/attendance/sections/" + sectionA + "?date=" + BARCODE_DAY).body())
                .doesNotContain("Barcode check-in").doesNotContain("W-1001");
        String desk = clerk.get(location).body();
        assertThat(desk).contains("Barcode check-in: Maya Rivera (W-1001)");
        // Shown once.
        assertThat(clerk.get(location).body()).doesNotContain("Barcode check-in: Maya Rivera");

        // A scan of another school's student gets the generic answer with no name or ID echoed back.
        HttpResponse<String> foreign = post("/attendance/barcode",
                "sisId=W-2001&date=" + BARCODE_DAY + "&scanTime=08:05", clerkA, "application/json");
        assertThat(foreign.statusCode()).isEqualTo(422);
        assertThat(foreign.body()).contains("No match for that ID at your schools").doesNotContain("Zoe")
                .doesNotContain("Salem");

        // Check-out: desk only, same generic answer, CSRF-protected like every POST (see AttendanceCsrfTest).
        assertThat(post("/attendance/barcode/checkout", "sisId=W-1001&date=" + BARCODE_DAY, teacherA, "application/json")
                .statusCode()).isEqualTo(403);
        HttpResponse<String> out = post("/attendance/barcode/checkout",
                "sisId=W-1002&schoolId=" + schoolA + "&date=" + BARCODE_DAY + "&scanTime=08:20", clerkA, "application/json");
        assertThat(out.statusCode()).isEqualTo(200);
        assertThat(out.body()).contains("\"ok\":true").contains("\"periodsUpdated\":1");
        HttpResponse<String> outForeign = post("/attendance/barcode/checkout",
                "sisId=W-2001&date=" + BARCODE_DAY + "&scanTime=08:20", clerkA, "application/json");
        assertThat(outForeign.body()).contains("No match for that ID at your schools").doesNotContain("Zoe");
    }

    @Test
    void teachersSubmitOnlyTodayAndTheSevenDaysBeforeWhileTheDeskIsUnaffected() throws Exception {
        LocalDate tomorrow = SCHOOL_DAY.plusDays(1);
        LocalDate eightBack = SCHOOL_DAY.minusDays(8);
        LocalDate sevenBack = SCHOOL_DAY.minusDays(7);
        HttpResponse<String> future = post("/attendance/sections/" + sectionA,
                "date=" + tomorrow + "&marks[" + student1 + "]=P", teacherA, "text/html");
        assertThat(future.statusCode()).isEqualTo(422);
        assertThat(future.body()).contains("future date");
        HttpResponse<String> old = post("/attendance/sections/" + sectionA,
                "date=" + eightBack + "&marks[" + student1 + "]=P", teacherA, "text/html");
        assertThat(old.statusCode()).isEqualTo(422);
        assertThat(old.body()).contains("more than 7 days ago");
        assertThat(post("/attendance/sections/" + sectionA, "date=" + sevenBack + "&marks[" + student1 + "]=P",
                teacherA, "text/html").statusCode()).isEqualTo(303);
        assertThat(post("/attendance/sections/" + sectionA, "date=" + eightBack + "&marks[" + student1 + "]=P",
                clerkA, "text/html").statusCode()).isEqualTo(303);
    }

    @Test
    void aBadOrOverflowingStudentIdInTheMarksIsA400() throws Exception {
        for (String key : List.of("abc", "99999999999999999999999", "-5", "")) {
            HttpResponse<String> bad = post("/attendance/sections/" + sectionA,
                    "date=" + SCHOOL_DAY + "&" + URLEncoder.encode("marks[" + key + "]", StandardCharsets.UTF_8) + "=P",
                    teacherA, "text/html");
            assertThat(bad.statusCode()).as("marks[%s]", key).isEqualTo(400);
        }
    }

    @Test
    void theDeskLockCheckboxCanBeTurnedOff() throws Exception {
        LocalDate day = SCHOOL_DAY.minusDays(2);
        assertThat(post("/attendance/clerk/mark", "studentId=" + student2 + "&sectionId=" + sectionA + "&date=" + day
                + "&attendanceCode=E&lock=false", clerkA, "text/html").statusCode()).isEqualTo(303);
        assertThat(lockedFlag(student2, sectionA, day)).isFalse();
        assertThat(post("/attendance/clerk/mark", "studentId=" + student2 + "&sectionId=" + sectionA + "&date=" + day
                + "&attendanceCode=E&lock=false&lock=true", clerkA, "text/html").statusCode()).isEqualTo(303);
        assertThat(lockedFlag(student2, sectionA, day)).isTrue();
        String desk = get("/attendance/clerk?date=" + day, clerkA).body();
        assertThat(desk).contains("type=\"hidden\" name=\"lock\" value=\"false\"");
    }

    @Test
    void theTeacherPostMakesAFixedSmallNumberOfStatementsAndDoesNotLoadTheSheet() throws Exception {
        LocalDate day = SCHOOL_DAY.minusDays(5); // Thursday 9/10
        counter.reset();
        HttpResponse<String> submitted = post("/attendance/sections/" + sectionA,
                "date=" + day + "&marks[" + student1 + "]=P&marks[" + student2 + "]=A", teacherA, "text/html");
        int statements = counter.statements();
        assertThat(submitted.statusCode()).isEqualTo(303);
        System.out.println("Statements for POST /attendance/sections/{id}: " + statements);
        // 1 teacher check + 6 for the submit (set actor, read, locks+write, rollup read, rollup write, clear actor).
        assertThat(statements).isEqualTo(7);
    }

    private static org.hydrogen.domain.attendance.AttendanceCode code(String code, String label, boolean dflt) {
        return new org.hydrogen.domain.attendance.AttendanceCode(
                1, code, label, "present", true, true, dflt, false, true, 1, true);
    }

    private static boolean lockedFlag(long studentId, long sectionId, LocalDate day) {
        return JdbcClient.create(ds).sql("SELECT clerk_locked FROM dbo.attendance_records "
                        + "WHERE student_id = ? AND section_id = ? AND attendance_date = ?")
                .params(studentId, sectionId, java.sql.Date.valueOf(day))
                .query(Boolean.class)
                .single();
    }

    /** A browser: keeps cookies (the servlet session, the IDs and privacy cookies) across requests. */
    private final class Session {
        private final long userId;
        private final java.net.CookieManager cookies = new java.net.CookieManager(null, java.net.CookiePolicy.ACCEPT_ALL);
        private final HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .cookieHandler(cookies)
                .build();

        Session(long userId) {
            this.userId = userId;
        }

        void cookie(String name, String value) {
            java.net.HttpCookie c = new java.net.HttpCookie(name, value);
            c.setPath("/");
            c.setVersion(0);
            cookies.getCookieStore().add(URI.create("http://127.0.0.1:" + port + "/"), c);
        }

        HttpResponse<String> get(String path) throws Exception {
            return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("Accept", "text/html")
                    .header("X-Test-User", String.valueOf(userId))
                    .build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> post(String path, String form) throws Exception {
            return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", HOST)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-Test-User", String.valueOf(userId))
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    // ---- helpers ------------------------------------------------------------------------------------

    private static void assertNoBannedWords(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String word : BANNED_WORDS) {
            assertThat(lower)
                    .as("%s must not contain banned word '%s'", where, word)
                    .doesNotContain(word.toLowerCase(Locale.ROOT));
        }
    }

    private HttpResponse<String> get(String path, Long userId) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("Accept", "text/html");
        if (userId != null) {
            req.header("X-Test-User", String.valueOf(userId));
        }
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String formBody, Long userId, String accept) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-Host", HOST)
                .header("Accept", accept)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody));
        if (userId != null) {
            req.header("X-Test-User", String.valueOf(userId));
        }
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                .send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private List<String> accessLogActions() throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(DB_NAME), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT DISTINCT action FROM dbo.access_log_entries")) {
            List<String> actions = new ArrayList<>();
            while (rs.next()) {
                actions.add(rs.getString(1));
            }
            return actions;
        }
    }

    private static long createStudent(
            JdbcClient jdbc, long schoolId, long yearId, String sisId, String first, String last, String grade) {
        long sid = jdbc.sql("""
                        INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                        VALUES (?, ?, ?, ?, ?, N'active');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(schoolId, sisId, first, last, grade)
                .query(Long.class)
                .single();
        jdbc.sql("""
                        INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary,
                                                     enrollment_role, fte, start_date, status)
                        VALUES (?, ?, ?, ?, 1, N'home', 1.00, '2026-08-25', N'active')
                        """)
                .params(sid, schoolId, yearId, grade)
                .update();
        return sid;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static void execute(String database, String sql) throws SQLException {
        String url = database == null ? SQL_SERVER.getJdbcUrl() : jdbcUrl(database);
        try (Connection c = DriverManager.getConnection(url, SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static String jdbcUrl(String database) {
        return "jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + database + ";encrypt=true;trustServerCertificate=true";
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "district-a", "District A", Set.of(HOST), jdbcUrl(DB_NAME),
                null, SQL_SERVER.getUsername(), SQL_SERVER.getPassword(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        EnrollmentDomainConfig.class,
        AttendanceDomainConfig.class,
        StudentScopeService.class,
        TeacherAttendanceController.class,
        ClerkAttendanceController.class,
        StudentAttendanceController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            return new TenantPoolManager(16, 4);
        }

        /** The attendance web helper, with a statement-counting district pool. */
        @Bean
        AttendanceStatementCounter attendanceWeb(TenantPoolManager pools) {
            return new AttendanceStatementCounter(pools);
        }

        /** The district's "now": 10:00 on SCHOOL_DAY in Detroit, so the teacher date window is stable. */
        @Bean
        java.time.Clock attendanceClock() {
            java.time.ZoneId zone = java.time.ZoneId.of("America/Detroit");
            return java.time.Clock.fixed(SCHOOL_DAY.atTime(10, 0).atZone(zone).toInstant(), zone);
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
