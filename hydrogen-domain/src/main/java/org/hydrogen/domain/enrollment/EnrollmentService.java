package org.hydrogen.domain.enrollment;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import javax.sql.DataSource;
import org.hydrogen.core.state.StateCompliancePack;
import org.hydrogen.core.state.StateFieldViolation;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.assets.AssetWithdrawalGuardService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The enrollment actions: enroll, change grade or FTE or kind, transfer between schools, and withdraw.
 * An enrollment is closed with an exit code, never deleted, and the student is never deleted.
 *
 * <p><b>One change at a time per student.</b> Every action takes the application lock
 * {@code enrollment:student:<id>} ({@link AppLockService}) before it reads anything, and holds it until its
 * transaction ends. Inside the lock it adds up the student's open FTE for the school year and the one-open-
 * primary rule itself, before writing, and answers a broken rule as a {@link Problem}. The database triggers
 * (error 51010, 51011) and the unique index remain as the backstop: when one of them fires, SQL Server rolls
 * back the whole transaction, so the pre-check is what keeps a mistake friendly.
 *
 * <p><b>Who did it.</b> Every write runs inside {@link org.hydrogen.db.audit.ActorContextConnection}, so
 * {@code record_changes} names the person.
 *
 * <p><b>The student row.</b> {@code students.school_id}, {@code grade_level} and {@code status} are a copy of
 * the student's open primary enrollment, for the pages that only read the student. Each action refreshes
 * them in the same transaction. When no enrollment is open the status becomes {@code withdrawn} and the
 * school and grade stay as they were.
 *
 * <p><b>Transfer dates.</b> The old enrollment ends on the transfer date and the new one starts on that same
 * day. That is the one choice that cannot break the {@code end_date >= start_date} rule for a student who
 * enrolled the day of the transfer.
 */
public final class EnrollmentService {

    /** The kinds of enrollment, in the order a picker lists them. */
    public static final Set<String> ROLES = java.util.Collections.unmodifiableSet(new LinkedHashSet<>(List.of(
            "home", "operating_shared_time", "nonpublic_shared_time", "center_program")));

    static final String NONPUBLIC = "nonpublic_shared_time";
    private static final BigDecimal ONE = new BigDecimal("1.00");
    private static final BigDecimal NONPUBLIC_CAP = new BigDecimal("0.75");
    private static final int LOCK_SECONDS = 10;
    private static final int MAX_GRADE_LENGTH = 10;

    private final StateCompliancePack pack;
    private final AppLockService locks;
    private final AssetWithdrawalGuardService assetGuard;

    public EnrollmentService(StateCompliancePack pack, AppLockService locks) {
        this(pack, locks, null);
    }

    public EnrollmentService(StateCompliancePack pack, AppLockService locks, AssetWithdrawalGuardService assetGuard) {
        this.pack = Objects.requireNonNull(pack, "pack");
        this.locks = Objects.requireNonNull(locks, "locks");
        this.assetGuard = assetGuard;
    }

    // ---- reading --------------------------------------------------------------------------------------

    public Optional<Enrollment> find(DataSource ds, long enrollmentId) {
        return read(JdbcClient.create(ds), enrollmentId);
    }

    /** The student's enrollments, newest first. */
    public List<Enrollment> forStudent(DataSource ds, long studentId) {
        return JdbcClient.create(ds)
                .sql(SELECT + " WHERE e.student_id = ? ORDER BY e.start_date DESC, e.id DESC")
                .param(studentId)
                .query(EnrollmentService::map)
                .list();
    }

    /** The state's exit codes and their labels, for the withdraw and transfer forms. */
    public Map<String, String> exitCodes() {
        return pack.exitCodes();
    }

    // ---- the actions ----------------------------------------------------------------------------------

    /** Enrolls the student. The new row is primary when the student has no open primary row this year. */
    public ServiceResult<Long> enroll(DataSource ds, long actor, long studentId, EnrollmentRequest request) {
        Objects.requireNonNull(request, "request");
        return locked(ds, studentId, jdbc -> enrollLocked(ds, jdbc, actor, studentId, request));
    }

