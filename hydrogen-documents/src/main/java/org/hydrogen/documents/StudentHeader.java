package org.hydrogen.documents;

import java.time.LocalDate;
import java.util.Objects;

/**
 * Immutable student identity block for academic and special-education print documents.
 */
public record StudentHeader(
        String legalFirstName,
        String legalLastName,
        LocalDate birthDate,
        String sisId,
        String stateUic,
        String gradeLevel,
        Integer graduationYear,
        LocalDate entryDate
) {
    public StudentHeader {
        Objects.requireNonNull(legalFirstName, "legalFirstName");
        Objects.requireNonNull(legalLastName, "legalLastName");
        sisId = sisId == null ? "" : sisId;
        stateUic = stateUic == null ? "" : stateUic;
        gradeLevel = gradeLevel == null ? "" : gradeLevel;
    }

    public String legalFullName() {
        return (legalFirstName + " " + legalLastName).strip();
    }
}
