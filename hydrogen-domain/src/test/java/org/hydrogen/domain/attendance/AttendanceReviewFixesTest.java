package org.hydrogen.domain.attendance;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Review findings on the attendance services: I3 (barcode name leak), I6 (resubmit keeps desk codes), I7 (excuse
 * approval converts only absences, never future days, and a morning step applies those), the accepted-mark count, a
 * teacher needing a teaching role, schedule date bounds on the attendance tab, and barcode check-out.
 */
class AttendanceReviewFixesTest {

    /** "Today" for this class: Wednesday 2026-11-18, 08:30 in Detroit. */
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 18);

    private static AttendanceTestDb db;
    private static AttendanceSettings settings;
    private static DailyAttendanceRollupService rollup;
    private static AttendanceAccessService access;
    private static TakeClassAttendanceService takeClass;
    private static RecordClerkMarkService clerkMark;
    private static ReviewAbsenceExcuseService excuses;

    @BeforeAll
    static void startDb() throws SQLException {
        db = AttendanceTestDb.create();
        settings = AttendanceTestDb.settingsAt(TODAY, LocalTime.of(8, 30));
        rollup = new DailyAttendanceRollupService(settings);
        access = new AttendanceAccessService(new StudentScopeService(), settings);
        AttendanceCodeRepository codes = new AttendanceCodeRepository();
        takeClass = new TakeClassAttendanceService(codes, rollup);
        clerkMark = new RecordClerkMarkService(access, codes, rollup);
        excuses = new ReviewAbsenceExcuseService(access, codes, clerkMark, rollup);
    }

    @AfterAll
    static void stopDb() {
        if (db != null) {
            db.close();
        }
    }

    private static TakeClassAttendanceService.MarkInput mark(String code) {
        return TakeClassAttendanceService.MarkInput.ofCode(code);
    }

    // ---- I3 ---------------------------------------------------------------------------------------------------

    @Test
    void aClerkScanningAnotherSchoolsStudentLearnsNeitherTheNameNorThatTheStudentExists() {
        long course = db.createCourse(db.otherSchoolId, "I3-1", "Salem Class");
        long salemSection = db.createSection(db.otherSchoolId, null, course, "01", null, null);
        long salemStudent = db.createStudentWithEnrollment(db.otherSchoolId, "I3-SALEM", "Secret", "Salemite", "10");
        db.enrollInSection(salemStudent, salemSection, LocalDate.of(2026, 8, 25));

        var foreign = clerkMark.recordBarcodeCheckIn(
                db.ds, db.homeClerkUser, null, "I3-SALEM", TODAY, LocalTime.of(8, 10), null, null);
        var unknown = clerkMark.recordBarcodeCheckIn(
                db.ds, db.homeClerkUser, null, "NO-SUCH-ID", TODAY, LocalTime.of(8, 10), null, null);
        var foreignOut = clerkMark.recordBarcodeCheckOut(
                db.ds, db.homeClerkUser, null, "I3-SALEM", TODAY, LocalTime.of(8, 10), null, null);

        assertThat(foreign.ok()).isFalse();
        assertThat(foreign.error()).isEqualTo(RecordClerkMarkService.NO_MATCH_AT_YOUR_SCHOOLS)
                .isEqualTo(unknown.error())
                .isEqualTo(foreignOut.error())
                .doesNotContain("Secret").doesNotContain("Salemite").doesNotContain("I3-SALEM");
        assertThat(foreign.studentName()).isNull();
        assertThat(db.markOf(salemStudent, salemSection, TODAY)).isNull();

        // A home-school student with no class at the clerk's schools today gets the same answer, not their name.
        long idle = db.createStudentWithEnrollment(db.homeSchoolId, "I3-IDLE", "Ida", "Idle", "10");
        var noClass = clerkMark.recordBarcodeCheckIn(
                db.ds, db.homeClerkUser, null, "I3-IDLE", TODAY, LocalTime.of(8, 10), null, null);
        assertThat(noClass.error()).isEqualTo(RecordClerkMarkService.NO_MATCH_AT_YOUR_SCHOOLS);
        assertThat(idle).isPositive();
    }

    // ---- I6 ---------------------------------------------------------------------------------------------------

    @Test
    void aResubmitKeepsADeskCodeTheTeacherDidNotChangeAndDefaultsOnlyUnmarkedStudents() {
        long course = db.createCourse(db.homeSchoolId, "I6-1", "Keep");
        long section = db.createSection(db.homeSchoolId, null, course, "01", db.period1Home, null);
        long deskStudent = db.createStudentWithEnrollment(db.homeSchoolId, "I6-001", "Desi", "Desk", "10");
        long absentStudent = db.createStudentWithEnrollment(db.homeSchoolId, "I6-002", "Abe", "Absent", "10");
        long newStudent = db.createStudentWithEnrollment(db.homeSchoolId, "I6-003", "Nia", "New", "10");
        for (long s : List.of(deskStudent, absentStudent, newStudent)) {
            db.enrollInSection(s, section, LocalDate.of(2026, 8, 25));
        }
        LocalDate day = TODAY.minusDays(1);

        // The teacher marks one student absent; the desk sets SR (school related) on another WITHOUT locking it.
        takeClass.submitSectionAttendance(db.ds, db.teacherUser, section, day, Map.of(absentStudent, mark("A")));
        assertThat(clerkMark.recordMark(db.ds, db.homeClerkUser, RecordClerkMarkService.ClerkMarkRequest
                .forSection(deskStudent, section, day, "SR", false, null)).ok()).isTrue();
        db.jdbc().sql("DELETE FROM dbo.attendance_records WHERE student_id = ? AND attendance_date = ?")
                .params(newStudent, AttendanceDb.date(day)).update();

        // The teacher resubmits without touching either row (their radios unchecked): both stand.
        var resubmit = takeClass.submitSectionAttendance(db.ds, db.teacherUser, section, day, Map.of());
        assertThat(resubmit.ok()).isTrue();
        assertThat(db.markOf(deskStudent, section, day)).isEqualTo("SR|clerk|0");
        assertThat(db.markOf(absentStudent, section, day)).isEqualTo("A|teacher|0");
        assertThat(db.markOf(newStudent, section, day)).isEqualTo("P|teacher|0");

        // A stale form sending the desk code back unchanged is not a teacher change, and is not refused.
        var stale = takeClass.submitSectionAttendance(db.ds, db.teacherUser, section, day, Map.of(deskStudent, mark("SR")));
        assertThat(stale.ok()).isTrue();
        assertThat(db.markOf(deskStudent, section, day)).isEqualTo("SR|clerk|0");

        // The teacher CAN change it by choosing a mark.
        assertThat(takeClass.submitSectionAttendance(db.ds, db.teacherUser, section, day, Map.of(deskStudent, mark("P")))
                .ok()).isTrue();
        assertThat(db.markOf(deskStudent, section, day)).isEqualTo("P|teacher|0");
    }

    @Test
    void theSavedCountComesFromTheWriteAndCountsUnchangedAcceptedMarks() {
        long course = db.createCourse(db.homeSchoolId, "SV-1", "Saved");
        long section = db.createSection(db.homeSchoolId, null, course, "01", db.period1Home, null);
        long a = db.createStudentWithEnrollment(db.homeSchoolId, "SV-001", "Sal", "One", "10");
        long b = db.createStudentWithEnrollment(db.homeSchoolId, "SV-002", "Sol", "Two", "10");
        db.enrollInSection(a, section, LocalDate.of(2026, 8, 25));
        db.enrollInSection(b, section, LocalDate.of(2026, 8, 25));
        LocalDate day = TODAY.minusDays(2);

        var first = takeClass.submitSectionAttendance(db.ds, db.teacherUser, section, day,
                Map.of(a, mark("P"), b, mark("A")));
        assertThat(first.savedCount()).isEqualTo(2);
        clerkMark.recordMark(db.ds, db.homeClerkUser,
                RecordClerkMarkService.ClerkMarkRequest.forSection(b, section, day, "E", true, null));
        var again = takeClass.submitSectionAttendance(db.ds, db.teacherUser, section, day,
                Map.of(a, mark("P"), b, mark("P")));
        assertThat(again.savedCount()).isEqualTo(1); // a unchanged but accepted; b locked by the desk
        assertThat(again.skippedLockedStudentIds()).containsExactly(b);
    }

    // ---- I7 ---------------------------------------------------------------------------------------------------

    @Test
    void approvingAnExcuseKeepsTheTardyPeriodAndConvertsOnlyAbsentAndUnmarkedPeriods() {
        long c1 = db.createCourse(db.homeSchoolId, "I7T-1", "First");
        long c2 = db.createCourse(db.homeSchoolId, "I7T-2", "Second");
        long s1 = db.createSection(db.homeSchoolId, null, c1, "01", db.period1Home, null);
        long s2 = db.createSection(db.homeSchoolId, null, c2, "01", db.period2Home, null);
        long student = db.createStudentWithEnrollment(db.homeSchoolId, "I7T-001", "Tara", "Tardy", "10");
        db.enrollInSection(student, s1, LocalDate.of(2026, 8, 25));
        db.enrollInSection(student, s2, LocalDate.of(2026, 8, 25));

        // Today: tardy in 1st hour, then left; 2nd hour not taken yet.
        takeClass.submitSectionAttendance(db.ds, db.teacherUser, s1, TODAY, Map.of(student, mark("T")));
        long excuseId = submitExcuse(student, TODAY, TODAY);
        var approved = excuses.approveExcuse(db.ds, db.homeClerkUser, excuseId, "E", null);
        assertThat(approved.ok()).isTrue();

        assertThat(db.markOf(student, s1, TODAY)).isEqualTo("T|teacher|0");
        assertThat(db.markOf(student, s2, TODAY)).isEqualTo("E|excuse|0"); // unmarked: unlocked, teacher may still mark
        assertThat(approved.updatedPeriodRecordsCount()).isEqualTo(1);
    }

    @Test
    void anExcuseConvertsAnAbsenceToALockedExcusedMark() {
        long course = db.createCourse(db.homeSchoolId, "I7A-1", "Absent");
        long section = db.createSection(db.homeSchoolId, null, course, "01", db.period1Home, null);
        long student = db.createStudentWithEnrollment(db.homeSchoolId, "I7A-001", "Ana", "Absent", "10");
        db.enrollInSection(student, section, LocalDate.of(2026, 8, 25));
        LocalDate day = TODAY.minusDays(1);
        takeClass.submitSectionAttendance(db.ds, db.teacherUser, section, day, Map.of(student, mark("A")));

        assertThat(excuses.approveExcuse(db.ds, db.homeClerkUser, submitExcuse(student, day, day), "E", null).ok())
                .isTrue();
        assertThat(db.markOf(student, section, day)).isEqualTo("E|excuse|1");
        assertThat(rollup.findDailyAttendance(db.ds, student, day).orElseThrow().dailyStatus()).isEqualTo("absent_excused");
    }

    @Test
    void futureDaysAreNotWrittenAtApprovalTheMorningStepAppliesThemAndATeacherCanStillMarkPresent() {
        long course = db.createCourse(db.homeSchoolId, "I7F-1", "Future");
        long section = db.createSection(db.homeSchoolId, null, course, "01", db.period1Home, null);
        long student = db.createStudentWithEnrollment(db.homeSchoolId, "I7F-001", "Fay", "Future", "10");
        db.enrollInSection(student, section, LocalDate.of(2026, 8, 25));
        LocalDate tomorrow = TODAY.plusDays(1);
        LocalDate dayAfter = TODAY.plusDays(2);

        long excuseId = submitExcuse(student, TODAY, dayAfter);
        var approved = excuses.approveExcuse(db.ds, db.homeClerkUser, excuseId, "E", null);
        assertThat(approved.ok()).isTrue();
        assertThat(db.markOf(student, section, TODAY)).isEqualTo("E|excuse|0");
        assertThat(db.markOf(student, section, tomorrow)).isNull();
        assertThat(db.markOf(student, section, dayAfter)).isNull();

        // Tomorrow morning, before school: the step writes an unlocked desk mark under the reviewer.
        assertThat(excuses.applyApprovedExcusesForDate(db.ds, tomorrow)).isEqualTo(1);
        assertThat(db.markOf(student, section, tomorrow)).isEqualTo("E|excuse|0");
        Long actor = db.jdbc().sql("SELECT recorded_by_user_id FROM dbo.attendance_records "
                        + "WHERE student_id = ? AND section_id = ? AND attendance_date = ?")
                .params(student, section, AttendanceDb.date(tomorrow)).query(Long.class).single();
        assertThat(actor).isEqualTo(db.homeClerkUser);
        // Running it again changes nothing.
        assertThat(excuses.applyApprovedExcusesForDate(db.ds, tomorrow)).isZero();

        // The student turns up after all: the teacher marks them present, and a rerun leaves that alone.
        assertThat(takeClass.submitSectionAttendance(db.ds, db.teacherUser, section, tomorrow, Map.of(student, mark("P")))
                .ok()).isTrue();
        assertThat(db.markOf(student, section, tomorrow)).isEqualTo("P|teacher|0");
        excuses.applyApprovedExcusesForDate(db.ds, tomorrow);
        assertThat(db.markOf(student, section, tomorrow)).isEqualTo("P|teacher|0");
        assertThat(rollup.findDailyAttendance(db.ds, student, tomorrow).orElseThrow().dailyStatus()).isEqualTo("present");
    }

    @Test
    void approvalWritesOnlyTheSectionsTheClerksSchoolsCover() {
        long homeCourse = db.createCourse(db.homeSchoolId, "I7S-1", "Home");
        long cteCourse = db.createCourse(db.homeSchoolId, "I7S-2", "CTE");
        long homeSec = db.createSection(db.homeSchoolId, null, homeCourse, "01", db.period1Home, null);
        long hostSec = db.createSection(db.hostSchoolId, db.hostSchoolId, cteCourse, "01", db.periodBlockHost, null);
        long student = db.createStudentWithEnrollment(db.homeSchoolId, "I7S-001", "Sky", "Scope", "11");
        db.enrollInSection(student, homeSec, LocalDate.of(2026, 8, 25));
        db.enrollInSection(student, hostSec, LocalDate.of(2026, 8, 25));
        LocalDate day = TODAY.minusDays(1);

        assertThat(excuses.approveExcuse(db.ds, db.homeClerkUser, submitExcuse(student, day, day), "E", null).ok())
                .isTrue();
        assertThat(db.markOf(student, homeSec, day)).startsWith("E|excuse|");
        assertThat(db.markOf(student, hostSec, day)).isNull();
    }

    // ---- access ------------------------------------------------------------------------------------------------

    @Test
    void aSectionTeacherNeedsATeachingRoleAndTheTabRespectsScheduleDates() {
        long counselor = db.createUser("counsel.i@att.test", "Counselor On Section", "counselor", db.homeSchoolId);
        long course = db.createCourse(db.homeSchoolId, "ACC-1", "Access");
        long section = db.createSection(db.homeSchoolId, null, course, "01", db.period1Home, null);
        db.assignTeacher(section, counselor, LocalDate.of(2026, 8, 25), null, true);
        db.assignTeacher(section, db.teacherUser, LocalDate.of(2026, 8, 25), null, true);
        assertThat(access.isAssignedTeacher(db.ds, counselor, section, TODAY)).isFalse();
        assertThat(access.isAssignedTeacher(db.ds, db.teacherUser, section, TODAY)).isTrue();

        long dropped = db.createStudentWithEnrollment(db.homeSchoolId, "ACC-001", "Dee", "Dropped", "10");
        long future = db.createStudentWithEnrollment(db.homeSchoolId, "ACC-002", "Fu", "Future", "10");
        long current = db.createStudentWithEnrollment(db.homeSchoolId, "ACC-003", "Cy", "Current", "10");
        db.enrollInSection(dropped, section, LocalDate.of(2026, 8, 25));
        db.endSchedule(dropped, section, LocalDate.of(2026, 10, 1));
        db.enrollInSection(future, section, TODAY.plusDays(30));
        db.enrollInSection(current, section, LocalDate.of(2026, 8, 25));
        assertThat(access.canViewStudentAttendance(db.ds, db.teacherUser, dropped)).isFalse();
        assertThat(access.canViewStudentAttendance(db.ds, db.teacherUser, future)).isFalse();
        assertThat(access.canViewStudentAttendance(db.ds, db.teacherUser, current)).isTrue();
    }

    // ---- check-out ---------------------------------------------------------------------------------------------

    @Test
    void barcodeCheckOutShortensTheCurrentPeriodAndExcusesTheRestForDeskStaffOnly() {
        long c1 = db.createCourse(db.homeSchoolId, "CO-1", "First");
        long c2 = db.createCourse(db.homeSchoolId, "CO-2", "Second");
        long s1 = db.createSection(db.homeSchoolId, null, c1, "01", db.period1Home, null);
        long s2 = db.createSection(db.homeSchoolId, null, c2, "01", db.period2Home, null);
        long student = db.createStudentWithEnrollment(db.homeSchoolId, "CO-001", "Otto", "Out", "10");
        db.enrollInSection(student, s1, LocalDate.of(2026, 8, 25));
        db.enrollInSection(student, s2, LocalDate.of(2026, 8, 25));
        takeClass.submitSectionAttendance(db.ds, db.teacherUser, s1, TODAY, Map.of(student, mark("P")));

        assertThat(clerkMark.recordBarcodeCheckOut(db.ds, db.teacherUser, db.homeSchoolId, "CO-001", TODAY,
                LocalTime.of(8, 30), null, null).ok()).isFalse();

        var out = clerkMark.recordBarcodeCheckOut(db.ds, db.homeClerkUser, db.homeSchoolId, "CO-001", TODAY,
                LocalTime.of(8, 30), null, null);
        assertThat(out.ok()).isTrue();
        assertThat(out.periodsUpdated()).isEqualTo(2);
        assertThat(out.attendanceCode()).isEqualTo("E");
        assertThat(db.markOf(student, s1, TODAY)).isEqualTo("P|barcode|1");
        assertThat(db.markOf(student, s2, TODAY)).isEqualTo("E|barcode|1");
        Integer minutes = db.jdbc().sql("SELECT minutes_present FROM dbo.attendance_records "
                        + "WHERE student_id = ? AND section_id = ? AND attendance_date = ?")
                .params(student, s1, AttendanceDb.date(TODAY)).query(Integer.class).single();
        assertThat(minutes).isEqualTo(30);
    }

    private static long submitExcuse(long student, LocalDate start, LocalDate end) {
        var submitted = excuses.submitExcuse(db.ds, db.homeClerkUser, new ReviewAbsenceExcuseService.SubmitExcuseRequest(
                student, List.of(), start, end, "illness", null, "Parent"));
        assertThat(submitted.ok()).as(submitted.error()).isTrue();
        return submitted.excuseIds().get(0);
    }
}
