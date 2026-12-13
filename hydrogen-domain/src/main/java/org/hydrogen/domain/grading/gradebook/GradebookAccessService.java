package org.hydrogen.domain.grading.gradebook;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Authorization checks for viewing and editing section gradebooks.
 *
 * <p>Access is granted to:
 * <ul>
 *   <li>An active, in-date teacher assigned to the section in {@code dbo.section_teachers} who holds an active
 *       {@code own_classes} role covering either {@code sections.school_id} (offering school),
 *       {@code sections.host_school_id} (visiting/hosted building such as a career center), or the whole district.
 *       Host-school teachers can grade their hosted section WITHOUT gaining home-school student profile access.</li>
 *   <li>An active admin/registrar holding {@code gradebook.cover} (V004 built-in) or {@code gradebook.edit} scoped to
 *       the section's offering school, host school, or the whole district.</li>
 *   <li>For read-only view ({@link #canViewGradebook}), also an active user holding {@code gradebook.view} scoped to
 *       the section's offering school, host school, or district.</li>
 * </ul>
 */
public class GradebookAccessService {

    /** V004 built-in permission held by district_admin, school_admin, and registrar. */
    public static final String PERM_GRADEBOOK_COVER = "gradebook.cover";
    /** Explicit edit permission key supported alongside {@link #PERM_GRADEBOOK_COVER}. */
    public static final String PERM_GRADEBOOK_EDIT = "gradebook.edit";
    /** Read-only gradebook view permission key. */
    public static final String PERM_GRADEBOOK_VIEW = "gradebook.view";

    private static final List<String> EDIT_PERMISSIONS = List.of(PERM_GRADEBOOK_COVER, PERM_GRADEBOOK_EDIT);
    private static final List<String> VIEW_PERMISSIONS =
            List.of(PERM_GRADEBOOK_COVER, PERM_GRADEBOOK_EDIT, PERM_GRADEBOOK_VIEW);

    private final Clock clock;
    private final ZoneId zone;

    public GradebookAccessService() {
        this(Clock.systemDefaultZone(), ZoneId.systemDefault());
    }

    public GradebookAccessService(Clock clock, ZoneId zone) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.zone = Objects.requireNonNull(zone, "zone");
    }

    public LocalDate today() {
        return LocalDate.now(clock.withZone(zone));
    }

    /**
     * Whether {@code userId} is an active, in-date assigned teacher of {@code sectionId} with an active
     * {@code own_classes} role scoped to the section's offering school, host school, or district.
     */
    public boolean isAssignedTeacher(DataSource ds, long userId, long sectionId, LocalDate onDate) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || sectionId <= 0) {
            return false;
        }
        LocalDate effectiveDate = onDate == null ? today() : onDate;
        Integer count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.sections s
                        JOIN dbo.section_teachers st ON st.section_id = s.id
                        JOIN dbo.users u ON u.id = st.user_id
                        WHERE s.id = ?
                          AND s.active = 1
                          AND st.user_id = ?
                          AND st.active = 1
                          AND (st.starts_on IS NULL OR st.starts_on <= ?)
                          AND (st.ends_on IS NULL OR st.ends_on >= ?)
                          AND u.status = N'active'
                          AND EXISTS (
                              SELECT 1
                              FROM dbo.user_role_assignments ura
                              JOIN dbo.roles r ON r.id = ura.role_id
                              WHERE ura.user_id = u.id
                                AND ura.active = 1
                                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                AND r.reach = N'own_classes'
                                AND (ura.school_id IS NULL
                                     OR ura.school_id = s.school_id
                                     OR ura.school_id = s.host_school_id)
                          )
                        """)
                .params(sectionId, userId, GradebookDb.date(effectiveDate), GradebookDb.date(effectiveDate))
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    /** Whether {@code userId} holds an admin/registrar gradebook edit permission scoped to {@code sectionId}. */
    public boolean canCoverSection(DataSource ds, long userId, long sectionId) {
        return hasSectionPermission(ds, userId, sectionId, EDIT_PERMISSIONS);
    }

    /** Whether {@code userId} may edit categories, assignments, scores, and term marks for {@code sectionId}. */
    public boolean canEditGradebook(DataSource ds, long userId, long sectionId) {
        return canEditGradebook(ds, userId, sectionId, today());
    }

    public boolean canEditGradebook(DataSource ds, long userId, long sectionId, LocalDate onDate) {
        return isAssignedTeacher(ds, userId, sectionId, onDate) || canCoverSection(ds, userId, sectionId);
    }

    /** Whether {@code userId} may open the gradebook for {@code sectionId} (edit or read-only view). */
    public boolean canViewGradebook(DataSource ds, long userId, long sectionId) {
        return canViewGradebook(ds, userId, sectionId, today());
    }

    public boolean canViewGradebook(DataSource ds, long userId, long sectionId, LocalDate onDate) {
        return isAssignedTeacher(ds, userId, sectionId, onDate)
                || hasSectionPermission(ds, userId, sectionId, VIEW_PERMISSIONS);
    }

    private boolean hasSectionPermission(DataSource ds, long userId, long sectionId, List<String> permissionKeys) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || sectionId <= 0 || permissionKeys.isEmpty()) {
            return false;
        }
        String placeholders = String.join(", ", permissionKeys.stream().map(k -> "?").toList());
        Object[] params = new Object[permissionKeys.size() + 2];
        params[0] = sectionId;
        params[1] = userId;
        for (int i = 0; i < permissionKeys.size(); i++) {
            params[i + 2] = permissionKeys.get(i);
        }
        Integer count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.sections s
                        JOIN dbo.user_role_assignments ura
                          ON ura.active = 1
                         AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                         AND (ura.school_id IS NULL
                              OR ura.school_id = s.school_id
                              OR ura.school_id = s.host_school_id)
                        JOIN dbo.users u
                          ON u.id = ura.user_id
                         AND u.status = N'active'
                        JOIN dbo.role_permissions rp
                          ON rp.role_id = ura.role_id
                        WHERE s.id = ?
                          AND s.active = 1
                          AND ura.user_id = ?
                          AND rp.permission_key IN (""" + placeholders + ")")
                .params(params)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }
}
