package org.hydrogen.domain.home;

import java.util.Map;
import java.util.Set;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;

/**
 * Where one signed-in person's Home may look, worked out once per request from their active role assignments
 * and their roles' granted permissions.
 *
 * <p>Office reach ({@code open_enrollments} and {@code all_enrollments} roles) covers whole schools, or the whole
 * district when an assignment has no school. Teacher reach ({@code own_classes} roles) covers only the sections the
 * person teaches today, at the schools (or hosting schools) the assignment names. Each granted permission keeps the
 * school scope of the assignment(s) that grant it, so a dual-role user (e.g. Attendance Clerk at School A and Teacher
 * at School B) gets clerk rules only for School A and teacher rules only for School B.
 *
 * <p>{@code studentFilter} is {@code StudentScopeService}'s predicate on {@code dbo.students s}, so every count of
 * students is a count of students the person could open.
 */
public record HomeReach(
        long userId,
        boolean officeDistrictWide,
        Set<Long> officeSchoolIds,
        boolean teacherDistrictWide,
        Set<Long> teacherSchoolIds,
        ScopeFilter studentFilter,
        Map<String, PermissionScope> officePermissions,
        Map<String, PermissionScope> teacherPermissions,
        Map<String, PermissionScope> anyPermissions) {

    /** Which schools (or the whole district) a user holds a particular permission for. */
    public record PermissionScope(boolean districtWide, Set<Long> schoolIds) {

        public static final PermissionScope NONE = new PermissionScope(false, Set.of());

        public PermissionScope {
            schoolIds = Set.copyOf(schoolIds);
        }

        public boolean isEmpty() {
            return !districtWide && schoolIds.isEmpty();
        }

        public boolean covers(long schoolId) {
            return districtWide || schoolIds.contains(schoolId);
        }

        public boolean coversOrDistrict(Long schoolId) {
            return schoolId == null ? districtWide : covers(schoolId);
        }
    }

    public HomeReach {
        officeSchoolIds = Set.copyOf(officeSchoolIds);
        teacherSchoolIds = Set.copyOf(teacherSchoolIds);
        officePermissions = Map.copyOf(officePermissions);
        teacherPermissions = Map.copyOf(teacherPermissions);
        anyPermissions = Map.copyOf(anyPermissions);
    }

    public boolean hasOffice() {
        return officeDistrictWide || !officeSchoolIds.isEmpty();
    }

    public boolean hasTeaching() {
        return teacherDistrictWide || !teacherSchoolIds.isEmpty();
    }

    public boolean officeCovers(long schoolId) {
        return officeDistrictWide || officeSchoolIds.contains(schoolId);
    }

    public PermissionScope officeScope() {
        return hasOffice() ? new PermissionScope(officeDistrictWide, officeSchoolIds) : PermissionScope.NONE;
    }

    public PermissionScope teacherScope() {
        return hasTeaching() ? new PermissionScope(teacherDistrictWide, teacherSchoolIds) : PermissionScope.NONE;
    }

    /** Office-reach schools (or district-wide) where an active role grants {@code permissionKey}. */
    public PermissionScope officeScope(String permissionKey) {
        return officePermissions.getOrDefault(permissionKey, PermissionScope.NONE);
    }

    /** Teacher-reach schools (or district-wide) where an active role grants {@code permissionKey}. */
    public PermissionScope teacherScope(String permissionKey) {
        return teacherPermissions.getOrDefault(permissionKey, PermissionScope.NONE);
    }

    /** Any active role's scope for {@code permissionKey}, regardless of reach kind (for route links). */
    public PermissionScope permissionScope(String permissionKey) {
        return anyPermissions.getOrDefault(permissionKey, PermissionScope.NONE);
    }

    public boolean hasPermission(String permissionKey) {
        return !permissionScope(permissionKey).isEmpty();
    }

    /**
     * Whether an active assignment covering {@code schoolId} (or district-wide when {@code schoolId == null})
     * grants {@code permissionKey}.
     */
    public boolean hasPermissionAt(String permissionKey, Long schoolId) {
        return permissionScope(permissionKey).coversOrDistrict(schoolId);
    }

    /** Whether the user may open office attendance routes ({@code /attendance/clerk}, {@code /attendance/excuses}, or office section rolls). */
    public boolean canOpenOfficeAttendance(Long schoolId) {
        return hasPermissionAt("attendance.record_marks", schoolId)
                || hasPermissionAt("attendance.desk_school_wide", schoolId)
                || hasPermissionAt("attendance.desk", schoolId);
    }
}
