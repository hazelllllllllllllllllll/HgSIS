package org.hydrogen.domain.enrollment;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import org.hydrogen.core.state.MichiganStateCompliancePack;
import org.hydrogen.db.lock.AppLockService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The one-way Edlink import: it brings a normalised roster in once, can be run again without duplicating
 * anything, never overwrites what staff have changed, and leaves every imported record freely editable.
 */
class EdlinkOneWayImporterTest {

    private static final String ROSTER = """
            {
              "schools": [
                {"id": "sch-1", "name": "Imported High", "state_school_code": "01234"}
              ],
              "students": [
                {"id": "stu-1", "sis_id": "1001", "first_name": "Ada", "last_name": "Lovelace",
                 "birth_date": "2012-05-05", "gender": "F", "state_student_id": "1234567890",
                 "grade": "07", "school_id": "sch-1"},
                {"id": "stu-2", "sis_id": "1002", "first_name": "Grace", "middle_name": "B", "last_name": "Hopper",
                 "birth_date": "2011-12-09", "grade": "08", "school_id": "sch-1",
                 "enrollments": [
                   {"id": "enr-2a", "school_id": "sch-1", "grade": "08", "start_date": "2026-08-25", "fte": 0.5},
                   {"id": "enr-2b", "school_id": "sch-1", "grade": "08", "start_date": "2026-08-25", "fte": 0.5}
                 ]}
              ]
            }
            """;

    private static EnrollmentTestDb db;
    private static EnrollmentService enrollments;
    private static StudentService students;
    private static EdlinkOneWayImporter importer;

    /** A fresh district for every test: each one starts from "nothing imported yet". */
    @BeforeEach
    void migrate() throws Exception {
        db = EnrollmentTestDb.create();
        AppLockService locks = new AppLockService();
        MichiganStateCompliancePack pack = new MichiganStateCompliancePack();
        enrollments = new EnrollmentService(pack, locks);
        students = new StudentService(pack, locks, enrollments);
        importer = new EdlinkOneWayImporter(pack, locks, enrollments);
    }

    @AfterEach
    void close() {
        db.close();
    }

    @Test
    void importingARosterCreatesSchoolsStudentsAndEnrollmentsAndRecordsTheRun() {
        ImportResult result = importer.importRoster(db.ds, db.staffUser, ROSTER);

        assertThat(result.status()).isEqualTo("succeeded");
        assertThat(result.errors()).isEmpty();
        assertThat(result.schoolsCreated()).isEqualTo(1);
        assertThat(result.studentsCreated()).isEqualTo(2);
        assertThat(result.enrollmentsCreated()).isEqualTo(3);
        assertThat(db.row("SELECT name, state_school_code FROM dbo.schools WHERE edlink_id = N'sch-1'")).isEqualTo("Imported High/01234");
        assertThat(db.row("SELECT first_name, last_name, birth_date, state_student_id, sis_id FROM dbo.students WHERE edlink_id = N'stu-1'"))
                .isEqualTo("Ada/Lovelace/2012-05-05/1234567890/1001");
        // A student with no enrollment list gets one from the grade and school; the split one keeps its two.
        assertThat(db.count("SELECT COUNT(*) FROM dbo.enrollments e JOIN dbo.students s ON s.id = e.student_id WHERE s.edlink_id = N'stu-1' AND e.end_date IS NULL")).isEqualTo(1);
        assertThat(db.text("SELECT CAST(SUM(e.fte) AS NVARCHAR(10)) FROM dbo.enrollments e JOIN dbo.students s ON s.id = e.student_id WHERE s.edlink_id = N'stu-2'")).isEqualTo("1.00");
        assertThat(db.count("SELECT COUNT(*) FROM dbo.enrollments e JOIN dbo.students s ON s.id = e.student_id WHERE s.edlink_id = N'stu-2' AND e.is_primary = 1")).isEqualTo(1);
        assertThat(db.row("SELECT status, triggered_by_user_id FROM dbo.edlink_import_runs WHERE id = ?", result.runId()))
                .isEqualTo("succeeded/" + db.staffUser);
        assertThat(db.text("SELECT JSON_VALUE(stats_json, '$.studentsCreated') FROM dbo.edlink_import_runs WHERE id = ?", result.runId())).isEqualTo("2");
    }

