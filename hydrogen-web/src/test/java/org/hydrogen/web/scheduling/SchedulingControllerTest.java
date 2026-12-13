package org.hydrogen.web.scheduling;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.math.BigDecimal;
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
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.audit.AccessLogRepository;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.enrollment.EnrollmentDomainConfig;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.scheduling.BellPeriodInput;
import org.hydrogen.domain.scheduling.BellScheduleInput;
import org.hydrogen.domain.scheduling.BellScheduleService;
import org.hydrogen.domain.scheduling.CourseInput;
import org.hydrogen.domain.scheduling.CourseSectionService;
import org.hydrogen.domain.scheduling.EnrollStudentRequest;
import org.hydrogen.domain.scheduling.SchedulingDomainConfig;
import org.hydrogen.domain.scheduling.SectionInput;
import org.hydrogen.domain.scheduling.StudentScheduleService;
import org.hydrogen.web.audit.AccessLogRouteSweep;
import org.hydrogen.web.audit.AccessLogWebConfig;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.students.StudentWeb;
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
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * Full Spring Boot HTTP + Spring Security + CSRF + JTE + FERPA access-log integration tests for
 * {@link SchedulingController} against SQL Server 2022.
 */
@SpringBootTest(
        classes = SchedulingControllerTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off",
            "hydrogen.auth.session.secure-cookie=false",
            "hydrogen.auth.otp.max-per-email=100",
            "hydrogen.auth.otp.max-per-ip=200",
            "spring.autoconfigure.exclude=org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration"
        })
class SchedulingControllerTest {

