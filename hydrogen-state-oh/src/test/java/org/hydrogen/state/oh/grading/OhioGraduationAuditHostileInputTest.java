package org.hydrogen.state.oh.grading;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.grading.GraduationAuditInput.CurriculumOverride;
import org.hydrogen.spi.grading.GraduationAuditInput.Requirement;
import org.junit.jupiter.api.Test;

/**
 * A negligible requirement or override value (e.g. {@code 1E-50000000}) must cost nothing. Rounding or subtracting it
 * raw would allocate a 50-million-digit number, so it is read as zero, the same as a negligible transcript credit.
 */
class OhioGraduationAuditHostileInputTest {

    private static final BigDecimal TINY = new BigDecimal("1E-50000000");
    private static final Duration BUDGET = Duration.ofSeconds(5);
    private final OhioGraduationAudit audit = new OhioGraduationAudit();

    @Test
    void aNegligibleOverrideIsZeroAndCostsNothing() {
        GraduationAudit result = assertTimeoutPreemptively(BUDGET, () -> audit.audit(new GraduationAuditInput(
                List.of(), List.of(), List.of(new CurriculumOverride("math", TINY)), null)));

        assertThat(area(result, "math").required()).isEqualTo(new BigDecimal("0.00"));
    }

    @Test
    void aNegligibleFineArtsOverrideIsZeroAndCostsNothing() {
        GraduationAudit result = assertTimeoutPreemptively(BUDGET, () -> audit.audit(new GraduationAuditInput(
                List.of(), List.of(), List.of(new CurriculumOverride("fine_arts", TINY)), null)));

        assertThat(result.totalRequired()).isEqualTo(new BigDecimal("20.00"));
    }

    @Test
    void aNegligibleSuppliedRequirementIsZeroAndCostsNothing() {
        GraduationAudit result = assertTimeoutPreemptively(BUDGET, () -> audit.audit(new GraduationAuditInput(
                List.of(new Requirement("ela", "English Language Arts", new BigDecimal("4.00")),
                        new Requirement("elective", "Electives", TINY)),
                List.of(), List.of(), null)));

        assertThat(area(result, "elective").required()).isEqualTo(new BigDecimal("0.00"));
        assertThat(result.totalRequired()).isEqualTo(new BigDecimal("4.50"));
    }

    private static GraduationAudit.AreaProgress area(GraduationAudit result, String key) {
        return result.areas().stream().filter(a -> a.area().equals(key)).findFirst().orElseThrow();
    }
}
