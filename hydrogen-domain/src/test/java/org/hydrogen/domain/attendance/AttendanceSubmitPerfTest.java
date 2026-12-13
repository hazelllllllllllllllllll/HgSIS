package org.hydrogen.domain.attendance;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Spec 3a's speed budget for the 8 a.m. class submit: p95 at most 100 ms for a 35-student section, marks plus
 * submission plus 35 daily rollups in one transaction, over 50 first-of-the-day submits after warm-up.
 *
 * <p>Tagged {@code perf} and skipped unless {@code HYDROGEN_PERF=true} (see {@link PerfTagGate}): wall-clock time
 * depends on the host, and on an Apple-silicon laptop the SQL Server container runs under x86 emulation.
 */
@Tag(PerfTagGate.TAG)
class AttendanceSubmitPerfTest {

    private static final int WARM_UPS = 5;
    private static final int SAMPLES = 50;

    private static AttendanceTestDb db;

    @BeforeAll
    static void startDb() throws SQLException {
        db = AttendanceTestDb.create();
    }

    @AfterAll
    static void stopDb() {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void thirtyFiveStudentSubmitP95IsAtMost100Ms() {
        DailyAttendanceRollupService rollup = new DailyAttendanceRollupService();
        TakeClassAttendanceService takeClass = new TakeClassAttendanceService(new AttendanceCodeRepository(), rollup);
        long course = db.createCourse(db.homeSchoolId, "PERF-101", "Algebra 1");
        long section = db.createSection(db.homeSchoolId, null, course, "01", db.period1Home, null);
        Map<Long, TakeClassAttendanceService.MarkInput> marks = new LinkedHashMap<>();
        for (int i = 1; i <= 35; i++) {
            long sid = db.createStudentWithEnrollment(db.homeSchoolId, "PRF-" + i, "Student" + i, "Perf", "10");
            db.enrollInSection(sid, section, LocalDate.of(2026, 8, 25));
            marks.put(sid, TakeClassAttendanceService.MarkInput.ofCode(i <= 2 ? "A" : (i == 3 ? "T" : "P")));
        }

        LocalDate day = LocalDate.of(2026, 8, 25);
        List<Long> micros = new ArrayList<>();
        int runs = 0;
        while (micros.size() < SAMPLES) {
            if (!DailyAttendanceRollupService.isWeekend(day)) {
                long start = System.nanoTime();
                var result = takeClass.submitSectionAttendance(db.ds, db.teacherUser, section, day, marks);
                long elapsed = (System.nanoTime() - start) / 1_000L;
                assertThat(result.ok()).isTrue();
                assertThat(result.savedCount()).isEqualTo(35);
                if (++runs > WARM_UPS) {
                    micros.add(elapsed);
                }
            }
            day = day.plusDays(1);
        }

        List<Long> sorted = micros.stream().sorted().toList();
        double p50 = sorted.get(SAMPLES / 2) / 1000.0;
        double p95 = sorted.get((int) Math.ceil(SAMPLES * 0.95) - 1) / 1000.0;
        double max = sorted.get(SAMPLES - 1) / 1000.0;
        System.out.printf("PERF 35-student submit over %d samples: p50=%.1f ms p95=%.1f ms max=%.1f ms (os.arch=%s)%n",
                SAMPLES, p50, p95, max, System.getProperty("os.arch"));
        assertThat(p95).as("p95 of %d 35-student submits (ms)", SAMPLES).isLessThanOrEqualTo(100.0);
    }
}
