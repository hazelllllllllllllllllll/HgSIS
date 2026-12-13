package org.hydrogen.domain.enrollment;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;

/**
 * One row of {@code dbo.enrollments}: a student's place at one school for part of a school year. It is open
 * while {@code endDate} is null, and is closed with an exit code, never deleted.
 */
public record Enrollment(
        long id,
        long studentId,
        long schoolId,
        String schoolName,
        Long schoolYearId,
        String schoolYearName,
        String gradeLevel,
        LocalDate startDate,
        LocalDate endDate,
        String status,
        boolean primary,
        String role,
        BigDecimal fte,
        String entryCode,
        String exitCode,
        Map<String, Object> stateFields,
        String edlinkId) {

    public Enrollment {
        stateFields = stateFields == null ? Map.of() : Map.copyOf(stateFields);
    }

    public boolean open() {
        return endDate == null;
    }
}
