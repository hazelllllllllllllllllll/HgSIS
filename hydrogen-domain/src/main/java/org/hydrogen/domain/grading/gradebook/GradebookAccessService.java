package org.hydrogen.domain.grading.gradebook;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Authorization checks for viewing and editing section gradebooks.
 *
 * <p>Only permission keys that V004 seeds are used. V004 has exactly one gradebook key, {@code gradebook.cover}
 * (held by district_admin, school_admin, and registrar); there are no separate view or edit keys. Access is:
 * <ul>
 *   <li><b>Edit</b>: an active, in-date {@code section_teachers} row whose {@code teacher_role} is {@code primary},
 *       {@code co_teacher}, or {@code substitute}, for a user holding an active {@code own_classes} role covering
 *       the section's offering school, host school (a visiting/hosted building such as a career center), or the
 *       whole district; OR {@code gradebook.cover} scoped the same way. Host-school teachers grade hosted sections
 *       WITHOUT gaining home-school student profile access.</li>
 *   <li><b>View (read-only)</b>: everything above, plus an assigned {@code aide}. Aides can open the gradebook
 *       but cannot edit scores, categories, assignments, or term marks.</li>
 *   <li>Roles that merely see classes ({@code sections.view_any}, e.g. attendance_clerk) get no gradebook access.</li>
 * </ul>
 */
public class GradebookAccessService {

    /** V004 built-in permission held by district_admin, school_admin, and registrar. */
    public static final String PERM_GRADEBOOK_COVER = "gradebook.cover";

    /** {@code section_teachers.teacher_role} that is read-only in the gradebook (V007 CHECK values). */
    public static final String ROLE_AIDE = "aide";

    private static final String TEACHER_PREDICATE = """
            EXISTS (
                SELECT 1
                FROM dbo.section_teachers st
                JOIN dbo.users tu ON tu.id = st.user_id
                WHERE st.section_id = s.id
                  AND st.user_id = ?
                  AND st.active = 1
                  AND (st.starts_on IS NULL OR st.starts_on <= ?)
                  AND (st.ends_on IS NULL OR st.ends_on >= ?)
                  AND tu.status = N'active'
                  %s
                  AND EXISTS (
                      SELECT 1
                      FROM dbo.user_role_assignments ura
                      JOIN dbo.roles r ON r.id = ura.role_id
                      WHERE ura.user_id = tu.id
                        AND ura.active = 1
                        AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                        AND r.reach = N'own_classes'
                        AND (ura.school_id IS NULL
                             OR ura.school_id = s.school_id
                             OR ura.school_id = s.host_school_id)
                  )
            )""";

    private static final String COVER_PREDICATE = """
            EXISTS (
                SELECT 1
                FROM dbo.user_role_assignments cura
                JOIN dbo.users cu ON cu.id = cura.user_id AND cu.status = N'active'
                JOIN dbo.role_permissions rp ON rp.role_id = cura.role_id
                WHERE cura.user_id = ?
                  AND cura.active = 1
                  AND (cura.ended_at IS NULL OR cura.ended_at > SYSUTCDATETIME())
                  AND rp.permission_key = N'gradebook.cover'
                  AND (cura.school_id IS NULL
                       OR cura.school_id = s.school_id
                       OR cura.school_id = s.host_school_id)
            )""";

    private static final String VIEW_TEACHER = TEACHER_PREDICATE.formatted("");
    private static final String EDIT_TEACHER = TEACHER_PREDICATE.formatted("AND st.teacher_role <> N'aide'");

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
     * Whether {@code userId} is an active, in-date assigned teacher of {@code sectionId} (any {@code teacher_role},
     * aides included) with an active {@code own_classes} role scoped to the section's offering school, host school,
     * or district. Assigned teachers may VIEW the gradebook.
     */
    public boolean isAssignedTeacher(DataSource ds, long userId, long sectionId, LocalDate onDate) {
        return teacherCount(ds, userId, sectionId, onDate, VIEW_TEACHER);
    }

    /** Like {@link #isAssignedTeacher} but excludes {@code aide} rows, which are read-only. */
    public boolean isEditingTeacher(DataSource ds, long userId, long sectionId, LocalDate onDate) {
        return teacherCount(ds, userId, sectionId, onDate, EDIT_TEACHER);
    }

