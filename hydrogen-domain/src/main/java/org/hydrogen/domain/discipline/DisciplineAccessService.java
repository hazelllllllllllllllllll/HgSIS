package org.hydrogen.domain.discipline;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * FERPA/IDEA access control for the Discipline &amp; Behavior module using existing {@code V004} permission keys:
 * <ul>
 *   <li>Manage/write incidents &amp; actions: active role holding {@code staff.manage} ({@code district_admin},
 *       {@code school_admin}), scoped to their assigned school(s) or district-wide.</li>
 *   <li>View desk / student discipline history: active role holding {@code staff.manage} OR
 *       {@code sped.view_plans} (allowing {@code sped_director} to monitor IDEA 10-day removal thresholds),
 *       always intersected with {@link StudentScopeService#canView}.</li>
 *   <li>Classroom teachers, attendance clerks, registrars, and host-school staff are strictly denied (403).</li>
 * </ul>
 */
public class DisciplineAccessService {

    private final StudentScopeService studentScope;

    public DisciplineAccessService(StudentScopeService studentScope) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
    }

    public record DeskAccess(
            boolean canView,
            boolean canManage,
            boolean districtWideView,
            Set<Long> viewableSchoolIds,
            boolean districtWideManage,
            Set<Long> manageableSchoolIds) {

        public boolean canViewSchool(long schoolId) {
            return canView && (districtWideView || viewableSchoolIds.contains(schoolId));
        }

        public boolean canManageSchool(long schoolId) {
            return canManage && (districtWideManage || manageableSchoolIds.contains(schoolId));
        }
    }

    public DeskAccess accessFor(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return new DeskAccess(false, false, false, Set.of(), false, Set.of());
        }
        record Row(Long schoolId, String permissionKey) {}
        List<Row> rows = JdbcClient.create(ds)
                .sql("""
                        SELECT ura.school_id, rp.permission_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND r.reach IN (N'open_enrollments', N'all_enrollments')
                          AND rp.permission_key IN (N'staff.manage', N'sped.view_plans')
                        """)
                .param(userId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    return new Row(rs.wasNull() ? null : s, rs.getString("permission_key"));
                })
                .list();

        boolean districtView = false;
        boolean districtManage = false;
        Set<Long> viewSchools = new LinkedHashSet<>();
        Set<Long> manageSchools = new LinkedHashSet<>();

        for (Row row : rows) {
            if ("staff.manage".equals(row.permissionKey())) {
                if (row.schoolId() == null) {
                    districtManage = true;
                    districtView = true;
                } else {
                    manageSchools.add(row.schoolId());
                    viewSchools.add(row.schoolId());
                }
            } else if ("sped.view_plans".equals(row.permissionKey())) {
                if (row.schoolId() == null) {
                    districtView = true;
                } else {
                    viewSchools.add(row.schoolId());
                }
            }
        }
        boolean canView = districtView || !viewSchools.isEmpty();
        boolean canManage = districtManage || !manageSchools.isEmpty();
        return new DeskAccess(
                canView, canManage, districtView, Set.copyOf(viewSchools), districtManage, Set.copyOf(manageSchools));
    }

    public boolean canViewStudent(DataSource ds, long userId, long studentId) {
        DeskAccess access = accessFor(ds, userId);
        return access.canView() && studentScope.canView(ds, userId, studentId);
    }

    public boolean canManageStudent(DataSource ds, long userId, long studentId, long schoolId) {
        DeskAccess access = accessFor(ds, userId);
        return access.canManageSchool(schoolId) && studentScope.canView(ds, userId, studentId);
    }
}
