package org.hydrogen.state.mi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.NoSuchElementException;
import org.hydrogen.spi.PackKey;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.StudentFieldValidator.FieldViolation;
import org.junit.jupiter.api.Test;

/** ("MI", 2025) and ("MI", 2026) coexist side by side in one JVM and resolve by (stateCode, schoolYearStart). */
class TwoYearResolutionTest {

    @Test
    void serviceLoaderRegistersBothMichiganYearsSideBySide() {
        StateCompliancePackRegistry registry = StateCompliancePackRegistry.fromServiceLoader();

        assertThat(registry.keys()).containsExactlyInAnyOrder(new PackKey("MI", 2025), new PackKey("MI", 2026));

        StateCompliancePack y2025 = registry.require("MI", 2025);
        StateCompliancePack y2026 = registry.require("mi", 2026);
        assertThat(y2025).isInstanceOf(Michigan2025StatePack.class).isNotSameAs(y2026);
        assertThat(y2026).isInstanceOf(Michigan2026StatePack.class);
        assertThat(y2025.schoolYearStart()).isEqualTo(2025);
        assertThat(y2026.schoolYearStart()).isEqualTo(2026);
        assertThat(y2025.stateCode()).isEqualTo("MI");
        assertThat(y2026.stateStudentIdLabel()).isEqualTo("UIC");
        assertThat(y2025.key()).isEqualTo(new PackKey("MI", 2025));
        assertThat(y2025.countDayAuditor()).isNotNull();
        assertThat(y2025.graduationAuditor()).isNotNull();
        assertThat(y2025.studentFieldValidator()).isNotNull();
    }

    @Test
    void anUnknownYearOrStateIsReportedWithWhatIsAvailable() {
        StateCompliancePackRegistry registry = StateCompliancePackRegistry.fromServiceLoader();

        assertThat(registry.find("MI", 2027)).isEmpty();
        assertThat(registry.find("OH", 2026)).isEmpty();
        assertThatThrownBy(() -> registry.require("MI", 2027))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessageContaining("MI-2027")
                .hasMessageContaining("MI-2025")
                .hasMessageContaining("MI-2026");
    }

    @Test
    void twoPacksForTheSameStateAndYearAreRejected() {
        assertThatThrownBy(() -> new StateCompliancePackRegistry(List.of(new Michigan2026StatePack(), new Michigan2026StatePack())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MI-2026");
    }

    @Test
    void aPackBuiltForAnotherSpiVersionIsRefused() {
        StateCompliancePack future = new Michigan2026StatePack() {
            @Override
            public int spiVersion() {
                return 99;
            }
        };
        assertThatThrownBy(() -> new StateCompliancePackRegistry(List.of(future)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SPI version 99");
    }

    @Test
    void michiganValidatesTheTenDigitUic() {
        var validator = StateCompliancePackRegistry.fromServiceLoader().require("MI", 2026).studentFieldValidator();

        assertThat(validator.validate(java.util.Map.of("uic", "1234567890"))).isEmpty();
        assertThat(validator.validate(java.util.Map.of())).as("not provided is not invalid").isEmpty();
        assertThat(validator.validate(java.util.Map.of("uic", " 12345 ")))
                .containsExactly(new FieldViolation("uic", "invalid_format", "The UIC must be exactly 10 digits."));
        assertThat(validator.validate(java.util.Map.of("uic", "12345678AB"))).hasSize(1);
    }
}
