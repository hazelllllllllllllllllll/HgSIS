package org.hydrogen.domain.attendance;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.attendance.AttendanceAccessService.SchoolAccess;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Authorization & school/caseload scoping for Track 2B ({@code V045}):
 * {@code attendance.bulk_entry} and {@code attendance.truancy_manage}.
 *
 * <p>Reuses {@link AttendanceAccessService.SchoolAccess} and composes {@link StudentScopeService#viewFilter}
 * so counselors (whose built-in reach is {@code caseload}) only ever view and manage truancy records for
 * students within their assigned caseload, while school-wide attendance clerks and administrators cover
 * their assigned schools.
 */
public class AttendanceProductivityAccessService {

    public static final String PERM_BULK_ENTRY = "attendance.bulk_entry";
    public static final String PERM_TRUANCY_MANAGE = "attendance.truancy_manage";

    private final StudentScopeService studentScope;

    public AttendanceProductivityAccessService(StudentScopeService studentScope) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
    }

    /** Schools where the active user holds {@code attendance.bulk_entry}. */
    public SchoolAccess bulkEntryScope(DataSource ds, long userId) {
        return schoolAccessForPermission(ds, userId, PERM_BULK_ENTRY);
    }

    /** Schools where the active user holds {@code attendance.truancy_manage}. */
    public SchoolAccess truancyManageScope(DataSource ds, long userId) {
        return schoolAccessForPermission(ds, userId, PERM_TRUANCY_MANAGE);
    }

    /**
     * Whether the active user may update the district-wide singleton truancy policy.
     * Requires {@code attendance.truancy_manage} via a district-wide assignment or an admin role
     * ({@code district_admin} / {@code school_admin}).
     */
    public boolean canEditTruancyPolicy(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return false;
        }
        Integer count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.users u ON u.id = ura.user_id
                        JOIN dbo.roles r ON r.id = ura.role_id
                        JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status = N'active'
                          AND rp.permission_key = ?
                          AND (ura.school_id IS NULL OR r.role_key IN (N'district_admin', N'school_admin'))
                        """)
                .params(userId, PERM_TRUANCY_MANAGE)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    /**
     * Composes {@link StudentScopeService#viewFilter(DataSource, long)} for truancy queries so counselors
     * remain strictly bounded to their assigned caseload while clerks/admins see open/all enrollments.
     */
    public StudentScopeService.ScopeFilter truancyViewStudentFilter(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (!truancyManageScope(ds, userId).hasAny()) {
            return StudentScopeService.ScopeFilter.NONE;
        }
        return studentScope.viewFilter(ds, userId);
    }

    /** Whether the active user may view or mutate truancy records for {@code studentId} at {@code schoolId}. */
    public boolean canManageStudentTruancy(DataSource ds, long userId, long studentId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || studentId <= 0 || schoolId <= 0) {
            return false;
        }
        if (!truancyManageScope(ds, userId).covers(schoolId)) {
            return false;
        }
        return studentScope.canView(ds, userId, studentId);
    }

    private SchoolAccess schoolAccessForPermission(DataSource ds, long userId, String permissionKey) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return SchoolAccess.NONE;
        }
        List<Long> rows = JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT ura.school_id
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.users u ON u.id = ura.user_id
                        JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status = N'active'
                          AND rp.permission_key = ?
                        """)
                .params(userId, permissionKey)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    return rs.wasNull() ? null : schoolId;
                })
                .list();
        if (rows.isEmpty()) {
            return SchoolAccess.NONE;
        }
        Set<Long> schools = new LinkedHashSet<>();
        for (Long schoolId : rows) {
            if (schoolId == null) {
                return new SchoolAccess(true, Set.of());
            }
            schools.add(schoolId);
        }
        return new SchoolAccess(false, schools);
    }
}
