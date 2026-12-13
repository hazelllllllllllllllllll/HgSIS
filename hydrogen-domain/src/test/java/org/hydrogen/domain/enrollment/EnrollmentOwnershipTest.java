package org.hydrogen.domain.enrollment;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.hydrogen.core.state.MichiganStateCompliancePack;
import org.hydrogen.db.lock.AppLockService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Hydrogen owns students and enrollments: creating one (with the duplicate warning), editing identity with
 * every change on record, and the enrollment actions (enroll, change, transfer, withdraw) with the FTE rules
 * answered as friendly problems and never as a rolled-back SQL error.
 */
class EnrollmentOwnershipTest {

    private static EnrollmentTestDb db;
    private static StudentService students;
    private static EnrollmentService enrollments;
    private static final LocalDate ENTRY = LocalDate.of(2026, 9, 2);

    @BeforeAll
    static void migrate() throws Exception {
        db = EnrollmentTestDb.create();
        AppLockService locks = new AppLockService();
        MichiganStateCompliancePack pack = new MichiganStateCompliancePack();
        enrollments = new EnrollmentService(pack, locks);
        students = new StudentService(pack, locks, enrollments);
    }

    @AfterAll
    static void close() {
        db.close();
    }

    // ---- create ----------------------------------------------------------------------------------------

    @Test
    void creatingAStudentWritesTheStudentAndTheFirstEnrollmentWithBothOnRecord() {
        CreateStudentResult created = students.create(db.ds, db.staffUser,
                newStudent("Maya", "Quillfeather", LocalDate.of(2012, 3, 4)).stateStudentId("9940281741").build(), false);

        assertThat(created.problems()).isEmpty();
        long id = created.studentId();
        assertThat(db.text("SELECT sis_id FROM dbo.students WHERE id = ?", id)).matches("3[0-9]{6}");
        assertThat(db.text("SELECT state_student_id FROM dbo.students WHERE id = ?", id)).isEqualTo("9940281741");
        // The enrollment is open, primary, home, full time, in the current year, and the student row mirrors it.
        assertThat(db.row("SELECT is_primary, enrollment_role, fte, school_year_id, grade_level "
                + "FROM dbo.enrollments WHERE student_id = ? AND end_date IS NULL", id))
                .isEqualTo("1/home/1.00/" + db.schoolYearId + "/09");
        assertThat(db.row("SELECT school_id, grade_level, status FROM dbo.students WHERE id = ?", id))
                .isEqualTo(db.schoolA + "/09/active");
        // Both inserts are in record_changes, by the signed-in user.
        assertThat(db.count("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'students' AND record_id = ? "
                + "AND operation = 'INSERT' AND actor_user_id = ?", id, db.staffUser)).isGreaterThan(3);
        assertThat(db.count("SELECT COUNT(*) FROM dbo.record_changes rc JOIN dbo.enrollments e ON e.id = rc.record_id "
                + "WHERE rc.table_name = N'enrollments' AND e.student_id = ? AND rc.actor_user_id = ?", id, db.staffUser))
                .isGreaterThan(3);
    }

    @Test
    void sisIdsAreAssignedInSequenceAndATypedOneIsKept() {
        long first = students.create(db.ds, db.staffUser, newStudent("Seq", "One", LocalDate.of(2010, 1, 1)).build(), false).studentId();
        long second = students.create(db.ds, db.staffUser, newStudent("Seq", "Two", LocalDate.of(2010, 1, 2)).build(), false).studentId();
        long typed = students.create(db.ds, db.staffUser,
                newStudent("Seq", "Typed", LocalDate.of(2010, 1, 3)).sisId("LOCAL-77").build(), false).studentId();

        long a = Long.parseLong(db.text("SELECT sis_id FROM dbo.students WHERE id = ?", first));
        long b = Long.parseLong(db.text("SELECT sis_id FROM dbo.students WHERE id = ?", second));
        assertThat(b).isEqualTo(a + 1);
        assertThat(db.text("SELECT sis_id FROM dbo.students WHERE id = ?", typed)).isEqualTo("LOCAL-77");

        CreateStudentResult taken = students.create(db.ds, db.staffUser,
                newStudent("Seq", "Clash", LocalDate.of(2010, 1, 4)).sisId("local-77").build(), false);
        assertThat(taken.studentId()).isNull();
        assertThat(taken.problems()).extracting(Problem::field).contains("sisId");
    }

