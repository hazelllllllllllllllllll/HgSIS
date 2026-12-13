package org.hydrogen.domain.enrollment;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A new enrollment. Build one with {@link #at}. {@code schoolYearId} null means the current year,
 * {@code fte} null means full time, {@code role} null means {@code home}, and {@code primary} null means
 * "primary when the student has no open primary enrollment this year".
 *
 * <p>{@code endDate}, {@code exitCode} and {@code edlinkId} are for the roster import, which brings in closed
 * enrollments and keeps the source's id.
 */
public record EnrollmentRequest(
        long schoolId,
        Long schoolYearId,
        String gradeLevel,
        LocalDate startDate,
        String entryCode,
        BigDecimal fte,
        String role,
        Boolean primary,
        Map<String, Object> stateFields,
        LocalDate endDate,
        String exitCode,
        String edlinkId) {

    public EnrollmentRequest {
        stateFields = stateFields == null ? Map.of() : Map.copyOf(stateFields);
    }

    public static Builder at(long schoolId, String gradeLevel, LocalDate startDate) {
        return new Builder(schoolId, gradeLevel, startDate);
    }

    public static final class Builder {
        private final long schoolId;
        private final String gradeLevel;
        private final LocalDate startDate;
        private Long schoolYearId;
        private String entryCode;
        private BigDecimal fte;
        private String role;
        private Boolean primary;
        private Map<String, Object> stateFields = new LinkedHashMap<>();
        private LocalDate endDate;
        private String exitCode;
        private String edlinkId;

        private Builder(long schoolId, String gradeLevel, LocalDate startDate) {
            this.schoolId = schoolId;
            this.gradeLevel = gradeLevel;
            this.startDate = startDate;
        }

        public Builder schoolYear(Long value) { this.schoolYearId = value; return this; }
        public Builder entryCode(String value) { this.entryCode = value; return this; }
        public Builder fte(BigDecimal value) { this.fte = value; return this; }
        public Builder fte(String value) { this.fte = value == null || value.isBlank() ? null : new BigDecimal(value.trim()); return this; }
        public Builder role(String value) { this.role = value; return this; }
        public Builder primary(Boolean value) { this.primary = value; return this; }
        public Builder stateFields(Map<String, Object> value) { this.stateFields = new LinkedHashMap<>(value); return this; }
        public Builder endDate(LocalDate value) { this.endDate = value; return this; }
        public Builder exitCode(String value) { this.exitCode = value; return this; }
        public Builder edlinkId(String value) { this.edlinkId = value; return this; }

        public EnrollmentRequest build() {
            return new EnrollmentRequest(schoolId, schoolYearId, gradeLevel, startDate, entryCode, fte, role, primary,
                    stateFields, endDate, exitCode, edlinkId);
        }
    }
}
