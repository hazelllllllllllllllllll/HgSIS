package org.hydrogen.state.oh;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.hydrogen.spi.StudentFieldValidator;

/**
 * Ohio student field checks for EMIS reporting:
 *
 * <ul>
 *   <li><b>SSID</b> (Statewide Student Identifier): 9 ASCII characters — 2 uppercase letters followed by 7 digits
 *       (e.g. {@code OH1234567}). Rejects leading/trailing whitespace padding bypasses and invalid characters.</li>
 *   <li><b>IRN</b> (Information Retrieval Number): 6 ASCII digits identifying an Ohio district or building
 *       (e.g. {@code 043802}).</li>
 *   <li><b>Residency / District Relationship</b>: codes {@code 1} to {@code 5}, labelled here {@code 1} (Resident),
 *       {@code 2} (Open Enrollment), {@code 3} (Tuition/Contract), {@code 4} (Court-Placed),
 *       {@code 5} (Community School).</li>
 * </ul>
 *
 * <p><b>Unverified against the EMIS Manual.</b> The residency code set and its labels were not checked against the
 * current ODEW EMIS Manual. Treat them as placeholders until someone verifies them against the published manual,
 * and do not rely on the labels in user-facing EMIS reports.
 *
 * <p>Error messages never echo raw field values so student PII is never leaked into logs or responses.
 */
public final class OhioStudentFieldValidator implements StudentFieldValidator {

    private static final Pattern SSID_PATTERN = Pattern.compile("^[A-Z]{2}[0-9]{7}$");
    private static final Pattern IRN_PATTERN = Pattern.compile("^[0-9]{6}$");
    private static final Set<String> VALID_RESIDENCY_CODES = Set.of("1", "2", "3", "4", "5");

    private static final List<String> SSID_FIELDS = List.of("ssid", "state_student_id");
    private static final List<String> IRN_FIELDS = List.of("irn", "district_irn", "building_irn");
    private static final List<String> RESIDENCY_FIELDS = List.of("district_relationship", "residency_code");

    @Override
    public List<FieldViolation> validate(Map<String, String> fields) {
        if (fields == null || fields.isEmpty()) {
            return List.of();
        }
        List<FieldViolation> violations = new ArrayList<>();

        for (String field : SSID_FIELDS) {
            validateSsidField(field, fields.get(field), violations);
        }
        for (String field : IRN_FIELDS) {
            validateIrnField(field, fields.get(field), violations);
        }
        for (String field : RESIDENCY_FIELDS) {
            validateResidencyField(field, fields.get(field), violations);
        }
        return List.copyOf(violations);
    }

    /**
     * Safely validates and returns a canonical Ohio SSID without silently accepting padded or lowercase bypasses.
     *
     * @param raw candidate SSID
     * @return the validated SSID, or {@link Optional#empty()} if null, blank, whitespace-padded, or malformed
     */
    public static Optional<String> normalizeSsid(String raw) {
        if (raw == null || raw.isEmpty() || !raw.equals(raw.strip())) {
            return Optional.empty();
        }
        if (!SSID_PATTERN.matcher(raw).matches()) {
            return Optional.empty();
        }
        return Optional.of(raw);
    }

    /**
     * Safely validates and returns a canonical 6-digit Ohio IRN without silently accepting whitespace padding.
     */
    public static Optional<String> normalizeIrn(String raw) {
        if (raw == null || raw.isEmpty() || !raw.equals(raw.strip())) {
            return Optional.empty();
        }
        if (!IRN_PATTERN.matcher(raw).matches()) {
            return Optional.empty();
        }
        return Optional.of(raw);
    }

    private static void validateSsidField(String field, String raw, List<FieldViolation> violations) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        if (!raw.equals(raw.strip())) {
            violations.add(new FieldViolation(
                    field,
                    "invalid_format",
                    "The SSID must not contain leading or trailing whitespace."));
            return;
        }
        if (!SSID_PATTERN.matcher(raw).matches()) {
            violations.add(new FieldViolation(
                    field,
                    "invalid_format",
                    "The SSID must be exactly 2 uppercase ASCII letters followed by 7 digits."));
        }
    }

    private static void validateIrnField(String field, String raw, List<FieldViolation> violations) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        if (!raw.equals(raw.strip())) {
            violations.add(new FieldViolation(
                    field,
                    "invalid_format",
                    "The IRN must not contain leading or trailing whitespace."));
            return;
        }
        if (!IRN_PATTERN.matcher(raw).matches()) {
            violations.add(new FieldViolation(
                    field,
                    "invalid_format",
                    "The IRN must be exactly 6 ASCII digits."));
        }
    }

    private static void validateResidencyField(String field, String raw, List<FieldViolation> violations) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        if (!raw.equals(raw.strip())) {
            violations.add(new FieldViolation(
                    field,
                    "invalid_value",
                    "The district relationship code must not contain leading or trailing whitespace."));
            return;
        }
        if (!VALID_RESIDENCY_CODES.contains(raw)) {
            violations.add(new FieldViolation(
                    field,
                    "invalid_value",
                    "The district relationship code must be one of 1 (Resident), 2 (Open Enrollment), "
                            + "3 (Tuition/Contract), 4 (Court-Placed), or 5 (Community School). "
                            + "These labels are unverified against the EMIS Manual."));
        }
    }
}
