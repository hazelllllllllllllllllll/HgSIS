package org.hydrogen.domain.scheduling;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * End-to-end domain tests for {@link BellScheduleService}, {@link CourseSectionService},
 * {@link ScheduleConflictChecker}, and {@link StudentScheduleService} against SQL Server 2022.
 */
class SchedulingDomainTest {

    private static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest").withReuse(true);

    static {
        SQL_SERVER.start();
    }

    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static BellScheduleService bellSchedules;
    private static CourseSectionService courseSections;
    private static ScheduleConflictChecker conflictChecker;
    private static StudentScheduleService studentSchedules;
    private static SchedulingScopeService schedulingScope;

    private static long districtId;
    private static long homeSchoolId;
    private static long careerCenterId;
    private static long annexSchoolId;
    private static long schoolYearId;
    private static long sem1TermId;
    private static long sem2TermId;
    private static long registrarId;
    private static long counselorId;
    private static long teacherId;

    @BeforeAll
    static void setUpDatabase() throws SQLException {
        String dbName = "sched_dom_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        try (Connection c = DriverManager.getConnection(
                        SQL_SERVER.getJdbcUrl(), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE " + dbName);
        }
        String url = "jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + dbName + ";encrypt=true;trustServerCertificate=true";
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(url);
        cfg.setUsername(SQL_SERVER.getUsername());
        cfg.setPassword(SQL_SERVER.getPassword());
        cfg.setMaximumPoolSize(8);
        ds = new HikariDataSource(cfg);

        new HydrogenMigrator().migrateDistrict(new TenantDescriptor(
                "sched", "Scheduling District", Set.of("sched.test"), url, null, null, null, null, null,
                TenantDescriptor.STATUS_ACTIVE), ds);

