package org.hydrogen.domain.attendance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Second review of the M2 Task 3 fixes: the automatic excuse re-apply (05:00 step and nightly catch-up) only fills
 * empty periods and unlocked teacher absences, deterministically; past excuse days get locked; approve/deny do not
 * reveal another school's excuse; an unchanged resubmit does not re-stamp a desk mark; overrides use the home school
 * of the date; a single-student lock timeout is retried; an overlong barcode ID gets the generic answer.
 */
class AttendanceExcuseReapplyTest {

    /** "Today": Wednesday 2026-11-18, 08:30 in Detroit. */
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 18);

    private static AttendanceTestDb db;
    private static DailyAttendanceRollupService rollup;
    private static TakeClassAttendanceService takeClass;
    private static RecordClerkMarkService clerkMark;
    private static ReviewAbsenceExcuseService excuses;

    @BeforeAll
    static void startDb() throws SQLException {
        db = AttendanceTestDb.create();
        AttendanceSettings settings = AttendanceTestDb.settingsAt(TODAY, LocalTime.of(8, 30));
        rollup = new DailyAttendanceRollupService(settings);
        AttendanceAccessService access = new AttendanceAccessService(new StudentScopeService(), settings);
        AttendanceCodeRepository codes = new AttendanceCodeRepository();
        takeClass = new TakeClassAttendanceService(codes, rollup);
        clerkMark = new RecordClerkMarkService(access, codes, rollup);
        excuses = new ReviewAbsenceExcuseService(access, codes, clerkMark, rollup);
        // A second excused-absence code, so two excuses on one day can disagree.
        db.jdbc().sql("""
                        INSERT INTO dbo.attendance_codes (code, label, category, counts_as_present, counts_for_count_day,
                            is_default_present, requires_note, teacher_selectable, sort_order)
                        VALUES (N'EM', N'Absent (medical)', N'absent_excused', 0, 0, 0, 1, 0, 35)
                        """)
                .update();
    }

    @AfterAll
    static void stopDb() {
        if (db != null) {
            db.close();
        }
    }

    private record Fixture(long student, long s1, long s2) {}

    private static Fixture student(String sisId) {
        long c1 = db.createCourse(db.homeSchoolId, sisId + "-1", "First");
        long c2 = db.createCourse(db.homeSchoolId, sisId + "-2", "Second");
        long s1 = db.createSection(db.homeSchoolId, null, c1, "01", db.period1Home, null);
        long s2 = db.createSection(db.homeSchoolId, null, c2, "01", db.period2Home, null);
        long student = db.createStudentWithEnrollment(db.homeSchoolId, sisId, "Stu", sisId, "10");
        db.enrollInSection(student, s1, LocalDate.of(2026, 8, 25));
        db.enrollInSection(student, s2, LocalDate.of(2026, 8, 25));
        return new Fixture(student, s1, s2);
    }

    private static long approvedExcuse(long student, LocalDate start, LocalDate end, String reason, String code) {
        var submitted = excuses.submitExcuse(db.ds, db.homeClerkUser, new ReviewAbsenceExcuseService.SubmitExcuseRequest(
                student, List.of(), start, end, reason, null, "Parent"));
        assertThat(submitted.ok()).as(submitted.error()).isTrue();
        long id = submitted.excuseIds().get(0);
        var approved = excuses.approveExcuse(db.ds, db.homeClerkUser, id, code, null);
        assertThat(approved.ok()).as(approved.error()).isTrue();
        return id;
    }

    private static long auditRows() {
        return db.jdbc().sql("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'attendance_records'")
                .query(Long.class).single();
    }

    // ---- Important: the automatic re-apply -----------------------------------------------------------------

    @Test
    void aLockedDeskMarkRecordedAfterApprovalSurvivesTheMorningStepAndTheSweepCatchUp() {
        Fixture f = student("RA-LOCK");
        LocalDate later = TODAY.plusDays(2);
        approvedExcuse(f.student(), TODAY, later, "illness", "E");
        // That day the desk records a locked OSS in 1st hour, and an unlocked SR in 2nd hour.
        assertThat(clerkMark.recordMark(db.ds, db.homeClerkUser,
                RecordClerkMarkService.ClerkMarkRequest.forSection(f.student(), f.s1(), later, "OSS", true, null)).ok()).isTrue();
        assertThat(clerkMark.recordMark(db.ds, db.homeClerkUser,
                RecordClerkMarkService.ClerkMarkRequest.forSection(f.student(), f.s2(), later, "OSS", false, null)).ok()).isTrue();

        // The 05:00 step and the nightly sweep's catch-up run the same automatic path. (The count is district-wide, and
        // other tests' excuses share this database, so only the second run's count is asserted.)
        excuses.applyApprovedExcusesForDate(db.ds, later);
        assertThat(excuses.applyApprovedExcusesForDate(db.ds, later)).isZero();
        assertThat(db.markOf(f.student(), f.s1(), later)).isEqualTo("OSS|clerk|1");
        assertThat(db.markOf(f.student(), f.s2(), later)).isEqualTo("OSS|clerk|0");
    }

    @Test
    void theAutomaticPathFillsEmptyPeriodsAndUnlockedTeacherAbsencesOnly() {
        Fixture f = student("RA-FILL");
        LocalDate tomorrow = TODAY.plusDays(1);
        approvedExcuse(f.student(), tomorrow, tomorrow, "illness", "E");
        assertThat(db.markOf(f.student(), f.s1(), tomorrow)).isNull();

        // Tomorrow the teacher marked 1st hour absent before 05:00 ran (say, a rerun); 2nd hour is still empty.
        takeClass.submitSectionAttendance(db.ds, db.teacherUser, f.s1(), tomorrow,
                Map.of(f.student(), TakeClassAttendanceService.MarkInput.ofCode("A")));
        assertThat(excuses.applyApprovedExcusesForDate(db.ds, tomorrow)).isGreaterThanOrEqualTo(2);
        assertThat(db.markOf(f.student(), f.s1(), tomorrow)).isEqualTo("E|excuse|0");
        assertThat(db.markOf(f.student(), f.s2(), tomorrow)).isEqualTo("E|excuse|0");
    }

    @Test
    void twoOverlappingApprovedExcusesAreDeterministicAndASecondRunChangesNothing() {
        Fixture f = student("RA-TWO");
        LocalDate tomorrow = TODAY.plusDays(1);
        approvedExcuse(f.student(), tomorrow, tomorrow, "illness", "E");
        approvedExcuse(f.student(), tomorrow, tomorrow, "medical_appointment", "EM");

        int first = excuses.applyApprovedExcusesForDate(db.ds, tomorrow);
        long auditAfterFirst = auditRows();
        int second = excuses.applyApprovedExcusesForDate(db.ds, tomorrow);

        assertThat(first).isGreaterThanOrEqualTo(2); // district-wide: other tests' excuses may cover the day too
        assertThat(second).isZero();
        assertThat(auditRows()).isEqualTo(auditAfterFirst);
        // The excuse approved first wins.
        assertThat(db.markOf(f.student(), f.s1(), tomorrow)).isEqualTo("E|excuse|0");
        assertThat(db.markOf(f.student(), f.s2(), tomorrow)).isEqualTo("E|excuse|0");
    }

    @Test
    void theNightlySweepLocksExcuseMarksLeftUnlockedOnPastDays() {
        Fixture f = student("RA-PAST");
        approvedExcuse(f.student(), TODAY, TODAY, "illness", "E");
        assertThat(db.markOf(f.student(), f.s1(), TODAY)).isEqualTo("E|excuse|0");

        // Tonight's sweep leaves today alone; tomorrow night's locks it.
        excuses.lockPastExcuseMarks(db.ds, TODAY);
        assertThat(db.markOf(f.student(), f.s1(), TODAY)).isEqualTo("E|excuse|0");
        excuses.lockPastExcuseMarks(db.ds, TODAY.plusDays(1));
        assertThat(db.markOf(f.student(), f.s1(), TODAY)).isEqualTo("E|excuse|1");
        assertThat(db.markOf(f.student(), f.s2(), TODAY)).isEqualTo("E|excuse|1");
    }

    // ---- minors --------------------------------------------------------------------------------------------

    @Test
    void approveAndDenyDoNotRevealAnotherSchoolsExcuse() {
        Fixture f = student("RA-LEAK");
        var submitted = excuses.submitExcuse(db.ds, db.homeClerkUser, new ReviewAbsenceExcuseService.SubmitExcuseRequest(
                f.student(), List.of(), TODAY, TODAY, "illness", null, "Parent"));
        long pending = submitted.excuseIds().get(0);
        long reviewed = approvedExcuse(f.student(), TODAY.minusDays(1), TODAY.minusDays(1), "illness", "E");

        String missing = excuses.approveExcuse(db.ds, db.hostClerkUser, 99_999_999L, "E", null).error();
        assertThat(missing).isNotBlank();
        assertThat(excuses.approveExcuse(db.ds, db.hostClerkUser, pending, "E", null).error()).isEqualTo(missing);
        assertThat(excuses.approveExcuse(db.ds, db.hostClerkUser, reviewed, "E", null).error()).isEqualTo(missing);
        assertThat(excuses.denyExcuse(db.ds, db.hostClerkUser, pending, null).error()).isEqualTo(missing);
        assertThat(excuses.denyExcuse(db.ds, db.hostClerkUser, reviewed, null).error()).isEqualTo(missing);
        assertThat(excuses.denyExcuse(db.ds, db.hostClerkUser, 99_999_999L, null).error()).isEqualTo(missing);
    }

    @Test
    void anUnchangedResubmitDoesNotReStampAnUnlockedDeskMark() {
        Fixture f = student("RA-STAMP");
        LocalDate day = TODAY.minusDays(1);
        assertThat(clerkMark.recordMark(db.ds, db.homeClerkUser,
                RecordClerkMarkService.ClerkMarkRequest.forSection(f.student(), f.s1(), day, "A", false, null)).ok()).isTrue();
        long before = auditRows();

        var resubmit = takeClass.submitSectionAttendance(db.ds, db.teacherUser, f.s1(), day,
                Map.of(f.student(), TakeClassAttendanceService.MarkInput.ofCode("A")));

        assertThat(resubmit.ok()).isTrue();
        assertThat(db.markOf(f.student(), f.s1(), day)).isEqualTo("A|clerk|0");
        Long recordedBy = db.jdbc().sql("SELECT recorded_by_user_id FROM dbo.attendance_records "
                        + "WHERE student_id = ? AND section_id = ? AND attendance_date = ?")
                .params(f.student(), f.s1(), AttendanceDb.date(day)).query(Long.class).single();
        assertThat(recordedBy).isEqualTo(db.homeClerkUser);
        assertThat(auditRows()).isEqualTo(before);
    }

    @Test
    void aDailyOverrideUsesTheHomeSchoolOfTheAttendanceDate() {
        Fixture f = student("RA-HOME");
        LocalDate before = LocalDate.of(2026, 10, 15);
        db.transferStudent(f.student(), db.otherSchoolId, LocalDate.of(2026, 10, 31));

        var override = clerkMark.overrideDailyStatus(db.ds, db.homeClerkUser, f.student(), before, "SR", "present");

        assertThat(override.ok()).as(override.error()).isTrue();
        assertThat(override.dailyAttendance().homeSchoolId()).isEqualTo(db.homeSchoolId);
    }

    @Test
    void aSingleStudentLockTimeoutIsRetriedLikeADeadlock() throws Exception {
        String key = AttendanceDb.lockKey(424242L, TODAY);
        AppLockService locks = new AppLockService();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> holder = pool.submit(() -> locks.withTransactionLock(db.ds, key, 30, jdbc -> {
                held.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
            assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
            Throwable timedOut = pool.submit(() -> catchThrowable(
                    () -> locks.withTransactionLock(db.ds, key, 0, jdbc -> null))).get(30, TimeUnit.SECONDS);
            release.countDown();
            holder.get(30, TimeUnit.SECONDS);

            assertThat(timedOut).isInstanceOf(AppLockService.LockNotAcquiredException.class);
            assertThat(((AppLockService.LockNotAcquiredException) timedOut).returnCode()).isEqualTo(-1);
            assertThat(AttendanceDb.isRetryable(timedOut)).isTrue();
        }
    }

    @Test
    void anOverlongBarcodeIdGetsTheGenericAnswer() {
        Fixture f = student("RA-LONG");
        String overlong = "RA-LONG" + "X".repeat(64);
        var in = clerkMark.recordBarcodeCheckIn(db.ds, db.homeClerkUser, null, overlong, TODAY, LocalTime.of(8, 5), null, null);
        var out = clerkMark.recordBarcodeCheckOut(db.ds, db.homeClerkUser, null, overlong, TODAY, LocalTime.of(8, 5), null, null);
        assertThat(in.error()).isEqualTo(RecordClerkMarkService.NO_MATCH_AT_YOUR_SCHOOLS);
        assertThat(out.error()).isEqualTo(RecordClerkMarkService.NO_MATCH_AT_YOUR_SCHOOLS);
        assertThat(f.student()).isPositive();
    }
}
