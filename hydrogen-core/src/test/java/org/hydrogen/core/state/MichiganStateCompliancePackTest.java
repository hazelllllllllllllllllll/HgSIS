package org.hydrogen.core.state;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import org.junit.jupiter.api.Test;

/**
 * The Michigan pack: UIC and PIC formats, the student and enrollment fields it owns in
 * {@code state_fields_json}, and the MSDS exit codes. Also checks that the pack is found through
 * {@link ServiceLoader}, which is how core code reaches it without depending on it.
 */
class MichiganStateCompliancePackTest {

    private final StateCompliancePack mi = new MichiganStateCompliancePack();

    // ---- identity ----------------------------------------------------------------------------

    @Test
    void identifiesItselfAsMichigan() {
        assertThat(mi.stateCode()).isEqualTo("MI");
        assertThat(mi.displayName()).isEqualTo("Michigan");
    }

    @Test
    void isFoundThroughServiceLoaderAndByStateCode() {
        assertThat(ServiceLoader.load(StateCompliancePack.class).stream().map(ServiceLoader.Provider::type))
                .contains(MichiganStateCompliancePack.class);
        assertThat(StateCompliancePacks.find("MI")).get().isInstanceOf(MichiganStateCompliancePack.class);
        assertThat(StateCompliancePacks.find("mi")).get().isInstanceOf(MichiganStateCompliancePack.class);
        assertThat(StateCompliancePacks.find("ZZ")).isEmpty();
        assertThat(StateCompliancePacks.find(null)).isEmpty();
    }

    // ---- UIC (student) and PIC (staff) -------------------------------------------------------

    @Test
    void aUicIsExactlyTenDigits() {
        assertThat(mi.validateStudentStateId("1234567890")).isEmpty();
        assertThat(mi.validateStudentStateId("0012345678")).as("leading zeros are kept").isEmpty();

        for (String bad : List.of("123456789", "12345678901", "12345A7890", " 1234567890", "１２３４５６７８９０", "")) {
            assertThat(mi.validateStudentStateId(bad)).as("'" + bad + "'")
                    .singleElement()
                    .satisfies(v -> {
                        assertThat(v.field()).isEqualTo("state_student_id");
                        assertThat(v.code()).isEqualTo("format");
                        assertThat(v.message()).contains("UIC").contains("10 digits");
                    });
        }
    }

    @Test
    void aMissingUicIsAllowedBecauseNewStudentsWaitForOne() {
        assertThat(mi.validateStudentStateId(null)).isEmpty();
    }

    @Test
    void aPicIsExactlyTenDigits() {
        assertThat(mi.validateStaffStateId("9876543210")).isEmpty();
        assertThat(mi.validateStaffStateId(null)).isEmpty();
        assertThat(mi.validateStaffStateId("98765")).singleElement().satisfies(v -> {
            assertThat(v.field()).isEqualTo("state_staff_id");
            assertThat(v.code()).isEqualTo("format");
            assertThat(v.message()).contains("PIC");
        });
    }

    // ---- student state fields -----------------------------------------------------------------

    @Test
    void studentFieldsAcceptEarlyMiddleCollegeAsABoolean() {
        assertThat(mi.validateStudentStateFields(Map.of())).isEmpty();
        assertThat(mi.validateStudentStateFields(Map.of("early_middle_college", true))).isEmpty();
        assertThat(mi.validateStudentStateFields(Map.of("early_middle_college", "yes")))
                .singleElement()
                .satisfies(v -> {
                    assertThat(v.field()).isEqualTo("early_middle_college");
                    assertThat(v.code()).isEqualTo("type");
                });
    }

    @Test
    void studentFieldsRejectKeysThePackDoesNotOwnSoTyposAreCaught() {
        assertThat(mi.validateStudentStateFields(Map.of("early_midle_college", true)))
                .singleElement()
                .satisfies(v -> {
                    assertThat(v.field()).isEqualTo("early_midle_college");
                    assertThat(v.code()).isEqualTo("unknown_field");
                });
    }

    @Test
    void aNullFieldMapIsTreatedAsEmpty() {
        assertThat(mi.validateStudentStateFields(null)).isEmpty();
        assertThat(mi.validateEnrollmentStateFields(null)).isEmpty();
    }

    // ---- enrollment state fields --------------------------------------------------------------

