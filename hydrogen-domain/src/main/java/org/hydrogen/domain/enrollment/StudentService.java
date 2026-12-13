package org.hydrogen.domain.enrollment;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.state.StateCompliancePack;
import org.hydrogen.core.state.StateFieldViolation;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Creates students and edits who they are. Hydrogen owns these records: names, birth date, the district's
 * student number and the state's identifier are all editable, and every change is in
 * {@code dbo.record_changes} with the person who made it (the writes run in
 * {@link org.hydrogen.db.audit.ActorContextConnection}).
 *
 * <p>The state's own rules (the format of the state student ID, the keys of the state fields) come from the
 * {@link StateCompliancePack}; this class never names a state.
 *
 * <p><b>Duplicates.</b> Creating a student first looks for someone who may already be on file: the same state
 * student ID, or the same birth date with the same last name and first initial, ignoring case and accents.
 * A possible duplicate is returned for the user to look at, and nothing is written until they confirm. All
 * creations run under one application lock, so two people entering the same student at once cannot both
 * pass the check, and the next student number is never handed out twice.
 */
public final class StudentService {

    /** The first student number Hydrogen assigns: seven digits, from the 3 series. */
    static final long FIRST_ASSIGNED_SIS_ID = 3_000_000L;

    private static final int LOCK_SECONDS = 10;
    private static final int MAX_NAME = 100;

    private final StateCompliancePack pack;
    private final AppLockService locks;
    private final EnrollmentService enrollments;

    public StudentService(StateCompliancePack pack, AppLockService locks, EnrollmentService enrollments) {
        this.pack = Objects.requireNonNull(pack, "pack");
        this.locks = Objects.requireNonNull(locks, "locks");
        this.enrollments = Objects.requireNonNull(enrollments, "enrollments");
    }

    private static final String SELECT = """
            SELECT s.id, s.sis_id, s.state_student_id, s.first_name, s.middle_name, s.last_name, s.generation_code,
                   s.preferred_first_name, s.birth_date, s.gender, s.multiple_birth_order, s.graduation_cohort_year,
                   s.grade_level, s.status, s.school_id, sc.name AS school_name, s.state_fields_json, s.edlink_id
            FROM dbo.students s
            JOIN dbo.schools sc ON sc.id = s.school_id
            """;

    public Optional<Student> find(DataSource ds, long id) {
        return find(JdbcClient.create(ds), id);
    }

    private Optional<Student> find(JdbcClient jdbc, long id) {
        return jdbc.sql(SELECT + " WHERE s.id = ?").param(id).query(StudentService::map).optional();
    }

    // ---- create ---------------------------------------------------------------------------------------

    /**
     * Creates the student and the first enrollment in one transaction.
     *
     * @param confirmedNotDuplicate true when the user has seen the possible duplicates and said this is a
     *     different student
     * @return the new ids; or the problems (nothing written); or the possible duplicates (nothing written)
     */
    public CreateStudentResult create(DataSource ds, long actor, NewStudent student, boolean confirmedNotDuplicate) {
        return create(ds, actor, student, confirmedNotDuplicate, ScopeFilter.UNRESTRICTED);
    }

    /**
     * Creates the student and the first enrollment in one transaction, limiting any returned duplicate
     * candidates to students visible under {@code scope}.
     */
    public CreateStudentResult create(
            DataSource ds, long actor, NewStudent student, boolean confirmedNotDuplicate, ScopeFilter scope) {
        Objects.requireNonNull(student, "student");
        Objects.requireNonNull(scope, "scope");
        try {
            return locks.withTransactionLock(ds, "student:create", LOCK_SECONDS,
                    jdbc -> createLocked(ds, jdbc, actor, student, confirmedNotDuplicate, scope));
        } catch (Rejected rejected) {
            return CreateStudentResult.refused(rejected.problems);
        } catch (RuntimeException e) {
            Problem problem = Db.asProblem(e);
            if (problem == null) {
                throw e;
            }
            return CreateStudentResult.refused(List.of(problem));
        }
    }

