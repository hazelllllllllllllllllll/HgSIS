package org.hydrogen.domain.portals;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Authorization and school-scope evaluator for Student Portal Accounts ({@code V044}, Track 2A).
 *
 * <p>Reads active, non-expired {@code dbo.user_role_assignments} joined to active {@code dbo.users} and
 * {@code dbo.role_permissions}:
 * <ul>
 *   <li>Write / bulk management requires {@code portals.student_accounts_manage};</li>
 *   <li>Read-only visibility on a student's portal-access tab is granted by either
 *       {@code portals.student_accounts_manage} or {@code portals.invitations_manage}.</li>
 * </ul>
 */
public final class StudentPortalAccountAccessService {

    public static final String PERM_STUDENT_ACCOUNTS_MANAGE = "portals.student_accounts_manage";
    public static final String PERM_INVITATIONS_MANAGE = "portals.invitations_manage";

    /** Resolved school scope for a student portal permission check. */
    public record SchoolScope(boolean districtWide, Set<Long> schoolIds) {

        public static final SchoolScope NONE = new SchoolScope(false, Set.of());

        public SchoolScope {
            schoolIds = Set.copyOf(Objects.requireNonNull(schoolIds, "schoolIds"));
        }

        public boolean hasAccess() {
            return districtWide || !schoolIds.isEmpty();
        }

        public boolean covers(Long schoolId) {
            if (districtWide) {
                return true;
            }
            return schoolId != null && schoolIds.contains(schoolId);
        }

        public SchoolScope merge(SchoolScope other) {
            if (other == null || !other.hasAccess()) {
                return this;
            }
            if (!hasAccess()) {
                return other;
            }
            if (districtWide || other.districtWide()) {
                return new SchoolScope(true, Set.of());
            }
            Set<Long> merged = new LinkedHashSet<>(schoolIds);
            merged.addAll(other.schoolIds());
            return new SchoolScope(false, merged);
        }
    }

    /** Schools where {@code userId} holds active {@code portals.student_accounts_manage}. */
    public SchoolScope manageScope(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return SchoolScope.NONE;
        }
        return scopeFor(JdbcClient.create(ds), userId, Set.of(PERM_STUDENT_ACCOUNTS_MANAGE));
    }

    /**
     * Schools where {@code userId} holds active {@code portals.student_accounts_manage} OR
     * {@code portals.invitations_manage}.
     */
    public SchoolScope viewScope(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return SchoolScope.NONE;
        }
        return scopeFor(JdbcClient.create(ds), userId, Set.of(PERM_STUDENT_ACCOUNTS_MANAGE, PERM_INVITATIONS_MANAGE));
    }

    /** Whether {@code userId} may enable, update, or revoke the portal account of {@code studentId}. */
    public boolean canManageStudent(DataSource ds, long userId, long studentId) {
        SchoolScope scope = manageScope(ds, userId);
        if (!scope.hasAccess()) {
            return false;
        }
        return scopeCoversStudent(JdbcClient.create(ds), scope, studentId);
    }

    /** Whether {@code userId} may view the portal access tab of {@code studentId}. */
    public boolean canViewStudent(DataSource ds, long userId, long studentId) {
        SchoolScope scope = viewScope(ds, userId);
        if (!scope.hasAccess()) {
            return false;
        }
        return scopeCoversStudent(JdbcClient.create(ds), scope, studentId);
    }

    public SchoolScope requireManageScope(DataSource ds, long userId, Long targetSchoolId) {
        SchoolScope scope = manageScope(ds, userId);
        if (!scope.hasAccess()) {
            throw new StudentPortalAccessDeniedException(
                    "You do not have permission to manage student portal accounts.");
        }
        if (targetSchoolId != null && !scope.covers(targetSchoolId)) {
            throw new StudentPortalAccessDeniedException(
                    "You do not have student portal management scope for the selected school.");
        }
        return scope;
    }

    public void requireManageStudent(DataSource ds, long userId, long studentId) {
        if (!canManageStudent(ds, userId, studentId)) {
            throw new StudentPortalAccessDeniedException(
                    "You do not have permission to manage this student's portal account.");
        }
    }

    public void requireViewStudent(DataSource ds, long userId, long studentId) {
        if (!canViewStudent(ds, userId, studentId)) {
            throw new StudentPortalAccessDeniedException(
                    "You do not have permission to view this student's portal account.");
        }
    }

    private static boolean scopeCoversStudent(JdbcClient jdbc, SchoolScope scope, long studentId) {
        if (studentId <= 0) {
            return false;
        }
        List<Long> schoolIds = jdbc.sql("""
                        SELECT s.school_id AS school_id
                        FROM dbo.students AS s
                        WHERE s.id = ?
                        UNION
                        SELECT e.school_id AS school_id
                        FROM dbo.enrollments AS e
                        WHERE e.student_id = ?
                          AND e.is_primary = 1
                          AND e.end_date IS NULL
                        """)
                .params(studentId, studentId)
                .query(Long.class)
                .list();
        if (schoolIds.isEmpty()) {
            return false;
        }
        if (scope.districtWide()) {
            return true;
        }
        for (Long sid : schoolIds) {
            if (scope.covers(sid)) {
                return true;
            }
        }
        return false;
    }

    private static SchoolScope scopeFor(JdbcClient jdbc, long userId, Set<String> permissionKeys) {
        if (permissionKeys.isEmpty()) {
            return SchoolScope.NONE;
        }
        String placeholders = String.join(", ", permissionKeys.stream().map(k -> "?").toList());
        String sql = """
                SELECT ura.school_id
                FROM dbo.user_role_assignments AS ura
                JOIN dbo.roles AS r ON r.id = ura.role_id
                JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND rp.permission_key IN (""" + placeholders + ")";

        var spec = jdbc.sql(sql).param(userId);
        for (String key : permissionKeys) {
            spec = spec.param(key);
        }
        boolean[] districtWide = {false};
        Set<Long> schools = new LinkedHashSet<>();
        spec.query((rs, n) -> {
            long sid = rs.getLong("school_id");
            if (rs.wasNull()) {
                districtWide[0] = true;
            } else {
                schools.add(sid);
            }
            return null;
        }).list();

        if (districtWide[0]) {
            return new SchoolScope(true, Set.of());
        }
        return schools.isEmpty() ? SchoolScope.NONE : new SchoolScope(false, schools);
    }
}
