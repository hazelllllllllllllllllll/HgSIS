package org.hydrogen.domain.enrollment;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.state.StateCompliancePack;
import org.hydrogen.core.state.StateFieldViolation;
import org.hydrogen.db.lock.AppLockService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;

/**
 * Brings a normalised Edlink roster into Hydrogen, once, in one direction. Hydrogen is the record from the
 * moment a row is in: nothing here locks a row, and nothing here ever changes one.
 *
 * <p><b>Idempotent.</b> Schools, students and enrollments are keyed by their {@code edlink_id}. A row that
 * is already there is left exactly as it is (counted as skipped), so running the same roster again changes
 * nothing, and a change staff made in Hydrogen is never overwritten. A roster that adds people or
 * enrollments adds only those.
 *
 * <p><b>The roster</b> is JSON:
 * <pre>{@code
 * {"schools":  [{"id": "s1", "name": "...", "state_school_code": "..."}],
 *  "students": [{"id": "u1", "sis_id": "1001", "first_name": "...", "middle_name": "...", "last_name": "...",
 *                "birth_date": "2012-05-05", "gender": "F", "state_student_id": "...",
 *                "grade": "07", "school_id": "s1",
 *                "enrollments": [{"id": "e1", "school_id": "s1", "grade": "07", "start_date": "2026-08-25",
 *                                 "end_date": null, "fte": 1.0, "exit_code": null}]}]}
 * }</pre>
 * A student with no {@code enrollments} list gets one open enrollment from {@code grade} and
 * {@code school_id}, starting when the current school year does.
 *
 * <p><b>A run</b> is a row in {@code edlink_import_runs}, one at a time. It ends {@code succeeded}, with the
 * rows it left out listed in its {@code errors} (a student whose state ID is malformed, an enrollment that
 * would take the student past 1.00 FTE); or {@code failed}, closed outside the work so the next run is never
 * blocked; or it is {@code refused} because another run is in progress. Each student is its own
 * transaction, so one bad row never undoes the others.
 */
public final class EdlinkOneWayImporter {

    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private static final int LOCK_SECONDS = 10;
    private static final int MAX_ERROR_MESSAGE = 4000;

    private final StateCompliancePack pack;
    private final AppLockService locks;
    private final EnrollmentService enrollments;

    public EdlinkOneWayImporter(StateCompliancePack pack, AppLockService locks, EnrollmentService enrollments) {
        this.pack = Objects.requireNonNull(pack, "pack");
        this.locks = Objects.requireNonNull(locks, "locks");
        this.enrollments = Objects.requireNonNull(enrollments, "enrollments");
    }

    /** What a run counts as it goes. */
    private static final class Stats {
        int schoolsCreated;
        int studentsCreated;
        int enrollmentsCreated;
        int skipped;
        final List<String> errors = new ArrayList<>();

