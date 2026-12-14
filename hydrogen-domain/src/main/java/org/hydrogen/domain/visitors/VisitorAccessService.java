package org.hydrogen.domain.visitors;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Access control for the Front Desk visitor module. Reuses the built-in roles (no new permissions):
 * <ul>
 *   <li>Use the desk (check visitors in and out, sign students in and out): an active
 *       {@code district_admin}, {@code school_admin}, {@code attendance_clerk} or {@code registrar} role, for the
 *       assigned school(s) or district-wide when the assignment has no school.</li>
 *   <li>Manage the watchlist: an active {@code district_admin} or {@code school_admin} role. Only a district-wide
 *       assignment may add a district-wide watchlist entry.</li>
 *   <li>Everything is off when the {@code visitors} district module is disabled. Teachers and every other role
 *       are denied.</li>
 * </ul>
 */
public class VisitorAccessService {

    public record DeskAccess(
            boolean moduleEnabled,
            boolean canView,
            boolean canManageWatchlist,
            boolean districtWideView,
            Set<Long> viewableSchoolIds,
            boolean districtWideAdmin,
            Set<Long> adminSchoolIds) {

        public boolean canViewSchool(long schoolId) {
            return canView && (districtWideView || viewableSchoolIds.contains(schoolId));
        }

        public boolean canAdminSchool(long schoolId) {
            return canManageWatchlist && (districtWideAdmin || adminSchoolIds.contains(schoolId));
        }

        /** Whether this user may add a district-wide (all schools) watchlist entry. */
        public boolean canAdminDistrict() {
            return canManageWatchlist && districtWideAdmin;
        }

        static DeskAccess none() {
            return new DeskAccess(false, false, false, false, Set.of(), false, Set.of());
        }
    }

    public DeskAccess accessFor(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return DeskAccess.none();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Integer enabled = jdbc.sql("SELECT COUNT(*) FROM dbo.district_modules WHERE module_key = N'visitors' AND enabled = 1")
                .query(Integer.class)
                .single();
        if (enabled == null || enabled == 0) {
            return DeskAccess.none();
        }
        record Row(Long schoolId, String roleKey) {}
        List<Row> rows = jdbc.sql("""
                        SELECT ura.school_id, r.role_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND r.role_key IN (N'district_admin', N'school_admin', N'attendance_clerk', N'registrar')
                        """)
                .param(userId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    return new Row(rs.wasNull() ? null : s, rs.getString("role_key"));
                })
                .list();

        boolean districtView = false;
        boolean districtAdmin = false;
        Set<Long> viewSchools = new LinkedHashSet<>();
        Set<Long> adminSchools = new LinkedHashSet<>();
        for (Row row : rows) {
            boolean admin = VisitorModels.WATCHLIST_ROLES.contains(row.roleKey());
            if (row.schoolId() == null) {
                districtView = true;
                districtAdmin |= admin;
            } else {
                viewSchools.add(row.schoolId());
                if (admin) {
                    adminSchools.add(row.schoolId());
                }
            }
        }
        boolean canView = districtView || !viewSchools.isEmpty();
        boolean canAdmin = districtAdmin || !adminSchools.isEmpty();
        return new DeskAccess(
                true, canView, canAdmin, districtView, Set.copyOf(viewSchools), districtAdmin, Set.copyOf(adminSchools));
    }
}
