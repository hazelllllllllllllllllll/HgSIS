package org.hydrogen.domain.attendance;

import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Authorization checks for attendance taking, clerk desk operations, barcode check-in, excuse review,
 * and viewing student attendance tabs.
 *
 * <p>Mirrors V004 permission keys and V008 reach rules:
 * <ul>
 *   <li>Teachers may take attendance ONLY for sections where they hold an active, in-date row in
 *       {@code dbo.section_teachers} and an active role assignment covering the offering or host school.</li>
 *   <li>Clerks/desk staff require active role assignments with {@code attendance.record_marks} at the
 *       target school (or district-wide) to record locked marks, approve excuses, or run barcode check-ins.</li>
 *   <li>Viewing a student's attendance tab is permitted if {@link StudentScopeService#canView} allows it
 *       OR if the actor actively teaches a section the student is scheduled in.</li>
 * </ul>
 */
public class AttendanceAccessService {

    public static final String PERM_ATTENDANCE_DESK = "attendance.desk";
    public static final String PERM_ATTENDANCE_DESK_SCHOOL_WIDE = "attendance.desk_school_wide";
    public static final String PERM_ATTENDANCE_RECORD_MARKS = "attendance.record_marks";

    /** Which schools an active user has a given attendance capability for. */
    public record SchoolAccess(boolean districtWide, Set<Long> schoolIds) {
        public static final SchoolAccess NONE = new SchoolAccess(false, Set.of());

        public SchoolAccess {
            schoolIds = Set.copyOf(Objects.requireNonNull(schoolIds, "schoolIds"));
        }

        public boolean hasAny() {
            return districtWide || !schoolIds.isEmpty();
        }

        public boolean covers(long schoolId) {
            return districtWide || schoolIds.contains(schoolId);
        }
    }

    private final StudentScopeService studentScope;
    private final AttendanceSettings settings;

    public AttendanceAccessService(StudentScopeService studentScope) {
        this(studentScope, AttendanceSettings.defaults());
    }

    public AttendanceAccessService(StudentScopeService studentScope, AttendanceSettings settings) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /** Whether the user records marks as the desk at the section's offering or host school. */
    public boolean canRecordClerkMarksForSection(DataSource ds, long userId, long sectionId) {
        var sectionSchools = JdbcClient.create(ds)
                .sql("SELECT school_id, host_school_id FROM dbo.sections WHERE id = ? AND active = 1")
                .param(sectionId)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    long host = rs.getLong("host_school_id");
                    return new long[] {schoolId, rs.wasNull() ? -1L : host};
                })
                .optional();
        if (sectionSchools.isEmpty()) {
            return false;
        }
        SchoolAccess write = clerkWriteAccess(ds, userId);
        long[] ids = sectionSchools.get();
        return write.covers(ids[0]) || (ids[1] > 0 && write.covers(ids[1]));
    }

    /** Schools where the user holds {@code attendance.record_marks}. */
    public SchoolAccess clerkWriteAccess(DataSource ds, long userId) {
        return schoolAccessForPermissions(ds, userId, List.of(PERM_ATTENDANCE_RECORD_MARKS));
    }

    /** Schools where the user may open the Attendance Desk (read or write). */
    public SchoolAccess deskViewAccess(DataSource ds, long userId) {
        return schoolAccessForPermissions(ds, userId,
                List.of(PERM_ATTENDANCE_DESK, PERM_ATTENDANCE_DESK_SCHOOL_WIDE, PERM_ATTENDANCE_RECORD_MARKS));
    }

    public boolean canViewAttendanceDesk(DataSource ds, long userId) {
        return deskViewAccess(ds, userId).hasAny();
    }

    public boolean canRecordClerkMarksAnySchool(DataSource ds, long userId) {
        return clerkWriteAccess(ds, userId).hasAny();
    }

    public boolean canRecordClerkMarksAtSchool(DataSource ds, long userId, long schoolId) {
        return clerkWriteAccess(ds, userId).covers(schoolId);
    }

    /**
     * Whether the user is an active, in-date assigned teacher of {@code sectionId} on {@code onDate} with an active
     * teaching role assignment (reach {@code own_classes}, as {@code reporting.sections_v} requires) at the section's
     * offering or host school, or district-wide. Any other role, such as a counselor who is also listed on a section,
     * does not make someone its teacher here.
     */
    public boolean isAssignedTeacher(DataSource ds, long userId, long sectionId, LocalDate onDate) {
        Objects.requireNonNull(ds, "ds");
        LocalDate effectiveDate = onDate == null ? settings.today() : onDate;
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
                                AND (ura.school_id IS NULL OR ura.school_id = s.school_id OR ura.school_id = s.host_school_id)
                          )
                        """)
                .params(sectionId, userId, AttendanceDb.date(effectiveDate), AttendanceDb.date(effectiveDate))
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    /**
     * Whether the user may open/submit attendance for {@code sectionId}: either an active, in-date
     * teacher assigned to the section, or a clerk with {@code attendance.record_marks} at the offering or
     * host school.
     */
    public boolean canTakeAttendanceForSection(DataSource ds, long userId, long sectionId, LocalDate onDate) {
        return isAssignedTeacher(ds, userId, sectionId, onDate) || canRecordClerkMarksForSection(ds, userId, sectionId);
    }

    /** Today in the district's time zone. */
    public LocalDate today() {
        return settings.today();
    }

    /**
     * Whether the user may view a student's attendance tab: either covered by {@link StudentScopeService}
     * or actively teaching a section in which the student has an active schedule.
     */
    public boolean canViewStudentAttendance(DataSource ds, long userId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (studentScope.canView(ds, userId, studentId)) {
            return true;
        }
        LocalDate today = settings.today();
        Integer count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.student_schedules ss
                        JOIN dbo.sections s ON s.id = ss.section_id
                        JOIN dbo.section_teachers st ON st.section_id = s.id
                        JOIN dbo.users u ON u.id = st.user_id
                        WHERE ss.student_id = ?
                          AND ss.status = N'active'
                          AND ss.start_date <= ?
                          AND (ss.end_date IS NULL OR ss.end_date >= ?)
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
                                AND (ura.school_id IS NULL OR ura.school_id = s.school_id OR ura.school_id = s.host_school_id)
                          )
                        """)
                .params(studentId, AttendanceDb.date(today), AttendanceDb.date(today), userId,
                        AttendanceDb.date(today), AttendanceDb.date(today))
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private SchoolAccess schoolAccessForPermissions(DataSource ds, long userId, List<String> permissionKeys) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0 || permissionKeys.isEmpty()) {
            return SchoolAccess.NONE;
        }
        String placeholders = String.join(", ", permissionKeys.stream().map(k -> "?").toList());
        Object[] params = new Object[permissionKeys.size() + 1];
        params[0] = userId;
        for (int i = 0; i < permissionKeys.size(); i++) {
            params[i + 1] = permissionKeys.get(i);
        }
        List<Long> rows = JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT ura.school_id
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.users u ON u.id = ura.user_id
                        JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status = N'active'
                          AND rp.permission_key IN (""" + placeholders + ")")
                .params(params)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    return rs.wasNull() ? null : schoolId;
                })
                .list();
        if (rows.isEmpty()) {
            return SchoolAccess.NONE;
        }
        Set<Long> schools = new LinkedHashSet<>();
        for (Long schoolId : rows) {
            if (schoolId == null) {
                return new SchoolAccess(true, Set.of());
            }
            schools.add(schoolId);
        }
        return new SchoolAccess(false, schools);
    }
}