    /** Changes an open enrollment's grade, FTE, kind and state fields. */
    public ServiceResult<Void> update(DataSource ds, long actor, long enrollmentId, EnrollmentChange change) {
        Objects.requireNonNull(change, "change");
        Optional<Enrollment> known = find(ds, enrollmentId);
        if (known.isEmpty()) {
            return ServiceResult.failed("enrollmentId", "That enrollment was not found.");
        }
        return locked(ds, known.get().studentId(), jdbc -> {
            Enrollment current = read(jdbc, enrollmentId).orElse(null);
            if (current == null) {
                return ServiceResult.<Void>failed("enrollmentId", "That enrollment was not found.");
            }
            List<Problem> problems = new ArrayList<>();
            if (!current.open()) {
                problems.add(Problem.of("enrollmentId", "This enrollment has ended and can't be changed."));
            }
            BigDecimal fte = change.fte() == null ? ONE : change.fte();
            String role = change.role() == null ? "home" : change.role();
            problems.addAll(fieldProblems(change.gradeLevel(), fte, role, current.entryCode(), null, change.stateFields()));
            if (problems.isEmpty() && current.schoolYearId() != null) {
                problems.addAll(fteProblems(jdbc, current.studentId(), current.schoolYearId(), enrollmentId, fte, role));
            }
            if (!problems.isEmpty()) {
                return ServiceResult.<Void>failed(problems);
            }
            Db.audited(ds, actor, () -> {
                jdbc.sql("UPDATE dbo.enrollments SET grade_level = ?, fte = ?, enrollment_role = ?, state_fields_json = ?, "
                                + "updated_at = SYSUTCDATETIME() WHERE id = ?")
                        .params(change.gradeLevel().trim(), fte, role, Db.writeObject(change.stateFields()), enrollmentId)
                        .update();
                refreshStudentRow(jdbc, current.studentId());
                return null;
            });
            if (assetGuard != null) {
                assetGuard.onStudentWithdrawn(ds, actor, current.studentId());
            }
            return ServiceResult.ok(null);
        });
    }

    /**
     * Moves an open enrollment to another school: the old one ends on the transfer date with the exit code,
     * and a new open one starts the same day with the same grade, FTE, kind and primary flag. Returns the
     * new enrollment's id.
     */
    public ServiceResult<Long> transfer(DataSource ds, long actor, long enrollmentId, TransferRequest request) {
        Objects.requireNonNull(request, "request");
        Optional<Enrollment> known = find(ds, enrollmentId);
        if (known.isEmpty()) {
            return ServiceResult.failed("enrollmentId", "That enrollment was not found.");
        }
        return locked(ds, known.get().studentId(), jdbc -> {
            Enrollment current = read(jdbc, enrollmentId).orElse(null);
            if (current == null) {
                return ServiceResult.<Long>failed("enrollmentId", "That enrollment was not found.");
            }
            List<Problem> problems = new ArrayList<>();
            if (!current.open()) {
                problems.add(Problem.of("enrollmentId", "This enrollment has already ended."));
            }
            if (request.toSchoolId() == current.schoolId()) {
                problems.add(Problem.of("schoolId", "Choose a different school to transfer to."));
            } else if (!schoolExists(jdbc, request.toSchoolId())) {
                problems.add(Problem.of("schoolId", "That school was not found."));
            }
            problems.addAll(exitProblems(current, request.date(), request.exitCode()));
            problems.addAll(stateProblems(current.stateFields(), request.entryCode(), null).stream()
                    .filter(p -> p.field().equals("entryCode")).toList());
            if (problems.isEmpty() && current.schoolYearId() != null) {
                problems.addAll(fteProblems(jdbc, current.studentId(), current.schoolYearId(), enrollmentId, current.fte(), current.role()));
            }
            if (!problems.isEmpty()) {
                return ServiceResult.<Long>failed(problems);
            }
            long created = Db.audited(ds, actor, () -> {
                // Close the old row first: the new one may then be the open primary row.
                closeRow(jdbc, enrollmentId, request.date(), request.exitCode().trim(), "transferred");
                long id = insertRow(jdbc, current.studentId(), request.toSchoolId(), current.schoolYearId(),
                        current.gradeLevel(), request.date(), null, request.entryCode(), null, current.fte(),
                        current.role(), current.primary(), current.stateFields(), null);
                refreshStudentRow(jdbc, current.studentId());
                return id;
            });
            if (assetGuard != null) {
                assetGuard.onStudentTransferred(ds, actor, current.studentId(), current.schoolId(), request.toSchoolId());
            }
            return ServiceResult.ok(created);
        });
    }

