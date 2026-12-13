package org.hydrogen.domain.enrollment;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Households: the address a student lives at and who lives there. Editing the address changes it for
 * everyone in the household and clears {@code residency_verified_on}, since a new address has not been
 * verified. A student who lives somewhere else is moved to another household, not given a new address.
 *
 * <p>Each call is one transaction run as the signed-in person. {@code household_members} has no audit
 * trigger, so membership changes are written to {@code record_changes} by {@link ManualAudit}.
 */
public final class HouseholdService {

    public List<Household> forStudent(DataSource ds, long studentId) {
        return forStudent(ds, studentId, ScopeFilter.UNRESTRICTED);
    }

    public List<Household> forStudent(DataSource ds, long studentId, ScopeFilter scope) {
        Objects.requireNonNull(scope, "scope");
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Household> households = new ArrayList<>();
        var rows = jdbc.sql("""
                SELECT h.id, h.street_line_1, h.street_line_2, h.city, h.state_code, h.postal_code, h.residency_verified_on
                FROM dbo.households h
                WHERE h.id IN (SELECT household_id FROM dbo.household_members WHERE student_id = ?)
                ORDER BY h.id
                """).param(studentId).query((row, n) -> {
                    Map<String, Object> values = new LinkedHashMap<>();
                    values.put("id", row.getLong("id"));
                    values.put("street1", row.getString("street_line_1"));
                    values.put("street2", row.getString("street_line_2"));
                    values.put("city", row.getString("city"));
                    values.put("state", row.getString("state_code"));
                    values.put("postal", row.getString("postal_code"));
                    values.put("verified", row.getObject("residency_verified_on", LocalDate.class));
                    return values;
                }).list();
        for (Map<String, Object> row : rows) {
            long id = (Long) row.get("id");
            List<Object> memberParams = new ArrayList<>();
            memberParams.add(id);
            StringBuilder memberSql = new StringBuilder("""
                    SELECT m.id, m.student_id, m.guardian_id,
                           COALESCE(s.first_name, g.first_name) AS first_name, COALESCE(s.last_name, g.last_name) AS last_name
                    FROM dbo.household_members m
                    LEFT JOIN dbo.students s ON s.id = m.student_id
                    LEFT JOIN dbo.guardians g ON g.id = m.guardian_id
                    WHERE m.household_id = ?""");
            if (!scope.isUnrestricted()) {
                memberSql.append(" AND (m.student_id IS NULL OR m.student_id = ? OR ").append(scope.sql()).append(")");
                memberParams.add(studentId);
                memberParams.addAll(scope.params());
            }
            memberSql.append(" ORDER BY CASE WHEN m.student_id IS NULL THEN 1 ELSE 0 END, last_name, first_name, m.id");
            List<HouseholdMember> members = jdbc.sql(memberSql.toString()).params(memberParams).query((r, n) -> {
                        long student = r.getLong("student_id");
                        Long memberStudent = r.wasNull() ? null : student;
                        long guardian = r.getLong("guardian_id");
                        Long memberGuardian = r.wasNull() ? null : guardian;
                        return new HouseholdMember(r.getLong("id"), memberStudent, memberGuardian, r.getString("first_name"),
                                r.getString("last_name"));
                    }).list();
            households.add(new Household(id, (String) row.get("street1"), (String) row.get("street2"), (String) row.get("city"),
                    (String) row.get("state"), (String) row.get("postal"), (LocalDate) row.get("verified"), members));
        }
        return households;
    }

    /** Makes a household at this address with the student in it. Returns the household's id. */
    public ServiceResult<Long> create(DataSource ds, long actor, long studentId, AddressInput address) {
        Objects.requireNonNull(address, "address");
        return write(ds, new ArrayList<>(addressProblems(address)), jdbc -> {
            if (!exists(jdbc, "students", studentId)) {
                return ServiceResult.<Long>failed("studentId", "That student was not found.");
            }
            return Db.audited(ds, actor, () -> {
                long id = Db.insertId(jdbc, """
                        INSERT INTO dbo.households (street_line_1, street_line_2, city, state_code, postal_code, updated_at)
                        VALUES (?, ?, ?, ?, ?, SYSUTCDATETIME())
                        """, Db.clean(address.street1()), Db.text(Db.clean(address.street2())), Db.text(Db.clean(address.city())),
                        Db.text(Db.clean(address.stateCode())), Db.text(Db.clean(address.postalCode())));
                addMember(jdbc, actor, id, studentId);
                return ServiceResult.ok(id);
            });
        });
    }