    @Test
    void aPossibleDuplicateIsWarnedAboutAndNothingIsWrittenUntilTheUserConfirms() {
        long original = students.create(db.ds, db.staffUser,
                newStudent("José", "García", LocalDate.of(2013, 5, 6)).stateStudentId("1234500001").build(), false).studentId();
        long before = db.count("SELECT COUNT(*) FROM dbo.students");

        // No accents, same date of birth, same first initial: a likely duplicate, found ignoring case and accents.
        CreateStudentResult warned = students.create(db.ds, db.staffUser,
                newStudent("jose", "GARCIA", LocalDate.of(2013, 5, 6)).build(), false);
        assertThat(warned.studentId()).isNull();
        assertThat(warned.problems()).isEmpty();
        assertThat(warned.duplicates()).hasSize(1);
        assertThat(warned.duplicates().get(0).studentId()).isEqualTo(original);
        assertThat(warned.duplicates().get(0).reason()).contains("birth date");
        assertThat(db.count("SELECT COUNT(*) FROM dbo.students")).isEqualTo(before);

        // The same state student ID is a duplicate whatever the name.
        CreateStudentResult sameId = students.create(db.ds, db.staffUser,
                newStudent("Someone", "Else", LocalDate.of(2001, 1, 1)).stateStudentId("1234500001").build(), false);
        assertThat(sameId.duplicates()).extracting(DuplicateCandidate::studentId).containsExactly(original);

        // Confirmed as a different student, it is created.
        CreateStudentResult confirmed = students.create(db.ds, db.staffUser,
                newStudent("jose", "GARCIA", LocalDate.of(2013, 5, 6)).build(), true);
        assertThat(confirmed.problems()).isEmpty();
        assertThat(confirmed.studentId()).isNotNull().isNotEqualTo(original);
    }

    @Test
    void aDifferentFirstInitialOrBirthDateIsNotADuplicate() {
        students.create(db.ds, db.staffUser, newStudent("Pat", "Lindqvist", LocalDate.of(2011, 2, 2)).build(), false);

        assertThat(students.findDuplicates(db.ds, "Quinn", "Lindqvist", LocalDate.of(2011, 2, 2), null, null)).isEmpty();
        assertThat(students.findDuplicates(db.ds, "Pat", "Lindqvist", LocalDate.of(2011, 2, 3), null, null)).isEmpty();
        assertThat(students.findDuplicates(db.ds, "Pat", "Lindqvist", LocalDate.of(2011, 2, 2), null, null)).hasSize(1);
    }

    @Test
    void stateRulesAreCheckedBeforeAnythingIsWritten() {
        long before = db.count("SELECT COUNT(*) FROM dbo.students");

        CreateStudentResult badId = students.create(db.ds, db.staffUser,
                newStudent("Bad", "Identifier", LocalDate.of(2012, 1, 1)).stateStudentId("12345").build(), false);
        CreateStudentResult badField = students.create(db.ds, db.staffUser,
                newStudent("Bad", "Field", LocalDate.of(2012, 1, 1)).stateFields(Map.of("not_a_field", true)).build(), false);
        CreateStudentResult badEntry = students.create(db.ds, db.staffUser,
                newStudent("Bad", "Entry", LocalDate.of(2012, 1, 1)).entryCode("9").build(), false);
        CreateStudentResult noName = students.create(db.ds, db.staffUser,
                newStudent(" ", "", LocalDate.of(2012, 1, 1)).build(), false);

        assertThat(badId.problems()).extracting(Problem::field).containsExactly("stateStudentId");
        assertThat(badField.problems()).extracting(Problem::field).contains("stateFields.not_a_field");
        assertThat(badEntry.problems()).extracting(Problem::field).contains("entryCode");
        assertThat(noName.problems()).extracting(Problem::field).contains("firstName", "lastName");
        assertThat(db.count("SELECT COUNT(*) FROM dbo.students")).isEqualTo(before);
    }

    // ---- edit identity ------------------------------------------------------------------------------------