    @Test
    void importingTheSameRosterAgainChangesNothing() {
        importer.importRoster(db.ds, db.staffUser, ROSTER);
        long studentsBefore = db.count("SELECT COUNT(*) FROM dbo.students");
        long enrollmentsBefore = db.count("SELECT COUNT(*) FROM dbo.enrollments");
        long changesBefore = db.count("SELECT COUNT(*) FROM dbo.record_changes");

        ImportResult again = importer.importRoster(db.ds, db.staffUser, ROSTER);

        assertThat(again.status()).isEqualTo("succeeded");
        assertThat(again.studentsCreated()).isZero();
        assertThat(again.enrollmentsCreated()).isZero();
        assertThat(again.schoolsCreated()).isZero();
        assertThat(again.skipped()).isGreaterThanOrEqualTo(2);
        assertThat(db.count("SELECT COUNT(*) FROM dbo.students")).isEqualTo(studentsBefore);
        assertThat(db.count("SELECT COUNT(*) FROM dbo.enrollments")).isEqualTo(enrollmentsBefore);
        assertThat(db.count("SELECT COUNT(*) FROM dbo.record_changes")).isEqualTo(changesBefore);
    }

    @Test
    void anImportedRecordIsFreelyEditableAndALaterImportNeverOverwritesTheEdit() {
        importer.importRoster(db.ds, db.staffUser, ROSTER);
        long ada = db.count("SELECT id FROM dbo.students WHERE edlink_id = N'stu-1'");

        // No lock after the import: identity, enrollment and guardians all take staff edits.
        ServiceResult<Void> renamed = students.update(db.ds, db.otherStaffUser, ada,
                StudentEdit.of(students.find(db.ds, ada).orElseThrow()).lastName("King").build());
        long enrollmentId = db.count("SELECT id FROM dbo.enrollments WHERE student_id = ?", ada);
        ServiceResult<Void> regraded = enrollments.update(db.ds, db.otherStaffUser, enrollmentId,
                EnrollmentChange.of(enrollments.find(db.ds, enrollmentId).orElseThrow()).gradeLevel("08").build());
        assertThat(renamed.problems()).isEmpty();
        assertThat(regraded.problems()).isEmpty();

        ImportResult again = importer.importRoster(db.ds, db.staffUser, ROSTER);

        assertThat(again.status()).isEqualTo("succeeded");
        assertThat(db.text("SELECT last_name FROM dbo.students WHERE id = ?", ada)).isEqualTo("King");
        assertThat(db.text("SELECT grade_level FROM dbo.enrollments WHERE id = ?", enrollmentId)).isEqualTo("08");
    }

    @Test
    void aRosterThatAddsNewPeopleAddsOnlyThem() {
        importer.importRoster(db.ds, db.staffUser, ROSTER);
        String bigger = ROSTER.replace("""
                  ]
                }
                """, """
                  ,{"id": "stu-3", "sis_id": "1003", "first_name": "Alan", "last_name": "Turing", "grade": "09", "school_id": "sch-1"}
                  ]
                }
                """);

        ImportResult result = importer.importRoster(db.ds, db.staffUser, bigger);

        assertThat(result.studentsCreated()).isEqualTo(1);
        assertThat(result.enrollmentsCreated()).isEqualTo(1);
        assertThat(db.count("SELECT COUNT(*) FROM dbo.students WHERE edlink_id = N'stu-3'")).isEqualTo(1);
    }

