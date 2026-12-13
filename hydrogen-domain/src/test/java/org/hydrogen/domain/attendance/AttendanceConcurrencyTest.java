package org.hydrogen.domain.attendance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.UncategorizedSQLException;

/**
 * Review finding I1: two saves for the same student and date serialize on the attendance-day lock, so the daily row
 * always reflects both; a deadlock victim is retried.
 */
class AttendanceConcurrencyTest {

    private static AttendanceTestDb db;
    private static DailyAttendanceRollupService rollup;
    private static TakeClassAttendanceService takeClass;
    private static RecordClerkMarkService clerkMark;

    @BeforeAll
    static void startDb() throws SQLException {
        db = AttendanceTestDb.create();
        rollup = new DailyAttendanceRollupService();
        AttendanceCodeRepository codes = new AttendanceCodeRepository();
        takeClass = new TakeClassAttendanceService(codes, rollup);
        clerkMark = new RecordClerkMarkService(new AttendanceAccessService(new StudentScopeService()), codes, rollup);
    }

    @AfterAll
    static void stopDb() {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void aTeacherSubmitAndADeskBarcodeScanRunTogetherAndTheDailyRowReflectsBoth() throws Exception {
        long c1 = db.createCourse(db.homeSchoolId, "CC-1", "Period one");
        long c2 = db.createCourse(db.homeSchoolId, "CC-2", "Period two");
        long s1 = db.createSection(db.homeSchoolId, null, c1, "01", db.period1Home, null);
        long s2 = db.createSection(db.homeSchoolId, null, c2, "01", db.period2Home, null);
        List<Long> students = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            long st = db.createStudentWithEnrollment(db.homeSchoolId, "CC-" + i, "Con" + i, "Current", "10");
            db.enrollInSection(st, s1, LocalDate.of(2026, 8, 25));
            db.enrollInSection(st, s2, LocalDate.of(2026, 8, 25));
            students.add(st);
        }
        long target = students.get(3);

        // Ten school days: each day the teacher submits period 1 (target absent) while the desk scans the same student
        // into period 2 at the same moment. Whatever the interleaving, the day must end at 50 of 100 minutes recorded.
        LocalDate day = LocalDate.of(2026, 11, 2);
        int days = 0;
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            while (days < 10) {
                if (!DailyAttendanceRollupService.isWeekend(day)) {
                    LocalDate d = day;
                    CountDownLatch go = new CountDownLatch(1);
                    Future<Boolean> teacher = pool.submit(() -> {
                        go.await();
                        return takeClass.submitSectionAttendance(db.ds, db.teacherUser, s1, d,
                                Map.of(target, TakeClassAttendanceService.MarkInput.ofCode("A"))).ok();
                    });
                    Future<Boolean> desk = pool.submit(() -> {
                        go.await();
                        return clerkMark.recordBarcodeCheckIn(db.ds, db.homeClerkUser, db.homeSchoolId, "CC-3", d,
                                LocalTime.of(9, 0), "P", null).ok();
                    });
                    go.countDown();
                    assertThat(teacher.get(60, TimeUnit.SECONDS)).isTrue();
                    assertThat(desk.get(60, TimeUnit.SECONDS)).isTrue();

                    var daily = rollup.findDailyAttendance(db.ds, target, d).orElseThrow();
                    assertThat(daily.minutesPresent()).as("minutes present on %s", d).isEqualTo(50);
                    assertThat(daily.attendanceRatio()).as("ratio on %s", d).isEqualByComparingTo("0.5000");
                    assertThat(daily.dailyStatus()).as("status on %s", d).isEqualTo("half_day_present");
                    days++;
                }
                day = day.plusDays(1);
            }
        }
    }

    @Test
    void anAttendanceDayLockHeldThroughAppLockServiceBlocksTheBatchedSubmitUntilReleased() throws Exception {
        long course = db.createCourse(db.homeSchoolId, "CL-1", "Locked");
        long section = db.createSection(db.homeSchoolId, null, course, "01", db.period1Home, null);
        long student = db.createStudentWithEnrollment(db.homeSchoolId, "CL-001", "Lee", "Locked", "10");
        db.enrollInSection(student, section, LocalDate.of(2026, 8, 25));
        LocalDate day = LocalDate.of(2026, 11, 16);

        AppLockService locks = new AppLockService();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger order = new AtomicInteger();
        int[] submitFinishedAt = {0};
        int[] holderLeftAt = {0};
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> holder = pool.submit(() -> locks.withTransactionLock(
                    db.ds, AttendanceDb.lockKey(student, day), 30, jdbc -> {
                        held.countDown();
                        try {
                            release.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        holderLeftAt[0] = order.incrementAndGet();
                        return null;
                    }));
            assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
            Future<Boolean> submit = pool.submit(() -> {
                boolean ok = takeClass.submitSectionAttendance(db.ds, db.teacherUser, section, day, Map.of()).ok();
                submitFinishedAt[0] = order.incrementAndGet();
                return ok;
            });
            Thread.sleep(1_000);
            assertThat(submit.isDone()).as("submit waits for the attendance-day lock").isFalse();
            release.countDown();
            holder.get(30, TimeUnit.SECONDS);
            assertThat(submit.get(30, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(holderLeftAt[0]).isLessThan(submitFinishedAt[0]);
    }

    @Test
    void aDefaultPresentNeverOverwritesADeskMarkWrittenAfterTheRosterWasRead() throws Exception {
        long course = db.createCourse(db.homeSchoolId, "CR-1", "Race");
        long section = db.createSection(db.homeSchoolId, null, course, "01", db.period1Home, null);
        long student = db.createStudentWithEnrollment(db.homeSchoolId, "CR-001", "Rae", "Race", "10");
        db.enrollInSection(student, section, LocalDate.of(2026, 8, 25));
        LocalDate day = LocalDate.of(2026, 11, 17);
        long codeE = db.jdbc().sql("SELECT id FROM dbo.attendance_codes WHERE code = N'E'").query(Long.class).single();

        // The desk holds the student's day lock and has written an unlocked E it has not committed yet.
        AppLockService locks = new AppLockService();
        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> desk = pool.submit(() -> locks.withTransactionLock(
                    db.ds, AttendanceDb.lockKey(student, day), 30, jdbc -> {
                        jdbc.sql("""
                                        INSERT INTO dbo.attendance_records (student_id, section_id, school_id, attendance_date,
                                            attendance_code_id, minutes_present, minutes_possible, source, clerk_locked)
                                        VALUES (?, ?, ?, ?, ?, 0, 50, N'clerk', 0)
                                        """)
                                .params(student, section, db.homeSchoolId, AttendanceDb.date(day), codeE)
                                .update();
                        written.countDown();
                        try {
                            release.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return null;
                    }));
            assertThat(written.await(30, TimeUnit.SECONDS)).isTrue();
            // The teacher's submit reads the roster (no mark yet: the E is uncommitted), queues a default Present,
            // then waits for the day lock.
            Future<Boolean> submit = pool.submit(() ->
                    takeClass.submitSectionAttendance(db.ds, db.teacherUser, section, day, Map.of()).ok());
            Thread.sleep(1_000);
            release.countDown();
            desk.get(30, TimeUnit.SECONDS);
            assertThat(submit.get(30, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(db.markOf(student, section, day)).isEqualTo("E|clerk|0");
    }

    @Test
    void aDeadlockVictimIsRetriedUpToThreeAttemptsAndOtherErrorsAreNot() {
        AtomicInteger calls = new AtomicInteger();
        String result = AttendanceDb.withDeadlockRetry(() -> {
            if (calls.incrementAndGet() < 3) {
                throw new UncategorizedSQLException("submit", null, new SQLException("deadlock", "40001", 1205));
            }
            return "done";
        });
        assertThat(result).isEqualTo("done");
        assertThat(calls).hasValue(3);

        AtomicInteger always = new AtomicInteger();
        assertThatThrownBy(() -> AttendanceDb.withDeadlockRetry(() -> {
            always.incrementAndGet();
            throw new UncategorizedSQLException("submit", null, new SQLException("deadlock", "40001", 1205));
        })).isInstanceOf(UncategorizedSQLException.class);
        assertThat(always).hasValue(3);

        AtomicInteger other = new AtomicInteger();
        assertThatThrownBy(() -> AttendanceDb.withDeadlockRetry(() -> {
            other.incrementAndGet();
            throw new UncategorizedSQLException("submit", null, new SQLException("constraint", "23000", 547));
        })).isInstanceOf(UncategorizedSQLException.class);
        assertThat(other).hasValue(1);

        assertThat(AttendanceDb.isRetryable(new RuntimeException(new SQLException("lock", "S0001", 51205)))).isTrue();
    }
}
