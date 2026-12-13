package org.hydrogen.domain.home;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.RoleReach;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Reads a person's active assignments the way the {@code reporting} views do (V008 {@code session_grants}): the
 * assignment must be active and not ended, and the user must be active. An inactive user reaches nothing.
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
        Set<Long> officeSchools = new HashSet<>();
        Set<Long> teacherSchools = new HashSet<>();
        var grants = jdbc.sql("""
                        SELECT ura.school_id, r.reach
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.roles r ON r.id = ura.role_id
                        JOIN dbo.users u ON u.id = ura.user_id
                        WHERE ura.user_id = ? AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status = N'active'""")
                .param(userId)
                .query((rs, n) -> {
                    long school = rs.getLong("school_id");
                    return new Object[] {rs.wasNull() ? null : school, RoleReach.fromDb(rs.getString("reach"))};
                })
                .list();
        for (Object[] grant : grants) {
            Long school = (Long) grant[0];
            RoleReach reach = (RoleReach) grant[1];
            switch (reach) {
                case OPEN_ENROLLMENTS, ALL_ENROLLMENTS -> {
                    if (school == null) {
                        officeAll = true;
                    } else {
                        officeSchools.add(school);
                    }
                }
                case OWN_CLASSES -> {
                    if (school == null) {
                        teacherAll = true;
                    } else {
                        teacherSchools.add(school);
                    }
                }
                default -> {
                    // caseload, iep_caseload and none have no Home surface until their tables exist.
                }
            }
        }
        var filter = officeAll || !officeSchools.isEmpty()
                ? scope.viewFilter(ds, userId)
                : StudentScopeService.ScopeFilter.NONE;
        return new HomeReach(userId, officeAll, officeSchools, teacherAll, teacherSchools, filter);
    }
}
