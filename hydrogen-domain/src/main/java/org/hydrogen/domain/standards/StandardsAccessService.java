package org.hydrogen.domain.standards;

import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.domain.grading.gradebook.GradebookAccessService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Authorization for the K-5 standards catalog and gradebook.
 *
 * <p>Every call checks {@code dbo.district_modules('standards_grading') = 1} fail-closed. Teachers need no special
 * permission to grade their own sections (an active primary, co-teacher or substitute assignment, as in the
 * traditional gradebook; aides are read-only). {@code standards.grade_cover} covers any section at the holder's
 * schools. {@code standards.manage} administers the catalog. Domain isolation (a Specials teacher never sees or
 * edits homeroom domains) is enforced by the services, which only ever expose domains mapped to the section's course.
 */
public class StandardsAccessService {

    public static final String PERM_MANAGE = "standards.manage";
    public static final String PERM_GRADE_COVER = "standards.grade_cover";

    private final GradebookAccessService gradebook;

    public StandardsAccessService(GradebookAccessService gradebook) {
        this.gradebook = Objects.requireNonNull(gradebook, "gradebook");
    }

    public boolean moduleEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'standards_grading'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    /** True when {@code userId} holds an active role assignment carrying {@code permissionKey}. */
    public boolean hasPermission(DataSource ds, long userId, String permissionKey) {
        if (userId <= 0) {
            return false;
        }
        Integer n = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.users u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key = ?
                        """)
                .params(userId, permissionKey)
                .query(Integer.class)
                .single();
        return n != null && n > 0;
    }

    public boolean canManage(DataSource ds, long userId) {
        return moduleEnabled(ds) && hasPermission(ds, userId, PERM_MANAGE);
    }

    /** {@code standards.grade_cover} scoped to the section's offering or host school. */
    public boolean canCoverSection(DataSource ds, long userId, long sectionId) {
        if (userId <= 0 || sectionId <= 0) {
            return false;
        }
        Integer n = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.sections s
                        WHERE s.id = ? AND s.active = 1
                          AND EXISTS (
                              SELECT 1
                              FROM dbo.user_role_assignments ura
                              JOIN dbo.users u ON u.id = ura.user_id AND u.status = N'active'
                              JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                              WHERE ura.user_id = ?
                                AND ura.active = 1
                                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                AND rp.permission_key = N'standards.grade_cover'
                                AND (ura.school_id IS NULL OR ura.school_id = s.school_id OR ura.school_id = s.host_school_id)
                          )
                        """)
                .params(sectionId, userId)
                .query(Integer.class)
                .single();
        return n != null && n > 0;
    }

    public boolean canViewSection(DataSource ds, long userId, long sectionId) {
        if (!moduleEnabled(ds)) {
            return false;
        }
        return gradebook.isAssignedTeacher(ds, userId, sectionId, null) || canCoverSection(ds, userId, sectionId);
    }

    public boolean canEditSection(DataSource ds, long userId, long sectionId) {
        if (!moduleEnabled(ds)) {
            return false;
        }
        return gradebook.isEditingTeacher(ds, userId, sectionId, null) || canCoverSection(ds, userId, sectionId);
    }

    /**
     * Only the resolved homeroom teacher(s), or a holder of {@code standards.grade_cover}, may edit the general
     * homeroom narrative. A section is homeroom-like when it carries the explicit {@code is_homeroom} flag, runs in
     * a homeroom bell period, or its course maps to a core or learner-habits domain.
     */
    public boolean canEditGeneralComment(DataSource ds, long userId, long sectionId) {
        if (!moduleEnabled(ds)) {
            return false;
        }
        if (canCoverSection(ds, userId, sectionId)) {
            return true;
        }
        return gradebook.isEditingTeacher(ds, userId, sectionId, null) && isHomeroomLike(ds, sectionId);
    }

    public boolean isHomeroomLike(DataSource ds, long sectionId) {
        Integer n = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.sections s
                        LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
                        WHERE s.id = ?
                          AND (
                              s.is_homeroom = 1
                              OR bp.is_homeroom = 1
                              OR EXISTS (
                                  SELECT 1
                                  FROM dbo.course_standard_domains csd
                                  JOIN dbo.standards_domains sd ON sd.id = csd.domain_id
                                  WHERE csd.course_id = s.course_id AND csd.active = 1
                                    AND sd.domain_kind IN (N'core', N'learner_habits')
                              )
                          )
                        """)
                .param(sectionId)
                .query(Integer.class)
                .single();
        return n != null && n > 0;
    }
}