    /** Puts a student in a household (they may then live in more than one until one is removed with a move). */
    public ServiceResult<Void> addStudent(DataSource ds, long actor, long householdId, long studentId) {
        return write(ds, new ArrayList<>(), jdbc -> {
            if (!exists(jdbc, "households", householdId)) {
                return ServiceResult.<Void>failed("householdId", "That household was not found.");
            }
            if (!exists(jdbc, "students", studentId)) {
                return ServiceResult.<Void>failed("studentId", "That student was not found.");
            }
            Db.audited(ds, actor, () -> {
                addMember(jdbc, actor, householdId, studentId);
                return null;
            });
            return ServiceResult.ok(null);
        });
    }

    /** Changes the address for everyone in the household and clears the residency check. */
    public ServiceResult<Void> updateAddress(DataSource ds, long actor, long householdId, AddressInput address) {
        Objects.requireNonNull(address, "address");
        return write(ds, new ArrayList<>(addressProblems(address)), jdbc -> {
            if (!exists(jdbc, "households", householdId)) {
                return ServiceResult.<Void>failed("householdId", "That household was not found.");
            }
            Db.audited(ds, actor, () -> jdbc.sql("""
                    UPDATE dbo.households SET street_line_1 = ?, street_line_2 = ?, city = ?, state_code = ?, postal_code = ?,
                        residency_verified_on = NULL, updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """).params(Db.clean(address.street1()), Db.text(Db.clean(address.street2())), Db.text(Db.clean(address.city())),
                            Db.text(Db.clean(address.stateCode())), Db.text(Db.clean(address.postalCode())), householdId)
                    .update());
            return ServiceResult.ok(null);
        });
    }

    /** This student now lives in another existing household: leaves every household they are in and joins that one. */
    public ServiceResult<Void> moveStudent(DataSource ds, long actor, long studentId, long toHouseholdId) {
        return write(ds, new ArrayList<>(), jdbc -> {
            if (!exists(jdbc, "households", toHouseholdId)) {
                return ServiceResult.<Void>failed("householdId", "That household was not found.");
            }
            if (!exists(jdbc, "students", studentId)) {
                return ServiceResult.<Void>failed("studentId", "That student was not found.");
            }
            Db.audited(ds, actor, () -> {
                List<Long> memberships = jdbc.sql("SELECT id FROM dbo.household_members WHERE student_id = ? AND household_id <> ?")
                        .params(studentId, toHouseholdId).query(Long.class).list();
                for (long membership : memberships) {
                    Map<String, Object> before = ManualAudit.snapshot(jdbc, "household_members", membership);
                    jdbc.sql("DELETE FROM dbo.household_members WHERE id = ?").param(membership).update();
                    ManualAudit.deleted(jdbc, "household_members", membership, before, actor);
                }
                long already = jdbc.sql("SELECT COUNT(*) FROM dbo.household_members WHERE student_id = ? AND household_id = ?")
                        .params(studentId, toHouseholdId).query(Long.class).single();
                if (already == 0) {
                    addMember(jdbc, actor, toHouseholdId, studentId);
                }
                return null;
            });
            return ServiceResult.ok(null);
        });
    }

    // ---- internals ------------------------------------------------------------------------------------

    private static void addMember(JdbcClient jdbc, long actor, long householdId, long studentId) {
        long id = Db.insertId(jdbc, "INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)", householdId, studentId);
        ManualAudit.inserted(jdbc, "household_members", id, actor);
    }

    private static List<Problem> addressProblems(AddressInput a) {
        List<Problem> problems = new ArrayList<>();
        if (Db.clean(a.street1()) == null) {
            problems.add(Problem.of("street1", "Enter the street address."));
        }
        tooLong(problems, "street1", a.street1(), 200);
        tooLong(problems, "street2", a.street2(), 200);
        tooLong(problems, "city", a.city(), 100);
        tooLong(problems, "postalCode", a.postalCode(), 10);
        String state = Db.clean(a.stateCode());
        if (state != null && !state.matches("[A-Za-z]{2}")) {
            problems.add(Problem.of("stateCode", "Use the two-letter state code, such as MI."));
        }
        return problems;
    }

    private static void tooLong(List<Problem> problems, String field, String value, int max) {
        if (value != null && value.trim().length() > max) {
            problems.add(Problem.of(field, "That is longer than " + max + " characters."));
        }
    }

    private static <T> ServiceResult<T> write(
            DataSource ds, List<Problem> problems, java.util.function.Function<JdbcClient, ServiceResult<T>> work) {
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        try {
            return new TransactionTemplate(new DataSourceTransactionManager(ds)).execute(status -> work.apply(jdbc));
        } catch (RuntimeException e) {
            Problem problem = Db.asProblem(e);
            if (problem == null) {
                throw e;
            }
            return ServiceResult.failed(List.of(problem));
        }
    }

    private static boolean exists(JdbcClient jdbc, String table, long id) {
        return jdbc.sql("SELECT COUNT(*) FROM dbo." + table + " WHERE id = ?").param(id).query(Long.class).single() > 0;
    }
}
