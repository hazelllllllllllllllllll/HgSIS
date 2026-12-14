package org.hydrogen.domain.preenrollment;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * RBAC access control for Pre-Enrollment &amp; Online Registration using existing {@code V004} permission keys:
 * <ul>
 *   <li>Active users holding {@code enrollment_codes.record} with {@code open_enrollments} or
 *       {@code all_enrollments} reach ({@code district_admin}, {@code registrar}, {@code school_admin}),
 *       scoped to their assigned school(s) or district-wide.</li>
 *   <li>Teachers, attendance clerks, counselors, and other-school registrars are strictly denied (403).</li>
 * </ul>
 */
public class PreEnrollmentAccessService {

    public record QueueAccess(
            boolean canAccess,
            boolean districtWide,
            Set<Long> schoolIds) {

        public boolean allowsSchool(long schoolId) {
            return canAccess && (districtWide || schoolIds.contains(schoolId));
        }
    }

    public QueueAccess accessFor(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return new QueueAccess(false, false, Set.of());
        }
        List<Long> schoolRows = JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT ura.school_id
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND r.reach IN (N'open_enrollments', N'all_enrollments')
                          AND rp.permission_key = N'enrollment_codes.record'
                        """)
                .param(userId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    return rs.wasNull() ? null : s;
                })
                .list();

        boolean districtWide = false;
        Set<Long> schools = new LinkedHashSet<>();
        for (Long sid : schoolRows) {
            if (sid == null) {
                districtWide = true;
            } else {
                schools.add(sid);
            }
        }
        boolean canAccess = districtWide || !schools.isEmpty();
        return new QueueAccess(canAccess, districtWide, Set.copyOf(schools));
    }
}
