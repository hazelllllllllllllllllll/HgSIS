package org.hydrogen.domain.printing;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Types;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.printing.StudentPrintPacketModels.OptionItem;
import org.hydrogen.domain.printing.StudentPrintPacketModels.PrintCenterSnapshot;
import org.hydrogen.domain.printing.StudentPrintPacketModels.PrintFilter;
import org.hydrogen.domain.printing.StudentPrintPacketModels.PrintableStudentPacket;
import org.hydrogen.domain.printing.StudentPrintPacketModels.ScheduleEntry;
import org.hydrogen.domain.printing.StudentPrintPacketModels.SortOrder;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server integration tests for {@link StudentPrintPacketService}:
 * <ul>
 *   <li>Batched schedule, homeroom, bus summary, counselor, and {@code student_portal_accounts} assembly;</li>
 *   <li>{@link SortOrder#HOMEROOM}, {@link SortOrder#GRADE}, and {@link SortOrder#LAST_NAME} sort orders;</li>
 *   <li>Strict {@link StudentScopeService} building isolation (School A staff cannot print School B students);</li>
 *   <li>Explicit {@code studentIds} filtering, homeroom/search filtering, and {@code assembleSingle}.</li>
 * </ul>
 */
class StudentPrintPacketServiceTest {

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static StudentPrintPacketService service;

    private static long schoolAId;
    private static long schoolBId;
    private static long schoolYearId;
    private static long term1Id;
    private static long term2Id;

    private static long districtAdminId;
    private static long schoolARegistrarId;
    private static long noScopeUserId;

    private static long homeroom204SectionId;
    private static long homeroom102SectionId;

    private static long studentZoeId;
    private static long studentLiamId;
    private static long studentNoahId;
    private static long studentMayaId;
    private static long studentSchoolBId;

    @BeforeAll
    static void setup() {
        dbName = SharedSqlServer.createDatabase("print_pkt_dom");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());

        TenantDescriptor tenant = new TenantDescriptor(
                "print-dom",
                "Cedar Lakes Schools",
                Set.of("print-dom.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        service = new StudentPrintPacketService(new StudentScopeService());
        JdbcClient jdbc = JdbcClient.create(ds);

        long districtId = insert(
                jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'print-dom', N'Cedar Lakes Schools')");
        schoolAId = insert(
                jdbc,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Northview High', N'05501')");
        schoolBId = insert(
                jdbc,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Lakewood Middle', N'05502')");

        schoolYearId = insert(
                jdbc,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-24', '2027-06-11', 1)");
        term1Id = insert(
                jdbc,
                "INSERT INTO dbo.terms (school_year_id, school_id, name, starts_on, ends_on, code, term_kind, is_current) "
                        + "VALUES (" + schoolYearId + ", NULL, N'Semester 1', '2026-08-24', '2027-01-22', N'S1', N'semester', 1)");
        term2Id = insert(
                jdbc,
                "INSERT INTO dbo.terms (school_year_id, school_id, name, starts_on, ends_on, code, term_kind, is_current) "
                        + "VALUES (" + schoolYearId + ", NULL, N'Semester 2', '2027-01-25', '2027-06-11', N'S2', N'semester', 0)");

        districtAdminId = createUserWithRole(jdbc, "admin@print-dom.test", "Taylor Admin", "district_admin", null);
        schoolARegistrarId = createUserWithRole(jdbc, "registrar-a@print-dom.test", "Morgan Registrar", "registrar", schoolAId);
        noScopeUserId = createUserWithRole(jdbc, "driver@print-dom.test", "Casey Driver", "bus_driver", schoolAId);

        long teacherRiveraId = createUser(jdbc, "rivera@print-dom.test", "Ms. Rivera");
        long teacherPatelId = createUser(jdbc, "patel@print-dom.test", "Mr. Patel");
        long teacherChoId = createUser(jdbc, "cho@print-dom.test", "Ms. Cho");
        long coTeacherId = createUser(jdbc, "coteacher@print-dom.test", "Mr. CoTeacher");

        long counselorBrooksId = createUserWithRole(jdbc, "brooks@print-dom.test", "Jordan Brooks", "counselor", schoolAId);
        long counselorVegaId = createUserWithRole(jdbc, "vega@print-dom.test", "Elena Vega", "counselor", schoolAId);

        // Bell schedule & periods for School A
        long bellScheduleAId = insert(
                jdbc,
                "INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, schedule_kind, is_default, active) "
                        + "VALUES (" + schoolAId + ", " + schoolYearId + ", N'Regular Bell', N'regular', 1, 1)");
        long hrPeriodId = insert(
                jdbc,
                "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, is_attendance_period, sort_order) "
                        + "VALUES (" + bellScheduleAId + ", 0, N'HR', N'Homeroom', '08:00:00', '08:25:00', 25, 1, 1, 10)");
        long p1PeriodId = insert(
                jdbc,
                "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, is_attendance_period, sort_order) "
                        + "VALUES (" + bellScheduleAId + ", 1, N'P1', N'Period 1', '08:30:00', '09:20:00', 50, 0, 1, 20)");
        long p2PeriodId = insert(
                jdbc,
                "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, is_attendance_period, sort_order) "
                        + "VALUES (" + bellScheduleAId + ", 2, N'P2', N'Period 2', '09:25:00', '10:15:00', 50, 0, 1, 30)");

        // Courses
        long hrCourseId = insert(
                jdbc,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                        + districtId + ", " + schoolAId + ", N'HR100', N'Advisory Homeroom')");
        long mathCourseId = insert(
                jdbc,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                        + districtId + ", " + schoolAId + ", N'MATH101', N'Algebra I')");
        long artCourseId = insert(
                jdbc,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                        + districtId + ", " + schoolAId + ", N'ART200', N'Studio Art')");

        // Sections (Term 1 & full-year + Term 2)
        homeroom204SectionId = insert(
                jdbc,
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, rotation_day_code, room, active, is_homeroom) "
                        + "VALUES (" + schoolYearId + ", NULL, " + schoolAId + ", " + hrCourseId + ", N'01', " + hrPeriodId + ", NULL, N'204', 1, 1)");
        homeroom102SectionId = insert(
                jdbc,
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, rotation_day_code, room, active, is_homeroom) "
                        + "VALUES (" + schoolYearId + ", NULL, " + schoolAId + ", " + hrCourseId + ", N'02', " + hrPeriodId + ", NULL, N'102', 1, 1)");
        long mathSectionId = insert(
                jdbc,
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, rotation_day_code, room, active, is_homeroom) "
                        + "VALUES (" + schoolYearId + ", " + term1Id + ", " + schoolAId + ", " + mathCourseId + ", N'01', " + p1PeriodId + ", N'A', N'110', 1, 0)");
        long artTerm2SectionId = insert(
                jdbc,
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, rotation_day_code, room, active, is_homeroom) "
                        + "VALUES (" + schoolYearId + ", " + term2Id + ", " + schoolAId + ", " + artCourseId + ", N'03', " + p2PeriodId + ", N'B', N'305', 1, 0)");

        // Section teachers (insert co_teacher first on mathSectionId to prove primary wins!)
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(homeroom204SectionId, teacherRiveraId).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(homeroom102SectionId, teacherChoId).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'co_teacher', 1)")
                .params(mathSectionId, coTeacherId).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(mathSectionId, teacherPatelId).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(artTerm2SectionId, teacherChoId).update();

        // Students + open enrollments
        studentZoeId = createStudentWithEnrollment(jdbc, schoolAId, "S-1001", "Zoe", "Alvarez", "K");
        studentLiamId = createStudentWithEnrollment(jdbc, schoolAId, "S-1002", "Liam", "Bennett", "PK");
        studentNoahId = createStudentWithEnrollment(jdbc, schoolAId, "S-1003", "Noah", "Carter", "10");
        studentMayaId = createStudentWithEnrollment(jdbc, schoolAId, "S-1004", "Maya", "Davis", "02");
        studentSchoolBId = createStudentWithEnrollment(jdbc, schoolBId, "S-2001", "Ethan", "Evans", "09");

        // Student schedules
        enrollSchedule(jdbc, studentZoeId, homeroom204SectionId);
        enrollSchedule(jdbc, studentZoeId, mathSectionId);
        enrollSchedule(jdbc, studentZoeId, artTerm2SectionId);

        enrollSchedule(jdbc, studentLiamId, homeroom102SectionId);
        enrollSchedule(jdbc, studentLiamId, mathSectionId);

        // Noah has no homeroom-flagged period -> falls back to earliest period (Rm 110 · Mr. Patel)
        enrollSchedule(jdbc, studentNoahId, mathSectionId);

        // Maya has no schedule -> Unassigned

        // Transportation: Zoe gets AM + PM bus routes; Liam & Noah get profile mode fallbacks
        long routeAmId = insert(
                jdbc,
                "INSERT INTO dbo.transport_routes (school_year_id, school_id, route_code, route_name, bus_number, leg_type, active) "
                        + "VALUES (" + schoolYearId + ", " + schoolAId + ", N'SC-R12', N'North Loop AM', N'12', N'am', 1)");
        long routePmId = insert(
                jdbc,
                "INSERT INTO dbo.transport_routes (school_year_id, school_id, route_code, route_name, bus_number, leg_type, active) "
                        + "VALUES (" + schoolYearId + ", " + schoolAId + ", N'SC-R12', N'North Loop PM', N'12', N'pm', 1)");
        long stopAmId = insert(
                jdbc,
                "INSERT INTO dbo.transport_stops (route_id, stop_sequence, description, scheduled_time, active) "
                        + "VALUES (" + routeAmId + ", 1, N'Oak & Maple', '07:35:00', 1)");
        long stopPmId = insert(
                jdbc,
                "INSERT INTO dbo.transport_stops (route_id, stop_sequence, description, scheduled_time, active) "
                        + "VALUES (" + routePmId + ", 1, N'Oak & Maple', '15:10:00', 1)");

        jdbc.sql("""
                INSERT INTO dbo.student_transport_assignments
                    (student_id, school_year_id, leg_type, route_id, stop_id, days_mask, effective_from, active)
                VALUES (?, ?, N'am', ?, ?, 31, '2026-08-24', 1)
                """).params(studentZoeId, schoolYearId, routeAmId, stopAmId).update();
        jdbc.sql("""
                INSERT INTO dbo.student_transport_assignments
                    (student_id, school_year_id, leg_type, route_id, stop_id, days_mask, effective_from, active)
                VALUES (?, ?, N'pm', ?, ?, 31, '2026-08-24', 1)
                """).params(studentZoeId, schoolYearId, routePmId, stopPmId).update();

        jdbc.sql("""
                INSERT INTO dbo.student_transport_profiles
                    (student_id, school_year_id, default_am_mode, default_pm_mode)
                VALUES (?, ?, N'carline', N'aftercare')
                """).params(studentLiamId, schoolYearId).update();
        jdbc.sql("""
                INSERT INTO dbo.student_transport_profiles
                    (student_id, school_year_id, default_am_mode, default_pm_mode)
                VALUES (?, ?, N'bus', N'walker')
                """).params(studentNoahId, schoolYearId).update();

        // Student portal accounts: Zoe enabled, Liam revoked
        long zoePortalUserId = createUser(jdbc, "s-1001@students.print-dom.test", "Zoe Alvarez");
        jdbc.sql("""
                INSERT INTO dbo.student_portal_accounts
                    (student_id, user_id, email, enabled, provisioned_by_user_id)
                VALUES (?, ?, N's-1001@students.print-dom.test', 1, ?)
                """).params(studentZoeId, zoePortalUserId, districtAdminId).update();

        long liamPortalUserId = createUser(jdbc, "s-1002@students.print-dom.test", "Liam Bennett");
        jdbc.sql("""
                INSERT INTO dbo.student_portal_accounts
                    (student_id, user_id, email, enabled, provisioned_by_user_id, revoked_at, revoked_by_user_id)
                VALUES (?, ?, N's-1002@students.print-dom.test', 0, ?, SYSUTCDATETIME(), ?)
                """).params(studentLiamId, liamPortalUserId, districtAdminId, districtAdminId).update();

        // Counselors: Zoe gets explicit override (Jordan Brooks); A-C rule assigns Elena Vega to Liam & Noah
        jdbc.sql("""
                INSERT INTO dbo.student_counselor_assignments
                    (student_id, school_id, school_year_id, counselor_user_id, is_primary, assignment_reason, effective_from, active)
                VALUES (?, ?, ?, ?, 1, N'manual_override', '2026-08-24', 1)
                """).params(studentZoeId, schoolAId, schoolYearId, counselorBrooksId).update();

        jdbc.sql("""
                INSERT INTO dbo.counselor_caseload_rules
                    (school_id, school_year_id, counselor_user_id, rule_name, priority, last_name_start, last_name_end, active)
                VALUES (?, ?, ?, N'Alpha A-C', 1, N'A', N'C', 1)
                """).params(schoolAId, schoolYearId, counselorVegaId).update();
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void batchedAssemblyPopulatesSchedulesHomeroomBusCounselorAndPortal() {
        PrintFilter filter = new PrintFilter(
                schoolAId, schoolYearId, term1Id, null, null, List.of(), SortOrder.LAST_NAME, null);

        PrintCenterSnapshot snapshot = service.loadCenter(ds, districtAdminId, filter);

        assertThat(snapshot.schoolYearName()).isEqualTo("2026-27");
        assertThat(snapshot.selectedSchoolYearId()).isEqualTo(schoolYearId);
        assertThat(snapshot.termLabel()).isEqualTo("Semester 1");
        assertThat(snapshot.selectedTermId()).isEqualTo(term1Id);
        assertThat(snapshot.grades()).containsExactly("PK", "K", "02", "10");
        assertThat(snapshot.homerooms())
                .extracting(OptionItem::label)
                .containsExactly("Rm 102 \u00B7 Ms. Cho", "Rm 204 \u00B7 Ms. Rivera");
        assertThat(snapshot.totalMatched()).isEqualTo(4);
        assertThat(snapshot.students()).hasSize(4);

        PrintableStudentPacket zoe = snapshot.students().stream()
                .filter(p -> p.studentId() == studentZoeId)
                .findFirst()
                .orElseThrow();
        assertThat(zoe.displayName()).isEqualTo("Zoe Alvarez");
        assertThat(zoe.localId()).isEqualTo("S-1001");
        assertThat(zoe.schoolName()).isEqualTo("Northview High");
        assertThat(zoe.homeroomLabel()).isEqualTo("Rm 204 \u00B7 Ms. Rivera");
        assertThat(zoe.counselorName()).isEqualTo("Jordan Brooks");
        assertThat(zoe.amBusSummary()).isEqualTo("Route SC-R12 \u00B7 Oak & Maple (7:35 AM)");
        assertThat(zoe.pmBusSummary()).isEqualTo("Route SC-R12 \u00B7 Oak & Maple (3:10 PM)");
        assertThat(zoe.portalProvisioned()).isTrue();
        assertThat(zoe.portalEmail()).isEqualTo("s-1001@students.print-dom.test");
        // Term 1 filter includes full-year homeroom + Term 1 Math, excluding Term 2 Studio Art.
        assertThat(zoe.schedule()).hasSize(2);
        assertThat(zoe.schedule().get(0)).isEqualTo(new ScheduleEntry(
                "Homeroom",
                "8:00 AM \u2013 8:25 AM",
                "HR100",
                "Advisory Homeroom",
                "01",
                "Ms. Rivera",
                "204",
                "Daily"));
        assertThat(zoe.schedule().get(1)).isEqualTo(new ScheduleEntry(
                "Period 1",
                "8:30 AM \u2013 9:20 AM",
                "MATH101",
                "Algebra I",
                "01",
                "Mr. Patel",
                "110",
                "A"));

        PrintableStudentPacket liam = snapshot.students().stream()
                .filter(p -> p.studentId() == studentLiamId)
                .findFirst()
                .orElseThrow();
        assertThat(liam.homeroomLabel()).isEqualTo("Rm 102 \u00B7 Ms. Cho");
        assertThat(liam.counselorName()).isEqualTo("Elena Vega");
        assertThat(liam.amBusSummary()).isEqualTo("Carline");
        assertThat(liam.pmBusSummary()).isEqualTo("Aftercare");
        assertThat(liam.portalProvisioned()).isFalse();
        assertThat(liam.portalEmail()).isEmpty();

        PrintableStudentPacket noah = snapshot.students().stream()
                .filter(p -> p.studentId() == studentNoahId)
                .findFirst()
                .orElseThrow();
        assertThat(noah.homeroomLabel()).isEqualTo("Rm 110 \u00B7 Mr. Patel");
        assertThat(noah.counselorName()).isEqualTo("Elena Vega");
        assertThat(noah.amBusSummary()).isEmpty();
        assertThat(noah.pmBusSummary()).isEqualTo("Walker");

        PrintableStudentPacket maya = snapshot.students().stream()
                .filter(p -> p.studentId() == studentMayaId)
                .findFirst()
                .orElseThrow();
        assertThat(maya.homeroomLabel()).isEqualTo("Unassigned");
        assertThat(maya.counselorName()).isEmpty();
        assertThat(maya.schedule()).isEmpty();
    }

    @Test
    void sortOrdersOrderByHomeroomGradeAndLastName() {
        List<PrintableStudentPacket> byHomeroom = service.assembleBulk(
                ds,
                districtAdminId,
                new PrintFilter(schoolAId, schoolYearId, term1Id, null, null, List.of(), SortOrder.HOMEROOM, null));
        assertThat(byHomeroom)
                .extracting(PrintableStudentPacket::studentId)
                .containsExactly(studentLiamId, studentNoahId, studentZoeId, studentMayaId);
        assertThat(byHomeroom.get(3).homeroomLabel()).isEqualTo("Unassigned");

        List<PrintableStudentPacket> byGrade = service.assembleBulk(
                ds,
                districtAdminId,
                new PrintFilter(schoolAId, schoolYearId, term1Id, null, null, List.of(), SortOrder.GRADE, null));
        assertThat(byGrade)
                .extracting(PrintableStudentPacket::studentId)
                .containsExactly(studentLiamId, studentZoeId, studentMayaId, studentNoahId);

        List<PrintableStudentPacket> byLastName = service.assembleBulk(
                ds,
                districtAdminId,
                new PrintFilter(schoolAId, schoolYearId, term1Id, null, null, List.of(), SortOrder.LAST_NAME, null));
        assertThat(byLastName)
                .extracting(PrintableStudentPacket::studentId)
                .containsExactly(studentZoeId, studentLiamId, studentNoahId, studentMayaId);
    }

    @Test
    void strictStudentScopeEnforcesBuildingIsolation() {
        // School A registrar sees ONLY School A students and ONLY School A in dropdowns.
        PrintCenterSnapshot registrarSnapshot = service.loadCenter(
                ds,
                schoolARegistrarId,
                new PrintFilter(null, schoolYearId, term1Id, null, null, List.of(), SortOrder.LAST_NAME, null));
        assertThat(registrarSnapshot.schools())
                .extracting(OptionItem::value)
                .containsExactly(Long.toString(schoolAId));
        assertThat(registrarSnapshot.students())
                .extracting(PrintableStudentPacket::studentId)
                .containsExactlyInAnyOrder(studentZoeId, studentLiamId, studentNoahId, studentMayaId)
                .doesNotContain(studentSchoolBId);

        // Requesting School B explicitly yields empty for School A registrar.
        List<PrintableStudentPacket> schoolBAttempt = service.assembleBulk(
                ds,
                schoolARegistrarId,
                new PrintFilter(schoolBId, schoolYearId, term1Id, null, null, List.of(), SortOrder.LAST_NAME, null));
        assertThat(schoolBAttempt).isEmpty();

        // Passing School B student ID alongside School A student ID filters out School B student silently.
        List<PrintableStudentPacket> mixedIdsAttempt = service.assembleBulk(
                ds,
                schoolARegistrarId,
                new PrintFilter(
                        null,
                        schoolYearId,
                        term1Id,
                        null,
                        null,
                        List.of(studentZoeId, studentSchoolBId),
                        SortOrder.LAST_NAME,
                        null));
        assertThat(mixedIdsAttempt)
                .extracting(PrintableStudentPacket::studentId)
                .containsExactly(studentZoeId);

        // assembleSingle refuses School B student for School A registrar.
        assertThat(service.assembleSingle(ds, schoolARegistrarId, studentSchoolBId, schoolYearId, term1Id)).isEmpty();
        assertThat(service.assembleSingle(ds, districtAdminId, studentSchoolBId, schoolYearId, term1Id)).isPresent();

        // Actor with NONE reach sees nothing.
        assertThat(service.assembleBulk(ds, noScopeUserId, null)).isEmpty();
        assertThat(service.assembleSingle(ds, noScopeUserId, studentZoeId, schoolYearId, term1Id)).isEmpty();
        PrintCenterSnapshot emptySnapshot = service.loadCenter(ds, noScopeUserId, null);
        assertThat(emptySnapshot.totalMatched()).isZero();
        assertThat(emptySnapshot.students()).isEmpty();
        assertThat(emptySnapshot.schools()).isEmpty();
    }

    @Test
    void explicitStudentIdsHomeroomSearchAndAssembleSingleWorkCleanly() {
        List<PrintableStudentPacket> selectedTwo = service.assembleBulk(
                ds,
                schoolARegistrarId,
                new PrintFilter(
                        null,
                        schoolYearId,
                        term1Id,
                        null,
                        null,
                        List.of(studentNoahId, studentZoeId, studentNoahId),
                        SortOrder.LAST_NAME,
                        null));
        assertThat(selectedTwo)
                .extracting(PrintableStudentPacket::studentId)
                .containsExactly(studentZoeId, studentNoahId);

        List<PrintableStudentPacket> homeroomFiltered = service.assembleBulk(
                ds,
                schoolARegistrarId,
                new PrintFilter(
                        schoolAId,
                        schoolYearId,
                        term1Id,
                        null,
                        homeroom204SectionId,
                        List.of(),
                        SortOrder.LAST_NAME,
                        null));
        assertThat(homeroomFiltered)
                .extracting(PrintableStudentPacket::studentId)
                .containsExactly(studentZoeId);

        List<PrintableStudentPacket> searchFiltered = service.assembleBulk(
                ds,
                schoolARegistrarId,
                new PrintFilter(
                        schoolAId, schoolYearId, term1Id, null, null, List.of(), SortOrder.LAST_NAME, "S-1003"));
        assertThat(searchFiltered)
                .extracting(PrintableStudentPacket::studentId)
                .containsExactly(studentNoahId);

        // assembleSingle without termId includes both Term 1 and Term 2 courses for the year.
        Optional<PrintableStudentPacket> singleAllTerms =
                service.assembleSingle(ds, schoolARegistrarId, studentZoeId, schoolYearId, null);
        assertThat(singleAllTerms).isPresent();
        assertThat(singleAllTerms.get().schedule())
                .extracting(ScheduleEntry::courseCode)
                .containsExactly("HR100", "MATH101", "ART200");

        // Unknown student ID returns Optional.empty().
        assertThat(service.assembleSingle(ds, districtAdminId, 999_999_999L, schoolYearId, term1Id)).isEmpty();
    }

    // ---- Test Fixtures ----------------------------------------------------------------------------------

    private static long createUser(JdbcClient jdbc, String email, String displayName) {
        return insert(
                jdbc,
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                        + email + "', N'" + displayName + "', N'active')");
    }

    private static long createUserWithRole(
            JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long userId = createUser(jdbc, email, displayName);
        long roleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = ?")
                .param(roleKey)
                .query(Long.class)
                .single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(userId, roleId, new SqlParameterValue(Types.BIGINT, schoolId))
                .update();
        return userId;
    }

    private static long createStudentWithEnrollment(
            JdbcClient jdbc, long schoolId, String sisId, String firstName, String lastName, String gradeLevel) {
        long studentId = insert(
                jdbc,
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'" + sisId + "', N'" + firstName + "', N'" + lastName
                        + "', N'" + gradeLevel + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, is_primary, status)
                VALUES (?, ?, ?, ?, '2026-08-24', 1, N'active')
                """).params(studentId, schoolId, schoolYearId, gradeLevel).update();
        return studentId;
    }

    private static void enrollSchedule(JdbcClient jdbc, long studentId, long sectionId) {
        jdbc.sql("""
                INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status)
                VALUES (?, ?, '2026-08-24', N'active')
                """).params(studentId, sectionId).update();
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")
                .query(Long.class)
                .single();
    }
}
