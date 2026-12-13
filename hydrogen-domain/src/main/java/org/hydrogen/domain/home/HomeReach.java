package org.hydrogen.domain.home;

import java.util.Set;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;

/**
 * Where one signed-in person's Home may look, worked out once per request from their active role assignments.
 *
 * <p>Office reach ({@code open_enrollments} and {@code all_enrollments} roles) covers whole schools, or the whole
 * district when an assignment has no school. Teacher reach ({@code own_classes} roles) covers only the sections the
 * person teaches today, at the schools (or hosting schools) the assignment names. {@code studentFilter} is
 * {@code StudentScopeService}'s predicate on {@code dbo.students s}, so every count of students is a count of
 * students the person could open.
 *
 * @param officeDistrictWide an office assignment with no school: every school
 * @param officeSchoolIds    schools of office assignments (ignored when {@code officeDistrictWide})
 * @param teacherDistrictWide an own-classes assignment with no school: sections at any school
 * @param teacherSchoolIds   schools of own-classes assignments
 */
public record HomeReach(long userId, boolean officeDistrictWide, Set<Long> officeSchoolIds, boolean teacherDistrictWide,
        Set<Long> teacherSchoolIds, ScopeFilter studentFilter) {

    public HomeReach {
        officeSchoolIds = Set.copyOf(officeSchoolIds);
        teacherSchoolIds = Set.copyOf(teacherSchoolIds);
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
}