    @Test
    void everyIdentityEditIsOnRecordWithOldAndNewValueAndWhoMadeIt() throws Exception {
        long id = students.create(db.ds, db.staffUser,
                newStudent("Edit", "Target", LocalDate.of(2012, 4, 4)).build(), false).studentId();

        StudentEdit edit = StudentEdit.of(students.find(db.ds, id).orElseThrow())
                .lastName("target") // a change of case only
                .middleName("Jo")
                .gender("F")
                .stateStudentId("5550001111")
                .build();
        ServiceResult<Void> result = students.update(db.ds, db.otherStaffUser, id, edit);

        assertThat(result.problems()).isEmpty();
        assertThat(db.pairs("SELECT column_name, CONCAT(COALESCE(old_value, N'-'), '>', COALESCE(new_value, N'-')) "
                + "FROM dbo.record_changes WHERE table_name = N'students' AND record_id = ? AND operation = 'UPDATE' "
                + "AND actor_user_id = ? ORDER BY column_name", id, db.otherStaffUser))
                .containsExactly("gender|->F", "last_name|Target>target", "middle_name|->Jo", "state_student_id|->5550001111");
    }

    @Test
    void anIdentityEditThatBreaksARuleChangesNothing() {
        long a = students.create(db.ds, db.staffUser, newStudent("Clash", "A", LocalDate.of(2012, 4, 4)).stateStudentId("7770000001").build(), false).studentId();
        long b = students.create(db.ds, db.staffUser, newStudent("Clash", "B", LocalDate.of(2012, 4, 5)).build(), false).studentId();

        ServiceResult<Void> reused = students.update(db.ds, db.staffUser, b,
                StudentEdit.of(students.find(db.ds, b).orElseThrow()).stateStudentId("7770000001").build());
        ServiceResult<Void> malformed = students.update(db.ds, db.staffUser, b,
                StudentEdit.of(students.find(db.ds, b).orElseThrow()).stateStudentId("abc").build());
        ServiceResult<Void> missing = students.update(db.ds, db.staffUser, 987654321L,
                StudentEdit.of(students.find(db.ds, b).orElseThrow()).build());

        assertThat(reused.problems()).extracting(Problem::field).containsExactly("stateStudentId");
        assertThat(malformed.problems()).extracting(Problem::field).containsExactly("stateStudentId");
        assertThat(missing.problems()).isNotEmpty();
        assertThat(db.text("SELECT state_student_id FROM dbo.students WHERE id = ?", b)).isNull();
        assertThat(a).isNotEqualTo(b);
    }

    // ---- enrollment FTE and primary ----------------------------------------------------------------------

    @Test
    void anEnrollmentThatWouldPassFullTimeIsAProblemNotARolledBackSqlError() {
        long id = students.create(db.ds, db.staffUser, newStudent("Fte", "Full", LocalDate.of(2012, 1, 1)).build(), false).studentId();

        ServiceResult<Long> over = enrollments.enroll(db.ds, db.staffUser, id,
                EnrollmentRequest.at(db.schoolB, "09", ENTRY).fte("0.60").build());

        assertThat(over.ok()).isFalse();
        assertThat(over.problems()).extracting(Problem::field).containsExactly("fte");
        assertThat(over.problems().get(0).message()).contains("1.60").contains("1.00");
        assertThat(db.count("SELECT COUNT(*) FROM dbo.enrollments WHERE student_id = ?", id)).isEqualTo(1);
    }

    @Test
    void splitTimeAddsUpAndTheSecondRowIsNotPrimaryByDefault() throws Exception {
        long id = db.bareStudent("SPLIT-1", "Split", "Time");
        ServiceResult<Long> first = enrollments.enroll(db.ds, db.staffUser, id,
                EnrollmentRequest.at(db.schoolA, "11", ENTRY).fte("0.60").build());
        ServiceResult<Long> second = enrollments.enroll(db.ds, db.staffUser, id,
                EnrollmentRequest.at(db.schoolB, "11", ENTRY).fte("0.40").role("center_program").build());
        ServiceResult<Long> third = enrollments.enroll(db.ds, db.staffUser, id,
                EnrollmentRequest.at(db.schoolB, "11", ENTRY).fte("0.01").build());

        assertThat(first.ok()).isTrue();
        assertThat(second.ok()).isTrue();
        assertThat(third.ok()).isFalse();
        assertThat(db.pairs("SELECT id, is_primary FROM dbo.enrollments WHERE student_id = ? ORDER BY id", id))
                .containsExactly(first.value() + "|1", second.value() + "|0");
    }