    /** Ends an open enrollment with an exit code. The student, and everything recorded about them, stays. */
    public ServiceResult<Void> withdraw(DataSource ds, long actor, long enrollmentId, WithdrawRequest request) {
        Objects.requireNonNull(request, "request");
        Optional<Enrollment> known = find(ds, enrollmentId);
        if (known.isEmpty()) {
            return ServiceResult.failed("enrollmentId", "That enrollment was not found.");
        }
        return locked(ds, known.get().studentId(), jdbc -> {
            Enrollment current = read(jdbc, enrollmentId).orElse(null);
            if (current == null) {
                return ServiceResult.<Void>failed("enrollmentId", "That enrollment was not found.");
            }
            List<Problem> problems = new ArrayList<>();
            if (!current.open()) {
                problems.add(Problem.of("enrollmentId", "This enrollment has already ended."));
            }
            problems.addAll(exitProblems(current, request.date(), request.exitCode()));
            if (!problems.isEmpty()) {
                return ServiceResult.<Void>failed(problems);
            }
            Db.audited(ds, actor, () -> {
                closeRow(jdbc, enrollmentId, request.date(), request.exitCode().trim(), "withdrawn");
                refreshStudentRow(jdbc, current.studentId());
                return null;
            });
            if (assetGuard != null) {
                assetGuard.onStudentWithdrawn(ds, actor, current.studentId());
            }
            return ServiceResult.ok(null);
        });
    }

    // ---- used by StudentService and the importer (the caller holds the student's lock) ----------------------