        Map<String, Object> asMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("schoolsCreated", schoolsCreated);
            map.put("studentsCreated", studentsCreated);
            map.put("enrollmentsCreated", enrollmentsCreated);
            map.put("skipped", skipped);
            map.put("errors", errors);
            return map;
        }
    }

    /**
     * Imports the roster.
     *
     * @param triggeredBy the signed-in person who started it, recorded on the run and as the audit actor; null
     *     for a scheduled run
     */
    public ImportResult importRoster(DataSource ds, Long triggeredBy, String rosterJson) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        long runId;
        try {
            runId = Db.insertId(jdbc, "INSERT INTO dbo.edlink_import_runs (status, triggered_by_user_id) VALUES (N'running', ?)",
                    Db.bigint(triggeredBy));
        } catch (DuplicateKeyException alreadyRunning) {
            return new ImportResult(null, "refused", 0, 0, 0, 0, List.of("An import is already running. Wait for it to finish."));
        }

        Stats stats = new Stats();
        try {
            Map<String, Object> roster = Db.JSON.readValue(rosterJson == null ? "" : rosterJson, OBJECT);
            apply(ds, jdbc, triggeredBy, roster, stats);
        } catch (RuntimeException failure) {
            // Closed here, outside the work that failed, or the one-running index would block every later run.
            String message = String.valueOf(failure.getMessage());
            stats.errors.add(message);
            finish(jdbc, runId, "failed", stats, message);
            return result(runId, "failed", stats);
        }
        finish(jdbc, runId, "succeeded", stats, null);
        return result(runId, "succeeded", stats);
    }

    private void apply(DataSource ds, JdbcClient jdbc, Long actor, Map<String, Object> roster, Stats stats) {
        Long districtId = jdbc.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id").query(Long.class).optional()
                .orElseThrow(() -> new IllegalStateException("This database has no district row to import schools into."));
        Map<String, Long> schools = importSchools(jdbc, districtId, list(roster, "schools"), stats);

        LocalDate yearStart = jdbc.sql("SELECT starts_on FROM dbo.school_years WHERE is_current = 1")
                .query((row, n) -> row.getObject(1, LocalDate.class)).optional().orElse(null);
        TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(ds));
        for (Map<String, Object> student : list(roster, "students")) {
            String edlinkId = text(student, "id");
            Stats delta = new Stats();
            try {
                transaction.executeWithoutResult(status -> importStudent(ds, jdbc, actor, student, schools, yearStart, delta));
                stats.studentsCreated += delta.studentsCreated;
                stats.enrollmentsCreated += delta.enrollmentsCreated;
                stats.skipped += delta.skipped;
                stats.errors.addAll(delta.errors);
            } catch (RowRejected rejected) {
                stats.errors.add(label(edlinkId) + ": " + rejected.getMessage());
            } catch (RuntimeException e) {
                Problem problem = Db.asProblem(e);
                if (problem == null) {
                    throw e;
                }
                stats.errors.add(label(edlinkId) + ": " + problem.message());
            }
        }
    }

    private Map<String, Long> importSchools(JdbcClient jdbc, long districtId, List<Map<String, Object>> rows, Stats stats) {
        Map<String, Long> ids = new HashMap<>();
        for (Map<String, Object> row : rows) {
            String edlinkId = text(row, "id");
            String name = text(row, "name");
            if (edlinkId == null || name == null) {
                stats.errors.add("school " + label(edlinkId) + ": a school needs an id and a name.");
                continue;
            }
            List<Long> existing = jdbc.sql("SELECT id FROM dbo.schools WHERE edlink_id = ?").param(edlinkId).query(Long.class).list();
            if (!existing.isEmpty()) {
                ids.put(edlinkId, existing.get(0));
                stats.skipped++;
                continue;
            }
            try {
                long id = Db.insertId(jdbc, "INSERT INTO dbo.schools (district_id, name, state_school_code, edlink_id, updated_at) "
                        + "VALUES (?, ?, ?, ?, SYSUTCDATETIME())", districtId, name, Db.text(text(row, "state_school_code")), edlinkId);
                ids.put(edlinkId, id);
                stats.schoolsCreated++;
            } catch (DuplicateKeyException e) {
                stats.errors.add("school " + label(edlinkId) + ": another school already has that state school code.");
            }
        }
        return ids;
    }

    /** One student and their enrollments, in the caller's transaction. */
    private void importStudent(
            DataSource ds, JdbcClient jdbc, Long actor, Map<String, Object> student, Map<String, Long> schools,
            LocalDate yearStart, Stats stats) {
        String edlinkId = text(student, "id");
        if (edlinkId == null) {
            throw new RowRejected("a student needs an id.");
        }
        List<Long> existing = jdbc.sql("SELECT id FROM dbo.students WHERE edlink_id = ?").param(edlinkId).query(Long.class).list();
        List<Map<String, Object>> rows = enrollmentRows(student, edlinkId, yearStart);

        long studentId;
        if (existing.isEmpty()) {
            studentId = insertStudent(ds, jdbc, actor, student, schools, rows);
            stats.studentsCreated++;
        } else {
            studentId = existing.get(0);
            stats.skipped++;
        }

        locks.withTransactionLock(ds, EnrollmentService.lockKey(studentId), LOCK_SECONDS, locked -> {
            for (Map<String, Object> row : rows) {
                String rowId = text(row, "id");
                if (rowId == null) {
                    throw new RowRejected("every enrollment row needs an id.");
                }
                long already = locked.sql("SELECT COUNT(*) FROM dbo.enrollments WHERE edlink_id = ?").param(rowId)
                        .query(Long.class).single();
                if (already > 0) {
                    stats.skipped++;
                    continue;
                }
                ServiceResult<Long> enrolled = enrollments.enrollLocked(ds, locked, actor, studentId, request(row, schools));
                if (enrolled.ok()) {
                    stats.enrollmentsCreated++;
                } else {
                    String why = String.join(" ", enrolled.problems().stream().map(Problem::message).toList());
                    stats.errors.add(label(edlinkId) + ", enrollment " + label(rowId) + ": " + why);
                }
            }
            return null;
        });
    }

    private long insertStudent(
            DataSource ds, JdbcClient jdbc, Long actor, Map<String, Object> s, Map<String, Long> schools,
            List<Map<String, Object>> enrollmentRows) {
        List<String> problems = new ArrayList<>();
        String first = text(s, "first_name");
        String last = text(s, "last_name");
        String sisId = text(s, "sis_id");
        String stateId = text(s, "state_student_id");
        if (first == null || last == null) {
            problems.add("a student needs a first and a last name.");
        }
        if (sisId == null) {
            problems.add("a student needs a student number (sis_id).");
        }
        for (StateFieldViolation violation : pack.validateStudentStateId(stateId)) {
            problems.add(violation.message());
        }
        LocalDate birth = null;
        try {
            birth = text(s, "birth_date") == null ? null : LocalDate.parse(text(s, "birth_date"));
        } catch (java.time.format.DateTimeParseException e) {
            problems.add("the birth date is not a date like 2012-05-31.");
        }
        Long schoolId = schoolOf(s, schools, enrollmentRows);
        if (schoolId == null) {
            problems.add("the student's school is not in the roster.");
        }
        String grade = text(s, "grade");
        if (grade == null && !enrollmentRows.isEmpty()) {
            grade = text(enrollmentRows.get(0), "grade");
        }
        if (grade == null) {
            problems.add("a student needs a grade.");
        }
        if (!problems.isEmpty()) {
            throw new RowRejected(String.join(" ", problems));
        }
        LocalDate birthDate = birth;
        String gradeLevel = grade;
        return Db.audited(ds, actor, () -> Db.insertId(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, middle_name, last_name, birth_date,
                    gender, grade_level, status, edlink_id, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, N'active', ?, SYSUTCDATETIME())
                """, schoolId, sisId, Db.text(stateId), first, Db.text(text(s, "middle_name")), last, Db.date(birthDate),
                Db.text(text(s, "gender")), gradeLevel, text(s, "id")));
    }

    private static Long schoolOf(Map<String, Object> student, Map<String, Long> schools, List<Map<String, Object>> rows) {
        String own = text(student, "school_id");
        if (own != null && schools.containsKey(own)) {
            return schools.get(own);
        }
        for (Map<String, Object> row : rows) {
            String school = text(row, "school_id");
            if (school != null && schools.containsKey(school)) {
                return schools.get(school);
            }
        }
        return null;
    }

    /** The student's enrollment rows: the ones in the roster, or one made from their grade and school. */
    private static List<Map<String, Object>> enrollmentRows(Map<String, Object> student, String edlinkId, LocalDate yearStart) {
        List<Map<String, Object>> listed = list(student, "enrollments");
        if (!listed.isEmpty() || text(student, "grade") == null) {
            return listed;
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", edlinkId + ":enrollment");
        row.put("school_id", student.get("school_id"));
        row.put("grade", student.get("grade"));
        row.put("start_date", yearStart == null ? null : yearStart.toString());
        return List.of(row);
    }

    private EnrollmentRequest request(Map<String, Object> row, Map<String, Long> schools) {
        String schoolKey = text(row, "school_id");
        Long school = schoolKey == null ? null : schools.get(schoolKey);
        LocalDate start = date(row, "start_date");
        LocalDate end = date(row, "end_date");
        Object fte = row.get("fte");
        BigDecimal parsedFte;
        try {
            parsedFte = fte == null ? null : new BigDecimal(fte.toString().trim());
        } catch (NumberFormatException e) {
            throw new RowRejected("fte must be a valid decimal number.");
        }
        return EnrollmentRequest.at(school == null ? 0 : school, text(row, "grade"), start)
                .fte(parsedFte)
                .entryCode(text(row, "entry_code"))
                .endDate(end)
                .exitCode(text(row, "exit_code"))
                .edlinkId(text(row, "id"))
                .build();
    }

    // ---- the run row ----------------------------------------------------------------------------------

    private static void finish(JdbcClient jdbc, long runId, String status, Stats stats, String error) {
        String message = error == null ? null : error.length() > MAX_ERROR_MESSAGE ? error.substring(0, MAX_ERROR_MESSAGE) : error;
        jdbc.sql("UPDATE dbo.edlink_import_runs SET status = ?, finished_at = SYSUTCDATETIME(), stats_json = ?, error_message = ? WHERE id = ?")
                .params(status, Db.writeObject(stats.asMap()), Db.text(message), runId)
                .update();
    }

    private static ImportResult result(long runId, String status, Stats stats) {
        return new ImportResult(runId, status, stats.schoolsCreated, stats.studentsCreated, stats.enrollmentsCreated,
                stats.skipped, stats.errors);
    }

    // ---- reading the roster ---------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Map<String, Object> from, String key) {
        Object value = from.get(key);
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> items)) {
            throw new IllegalArgumentException("\"" + key + "\" must be a list.");
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException("Every entry of \"" + key + "\" must be an object.");
            }
            rows.add((Map<String, Object>) map);
        }
        return rows;
    }

    private static String text(Map<String, Object> from, String key) {
        Object value = from.get(key);
        return value == null ? null : Db.clean(value.toString());
    }

    private static LocalDate date(Map<String, Object> from, String key) {
        String value = text(from, key);
        try {
            return value == null ? null : LocalDate.parse(value);
        } catch (java.time.format.DateTimeParseException e) {
            throw new RowRejected(key + " is not a date like 2026-08-25.");
        }
    }

    private static String label(String id) {
        return id == null ? "(no id)" : id;
    }

    /** A row of the roster the run leaves out, with the reason. */
    private static final class RowRejected extends RuntimeException {
        private static final long serialVersionUID = 1L;

        RowRejected(String message) {
            super(message, null, false, false);
        }
    }
}
