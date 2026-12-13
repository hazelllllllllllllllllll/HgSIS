package org.hydrogen.domain.enrollment;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The identity fields of a student as they should be after an edit: every field, not only the changed ones,
 * so an edit starts from {@link #of(Student)} and changes what it wants. School, grade and status are not
 * here: they follow the student's enrollments.
 */
public record StudentEdit(
        String sisId,
        String stateStudentId,
        String firstName,
        String middleName,
        String lastName,
        String generationCode,
        String preferredFirstName,
        LocalDate birthDate,
        String gender,
        Integer multipleBirthOrder,
        Integer graduationCohortYear,
        Map<String, Object> stateFields) {

    public StudentEdit {
        stateFields = stateFields == null ? Map.of() : Map.copyOf(stateFields);
    }

    public static Builder of(Student student) {
        return new Builder(student);
    }

    /** Starts from the student as they are now. */
    public static final class Builder {
        private String sisId;
        private String stateStudentId;
        private String firstName;
        private String middleName;
        private String lastName;
        private String generationCode;
        private String preferredFirstName;
        private LocalDate birthDate;
        private String gender;
        private Integer multipleBirthOrder;
        private Integer graduationCohortYear;
        private Map<String, Object> stateFields;

        private Builder(Student s) {
            this.sisId = s.sisId();
            this.stateStudentId = s.stateStudentId();
            this.firstName = s.firstName();
            this.middleName = s.middleName();
            this.lastName = s.lastName();
            this.generationCode = s.generationCode();
            this.preferredFirstName = s.preferredFirstName();
            this.birthDate = s.birthDate();
            this.gender = s.gender();
            this.multipleBirthOrder = s.multipleBirthOrder();
            this.graduationCohortYear = s.graduationCohortYear();
            this.stateFields = new LinkedHashMap<>(s.stateFields());
        }

        public Builder sisId(String value) { this.sisId = value; return this; }
        public Builder stateStudentId(String value) { this.stateStudentId = value; return this; }
        public Builder firstName(String value) { this.firstName = value; return this; }
        public Builder middleName(String value) { this.middleName = value; return this; }
        public Builder lastName(String value) { this.lastName = value; return this; }
        public Builder generationCode(String value) { this.generationCode = value; return this; }
        public Builder preferredFirstName(String value) { this.preferredFirstName = value; return this; }
        public Builder birthDate(LocalDate value) { this.birthDate = value; return this; }
        public Builder gender(String value) { this.gender = value; return this; }
        public Builder multipleBirthOrder(Integer value) { this.multipleBirthOrder = value; return this; }
        public Builder graduationCohortYear(Integer value) { this.graduationCohortYear = value; return this; }
        public Builder stateFields(Map<String, Object> value) { this.stateFields = new LinkedHashMap<>(value); return this; }

        public StudentEdit build() {
            return new StudentEdit(sisId, stateStudentId, firstName, middleName, lastName, generationCode,
                    preferredFirstName, birthDate, gender, multipleBirthOrder, graduationCohortYear, stateFields);
        }
    }
}
