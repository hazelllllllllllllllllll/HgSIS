package org.hydrogen.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.Test;

class StateCompliancePackRegistryTest {

    @Test
    void resolvesMultipleStatesAndYearsAndRefusesDuplicatesOrWrongSpiVersion() {
        StateCompliancePack mi = stubPack("MI", 2026, SpiVersion.CURRENT);
        StateCompliancePack oh = stubPack("OH", 2026, SpiVersion.CURRENT);

        StateCompliancePackRegistry registry = new StateCompliancePackRegistry(List.of(mi, oh));
        assertThat(registry.keys()).containsExactlyInAnyOrder(new PackKey("MI", 2026), new PackKey("OH", 2026));
        assertThat(registry.require("MI", 2026)).isSameAs(mi);
        assertThat(registry.require("OH", 2026)).isSameAs(oh);
        assertThat(registry.find("IN", 2026)).isEmpty();
        assertThatThrownBy(() -> registry.require("IN", 2026)).isInstanceOf(NoSuchElementException.class);

        assertThatThrownBy(() -> new StateCompliancePackRegistry(List.of(mi, stubPack("MI", 2026, SpiVersion.CURRENT))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Two packs claim");

        assertThatThrownBy(() -> new StateCompliancePackRegistry(List.of(stubPack("MI", 2026, SpiVersion.CURRENT + 1))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SPI version");
    }

    private static StateCompliancePack stubPack(String state, int year, int spiVersion) {
        return new StateCompliancePack() {
            @Override
            public String stateCode() {
                return state;
            }

            @Override
            public int schoolYearStart() {
                return year;
            }

            @Override
            public int spiVersion() {
                return spiVersion;
            }

            @Override
            public String stateStudentIdLabel() {
                return "ID";
            }

            @Override
            public GraduationAuditor graduationAuditor() {
                throw new UnsupportedOperationException();
            }

            @Override
            public CountDayAuditor countDayAuditor() {
                throw new UnsupportedOperationException();
            }

            @Override
            public StudentFieldValidator studentFieldValidator() {
                throw new UnsupportedOperationException();
            }
        };
    }
}
