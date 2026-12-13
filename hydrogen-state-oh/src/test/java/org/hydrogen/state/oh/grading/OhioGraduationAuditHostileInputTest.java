package org.hydrogen.state.oh.grading;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.util.List;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.grading.GraduationAuditInput.CurriculumOverride;
import org.hydrogen.spi.grading.GraduationAuditInput.Requirement;
import org.hydrogen.spi.grading.TranscriptEntry;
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

    @Test
    void aTwoMillionDigitCreditIsRefusedQuicklyAndTheMessageNeverEchoesIt() {
        BigDecimal huge = twoMillionDigits();
        TranscriptEntry row = new TranscriptEntry(42, "ENG9", "English 9", "A", "standard", true, "ela", huge, huge,
                true, huge, BigDecimal.ZERO, BigDecimal.ZERO, false, false, null);

        IllegalArgumentException refused = assertTimeoutPreemptively(Duration.ofSeconds(1), () ->
                assertThrows(IllegalArgumentException.class,
                        () -> audit.audit(new GraduationAuditInput(List.of(), List.of(row), List.of(), null))));

        assertThat(refused).hasMessage("Credit value exceeds safe precision (transcript entry 42)");
    }

    @Test
    void aTwoMillionDigitOverrideIsRefusedQuickly() {
        BigDecimal huge = twoMillionDigits();
        IllegalArgumentException refused = assertTimeoutPreemptively(Duration.ofSeconds(1), () ->
                assertThrows(IllegalArgumentException.class, () -> audit.audit(new GraduationAuditInput(
                        List.of(), List.of(), List.of(new CurriculumOverride("math", huge)), null))));

        assertThat(refused).hasMessage("Credit value exceeds safe precision (override area math)");
    }

    /**
     * About two million significant digits, built from a bit shift because parsing a 2M-digit string is itself
     * quadratic and would make the fixture, not the audit, the slow part.
     */
    private static BigDecimal twoMillionDigits() {
        return new BigDecimal(BigInteger.ONE.shiftLeft(6_650_000).subtract(BigInteger.ONE), 2_000_000);
    }

    private static GraduationAudit.AreaProgress area(GraduationAudit result, String key) {
        return result.areas().stream().filter(a -> a.area().equals(key)).findFirst().orElseThrow();
    }
}
