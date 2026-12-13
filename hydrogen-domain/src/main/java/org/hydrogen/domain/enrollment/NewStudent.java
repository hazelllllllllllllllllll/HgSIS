package org.hydrogen.domain.enrollment;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A student to create, with the first enrollment. Build one with {@link #builder}.
 *
 * @param sisId the district's local student number; null or blank to have the next one assigned
 * @param stateStudentId the state's identifier for the student (Michigan: the UIC); null until issued
 * @param schoolYearId null for the current school year
 * @param fte null for full time
 * @param role null for {@code home}
 */
public record NewStudent(
        String firstName,
        String middleName,
        String lastName,
        String generationCode,
        String preferredFirstName,
        LocalDate birthDate,
        String gender,
        Integer multipleBirthOrder,
        String sisId,
        String stateStudentId,
        Map<String, Object> stateFields,
        long schoolId,
        Long schoolYearId,
        String gradeLevel,
        LocalDate entryDate,
        String entryCode,
        BigDecimal fte,
        String role,
        Map<String, Object> enrollmentStateFields) {

    public NewStudent {
        stateFields = stateFields == null ? Map.of() : Map.copyOf(stateFields);
        enrollmentStateFields = enrollmentStateFields == null ? Map.of() : Map.copyOf(enrollmentStateFields);
    }

    public static Builder builder(String firstName, String lastName, LocalDate birthDate) {
        return new Builder(firstName, lastName, birthDate);
    }

    /** Collects the parts of a {@link NewStudent}. */
    public static final class Builder {
        private final String firstName;
        private final String lastName;
        private final LocalDate birthDate;
        private String middleName;
        private String generationCode;
        private String preferredFirstName;
        private String gender;
        private Integer multipleBirthOrder;
        private String sisId;
        private String stateStudentId;
        private Map<String, Object> stateFields = new LinkedHashMap<>();
        private long schoolId;
        private Long schoolYearId;
        private String gradeLevel;
        private LocalDate entryDate;
        private String entryCode;
        private BigDecimal fte;
        private String role;
        private Map<String, Object> enrollmentStateFields = new LinkedHashMap<>();

        private Builder(String firstName, String lastName, LocalDate birthDate) {
            this.firstName = firstName;
            this.lastName = lastName;
            this.birthDate = birthDate;
        }

        public Builder middleName(String value) { this.middleName = value; return this; }
        public Builder generationCode(String value) { this.generationCode = value; return this; }
        public Builder preferredFirstName(String value) { this.preferredFirstName = value; return this; }
        public Builder gender(String value) { this.gender = value; return this; }
        public Builder multipleBirthOrder(Integer value) { this.multipleBirthOrder = value; return this; }
        public Builder sisId(String value) { this.sisId = value; return this; }
        public Builder stateStudentId(String value) { this.stateStudentId = value; return this; }
        public Builder stateFields(Map<String, Object> value) { this.stateFields = new LinkedHashMap<>(value); return this; }
        public Builder school(long value) { this.schoolId = value; return this; }
        public Builder schoolYear(Long value) { this.schoolYearId = value; return this; }
        public Builder grade(String value) { this.gradeLevel = value; return this; }
        public Builder entry(LocalDate value) { this.entryDate = value; return this; }
        public Builder entryCode(String value) { this.entryCode = value; return this; }
        public Builder fte(BigDecimal value) { this.fte = value; return this; }
        public Builder role(String value) { this.role = value; return this; }
        public Builder enrollmentStateFields(Map<String, Object> value) { this.enrollmentStateFields = new LinkedHashMap<>(value); return this; }

        public NewStudent build() {
            return new NewStudent(firstName, middleName, lastName, generationCode, preferredFirstName, birthDate, gender,
                    multipleBirthOrder, sisId, stateStudentId, stateFields, schoolId, schoolYearId, gradeLevel, entryDate,
                    entryCode, fte, role, enrollmentStateFields);
        }
    }
}