    @Test
    void aBadRowIsReportedAndSkippedWithoutBlockingTheGoodOnes() {
        String roster = """
                {"schools": [{"id": "sch-x", "name": "Row Test School"}],
                 "students": [
                   {"id": "bad-1", "sis_id": "7001", "first_name": "No", "last_name": "State", "state_student_id": "123", "grade": "07", "school_id": "sch-x"},
                   {"id": "bad-2", "sis_id": "7002", "first_name": "Over", "last_name": "Time", "grade": "07", "school_id": "sch-x",
                    "enrollments": [
                      {"id": "bad-2a", "school_id": "sch-x", "grade": "07", "start_date": "2026-08-25", "fte": 0.8},
                      {"id": "bad-2b", "school_id": "sch-x", "grade": "07", "start_date": "2026-08-25", "fte": 0.8}
                    ]},
                   {"id": "bad-3", "sis_id": "7003", "first_name": "Good", "last_name": "Student", "grade": "07", "school_id": "sch-x"}
                 ]}
                """;

        ImportResult result = importer.importRoster(db.ds, db.staffUser, roster);

        assertThat(result.status()).isEqualTo("succeeded");
        assertThat(result.errors()).hasSize(2);
        assertThat(result.errors().get(0)).contains("bad-1");
        assertThat(result.errors().get(1)).contains("bad-2a".substring(0, 5)).contains("FTE");
        assertThat(db.count("SELECT COUNT(*) FROM dbo.students WHERE edlink_id = N'bad-1'")).isZero(); // refused whole
        assertThat(db.count("SELECT COUNT(*) FROM dbo.students WHERE edlink_id = N'bad-3'")).isEqualTo(1);
        // The student with one rejected enrollment keeps the one that fit and the run says what was left out.
        assertThat(db.count("SELECT COUNT(*) FROM dbo.enrollments e JOIN dbo.students s ON s.id = e.student_id WHERE s.edlink_id = N'bad-2'")).isEqualTo(1);
    }

    @Test
    void aRunThatFailsIsClosedAsFailedSoTheNextRunIsNotBlocked() {
        ImportResult broken = importer.importRoster(db.ds, db.staffUser, "{ this is not json");

        assertThat(broken.status()).isEqualTo("failed");
        assertThat(broken.errors()).isNotEmpty();
        assertThat(db.count("SELECT COUNT(*) FROM dbo.edlink_import_runs WHERE status = N'running'")).isZero();
        assertThat(db.text("SELECT status FROM dbo.edlink_import_runs WHERE id = ?", broken.runId())).isEqualTo("failed");
        assertThat(db.text("SELECT error_message FROM dbo.edlink_import_runs WHERE id = ?", broken.runId())).isNotBlank();

        ImportResult next = importer.importRoster(db.ds, db.staffUser, """
                {"schools": [{"id": "sch-after", "name": "After School"}], "students": []}
                """);
        assertThat(next.status()).isEqualTo("succeeded");
    }

    @Test
    void whileOneRunIsInProgressAnotherIsRefusedNotQueued() {
        db.jdbc().sql("INSERT INTO dbo.edlink_import_runs (status) VALUES (N'running')").update();
        try {
            ImportResult refused = importer.importRoster(db.ds, db.staffUser, ROSTER);

            assertThat(refused.status()).isEqualTo("refused");
            assertThat(refused.errors()).anyMatch(e -> e.toLowerCase().contains("already running"));
        } finally {
            db.jdbc().sql("UPDATE dbo.edlink_import_runs SET status = N'cancelled', finished_at = SYSUTCDATETIME() WHERE status = N'running'").update();
        }
    }

    @Test
    void importedChangesAreOnRecordWithoutAnActorWhenNobodyTriggeredTheRun() {
        importer.importRoster(db.ds, null, """
                {"schools": [{"id": "sch-sys", "name": "System School"}],
                 "students": [{"id": "sys-1", "sis_id": "9001", "first_name": "Sys", "last_name": "Tem", "grade": "05", "school_id": "sch-sys",
                               "birth_date": "2014-02-02"}]}
                """);
        long id = db.count("SELECT id FROM dbo.students WHERE edlink_id = N'sys-1'");

        assertThat(db.count("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'students' AND record_id = ? AND actor_user_id IS NULL", id)).isGreaterThan(0);
        assertThat(LocalDate.parse(db.text("SELECT CAST(birth_date AS NVARCHAR(10)) FROM dbo.students WHERE id = ?", id))).isEqualTo(LocalDate.of(2014, 2, 2));
    }
}
