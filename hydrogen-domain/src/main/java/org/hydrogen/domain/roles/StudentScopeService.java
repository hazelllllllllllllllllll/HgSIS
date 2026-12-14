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

    private record Grant(Long schoolId, RoleReach reach, boolean canEdit, boolean canRecordEnrollment) {}

    private record Predicate(String sql, List<Object> params) {}

    /**
     * A parameterized SQL predicate on {@code dbo.students s} describing which students a user may view.
     * Callers append {@link #sql()} inside a {@code WHERE} clause and bind {@link #params()} in order.
     */
    public record ScopeFilter(String sql, List<Object> params) {

        /** Matches every student in the district (district-wide {@code all_enrollments} reach). */
        public static final ScopeFilter UNRESTRICTED = new ScopeFilter("1 = 1", List.of());

        /** Matches no student at all. */
        public static final ScopeFilter NONE = new ScopeFilter("1 = 0", List.of());

        public ScopeFilter {
            Objects.requireNonNull(sql, "sql");
            params = List.copyOf(Objects.requireNonNull(params, "params"));
        }

        public boolean isUnrestricted() {
            return "1 = 1".equals(sql);
        }

        public boolean isNone() {
            return "1 = 0".equals(sql);
        }
    }

    /** SQL predicate on {@code dbo.students s} matching every student this user may view. */
    public ScopeFilter viewFilter(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        List<Grant> userGrants = grants(JdbcClient.create(ds), userId);
        for (Grant grant : userGrants) {
            if (grant.reach() == RoleReach.ALL_ENROLLMENTS && grant.schoolId() == null) {
                return ScopeFilter.UNRESTRICTED;
            }
        }
        Predicate predicate = predicateFor(userGrants, userId, false);
        return predicate == null ? ScopeFilter.NONE : new ScopeFilter(predicate.sql(), predicate.params());
    }

    /** Whether the user holds any active role that can create or enroll students at any school. */
    public boolean canCreateAnyStudent(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        return grants(JdbcClient.create(ds), userId).stream().anyMatch(StudentScopeService::canCreateGrant);
    }

    /** Whether the user holds an active role that can create or enroll a student at {@code schoolId}. */
    public boolean canCreateAtSchool(DataSource ds, long userId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        return grants(JdbcClient.create(ds), userId).stream()
                .filter(StudentScopeService::canCreateGrant)
                .anyMatch(g -> g.schoolId() == null || g.schoolId().longValue() == schoolId);
    }

    /**
     * Whether the user holds an active role with {@code enrollment_codes.record} covering {@code schoolId}
     * (required for enrolling, changing, transferring, or withdrawing enrollments).
     */
    public boolean canRecordEnrollmentAtSchool(DataSource ds, long userId, long schoolId) {
        return canCreateAtSchool(ds, userId, schoolId);
    }

    /** Whether the user may see the given guardian (district-wide reach, or linked to at least one in-scope student). */
    public boolean canViewGuardian(DataSource ds, long userId, long guardianId) {
        ScopeFilter filter = viewFilter(ds, userId);
        if (filter.isUnrestricted()) {
            return true;
        }
        if (filter.isNone()) {
            return false;
        }
        List<Object> params = new ArrayList<>();
        params.add(guardianId);
        params.addAll(filter.params());
        return JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.student_guardians sg JOIN dbo.students s ON s.id = sg.student_id "
                        + "WHERE sg.guardian_id = ? AND " + filter.sql())
                .params(params)
                .query(Integer.class)
                .single() > 0;
    }

    /** Whether the user may see the given household (district-wide reach, or home to at least one in-scope student). */
    public boolean canViewHousehold(DataSource ds, long userId, long householdId) {
        ScopeFilter filter = viewFilter(ds, userId);
        if (filter.isUnrestricted()) {
            return true;
        }
        if (filter.isNone()) {
            return false;
        }
        List<Object> params = new ArrayList<>();
        params.add(householdId);
        params.addAll(filter.params());
        return JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.household_members hm JOIN dbo.students s ON s.id = hm.student_id "
                        + "WHERE hm.household_id = ? AND " + filter.sql())
                .params(params)
                .query(Integer.class)
                .single() > 0;
    }

    private static boolean canCreateGrant(Grant grant) {
        return grant.canEdit()
                && grant.canRecordEnrollment()
                && (grant.reach() == RoleReach.OPEN_ENROLLMENTS || grant.reach() == RoleReach.ALL_ENROLLMENTS);
    }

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
        Predicate predicate = predicateFor(grants(jdbc, userId), userId, false);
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
        Predicate predicate = predicateFor(grants(jdbc, userId), userId, editing);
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
                                   AS can_edit,
                               CASE WHEN EXISTS (SELECT 1 FROM dbo.role_permissions rp
                                                 WHERE rp.role_id = r.id AND rp.permission_key = ?) THEN 1 ELSE 0 END
                                   AS can_record_enrollment
                        FROM dbo.user_role_assignments a
                        JOIN dbo.roles r ON r.id = a.role_id
                        JOIN dbo.users u ON u.id = a.user_id AND u.status = N'active'
                        WHERE a.user_id = ?
                          AND a.active = 1
                          AND (a.ended_at IS NULL OR a.ended_at > SYSUTCDATETIME())""")
                .params(PermissionCatalog.STUDENTS_EDIT_DETAILS, PermissionCatalog.ENROLLMENT_CODES_RECORD, userId)
                .query((rs, n) -> {
                    long school = rs.getLong("school_id");
                    return new Grant(rs.wasNull() ? null : school, RoleReach.fromDb(rs.getString("reach")),
                            rs.getInt("can_edit") == 1, rs.getInt("can_record_enrollment") == 1);
                })
                .list();
    }

    /** One SQL condition on {@code dbo.students s} that is true when any usable grant reaches the student; null if none can. */
    private static Predicate predicateFor(List<Grant> grants, long userId, boolean editing) {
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
                            + "AND e.end_date IS NULL"
                            + " AND (e.is_primary = 1 OR e.enrollment_role <> N'center_program')"
                            + school + ")");
                    if (grant.schoolId() != null) {
                        params.add(grant.schoolId());
                    }
                }
                case ALL_ENROLLMENTS -> {
                    if (grant.schoolId() == null) {
                        alternatives.add("1 = 1");
                    } else {
                        alternatives.add("EXISTS (SELECT 1 FROM dbo.enrollments e WHERE e.student_id = s.id "
                                + "AND e.school_id = ?"
                                + " AND (e.is_primary = 1 OR e.enrollment_role <> N'center_program')"
                                + " AND (e.end_date IS NULL OR e.school_year_id = "
                                + "(SELECT sy.id FROM dbo.school_years sy WHERE sy.is_current = 1)))");
                        params.add(grant.schoolId());
                    }
                }
                case CASELOAD -> {
                    if (grant.schoolId() == null) {
                        alternatives.add("EXISTS (SELECT 1 FROM sis_internal.student_in_counselor_caseload(s.id, ?, NULL, NULL))");
                        params.add(userId);
                    } else {
                        alternatives.add("EXISTS (SELECT 1 FROM sis_internal.student_in_counselor_caseload(s.id, ?, ?, NULL))");
                        params.add(userId);
                        params.add(grant.schoolId());
                    }
                }
                default -> {
                    // own_classes, iep_caseload and none cover no one here.
                }
            }
        }
        return alternatives.isEmpty() ? null : new Predicate("(" + String.join(" OR ", alternatives) + ")", params);
    }
}
