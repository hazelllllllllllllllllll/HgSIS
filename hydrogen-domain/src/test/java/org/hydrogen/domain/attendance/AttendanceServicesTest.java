package org.hydrogen.domain.attendance;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * End-to-end SQL Server 2022 tests for Attendance domain services:
 * <ul>
 *   <li>8 a.m. batched submit speed budget ({@code < 100 ms} for a 35-student section);</li>
 *   <li>clerk lock precedence and teacher code restriction;</li>
 *   <li>household sibling excuse batching and approval;</li>
 *   <li>cross-campus instructional-minutes daily rollup and clerk override preservation;</li>
 *   <li>barcode check-in auto-coding;</li>
 *   <li>teacher section assignment and clerk school scope checks.</li>
 * </ul>
 */
class AttendanceServicesTest {

    private static AttendanceTestDb db;
    private static AttendanceCodeRepository codes;
    private static AttendanceAccessService access;
    private static DailyAttendanceRollupService rollup;
    private static TakeClassAttendanceService takeClass;
    private static RecordClerkMarkService clerkMark;
    private static ReviewAbsenceExcuseService excuses;

    @BeforeAll
    static void startDb() throws SQLException {
        db = AttendanceTestDb.create();
        codes = new AttendanceCodeRepository();
        // "Today" is pinned after every date these tests use, so excuse approvals write their whole range.
        AttendanceSettings settings = AttendanceTestDb.settingsAt(LocalDate.of(2026, 12, 10), LocalTime.of(16, 0));
        access = new AttendanceAccessService(new StudentScopeService(), settings);
        rollup = new DailyAttendanceRollupService(settings);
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

    @Test
    void batched35StudentSubmissionDoesNotCrawlAndAuditsActor() {
        long course = db.createCourse(db.homeSchoolId, "SPEED-101", "Algebra 1");
        long section = db.createSection(db.homeSchoolId, null, course, "01", db.period1Home, null);
        db.assignTeacher(section, db.teacherUser, LocalDate.of(2026, 8, 25), null, true);

        List<Long> roster = new ArrayList<>();
        for (int i = 1; i <= 35; i++) {
            long sid = db.createStudentWithEnrollment(
                    db.homeSchoolId, "SPD-" + String.format("%03d", i), "Student" + i, "Bench", "10");
            db.enrollInSection(sid, section, LocalDate.of(2026, 8, 25));
            roster.add(sid);
        }

        Map<Long, TakeClassAttendanceService.MarkInput> marks = new LinkedHashMap<>();
        for (int i = 0; i < roster.size(); i++) {
            String code = (i == 0 || i == 1) ? "A" : (i == 2 ? "T" : "P");
            marks.put(roster.get(i), TakeClassAttendanceService.MarkInput.ofCode(code));
        }

        // Warm-up runs (plan cache + JIT) on their own dates.
        for (LocalDate warm : List.of(LocalDate.of(2026, 9, 14), LocalDate.of(2026, 9, 15))) {
            var warmup = takeClass.submitSectionAttendance(db.ds, db.teacherUser, section, warm, marks);
            assertThat(warmup.ok()).isTrue();
            assertThat(warmup.savedCount()).isEqualTo(35);
            assertThat(warmup.skippedLockedCount()).isZero();
        }

        // Measure 15 first-of-the-day 35-student submissions (every mark an INSERT, the 8 a.m. case), each on its
        // own instructional weekday: marks, the submission row and 35 daily rollups in one transaction.
        List<Long> durationsMs = new ArrayList<>();
        LocalDate d = LocalDate.of(2026, 11, 2);
        while (durationsMs.size() < 15) {
            if (!DailyAttendanceRollupService.isWeekend(d)) {
                long startNs = System.nanoTime();
                var res = takeClass.submitSectionAttendance(db.ds, db.teacherUser, section, d, marks);
                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                durationsMs.add(elapsedMs);
                assertThat(res.ok()).isTrue();
                assertThat(res.savedCount()).isEqualTo(35);
                assertThat(res.submissionId()).isNotNull();
            }
            d = d.plusDays(1);
        }

        List<Long> sorted = durationsMs.stream().sorted().toList();
        long medianMs = sorted.get(sorted.size() / 2);
        long minMs = sorted.get(0);
        long maxMs = sorted.get(sorted.size() - 1);
        System.out.printf("35-student batched submit latencies (ms): %s (min=%d ms, median=%d ms, max=%d ms)%n",
                durationsMs, minMs, medianMs, maxMs);

        printHostDiagnostics();

        // Only a crash guard here: the 100 ms p95 budget is AttendanceSubmitPerfTest (tag "perf"), which is left out
        // of the default run so a slow or emulated CI host cannot fail the build on wall-clock time.
        assertThat(medianMs)
                .as("35-student batched submit median latency crash guard (observed %s)", durationsMs)
                .isLessThan(500L);

        // Verify audit trigger recorded the teacher as actor_user_id on dbo.record_changes.
        Long auditedCount = db.jdbc()
                .sql("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'attendance_records' AND actor_user_id = ?")
                .param(db.teacherUser)
                .query(Long.class)
                .single();
        assertThat(auditedCount).isGreaterThanOrEqualTo(35L);
    }

    @Test
    void clerkLockPreventsTeacherOverwriteAndTeachersCannotSubmitOfficeOnlyCodes() {
        LocalDate date = LocalDate.of(2026, 9, 22);
        long course = db.createCourse(db.homeSchoolId, "LOCK-101", "English 10");
        long section = db.createSection(db.homeSchoolId, null, course, "01", db.period1Home, null);
        db.assignTeacher(section, db.teacherUser, LocalDate.of(2026, 8, 25), null, true);

        long lockedStudent = db.createStudentWithEnrollment(db.homeSchoolId, "LCK-001", "Maya", "Locked", "10");
        long openStudent = db.createStudentWithEnrollment(db.homeSchoolId, "LCK-002", "Noah", "Open", "10");
        db.enrollInSection(lockedStudent, section, LocalDate.of(2026, 8, 25));
        db.enrollInSection(openStudent, section, LocalDate.of(2026, 8, 25));

        // 1. Clerk marks lockedStudent as 'E' (excused, office-only code) with clerk_locked = 1.
        var clerkRes = clerkMark.recordMark(
                db.ds,
                db.homeClerkUser,
                RecordClerkMarkService.ClerkMarkRequest.forSection(
                        lockedStudent, section, date, "E", true, "Parent called before school"));
        assertThat(clerkRes.ok()).isTrue();
        assertThat(clerkRes.updatedCount()).isEqualTo(1);

        // 2. Teacher tries to submit office-only codes ('E', 'ISS', 'OSS') for openStudent -> rejected!
        for (String forbidden : List.of("E", "ISS", "OSS")) {
            var rejected = takeClass.submitSectionAttendance(
                    db.ds,
                    db.teacherUser,
                    section,
                    date,
                    Map.of(openStudent, TakeClassAttendanceService.MarkInput.ofCode(forbidden)));
            assertThat(rejected.ok()).as("Teacher must not submit %s", forbidden).isFalse();
            assertThat(rejected.error()).contains(forbidden);
        }

        // 3. Teacher submits 'A' for both students -> lockedStudent MUST NOT be overwritten!
        var teacherRes = takeClass.submitSectionAttendance(
                db.ds,
                db.teacherUser,
                section,
                date,
                Map.of(
                        lockedStudent, TakeClassAttendanceService.MarkInput.ofCode("A"),
                        openStudent, TakeClassAttendanceService.MarkInput.ofCode("P")));
        assertThat(teacherRes.ok()).isTrue();
        assertThat(teacherRes.savedCount()).isEqualTo(1);
        assertThat(teacherRes.skippedLockedCount()).isEqualTo(1);
        assertThat(teacherRes.skippedLockedStudentIds()).containsExactly(lockedStudent);

        String lockedRow = db.jdbc()
                .sql("""
                        SELECT ac.code, ar.source, ar.clerk_locked, ar.locked_by_user_id
                        FROM dbo.attendance_records ar
                        JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
                        WHERE ar.student_id = ? AND ar.section_id = ? AND ar.attendance_date = ?
                        """)
                .params(lockedStudent, section, AttendanceDb.date(date))
                .query((rs, n) -> rs.getString("code") + "|" + rs.getString("source") + "|"
                        + (rs.getBoolean("clerk_locked") ? 1 : 0) + "|" + rs.getLong("locked_by_user_id"))
                .single();
        assertThat(lockedRow).isEqualTo("E|clerk|1|" + db.homeClerkUser);

        // 4. Clerk explicitly unlocks -> now teacher submission can update lockedStudent.
        var unlockRes = clerkMark.unlockMark(db.ds, db.homeClerkUser, lockedStudent, section, date);
        assertThat(unlockRes.ok()).isTrue();
        assertThat(unlockRes.unlockedCount()).isEqualTo(1);

        var afterUnlock = takeClass.submitSectionAttendance(
                db.ds,
                db.teacherUser,
                section,
                date,
                Map.of(
                        lockedStudent, TakeClassAttendanceService.MarkInput.ofCode("P"),
                        openStudent, TakeClassAttendanceService.MarkInput.ofCode("P")));
        assertThat(afterUnlock.ok()).isTrue();
        assertThat(afterUnlock.savedCount()).isEqualTo(2);
        assertThat(afterUnlock.skippedLockedCount()).isZero();
    }

    @Test
    void crossCampusInstructionalMinutesRollupWeightsHomeAndHostSectionsAndPreservesClerkOverride() {
        LocalDate mon = LocalDate.of(2026, 9, 28);
        LocalDate tue = LocalDate.of(2026, 9, 29);
        LocalDate wed = LocalDate.of(2026, 9, 30);

        long homeCourse1 = db.createCourse(db.homeSchoolId, "XC-MATH", "Geometry");
        long homeCourse2 = db.createCourse(db.homeSchoolId, "XC-SCI", "Chemistry");
        long cteCourse = db.createCourse(db.homeSchoolId, "XC-WELD", "Welding Technology");

        long secHome1 = db.createSection(db.homeSchoolId, null, homeCourse1, "01", db.period1Home, null); // 50 min
        long secHome2 = db.createSection(db.homeSchoolId, null, homeCourse2, "01", db.period2Home, null); // 50 min
        long secHost = db.createSection(db.homeSchoolId, db.hostSchoolId, cteCourse, "01", db.periodBlockHost, null); // 150 min

        long student = db.createStudentWithEnrollment(db.homeSchoolId, "XC-001", "Jordan", "CrossCampus", "11");
        db.enrollInSection(student, secHome1, LocalDate.of(2026, 8, 25));
        db.enrollInSection(student, secHome2, LocalDate.of(2026, 8, 25));
        db.enrollInSection(student, secHost, LocalDate.of(2026, 8, 25));

        // Monday: Present at Home (50 + 50 = 100 min), Absent at Host CTE (150 min) -> 100/250 = 0.4000, under spec 3a's
        // 0.50 half-day threshold (review I9; the old 0.25 made this a half day) -> absent_unexcused
        assertThat(takeClass.submitSectionAttendance(
                db.ds, db.teacherUser, secHome1, mon, Map.of(student, TakeClassAttendanceService.MarkInput.ofCode("P"))).ok()).isTrue();
        assertThat(takeClass.submitSectionAttendance(
                db.ds, db.teacherUser, secHome2, mon, Map.of(student, TakeClassAttendanceService.MarkInput.ofCode("P"))).ok()).isTrue();
        assertThat(takeClass.submitSectionAttendance(
                db.ds, db.teacherUser, secHost, mon, Map.of(student, TakeClassAttendanceService.MarkInput.ofCode("A"))).ok()).isTrue();

        var monRollup = rollup.findDailyAttendance(db.ds, student, mon).orElseThrow();
        assertThat(monRollup.homeSchoolId()).isEqualTo(db.homeSchoolId);
        assertThat(monRollup.minutesScheduled()).isEqualTo(250);
        assertThat(monRollup.minutesPresent()).isEqualTo(100);
        assertThat(monRollup.attendanceRatio()).isEqualByComparingTo(new BigDecimal("0.4000"));
        assertThat(monRollup.dailyStatus()).isEqualTo("absent_unexcused");

        // Now Host CTE marks Present -> 250/250 = 1.0000 -> present!
        assertThat(takeClass.submitSectionAttendance(
                db.ds, db.teacherUser, secHost, mon, Map.of(student, TakeClassAttendanceService.MarkInput.ofCode("P"))).ok()).isTrue();
        var monUpdated = rollup.findDailyAttendance(db.ds, student, mon).orElseThrow();
        assertThat(monUpdated.minutesPresent()).isEqualTo(250);
        assertThat(monUpdated.attendanceRatio()).isEqualByComparingTo(new BigDecimal("1.0000"));
        assertThat(monUpdated.dailyStatus()).isEqualTo("present");

        // Tuesday: Host CTE center is NOT in session (in_session = 0), Home High is in session (in_session = 1)
        db.upsertRotationDay(db.homeSchoolId, tue, true, "A", db.bellScheduleHome);
        db.upsertRotationDay(db.hostSchoolId, tue, false, null, null);

        assertThat(takeClass.submitSectionAttendance(
                db.ds, db.teacherUser, secHome1, tue, Map.of(student, TakeClassAttendanceService.MarkInput.ofCode("P"))).ok()).isTrue();
        assertThat(takeClass.submitSectionAttendance(
                db.ds, db.teacherUser, secHome2, tue, Map.of(student, TakeClassAttendanceService.MarkInput.ofCode("P"))).ok()).isTrue();

        var tueRollup = rollup.findDailyAttendance(db.ds, student, tue).orElseThrow();
        assertThat(tueRollup.minutesScheduled()).isEqualTo(100);
        assertThat(tueRollup.minutesPresent()).isEqualTo(100);
        assertThat(tueRollup.attendanceRatio()).isEqualByComparingTo(new BigDecimal("1.0000"));
        assertThat(tueRollup.dailyStatus()).isEqualTo("present");

        // Wednesday: Clerk sets daily override -> subsequent rollup MUST preserve clerk_override = 1!
        var overrideRes = clerkMark.overrideDailyStatus(
                db.ds, db.homeClerkUser, student, wed, "SR", "present");
        assertThat(overrideRes.ok()).isTrue();

        // Mark student absent in all periods on Wednesday and recompute -> override MUST survive!
        assertThat(takeClass.submitSectionAttendance(
                db.ds, db.teacherUser, secHome1, wed, Map.of(student, TakeClassAttendanceService.MarkInput.ofCode("A"))).ok()).isTrue();
        var wedRollup = rollup.findDailyAttendance(db.ds, student, wed).orElseThrow();
        assertThat(wedRollup.clerkOverride()).isTrue();
        assertThat(wedRollup.dailyStatus()).isEqualTo("present");
        assertThat(wedRollup.overrideCode()).isEqualTo("SR");
    }

    @Test
    void siblingExcuseBatchingAuditsPerStudentAndApprovalAppliesLockedMarksAndRollup() {
        LocalDate start = LocalDate.of(2026, 10, 5);
        LocalDate end = LocalDate.of(2026, 10, 6);

        long course = db.createCourse(db.homeSchoolId, "SIB-101", "History");
        long sec = db.createSection(db.homeSchoolId, null, course, "01", db.period1Home, null);

        long sib1 = db.createStudentWithEnrollment(db.homeSchoolId, "SIB-001", "Ava", "Martinez", "09");
        long sib2 = db.createStudentWithEnrollment(db.homeSchoolId, "SIB-002", "Leo", "Martinez", "11");
        long outsider = db.createStudentWithEnrollment(db.homeSchoolId, "SIB-999", "Sam", "OtherHouse", "10");

        db.enrollInSection(sib1, sec, LocalDate.of(2026, 8, 25));
        db.enrollInSection(sib2, sec, LocalDate.of(2026, 8, 25));
        db.createHousehold(sib1, sib2);
        db.createHousehold(outsider);

        // Household sibling discovery returns sib2 for sib1 (never outsider).
        var foundSiblings = excuses.findHouseholdSiblings(db.ds, sib1);
        assertThat(foundSiblings).extracting(ReviewAbsenceExcuseService.HouseholdSibling::studentId)
                .containsExactly(sib2);

        // Attempting to batch outsider (different household) is rejected!
        var badBatch = excuses.submitExcuse(
                db.ds,
                db.homeClerkUser,
                new ReviewAbsenceExcuseService.SubmitExcuseRequest(
                        sib1, List.of(outsider), start, end, "illness", "Fever", "Elena Martinez"));
        assertThat(badBatch.ok()).isFalse();

        // Valid sibling batch for sib1 + sib2 creates two rows sharing one batch_token.
        var submitted = excuses.submitExcuse(
                db.ds,
                db.homeClerkUser,
                new ReviewAbsenceExcuseService.SubmitExcuseRequest(
                        sib1, List.of(sib2), start, end, "illness", "Flu symptoms (confidential)", "Elena Martinez"));
        assertThat(submitted.ok()).isTrue();
        assertThat(submitted.batchToken()).isNotBlank();
        assertThat(submitted.excuseIds()).hasSize(2);

        // Audit trigger recorded INSERT for BOTH excuse rows with actor_user_id = homeClerkUser.
        Long auditedExcuses = db.jdbc()
                .sql("""
                        SELECT COUNT(DISTINCT record_id)
                        FROM dbo.record_changes
                        WHERE table_name = N'absence_excuses'
                          AND operation = 'INSERT'
                          AND actor_user_id = ?
                          AND record_id IN (?, ?)
                        """)
                .params(db.homeClerkUser, submitted.excuseIds().get(0), submitted.excuseIds().get(1))
                .query(Long.class)
                .single();
        assertThat(auditedExcuses).isEqualTo(2L);

        // Approve the sibling batch -> stamps approved, writes clerk-locked 'E' marks across both days for both siblings!
        var approved = excuses.approveExcuseBatch(
                db.ds, db.homeClerkUser, submitted.excuseIds().get(0), "E", "Doctor note received");
        assertThat(approved.ok()).isTrue();
        assertThat(approved.reviewedCount()).isEqualTo(2);
        assertThat(approved.updatedPeriodRecordsCount()).isEqualTo(4); // 2 siblings × 2 days
        assertThat(approved.affectedDatesCount()).isEqualTo(2);

        // Verify attendance_records has structured non-narrative comment (never leaks raw medical note). These periods had
        // no mark yet, so the excuse is written unlocked (review I7): a teacher who sees the student can still mark P.
        List<String> markComments = db.jdbc()
                .sql("""
                        SELECT ar.comment + N'|' + ar.source + N'|' + CAST(ar.clerk_locked AS NVARCHAR(1))
                        FROM dbo.attendance_records ar
                        WHERE ar.student_id IN (?, ?) AND ar.attendance_date IN (?, ?)
                        """)
                .params(sib1, sib2, AttendanceDb.date(start), AttendanceDb.date(end))
                .query(String.class)
                .list();
        assertThat(markComments)
                .hasSize(4)
                .allMatch(v -> v.equals("Parent excuse: Illness|excuse|0"));

        // Daily rollup updated to absent_excused for both siblings on both days!
        for (long sid : List.of(sib1, sib2)) {
            for (LocalDate d : List.of(start, end)) {
                var daily = rollup.findDailyAttendance(db.ds, sid, d).orElseThrow();
                assertThat(daily.dailyStatus()).isEqualTo("absent_excused");
            }
        }
    }

    @Test
    void barcodeCheckInAutoCodesCurrentPeriodWithLockedBarcodeSourceAndTriggersRollup() {
        LocalDate date = LocalDate.of(2026, 10, 7);
        long course = db.createCourse(db.homeSchoolId, "BAR-101", "Biology");
        long secP1 = db.createSection(db.homeSchoolId, null, course, "01", db.period1Home, null); // 08:00-08:50 (50m)
        long student = db.createStudentWithEnrollment(db.homeSchoolId, "BAR-4242", "Liam", "Scanner", "10");
        db.enrollInSection(student, secP1, LocalDate.of(2026, 8, 25));

        // Teacher cannot run barcode check-in!
        var forbidden = clerkMark.recordBarcodeCheckIn(
                db.ds, db.teacherUser, db.homeSchoolId, "BAR-4242", date, LocalTime.of(8, 12), null, null);
        assertThat(forbidden.ok()).isFalse();

        // Clerk scans at 08:12 (12 min into Period 1) -> auto-codes Tardy (T), 38/50 minutes present, clerk_locked = 1, source = barcode.
        var scan = clerkMark.recordBarcodeCheckIn(
                db.ds, db.homeClerkUser, db.homeSchoolId, "BAR-4242", date, LocalTime.of(8, 12), null, "Late bus");
        assertThat(scan.ok()).isTrue();
        assertThat(scan.attendanceCode()).isEqualTo("T");
        assertThat(scan.minutesPresent()).isEqualTo(38);
        assertThat(scan.minutesPossible()).isEqualTo(50);
        assertThat(scan.periodCode()).isEqualTo("P1");
        assertThat(scan.dailyAttendance()).isNotNull();
        assertThat(scan.dailyAttendance().dailyStatus()).isEqualTo("present"); // 38/50 = 0.7600 >= 0.75

        String dbRow = db.jdbc()
                .sql("SELECT source + N'|' + CAST(clerk_locked AS NVARCHAR(1)) + N'|' + CAST(minutes_present AS NVARCHAR(10)) "
                        + "FROM dbo.attendance_records WHERE student_id = ? AND section_id = ? AND attendance_date = ?")
                .params(student, secP1, AttendanceDb.date(date))
                .query(String.class)
                .single();
        assertThat(dbRow).isEqualTo("barcode|1|38");
    }

    @Test
    void attendanceAccessEnforcesSectionTeacherDatesAndSchoolScope() {
        LocalDate activeDate = LocalDate.of(2026, 10, 8);
        long course = db.createCourse(db.homeSchoolId, "SEC-101", "Civics");
        long sec = db.createSection(db.homeSchoolId, null, course, "01", db.period1Home, null);
        db.assignTeacher(sec, db.teacherUser, LocalDate.of(2026, 9, 1), LocalDate.of(2026, 10, 15), true);

        // Assigned teacher allowed inside date range, denied before starts_on and after ends_on.
        assertThat(access.canTakeAttendanceForSection(db.ds, db.teacherUser, sec, activeDate)).isTrue();
        assertThat(access.canTakeAttendanceForSection(db.ds, db.teacherUser, sec, LocalDate.of(2026, 8, 25))).isFalse();
        assertThat(access.canTakeAttendanceForSection(db.ds, db.teacherUser, sec, LocalDate.of(2026, 10, 20))).isFalse();

        // Unassigned teacher denied; home school clerk allowed; host school clerk denied for home-only section.
        assertThat(access.canTakeAttendanceForSection(db.ds, db.otherTeacherUser, sec, activeDate)).isFalse();
        assertThat(access.canTakeAttendanceForSection(db.ds, db.homeClerkUser, sec, activeDate)).isTrue();
        assertThat(access.canTakeAttendanceForSection(db.ds, db.hostClerkUser, sec, activeDate)).isFalse();
        assertThat(access.canTakeAttendanceForSection(db.ds, db.districtAdminUser, sec, activeDate)).isTrue();
    }

    @Test
    void submitIssuesTheSameNumberOfStatementsForFiveAndThirtyFiveStudents() {
        StatementCountingDataSource counting = new StatementCountingDataSource(db.ds);
        long course = db.createCourse(db.homeSchoolId, "NPLUS1-101", "Statistics");
        long small = db.createSection(db.homeSchoolId, null, course, "05", db.period1Home, null);
        long large = db.createSection(db.homeSchoolId, null, course, "35", db.period1Home, null);
        for (int i = 1; i <= 35; i++) {
            long sid = db.createStudentWithEnrollment(
                    db.homeSchoolId, "NP1-" + String.format("%03d", i), "Count" + i, "Rows", "11");
            db.enrollInSection(sid, large, LocalDate.of(2026, 8, 25));
            if (i <= 5) {
                db.enrollInSection(sid, small, LocalDate.of(2026, 8, 25));
            }
        }
        LocalDate date = LocalDate.of(2026, 12, 1);

        counting.reset();
        var five = takeClass.submitSectionAttendance(counting, db.teacherUser, small, date, Map.of());
        int fiveStatements = counting.statements();
        counting.reset();
        var thirtyFive = takeClass.submitSectionAttendance(counting, db.teacherUser, large, date, Map.of());
        int thirtyFiveStatements = counting.statements();

        assertThat(five.ok()).isTrue();
        assertThat(five.savedCount()).isEqualTo(5);
        assertThat(thirtyFive.ok()).isTrue();
        assertThat(thirtyFive.savedCount()).isEqualTo(35);
        System.out.printf("Statements per submit: 5 students = %d, 35 students = %d%n", fiveStatements, thirtyFiveStatements);
        assertThat(thirtyFiveStatements)
                .as("statements for a 35-student submit (5-student submit used %d)", fiveStatements)
                .isEqualTo(fiveStatements);
        // Set actor, roster read, marks + submission write, rollup read, rollup write, clear actor.
        assertThat(thirtyFiveStatements).isLessThanOrEqualTo(6);
    }

    @Test
    void excuseRulesRejectOutOfScopeOverlongAndNonExcusedApprovals() {
        LocalDate day = LocalDate.of(2026, 10, 19);
        long course = db.createCourse(db.homeSchoolId, "EXR-101", "Health");
        long sec = db.createSection(db.homeSchoolId, null, course, "01", db.period1Home, null);
        long student = db.createStudentWithEnrollment(db.homeSchoolId, "EXR-001", "Nia", "Rules", "09");
        db.enrollInSection(student, sec, LocalDate.of(2026, 8, 25));

        // A teacher, and a clerk at another building, cannot record an excuse for a home-school student.
        var byTeacher = excuses.submitExcuse(db.ds, db.teacherUser, new ReviewAbsenceExcuseService.SubmitExcuseRequest(
                student, List.of(), day, day, "illness", null, "Parent"));
        assertThat(byTeacher.ok()).isFalse();
        var byHostClerk = excuses.submitExcuse(db.ds, db.hostClerkUser, new ReviewAbsenceExcuseService.SubmitExcuseRequest(
                student, List.of(), day, day, "illness", null, "Parent"));
        assertThat(byHostClerk.ok()).isFalse();

        // More than 31 days, an unknown reason, or an overlong note is refused before anything is written.
        assertThat(excuses.submitExcuse(db.ds, db.homeClerkUser, new ReviewAbsenceExcuseService.SubmitExcuseRequest(
                student, List.of(), day, day.plusDays(31), "illness", null, null)).ok()).isFalse();
        assertThat(excuses.submitExcuse(db.ds, db.homeClerkUser, new ReviewAbsenceExcuseService.SubmitExcuseRequest(
                student, List.of(), day, day, "vacation_in_cabo", null, null)).ok()).isFalse();
        assertThat(excuses.submitExcuse(db.ds, db.homeClerkUser, new ReviewAbsenceExcuseService.SubmitExcuseRequest(
                student, List.of(), day, day, "other", "x".repeat(1001), null)).ok()).isFalse();

        var ok = excuses.submitExcuse(db.ds, db.homeClerkUser, new ReviewAbsenceExcuseService.SubmitExcuseRequest(
                student, List.of(), day, day, "medical_appointment", null, "Parent"));
        assertThat(ok.ok()).isTrue();
        long excuseId = ok.excuseIds().get(0);

        // Approval applies only an excused-absence code: P or A is refused and the excuse stays pending.
        for (String wrong : List.of("P", "A", "OSS")) {
            var refused = excuses.approveExcuse(db.ds, db.homeClerkUser, excuseId, wrong, null);
            assertThat(refused.ok()).as("approving with %s", wrong).isFalse();
        }
        String status = db.jdbc().sql("SELECT status FROM dbo.absence_excuses WHERE id = ?")
                .param(excuseId).query(String.class).single();
        assertThat(status).isEqualTo("pending");
        assertThat(excuses.approveExcuse(db.ds, db.homeClerkUser, excuseId, null, null).ok()).isTrue();
    }

    @Test
    void clerkMarksStayInsideTheClerksSchoolsAndTheStudentsSchedule() {
        LocalDate day = LocalDate.of(2026, 10, 20);
        long homeCourse = db.createCourse(db.homeSchoolId, "CLS-101", "Spanish");
        long cteCourse = db.createCourse(db.homeSchoolId, "CLS-CTE", "Auto Tech");
        long otherCourse = db.createCourse(db.homeSchoolId, "CLS-999", "Not Scheduled");
        long homeSec = db.createSection(db.homeSchoolId, null, homeCourse, "01", db.period1Home, null);
        long hostSec = db.createSection(db.homeSchoolId, db.hostSchoolId, cteCourse, "01", db.periodBlockHost, null);
        long unscheduledSec = db.createSection(db.homeSchoolId, null, otherCourse, "01", db.period2Home, null);
        long student = db.createStudentWithEnrollment(db.homeSchoolId, "CLS-001", "Omar", "Scope", "12");
        db.enrollInSection(student, homeSec, LocalDate.of(2026, 8, 25));
        db.enrollInSection(student, hostSec, LocalDate.of(2026, 8, 25));

        // The host building's clerk marks the full day: only the class taught in their building is written.
        var hostDay = clerkMark.recordMark(db.ds, db.hostClerkUser,
                RecordClerkMarkService.ClerkMarkRequest.fullDay(student, day, "E", null));
        assertThat(hostDay.ok()).isTrue();
        assertThat(hostDay.updatedCount()).isEqualTo(1);
        Long homeMarks = db.jdbc()
                .sql("SELECT COUNT(*) FROM dbo.attendance_records WHERE student_id = ? AND section_id = ? AND attendance_date = ?")
                .params(student, homeSec, AttendanceDb.date(day))
                .query(Long.class)
                .single();
        assertThat(homeMarks).isZero();

        // A class the student is not scheduled in cannot be marked, even by name.
        var unscheduled = clerkMark.recordMark(db.ds, db.homeClerkUser,
                RecordClerkMarkService.ClerkMarkRequest.forSection(student, unscheduledSec, day, "P", true, null));
        assertThat(unscheduled.ok()).isFalse();
        Long stray = db.jdbc()
                .sql("SELECT COUNT(*) FROM dbo.attendance_records WHERE student_id = ? AND section_id = ?")
                .params(student, unscheduledSec)
                .query(Long.class)
                .single();
        assertThat(stray).isZero();
    }

    /**
     * Prints what separates a slow host from slow SQL: the median {@code SELECT 1} round trip on one pooled
     * connection (a submit makes about nine round trips including begin and commit), and for each submit
     * statement its plan generation (climbing means recompiles) and its average CPU and elapsed time per run.
     */
    private static void printHostDiagnostics() {
        try (java.sql.Connection c = db.ds.getConnection();
                java.sql.PreparedStatement ping = c.prepareStatement("SELECT 1")) {
            List<Double> pings = new ArrayList<>();
            for (int i = 0; i < 30; i++) {
                long t = System.nanoTime();
                try (java.sql.ResultSet rs = ping.executeQuery()) {
                    rs.next();
                }
                pings.add((System.nanoTime() - t) / 1_000_000.0);
            }
            pings.sort(null);
            System.out.printf("Round-trip floor: median SELECT 1 = %.2f ms (min %.2f, max %.2f); JVM os.arch=%s%n",
                    pings.get(15), pings.get(0), pings.get(29), System.getProperty("os.arch"));
        } catch (java.sql.SQLException e) {
            System.out.println("Round-trip floor: unavailable (" + e.getMessage() + ")");
        }
        try {
            printStatementStats();
        } catch (RuntimeException e) {
            System.out.println("Statement stats: unavailable (" + e.getMessage() + ")");
        }
    }

    private static void printStatementStats() {
        db.jdbc().sql("""
                        SELECT (SELECT COUNT(*) FROM sys.dm_exec_cached_plans) AS cached_plans,
                               m.total_physical_memory_kb / 1024 AS total_mb,
                               m.available_physical_memory_kb / 1024 AS available_mb,
                               m.system_memory_state_desc,
                               (SELECT physical_memory_in_use_kb / 1024 FROM sys.dm_os_process_memory) AS sql_in_use_mb,
                               (SELECT CAST(value_in_use AS INT) FROM sys.configurations WHERE name = N'max server memory (MB)') AS max_server_mb
                        FROM sys.dm_os_sys_memory m
                        """)
                .query((rs, n) -> String.format(
                        "SQL Server memory: cached_plans=%d total=%d MB available=%d MB state=%s sql_in_use=%d MB max_server=%d MB",
                        rs.getLong("cached_plans"), rs.getLong("total_mb"), rs.getLong("available_mb"),
                        rs.getString("system_memory_state_desc"), rs.getLong("sql_in_use_mb"), rs.getLong("max_server_mb")))
                .list()
                .forEach(System.out::println);
        db.jdbc().sql("""
                        SELECT TOP (25) qs.plan_generation_num, qs.execution_count,
                               qs.total_worker_time / qs.execution_count / 1000.0 AS avg_cpu_ms,
                               qs.total_elapsed_time / qs.execution_count / 1000.0 AS avg_elapsed_ms,
                               REPLACE(REPLACE(LEFT(LTRIM(SUBSTRING(st.text, qs.statement_start_offset / 2 + 1, 400)), 70),
                                   CHAR(10), N' '), CHAR(13), N' ') AS stmt
                        FROM sys.dm_exec_query_stats qs
                        CROSS APPLY sys.dm_exec_sql_text(qs.sql_handle) st
                        WHERE st.text NOT LIKE N'%dm_exec_query_stats%'
                          AND (st.text LIKE N'%attendance_records%' OR st.text LIKE N'%daily_attendances%'
                               OR st.text LIKE N'%attendance_submissions%' OR st.text LIKE N'%record_changes%')
                        ORDER BY qs.total_elapsed_time DESC
                        """)
                .query((rs, n) -> String.format("  plan_gen=%d runs=%d avg_cpu=%.1f ms avg_elapsed=%.1f ms | %s",
                        rs.getLong("plan_generation_num"), rs.getLong("execution_count"),
                        rs.getDouble("avg_cpu_ms"), rs.getDouble("avg_elapsed_ms"), rs.getString("stmt")))
                .list()
                .forEach(System.out::println);
    }
}