    private static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest").withReuse(true);
    private static final String RUN_ID = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private static final String DB_DISTRICT = "sched_web_" + RUN_ID;
    private static final String DB_OPS = "sched_ops_" + RUN_ID;
    private static final String MASTER_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
    private static final String BLUR_COOKIE = "hydrogen_privacy_blur=1";

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries",
            "Metro", "SharePoint", "Office", "Windows");

    static {
        SQL_SERVER.start();
    }

    static final Map<String, String> OTP_CODES = new ConcurrentHashMap<>();

    @Value("${local.server.port}")
    int port;

    @Autowired
    RequestMappingHandlerMapping handlerMapping;

    @Autowired
    BellScheduleService bellSchedules;

    @Autowired
    CourseSectionService courseSections;

    @Autowired
    StudentScheduleService studentSchedules;

    private static DataSource districtDs;
    private static long districtId;
    private static long homeSchoolId;
    private static long careerCenterId;
    private static long otherSchoolId;
    private static long schoolYearId;
    private static long sem1TermId;

    private static long adminUserId;
    private static long homeRegistrarId;
    private static long hostRegistrarId;
    private static long hostTeacherId;
    private static long otherRegistrarId;

    private static long homeP1Id;
    private static long homeP2Id;
    private static long centerTightP2Id;
    private static long centerOkP3Id;
    private static long algCourseId;
    private static long weldCourseId;
    private static long bioCourseId;

    private static long homeAlgSectionId;
    private static long homeBioDayASectionId;
    private static long hostedWeldTightSectionId;
    private static long hostedWeldOkSectionId;
    private static long otherSchoolSectionId;

    private static long visitingStudentId;
    private static long formulaStudentId;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("hydrogen.auth.secret-key", () -> MASTER_KEY);
    }

    @BeforeAll
    static void migrateAndSeed() throws Exception {
        for (String db : List.of(DB_DISTRICT, DB_OPS)) {
            try (Connection c = DriverManager.getConnection(
                            SQL_SERVER.getJdbcUrl(), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                    Statement s = c.createStatement()) {
                s.execute("CREATE DATABASE " + db);
            }
        }
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateDistrict(district(), new DriverManagerDataSource(
                jdbcUrl(DB_DISTRICT), SQL_SERVER.getUsername(), SQL_SERVER.getPassword()));
        migrator.migrateOps(new DriverManagerDataSource(
                jdbcUrl(DB_OPS), SQL_SERVER.getUsername(), SQL_SERVER.getPassword()));

        districtDs = new DriverManagerDataSource(
                jdbcUrl(DB_DISTRICT), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());

        execute("""
                INSERT INTO dbo.districts (slug, name) VALUES (N'sched-web', N'Lakeshore Schools');
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                    VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1);
                """);
        districtId = queryLong("SELECT id FROM dbo.districts WHERE slug = N'sched-web'");
        schoolYearId = queryLong("SELECT id FROM dbo.school_years WHERE is_current = 1");

        execute("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Lakeshore High')");
        execute("INSERT INTO dbo.schools (district_id, name, entity_type) VALUES ("
                + districtId + ", N'County Career Center', N'unique_education_provider')");
        execute("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'North Middle')");

        homeSchoolId = queryLong("SELECT id FROM dbo.schools WHERE name = N'Lakeshore High'");
        careerCenterId = queryLong("SELECT id FROM dbo.schools WHERE name = N'County Career Center'");
        otherSchoolId = queryLong("SELECT id FROM dbo.schools WHERE name = N'North Middle'");

        execute("INSERT INTO dbo.terms (school_year_id, school_id, code, name, term_kind, starts_on, ends_on, is_current) "
                + "VALUES (" + schoolYearId + ", " + homeSchoolId + ", N'S1', N'Semester 1', N'semester', '2026-08-25', '2027-01-20', 1)");
        sem1TermId = queryLong("SELECT id FROM dbo.terms WHERE code = N'S1'");

        execute("""
                INSERT INTO dbo.users (email, display_name) VALUES
                    (N'admin@sched.test', N'Dana Admin'),
                    (N'home.reg@sched.test', N'Riley HomeReg'),
                    (N'host.reg@sched.test', N'Harper HostReg'),
                    (N'host.teacher@sched.test', N'Taylor HostTeacher'),
                    (N'other.reg@sched.test', N'Owen OtherReg');
                """);
        adminUserId = queryLong("SELECT id FROM dbo.users WHERE email = N'admin@sched.test'");
        homeRegistrarId = queryLong("SELECT id FROM dbo.users WHERE email = N'home.reg@sched.test'");
        hostRegistrarId = queryLong("SELECT id FROM dbo.users WHERE email = N'host.reg@sched.test'");
        hostTeacherId = queryLong("SELECT id FROM dbo.users WHERE email = N'host.teacher@sched.test'");
        otherRegistrarId = queryLong("SELECT id FROM dbo.users WHERE email = N'other.reg@sched.test'");

        assignRole(adminUserId, "district_admin", null);
        assignRole(homeRegistrarId, "registrar", homeSchoolId);
        assignRole(hostRegistrarId, "registrar", careerCenterId);
        assignRole(hostTeacherId, "teacher", careerCenterId);
        assignRole(otherRegistrarId, "registrar", otherSchoolId);

        // Lakeshore High sends students to the County Career Center (hosted sections need this link)
        execute("INSERT INTO dbo.school_program_links (sending_school_id, host_school_id, program_name) VALUES ("
                + homeSchoolId + ", " + careerCenterId + ", N'Career Center CTE')");

        // Configure 15-minute cross-campus travel buffer between Lakeshore High and County Career Center
        BellScheduleService bells = new BellScheduleService();
        CourseSectionService cs = new CourseSectionService();
        cs.setTravelBuffer(districtDs, homeSchoolId, careerCenterId, 15);

        long homeBell = bells.createSchedule(districtDs, new BellScheduleInput(
                homeSchoolId, schoolYearId, "High Regular", "regular", true)).value();
        long centerBell = bells.createSchedule(districtDs, new BellScheduleInput(
                careerCenterId, schoolYearId, "Center Regular", "regular", true)).value();
        long otherBell = bells.createSchedule(districtDs, new BellScheduleInput(
                otherSchoolId, schoolYearId, "Middle Regular", "regular", true)).value();

        homeP1Id = bells.createPeriod(districtDs, new BellPeriodInput(
                homeBell, 1, "P1", "Period 1", LocalTime.of(8, 0), LocalTime.of(8, 50), 50, false, true, 1)).value();
        homeP2Id = bells.createPeriod(districtDs, new BellPeriodInput(
                homeBell, 2, "P2", "Period 2", LocalTime.of(9, 0), LocalTime.of(9, 50), 50, false, true, 2)).value();
        centerTightP2Id = bells.createPeriod(districtDs, new BellPeriodInput(
                centerBell, 2, "CP2", "Center Block Tight", LocalTime.of(9, 0), LocalTime.of(9, 55), 55, false, true, 2)).value();
        centerOkP3Id = bells.createPeriod(districtDs, new BellPeriodInput(
                centerBell, 3, "CP3", "Center Block Afternoon", LocalTime.of(9, 10), LocalTime.of(10, 30), 80, false, true, 3)).value();
        long otherP1 = bells.createPeriod(districtDs, new BellPeriodInput(
                otherBell, 1, "MP1", "Middle Period 1", LocalTime.of(8, 0), LocalTime.of(8, 50), 50, false, true, 1)).value();

        algCourseId = cs.createCourse(districtDs, new CourseInput(
                districtId, null, "ALG-2", "Algebra 2", "Math", "02056",
                new BigDecimal("1.00"), "standard", "math", true)).value();
        weldCourseId = cs.createCourse(districtDs, new CourseInput(
                districtId, null, "WELD-1", "Welding I", "CTE", "13207",
                new BigDecimal("1.00"), "standard", "elective", true)).value();
        bioCourseId = cs.createCourse(districtDs, new CourseInput(
                districtId, null, "BIO-1", "Biology", "Science", "03051",
                new BigDecimal("1.00"), "standard", "science", true)).value();

        homeAlgSectionId = cs.createSection(districtDs, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, null, algCourseId, "01",
                homeP1Id, null, "204", 28, true)).value();
        homeBioDayASectionId = cs.createSection(districtDs, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, null, bioCourseId, "02",
                homeP1Id, "A", "310", 24, true)).value();
        hostedWeldTightSectionId = cs.createSection(districtDs, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, careerCenterId, weldCourseId, "CT-1",
                centerTightP2Id, null, "Shop 1", 20, true)).value();
        hostedWeldOkSectionId = cs.createSection(districtDs, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, careerCenterId, weldCourseId, "CT-2",
                centerOkP3Id, null, "Shop 2", 20, true)).value();
        otherSchoolSectionId = cs.createSection(districtDs, new SectionInput(
                schoolYearId, null, otherSchoolId, null, bioCourseId, "M1",
                otherP1, null, "M-12", 25, true)).value();

        cs.assignTeacher(districtDs, hostedWeldOkSectionId, hostTeacherId, "primary", LocalDate.of(2026, 8, 25), null);

        // Visiting student: primary enrollment at Lakeshore High (0.50 FTE) + non-primary center_program at Career Center (0.50 FTE)
        execute("INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + homeSchoolId + ", N'LHS-1001', N'9940281701', N'Maya', N'Quillfeather', N'11', N'active')");
        visitingStudentId = queryLong("SELECT id FROM dbo.students WHERE sis_id = N'LHS-1001'");
        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte) VALUES "
                + "(" + visitingStudentId + ", " + homeSchoolId + ", " + schoolYearId + ", N'11', '2026-08-25', N'active', 1, N'home', 0.50), "
                + "(" + visitingStudentId + ", " + careerCenterId + ", " + schoolYearId + ", N'11', '2026-08-25', N'active', 0, N'center_program', 0.50)");

        // Formula-injection test student at Lakeshore High
        execute("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + homeSchoolId + ", N'+9001', N'Alex', N'=SUM(1,2)', N'11', N'active')");
        formulaStudentId = queryLong("SELECT id FROM dbo.students WHERE sis_id = N'+9001'");
        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte) VALUES "
                + "(" + formulaStudentId + ", " + homeSchoolId + ", " + schoolYearId + ", N'11', '2026-08-25', N'active', 1, N'home', 1.00)");

        StudentScheduleService scheds = new StudentScheduleService(
                new org.hydrogen.db.lock.AppLockService(),
                new org.hydrogen.domain.scheduling.ScheduleConflictChecker());
        scheds.enrollInSection(districtDs, homeRegistrarId, new EnrollStudentRequest(
                visitingStudentId, homeAlgSectionId, LocalDate.of(2026, 9, 1), null, "A-1"));
        scheds.enrollInSection(districtDs, homeRegistrarId, new EnrollStudentRequest(
                visitingStudentId, hostedWeldOkSectionId, LocalDate.of(2026, 9, 1), null, "W-4"));
        scheds.enrollInSection(districtDs, homeRegistrarId, new EnrollStudentRequest(
                formulaStudentId, hostedWeldOkSectionId, LocalDate.of(2026, 9, 1), null, "-Seat9"));
    }

    @Test
    void routeSweepPassesAndAnonymousRequestsAreRejectedAndAudited() throws Exception {
        AccessLogRouteSweep.assertNoViolations(handlerMapping);

        List<String> routes = handlerMapping.getHandlerMethods().keySet().stream()
                .flatMap(info -> info.getPathPatternsCondition().getPatternValues().stream())
                .toList();
        assertThat(routes).contains(
                "/scheduling",
                "/scheduling/sections",
                "/scheduling/sections/{sectionId}",
                "/scheduling/sections/{sectionId}/export.csv",
                "/students/{id}/schedule");

        // Anonymous non-HTML client gets 401
        HttpClient raw = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        for (String path : List.of(
                "/scheduling",
                "/scheduling/sections/" + homeAlgSectionId,
                "/students/" + visitingStudentId + "/schedule")) {
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", "sched-web.test")
                    .header("Accept", "application/json")
                    .build();
            HttpResponse<String> resp = raw.send(req, HttpResponse.BodyHandlers.ofString());
            assertThat(resp.statusCode()).as(path).isEqualTo(401);
        }
    }

    @Test
    void masterScheduleRendersFiltersCreatesCrossCampusSectionWithCsrfAndBlocksOutOfScopeSchool() throws Exception {
        Browser homeReg = new Browser("198.51.100.11");
        homeReg.signInWithOtp("home.reg@sched.test");

        HttpResponse<String> master = homeReg.get("/scheduling");
        assertThat(master.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(master);
        assertThat(master.body())
                .contains("data-b3c-shell")
                .contains("ALG-2")
                .contains("WELD-1")
                .contains("County Career Center")
                .doesNotContain("M-12"); // North Middle section hidden from Lakeshore High registrar

        // Filtering by rotation day A keeps daily + Day A sections
        HttpResponse<String> filtered = homeReg.get("/scheduling?periodCode=P1&dayCode=A");
        assertThat(filtered.statusCode()).isEqualTo(200);
        assertThat(filtered.body()).contains("ALG-2").contains("BIO-1");

        String csrf = extractCsrf(master.body());

        // POST /scheduling/sections without CSRF token -> 403 Forbidden
        Map<String, String> newSec = new LinkedHashMap<>();
        newSec.put("schoolId", Long.toString(homeSchoolId));
        newSec.put("hostSchoolId", Long.toString(careerCenterId));
        newSec.put("courseId", Long.toString(weldCourseId));
        newSec.put("termId", Long.toString(sem1TermId));
        newSec.put("sectionNumber", "CT-NEW");
        newSec.put("bellPeriodId", Long.toString(centerOkP3Id));
        newSec.put("rotationDayCode", "B");
        newSec.put("room", "Shop 3");
        newSec.put("maxEnrollment", "18");
        assertThat(homeReg.post("/scheduling/sections", newSec).statusCode()).isEqualTo(403);

        // POST /scheduling/sections for unrelated otherSchoolId with valid CSRF -> 403 Forbidden
        Map<String, String> outOfScope = new LinkedHashMap<>(newSec);
        outOfScope.put("_csrf", csrf);
        outOfScope.put("schoolId", Long.toString(otherSchoolId));
        assertThat(homeReg.post("/scheduling/sections", outOfScope).statusCode()).isEqualTo(403);

        // POST /scheduling/sections for homeSchoolId with hostSchoolId = careerCenterId and valid CSRF -> 303
        newSec.put("_csrf", csrf);
        HttpResponse<String> created = homeReg.post("/scheduling/sections", newSec);
        assertThat(created.statusCode()).isEqualTo(303);
        String location = created.headers().firstValue("Location").orElseThrow();
        assertThat(location).matches("/scheduling/sections/\\d+\\?notice=section_created");

        HttpResponse<String> rosterPage = homeReg.get(location);
        assertThat(rosterPage.statusCode()).isEqualTo(200);
        assertThat(rosterPage.body()).contains("WELD-1").contains("CT-NEW").contains("County Career Center").contains("Shop 3");
    }

    @Test
    void hostSchoolFerpaBoundaryAllowsHostedSectionRosterAndCsvExportButDeniesHomeScheduleAndUnrelatedSchools() throws Exception {
        Browser hostReg = new Browser("198.51.100.21");
        hostReg.signInWithOtp("host.reg@sched.test");

        Browser hostTeacher = new Browser("198.51.100.22");
        hostTeacher.signInWithOtp("host.teacher@sched.test");

        Browser otherReg = new Browser("198.51.100.23");
        otherReg.signInWithOtp("other.reg@sched.test");

        // Host registrar & assigned host teacher see the visiting student in the hosted Career Center section roster!
        for (Browser hostActor : List.of(hostReg, hostTeacher)) {
            HttpResponse<String> roster = hostActor.get("/scheduling/sections/" + hostedWeldOkSectionId);
            assertThat(roster.statusCode()).isEqualTo(200);
            assertNoStoreHeaders(roster);
            String html = roster.body();
            assertThat(html)
                    .contains("Quillfeather, Maya")
                    .contains("Lakeshore High")
                    .contains("W-4")
                    // Host staff get name, grade, home school and seat for the hosted row, not the student number
                    .doesNotContain("LHS-1001")
                    .contains("Copy TSV")
                    .contains("/scheduling/sections/" + hostedWeldOkSectionId + "/export.csv")
                    // NEVER links visiting student to home-school /students/{id}/schedule or leaks home-school ALG-2 class!
                    .doesNotContain("/students/" + visitingStudentId + "/schedule")
                    .doesNotContain("/students/" + visitingStudentId + "/record")
                    .doesNotContain("ALG-2")
                    .doesNotContain("9940281701");

            // Host staff CANNOT open visiting student's full home-school schedule (/students/{id}/schedule -> 403)!
            HttpResponse<String> deniedStudentSched = hostActor.get("/students/" + visitingStudentId + "/schedule");
            assertThat(deniedStudentSched.statusCode()).isEqualTo(403);
            assertThat(deniedStudentSched.body()).doesNotContain("ALG-2").doesNotContain("Quillfeather");

            // Host staff CANNOT open Lakeshore High's non-hosted home section -> 403!
            assertThat(hostActor.get("/scheduling/sections/" + homeAlgSectionId).statusCode()).isEqualTo(403);
        }

        // CSV export works for host registrar with private, no-store headers and RFC-4180 formula neutralization
        HttpResponse<String> csvResp = hostReg.get("/scheduling/sections/" + hostedWeldOkSectionId + "/export.csv");
        assertThat(csvResp.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(csvResp);
        assertThat(csvResp.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).contains("text/csv"));
        // UTF-8 byte-order mark so spreadsheet apps read accented names correctly
        assertThat(csvResp.body()).startsWith("\uFEFFStudent ID,");
        assertThat(csvResp.body())
                .contains(",\"Quillfeather, Maya\",11,Lakeshore High,W-4")
                .contains(",\"'=SUM(1,2), Alex\",11,Lakeshore High,'-Seat9")
                .doesNotContain("LHS-1001")
                .doesNotContain("9001");

        // The offering school's registrar may open these students' records, so keeps the student number
        // and the formula-injection neutralization shows on it too
        Browser homeReg = new Browser("198.51.100.24");
        homeReg.signInWithOtp("home.reg@sched.test");
        HttpResponse<String> homeCsv = homeReg.get("/scheduling/sections/" + hostedWeldOkSectionId + "/export.csv");
        assertThat(homeCsv.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(homeCsv);
        assertThat(homeCsv.body())
                .contains("LHS-1001,\"Quillfeather, Maya\",11,Lakeshore High,W-4")
                .contains("'+9001,\"'=SUM(1,2), Alex\",11,Lakeshore High,'-Seat9");
        assertThat(homeReg.get("/scheduling/sections/" + hostedWeldOkSectionId).body())
                .contains("LHS-1001")
                .contains("/students/" + visitingStudentId + "/schedule");

        // Unrelated school registrar (North Middle) gets 403 on hosted section, home section, CSV export, and student schedule
        assertThat(otherReg.get("/scheduling/sections/" + hostedWeldOkSectionId).statusCode()).isEqualTo(403);
        assertThat(otherReg.get("/scheduling/sections/" + hostedWeldOkSectionId + "/export.csv").statusCode()).isEqualTo(403);
        assertThat(otherReg.get("/scheduling/sections/" + homeAlgSectionId).statusCode()).isEqualTo(403);
        assertThat(otherReg.get("/students/" + visitingStudentId + "/schedule").statusCode()).isEqualTo(403);
        // Missing section / missing student -> 404
        assertThat(otherReg.get("/scheduling/sections/999999").statusCode()).isEqualTo(404);
        assertThat(otherReg.get("/students/999999/schedule").statusCode()).isEqualTo(404);
        // ...and an unfiltered master schedule shows that school's own sections only
        HttpResponse<String> otherMaster = otherReg.get("/scheduling");
        assertThat(otherMaster.statusCode()).isEqualTo(200);
        // (the course catalog in the create form is district-wide, so check section-only values: rooms and numbers)
        assertThat(otherMaster.body()).contains("M-12").doesNotContain("Shop 2").doesNotContain("CT-2");
        assertThat(otherReg.get("/scheduling?schoolId=" + homeSchoolId).statusCode()).isEqualTo(403);
    }

    @Test
    void studentScheduleTabUsesReusableHeaderShowsFriendly422ConflictsAndAuditsAddAndDrop() throws Exception {
        Browser homeReg = new Browser("198.51.100.31");
        homeReg.signInWithOtp("home.reg@sched.test");

        HttpResponse<String> page = homeReg.get("/students/" + visitingStudentId + "/schedule");
        assertThat(page.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(page);
        String html = page.body();
        // Uses reusable student_header.jte (.b3c-strip) + B3-C shell + Schedule active tree item
        assertThat(html)
                .contains("data-b3c-shell")
                .contains("class=\"b3c-strip\"")
                .contains("Quillfeather, Maya")
                .contains("9940281701")
                .contains("ALG-2")
                .contains("WELD-1");

        // Privacy Blur cookie renders blurred class & data-pii-blur markers
        HttpResponse<String> blurred = homeReg.getWithExtraCookie("/students/" + visitingStudentId + "/schedule", BLUR_COOKIE);
        assertThat(blurred.body())
                .containsPattern("<body[^>]*class=\"[^\"]*\\bis-privacy-blurred\\b")
                .containsPattern("data-pii-blur[^>]*>[^<]*Quillfeather, Maya");

        String csrf = extractCsrf(html);

        // 1. Period overlap conflict (homeBioDayASectionId in P1 overlaps daily homeAlgSectionId in P1) -> 422 friendly error
        HttpResponse<String> overlapResp = homeReg.post("/students/" + visitingStudentId + "/schedule", Map.of(
                "_csrf", csrf,
                "sectionId", Long.toString(homeBioDayASectionId),
                "startDate", "2026-09-02"));
        assertThat(overlapResp.statusCode()).isEqualTo(422);
        assertThat(overlapResp.body())
                .contains("role=\"alert\"")
                .contains("ALG-2");

        // 2. Cross-campus travel-buffer conflict (hostedWeldTightSectionId at 09:00 leaves only 10m after P1 08:50 < 15m) -> 422
        HttpResponse<String> travelResp = homeReg.post("/students/" + visitingStudentId + "/schedule", Map.of(
                "_csrf", csrf,
                "sectionId", Long.toString(hostedWeldTightSectionId),
                "startDate", "2026-09-02"));
        assertThat(travelResp.statusCode()).isEqualTo(422);
        assertThat(travelResp.body())
                .contains("role=\"alert\"")
                .contains("15 minutes")
                .contains("10 minutes");

        // 3. Add a non-conflicting P2 section at Lakeshore High -> 303, then drop it -> 303 (row kept as status='dropped')
        long p2SectionId = courseSections.createSection(districtDs, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, null, bioCourseId, "P2-OK",
                homeP2Id, null, "312", 25, true)).value();
        // Wait: P2 at Lakeshore High is 09:00-09:50, which overlaps hostedWeldOkSectionId (09:10-10:30)!
        // Let's drop hostedWeldOkSectionId first via POST /students/{id}/schedule/{scheduleId}/drop!
        long weldScheduleId = queryLong("SELECT id FROM dbo.student_schedules WHERE student_id = "
                + visitingStudentId + " AND section_id = " + hostedWeldOkSectionId + " AND status = N'active'");

        // Missing CSRF on drop -> 403
        assertThat(homeReg.post("/students/" + visitingStudentId + "/schedule/" + weldScheduleId + "/drop",
                Map.of("endDate", "2026-09-10")).statusCode()).isEqualTo(403);

        // Wrong student ID on drop -> 404 (IDOR protection)
        assertThat(homeReg.post("/students/" + formulaStudentId + "/schedule/" + weldScheduleId + "/drop",
                Map.of("_csrf", csrf, "endDate", "2026-09-10")).statusCode()).isEqualTo(404);

        // Valid drop -> 303, status = 'dropped', record_changes names homeRegistrarId
        HttpResponse<String> dropped = homeReg.post("/students/" + visitingStudentId + "/schedule/" + weldScheduleId + "/drop",
                Map.of("_csrf", csrf, "endDate", "2026-09-10"));
        assertThat(dropped.statusCode()).isEqualTo(303);
        assertThat(queryString("SELECT status FROM dbo.student_schedules WHERE id = " + weldScheduleId)).isEqualTo("dropped");
        assertThat(queryLong("SELECT TOP (1) actor_user_id FROM dbo.record_changes WHERE table_name = N'student_schedules' "
                + "AND record_id = " + weldScheduleId + " AND operation = 'UPDATE' AND column_name = N'status'"))
                .isEqualTo(homeRegistrarId);

        // Now adding p2SectionId (09:00-09:50 at same building Lakeshore High) succeeds!
        HttpResponse<String> added = homeReg.post("/students/" + visitingStudentId + "/schedule", Map.of(
                "_csrf", csrf,
                "sectionId", Long.toString(p2SectionId),
                "startDate", "2026-09-11",
                "seatNumber", "B-7"));
        assertThat(added.statusCode()).isEqualTo(303);

        long newScheduleId = queryLong("SELECT id FROM dbo.student_schedules WHERE student_id = "
                + visitingStudentId + " AND section_id = " + p2SectionId + " AND status = N'active'");
        assertThat(queryLong("SELECT TOP (1) actor_user_id FROM dbo.record_changes WHERE table_name = N'student_schedules' "
                + "AND record_id = " + newScheduleId + " AND operation = 'INSERT'"))
                .isEqualTo(homeRegistrarId);

        // The offering school's registrar can open the master schedule and the hosted section's roster
        assertThat(homeReg.get("/scheduling").statusCode()).isEqualTo(200);
        assertThat(homeReg.get("/scheduling/sections/" + hostedWeldOkSectionId).statusCode()).isEqualTo(200);

        // FERPA access_log_entries recorded our requests
        String schedPath = "/students/" + visitingStudentId + "/schedule";
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(accessActions(schedPath)).contains(
                "viewed_student_schedule|200|" + homeRegistrarId,
                "added_student_schedule|422|" + homeRegistrarId,
                "added_student_schedule|303|" + homeRegistrarId));
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(accessActions("/scheduling")).contains("viewed_master_schedule|200|" + homeRegistrarId);
            assertThat(accessActions("/scheduling/sections/" + hostedWeldOkSectionId))
                    .anyMatch(r -> r.startsWith("viewed_section_roster|200|"));
        });
    }

    @Test
    void rosterEnrollAndDropRequireCsrfAndKeepTheRowWithTheRealActor() throws Exception {
        execute("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + homeSchoolId + ", N'LHS-3003', N'Robin', N'Rostertest', N'10', N'active')");
        long robinId = queryLong("SELECT id FROM dbo.students WHERE sis_id = N'LHS-3003'");
        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte) VALUES "
                + "(" + robinId + ", " + homeSchoolId + ", " + schoolYearId + ", N'10', '2026-08-25', N'active', 1, N'home', 1.00)");
        long rosterSectionId = courseSections.createSection(districtDs, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, null, bioCourseId, "ROSTER-T",
                homeP2Id, null, "313", 2, true)).value();

        Browser homeReg = new Browser("198.51.100.51");
        homeReg.signInWithOtp("home.reg@sched.test");
        HttpResponse<String> page = homeReg.get("/scheduling/sections/" + rosterSectionId);
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("Enroll Student").doesNotContain("Rostertest");
        // The student picker is a scoped search, not a list of every student
        HttpResponse<String> found = homeReg.get("/scheduling/sections/" + rosterSectionId + "/students?q=Rostertest");
        assertThat(found.statusCode()).isEqualTo(200);
        assertNoStoreHeaders(found);
        assertThat(found.body()).contains("value=\"" + robinId + "\"").contains("Rostertest, Robin");
        assertThat(homeReg.get("/scheduling/sections/" + rosterSectionId + "?studentQ=Rostertest").body())
                .contains("value=\"" + robinId + "\"");
        // Copy TSV falls back to a selected textarea when the clipboard API is unavailable
        assertThat(page.body()).contains("Press Ctrl+C");
        String csrf = extractCsrf(page.body());

        String enrollPath = "/scheduling/sections/" + rosterSectionId + "/enroll";
        Map<String, String> enroll = Map.of("studentId", Long.toString(robinId), "startDate", "2026-09-02", "seatNumber", "R-1");
        assertThat(homeReg.post(enrollPath, enroll).statusCode()).isEqualTo(403);

        Map<String, String> withCsrf = new LinkedHashMap<>(enroll);
        withCsrf.put("_csrf", csrf);
        assertThat(homeReg.post(enrollPath, withCsrf).statusCode()).isEqualTo(303);
        long scheduleId = queryLong("SELECT id FROM dbo.student_schedules WHERE student_id = " + robinId
                + " AND section_id = " + rosterSectionId + " AND status = N'active'");
        assertThat(queryLong("SELECT TOP (1) actor_user_id FROM dbo.record_changes WHERE table_name = N'student_schedules' "
                + "AND record_id = " + scheduleId + " AND operation = 'INSERT'")).isEqualTo(homeRegistrarId);
        // enrolling the same student twice is refused with a friendly 422
        assertThat(homeReg.post(enrollPath, withCsrf).statusCode()).isEqualTo(422);

        String dropPath = "/scheduling/sections/" + rosterSectionId + "/schedules/" + scheduleId + "/drop";
        assertThat(homeReg.post(dropPath, Map.of("endDate", "2026-09-10")).statusCode()).isEqualTo(403);
        // a schedule id from another section is not found (IDOR)
        long otherScheduleId = queryLong("SELECT TOP (1) id FROM dbo.student_schedules WHERE section_id = " + homeAlgSectionId);
        assertThat(homeReg.post("/scheduling/sections/" + rosterSectionId + "/schedules/" + otherScheduleId + "/drop",
                Map.of("_csrf", csrf, "endDate", "2026-09-10")).statusCode()).isEqualTo(404);
        assertThat(homeReg.post(dropPath, Map.of("_csrf", csrf, "endDate", "2026-09-10")).statusCode()).isEqualTo(303);
        assertThat(queryString("SELECT status FROM dbo.student_schedules WHERE id = " + scheduleId)).isEqualTo("dropped");
        assertThat(queryLong("SELECT COUNT(*) FROM dbo.student_schedules WHERE id = " + scheduleId)).isEqualTo(1L);

        // staff outside the offering school cannot enroll into the section
        Browser otherReg = new Browser("198.51.100.52");
        otherReg.signInWithOtp("other.reg@sched.test");
        Map<String, String> otherEnroll = new LinkedHashMap<>(enroll);
        otherEnroll.put("_csrf", extractCsrf(otherReg.get("/scheduling").body()));
        assertThat(otherReg.post(enrollPath, otherEnroll).statusCode()).isEqualTo(403);
    }

    @Test
    void schedulingTemplatesAndRenderedPagesContainZeroBannedTrademarks() throws Exception {
        List<Path> templates = filesUnder(Path.of("src/main/jte/scheduling"), ".jte");
        assertThat(templates).isNotEmpty();

        List<String> hits = new ArrayList<>();
        for (Path template : templates) {
            hits.addAll(bannedWordsIn(template.toString(), Files.readString(template)));
        }

        Browser admin = new Browser("198.51.100.41");
        admin.signInWithOtp("admin@sched.test");
        for (String path : List.of(
                "/scheduling",
                "/scheduling/sections/" + hostedWeldOkSectionId,
                "/students/" + visitingStudentId + "/schedule")) {
            HttpResponse<String> resp = admin.get(path);
            assertThat(resp.statusCode()).as(path).isEqualTo(200);
            hits.addAll(bannedWordsIn("GET " + path, resp.body()));
        }
        assertThat(hits).as("banned trademark words").isEmpty();
    }

    // ---- review fixes --------------------------------------------------------------------------------

    @Test
    void uncappedSectionAcceptsEnrollmentsThroughBothEnrollRoutes() throws Exception {
        long uncapped = courseSections.createSection(districtDs, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, null, bioCourseId, "UNCAP", null, null, "401", null, true)).value();
        long first = enrolledStudent("LHS-4001", "Uma", "Uncapped", homeSchoolId);
        long second = enrolledStudent("LHS-4002", "Ugo", "Uncapped", homeSchoolId);

        Browser homeReg = new Browser("198.51.100.61");
        homeReg.signInWithOtp("home.reg@sched.test");
        String csrf = extractCsrf(homeReg.get("/scheduling/sections/" + uncapped).body());
        assertThat(homeReg.post("/scheduling/sections/" + uncapped + "/enroll", Map.of(
                "_csrf", csrf, "studentId", Long.toString(first), "startDate", "2026-09-02")).statusCode()).isEqualTo(303);
        assertThat(homeReg.post("/students/" + second + "/schedule", Map.of(
                "_csrf", csrf, "sectionId", Long.toString(uncapped), "startDate", "2026-09-02")).statusCode()).isEqualTo(303);
    }

    @Test
    void sectionCreateRefusesUnlinkedHostAndForeignPeriodWith422() throws Exception {
        Browser homeReg = new Browser("198.51.100.62");
        homeReg.signInWithOtp("home.reg@sched.test");
        String csrf = extractCsrf(homeReg.get("/scheduling").body());
        Map<String, String> form = new LinkedHashMap<>();
        form.put("_csrf", csrf);
        form.put("schoolId", Long.toString(homeSchoolId));
        form.put("courseId", Long.toString(weldCourseId));
        form.put("sectionNumber", "LINK-X");

        // North Middle has no program link from Lakeshore High
        Map<String, String> unlinked = new LinkedHashMap<>(form);
        unlinked.put("hostSchoolId", Long.toString(otherSchoolId));
        HttpResponse<String> refused = homeReg.post("/scheduling/sections", unlinked);
        assertThat(refused.statusCode()).isEqualTo(422);
        assertThat(refused.body()).contains("no active program link");

        // A hosted section meets on the host's bells, so a Lakeshore High period is refused
        Map<String, String> foreignPeriod = new LinkedHashMap<>(form);
        foreignPeriod.put("hostSchoolId", Long.toString(careerCenterId));
        foreignPeriod.put("bellPeriodId", Long.toString(homeP1Id));
        assertThat(homeReg.post("/scheduling/sections", foreignPeriod).statusCode()).isEqualTo(422);

        // The create form offers only the chosen school's periods
        HttpResponse<String> filtered = homeReg.get("/scheduling?schoolId=" + homeSchoolId);
        assertThat(filtered.body()).contains("value=\"" + homeP1Id + "\"").doesNotContain("Middle Period 1");
    }

    @Test
    void hostRegistrarCannotPlaceStudentsIntoAnotherSchoolsSectionFromTheStudentTab() throws Exception {
        // This student's primary school is the Career Center, so its registrar may edit their schedule...
        long centerStudent = enrolledStudent("CC-5001", "Casey", "Centerkid", careerCenterId);
        Browser hostReg = new Browser("198.51.100.63");
        hostReg.signInWithOtp("host.reg@sched.test");
        HttpResponse<String> tab = hostReg.get("/students/" + centerStudent + "/schedule");
        assertThat(tab.statusCode()).isEqualTo(200);
        // ...but Lakeshore High offers the hosted Welding section, so it is neither offered nor accepted
        assertThat(tab.body()).doesNotContain("CT-2");
        HttpResponse<String> add = hostReg.post("/students/" + centerStudent + "/schedule", Map.of(
                "_csrf", extractCsrf(tab.body()),
                "sectionId", Long.toString(hostedWeldOkSectionId),
                "startDate", "2026-09-02"));
        assertThat(add.statusCode()).isEqualTo(403);
        assertThat(queryLong("SELECT COUNT(*) FROM dbo.student_schedules WHERE student_id = " + centerStudent)).isZero();
    }

    @Test
    void counselorSeesTheHostedSectionButNoUnrelatedNamesOnItsRoster() throws Exception {
        execute("INSERT INTO dbo.users (email, display_name) VALUES (N'counselor@sched.test', N'Cam Counselor')");
        long counselorId = queryLong("SELECT id FROM dbo.users WHERE email = N'counselor@sched.test'");
        assignRole(counselorId, "counselor", homeSchoolId);
        Browser counselor = new Browser("198.51.100.64");
        counselor.signInWithOtp("counselor@sched.test");

        HttpResponse<String> roster = counselor.get("/scheduling/sections/" + hostedWeldOkSectionId);
        // Documented choice: the section opens (200) but shows only students the scope service resolves
        // for the counselor, which is nobody until caseloads exist.
        assertThat(roster.statusCode()).isEqualTo(200);
        assertThat(roster.body())
                .doesNotContain("Quillfeather")
                .doesNotContain("SUM(1,2)")
                // header and table agree: the seats exist, none of them are in the counselor's caseload
                .contains("none in your caseload")
                .contains("are in your caseload");
        HttpResponse<String> csv = counselor.get("/scheduling/sections/" + hostedWeldOkSectionId + "/export.csv");
        assertThat(csv.statusCode()).isEqualTo(200);
        assertThat(csv.body()).doesNotContain("Quillfeather");
    }

    @Test
    void fullSectionAsksEditorsToConfirmAnOverrideAndRecordsIt() throws Exception {
        long full = courseSections.createSection(districtDs, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, null, bioCourseId, "FULL-1", null, null, "402", 1, true)).value();
        long seated = enrolledStudent("LHS-6001", "Sam", "Seated", homeSchoolId);
        long extra = enrolledStudent("LHS-6002", "Eve", "Extra", homeSchoolId);
        studentSchedules.enrollInSection(districtDs, homeRegistrarId,
                new EnrollStudentRequest(seated, full, LocalDate.of(2026, 9, 1), null, null));

        Browser homeReg = new Browser("198.51.100.65");
        homeReg.signInWithOtp("home.reg@sched.test");
        String csrf = extractCsrf(homeReg.get("/scheduling/sections/" + full).body());
        Map<String, String> enroll = new LinkedHashMap<>();
        enroll.put("_csrf", csrf);
        enroll.put("studentId", Long.toString(extra));
        enroll.put("startDate", "2026-09-02");
        HttpResponse<String> warned = homeReg.post("/scheduling/sections/" + full + "/enroll", enroll);
        assertThat(warned.statusCode()).isEqualTo(422);
        assertThat(warned.body())
                .contains("This section is full")
                .contains("name=\"overrideCapacity\"")
                .contains("Enroll anyway");
        assertThat(queryLong("SELECT COUNT(*) FROM dbo.student_schedules WHERE student_id = " + extra)).isZero();

        enroll.put("overrideCapacity", "1");
        assertThat(homeReg.post("/scheduling/sections/" + full + "/enroll", enroll).statusCode()).isEqualTo(303);
        long scheduleId = queryLong("SELECT id FROM dbo.student_schedules WHERE student_id = " + extra);
        assertThat(queryString("SELECT CONCAT(new_value, '@', actor_user_id) FROM dbo.record_changes "
                + "WHERE table_name = N'student_schedules' AND record_id = " + scheduleId
                + " AND column_name = N'capacity_override'"))
                .contains("1 of 1")
                .endsWith("@" + homeRegistrarId);
    }

    @Test
    void rosterGetIssuesTheSameNumberOfQueriesFor30And300RowsAndSearchIsCappedAndAudited() throws Exception {
        execute("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Roster Load High')");
        long loadSchool = queryLong("SELECT id FROM dbo.schools WHERE name = N'Roster Load High'");
        execute("INSERT INTO dbo.users (email, display_name) VALUES (N'load.reg@sched.test', N'Lee LoadReg')");
        long loadRegId = queryLong("SELECT id FROM dbo.users WHERE email = N'load.reg@sched.test'");
        assignRole(loadRegId, "registrar", loadSchool);
        long small = courseSections.createSection(districtDs, new SectionInput(
                schoolYearId, null, loadSchool, null, bioCourseId, "LOAD-30", null, null, null, null, true)).value();
        long large = courseSections.createSection(districtDs, new SectionInput(
                schoolYearId, null, loadSchool, null, bioCourseId, "LOAD-300", null, null, null, null, true)).value();
        seedRoster(loadSchool, small, "L30-", 30);
        seedRoster(loadSchool, large, "L300-", 300);

        Browser loadReg = new Browser("198.51.100.66");
        loadReg.signInWithOtp("load.reg@sched.test");
        // Warm up templates and caches
        assertThat(loadReg.get("/scheduling/sections/" + small).statusCode()).isEqualTo(200);
        assertThat(loadReg.get("/scheduling/sections/" + large).statusCode()).isEqualTo(200);

        int smallQueries = countRequestStatements(() -> loadReg.get("/scheduling/sections/" + small));
        int largeQueries = countRequestStatements(() -> loadReg.get("/scheduling/sections/" + large));
        assertThat(largeQueries).as("statements for a 300-row roster vs a 30-row roster").isEqualTo(smallQueries);
        assertThat(smallQueries).isPositive().isLessThan(25);

        HttpResponse<String> largePage = loadReg.get("/scheduling/sections/" + large);
        assertThat(countOccurrences(largePage.body(), "<tr>")).isEqualTo(301); // header + 300 seats
        System.out.println("ROSTER_TIMING rows=30 statements=" + smallQueries + " medianMs=" + medianMillis(loadReg, small));
        System.out.println("ROSTER_TIMING rows=300 statements=" + largeQueries + " medianMs=" + medianMillis(loadReg, large));

        HttpResponse<String> search = loadReg.get("/scheduling/sections/" + small + "/students?q=Load");
        assertThat(search.statusCode()).isEqualTo(200);
        assertThat(Pattern.compile("<option value=\"\\d+\"").matcher(search.body()).results().count()).isEqualTo(20L);
        String searchPath = "/scheduling/sections/" + small + "/students";
        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(accessActions(searchPath))
                .contains("searched_schedulable_students|200|" + loadRegId));
        // Staff without edit rights at the offering school get no search
        Browser hostReg = new Browser("198.51.100.67");
        hostReg.signInWithOtp("host.reg@sched.test");
        assertThat(hostReg.get(searchPath + "?q=Load").statusCode()).isEqualTo(403);
    }

    @Test
    void studentTabDropFollowsTheSameRuleAsTheRosterDrop() throws Exception {
        // A section offered by the Career Center itself, which Lakeshore High staff cannot edit
        long centerSection = courseSections.createSection(districtDs, new SectionInput(
                schoolYearId, null, careerCenterId, null, bioCourseId, "CC-OWN", null, null, "C-9", null, true)).value();
        long student = enrolledStudent("LHS-7001", "Dee", "Dropcheck", homeSchoolId);
        long scheduleId = studentSchedules.enrollInSection(districtDs, adminUserId,
                new EnrollStudentRequest(student, centerSection, LocalDate.of(2026, 9, 1), null, null)).value();

        Browser homeReg = new Browser("198.51.100.68");
        homeReg.signInWithOtp("home.reg@sched.test");
        HttpResponse<String> tab = homeReg.get("/students/" + student + "/schedule");
        assertThat(tab.statusCode()).isEqualTo(200);
        String dropAction = "/students/" + student + "/schedule/" + scheduleId + "/drop";
        assertThat(tab.body()).contains("CC-OWN").doesNotContain(dropAction);
        assertThat(homeReg.post(dropAction, Map.of("_csrf", extractCsrf(tab.body()), "endDate", "2026-09-10"))
                .statusCode()).isEqualTo(403);
        assertThat(queryString("SELECT status FROM dbo.student_schedules WHERE id = " + scheduleId)).isEqualTo("active");
    }

    @Test
    void rosterHidesDropButtonsForStudentsTheViewerCannotDrop() throws Exception {
        long section = courseSections.createSection(districtDs, new SectionInput(
                schoolYearId, null, homeSchoolId, null, bioCourseId, "MIXED", null, null, "403", null, true)).value();
        long own = enrolledStudent("LHS-8001", "Oli", "Ownschool", homeSchoolId);
        long visitor = enrolledStudent("NM-8002", "Vic", "Visitormiddle", otherSchoolId);
        long ownSeat = studentSchedules.enrollInSection(districtDs, adminUserId,
                new EnrollStudentRequest(own, section, LocalDate.of(2026, 9, 1), null, null)).value();
        long visitorSeat = studentSchedules.enrollInSection(districtDs, adminUserId,
                new EnrollStudentRequest(visitor, section, LocalDate.of(2026, 9, 1), null, null)).value();

        Browser homeReg = new Browser("198.51.100.69");
        homeReg.signInWithOtp("home.reg@sched.test");
        String body = homeReg.get("/scheduling/sections/" + section).body();
        assertThat(body)
                .contains("/scheduling/sections/" + section + "/schedules/" + ownSeat + "/drop")
                .doesNotContain("/scheduling/sections/" + section + "/schedules/" + visitorSeat + "/drop")
                .contains("Visitormiddle");
    }

    private static void seedRoster(long schoolId, long sectionId, String prefix, int count) throws SQLException {
        execute("""
                WITH n AS (SELECT TOP (%d) ROW_NUMBER() OVER (ORDER BY (SELECT NULL)) AS i FROM sys.all_objects)
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                SELECT %d, CONCAT(N'%s', i), N'Pat', CONCAT(N'Loadtest', RIGHT(CONCAT(N'0000', i), 4), N'%s'), N'10', N'active' FROM n;
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte)
                SELECT id, %d, %d, N'10', '2026-08-25', N'active', 1, N'home', 1.00 FROM dbo.students WHERE sis_id LIKE N'%s%%';
                INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status)
                SELECT id, %d, '2026-09-01', N'active' FROM dbo.students WHERE sis_id LIKE N'%s%%';
                """.formatted(count, schoolId, prefix, prefix, schoolId, schoolYearId, prefix, sectionId, prefix));
    }

    private int countRequestStatements(ThrowingRequest request) throws Exception {
        CountingDataSources.reset();
        CountingDataSources.enabled = true;
        try {
            assertThat(request.send().statusCode()).isEqualTo(200);
        } finally {
            CountingDataSources.enabled = false;
        }
        return CountingDataSources.requestStatements();
    }

    private long medianMillis(Browser browser, long sectionId) throws Exception {
        List<Long> samples = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            long t0 = System.nanoTime();
            assertThat(browser.get("/scheduling/sections/" + sectionId).statusCode()).isEqualTo(200);
            samples.add((System.nanoTime() - t0) / 1_000_000);
        }
        samples.sort(null);
        return samples.get(samples.size() / 2);
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            count++;
        }
        return count;
    }

    private static long enrolledStudent(String sisId, String first, String last, long schoolId) throws SQLException {
        execute("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) VALUES ("
                + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last + "', N'10', N'active')");
        long id = queryLong("SELECT id FROM dbo.students WHERE sis_id = N'" + sisId + "'");
        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte) VALUES ("
                + id + ", " + schoolId + ", " + schoolYearId + ", N'10', '2026-08-25', N'active', 1, N'home', 1.00)");
        return id;
    }

    @FunctionalInterface
    private interface ThrowingRequest {
        HttpResponse<String> send() throws Exception;
    }

    /**
     * Wraps the district pool so a test can count the JDBC statements one request prepares. Only statements
     * prepared on Tomcat request threads ({@code http-nio-*}) count, so background writers do not add noise.
     * One wrapper per pool keeps Spring's connection-per-transaction binding intact.
     */
    static final class CountingDataSources {
        static volatile boolean enabled;
        private static final Map<String, java.util.concurrent.atomic.AtomicInteger> PER_THREAD = new ConcurrentHashMap<>();
        private static final Map<DataSource, DataSource> WRAPPERS = java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());

        static void reset() {
            PER_THREAD.clear();
        }

        static int requestStatements() {
            return PER_THREAD.entrySet().stream()
                    .filter(e -> e.getKey().startsWith("http-nio"))
                    .mapToInt(e -> e.getValue().get())
                    .sum();
        }

        static DataSource wrap(DataSource target) {
            return WRAPPERS.computeIfAbsent(target, t -> (DataSource) java.lang.reflect.Proxy.newProxyInstance(
                    DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                        Object result = invoke(t, method, args);
                        return result instanceof Connection c && method.getName().equals("getConnection")
                                ? countingConnection(c)
                                : result;
                    }));
        }

        private static Connection countingConnection(Connection target) {
            return (Connection) java.lang.reflect.Proxy.newProxyInstance(
                    Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        String name = method.getName();
                        if (enabled && (name.equals("prepareStatement") || name.equals("createStatement") || name.equals("prepareCall"))) {
                            PER_THREAD.computeIfAbsent(Thread.currentThread().getName(),
                                    k -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
                        }
                        return invoke(target, method, args);
                    });
        }

        private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            }
        }
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private static void assertNoStoreHeaders(HttpResponse<String> response) {
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(response.headers().allValues("Vary")).anyMatch(v -> v.contains("Cookie"));
    }

    private static String extractCsrf(String html) {
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(m.find()).as("CSRF hidden input in HTML").isTrue();
        return m.group(1);
    }

    private static List<String> bannedWordsIn(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return BANNED_WORDS.stream()
                .filter(w -> lower.contains(w.toLowerCase(Locale.ROOT)))
                .map(w -> where + " contains \"" + w + "\"")
                .toList();
    }

    private static List<Path> filesUnder(Path root, String suffix) throws IOException {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(suffix)).sorted().toList();
        }
    }

    private final class Browser {
        private final String clientIp;
        private final Map<String, String> cookies = new LinkedHashMap<>();
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

        Browser(String clientIp) {
            this.clientIp = clientIp;
        }

        void signInWithOtp(String email) throws Exception {
            HttpResponse<String> signInPage = get("/sign-in");
            assertThat(signInPage.statusCode()).isEqualTo(200);
            HttpResponse<String> requested = post("/sign-in/email", Map.of(
                    "_csrf", extractCsrf(signInPage.body()),
                    "email", email));
            assertThat(requested.statusCode()).isEqualTo(200);
            String code = OTP_CODES.get(email.toLowerCase(Locale.ROOT));
            assertThat(code).isNotBlank();
            HttpResponse<String> verified = post("/sign-in/email/verify", Map.of(
                    "_csrf", extractCsrf(requested.body()),
                    "email", email,
                    "code", code));
            assertThat(verified.statusCode()).isEqualTo(302);
        }

        HttpResponse<String> get(String path) throws Exception {
            return getWithExtraCookie(path, null);
        }

        HttpResponse<String> getWithExtraCookie(String path, String extraCookie) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-Forwarded-Host", "sched-web.test")
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html");
            addCookies(req, extraCookie);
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
                    .header("X-Forwarded-Host", "sched-web.test")
                    .header("X-Forwarded-For", clientIp)
                    .header("Accept", "text/html")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            addCookies(req, null);
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            storeCookies(resp);
            return resp;
        }

        private void addCookies(HttpRequest.Builder req, String extraCookie) {
            List<String> parts = new ArrayList<>();
            cookies.forEach((k, v) -> parts.add(k + "=" + v));
            if (extraCookie != null && !extraCookie.isBlank()) {
                parts.add(extraCookie);
            }
            if (!parts.isEmpty()) {
                req.header("Cookie", String.join("; ", parts));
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

    private static void assignRole(long userId, String roleKey, Long schoolId) throws SQLException {
        execute("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                + "SELECT " + userId + ", id, " + (schoolId == null ? "NULL" : schoolId)
                + " FROM dbo.roles WHERE role_key = N'" + roleKey + "'");
    }

    private static List<String> accessActions(String path) throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(DB_DISTRICT), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                var ps = c.prepareStatement("SELECT action, http_status, user_id FROM dbo.access_log_entries WHERE path = ?")) {
            ps.setString(1, path);
            List<String> rows = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(rs.getString(1) + "|" + rs.getInt(2) + "|" + rs.getString(3));
                }
            }
            return rows;
        }
    }

    private static long queryLong(String sql) throws SQLException {
        return Long.parseLong(queryString(sql));
    }

    private static String queryString(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(DB_DISTRICT), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(jdbcUrl(DB_DISTRICT), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String jdbcUrl(String database) {
        return "jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + database + ";encrypt=true;trustServerCertificate=true";
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor("sched-web", "Lakeshore Schools", Set.of("sched-web.test"),
                jdbcUrl(DB_DISTRICT), null, SQL_SERVER.getUsername(), SQL_SERVER.getPassword(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({
        HydrogenSecurityConfig.class,
        HydrogenSessionConfig.class,
        SignInController.class,
        RoleService.class,
        RoleRepository.class,
        StudentScopeService.class,
        EnrollmentDomainConfig.class,
        SchedulingDomainConfig.class,
        StudentWeb.class,
        SchedulingWeb.class,
        SchedulingController.class,
        PrivacyBlurController.class,
        PrivacyBlurFilter.class,
        AccessLogWebConfig.class,
        AccessLogRepository.class
    })
    static class TestApp {

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            // A spy whose district pool counts statements, for the roster query-count test
            TenantPoolManager pools = org.mockito.Mockito.spy(new TenantPoolManager(16, 4));
            org.mockito.Mockito.doAnswer(inv -> CountingDataSources.wrap((DataSource) inv.callRealMethod()))
                    .when(pools).primaryFor(org.mockito.ArgumentMatchers.any());
            return pools;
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
            return OpsDataSourceProvider.multi(new DriverManagerDataSource(
                    jdbcUrl(DB_OPS), SQL_SERVER.getUsername(), SQL_SERVER.getPassword()));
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
            return (slug, email, code) -> OTP_CODES.put(email.toLowerCase(Locale.ROOT), code);
        }
    }
}
