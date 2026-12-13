package org.hydrogen.state.oh;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.hydrogen.spi.StudentFieldValidator.FieldViolation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OhioStudentFieldValidatorTest {

    private final OhioStudentFieldValidator validator = new OhioStudentFieldValidator();

    private List<FieldViolation> validate(String field, String value) {
        Map<String, String> fields = new HashMap<>();
        fields.put(field, value);
        return validator.validate(fields);
    }

    @ParameterizedTest
    @ValueSource(strings = {"AB1234567", "OH0000000", "ZZ9999999"})
    void acceptsWellFormedSsids(String ssid) {
        assertThat(validate("ssid", ssid)).isEmpty();
        assertThat(validate("state_student_id", ssid)).isEmpty();
        assertThat(OhioStudentFieldValidator.normalizeSsid(ssid)).contains(ssid);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "ab1234567",        // lower case
        "A12345678",        // one letter, eight digits
        "ABC123456",        // three letters
        "AB123456",         // six digits
        "AB12345678",       // eight digits
        "AB123456X",        // letter in the digit run
        "1234567AB",        // swapped
        " AB1234567",       // leading space
        "AB1234567 ",       // trailing space
        "AB1234567\n",      // trailing newline (the '$' anchor would let this through)
        "\tAB1234567",      // leading tab
        "AB1234567 ",  // trailing no-break space (not stripped by strip())
        "AB１２３４５６７", // full-width digits
        "АB1234567",   // Cyrillic A homoglyph
        "AB-1234567",
        "AB 1234567"
    })
    void rejectsMalformedAndPaddedSsids(String ssid) {
        assertThat(validate("ssid", ssid)).singleElement().satisfies(v -> {
            assertThat(v.field()).isEqualTo("ssid");
            assertThat(v.code()).isEqualTo("invalid_format");
        });
        assertThat(OhioStudentFieldValidator.normalizeSsid(ssid)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"043802", "000000", "999999"})
    void acceptsSixDigitIrns(String irn) {
        for (String field : List.of("irn", "district_irn", "building_irn")) {
            assertThat(validate(field, irn)).as(field).isEmpty();
        }
        assertThat(OhioStudentFieldValidator.normalizeIrn(irn)).contains(irn);
    }

    @ParameterizedTest
    @ValueSource(strings = {"04380", "0438022", "04380A", " 043802", "043802 ", "043802\n", "０４３８０２", "04-3802"})
    void rejectsMalformedAndPaddedIrns(String irn) {
        assertThat(validate("irn", irn)).singleElement().satisfies(v -> {
            assertThat(v.field()).isEqualTo("irn");
            assertThat(v.code()).isEqualTo("invalid_format");
        });
        assertThat(OhioStudentFieldValidator.normalizeIrn(irn)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "2", "3", "4", "5"})
    void acceptsDistrictRelationshipCodes(String code) {
        assertThat(validate("district_relationship", code)).isEmpty();
        assertThat(validate("residency_code", code)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "6", "9", "01", "10", "A", "-1", " 1", "1 ", "1\n", "１"})
    void rejectsOtherDistrictRelationshipCodes(String code) {
        assertThat(validate("district_relationship", code)).singleElement().satisfies(v -> {
            assertThat(v.field()).isEqualTo("district_relationship");
            assertThat(v.code()).isEqualTo("invalid_value");
            if (code.equals(code.strip())) { // the padding message lists no labels
                assertThat(v.message()).as("the residency labels carry their unverified status")
                        .contains("unverified against the EMIS Manual");
            }
        });
    }

    @Test
    void absentAndBlankValuesMeanNotProvided() {
        assertThat(validator.validate(null)).isEmpty();
        assertThat(validator.validate(Map.of())).isEmpty();
        assertThat(validate("ssid", null)).isEmpty();
        assertThat(validate("ssid", "")).isEmpty();
        assertThat(validate("ssid", "   ")).isEmpty();
        assertThat(validate("irn", " ")).isEmpty();
        assertThat(validate("district_relationship", "\t")).isEmpty();
        assertThat(validator.validate(Map.of("unrelated_field", "anything at all"))).isEmpty();
        assertThat(OhioStudentFieldValidator.normalizeSsid(null)).isEmpty();
        assertThat(OhioStudentFieldValidator.normalizeSsid("")).isEmpty();
        assertThat(OhioStudentFieldValidator.normalizeIrn(null)).isEmpty();
    }

    @Test
    void reportsEveryViolationAcrossFields() {
        List<FieldViolation> violations = validator.validate(Map.of(
                "ssid", "bad", "irn", "12", "district_relationship", "9", "uic", "0123456789"));

        assertThat(violations).extracting(FieldViolation::field)
                .containsExactlyInAnyOrder("ssid", "irn", "district_relationship");
    }

    @Test
    void neverEchoesRawFieldValuesInViolations() {
        String secret = "SECRET-PII-9f3a";
        for (String field : List.of("ssid", "state_student_id", "irn", "district_irn", "building_irn",
                "district_relationship", "residency_code")) {
            for (String value : List.of(secret, " " + secret, secret + " ", secret + "\n")) {
                for (FieldViolation v : validate(field, value)) {
                    assertThat(v.message()).as(field + " message").doesNotContain(secret).doesNotContain("PII");
                    assertThat(v.code()).doesNotContain(secret);
                    assertThat(v.field()).doesNotContain(secret);
                }
                assertThat(validate(field, value)).as(field + " rejects " + value).isNotEmpty();
            }
        }
    }

    @Test
    void returnedListIsImmutable() {
        List<FieldViolation> violations = validate("ssid", "bad");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> violations.add(new FieldViolation("a", "b", "c")))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