    @Test
    void askingForASecondOpenPrimaryIsAProblem() {
        long id = db.bareStudent("PRIM-1", "Prim", "Ary");
        enrollments.enroll(db.ds, db.staffUser, id, EnrollmentRequest.at(db.schoolA, "10", ENTRY).fte("0.50").build());

        ServiceResult<Long> second = enrollments.enroll(db.ds, db.staffUser, id,
                EnrollmentRequest.at(db.schoolB, "10", ENTRY).fte("0.50").primary(true).build());

        assertThat(second.ok()).isFalse();
        assertThat(second.problems()).extracting(Problem::field).containsExactly("primary");
    }

    @Test
    void nonpublicSharedTimeIsCappedAtThreeQuarters() {
        long id = db.bareStudent("NONPUB-1", "Non", "Public");

        ServiceResult<Long> tooMuch = enrollments.enroll(db.ds, db.staffUser, id,
                EnrollmentRequest.at(db.schoolA, "08", ENTRY).fte("0.80").role("nonpublic_shared_time").build());
        ServiceResult<Long> fine = enrollments.enroll(db.ds, db.staffUser, id,
                EnrollmentRequest.at(db.schoolA, "08", ENTRY).fte("0.75").role("nonpublic_shared_time").build());

        assertThat(tooMuch.problems()).extracting(Problem::field).containsExactly("fte");
        assertThat(tooMuch.problems().get(0).message()).contains("0.75");
        assertThat(fine.ok()).isTrue();
    }

    @Test
    void anUnknownRoleOrCodeOrSchoolIsRefusedWithAProblemEachWay() {
        long id = db.bareStudent("BAD-ENR", "Bad", "Enrol");

        ServiceResult<Long> role = enrollments.enroll(db.ds, db.staffUser, id,
                EnrollmentRequest.at(db.schoolA, "08", ENTRY).role("homeroom").build());
        ServiceResult<Long> school = enrollments.enroll(db.ds, db.staffUser, id,
                EnrollmentRequest.at(424242L, "08", ENTRY).build());
        ServiceResult<Long> residency = enrollments.enroll(db.ds, db.staffUser, id,
                EnrollmentRequest.at(db.schoolA, "08", ENTRY).stateFields(Map.of("residency_code", "7")).build());
        ServiceResult<Long> noStudent = enrollments.enroll(db.ds, db.staffUser, 123456789L,
                EnrollmentRequest.at(db.schoolA, "08", ENTRY).build());

        assertThat(role.problems()).extracting(Problem::field).containsExactly("role");
        assertThat(school.problems()).extracting(Problem::field).containsExactly("schoolId");
        assertThat(residency.problems()).extracting(Problem::field).containsExactly("stateFields.residency_code");
        assertThat(noStudent.ok()).isFalse();
        assertThat(db.count("SELECT COUNT(*) FROM dbo.enrollments WHERE student_id = ?", id)).isZero();
    }

    @Test
    void changingGradeFteAndRoleIsOnRecordAndTheOwnRowIsNotCountedAgainstItself() throws Exception {
        long id = students.create(db.ds, db.staffUser, newStudent("Change", "Grade", LocalDate.of(2012, 1, 1)).build(), false).studentId();
        long enrollmentId = openEnrollmentId(id);

        // Full time stays full time: the row's own 1.00 must not be added to the new 1.00.
        ServiceResult<Void> same = enrollments.update(db.ds, db.otherStaffUser, enrollmentId,
                EnrollmentChange.of(enrollments.find(db.ds, enrollmentId).orElseThrow()).gradeLevel("10").build());
        ServiceResult<Void> half = enrollments.update(db.ds, db.otherStaffUser, enrollmentId,
                EnrollmentChange.of(enrollments.find(db.ds, enrollmentId).orElseThrow()).fte("0.50").build());
        ServiceResult<Void> badRole = enrollments.update(db.ds, db.otherStaffUser, enrollmentId,
                EnrollmentChange.of(enrollments.find(db.ds, enrollmentId).orElseThrow()).role("nonpublic_shared_time").fte("0.80").build());

        assertThat(same.problems()).isEmpty();
        assertThat(half.problems()).isEmpty();
        assertThat(badRole.problems()).extracting(Problem::field).containsExactly("fte");
        assertThat(db.row("SELECT grade_level, fte FROM dbo.enrollments WHERE id = ?", enrollmentId)).isEqualTo("10/0.50");
        assertThat(db.text("SELECT grade_level FROM dbo.students WHERE id = ?", id)).isEqualTo("10");
        assertThat(db.pairs("SELECT column_name, CONCAT(old_value, '>', new_value) FROM dbo.record_changes "
                + "WHERE table_name = N'enrollments' AND record_id = ? AND operation = 'UPDATE' AND actor_user_id = ? "
                + "ORDER BY id", enrollmentId, db.otherStaffUser))
                .contains("grade_level|09>10", "fte|1.00>0.50");
    }

