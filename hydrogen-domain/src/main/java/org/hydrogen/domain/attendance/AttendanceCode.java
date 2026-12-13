package org.hydrogen.domain.attendance;

/** One row from {@code dbo.attendance_codes}. */
public record AttendanceCode(
        long id,
        String code,
        String label,
        String category,
        boolean countsAsPresent,
        boolean countsForCountDay,
        boolean defaultPresent,
        boolean requiresNote,
        boolean teacherSelectable,
        int sortOrder,
        boolean active) {

    public boolean isAbsentExcused() {
        return "absent_excused".equals(category);
    }

    public boolean isAbsentUnexcused() {
        return "absent_unexcused".equals(category);
    }

    public boolean isTardy() {
        return "tardy".equals(category) || "tardy_excused".equals(category);
    }

    public boolean isPresent() {
        return "present".equals(category);
    }
}
