package org.hydrogen.cepi.mi.uic;

import java.time.LocalDate;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Immutable batch envelope for a Michigan CEPI Request-for-UIC XML submission ({@code <RequestForUICGroup>}).
 */
public record UicRequestBatch(
        String batchKey,
        String submittingEntityCode,
        String schoolYear,
        LocalDate submissionDate,
        List<UicRequestRecord> requests) {

    private static final Pattern FIVE_DIGITS = Pattern.compile("^\\d{5}$");

    public UicRequestBatch {
        batchKey = trimToNull(batchKey);
        submittingEntityCode = trimToNull(submittingEntityCode);
        if (submittingEntityCode == null || !FIVE_DIGITS.matcher(submittingEntityCode).matches()) {
            throw new IllegalArgumentException(
                    "submittingEntityCode must be a 5-digit Michigan EEM district code.");
        }
        schoolYear = trimToNull(schoolYear);
        if (schoolYear == null) {
            throw new IllegalArgumentException("schoolYear must not be blank (e.g. 2026-2027).");
        }
        requests = requests == null ? List.of() : List.copyOf(requests);
    }

    public UicRequestBatch(
            String batchKey,
            String submittingEntityCode,
            String schoolYear,
            List<UicRequestRecord> requests) {
        this(batchKey, submittingEntityCode, schoolYear, null, requests);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
