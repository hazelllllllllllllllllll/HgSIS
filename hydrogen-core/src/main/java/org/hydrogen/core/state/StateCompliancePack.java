package org.hydrogen.core.state;

import java.util.List;
import java.util.Map;

/**
 * The rules one state adds on top of the state-neutral core: the format of its student and staff
 * identifiers, and the keys it owns in the {@code state_fields_json} columns of {@code students} and
 * {@code enrollments}.
 *
 * <p>Core code never names a state. It finds the pack for a district's state with
 * {@link StateCompliancePacks#find}, which reads {@code META-INF/services/org.hydrogen.core.state.StateCompliancePack}
 * through {@link java.util.ServiceLoader}, so a state pack can ship as its own JAR.
 *
 * <p>Every {@code validate} method returns every problem it finds, not only the first, and an empty list
 * when the value is acceptable. None of them throws for bad input. A {@code null} identifier is
 * acceptable (a new student may not have a state ID yet); a {@code null} map is treated as empty, and a
 * key whose value is {@code null} clears that field and is acceptable.
 *
 * <p>Implementations must be stateless and safe to call from many threads, and must have a public
 * no-argument constructor.
 */
public interface StateCompliancePack {

    /** The two-letter postal code, upper case, such as {@code "MI"}. */
    String stateCode();

    /** The state's name for screens, such as {@code "Michigan"}. */
    String displayName();

    /** Checks a value for {@code students.state_student_id}. Violations name that field. */
    List<StateFieldViolation> validateStudentStateId(String stateStudentId);

    /** Checks a value for {@code users.state_staff_id}. Violations name that field. */
    List<StateFieldViolation> validateStaffStateId(String stateStaffId);

    /** Checks the parsed contents of {@code students.state_fields_json}. */
    List<StateFieldViolation> validateStudentStateFields(Map<String, Object> fields);

    /**
     * Checks the parsed contents of {@code enrollments.state_fields_json}. Callers also put the core
     * {@code entry_code} and {@code exit_code} columns into the map, so the state's code tables check them.
     */
    List<StateFieldViolation> validateEnrollmentStateFields(Map<String, Object> fields);

    /**
     * The state's enrollment exit codes and their labels, in code order, for pickers. Empty when the state
     * has no fixed list.
     */
    default Map<String, String> exitCodes() {
        return Map.of();
    }
}
