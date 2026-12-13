package org.hydrogen.domain.roles;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Which students a person can see and edit, from their active role assignments.
 *
 * <p>Each assignment carries its role's reach, at its school or district-wide:
 * <ul>
 *   <li>{@link RoleReach#OPEN_ENROLLMENTS}: students with an open enrollment ({@code end_date IS NULL}) at the
 *       school (at any school, when district-wide);
 *   <li>{@link RoleReach#ALL_ENROLLMENTS}: students with any enrollment at the school that is open or belongs
 *       to the current school year; district-wide, every student;
 *   <li>{@link RoleReach#OWN_CLASSES}, {@link RoleReach#CASELOAD}, {@link RoleReach#IEP_CASELOAD}: these depend
 *       on sections, counseling caseloads and IEP plans, which have no tables yet, so they cover no one until
 *       those tables exist. They never fall back to the whole school;
 *   <li>{@link RoleReach#NONE}: no one.
 * </ul>
 * A person can edit a student only through an assignment that both reaches the student and whose role holds
 * {@code students.edit_details}. Ended assignments reach nothing.
 *
 * <p>Stateless; the caller passes the district's {@link DataSource}, so a replica can serve these reads.
 */
@Component
public class StudentScopeService {

    private record Grant(Long schoolId, RoleReach reach, boolean canEdit) {}

    private record Predicate(String sql, List<Object> params) {}

    public boolean canView(DataSource ds, long userId, long studentId) {
        return matches(ds, userId, studentId, false);
    }

    public boolean canEdit(DataSource ds, long userId, long studentId) {
        return matches(ds, userId, studentId, true);
    }

    /** The ids of every student the person can see, in id order. */
    public List<Long> visibleStudentIds(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        Predicate predicate = predicateFor(grants(jdbc, userId), false);
        if (predicate == null) {
            return List.of();
        }
        return jdbc.sql("SELECT s.id FROM dbo.students s WHERE " + predicate.sql() + " ORDER BY s.id")
                .params(predicate.params())
                .query(Long.class)
                .list();
    }

    private boolean matches(DataSource ds, long userId, long studentId, boolean editing) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        Predicate predicate = predicateFor(grants(jdbc, userId), editing);
        if (predicate == null) {
            return false;
        }
        List<Object> params = new ArrayList<>();
        params.add(studentId);
        params.addAll(predicate.params());
        return jdbc.sql("SELECT COUNT(*) FROM dbo.students s WHERE s.id = ? AND " + predicate.sql())
                .params(params)
                .query(Integer.class)
                .single() > 0;
    }

    private static List<Grant> grants(JdbcClient jdbc, long userId) {
        return jdbc.sql("""
                        SELECT a.school_id, r.reach,
                               CASE WHEN EXISTS (SELECT 1 FROM dbo.role_permissions rp
                                                 WHERE rp.role_id = r.id AND rp.permission_key = ?) THEN 1 ELSE 0 END
                                   AS can_edit
                        FROM dbo.user_role_assignments a JOIN dbo.roles r ON r.id = a.role_id
                        WHERE a.user_id = ? AND a.active = 1""")
                .params(PermissionCatalog.STUDENTS_EDIT_DETAILS, userId)
                .query((rs, n) -> {
                    long school = rs.getLong("school_id");
                    return new Grant(rs.wasNull() ? null : school, RoleReach.fromDb(rs.getString("reach")),
                            rs.getInt("can_edit") == 1);
                })
                .list();
    }

    /** One SQL condition on {@code dbo.students s} that is true when any usable grant reaches the student; null if none can. */
    private static Predicate predicateFor(List<Grant> grants, boolean editing) {
        List<String> alternatives = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        for (Grant grant : grants) {
            if (editing && !grant.canEdit()) {
                continue;
            }
            switch (grant.reach()) {
                case OPEN_ENROLLMENTS -> {
                    String school = grant.schoolId() == null ? "" : " AND e.school_id = ?";
                    alternatives.add("EXISTS (SELECT 1 FROM dbo.enrollments e WHERE e.student_id = s.id "
                            + "AND e.end_date IS NULL" + school + ")");
                    if (grant.schoolId() != null) {
                        params.add(grant.schoolId());
                    }
                }
                case ALL_ENROLLMENTS -> {
                    if (grant.schoolId() == null) {
                        alternatives.add("1 = 1");
                    } else {
                        alternatives.add("EXISTS (SELECT 1 FROM dbo.enrollments e WHERE e.student_id = s.id "
                                + "AND e.school_id = ? AND (e.end_date IS NULL OR e.school_year_id = "
                                + "(SELECT sy.id FROM dbo.school_years sy WHERE sy.is_current = 1)))");
                        params.add(grant.schoolId());
                    }
                }
                default -> {
                    // own_classes, caseload, iep_caseload and none cover no one until their tables exist.
                }
            }
        }
        return alternatives.isEmpty() ? null : new Predicate("(" + String.join(" OR ", alternatives) + ")", params);
    }
}
