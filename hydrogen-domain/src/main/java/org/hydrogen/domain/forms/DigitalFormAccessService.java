package org.hydrogen.domain.forms;

import java.sql.Date;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.forms.DigitalFormModels.FormsWorkspaceAccess;
import org.hydrogen.domain.forms.DigitalFormModels.SchoolFormsAccess;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * School- and section-scoped RBAC evaluator for Digital Forms, Field-Trip Slips &amp; E-Signatures ({@code V090}).
 *
 * <p>Evaluates {@code forms.manage}, {@code forms.track}, and {@code forms.remind} for active users with active
 * role assignments. Roles with {@code reach = 'none'} are strictly denied. Teachers holding {@code forms.track}
 * with {@code reach = 'own_classes'} are scoped strictly to their active {@code dbo.section_teachers} sections.
 */
public class DigitalFormAccessService {

    public static final String PERM_FORMS_MANAGE = "forms.manage";
    public static final String PERM_FORMS_TRACK = "forms.track";
    public static final String PERM_FORMS_REMIND = "forms.remind";

    private static final ZoneId DEFAULT_ZONE = ZoneId.of("America/Detroit");

    private final StudentScopeService studentScope;
    private final Clock clock;

    public DigitalFormAccessService(StudentScopeService studentScope) {
        this(studentScope, Clock.system(DEFAULT_ZONE));
    }

    public DigitalFormAccessService(StudentScopeService studentScope, Clock clock) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public StudentScopeService studentScope() {
        return studentScope;
    }

