package org.hydrogen.cepi.mi.uic;

import java.time.LocalDate;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable student demographic record for a Michigan CEPI Request-for-UIC XML batch ({@code <StudentRequest>}).
 *
 * <p>Contains strictly operational identity matching fields required by CEPI to issue or match a
 * 10-digit Michigan Unique Identification Code (UIC). Zero Tier-3 clinical, counseling, health, or
 * housing-stability data is ever modeled.
 */
public record UicRequestRecord(
        String localStudentId,
        String lastName,
        String firstName,
        String middleName,
        LocalDate birthDate,
        String gender,
        String buildingCode) {

    private static final Pattern FIVE_DIGITS = Pattern.compile("^\\d{5}$");

    public UicRequestRecord {
        localStudentId = requireNonBlank(localStudentId, "localStudentId");
        lastName = requireNonBlank(lastName, "lastName");
        firstName = requireNonBlank(firstName, "firstName");
        middleName = trimToNull(middleName);
        Objects.requireNonNull(birthDate, "birthDate");
        gender = normalizeGender(gender);
        buildingCode = normalizeBuildingCode(buildingCode);
    }

    private static String requireNonBlank(String value, String fieldName) {
        String trimmed = trimToNull(value);
        if (trimmed == null) {
            throw new IllegalArgumentException(fieldName + " must not be blank.");
        }
        return trimmed;
    }

    private static String normalizeGender(String raw) {
        String trimmed = trimToNull(raw);
        if (trimmed == null) {
            return "X";
        }
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (upper.startsWith("F")) {
            return "F";
        }
        if (upper.startsWith("M")) {
            return "M";
        }
        return "X";
    }

    private static String normalizeBuildingCode(String raw) {
        String trimmed = trimToNull(raw);
        if (trimmed == null || !FIVE_DIGITS.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "buildingCode must be a 5-digit Michigan EEM code: " + (trimmed == null ? "<blank>" : trimmed));
        }
        return trimmed;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
