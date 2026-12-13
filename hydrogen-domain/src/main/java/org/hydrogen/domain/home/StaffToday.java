package org.hydrogen.domain.home;

import java.time.LocalDate;
import java.util.List;

/**
 * The Attendance Desk and administrators' pulse for today, limited to the schools of the person's office roles.
 * Counts and class names only: no student is named, because Home can be on a classroom screen.
 *
 * @param schoolNames        the schools covered, or empty with {@code districtWide} for every school
 * @param submissionPercent  submitted classes over classes that meet today and take attendance; null when none meet
 * @param unsubmitted        classes that have started and have no attendance (at most {@link StaffTodayService#LIST_LIMIT})
 * @param unsubmittedTotal   how many there are in all
 */
public record StaffToday(LocalDate date, boolean districtWide, List<String> schoolNames, long activeStudents,
        int classesExpected, int classesSubmitted, Integer submissionPercent, List<UnsubmittedRoster> unsubmitted,
        int unsubmittedTotal, long pendingExcuses, long unexcusedToday, long missingStateIds) {

    public StaffToday {
        schoolNames = List.copyOf(schoolNames);
        unsubmitted = List.copyOf(unsubmitted);
    }

    /** One class whose roll has not been taken. {@code href} is the attendance sheet for that section. */
    public record UnsubmittedRoster(long sectionId, String courseTitle, String sectionNumber, String periodCode,
            String teachers, String href) {}
}
