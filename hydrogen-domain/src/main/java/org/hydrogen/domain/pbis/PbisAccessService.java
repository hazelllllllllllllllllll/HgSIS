package org.hydrogen.domain.pbis;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.pbis.PbisModels.SchoolAccess;
import org.hydrogen.domain.pbis.PbisModels.WorkspaceAccess;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * School-scoped RBAC evaluator for PBIS Points, School Store, CICO Check-Ins, and PBIS Equity ({@code V091}).
 *
 * <p>Evaluates {@code pbis.award} and {@code pbis.manage} for active users and active role assignments
 * scoped to the target school (or district-wide when {@code user_role_assignments.school_id IS NULL}).
 * Supports all PBIS roles including {@code teacher}, {@code counselor}, {@code interventionist},
 * {@code school_admin}, and {@code district_admin}.
 */
public class PbisAccessService {

    public static final String PERM_PBIS_AWARD = "pbis.award";
    public static final String PERM_PBIS_MANAGE = "pbis.manage";

    private final StudentScopeService studentScope;

    public PbisAccessService(StudentScopeService studentScope) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
    }

    public SchoolAccess accessForSchool(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || schoolId <= 0) {
            return SchoolAccess.none();
        }

        List<String> perms = JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT rp.permission_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.users AS u
                          ON u.id = ura.user_id
                         AND u.status COLLATE DATABASE_DEFAULT = N'active'
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND (ura.school_id IS NULL OR ura.school_id = ?)
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (N'pbis.award', N'pbis.manage')
                        """)
                .params(actorUserId, schoolId)
                .query(String.class)
                .list();

        boolean canAward = false;
        boolean canManage = false;
        for (String perm : perms) {
            if (PERM_PBIS_AWARD.equals(perm)) {
                canAward = true;
            } else if (PERM_PBIS_MANAGE.equals(perm)) {
                canAward = true;
                canManage = true;
            }
        }
        return new SchoolAccess(canAward, canManage);
    }

    public WorkspaceAccess workspaceAccessFor(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return WorkspaceAccess.none();
        }

        record Row(Long schoolId, String permissionKey) {}
        List<Row> rows = JdbcClient.create(ds)
                .sql("""
                        SELECT ura.school_id, rp.permission_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.users AS u
                          ON u.id = ura.user_id
                         AND u.status COLLATE DATABASE_DEFAULT = N'active'
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (N'pbis.award', N'pbis.manage')
                        """)
                .param(actorUserId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    boolean wasNull = rs.wasNull();
                    return new Row(wasNull ? null : s, rs.getString("permission_key"));
                })
                .list();

        boolean canAward = false;
        boolean canManage = false;
        boolean districtWideAward = false;
        boolean districtWideManage = false;
        Set<Long> awardSchools = new LinkedHashSet<>();
        Set<Long> manageSchools = new LinkedHashSet<>();

        for (Row row : rows) {
            if (PERM_PBIS_AWARD.equals(row.permissionKey())) {
                canAward = true;
                if (row.schoolId() == null) {
                    districtWideAward = true;
                } else {
                    awardSchools.add(row.schoolId());
                }
            } else if (PERM_PBIS_MANAGE.equals(row.permissionKey())) {
                canAward = true;
                canManage = true;
                if (row.schoolId() == null) {
                    districtWideAward = true;
                    districtWideManage = true;
                } else {
                    awardSchools.add(row.schoolId());
                    manageSchools.add(row.schoolId());
                }
            }
        }

        return new WorkspaceAccess(
                canAward,
                canManage,
                districtWideAward,
                districtWideManage,
                awardSchools,
                manageSchools);
    }

    public List<Long> accessibleSchoolIds(DataSource ds, long actorUserId) {
        WorkspaceAccess access = workspaceAccessFor(ds, actorUserId);
        if (!access.hasAnyAccess()) {
            return List.of();
        }
        Set<Long> scoped = new LinkedHashSet<>(access.awardSchoolIds());
        scoped.addAll(access.manageSchoolIds());
        return resolveActiveSchools(
                JdbcClient.create(ds),
                access.districtWideAward() || access.districtWideManage(),
                scoped);
    }

    public List<Long> manageableSchoolIds(DataSource ds, long actorUserId) {
        WorkspaceAccess access = workspaceAccessFor(ds, actorUserId);
        if (!access.canManage()) {
            return List.of();
        }
        return resolveActiveSchools(
                JdbcClient.create(ds),
                access.districtWideManage(),
                access.manageSchoolIds());
    }

    public SchoolAccess requireAward(DataSource ds, long actorUserId, long schoolId) {
        SchoolAccess access = accessForSchool(ds, actorUserId, schoolId);
        if (!access.canAward()) {
            throw new SecurityException("Not authorized to award PBIS points or CICO check-ins for school " + schoolId);
        }
        return access;
    }

    public SchoolAccess requireManage(DataSource ds, long actorUserId, long schoolId) {
        SchoolAccess access = accessForSchool(ds, actorUserId, schoolId);
        if (!access.canManage()) {
            throw new SecurityException("Not authorized to manage PBIS settings, store, or equity for school " + schoolId);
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
}
