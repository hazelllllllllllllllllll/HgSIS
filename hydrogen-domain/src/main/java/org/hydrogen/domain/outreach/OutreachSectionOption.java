package org.hydrogen.domain.outreach;

/**
 * Summary of an active section available as a broadcast audience filter.
 */
public record OutreachSectionOption(
        long id,
        long schoolId,
        String schoolName,
        String courseCode,
        String courseTitle,
        String sectionNumber) {

    public String label() {
        return courseCode + " · " + courseTitle + " (Sec " + sectionNumber + ")";
    }
}