    // ---- transfer and withdraw ----------------------------------------------------------------------------

    @Test
    void aTransferClosesTheOldRowOpensTheNewOneAndMovesTheStudentRecord() {
        long id = students.create(db.ds, db.staffUser, newStudent("Trans", "Fer", LocalDate.of(2012, 1, 1)).build(), false).studentId();
        long oldEnrollment = openEnrollmentId(id);
        LocalDate date = LocalDate.of(2026, 10, 15);

        ServiceResult<Long> moved = enrollments.transfer(db.ds, db.staffUser, oldEnrollment,
                new TransferRequest(db.schoolB, date, "08", "01"));

        assertThat(moved.problems()).isEmpty();
        assertThat(db.row("SELECT end_date, exit_code, status FROM dbo.enrollments WHERE id = ?", oldEnrollment))
                .isEqualTo("2026-10-15/08/transferred");
        assertThat(db.row("SELECT school_id, start_date, entry_code, is_primary, fte, grade_level, status "
                + "FROM dbo.enrollments WHERE id = ?", moved.value()))
                .isEqualTo(db.schoolB + "/2026-10-15/01/1/1.00/09/active");
        assertThat(db.count("SELECT COUNT(*) FROM dbo.enrollments WHERE student_id = ? AND end_date IS NULL", id)).isEqualTo(1);
        assertThat(db.row("SELECT school_id, status FROM dbo.students WHERE id = ?", id)).isEqualTo(db.schoolB + "/active");
    }

    @Test
    void aTransferNeedsAnExitCodeADifferentSchoolAndADateNotBeforeTheEntry() {
        long id = students.create(db.ds, db.staffUser, newStudent("Trans", "Bad", LocalDate.of(2012, 1, 1)).build(), false).studentId();
        long enrollmentId = openEnrollmentId(id);

        assertThat(enrollments.transfer(db.ds, db.staffUser, enrollmentId, new TransferRequest(db.schoolB, ENTRY, null, null)).problems())
                .extracting(Problem::field).contains("exitCode");
        assertThat(enrollments.transfer(db.ds, db.staffUser, enrollmentId, new TransferRequest(db.schoolB, ENTRY, "99", null)).problems())
                .extracting(Problem::field).contains("exitCode");
        assertThat(enrollments.transfer(db.ds, db.staffUser, enrollmentId, new TransferRequest(db.schoolA, ENTRY, "08", null)).problems())
                .extracting(Problem::field).contains("schoolId");
        assertThat(enrollments.transfer(db.ds, db.staffUser, enrollmentId, new TransferRequest(db.schoolB, ENTRY.minusDays(1), "08", null)).problems())
                .extracting(Problem::field).contains("date");
        assertThat(db.count("SELECT COUNT(*) FROM dbo.enrollments WHERE student_id = ?", id)).isEqualTo(1);
        assertThat(db.text("SELECT CAST(end_date AS NVARCHAR(10)) FROM dbo.enrollments WHERE id = ?", enrollmentId)).isNull();
    }

