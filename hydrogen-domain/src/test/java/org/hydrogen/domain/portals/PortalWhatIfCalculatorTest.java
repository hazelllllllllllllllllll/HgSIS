package org.hydrogen.domain.portals;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.hydrogen.domain.portals.WhatIfCalculator.AssignmentEntry;
import org.hydrogen.domain.portals.WhatIfCalculator.CategorySpec;
import org.hydrogen.domain.portals.WhatIfCalculator.GradingScale;
import org.hydrogen.domain.portals.WhatIfCalculator.ProjectionResult;
import org.junit.jupiter.api.Test;

/**
 * Pure unit tests for {@link WhatIfCalculator}: exact {@link BigDecimal} weighted and total-points
 * projections, lowest-score drop, missing/exempt/extra-credit handling, custom grading scales, and
 * strict rejection of negative hypothetical inputs.
 */
class PortalWhatIfCalculatorTest {

    private final WhatIfCalculator calculator = new WhatIfCalculator();

    @Test
    void weightedCategoriesProjectExactBigDecimalPercentagesAndLettersWithoutMutatingInputs() {
        List<CategorySpec> categories = List.of(
                new CategorySpec(10L, "Assessments", new BigDecimal("60.000"), 0),
                new CategorySpec(20L, "Assignments", new BigDecimal("40.000"), 0));

        List<AssignmentEntry> published = List.of(
                new AssignmentEntry(101L, 10L, "Assessments", "Unit 1 Exam", LocalDate.of(2026, 10, 1),
                        new BigDecimal("100.00"), true, false, new BigDecimal("78.00"), "scored"),
                new AssignmentEntry(102L, 10L, "Assessments", "Unit 2 Exam", LocalDate.of(2026, 11, 1),
                        new BigDecimal("100.00"), true, false, null, "missing"),
                new AssignmentEntry(103L, 20L, "Assignments", "Lab Report 1", LocalDate.of(2026, 10, 10),
                        new BigDecimal("50.00"), true, false, new BigDecimal("45.00"), "scored"),
                new AssignmentEntry(104L, 20L, "Assignments", "Exempt Practice", LocalDate.of(2026, 10, 15),
                        new BigDecimal("50.00"), true, false, null, "exempt"));

        // Baseline: Assessments = (78 + 0) / 200 = 39.00% * 60 = 2340; Assignments = 45 / 50 = 90.00% * 40 = 3600
        // Overall = (2340 + 3600) / 100 = 59.40% -> E
        // What-If: Unit 2 Exam hypothetical 94.00 -> Assessments = (78 + 94) / 200 = 86.00% * 60 = 5160
        // Overall = (5160 + 3600) / 100 = 87.60% -> B+
        ProjectionResult result = calculator.project(
                categories,
                published,
                Map.of(102L, new BigDecimal("94.00"), 99999L, new BigDecimal("100.00"))); // unknown ID ignored

        assertThat(result.current().percentage()).isEqualByComparingTo("59.40");
        assertThat(result.current().letterGrade()).isEqualTo("E");
        assertThat(result.current().missingCount()).isEqualTo(1);

        assertThat(result.projected().percentage()).isEqualByComparingTo("87.60");
        assertThat(result.projected().letterGrade()).isEqualTo("B+");
        assertThat(result.projected().missingCount()).isZero();
        assertThat(result.deltaPercentage()).isEqualByComparingTo("28.20");
        assertThat(result.hasHypotheticalOverrides()).isTrue();

        assertThat(result.projected().categories())
                .filteredOn(c -> "Assessments".equals(c.name()))
                .singleElement()
                .satisfies(cat -> assertThat(cat.percentage()).isEqualByComparingTo("86.00"));
    }

    @Test
    void dropLowestAndExtraCreditWorkInTotalPointsModeAndNegativeScoresAreRefused() {
        List<CategorySpec> categories = List.of(
                new CategorySpec(1L, "Quizzes", BigDecimal.ZERO, 1));
        List<AssignmentEntry> published = List.of(
                new AssignmentEntry(1L, 1L, "Quizzes", "Quiz 1", null,
                        new BigDecimal("20.00"), true, false, new BigDecimal("10.00"), "scored"),
                new AssignmentEntry(2L, 1L, "Quizzes", "Quiz 2", null,
                        new BigDecimal("20.00"), true, false, new BigDecimal("18.00"), "scored"),
                new AssignmentEntry(3L, 1L, "Quizzes", "Bonus Problem", null,
                        new BigDecimal("5.00"), true, true, null, "scored"));

        // Baseline drops Quiz 1 (10/20), keeps Quiz 2 (18/20) = 90.00% (A-).
        // What-If adds 2.00 points on Bonus Problem -> (18 + 2) / 20 = 100.00% (A).
        ProjectionResult result = calculator.project(
                categories,
                published,
                Map.of(3L, new BigDecimal("2.00")),
                GradingScale.fromRulesJson("[{\"letter\":\"A\",\"min_percent\":95},{\"letter\":\"B\",\"min_percent\":85}]"));

        assertThat(result.current().percentage()).isEqualByComparingTo("90.00");
        assertThat(result.current().letterGrade()).isEqualTo("B");
        assertThat(result.projected().percentage()).isEqualByComparingTo("100.00");
        assertThat(result.projected().letterGrade()).isEqualTo("A");

        assertThatThrownBy(() -> calculator.project(categories, published, Map.of(1L, new BigDecimal("-1.00"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("negative");
    }

    @Test
    void scientificNotationAndOversizedHypotheticalInputsAreRejectedInstantlyBeforeAnySetScale() {
        List<CategorySpec> categories = List.of(new CategorySpec(1L, "Quizzes", BigDecimal.ZERO, 0));
        List<AssignmentEntry> published = List.of(
                new AssignmentEntry(7L, 1L, "Quizzes", "Quiz 1", null,
                        new BigDecimal("20.00"), true, false, new BigDecimal("10.00"), "scored"));

        // The string parser refuses exponent forms, over-long strings, and excess scale/precision.
        for (String hostile : new String[] {
            "1e-100000000", "1e-2000000000", "1E+1000000000", "9e9", "12345678901234567", "0.12345", "1234567890123"}) {
            assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                    assertThatThrownBy(() -> WhatIfCalculator.parseHypotheticalScore(hostile))
                            .as(hostile)
                            .isInstanceOf(IllegalArgumentException.class));
        }
        assertThat(WhatIfCalculator.parseHypotheticalScore(" 92.5 ")).isEqualByComparingTo("92.5");

        // Even a hostile BigDecimal handed straight to project() on a REAL assignment id is refused before setScale.
        for (String hostile : new String[] {"1e-100000000", "1e-2000000000", "1E+1000000000"}) {
            BigDecimal poisoned = new BigDecimal(hostile);
            assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                    assertThatThrownBy(() -> calculator.project(categories, published, Map.of(7L, poisoned)))
                            .as(hostile)
                            .isInstanceOf(IllegalArgumentException.class));
        }

        Map<Long, BigDecimal> tooMany = new LinkedHashMap<>();
        for (long i = 1; i <= WhatIfCalculator.MAX_HYPOTHETICAL_ENTRIES + 1; i++) {
            tooMany.put(i, BigDecimal.ONE);
        }
        assertThatThrownBy(() -> calculator.project(categories, published, tooMany))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Too many");
    }
}
