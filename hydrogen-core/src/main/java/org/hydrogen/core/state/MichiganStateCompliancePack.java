package org.hydrogen.core.state;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Michigan: the UIC (student) and PIC (staff) identifiers, and the CEPI MSDS fields Hydrogen keeps in
 * {@code state_fields_json}.
 *
 * <p>Student fields: {@code early_middle_college} (boolean).
 *
 * <p>Enrollment fields: {@code residency_code}, {@code entry_code} (two-digit codes),
 * {@code resident_district_code}, {@code operating_district_code}, {@code fiscal_agent_code} (five-digit
 * district codes), {@code exit_code} (an MSDS exit status, see {@link #exitCodes()}),
 * {@code act18_center_program} (boolean: the seat is in an Act 18 / Type 19 career-tech center) and
 * {@code cte_center_building_code} (the center's five-digit building code). Codes are strings, never
 * numbers, so leading zeros survive.
 *
 * <p>Residency and entry codes are checked for shape only. CEPI publishes the exit status table this pack
 * checks against; the residency table has not yet been sourced from the MSDS manual, and entry codes are
 * district-defined.
 */
public final class MichiganStateCompliancePack implements StateCompliancePack {

    private static final Pattern TEN_DIGITS = Pattern.compile("[0-9]{10}");
    private static final Pattern FIVE_DIGITS = Pattern.compile("[0-9]{5}");
    private static final Pattern TWO_DIGITS = Pattern.compile("[0-9]{2}");

    /**
     * MSDS district exit status codes. Source: CEPI MSDS Collection Details Manual, Enrollment component,
     * 2025-2026 edition (the same list l24-sis seeds in db/seeds/msds_codes.yml).
     */
    private static final Map<String, String> EXIT_CODES;

    static {
        Map<String, String> codes = new LinkedHashMap<>();
        codes.put("01", "Graduated from general education with a high school diploma");
        codes.put("02", "Graduated from general education with a high school diploma and applied to a "
                + "degree-granting college or university");
        codes.put("03", "Graduated from an alternative program with a high school diploma");
        codes.put("04", "Graduated from general education with a high school diploma and applied to a "
                + "non-degree-granting institution");
        codes.put("05", "Completed general education with an equivalency certificate (GED)");
        codes.put("06", "Completed general education with other certificate");
        codes.put("07", "Dropped out of school");
        codes.put("08", "Enrolled in another public school district in Michigan");
        codes.put("09", "Moved out of state");
        codes.put("10", "Expelled from the school district (no further services)");
        codes.put("11", "Enlisted in military or Job Corps");
        codes.put("12", "Deceased");
        codes.put("13", "Incarcerated");
        codes.put("14", "Enrolled in home school");
        codes.put("15", "Enrolled in non-public school");
        codes.put("16", "Unknown");
        codes.put("17", "Placed in a recovery or rehabilitative program");
        codes.put("18", "Left Adult Education");
        codes.put("19", "Expected to continue in the same school district");
        codes.put("20", "Received Special Education certificate of completion and exited the K-12 system");
        codes.put("21", "Special Education - Reached maximum age and exited the K-12 system");
        codes.put("40", "Graduated from a Middle College with both a high school diploma and an Associate's "
                + "Degree or other advanced certificate");
        codes.put("41", "Graduated from a Middle College with only a high school diploma");
        codes.put("42", "Graduated from another district");
        EXIT_CODES = Collections.unmodifiableMap(codes);
    }

    private static final Set<String> STUDENT_FIELDS = Set.of("early_middle_college");

    private static final Set<String> ENROLLMENT_FIELDS = Set.of(
            "residency_code",
            "resident_district_code",
            "operating_district_code",
            "fiscal_agent_code",
            "entry_code",
            "exit_code",
            "act18_center_program",
            "cte_center_building_code");

    @Override
    public String stateCode() {
        return "MI";
    }

    @Override
    public String displayName() {
        return "Michigan";
    }

    @Override
    public List<StateFieldViolation> validateStudentStateId(String stateStudentId) {
        return tenDigitId("state_student_id", "A UIC", stateStudentId);
    }

    @Override
    public List<StateFieldViolation> validateStaffStateId(String stateStaffId) {
        return tenDigitId("state_staff_id", "A PIC", stateStaffId);
    }

    @Override
    public List<StateFieldViolation> validateStudentStateFields(Map<String, Object> fields) {
        List<StateFieldViolation> violations = new ArrayList<>();
        if (fields == null) {
            return violations;
        }
        for (Map.Entry<String, Object> field : fields.entrySet()) {
            String key = field.getKey();
            Object value = field.getValue();
            if (!STUDENT_FIELDS.contains(key)) {
                violations.add(unknownField(key));
            } else if (value != null) {
                requireBoolean(key, value, violations);
            }
        }
        return violations;
    }

    @Override
    public List<StateFieldViolation> validateEnrollmentStateFields(Map<String, Object> fields) {
        List<StateFieldViolation> violations = new ArrayList<>();
        if (fields == null) {
            return violations;
        }
        for (Map.Entry<String, Object> field : fields.entrySet()) {
            String key = field.getKey();
            Object value = field.getValue();
            if (!ENROLLMENT_FIELDS.contains(key)) {
                violations.add(unknownField(key));
                continue;
            }
            if (value == null) {
                continue;
            }
            switch (key) {
                case "residency_code", "entry_code" ->
                        requireCode(key, value, TWO_DIGITS, "a two-digit MSDS code, such as 01", violations);
                case "resident_district_code", "operating_district_code", "fiscal_agent_code" ->
                        requireCode(key, value, FIVE_DIGITS, "a five-digit district code, such as 82010", violations);
                case "cte_center_building_code" ->
                        requireCode(key, value, FIVE_DIGITS, "a five-digit building code", violations);
                case "act18_center_program" -> requireBoolean(key, value, violations);
                case "exit_code" -> {
                    if (!(value instanceof String code)) {
                        violations.add(new StateFieldViolation(key, StateFieldViolation.TYPE,
                                "The exit code must be text, such as \"19\"."));
                    } else if (!EXIT_CODES.containsKey(code)) {
                        violations.add(new StateFieldViolation(key, StateFieldViolation.UNKNOWN_CODE,
                                "\"" + code + "\" is not a Michigan MSDS exit status code."));
                    }
                }
                default -> throw new IllegalStateException("Unhandled Michigan enrollment field " + key);
            }
        }
        return violations;
    }

    @Override
    public Map<String, String> exitCodes() {
        return EXIT_CODES;
    }

    private static List<StateFieldViolation> tenDigitId(String field, String name, String value) {
        if (value == null || TEN_DIGITS.matcher(value).matches()) {
            return List.of();
        }
        return List.of(new StateFieldViolation(field, StateFieldViolation.FORMAT,
                name + " is exactly 10 digits, with no spaces or letters."));
    }

    private static void requireCode(
            String key, Object value, Pattern shape, String expected, List<StateFieldViolation> violations) {
        if (!(value instanceof String text)) {
            violations.add(new StateFieldViolation(key, StateFieldViolation.TYPE,
                    key + " must be text so leading zeros are kept: " + expected + "."));
        } else if (!shape.matcher(text).matches()) {
            violations.add(new StateFieldViolation(key, StateFieldViolation.FORMAT, key + " must be " + expected + "."));
        }
    }

    private static void requireBoolean(String key, Object value, List<StateFieldViolation> violations) {
        if (!(value instanceof Boolean)) {
            violations.add(new StateFieldViolation(key, StateFieldViolation.TYPE, key + " must be true or false."));
        }
    }

    private static StateFieldViolation unknownField(String key) {
        return new StateFieldViolation(key, StateFieldViolation.UNKNOWN_FIELD,
                "Michigan has no state field called " + key + ".");
    }
}