    @Test
    void withdrawingEndsTheEnrollmentWithAnExitCodeAndNeverDeletesTheStudent() {
        long id = students.create(db.ds, db.staffUser, newStudent("With", "Drawn", LocalDate.of(2012, 1, 1)).build(), false).studentId();
        long enrollmentId = openEnrollmentId(id);

        assertThat(enrollments.withdraw(db.ds, db.staffUser, enrollmentId, new WithdrawRequest(LocalDate.of(2026, 11, 2), "zz")).problems())
                .extracting(Problem::field).containsExactly("exitCode");

        ServiceResult<Void> done = enrollments.withdraw(db.ds, db.staffUser, enrollmentId, new WithdrawRequest(LocalDate.of(2026, 11, 2), "08"));

        assertThat(done.problems()).isEmpty();
        assertThat(db.row("SELECT end_date, exit_code, status FROM dbo.enrollments WHERE id = ?", enrollmentId))
                .isEqualTo("2026-11-02/08/withdrawn");
        assertThat(db.text("SELECT status FROM dbo.students WHERE id = ?", id)).isEqualTo("withdrawn");
        assertThat(db.count("SELECT COUNT(*) FROM dbo.students WHERE id = ?", id)).isEqualTo(1);
        // It is on record, and a second withdrawal of a closed enrollment is a problem.
        assertThat(db.count("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'enrollments' AND record_id = ? "
                + "AND column_name = N'exit_code' AND new_value = N'08' AND actor_user_id = ?", enrollmentId, db.staffUser)).isEqualTo(1);
        assertThat(enrollments.withdraw(db.ds, db.staffUser, enrollmentId, new WithdrawRequest(LocalDate.of(2026, 11, 3), "08")).ok()).isFalse();

        // The student can come back: a new enrollment makes the record active again.
        ServiceResult<Long> back = enrollments.enroll(db.ds, db.staffUser, id, EnrollmentRequest.at(db.schoolB, "09", LocalDate.of(2027, 1, 5)).build());
        assertThat(back.problems()).isEmpty();
        assertThat(db.row("SELECT school_id, status FROM dbo.students WHERE id = ?", id)).isEqualTo(db.schoolB + "/active");
    }

    @Test
    void withdrawingOneOfTwoSplitEnrollmentsKeepsTheStudentActive() {
        long id = db.bareStudent("SPLIT-2", "Half", "Out");
        long a = enrollments.enroll(db.ds, db.staffUser, id, EnrollmentRequest.at(db.schoolA, "11", ENTRY).fte("0.50").build()).value();
        enrollments.enroll(db.ds, db.staffUser, id, EnrollmentRequest.at(db.schoolB, "11", ENTRY).fte("0.50").build());

        assertThat(enrollments.withdraw(db.ds, db.staffUser, a, new WithdrawRequest(LocalDate.of(2026, 10, 1), "08")).problems()).isEmpty();

        assertThat(db.text("SELECT status FROM dbo.students WHERE id = ?", id)).isEqualTo("active");
        assertThat(db.text("SELECT school_id FROM dbo.students WHERE id = ?", id)).isEqualTo(String.valueOf(db.schoolB));
    }

    // ---- serialisation ---------------------------------------------------------------------------------------

    @Test
    void twoStaffEnrollingTheSameStudentAtTheSameMomentCannotBothPassTheFteLimit() throws Exception {
        for (int round = 0; round < 3; round++) {
            long id = db.bareStudent("RACE-" + round, "Race", "Round" + round);
            int contenders = 4;
            ExecutorService pool = Executors.newFixedThreadPool(contenders);
            CountDownLatch ready = new CountDownLatch(contenders);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<ServiceResult<Long>>> results = new ArrayList<>();
            for (int i = 0; i < contenders; i++) {
                long school = i % 2 == 0 ? db.schoolA : db.schoolB;
                results.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return enrollments.enroll(db.ds, db.staffUser, id,
                            EnrollmentRequest.at(school, "10", ENTRY).fte("0.60").primary(false).build());
                }));
            }
            ready.await();
            go.countDown();

            int accepted = 0;
            for (Future<ServiceResult<Long>> result : results) {
                ServiceResult<Long> outcome = result.get(60, TimeUnit.SECONDS); // no exception: the loser gets a problem
                if (outcome.ok()) {
                    accepted++;
                } else {
                    assertThat(outcome.problems()).extracting(Problem::field).containsExactly("fte");
                }
            }
            pool.shutdown();
            assertThat(accepted).as("round %d", round).isEqualTo(1);
            assertThat(db.text("SELECT CAST(SUM(fte) AS NVARCHAR(10)) FROM dbo.enrollments WHERE student_id = ? AND end_date IS NULL", id))
                    .isEqualTo("0.60");
        }
    }

    // ---- helpers -----------------------------------------------------------------------------------------------

    private static long openEnrollmentId(long studentId) {
        return db.count("SELECT id FROM dbo.enrollments WHERE student_id = ? AND end_date IS NULL", studentId);
    }

    private static NewStudent.Builder newStudent(String first, String last, LocalDate born) {
        return NewStudent.builder(first, last, born).school(db.schoolA).grade("09").entry(ENTRY);
    }
}