    @Test
    void enrollmentFieldsAcceptAFullValidMichiganEnrollment() {
        Map<String, Object> fields = new HashMap<>();
        fields.put("residency_code", "01");
        fields.put("resident_district_code", "82010");
        fields.put("operating_district_code", "82010");
        fields.put("fiscal_agent_code", "82000");
        fields.put("entry_code", "02");
        fields.put("exit_code", "19");
        fields.put("act18_center_program", true);
        fields.put("cte_center_building_code", "01234");

        assertThat(mi.validateEnrollmentStateFields(fields)).isEmpty();
    }

    @Test
    void districtCodesAreFiveDigitStringsSoLeadingZerosSurvive() {
        assertThat(mi.validateEnrollmentStateFields(Map.of("resident_district_code", "01010"))).isEmpty();

        assertThat(mi.validateEnrollmentStateFields(Map.of("resident_district_code", "8201")))
                .singleElement().satisfies(v -> {
                    assertThat(v.field()).isEqualTo("resident_district_code");
                    assertThat(v.code()).isEqualTo("format");
                });
        assertThat(mi.validateEnrollmentStateFields(Map.of("operating_district_code", 82010)))
                .as("a number would lose leading zeros")
                .singleElement().satisfies(v -> assertThat(v.code()).isEqualTo("type"));
        assertThat(mi.validateEnrollmentStateFields(Map.of("fiscal_agent_code", "8200X")))
                .singleElement().satisfies(v -> assertThat(v.field()).isEqualTo("fiscal_agent_code"));
    }

    @Test
    void residencyCodesAreTwoDigitCodes() {
        assertThat(mi.validateEnrollmentStateFields(Map.of("residency_code", "1")))
                .singleElement().satisfies(v -> {
                    assertThat(v.field()).isEqualTo("residency_code");
                    assertThat(v.code()).isEqualTo("format");
                });
    }

    @Test
    void exitCodesMustBeMsdsExitStatusCodes() {
        for (String code : List.of("01", "07", "08", "12", "19", "21", "40", "41", "42")) {
            assertThat(mi.validateEnrollmentStateFields(Map.of("exit_code", code))).as(code).isEmpty();
        }
        for (String code : List.of("00", "22", "39", "43", "99", "1", "ab")) {
            assertThat(mi.validateEnrollmentStateFields(Map.of("exit_code", code))).as(code)
                    .singleElement().satisfies(v -> {
                        assertThat(v.field()).isEqualTo("exit_code");
                        assertThat(v.code()).isEqualTo("unknown_code");
                    });
        }
    }

    @Test
    void theExitCodeListIsPublishedWithLabelsForPickers() {
        assertThat(mi.exitCodes())
                .containsEntry("19", "Expected to continue in the same school district")
                .containsEntry("12", "Deceased")
                .hasSize(24);
    }

    @Test
    void entryCodesAreTwoDigitCodesAndCteFlagsAreTyped() {
        assertThat(mi.validateEnrollmentStateFields(Map.of("entry_code", "2")))
                .singleElement().satisfies(v -> assertThat(v.field()).isEqualTo("entry_code"));
        assertThat(mi.validateEnrollmentStateFields(Map.of("act18_center_program", "true")))
                .singleElement().satisfies(v -> assertThat(v.code()).isEqualTo("type"));
        assertThat(mi.validateEnrollmentStateFields(Map.of("cte_center_building_code", "123")))
                .singleElement().satisfies(v -> assertThat(v.code()).isEqualTo("format"));
    }

    @Test
    void everyProblemIsReportedNotOnlyTheFirst() {
        Map<String, Object> fields = new HashMap<>();
        fields.put("resident_district_code", "1");
        fields.put("exit_code", "99");
        fields.put("mystery", "x");

        assertThat(mi.validateEnrollmentStateFields(fields))
                .extracting(StateFieldViolation::field)
                .containsExactlyInAnyOrder("resident_district_code", "exit_code", "mystery");
    }

    @Test
    void aNullValueClearsAFieldAndIsAllowed() {
        Map<String, Object> enrollment = new HashMap<>();
        enrollment.put("exit_code", null);
        assertThat(mi.validateEnrollmentStateFields(enrollment)).isEmpty();
        Map<String, Object> student = new HashMap<>();
        student.put("early_middle_college", null);
        assertThat(mi.validateStudentStateFields(student)).isEmpty();
    }
}
