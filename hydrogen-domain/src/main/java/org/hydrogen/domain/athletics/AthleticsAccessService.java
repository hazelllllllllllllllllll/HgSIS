package org.hydrogen.domain.athletics;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.athletics.AthleticsModels.SchoolAccess;
import org.hydrogen.domain.athletics.AthleticsModels.WorkspaceAccess;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * School-scoped RBAC evaluator for Athletics/Activities Teams, Non-Clinical Clearances,
 * Coach Eligibility Sheets, and MHSAA Weekly Audits ({@code V092}).
 *
 * <p>Evaluates {@code athletics.manage}, {@code athletics.coach_sheet}, and
 * {@code athletics.clearances_verify} for active users and active role assignments scoped
 * to the target school (or district-wide when {@code user_role_assignments.school_id IS NULL}).
 */
public class AthleticsAccessService {

    public static final String PERM_ATHLETICS_MANAGE = "athletics.manage";
    public static final String PERM_ATHLETICS_COACH_SHEET = "athletics.coach_sheet";
    public static final String PERM_ATHLETICS_CLEARANCES_VERIFY = "athletics.clearances_verify";
    public static final String PERM_ROLLOVER_FINANCIAL = "rollover.financial";

    private final StudentScopeService studentScope;

    public AthleticsAccessService(StudentScopeService studentScope) {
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
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (
                              N'athletics.manage',
                              N'athletics.coach_sheet',
                              N'athletics.clearances_verify'
                          )
                        """)
                .params(actorUserId, schoolId)
                .query(String.class)
                .list();

        boolean canManage = false;
        boolean canViewCoachSheet = false;
        boolean canVerifyClearances = false;
        for (String perm : perms) {
            if (PERM_ATHLETICS_MANAGE.equals(perm)) {
                canManage = true;
                canViewCoachSheet = true;
            } else if (PERM_ATHLETICS_COACH_SHEET.equals(perm)) {
                canViewCoachSheet = true;
            } else if (PERM_ATHLETICS_CLEARANCES_VERIFY.equals(perm)) {
                canVerifyClearances = true;
            }
        }
        return new SchoolAccess(canManage, canViewCoachSheet, canVerifyClearances);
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
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (
                              N'athletics.manage',
                              N'athletics.coach_sheet',
                              N'athletics.clearances_verify'
                          )
                        """)
                .param(actorUserId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    boolean wasNull = rs.wasNull();
                    return new Row(wasNull ? null : s, rs.getString("permission_key"));
                })
                .list();

        boolean canManage = false;
        boolean canViewCoachSheet = false;
        boolean canVerifyClearances = false;
        boolean districtWideManage = false;
        boolean districtWideCoachSheet = false;
        boolean districtWideClearances = false;
        Set<Long> manageSchools = new LinkedHashSet<>();
        Set<Long> coachSheetSchools = new LinkedHashSet<>();
        Set<Long> clearanceSchools = new LinkedHashSet<>();

        for (Row row : rows) {
            if (PERM_ATHLETICS_MANAGE.equals(row.permissionKey())) {
                canManage = true;
                canViewCoachSheet = true;
                if (row.schoolId() == null) {
                    districtWideManage = true;
                    districtWideCoachSheet = true;
                } else {
                    manageSchools.add(row.schoolId());
                    coachSheetSchools.add(row.schoolId());
                }
            } else if (PERM_ATHLETICS_COACH_SHEET.equals(row.permissionKey())) {
                canViewCoachSheet = true;
                if (row.schoolId() == null) {
                    districtWideCoachSheet = true;
                } else {
                    coachSheetSchools.add(row.schoolId());
                }
            } else if (PERM_ATHLETICS_CLEARANCES_VERIFY.equals(row.permissionKey())) {
                canVerifyClearances = true;
                if (row.schoolId() == null) {
                    districtWideClearances = true;
                } else {
                    clearanceSchools.add(row.schoolId());
                }
            }
        }

        return new WorkspaceAccess(
                canManage,
                canViewCoachSheet,
                canVerifyClearances,
                districtWideManage,
                districtWideCoachSheet,
                districtWideClearances,
                manageSchools,
                coachSheetSchools,
                clearanceSchools);
    }

    public List<Long> accessibleSchoolIds(DataSource ds, long actorUserId) {
        WorkspaceAccess access = workspaceAccessFor(ds, actorUserId);
        if (!access.hasAnyAccess()) {
            return List.of();
        }
        Set<Long> scoped = new LinkedHashSet<>(access.manageSchoolIds());
        scoped.addAll(access.coachSheetSchoolIds());
        scoped.addAll(access.clearanceSchoolIds());
        return resolveActiveSchools(
                JdbcClient.create(ds),
                access.districtWideManage() || access.districtWideCoachSheet() || access.districtWideClearances(),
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

    public boolean isCoachOfTeam(DataSource ds, long actorUserId, long teamId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || teamId <= 0) {
            return false;
        }
        Integer count = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.activity_teams WHERE id = ? AND coach_user_id = ?")
                .params(teamId, actorUserId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    public SchoolAccess requireAnyAthleticsAccess(DataSource ds, long actorUserId, long schoolId) {
        SchoolAccess access = accessForSchool(ds, actorUserId, schoolId);
        if (!access.hasAnyAccess()) {
            throw new SecurityException("Not authorized to access athletics or activities for school " + schoolId);
        }
        return access;
    }

    public SchoolAccess requireManage(DataSource ds, long actorUserId, long schoolId) {
        SchoolAccess access = accessForSchool(ds, actorUserId, schoolId);
        if (!access.canManage()) {
            throw new SecurityException("Not authorized to manage teams, rosters, or MHSAA audits for school " + schoolId);
        }
        return access;
    }

    public SchoolAccess requireCoachSheet(DataSource ds, long actorUserId, long schoolId) {
        SchoolAccess access = accessForSchool(ds, actorUserId, schoolId);
        if (!access.canViewCoachSheet() && !access.canManage()) {
            throw new SecurityException("Not authorized to view coach eligibility sheet for school " + schoolId);
        }
        return access;
    }

    public SchoolAccess requireVerifyClearances(DataSource ds, long actorUserId, long schoolId) {
        SchoolAccess access = accessForSchool(ds, actorUserId, schoolId);
        if (!access.canVerifyClearances()) {
            throw new SecurityException("Not authorized to verify athletic clearances for school " + schoolId);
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
