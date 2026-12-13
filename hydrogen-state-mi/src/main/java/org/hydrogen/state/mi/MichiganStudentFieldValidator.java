package org.hydrogen.state.mi;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.hydrogen.spi.StudentFieldValidator;

/**
 * Michigan student field checks. Currently the Unique Identification Code (UIC), which must be exactly 10 digits when
 * provided. (The l24-sis oracle only normalises and uniqueness-checks the UIC; the 10-digit format rule is the
 * published CEPI format and is not covered by a golden vector.)
 */
public final class MichiganStudentFieldValidator implements StudentFieldValidator {

    @Override
    public List<FieldViolation> validate(Map<String, String> fields) {
        List<FieldViolation> violations = new ArrayList<>();
        String uic = fields.get("uic");
        if (uic != null && !uic.isBlank() && !uic.strip().matches("\\d{10}")) {
            violations.add(new FieldViolation("uic", "invalid_format", "The UIC must be exactly 10 digits."));
        }
        return violations;
    }
}
