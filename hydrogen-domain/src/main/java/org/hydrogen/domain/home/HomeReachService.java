package org.hydrogen.domain.home;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.hydrogen.domain.roles.RoleReach;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Reads a person's active assignments and granted permissions once per request the way the {@code reporting} views do
 * (V008 {@code session_grants}): the assignment must be active and not ended, and the user must be active. An inactive
 * user reaches nothing.
 */
@Component
public class HomeReachService {

    private final StudentScopeService scope;

    public HomeReachService(StudentScopeService scope) {
        this.scope = Objects.requireNonNull(scope, "scope");
    }

    public HomeReach reachOf(DataSource ds, long userId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        boolean officeAll = false;
        boolean teacherAll = false;
        boolean hasCaseload = false;
        Set<Long> officeSchools = new HashSet<>();
        Set<Long> teacherSchools = new HashSet<>();
        Map<String, ScopeAcc> officePerms = new HashMap<>();
        Map<String, ScopeAcc> teacherPerms = new HashMap<>();
        Map<String, ScopeAcc> anyPerms = new HashMap<>();

        var rows = jdbc.sql("""
                        SELECT ura.school_id, r.reach, rp.permission_key
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.roles r ON r.id = ura.role_id
                        JOIN dbo.users u ON u.id = ura.user_id
                        LEFT JOIN dbo.role_permissions rp ON rp.role_id = r.id
                        WHERE ura.user_id = ? AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status = N'active'""")
                .param(userId)
                .query((rs, n) -> {
                    long school = rs.getLong("school_id");
                    Long schoolId = rs.wasNull() ? null : school;
                    return new GrantRow(schoolId, RoleReach.fromDb(rs.getString("reach")),
                            rs.getString("permission_key"));
                })
                .list();

        for (GrantRow row : rows) {
            Long school = row.schoolId();
            RoleReach reach = row.reach();
            String perm = row.permissionKey();
            if (perm != null) {
                add(anyPerms, perm, school);
            }
            switch (reach) {
                case OPEN_ENROLLMENTS, ALL_ENROLLMENTS -> {
                    if (school == null) {
                        officeAll = true;
                    } else {
                        officeSchools.add(school);
                    }
                    if (perm != null) {
                        add(officePerms, perm, school);
                    }
                }
                case OWN_CLASSES -> {
                    if (school == null) {
                        teacherAll = true;
                    } else {
                        teacherSchools.add(school);
                    }
                    if (perm != null) {
                        add(teacherPerms, perm, school);
                    }
                }
                case CASELOAD -> {
                    hasCaseload = true;
                }
                default -> {
                    // iep_caseload and none have no office/teacher Home surface.
                }
            }
        }
        var filter = (officeAll || !officeSchools.isEmpty() || hasCaseload)
                ? scope.viewFilter(ds, userId)
                : StudentScopeService.ScopeFilter.NONE;
        return new HomeReach(userId, officeAll, officeSchools, teacherAll, teacherSchools, filter,
                freeze(officePerms), freeze(teacherPerms), freeze(anyPerms));
    }

    private static void add(Map<String, ScopeAcc> map, String permissionKey, Long schoolId) {
        ScopeAcc acc = map.computeIfAbsent(permissionKey, k -> new ScopeAcc());
        if (schoolId == null) {
            acc.districtWide = true;
        } else {
            acc.schools.add(schoolId);
        }
    }

    private static Map<String, PermissionScope> freeze(Map<String, ScopeAcc> accs) {
        Map<String, PermissionScope> result = new HashMap<>(accs.size());
        accs.forEach((k, v) -> result.put(k, new PermissionScope(v.districtWide, v.schools)));
        return result;
    }

    private record GrantRow(Long schoolId, RoleReach reach, String permissionKey) {}

    private static final class ScopeAcc {
        boolean districtWide;
        final Set<Long> schools = new HashSet<>();
    }
}