    public SchoolFormsAccess accessForSchool(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || schoolId <= 0) {
            return SchoolFormsAccess.none(false);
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
                              N'forms.manage', N'forms.track', N'forms.remind'
                          )
                        """)
                .params(actorUserId, schoolId)
                .query((rs, n) -> new Row(rs.getString("reach"), rs.getString("permission_key")))
                .list();

        boolean manage = false;
        boolean track = false;
        boolean remind = false;
        boolean hasNonNoneReach = false;

        for (Row row : rows) {
            if ("none".equalsIgnoreCase(row.reach())) {
                continue;
            }
            hasNonNoneReach = true;
            switch (row.permissionKey()) {
                case PERM_FORMS_MANAGE -> {
                    manage = true;
                    track = true;
                }
                case PERM_FORMS_TRACK -> track = true;
                case PERM_FORMS_REMIND -> remind = true;
                default -> { /* ignore */ }
            }
        }

        boolean reachNoneOnly = !hasNonNoneReach && isReachNoneOnlyUser(jdbc, actorUserId);
        return new SchoolFormsAccess(manage, track, remind, reachNoneOnly);
    }

    public FormsWorkspaceAccess workspaceAccessFor(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return FormsWorkspaceAccess.none(false);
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
                              N'forms.manage', N'forms.track', N'forms.remind'
                          )
                        """)
                .param(actorUserId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    boolean wasNull = rs.wasNull();
                    return new Row(wasNull ? null : s, rs.getString("reach"), rs.getString("permission_key"));
                })
                .list();

        boolean canManage = false;
        boolean canTrack = false;
        boolean canRemind = false;
        boolean districtWideManage = false;
        boolean districtWideTrack = false;
        boolean districtWideRemind = false;
        boolean hasSchoolOrDistrictTrack = false;
        boolean hasOwnClassesTrack = false;
        boolean hasNonNoneReach = false;

        Set<Long> manageSchools = new LinkedHashSet<>();
        Set<Long> trackSchools = new LinkedHashSet<>();
        Set<Long> remindSchools = new LinkedHashSet<>();

        for (Row row : rows) {
            if ("none".equalsIgnoreCase(row.reach())) {
                continue;
            }
            hasNonNoneReach = true;
            boolean ownClasses = "own_classes".equalsIgnoreCase(row.reach());
            switch (row.permissionKey()) {
                case PERM_FORMS_MANAGE -> {
                    canManage = true;
                    canTrack = true;
                    if (!ownClasses) {
                        hasSchoolOrDistrictTrack = true;
                    }
                    if (row.schoolId() == null) {
                        districtWideManage = true;
                        districtWideTrack = true;
                    } else {
                        manageSchools.add(row.schoolId());
                        trackSchools.add(row.schoolId());
                    }
                }
                case PERM_FORMS_TRACK -> {
                    canTrack = true;
                    if (ownClasses) {
                        hasOwnClassesTrack = true;
                        if (row.schoolId() != null) {
                            trackSchools.add(row.schoolId());
                        }
                    } else {
                        hasSchoolOrDistrictTrack = true;
                        if (row.schoolId() == null) {
                            districtWideTrack = true;
                        } else {
                            trackSchools.add(row.schoolId());
                        }
                    }
                }
                case PERM_FORMS_REMIND -> {
                    canRemind = true;
                    if (row.schoolId() == null) {
                        districtWideRemind = true;
                    } else {
                        remindSchools.add(row.schoolId());
                    }
                }
                default -> { /* ignore */ }
            }
        }

        Set<Long> teacherSections = (hasOwnClassesTrack && !districtWideTrack)
                ? loadTeacherActiveSectionIds(jdbc, actorUserId)
                : Set.of();
        if (hasOwnClassesTrack && !teacherSections.isEmpty()) {
            List<Long> sectionSchools = loadSectionSchoolIds(jdbc, teacherSections);
            trackSchools.addAll(sectionSchools);
        }

        boolean teacherSectionOnlyTrack = canTrack && hasOwnClassesTrack && !hasSchoolOrDistrictTrack;
        boolean reachNoneOnly = !hasNonNoneReach && isReachNoneOnlyUser(jdbc, actorUserId);

        return new FormsWorkspaceAccess(
                canManage,
                canTrack,
                canRemind,
                districtWideManage,
                districtWideTrack,
                districtWideRemind,
                teacherSectionOnlyTrack,
                reachNoneOnly,
                manageSchools,
                trackSchools,
                remindSchools,
                teacherSections);
    }

    public FormsWorkspaceAccess requireManage(DataSource ds, long actorUserId, Long schoolId) {
        FormsWorkspaceAccess access = workspaceAccessFor(ds, actorUserId);
        if (!access.canManageSchool(schoolId)) {
            throw new SecurityException("Not authorized to manage digital forms"
                    + (schoolId == null ? " district-wide." : " for school " + schoolId + "."));
        }
        return access;
    }

    public FormsWorkspaceAccess requireTrack(DataSource ds, long actorUserId, Long schoolId, Long sectionId) {
        FormsWorkspaceAccess access = workspaceAccessFor(ds, actorUserId);
        if (!access.canTrack()) {
            throw new SecurityException("Not authorized to track digital forms.");
        }
        if (access.districtWideTrack()) {
            return access;
        }
        if (access.teacherSectionOnlyTrack()) {
            if (sectionId != null) {
                if (!access.teacherSectionIds().contains(sectionId)) {
                    throw new SecurityException("Not authorized to track digital forms for section " + sectionId + ".");
                }
                return access;
            }
            if (access.teacherSectionIds().isEmpty()) {
                throw new SecurityException("No active teaching sections available for digital form tracking.");
            }
            if (schoolId != null && !access.trackSchoolIds().contains(schoolId)) {
                throw new SecurityException("Not authorized to track digital forms for school " + schoolId + ".");
            }
            return access;
        }
        if (schoolId != null && !access.trackSchoolIds().contains(schoolId)) {
            throw new SecurityException("Not authorized to track digital forms for school " + schoolId + ".");
        }
        return access;
    }

    public FormsWorkspaceAccess requireRemind(DataSource ds, long actorUserId, Long schoolId) {
        FormsWorkspaceAccess access = workspaceAccessFor(ds, actorUserId);
        if (!access.canRemind()) {
            throw new SecurityException("Not authorized to send digital form reminders.");
        }
        if (schoolId != null && !access.canRemindSchool(schoolId)) {
            throw new SecurityException("Not authorized to send digital form reminders for school " + schoolId + ".");
        }
        if (schoolId == null && !access.districtWideRemind() && access.remindSchoolIds().isEmpty()) {
            throw new SecurityException("Not authorized to send digital form reminders.");
        }
        return access;
    }

    public List<Long> accessibleSchoolIds(DataSource ds, long actorUserId, boolean requireManage) {
        FormsWorkspaceAccess access = workspaceAccessFor(ds, actorUserId);
        if (requireManage) {
            if (!access.canManage()) {
                return List.of();
            }
            return resolveActiveSchools(JdbcClient.create(ds), access.districtWideManage(), access.manageSchoolIds());
        }
        if (!access.canTrack()) {
            return List.of();
        }
        return resolveActiveSchools(JdbcClient.create(ds), access.districtWideTrack(), access.trackSchoolIds());
    }

    public Set<Long> teacherActiveSectionIds(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return Set.of();
        }
        return loadTeacherActiveSectionIds(JdbcClient.create(ds), actorUserId);
    }

    public boolean canTrackStudent(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || studentId <= 0) {
            return false;
        }
        FormsWorkspaceAccess access = workspaceAccessFor(ds, actorUserId);
        if (!access.canTrack()) {
            return false;
        }
        if (access.districtWideTrack()) {
            return true;
        }
        if (!access.teacherSectionOnlyTrack() && studentScope.canView(ds, actorUserId, studentId)) {
            return true;
        }
        if (access.teacherSectionIds().isEmpty()) {
            return false;
        }
        LocalDate today = LocalDate.now(clock);
        String placeholders = String.join(", ", access.teacherSectionIds().stream().map(id -> "?").toList());
        List<Object> params = new java.util.ArrayList<>();
        params.add(studentId);
        params.addAll(access.teacherSectionIds());
        params.add(Date.valueOf(today));
        params.add(Date.valueOf(today));
        Integer count = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.student_schedules "
                        + "WHERE student_id = ? "
                        + "AND section_id IN (" + placeholders + ") "
                        + "AND status COLLATE DATABASE_DEFAULT = N'active' "
                        + "AND start_date <= ? "
                        + "AND (end_date IS NULL OR end_date >= ?)")
                .params(params)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private Set<Long> loadTeacherActiveSectionIds(JdbcClient jdbc, long actorUserId) {
        LocalDate today = LocalDate.now(clock);
        List<Long> ids = jdbc.sql("""
                        SELECT DISTINCT st.section_id
                        FROM dbo.section_teachers AS st
                        JOIN dbo.sections AS sec ON sec.id = st.section_id AND sec.active = 1
                        WHERE st.user_id = ?
                          AND st.active = 1
                          AND (st.starts_on IS NULL OR st.starts_on <= ?)
                          AND (st.ends_on IS NULL OR st.ends_on >= ?)
                        ORDER BY st.section_id
                        """)
                .params(actorUserId, Date.valueOf(today), Date.valueOf(today))
                .query(Long.class)
                .list();
        return Set.copyOf(ids);
    }

    private static List<Long> loadSectionSchoolIds(JdbcClient jdbc, Set<Long> sectionIds) {
        if (sectionIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(", ", sectionIds.stream().map(id -> "?").toList());
        return jdbc.sql("SELECT DISTINCT school_id FROM dbo.sections WHERE id IN (" + placeholders + ")")
                .params(List.copyOf(sectionIds))
                .query(Long.class)
                .list();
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