    /**
     * Enrolls inside a transaction the caller already holds the student's lock in. {@code actor} may be null
     * for a system job.
     */
    ServiceResult<Long> enrollLocked(DataSource ds, JdbcClient jdbc, Long actor, long studentId, EnrollmentRequest r) {
        if (!studentExists(jdbc, studentId)) {
            return ServiceResult.failed("studentId", "That student was not found.");
        }
        List<Problem> problems = new ArrayList<>();
        Long yearId = resolveSchoolYear(jdbc, r.schoolYearId());
        if (yearId == null) {
            problems.add(Problem.of("schoolYearId", r.schoolYearId() == null
                    ? "No school year is marked current. Ask an administrator to set one."
                    : "That school year was not found."));
        }
        BigDecimal fte = r.fte() == null ? ONE : r.fte();
        String role = r.role() == null || r.role().isBlank() ? "home" : r.role();
        if (!schoolExists(jdbc, r.schoolId())) {
            problems.add(Problem.of("schoolId", "That school was not found."));
        }
        problems.addAll(fieldProblems(r.gradeLevel(), fte, role, r.entryCode(), r.exitCode(), r.stateFields()));
        if (r.startDate() == null) {
            problems.add(Problem.of("startDate", "Enter the date the enrollment starts."));
        } else if (r.endDate() != null && r.endDate().isBefore(r.startDate())) {
            problems.add(Problem.of("endDate", "The end date can't be before the start date."));
        }
        boolean open = r.endDate() == null;
        boolean primary = false;
        if (yearId != null && problems.isEmpty()) {
            boolean hasOpenPrimary = count(jdbc, "SELECT COUNT(*) FROM dbo.enrollments WHERE student_id = ? "
                    + "AND school_year_id = ? AND is_primary = 1 AND end_date IS NULL", studentId, yearId) > 0;
            if (open) {
                primary = r.primary() == null ? !hasOpenPrimary : r.primary();
                if (primary && hasOpenPrimary) {
                    problems.add(Problem.of("primary", "This student already has an open primary enrollment this school year. "
                            + "End it first, or enroll the student as non-primary."));
                }
                problems.addAll(fteProblems(jdbc, studentId, yearId, 0, fte, role));
            } else {
                primary = r.primary() == null || r.primary();
            }
        }
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }
        boolean isPrimary = primary;
        long id = Db.audited(ds, actor, () -> {
            long newId = insertRow(jdbc, studentId, r.schoolId(), yearId, r.gradeLevel(), r.startDate(), r.endDate(),
                    r.entryCode(), r.exitCode(), fte, role, isPrimary, r.stateFields(), r.edlinkId());
            refreshStudentRow(jdbc, studentId);
            return newId;
        });
        return ServiceResult.ok(id);
    }

    /** The checks a new enrollment's own fields must pass, without a student or a school year yet. */
    List<Problem> validateNew(JdbcClient jdbc, long schoolId, String grade, java.time.LocalDate start, BigDecimal fte,
            String role, String entryCode, Map<String, Object> stateFields) {
        List<Problem> problems = new ArrayList<>();
        if (!schoolExists(jdbc, schoolId)) {
            problems.add(Problem.of("schoolId", "Choose the school the student is enrolling at."));
        }
        problems.addAll(fieldProblems(grade, fte == null ? ONE : fte, role == null || role.isBlank() ? "home" : role,
                entryCode, null, stateFields));
        if (start == null) {
            problems.add(Problem.of("entryDate", "Enter the date the enrollment starts."));
        }
        if (resolveSchoolYear(jdbc, null) == null) {
            problems.add(Problem.of("schoolYearId", "No school year is marked current. Ask an administrator to set one."));
        }
        return problems;
    }

    <T> ServiceResult<T> locked(DataSource ds, long studentId, Function<JdbcClient, ServiceResult<T>> work) {
        try {
            return locks.withTransactionLock(ds, lockKey(studentId), LOCK_SECONDS, work);
        } catch (RuntimeException e) {
            Problem problem = Db.asProblem(e);
            if (problem == null) {
                throw e;
            }
            return ServiceResult.failed(List.of(problem));
        }
    }

    static String lockKey(long studentId) {
        return "enrollment:student:" + studentId;
    }

    /**
     * Makes {@code students.school_id}, {@code grade_level} and {@code status} match the student's open
     * enrollment (the primary one first, then the most recent). With none open the status is
     * {@code withdrawn} and the school and grade stay as they were.
     */
    void refreshStudentRow(JdbcClient jdbc, long studentId) {
        jdbc.sql("""
                UPDATE s SET
                    school_id = COALESCE(e.school_id, s.school_id),
                    grade_level = COALESCE(e.grade_level, s.grade_level),
                    status = CASE WHEN e.id IS NULL THEN N'withdrawn' ELSE N'active' END,
                    updated_at = SYSUTCDATETIME()
                FROM dbo.students s
                OUTER APPLY (
                    SELECT TOP (1) id, school_id, grade_level FROM dbo.enrollments
                    WHERE student_id = s.id AND end_date IS NULL
                    ORDER BY is_primary DESC, start_date DESC, id DESC) e
                WHERE s.id = ?
                """).param(studentId).update();
    }

    // ---- rules ----------------------------------------------------------------------------------------

    private List<Problem> fieldProblems(
            String grade, BigDecimal fte, String role, String entryCode, String exitCode, Map<String, Object> stateFields) {
        List<Problem> problems = new ArrayList<>();
        if (grade == null || grade.isBlank()) {
            problems.add(Problem.of("gradeLevel", "Enter the grade."));
        } else if (grade.trim().length() > MAX_GRADE_LENGTH) {
            problems.add(Problem.of("gradeLevel", "The grade can be at most " + MAX_GRADE_LENGTH + " characters."));
        }
        if (fte.signum() <= 0 || fte.compareTo(ONE) > 0 || fte.stripTrailingZeros().scale() > 2) {
            problems.add(Problem.of("fte", "FTE must be more than 0 and at most 1.00, with at most two decimals."));
        }
        if (!ROLES.contains(role)) {
            problems.add(Problem.of("role", "Choose one of: home, operating shared time, nonpublic shared time, center program."));
        }
        problems.addAll(stateProblems(stateFields, entryCode, exitCode));
        return problems;
    }

    /** The state pack's verdict on an enrollment's state fields and its entry and exit codes. */
    private List<Problem> stateProblems(Map<String, Object> stateFields, String entryCode, String exitCode) {
        Map<String, Object> all = new LinkedHashMap<>(stateFields == null ? Map.of() : stateFields);
        if (entryCode != null && !entryCode.isBlank()) {
            all.put("entry_code", entryCode.trim());
        }
        if (exitCode != null && !exitCode.isBlank()) {
            all.put("exit_code", exitCode.trim());
        }
        List<Problem> problems = new ArrayList<>();
        for (StateFieldViolation violation : pack.validateEnrollmentStateFields(all)) {
            String field = switch (violation.field()) {
                case "entry_code" -> "entryCode";
                case "exit_code" -> "exitCode";
                default -> "stateFields." + violation.field();
            };
            problems.add(Problem.of(field, violation.message()));
        }
        return problems;
    }

    private List<Problem> exitProblems(Enrollment current, LocalDate date, String exitCode) {
        List<Problem> problems = new ArrayList<>();
        if (date == null) {
            problems.add(Problem.of("date", "Enter the date."));
        } else if (date.isBefore(current.startDate())) {
            problems.add(Problem.of("date", "The date can't be before the enrollment started on " + current.startDate() + "."));
        }
        if (exitCode == null || exitCode.isBlank()) {
            problems.add(Problem.of("exitCode", "Choose the exit code: the reason the student is leaving."));
        } else {
            problems.addAll(stateProblems(Map.of(), null, exitCode).stream().filter(p -> p.field().equals("exitCode")).toList());
        }
        return problems;
    }

    /**
     * Checks the FTE rules for one open row about to exist: all the student's open rows this year add up to
     * at most 1.00, and the nonpublic shared-time ones to at most 0.75. {@code excludingEnrollmentId} is the
     * row being changed, which must not be counted twice (0 for a new row).
     */
    private List<Problem> fteProblems(
            JdbcClient jdbc, long studentId, long schoolYearId, long excludingEnrollmentId, BigDecimal fte, String role) {
        BigDecimal[] others = jdbc.sql("""
                SELECT COALESCE(SUM(fte), 0),
                       COALESCE(SUM(CASE WHEN enrollment_role = N'nonpublic_shared_time' THEN fte END), 0)
                FROM dbo.enrollments
                WHERE student_id = ? AND school_year_id = ? AND end_date IS NULL AND id <> ?
                """).params(studentId, schoolYearId, excludingEnrollmentId)
                .query((row, n) -> new BigDecimal[] {row.getBigDecimal(1), row.getBigDecimal(2)})
                .single();
        List<Problem> problems = new ArrayList<>();
        BigDecimal total = others[0].add(fte);
        if (total.compareTo(ONE) > 0) {
            problems.add(Problem.of("fte", "That would make this student's open enrollments add up to "
                    + total.setScale(2, java.math.RoundingMode.HALF_UP) + " FTE this school year. The most allowed is 1.00."));
        } else if (NONPUBLIC.equals(role) && others[1].add(fte).compareTo(NONPUBLIC_CAP) > 0) {
            problems.add(Problem.of("fte", "Nonpublic shared-time enrollments would add up to "
                    + others[1].add(fte).setScale(2, java.math.RoundingMode.HALF_UP) + " FTE. The most allowed is 0.75."));
        }
        return problems;
    }

    // ---- statements -----------------------------------------------------------------------------------

    private static final String SELECT = """
            SELECT e.id, e.student_id, e.school_id, sc.name AS school_name, e.school_year_id, sy.name AS school_year_name,
                   e.grade_level, e.start_date, e.end_date, e.status, e.is_primary, e.enrollment_role, e.fte,
                   e.entry_code, e.exit_code, e.state_fields_json, e.edlink_id
            FROM dbo.enrollments e
            JOIN dbo.schools sc ON sc.id = e.school_id
            LEFT JOIN dbo.school_years sy ON sy.id = e.school_year_id
            """;

    private Optional<Enrollment> read(JdbcClient jdbc, long id) {
        return jdbc.sql(SELECT + " WHERE e.id = ?").param(id).query(EnrollmentService::map).optional();
    }

    private static Enrollment map(java.sql.ResultSet row, int n) throws java.sql.SQLException {
        long year = row.getLong("school_year_id");
        Long yearId = row.wasNull() ? null : year;
        return new Enrollment(
                row.getLong("id"),
                row.getLong("student_id"),
                row.getLong("school_id"),
                row.getString("school_name"),
                yearId,
                row.getString("school_year_name"),
                row.getString("grade_level"),
                row.getObject("start_date", LocalDate.class),
                row.getObject("end_date", LocalDate.class),
                row.getString("status"),
                row.getBoolean("is_primary"),
                row.getString("enrollment_role"),
                row.getBigDecimal("fte"),
                row.getString("entry_code"),
                row.getString("exit_code"),
                Db.parseObject(row.getString("state_fields_json")),
                row.getString("edlink_id"));
    }

    private static long insertRow(
            JdbcClient jdbc, long studentId, long schoolId, Long schoolYearId, String grade, LocalDate start,
            LocalDate end, String entryCode, String exitCode, BigDecimal fte, String role, boolean primary,
            Map<String, Object> stateFields, String edlinkId) {
        return Db.insertId(jdbc, """
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, end_date,
                    status, is_primary, enrollment_role, fte, entry_code, exit_code, state_fields_json, edlink_id, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSUTCDATETIME())
                """,
                studentId, schoolId, Db.bigint(schoolYearId), grade.trim(), start, Db.date(end),
                end == null ? "active" : "withdrawn", primary, role, fte, Db.text(Db.clean(entryCode)),
                Db.text(Db.clean(exitCode)), Db.writeObject(stateFields), Db.text(Db.clean(edlinkId)));
    }

    private static void closeRow(JdbcClient jdbc, long enrollmentId, LocalDate end, String exitCode, String status) {
        jdbc.sql("UPDATE dbo.enrollments SET end_date = ?, exit_code = ?, status = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")
                .params(end, exitCode, status, enrollmentId)
                .update();
    }

    private static boolean studentExists(JdbcClient jdbc, long id) {
        return count(jdbc, "SELECT COUNT(*) FROM dbo.students WHERE id = ?", id) > 0;
    }

    private static boolean schoolExists(JdbcClient jdbc, long id) {
        return count(jdbc, "SELECT COUNT(*) FROM dbo.schools WHERE id = ? AND active = 1", id) > 0;
    }

    /** The given school year, or the current one when none is given; null when there is no such year. */
    private static Long resolveSchoolYear(JdbcClient jdbc, Long given) {
        var ids = given != null
                ? jdbc.sql("SELECT id FROM dbo.school_years WHERE id = ?").param(given).query(Long.class).list()
                : jdbc.sql("SELECT id FROM dbo.school_years WHERE is_current = 1").query(Long.class).list();
        return ids.isEmpty() ? null : ids.get(0);
    }

    private static long count(JdbcClient jdbc, String sql, Object... params) {
        return jdbc.sql(sql).params(params).query(Long.class).single();
    }
}
