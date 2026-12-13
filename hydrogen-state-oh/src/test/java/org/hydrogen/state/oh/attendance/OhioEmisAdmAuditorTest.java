package org.hydrogen.state.oh.attendance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import java.util.ServiceLoader;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.attendance.CountDayInput;
import org.junit.jupiter.api.Test;

/**
 * Ohio funds membership through EMIS ADM/FTE reporting, not a Michigan-style Count Day. Until a real EMIS audit
 * exists, both Ohio packs must refuse to produce a Count Day report rather than return Michigan's answer.
 */
class OhioEmisAdmAuditorTest {

    private static final String MESSAGE = "Ohio EMIS ADM/FTE audit is not implemented";

    @Test
    void bothOhioPacksRefuseTheCountDayAudit() {
        CountDayInput input = new CountDayInput(LocalDate.of(2026, 10, 7), null, List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null);
        int ohioPacks = 0;
        for (StateCompliancePack pack : ServiceLoader.load(StateCompliancePack.class)) {
            if (!pack.stateCode().equals("OH")) {
                continue;
            }
            ohioPacks++;
            assertThat(pack.countDayAuditor()).isInstanceOf(OhioEmisAdmAuditor.class);
            assertThatThrownBy(() -> pack.countDayAuditor().audit(input))
                    .isExactlyInstanceOf(UnsupportedOperationException.class)
                    .hasMessage(MESSAGE);
            assertThatThrownBy(() -> pack.countDayAuditor().audit(null))
                    .isExactlyInstanceOf(UnsupportedOperationException.class)
                    .hasMessage(MESSAGE);
        }
        assertThat(ohioPacks).isEqualTo(2);
    }
}
