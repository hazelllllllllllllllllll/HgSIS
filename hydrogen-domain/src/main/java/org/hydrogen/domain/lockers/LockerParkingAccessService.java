package org.hydrogen.domain.lockers;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.lockers.LockerParkingModels.SchoolAccess;
import org.hydrogen.domain.lockers.LockerParkingModels.WorkspaceAccess;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * School-scoped RBAC evaluator for Lockers and Parking Permits ({@code V087}).
 *
 * <p>Evaluates {@code lockers.view}, {@code lockers.manage}, {@code parking.view}, and
 * {@code parking.manage} for active users and active role assignments scoped to the target school
 * (or district-wide when {@code user_role_assignments.school_id IS NULL}). Roles with
 * {@code reach = 'none'} are strictly denied.
 */
public class LockerParkingAccessService {

    public static final String PERM_LOCKERS_VIEW = "lockers.view";
    public static final String PERM_LOCKERS_MANAGE = "lockers.manage";
    public static final String PERM_PARKING_VIEW = "parking.view";
    public static final String PERM_PARKING_MANAGE = "parking.manage";

    private final StudentScopeService studentScope;

    public LockerParkingAccessService(StudentScopeService studentScope) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
    }

    public SchoolAccess accessForSchool(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || schoolId <= 0) {
            return SchoolAccess.none(false);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        record Row(String reach, String permissionKey) {}
        List<Row> rows = jdbc.sql("""
                        SELECT r.reach, rp.permission_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status COLLATE DATABASE_DEFAULT = N'active'
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND (ura.school_id IS NULL OR ura.school_id = ?)
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (
                              N'lockers.view', N'lockers.manage', N'parking.view', N'parking.manage'
                          )
                        """)
                .params(actorUserId, schoolId)
                .query((rs, n) -> new Row(rs.getString("reach"), rs.getString("permission_key")))
                .list();

        boolean viewLockers = false;
        boolean manageLockers = false;
        boolean viewParking = false;
        boolean manageParking = false;
        boolean hasNonNoneReach = false;

        for (Row row : rows) {
            if ("none".equalsIgnoreCase(row.reach())) {
                continue;
            }
            hasNonNoneReach = true;
            switch (row.permissionKey()) {
                case PERM_LOCKERS_VIEW -> viewLockers = true;
                case PERM_LOCKERS_MANAGE -> {
                    viewLockers = true;
                    manageLockers = true;
                }
                case PERM_PARKING_VIEW -> viewParking = true;
                case PERM_PARKING_MANAGE -> {
                    viewParking = true;
                    manageParking = true;
                }
                default -> { /* ignore */ }
            }
        }

        boolean reachNoneOnly = !hasNonNoneReach && isReachNoneOnlyUser(jdbc, actorUserId);
        return new SchoolAccess(viewLockers, manageLockers, viewParking, manageParking, reachNoneOnly);
    }

    public WorkspaceAccess workspaceAccessFor(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return WorkspaceAccess.none(false);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        record Row(Long schoolId, String reach, String permissionKey) {}
        List<Row> rows = jdbc.sql("""
                        SELECT ura.school_id, r.reach, rp.permission_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status COLLATE DATABASE_DEFAULT = N'active'
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (
                              N'lockers.view', N'lockers.manage', N'parking.view', N'parking.manage'
                          )
                        """)
                .param(actorUserId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    boolean wasNull = rs.wasNull();
                    return new Row(wasNull ? null : s, rs.getString("reach"), rs.getString("permission_key"));
                })
                .list();

        boolean viewLockers = false;
        boolean manageLockers = false;
        boolean viewParking = false;
        boolean manageParking = false;
        boolean districtWideLockers = false;
        boolean districtWideParking = false;
        boolean hasNonNoneReach = false;
        Set<Long> lockerSchools = new LinkedHashSet<>();
        Set<Long> parkingSchools = new LinkedHashSet<>();

        for (Row row : rows) {
            if ("none".equalsIgnoreCase(row.reach())) {
                continue;
            }
            hasNonNoneReach = true;
            switch (row.permissionKey()) {
                case PERM_LOCKERS_VIEW -> {
                    viewLockers = true;
                    if (row.schoolId() == null) {
                        districtWideLockers = true;
                    } else {
                        lockerSchools.add(row.schoolId());
                    }
                }
                case PERM_LOCKERS_MANAGE -> {
                    viewLockers = true;
                    manageLockers = true;
                    if (row.schoolId() == null) {
                        districtWideLockers = true;
                    } else {
                        lockerSchools.add(row.schoolId());
                    }
                }
                case PERM_PARKING_VIEW -> {
                    viewParking = true;
                    if (row.schoolId() == null) {
                        districtWideParking = true;
                    } else {
                        parkingSchools.add(row.schoolId());
                    }
                }
                case PERM_PARKING_MANAGE -> {
                    viewParking = true;
                    manageParking = true;
                    if (row.schoolId() == null) {
                        districtWideParking = true;
                    } else {
                        parkingSchools.add(row.schoolId());
                    }
                }
                default -> { /* ignore */ }
            }
        }

        boolean reachNoneOnly = !hasNonNoneReach && isReachNoneOnlyUser(jdbc, actorUserId);
        return new WorkspaceAccess(
                viewLockers,
                manageLockers,
                viewParking,
                manageParking,
                reachNoneOnly,
                districtWideLockers,
                districtWideParking,
                lockerSchools,
                parkingSchools);
    }

    public List<Long> accessibleLockerSchoolIds(DataSource ds, long actorUserId) {
        WorkspaceAccess access = workspaceAccessFor(ds, actorUserId);
        if (!access.hasAnyLockerAccess()) {
            return List.of();
        }
        return resolveActiveSchools(JdbcClient.create(ds), access.districtWideLockers(), access.lockerSchoolIds());
    }

    public List<Long> accessibleParkingSchoolIds(DataSource ds, long actorUserId) {
        WorkspaceAccess access = workspaceAccessFor(ds, actorUserId);
        if (!access.hasAnyParkingAccess()) {
            return List.of();
        }
        return resolveActiveSchools(JdbcClient.create(ds), access.districtWideParking(), access.parkingSchoolIds());
    }

    public SchoolAccess requireLockerView(DataSource ds, long actorUserId, long schoolId) {
        SchoolAccess access = accessForSchool(ds, actorUserId, schoolId);
        if (!access.canViewLockers()) {
            throw new SecurityException("Not authorized to view lockers for school " + schoolId);
        }
        return access;
    }

    public SchoolAccess requireLockerManage(DataSource ds, long actorUserId, long schoolId) {
        SchoolAccess access = accessForSchool(ds, actorUserId, schoolId);
        if (!access.canManageLockers()) {
            throw new SecurityException("Not authorized to manage lockers for school " + schoolId);
        }
        return access;
    }

    public SchoolAccess requireParkingView(DataSource ds, long actorUserId, long schoolId) {
        SchoolAccess access = accessForSchool(ds, actorUserId, schoolId);
        if (!access.canViewParking()) {
            throw new SecurityException("Not authorized to view parking permits for school " + schoolId);
        }
        return access;
    }

    public SchoolAccess requireParkingManage(DataSource ds, long actorUserId, long schoolId) {
        SchoolAccess access = accessForSchool(ds, actorUserId, schoolId);
        if (!access.canManageParking()) {
            throw new SecurityException("Not authorized to manage parking permits for school " + schoolId);
        }
        return access;
    }

    public boolean canViewStudentRecord(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || studentId <= 0) {
            return false;
        }
        return studentScope.canView(ds, actorUserId, studentId);
    }

    private static List<Long> resolveActiveSchools(
            JdbcClient jdbc, boolean districtWide, Set<Long> scopedSchoolIds) {
        if (districtWide) {
            return jdbc.sql("SELECT id FROM dbo.schools WHERE active = 1 ORDER BY id")
                    .query(Long.class)
                    .list();
        }
        if (scopedSchoolIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(", ", scopedSchoolIds.stream().map(id -> "?").toList());
        return jdbc.sql("SELECT id FROM dbo.schools WHERE active = 1 AND id IN (" + placeholders + ") ORDER BY id")
                .params(List.copyOf(scopedSchoolIds))
                .query(Long.class)
                .list();
    }

    private static boolean isReachNoneOnlyUser(JdbcClient jdbc, long actorUserId) {
        record ReachCounts(int totalActive, int nonNoneActive) {}
        ReachCounts counts = jdbc.sql("""
                        SELECT COUNT(*) AS total_active,
                               SUM(CASE WHEN r.reach COLLATE DATABASE_DEFAULT <> N'none' THEN 1 ELSE 0 END) AS non_none_active
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status COLLATE DATABASE_DEFAULT = N'active'
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                        """)
                .param(actorUserId)
                .query((rs, n) -> new ReachCounts(rs.getInt("total_active"), rs.getInt("non_none_active")))
                .single();
        return counts.totalActive() > 0 && counts.nonNoneActive() == 0;
    }
}