    private CreateStudentResult createLocked(
            DataSource ds, JdbcClient jdbc, long actor, NewStudent in, boolean confirmedNotDuplicate, ScopeFilter scope) {
        String first = Db.clean(in.firstName());
        String last = Db.clean(in.lastName());
        String stateId = Db.clean(in.stateStudentId());
        String sisId = Db.clean(in.sisId());

        List<Problem> problems = identityProblems(in.firstName(), in.middleName(), in.lastName(), in.generationCode(),
                in.preferredFirstName(), in.birthDate(), in.gender(), in.multipleBirthOrder(), null, sisId, stateId, in.stateFields());
        if (in.birthDate() == null) {
            problems.add(Problem.of("birthDate", "Enter the birth date."));
        }
        problems.addAll(enrollments.validateNew(jdbc, in.schoolId(), in.gradeLevel(), in.entryDate(), in.fte(), in.role(),
                in.entryCode(), in.enrollmentStateFields()));
        if (sisId != null && used(jdbc, "sis_id", sisId, 0)) {
            problems.add(Problem.of("sisId", "Another student already has that student number."));
        }
        if (!problems.isEmpty()) {
            return CreateStudentResult.refused(problems);
        }

        // The same name and birth date can be confirmed as a different student; the same state student ID
        // cannot, because only one student may hold it, so that match is returned whatever the user confirmed.
        // Check district-wide so school-scoped users cannot silently create duplicate records for students at
        // other schools or previously withdrawn students; never expose out-of-scope student PII.
        List<DuplicateCandidate> inScopeDuplicates = findDuplicates(jdbc, first, last, in.birthDate(), stateId, null, scope);
        boolean blockedInScope = inScopeDuplicates.stream().anyMatch(DuplicateCandidate::sameStateId);
        if (!blockedInScope && stateId != null && used(jdbc, "state_student_id", stateId, 0)) {
            return CreateStudentResult.refused(List.of(
                    Problem.of("stateStudentId", "Another student already has that state student ID.")));
        }
        if (!inScopeDuplicates.isEmpty() && (blockedInScope || !confirmedNotDuplicate)) {
            return CreateStudentResult.possibleDuplicates(inScopeDuplicates);
        }
        if (!scope.isUnrestricted() && !confirmedNotDuplicate) {
            List<DuplicateCandidate> districtDuplicates = findDuplicates(
                    jdbc, first, last, in.birthDate(), stateId, null, ScopeFilter.UNRESTRICTED);
            if (districtDuplicates.size() > inScopeDuplicates.size()) {
                return CreateStudentResult.refused(List.of(Problem.of(
                        "lastName",
                        "A possible matching student already exists outside your assigned schools; "
                                + "contact the district office before creating a duplicate record.")));
            }
        }

        String assignedSisId = sisId != null ? sisId : nextSisId(jdbc);
        long studentId = Db.audited(ds, actor, () -> Db.insertId(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, middle_name, last_name,
                    generation_code, preferred_first_name, birth_date, gender, multiple_birth_order, grade_level,
                    status, state_fields_json, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'active', ?, SYSUTCDATETIME())
                """,
                in.schoolId(), assignedSisId, Db.text(stateId), first, Db.text(Db.clean(in.middleName())), last,
                Db.text(Db.clean(in.generationCode())), Db.text(Db.clean(in.preferredFirstName())), in.birthDate(),
                Db.text(Db.clean(in.gender())), Db.integer(in.multipleBirthOrder()), in.gradeLevel().trim(),
                Db.writeObject(in.stateFields())));

        EnrollmentRequest request = EnrollmentRequest.at(in.schoolId(), in.gradeLevel(), in.entryDate())
                .schoolYear(in.schoolYearId())
                .entryCode(in.entryCode())
                .fte(in.fte())
                .role(in.role())
                .stateFields(in.enrollmentStateFields())
                .build();
        ServiceResult<Long> enrolled = enrollments.enrollLocked(ds, jdbc, actor, studentId, request);
        if (!enrolled.ok()) {
            throw new Rejected(enrolled.problems()); // rolls the student back too
        }
        return CreateStudentResult.created(studentId, enrolled.value());
    }

    /** The next 3-series student number: one more than the largest seven-digit one in use. */
    private static String nextSisId(JdbcClient jdbc) {
        Long highest = jdbc.sql("SELECT MAX(TRY_CAST(sis_id AS BIGINT)) FROM dbo.students "
                        + "WHERE sis_id LIKE '3[0-9][0-9][0-9][0-9][0-9][0-9]'")
                .query(Long.class)
                .optional()
                .orElse(null);
        return Long.toString(highest == null ? FIRST_ASSIGNED_SIS_ID : highest + 1);
    }

    // ---- duplicates -----------------------------------------------------------------------------------

    /**
     * Students who may be the same person: the same state student ID, or the same birth date with the same
     * last name and first initial, ignoring case and accents. Searches the whole district.
     *
     * @param excludeStudentId a student never to report (the one being edited), or null
     */
    public List<DuplicateCandidate> findDuplicates(
            DataSource ds, String firstName, String lastName, LocalDate birthDate, String stateStudentId, Long excludeStudentId) {
        return findDuplicates(ds, firstName, lastName, birthDate, stateStudentId, excludeStudentId, ScopeFilter.UNRESTRICTED);
    }

    public List<DuplicateCandidate> findDuplicates(
            DataSource ds, String firstName, String lastName, LocalDate birthDate, String stateStudentId,
            Long excludeStudentId, ScopeFilter scope) {
        Objects.requireNonNull(scope, "scope");
        return findDuplicates(JdbcClient.create(ds), Db.clean(firstName), Db.clean(lastName), birthDate,
                Db.clean(stateStudentId), excludeStudentId, scope);
    }

    private List<DuplicateCandidate> findDuplicates(
            JdbcClient jdbc, String first, String last, LocalDate birth, String stateId, Long exclude, ScopeFilter scope) {
        if (scope.isNone()) {
            return List.of();
        }
        List<String> matches = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        StringBuilder reason = new StringBuilder();
        if (stateId != null) {
            matches.add("s.state_student_id = ?");
            params.add(stateId);
            reason.append("CASE WHEN s.state_student_id = ? THEN N'" + DuplicateCandidate.SAME_STATE_ID + "' ELSE ");
        }
        if (birth != null && first != null && last != null) {
            matches.add("(s.birth_date = ? AND s.last_name = ? AND LEFT(s.first_name, 1) = LEFT(?, 1))");
            params.add(birth);
            params.add(last);
            params.add(first);
        }
        if (matches.isEmpty()) {
            return List.of();
        }
        reason.append("N'" + DuplicateCandidate.SAME_NAME_AND_BIRTH_DATE + "'");
        if (stateId != null) {
            reason.append(" END");
        }
        List<Object> all = new ArrayList<>();
        if (stateId != null) {
            all.add(stateId); // for the CASE in the select list
        }
        all.addAll(params);
        String sql = "SELECT s.id, s.first_name, s.last_name, s.birth_date, s.grade_level, s.status, sc.name AS school_name, "
                + reason + " AS reason FROM dbo.students s JOIN dbo.schools sc ON sc.id = s.school_id WHERE ("
                + String.join(" OR ", matches) + ")";
        if (exclude != null) {
            sql += " AND s.id <> ?";
            all.add(exclude);
        }
        if (!scope.isUnrestricted()) {
            sql += " AND " + scope.sql();
            all.addAll(scope.params());
        }
        sql += " ORDER BY s.last_name, s.first_name, s.id";
        return jdbc.sql(sql).params(all).query((row, n) -> new DuplicateCandidate(
                row.getLong("id"),
                row.getString("first_name"),
                row.getString("last_name"),
                row.getObject("birth_date", LocalDate.class),
                row.getString("grade_level"),
                row.getString("status"),
                row.getString("school_name"),
                row.getString("reason"))).list();
    }

    // ---- edit -----------------------------------------------------------------------------------------

    /** Saves every identity field. Changes nothing when any rule is broken. */
    public ServiceResult<Void> update(DataSource ds, long actor, long studentId, StudentEdit edit) {
        Objects.requireNonNull(edit, "edit");
        JdbcClient jdbc = JdbcClient.create(ds);
        if (find(jdbc, studentId).isEmpty()) {
            return ServiceResult.failed("studentId", "That student was not found.");
        }
        String sisId = Db.clean(edit.sisId());
        String stateId = Db.clean(edit.stateStudentId());
        List<Problem> problems = identityProblems(edit.firstName(), edit.middleName(), edit.lastName(), edit.generationCode(),
                edit.preferredFirstName(), edit.birthDate(), edit.gender(), edit.multipleBirthOrder(),
                edit.graduationCohortYear(), sisId, stateId, edit.stateFields());
        if (sisId == null) {
            problems.add(Problem.of("sisId", "A student needs a student number."));
        } else if (used(jdbc, "sis_id", sisId, studentId)) {
            problems.add(Problem.of("sisId", "Another student already has that student number."));
        }
        if (stateId != null && used(jdbc, "state_student_id", stateId, studentId)) {
            problems.add(Problem.of("stateStudentId", "Another student already has that state student ID."));
        }
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }
        try {
            Db.audited(ds, actor, () -> jdbc.sql("""
                    UPDATE dbo.students SET sis_id = ?, state_student_id = ?, first_name = ?, middle_name = ?, last_name = ?,
                        generation_code = ?, preferred_first_name = ?, birth_date = ?, gender = ?, multiple_birth_order = ?,
                        graduation_cohort_year = ?, state_fields_json = ?, updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """).params(sisId, Db.text(stateId), Db.clean(edit.firstName()), Db.text(Db.clean(edit.middleName())),
                            Db.clean(edit.lastName()), Db.text(Db.clean(edit.generationCode())),
                            Db.text(Db.clean(edit.preferredFirstName())), Db.date(edit.birthDate()),
                            Db.text(Db.clean(edit.gender())), Db.integer(edit.multipleBirthOrder()),
                            Db.integer(edit.graduationCohortYear()), Db.writeObject(edit.stateFields()), studentId)
                    .update());
        } catch (RuntimeException e) {
            Problem problem = Db.asProblem(e);
            if (problem == null) {
                throw e;
            }
            return ServiceResult.failed(List.of(problem));
        }
        return ServiceResult.ok(null);
    }

    // ---- rules ----------------------------------------------------------------------------------------

    private List<Problem> identityProblems(
            String first, String middle, String last, String generation, String preferred, LocalDate birth, String gender,
            Integer multipleBirth, Integer cohort, String sisId, String stateId, Map<String, Object> stateFields) {
        List<Problem> problems = new ArrayList<>();
        if (Db.clean(first) == null) {
            problems.add(Problem.of("firstName", "Enter the first name."));
        }
        if (Db.clean(last) == null) {
            problems.add(Problem.of("lastName", "Enter the last name."));
        }
        tooLong(problems, "firstName", "The first name", first, MAX_NAME);
        tooLong(problems, "middleName", "The middle name", middle, MAX_NAME);
        tooLong(problems, "lastName", "The last name", last, MAX_NAME);
        tooLong(problems, "preferredFirstName", "The preferred first name", preferred, MAX_NAME);
        tooLong(problems, "generationCode", "The generation", generation, 10);
        tooLong(problems, "gender", "The gender", gender, 20);
        tooLong(problems, "sisId", "The student number", sisId, 32);
        if (birth != null && (birth.isAfter(LocalDate.now()) || birth.isBefore(LocalDate.of(1900, 1, 1)))) {
            problems.add(Problem.of("birthDate", "The birth date must be between 1900 and today."));
        }
        if (multipleBirth != null && (multipleBirth < 1 || multipleBirth > 9)) {
            problems.add(Problem.of("multipleBirthOrder", "Multiple-birth order is 1 to 9, or blank."));
        }
        if (cohort != null && (cohort < 1900 || cohort > 2200)) {
            problems.add(Problem.of("graduationCohortYear", "The graduation cohort year must be between 1900 and 2200."));
        }
        for (StateFieldViolation violation : pack.validateStudentStateId(stateId)) {
            problems.add(Problem.of("stateStudentId", violation.message()));
        }
        Map<String, Object> fields = new LinkedHashMap<>(stateFields == null ? Map.of() : stateFields);
        for (StateFieldViolation violation : pack.validateStudentStateFields(fields)) {
            problems.add(Problem.of("stateFields." + violation.field(), violation.message()));
        }
        return problems;
    }

    private static void tooLong(List<Problem> problems, String field, String label, String value, int max) {
        if (value != null && value.trim().length() > max) {
            problems.add(Problem.of(field, label + " can be at most " + max + " characters."));
        }
    }

    /** Whether another student (not {@code exceptId}) already has this value. {@code column} is a constant. */
    private static boolean used(JdbcClient jdbc, String column, String value, long exceptId) {
        return jdbc.sql("SELECT COUNT(*) FROM dbo.students WHERE " + column + " = ? AND id <> ?")
                .params(value, exceptId)
                .query(Long.class)
                .single() > 0;
    }

    private static Student map(java.sql.ResultSet row, int n) throws java.sql.SQLException {
        return new Student(
                row.getLong("id"),
                row.getString("sis_id"),
                row.getString("state_student_id"),
                row.getString("first_name"),
                row.getString("middle_name"),
                row.getString("last_name"),
                row.getString("generation_code"),
                row.getString("preferred_first_name"),
                row.getObject("birth_date", LocalDate.class),
                row.getString("gender"),
                row.getObject("multiple_birth_order", Integer.class),
                row.getObject("graduation_cohort_year", Integer.class),
                row.getString("grade_level"),
                row.getString("status"),
                row.getLong("school_id"),
                row.getString("school_name"),
                Db.parseObject(row.getString("state_fields_json")),
                row.getString("edlink_id"));
    }

    /** Thrown inside the creation transaction to roll it back with these problems. */
    private static final class Rejected extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final transient List<Problem> problems;

        Rejected(List<Problem> problems) {
            super("rejected", null, false, false);
            this.problems = problems;
        }
    }
}
