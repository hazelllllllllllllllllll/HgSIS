package org.hydrogen.core.state;

import java.util.Objects;

/**
 * One problem a {@link StateCompliancePack} found in a value.
 *
 * @param field the column or {@code state_fields_json} key at fault, such as {@code state_student_id}
 * @param code what kind of problem: {@link #FORMAT}, {@link #TYPE}, {@link #UNKNOWN_FIELD} or
 *     {@link #UNKNOWN_CODE}
 * @param message a sentence a registrar can act on
 */
public record StateFieldViolation(String field, String code, String message) {

    /** The value is the right type but the wrong shape, such as a 9-digit UIC. */
    public static final String FORMAT = "format";

    /** The value is the wrong JSON type, such as a number where a string keeps leading zeros. */
    public static final String TYPE = "type";

    /** The pack does not own this {@code state_fields_json} key; usually a typo. */
    public static final String UNKNOWN_FIELD = "unknown_field";

    /** The value is not in the state's code table. */
    public static final String UNKNOWN_CODE = "unknown_code";

    public StateFieldViolation {
        Objects.requireNonNull(field, "field");
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(message, "message");
    }
}