    /** Whether {@code userId} holds {@code gradebook.cover} scoped to {@code sectionId}. */
    public boolean canCoverSection(DataSource ds, long userId, long sectionId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || sectionId <= 0) {
            return false;
        }
        Integer count = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.sections s WHERE s.id = ? AND s.active = 1 AND " + COVER_PREDICATE)
                .params(sectionId, userId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    /** Whether {@code userId} may edit categories, assignments, scores, and term marks for {@code sectionId}. */
    public boolean canEditGradebook(DataSource ds, long userId, long sectionId) {
        return canEditGradebook(ds, userId, sectionId, today());
    }

    public boolean canEditGradebook(DataSource ds, long userId, long sectionId, LocalDate onDate) {
        return isEditingTeacher(ds, userId, sectionId, onDate) || canCoverSection(ds, userId, sectionId);
    }

    /** Whether {@code userId} may open the gradebook for {@code sectionId} (edit or read-only view). */
    public boolean canViewGradebook(DataSource ds, long userId, long sectionId) {
        return canViewGradebook(ds, userId, sectionId, today());
    }

    public boolean canViewGradebook(DataSource ds, long userId, long sectionId, LocalDate onDate) {
        return isAssignedTeacher(ds, userId, sectionId, onDate) || canCoverSection(ds, userId, sectionId);
    }

    /**
     * Whether {@code userId} may unlock {@code gradingPeriodId}. An unlock reopens posted term marks for every
     * section that uses the period, so the actor must hold {@code gradebook.cover} at least as broadly as the
     * period: a district-wide period (school_id NULL) needs a district-scoped assignment; a school period needs a
     * district-scoped assignment or one at that school.
     */
    public boolean canUnlockGradingPeriod(DataSource ds, long userId, long gradingPeriodId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || gradingPeriodId <= 0) {
            return false;
        }
        Integer count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.grading_periods gp
                        WHERE gp.id = ?
                          AND EXISTS (
                              SELECT 1
                              FROM dbo.user_role_assignments ura
                              JOIN dbo.users u ON u.id = ura.user_id AND u.status = N'active'
                              JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                              WHERE ura.user_id = ?
                                AND ura.active = 1
                                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                AND rp.permission_key = N'gradebook.cover'
                                AND (ura.school_id IS NULL
                                     OR (gp.school_id IS NOT NULL AND ura.school_id = gp.school_id))
                          )
                        """)
                .params(gradingPeriodId, userId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    /**
     * Sections {@code userId} can open in the current school year(s), mapped to whether they may also edit.
     * Ordered by school, course code, then section number.
     */
    public Map<Long, Boolean> accessibleSections(DataSource ds, long userId, LocalDate onDate, int limit) {
        Objects.requireNonNull(ds, "ds");
        Map<Long, Boolean> result = new LinkedHashMap<>();
        if (userId <= 0) {
            return result;
        }
        LocalDate date = onDate == null ? today() : onDate;
        Object sqlDate = GradebookDb.date(date);
        JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (?) s.id,
                               CASE WHEN %s OR %s THEN 1 ELSE 0 END AS can_edit
                        FROM dbo.sections s
                        JOIN dbo.school_years sy ON sy.id = s.school_year_id
                        JOIN dbo.courses c ON c.id = s.course_id
                        JOIN dbo.schools sc ON sc.id = s.school_id
                        WHERE s.active = 1
                          AND (sy.is_current = 1 OR (sy.starts_on <= ? AND sy.ends_on >= ?))
                          AND (%s OR %s)
                        ORDER BY sc.name ASC, c.course_code ASC, s.section_number ASC, s.id ASC
                        """.formatted(EDIT_TEACHER, COVER_PREDICATE, VIEW_TEACHER, COVER_PREDICATE))
                .params(limit,
                        userId, sqlDate, sqlDate, userId,
                        sqlDate, sqlDate,
                        userId, sqlDate, sqlDate, userId)
                .query((rs, n) -> {
                    result.put(rs.getLong("id"), rs.getInt("can_edit") == 1);
                    return null;
                })
                .list();
        return result;
    }

    private boolean teacherCount(DataSource ds, long userId, long sectionId, LocalDate onDate, String predicate) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || sectionId <= 0) {
            return false;
        }
        LocalDate effectiveDate = onDate == null ? today() : onDate;
        Object sqlDate = GradebookDb.date(effectiveDate);
        Integer count = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.sections s WHERE s.id = ? AND s.active = 1 AND " + predicate)
                .params(sectionId, userId, sqlDate, sqlDate)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }
}