        jdbc = JdbcClient.create(ds);
        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'sched', N'Scheduling District')");
        homeSchoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Canton High')");
        careerCenterId = insert("INSERT INTO dbo.schools (district_id, name, entity_type) VALUES ("
                + districtId + ", N'Tech Career Center', N'unique_education_provider')");
        annexSchoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'West Annex')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        sem1TermId = insert("INSERT INTO dbo.terms (school_year_id, school_id, code, name, term_kind, starts_on, ends_on, is_current) "
                + "VALUES (" + schoolYearId + ", " + homeSchoolId + ", N'S1', N'Semester 1', N'semester', '2026-08-25', '2027-01-15', 1)");
        sem2TermId = insert("INSERT INTO dbo.terms (school_year_id, school_id, code, name, term_kind, starts_on, ends_on, is_current) "
                + "VALUES (" + schoolYearId + ", " + homeSchoolId + ", N'S2', N'Semester 2', N'semester', '2027-01-19', '2027-06-12', 0)");

        registrarId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'registrar@sched.test', N'Riley Registrar')");
        counselorId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'counselor@sched.test', N'Casey Counselor')");
        teacherId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@sched.test', N'Taylor Teacher')");
        // Hosted sections need an active program link from the offering school to the host building
        insert("INSERT INTO dbo.school_program_links (sending_school_id, host_school_id, program_name) VALUES ("
                + homeSchoolId + ", " + careerCenterId + ", N'Career Center CTE')");

        AppLockService locks = new AppLockService();
        bellSchedules = new BellScheduleService();
        courseSections = new CourseSectionService();
        conflictChecker = new ScheduleConflictChecker();
        studentSchedules = new StudentScheduleService(locks, conflictChecker);
        schedulingScope = new SchedulingScopeService(new StudentScopeService());
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
    }

    @Test
    void bellSchedulesPeriodsAndRotationDayResolutionWorkAcrossRegularOverrideAndClosedDays() {
        long regularId = bellSchedules.createSchedule(ds, new BellScheduleInput(
                homeSchoolId, schoolYearId, "Regular Day", "regular", true)).value();
        long halfDayId = bellSchedules.createSchedule(ds, new BellScheduleInput(
                homeSchoolId, schoolYearId, "Half Day", "half_day", false)).value();

        long p1 = bellSchedules.createPeriod(ds, new BellPeriodInput(
                regularId, 1, "P1", "Period 1", LocalTime.of(8, 0), LocalTime.of(8, 55), 55, false, true, 1)).value();
        long p2 = bellSchedules.createPeriod(ds, new BellPeriodInput(
                regularId, 2, "P2", "Period 2", LocalTime.of(9, 0), LocalTime.of(9, 55), 55, false, true, 2)).value();
        long hp1 = bellSchedules.createPeriod(ds, new BellPeriodInput(
                halfDayId, 1, "P1", "Half Period 1", LocalTime.of(8, 0), LocalTime.of(8, 35), 35, false, true, 1)).value();

        assertThat(p1).isPositive();
        assertThat(p2).isPositive();
        assertThat(hp1).isPositive();

        // Day A using the default schedule (bell_schedule_id null -> resolves default)
        LocalDate dayA = LocalDate.of(2026, 9, 14);
        bellSchedules.upsertRotationDay(ds, new RotationDayInput(
                homeSchoolId, schoolYearId, dayA, true, "A", null, "First Monday"));

        ResolvedSchoolDay resolvedA = bellSchedules.resolveDay(ds, homeSchoolId, dayA);
        assertThat(resolvedA.inSession()).isTrue();
        assertThat(resolvedA.dayCode()).isEqualTo("A");
        assertThat(resolvedA.bellScheduleId()).isEqualTo(regularId);
        assertThat(resolvedA.periods()).extracting(BellPeriod::code).containsExactly("P1", "P2");

        // Day B using explicit half-day schedule override
        LocalDate dayB = LocalDate.of(2026, 9, 15);
        bellSchedules.upsertRotationDay(ds, new RotationDayInput(
                homeSchoolId, schoolYearId, dayB, true, "B", halfDayId, "Early release"));

        ResolvedSchoolDay resolvedB = bellSchedules.resolveDay(ds, homeSchoolId, dayB);
        assertThat(resolvedB.inSession()).isTrue();
        assertThat(resolvedB.dayCode()).isEqualTo("B");
        assertThat(resolvedB.bellScheduleId()).isEqualTo(halfDayId);
        assertThat(resolvedB.periods()).extracting(BellPeriod::name).containsExactly("Half Period 1");

        // Holiday (in_session = false)
        LocalDate holiday = LocalDate.of(2026, 9, 16);
        bellSchedules.upsertRotationDay(ds, new RotationDayInput(
                homeSchoolId, schoolYearId, holiday, false, null, null, "District break"));
        ResolvedSchoolDay resolvedHoliday = bellSchedules.resolveDay(ds, homeSchoolId, holiday);
        assertThat(resolvedHoliday.inSession()).isFalse();
        assertThat(resolvedHoliday.periods()).isEmpty();

        // Unscheduled date (no row in rotation_days)
        ResolvedSchoolDay unscheduled = bellSchedules.resolveDay(ds, homeSchoolId, LocalDate.of(2026, 9, 20));
        assertThat(unscheduled.inSession()).isFalse();
        assertThat(unscheduled.periods()).isEmpty();
    }

    @Test
    void coursesSectionsAndTeacherAssignmentsSupportCrossCampusHostSchoolsAndHistory() {
        long courseId = courseSections.createCourse(ds, new CourseInput(
                districtId, null, "WELD-101", "Welding Technology I", "CTE", "13207",
                new BigDecimal("1.00"), "standard", "elective", true)).value();

        long centerBell = bellSchedules.createSchedule(ds, new BellScheduleInput(
                careerCenterId, schoolYearId, "Center Regular", "regular", true)).value();
        long centerBlock = bellSchedules.createPeriod(ds, new BellPeriodInput(
                centerBell, 1, "BLK1", "Morning Block", LocalTime.of(8, 0), LocalTime.of(10, 0), 120, false, true, 1)).value();

        long sectionId = courseSections.createSection(ds, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, careerCenterId, courseId, "01",
                centerBlock, null, "Shop B", 20, true)).value();

        Section created = courseSections.findSection(ds, sectionId).orElseThrow();
        assertThat(created.schoolId()).isEqualTo(homeSchoolId);
        assertThat(created.hostSchoolId()).isEqualTo(careerCenterId);
        assertThat(created.effectiveSchoolId()).isEqualTo(careerCenterId);
        assertThat(created.maxEnrollment()).isEqualTo(20);

        long assignmentId = courseSections.assignTeacher(ds, sectionId, teacherId, "primary",
                LocalDate.of(2026, 8, 25), null).value();
        assertThat(courseSections.listTeachers(ds, sectionId, true))
                .extracting(SectionTeacher::userId)
                .containsExactly(teacherId);

        // Ending assignment sets active = 0 and ends_on without deleting the row.
        assertThat(courseSections.endTeacherAssignment(ds, assignmentId, LocalDate.of(2026, 11, 1)).ok()).isTrue();
        assertThat(courseSections.listTeachers(ds, sectionId, true)).isEmpty();
        assertThat(courseSections.listTeachers(ds, sectionId, false))
                .singleElement()
                .satisfies(st -> {
                    assertThat(st.active()).isFalse();
                    assertThat(st.endsOn()).isEqualTo(LocalDate.of(2026, 11, 1));
                });
    }

    @Test
    void abRotationAllowsDifferentRotationDaysInSamePeriodAndRefusesDailyOrSameDayOverlap() {
        long schedId = bellSchedules.createSchedule(ds, new BellScheduleInput(
                homeSchoolId, schoolYearId, "Rotation Bell", "regular", false)).value();
        long p3 = bellSchedules.createPeriod(ds, new BellPeriodInput(
                schedId, 3, "P3", "Period 3", LocalTime.of(10, 0), LocalTime.of(10, 55), 55, false, true, 3)).value();
        long overlapP3 = bellSchedules.createPeriod(ds, new BellPeriodInput(
                schedId, 30, "P3X", "Overlap Block", LocalTime.of(10, 30), LocalTime.of(11, 25), 55, false, true, 4)).value();

        long artId = courseSections.createCourse(ds, new CourseInput(
                districtId, null, "ART-1", "Studio Art", "Arts", "05154",
                new BigDecimal("0.50"), "standard", "vp_arts", true)).value();
        long musId = courseSections.createCourse(ds, new CourseInput(
                districtId, null, "MUS-1", "Concert Band", "Arts", "05102",
                new BigDecimal("0.50"), "standard", "vp_arts", true)).value();
        long engId = courseSections.createCourse(ds, new CourseInput(
                districtId, null, "ENG-10", "English 10", "ELA", "01002",
                new BigDecimal("1.00"), "standard", "ela", true)).value();

        long secDayA = courseSections.createSection(ds, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, null, artId, "A1", p3, "A", "101", 25, true)).value();
        long secDayB = courseSections.createSection(ds, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, null, musId, "B1", p3, "B", "102", 25, true)).value();
        long secDaily = courseSections.createSection(ds, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, null, engId, "D1", p3, null, "103", 25, true)).value();
        long secPartialOverlapA = courseSections.createSection(ds, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, null, engId, "A2", overlapP3, "A", "104", 25, true)).value();
        long secSem2Daily = courseSections.createSection(ds, new SectionInput(
                schoolYearId, sem2TermId, homeSchoolId, null, engId, "S2", p3, null, "103", 25, true)).value();

        long student = createEnrolledStudent("ROT-1", "Maya", "Lin", homeSchoolId);
        LocalDate start = LocalDate.of(2026, 9, 1);

        // Day A + Day B in the exact same period: NO conflict!
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, secDayA, start, null, "01")).ok()).isTrue();
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, secDayB, start, null, "02")).ok()).isTrue();

        // Daily (NULL rotation_day_code) in P3 conflicts with both Day A and Day B!
        ServiceResult<Long> dailyConflict = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, secDaily, start, null, null));
        assertThat(dailyConflict.ok()).isFalse();
        assertThat(dailyConflict.problems()).anyMatch(p -> p.message().contains("ART-1") || p.message().contains("conflict"));

        // Partial clock-time overlap (10:30-11:25 vs 10:00-10:55) on Day A: refused!
        ServiceResult<Long> partialConflict = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, secPartialOverlapA, start, null, null));
        assertThat(partialConflict.ok()).isFalse();
        assertThat(partialConflict.problems()).anyMatch(p -> p.message().contains("ART-1"));

        // Non-overlapping term (Semester 2) in the same period P3: ALLOWED!
        ServiceResult<Long> sem2Ok = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, secSem2Daily, LocalDate.of(2027, 1, 19), null, null));
        assertThat(sem2Ok.ok()).isTrue();
    }

    @Test
    void crossCampusTravelBufferRefusesInsufficientGapSymmetricallyAndAllowsAdequateGapOrProgramLinkFallback() {
        // Configure 15-minute travel buffer between homeSchoolId -> careerCenterId (one direction row only,
        // proving symmetric lookup works in both directions).
        courseSections.setTravelBuffer(ds, homeSchoolId, careerCenterId, 15);

        // Also configure school_program_links fallback (20 minutes) between homeSchoolId and annexSchoolId
        // with NO row in campus_travel_buffers.
        jdbc.sql("""
                INSERT INTO dbo.school_program_links (sending_school_id, host_school_id, program_name, travel_buffer_minutes)
                VALUES (?, ?, N'Annex Shared STEM', 20)
                """).params(homeSchoolId, annexSchoolId).update();

        long homeBell = bellSchedules.createSchedule(ds, new BellScheduleInput(
                homeSchoolId, schoolYearId, "Travel Home Bell", "regular", false)).value();
        long centerBell = bellSchedules.createSchedule(ds, new BellScheduleInput(
                careerCenterId, schoolYearId, "Travel Center Bell", "regular", false)).value();
        long annexBell = bellSchedules.createSchedule(ds, new BellScheduleInput(
                annexSchoolId, schoolYearId, "Travel Annex Bell", "regular", false)).value();

        // Home P1: 08:00 - 08:50
        long homeP1 = bellSchedules.createPeriod(ds, new BellPeriodInput(
                homeBell, 1, "TP1", "Period 1", LocalTime.of(8, 0), LocalTime.of(8, 50), 50, false, true, 1)).value();
        // Center tight P2: 09:00 - 09:55 (10 min gap after 08:50 -> must be REJECTED against 15 min buffer)
        long centerTightP2 = bellSchedules.createPeriod(ds, new BellPeriodInput(
                centerBell, 2, "CTP2", "Center Period 2 Tight", LocalTime.of(9, 0), LocalTime.of(9, 55), 55, false, true, 2)).value();
        // Center ok P2: 09:10 - 10:05 (20 min gap after 08:50 -> must be ALLOWED against 15 min buffer)
        long centerOkP2 = bellSchedules.createPeriod(ds, new BellPeriodInput(
                centerBell, 3, "COP2", "Center Period 2 OK", LocalTime.of(9, 10), LocalTime.of(10, 5), 55, false, true, 3)).value();
        // Home tight P3 after Center ok P2 (10:05 -> 10:15 = 10 min gap in reverse direction Center -> Home -> REJECTED!)
        long homeTightP3 = bellSchedules.createPeriod(ds, new BellPeriodInput(
                homeBell, 3, "TP3", "Period 3 Tight Return", LocalTime.of(10, 15), LocalTime.of(11, 5), 50, false, true, 3)).value();
        // Annex 15-min gap (08:50 -> 09:05 = 15 min gap < 20 min program-link buffer -> REJECTED!)
        long annexTight = bellSchedules.createPeriod(ds, new BellPeriodInput(
                annexBell, 2, "ATP2", "Annex Tight", LocalTime.of(9, 5), LocalTime.of(10, 0), 55, false, true, 2)).value();

        long mathCourse = courseSections.createCourse(ds, new CourseInput(
                districtId, null, "ALG-2", "Algebra 2", "Math", "02056",
                new BigDecimal("1.00"), "standard", "math", true)).value();
        long autoCourse = courseSections.createCourse(ds, new CourseInput(
                districtId, null, "AUTO-1", "Automotive Service", "CTE", "20104",
                new BigDecimal("1.00"), "standard", "elective", true)).value();

        long secHomeP1A = courseSections.createSection(ds, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, null, mathCourse, "H1", homeP1, "A", "201", 30, true)).value();
        long secCenterTightA = courseSections.createSection(ds, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, careerCenterId, autoCourse, "CT-A", centerTightP2, "A", "Bay 1", 20, true)).value();
        long secCenterTightB = courseSections.createSection(ds, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, careerCenterId, autoCourse, "CT-B", centerTightP2, "B", "Bay 1", 20, true)).value();
        long secCenterOkA = courseSections.createSection(ds, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, careerCenterId, autoCourse, "CO-A", centerOkP2, "A", "Bay 2", 20, true)).value();
        long secHomeReturnTightA = courseSections.createSection(ds, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, null, mathCourse, "H3", homeTightP3, "A", "202", 30, true)).value();
        long secAnnexTightA = courseSections.createSection(ds, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, annexSchoolId, autoCourse, "AN-A", annexTight, "A", "Lab 1", 20, true)).value();

        // Each building keeps its own rotation calendar; Day A and Day B fall on the same dates at both, so
        // the Day B center section never meets on a home Day A. The annex has no calendar yet, so its
        // Day A section is assumed to meet every weekday.
        for (long school : List.of(homeSchoolId, careerCenterId)) {
            bellSchedules.upsertRotationDay(ds, new RotationDayInput(
                    school, schoolYearId, LocalDate.of(2026, 9, 1), true, "A", null, null));
            bellSchedules.upsertRotationDay(ds, new RotationDayInput(
                    school, schoolYearId, LocalDate.of(2026, 9, 2), true, "B", null, null));
        }

        long student = createEnrolledStudent("TRV-1", "Jordan", "Miles", homeSchoolId);
        LocalDate start = LocalDate.of(2026, 9, 1);
        // Seats cover only the dates both calendars list; other weekdays would count as unknown school days
        LocalDate travelEnd = LocalDate.of(2026, 9, 2);

        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, secHomeP1A, start, travelEnd, null)).ok()).isTrue();

        // 10 min gap < 15 min buffer on same Day A -> REFUSED
        ServiceResult<Long> tightRefused = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, secCenterTightA, start, travelEnd, null));
        assertThat(tightRefused.ok()).isFalse();
        assertThat(tightRefused.problems()).anyMatch(p -> p.message().contains("15") && p.message().contains("10"));

        // 15 min gap < 20 min school_program_links fallback buffer -> REFUSED
        ServiceResult<Long> annexRefused = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, secAnnexTightA, start, travelEnd, null));
        assertThat(annexRefused.ok()).isFalse();
        assertThat(annexRefused.problems()).anyMatch(p -> p.message().contains("20"));

        // 10 min gap on Day B (different day from Day A) -> ALLOWED
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, secCenterTightB, start, travelEnd, null)).ok()).isTrue();

        // 20 min gap >= 15 min buffer on Day A -> ALLOWED
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, secCenterOkA, start, travelEnd, null)).ok()).isTrue();

        // Symmetric reverse check (Career Center -> Home High, 10:05 to 10:15 = 10 min gap < 15 min buffer) -> REFUSED
        ServiceResult<Long> returnRefused = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(student, secHomeReturnTightA, start, travelEnd, null));
        assertThat(returnRefused.ok()).isFalse();
        assertThat(returnRefused.problems()).anyMatch(p -> p.message().contains("15"));
    }

    @Test
    void sectionCapacityDropNeverDeletesAndWritesRecordChangesWithActorUserId() {
        long bellId = bellSchedules.createSchedule(ds, new BellScheduleInput(
                homeSchoolId, schoolYearId, "Cap Bell", "regular", false)).value();
        long p4 = bellSchedules.createPeriod(ds, new BellPeriodInput(
                bellId, 4, "P4", "Period 4", LocalTime.of(11, 15), LocalTime.of(12, 10), 55, false, true, 4)).value();
        long chemId = courseSections.createCourse(ds, new CourseInput(
                districtId, null, "CHEM-1", "Chemistry", "Science", "03101",
                new BigDecimal("1.00"), "standard", "science", true)).value();

        // Max enrollment = 1
        long capSection = courseSections.createSection(ds, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, null, chemId, "C1", p4, null, "Lab 4", 1, true)).value();

        long s1 = createEnrolledStudent("CAP-1", "Elena", "Vance", homeSchoolId);
        long s2 = createEnrolledStudent("CAP-2", "Marcus", "Cole", homeSchoolId);
        LocalDate start = LocalDate.of(2026, 9, 1);

        ServiceResult<Long> firstEnroll = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(s1, capSection, start, null, "Lab-A"));
        assertThat(firstEnroll.ok()).isTrue();
        long scheduleId = firstEnroll.value();

        // Second student refused due to max_enrollment = 1
        ServiceResult<Long> fullRefused = studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(s2, capSection, start, null, "Lab-B"));
        assertThat(fullRefused.ok()).isFalse();
        assertThat(fullRefused.problems()).anyMatch(p -> p.message().toLowerCase().contains("full") || p.message().contains("1"));

        // Drop first student as counselorId: sets status = 'dropped' and end_date, NEVER deletes row!
        LocalDate dropDate = LocalDate.of(2026, 9, 25);
        ServiceResult<Void> dropped = studentSchedules.dropFromSection(ds, counselorId, scheduleId, dropDate);
        assertThat(dropped.ok()).isTrue();

        // Row still exists in dbo.student_schedules with status = 'dropped' and end_date = 2026-09-25
        String statusAndEnd = jdbc.sql("SELECT CONCAT(status, '|', CAST(end_date AS NVARCHAR(10))) FROM dbo.student_schedules WHERE id = ?")
                .param(scheduleId)
                .query(String.class)
                .single();
        assertThat(statusAndEnd).isEqualTo("dropped|2026-09-25");

        // Active roster and student schedule exclude dropped row
        assertThat(studentSchedules.sectionRoster(ds, capSection, dropDate)).isEmpty();
        assertThat(studentSchedules.studentSchedule(ds, s1, dropDate)).isEmpty();

        // Audit trail in dbo.record_changes recorded registrarId on INSERT and counselorId on UPDATE!
        Long insertActor = jdbc.sql("""
                SELECT TOP (1) actor_user_id FROM dbo.record_changes
                WHERE table_name = N'student_schedules' AND record_id = ? AND operation = 'INSERT'
                """).param(scheduleId).query(Long.class).single();
        assertThat(insertActor).isEqualTo(registrarId);

        String updateRecord = jdbc.sql("""
                SELECT CONCAT(old_value, '->', new_value, '@', CAST(actor_user_id AS NVARCHAR(20)))
                FROM dbo.record_changes
                WHERE table_name = N'student_schedules' AND record_id = ? AND operation = 'UPDATE' AND column_name = N'status'
                """).param(scheduleId).query(String.class).single();
        assertThat(updateRecord).isEqualTo("active->dropped@" + counselorId);

        // Seat is now free for s2!
        assertThat(studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(s2, capSection, dropDate, null, "Lab-B")).ok()).isTrue();
    }

    @Test
    void rosterCsvAndTsvNeutralizeSpreadsheetFormulasAndFollowRfc4180() {
        long bellId = bellSchedules.createSchedule(ds, new BellScheduleInput(
                homeSchoolId, schoolYearId, "Export Bell", "regular", false)).value();
        long p5 = bellSchedules.createPeriod(ds, new BellPeriodInput(
                bellId, 5, "P5", "Period 5", LocalTime.of(13, 0), LocalTime.of(13, 55), 55, false, true, 5)).value();
        long histId = courseSections.createCourse(ds, new CourseInput(
                districtId, null, "HIST-9", "World History", "Social Studies", "04051",
                new BigDecimal("1.00"), "standard", "social_studies", true)).value();
        long secId = courseSections.createSection(ds, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, null, histId, "01", p5, null, "305", 30, true)).value();

        long eqStudent = createEnrolledStudent("+1001", "Alice", "=CMD|' /C calc'!A0", homeSchoolId);
        long atStudent = createEnrolledStudent("-1002", "Bob", "@SUM(1,2)", homeSchoolId);

        studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(eqStudent, secId, LocalDate.of(2026, 9, 1), null, "=A1"));
        studentSchedules.enrollInSection(ds, registrarId,
                new EnrollStudentRequest(atStudent, secId, LocalDate.of(2026, 9, 1), null, "-Seat2"));

        List<RosterEntry> roster = studentSchedules.sectionRoster(ds, secId, LocalDate.of(2026, 9, 15));
        assertThat(roster).hasSize(2);

        String csv = studentSchedules.exportRosterCsv(roster);
        assertThat(csv).contains("\r\n");
        // Every formula starter (=, +, -, @) is prefixed with a single quote ' and commas/quotes are RFC-4180 escaped
        assertThat(csv).contains("'+1001");
        assertThat(csv).contains("\"'=CMD|' /C calc'!A0, Alice\"");
        assertThat(csv).contains("'=A1");
        assertThat(csv).contains("'-1002");
        assertThat(csv).contains("\"'@SUM(1,2), Bob\"");
        assertThat(csv).contains("'-Seat2");

        String tsv = studentSchedules.exportRosterTsv(roster);
        assertThat(tsv).contains("'+1001\t'=CMD|' /C calc'!A0, Alice");
        assertThat(tsv).contains("'-1002\t'@SUM(1,2), Bob");
        assertThat(tsv).contains("'=A1");
        assertThat(tsv).contains("'-Seat2");
    }

    @Test
    void crossCampusSchedulingScopeAllowsHostRosterAndBlocksVisitingStudentFullHomeSchedule() {
        long hostRegistrar = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'host.reg@sched.test', N'Host Registrar')");
        long hostTeacher = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'host.tch@sched.test', N'Host Teacher')");
        long annexRegistrar = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'annex.reg@sched.test', N'Annex Registrar')");
        long homeRegistrar = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'home.reg@sched.test', N'Home Registrar')");

        assignRole(homeRegistrar, "registrar", homeSchoolId);
        assignRole(hostRegistrar, "registrar", careerCenterId);
        assignRole(hostTeacher, "teacher", careerCenterId);
        assignRole(annexRegistrar, "registrar", annexSchoolId);

        long courseId = courseSections.createCourse(ds, new CourseInput(
                districtId, null, "CYBER-1", "Cybersecurity", "CTE", "10101",
                new BigDecimal("1.00"), "standard", "elective", true)).value();
        long hostedSecId = courseSections.createSection(ds, new SectionInput(
                schoolYearId, sem1TermId, homeSchoolId, careerCenterId, courseId, "CC1",
                null, null, "Lab C", 24, true)).value();
        courseSections.assignTeacher(ds, hostedSecId, hostTeacher, "primary", LocalDate.of(2026, 8, 25), null);
        Section hostedSec = courseSections.findSection(ds, hostedSecId).orElseThrow();

        // Visiting student has primary enrollment at homeSchoolId AND a non-primary center_program enrollment at careerCenterId.
        long visitor = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) VALUES ("
                + homeSchoolId + ", N'VIS-1', N'Nadia', N'Visitor', N'11', N'active')");
        insert("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte) VALUES ("
                + visitor + ", " + homeSchoolId + ", " + schoolYearId + ", N'11', '2026-08-25', N'active', 1, N'home', 0.50)");
        insert("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte) VALUES ("
                + visitor + ", " + careerCenterId + ", " + schoolYearId + ", N'11', '2026-08-25', N'active', 0, N'center_program', 0.50)");

        // Both home registrar, host registrar, and assigned host teacher can view the hosted section roster; unrelated annex registrar cannot.
        assertThat(schedulingScope.canViewSectionRoster(ds, homeRegistrar, hostedSec)).isTrue();
        assertThat(schedulingScope.canViewSectionRoster(ds, hostRegistrar, hostedSec)).isTrue();
        assertThat(schedulingScope.canViewSectionRoster(ds, hostTeacher, hostedSec)).isTrue();
        assertThat(schedulingScope.canViewSectionRoster(ds, annexRegistrar, hostedSec)).isFalse();

        // Only home registrar can view/edit the visiting student's full schedule; host registrar & host teacher are blocked!
        assertThat(schedulingScope.canViewStudentSchedule(ds, homeRegistrar, visitor)).isTrue();
        assertThat(schedulingScope.canEditStudentSchedule(ds, homeRegistrar, visitor)).isTrue();
        assertThat(schedulingScope.canViewStudentSchedule(ds, hostRegistrar, visitor)).isFalse();
        assertThat(schedulingScope.canEditStudentSchedule(ds, hostRegistrar, visitor)).isFalse();
        assertThat(schedulingScope.canViewStudentSchedule(ds, hostTeacher, visitor)).isFalse();
        assertThat(schedulingScope.canViewStudentSchedule(ds, annexRegistrar, visitor)).isFalse();
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) {
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?
                """).params(userId, SchedulingDb.bigint(schoolId), roleKey).update();
    }

    private static long createEnrolledStudent(String sisId, String first, String last, long schoolId) {
        long studentId = SchedulingDb.insertId(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                VALUES (?, ?, ?, ?, N'10', N'active')
                """, schoolId, sisId, first, last);
        SchedulingDb.insertId(jdbc, """
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte)
                VALUES (?, ?, ?, N'10', '2026-08-25', N'active', 1, N'home', 1.00)
                """, studentId, schoolId, schoolYearId);
        return studentId;
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }
}
