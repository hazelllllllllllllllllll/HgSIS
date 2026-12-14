package org.hydrogen.domain.grading.gradebook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.hydrogen.domain.grading.gradebook.GradebookCalculator.AssignmentSpec;
import org.hydrogen.domain.grading.gradebook.GradebookCalculator.CategorySpec;
import org.hydrogen.domain.grading.gradebook.GradebookCalculator.ParsedScore;
import org.hydrogen.domain.grading.gradebook.GradebookCalculator.ScoreSpec;
import org.hydrogen.domain.grading.gradebook.GradebookCalculator.StudentGradeResult;
import org.hydrogen.spi.grading.GradeBand;
import org.junit.jupiter.api.Test;

/** Pure-JVM tests for {@link GradebookCalculator} and {@link GradingScaleRules} (exact {@link BigDecimal} math). */
class GradebookCalculatorTest {

    @Test
    void parsesAllShorthandCodesNumericAndPercentagesWithExactBigDecimal() {
        BigDecimal ten = new BigDecimal("10.00");
        BigDecimal twentyFive = new BigDecimal("25.00");

        assertThat(GradebookCalculator.parseShorthand("", ten))
                .isEqualTo(new ParsedScore(null, ScoreStatus.SCORED, true));
        assertThat(GradebookCalculator.parseShorthand("   ", ten))
                .isEqualTo(new ParsedScore(null, ScoreStatus.SCORED, true));

        assertThat(GradebookCalculator.parseShorthand("M", ten))
                .isEqualTo(new ParsedScore(null, ScoreStatus.MISSING, false));
        assertThat(GradebookCalculator.parseShorthand("missing", ten))
                .isEqualTo(new ParsedScore(null, ScoreStatus.MISSING, false));

        assertThat(GradebookCalculator.parseShorthand("X", ten))
                .isEqualTo(new ParsedScore(null, ScoreStatus.EXEMPT, false));
        assertThat(GradebookCalculator.parseShorthand("e", ten))
                .isEqualTo(new ParsedScore(null, ScoreStatus.EXEMPT, false));
        assertThat(GradebookCalculator.parseShorthand("EX", ten))
                .isEqualTo(new ParsedScore(null, ScoreStatus.EXEMPT, false));

        assertThat(GradebookCalculator.parseShorthand("I", ten))
                .isEqualTo(new ParsedScore(null, ScoreStatus.INCOMPLETE, false));

        assertThat(GradebookCalculator.parseShorthand("L", ten))
                .isEqualTo(new ParsedScore(null, ScoreStatus.LATE, false));
        assertThat(GradebookCalculator.parseShorthand("L 8.5", ten))
                .isEqualTo(new ParsedScore(new BigDecimal("8.50"), ScoreStatus.LATE, false));
        assertThat(GradebookCalculator.parseShorthand("85L", new BigDecimal("100.00")))
                .isEqualTo(new ParsedScore(new BigDecimal("85.00"), ScoreStatus.LATE, false));
        assertThat(GradebookCalculator.parseShorthand("L 80%", twentyFive))
                .isEqualTo(new ParsedScore(new BigDecimal("20.00"), ScoreStatus.LATE, false));

        assertThat(GradebookCalculator.parseShorthand("85", new BigDecimal("100.00")))
                .isEqualTo(new ParsedScore(new BigDecimal("85.00"), ScoreStatus.SCORED, false));
        assertThat(GradebookCalculator.parseShorthand("8.5", ten))
                .isEqualTo(new ParsedScore(new BigDecimal("8.50"), ScoreStatus.SCORED, false));
        assertThat(GradebookCalculator.parseShorthand("85%", twentyFive))
                .isEqualTo(new ParsedScore(new BigDecimal("21.25"), ScoreStatus.SCORED, false));

        assertThatThrownBy(() -> GradebookCalculator.parseShorthand("-5", ten))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GradebookCalculator.parseShorthand("abc", ten))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void computesCategoryWeightedGradeAndRenormalizesWhenOnlySomeCategoriesHaveScores() {
        CategorySpec exams = new CategorySpec(1, "Exams", new BigDecimal("60.000"), 0, 10, true);
        CategorySpec hw = new CategorySpec(2, "Homework", new BigDecimal("40.000"), 0, 20, true);
        CategorySpec emptyFinal = new CategorySpec(3, "Final", new BigDecimal("20.000"), 0, 30, true);

        AssignmentSpec exam1 = new AssignmentSpec(10, 1L, "Unit 1 Exam", new BigDecimal("100.00"), true, false, true);
        AssignmentSpec hw1 = new AssignmentSpec(11, 2L, "HW 1", new BigDecimal("10.00"), true, false, true);
        AssignmentSpec hw2 = new AssignmentSpec(12, 2L, "HW 2", new BigDecimal("10.00"), true, false, true);

        // Exams = 80/100 (80%), Homework = (9 + 7)/20 = 16/20 (80%)? Let's make them distinct:
        // Exams = 90/100 (90% * 60 = 5400), Homework = 15/20 (75% * 40 = 3000) -> 8400 / 100 = 84.00% -> B
        // Final (20%) has no graded scores -> excluded from active_weight denominator!
        List<ScoreSpec> scores = List.of(
                new ScoreSpec(10, 101, new BigDecimal("90.00"), ScoreStatus.SCORED),
                new ScoreSpec(11, 101, new BigDecimal("8.00"), ScoreStatus.SCORED),
                new ScoreSpec(12, 101, new BigDecimal("7.00"), ScoreStatus.SCORED));

        StudentGradeResult result = GradebookCalculator.calculateStudent(
                101, List.of(exams, hw, emptyFinal), List.of(exam1, hw1, hw2), scores,
                GradingScaleRules.MICHIGAN_DEFAULT_BANDS, "advanced_placement");

        assertThat(result.percent()).isEqualByComparingTo("84.00");
        assertThat(result.letterGrade()).isEqualTo("B");
        assertThat(result.gpaPoints()).isEqualByComparingTo("3.000");
        assertThat(result.weightedGpaPoints()).isEqualByComparingTo("4.000");
        assertThat(result.earnsCredit()).isTrue();
        assertThat(result.incomplete()).isFalse();
    }

    @Test
    void computesTotalPointsWithDropLowestExtraCreditAndShorthandStatuses() {
        CategorySpec quizzes = new CategorySpec(1, "Quizzes", BigDecimal.ZERO, 1, 10, true);

        AssignmentSpec q1 = new AssignmentSpec(1, 1L, "Q1", new BigDecimal("10.00"), true, false, true);
        AssignmentSpec q2 = new AssignmentSpec(2, 1L, "Q2", new BigDecimal("10.00"), true, false, true);
        AssignmentSpec q3 = new AssignmentSpec(3, 1L, "Q3", new BigDecimal("10.00"), true, false, true);
        AssignmentSpec q4 = new AssignmentSpec(4, 1L, "Q4 Exempt", new BigDecimal("10.00"), true, false, true);
        AssignmentSpec ec = new AssignmentSpec(5, 1L, "Bonus", new BigDecimal("5.00"), true, true, true);

        // Q1 = M (0/10 -> lowest, dropped!), Q2 = L 8.5 (8.5/10), Q3 = 9.5 (9.5/10), Q4 = X (exempt), Bonus = +1 EC.
        // Kept regular: 8.5 + 9.5 = 18.0 out of 20.0; +1.0 EC = 19.0 / 20.0 = 95.00% -> A
        List<ScoreSpec> scores = List.of(
                new ScoreSpec(1, 200, null, ScoreStatus.MISSING),
                new ScoreSpec(2, 200, new BigDecimal("8.50"), ScoreStatus.LATE),
                new ScoreSpec(3, 200, new BigDecimal("9.50"), ScoreStatus.SCORED),
                new ScoreSpec(4, 200, null, ScoreStatus.EXEMPT),
                new ScoreSpec(5, 200, new BigDecimal("1.00"), ScoreStatus.SCORED));

        StudentGradeResult result = GradebookCalculator.calculateStudent(
                200, List.of(quizzes), List.of(q1, q2, q3, q4, ec), scores,
                GradingScaleRules.MICHIGAN_DEFAULT_BANDS, "standard");

        assertThat(result.percent()).isEqualByComparingTo("95.00");
        assertThat(result.letterGrade()).isEqualTo("A");
        assertThat(result.missingCount()).isEqualTo(1);
        assertThat(result.lateCount()).isEqualTo(1);
        assertThat(result.categoryBreakdowns()).hasSize(1);
        assertThat(result.categoryBreakdowns().get(0).droppedAssignmentIds()).containsExactly(1L);
    }

    @Test
    void dropLowestNeverDropsTheOnlyScoreInACategory() {
        CategorySpec quizzes = new CategorySpec(1, "Quizzes", new BigDecimal("100.000"), 2, 10, true);
        AssignmentSpec q1 = new AssignmentSpec(1, 1L, "Q1", new BigDecimal("10.00"), true, false, true);
        List<ScoreSpec> scores = List.of(new ScoreSpec(1, 300, new BigDecimal("7.00"), ScoreStatus.SCORED));

        StudentGradeResult result = GradebookCalculator.calculateStudent(
                300, List.of(quizzes), List.of(q1), scores, GradingScaleRules.MICHIGAN_DEFAULT_BANDS, "standard");

        assertThat(result.percent()).isEqualByComparingTo("70.00");
        assertThat(result.letterGrade()).isEqualTo("C-");
        assertThat(result.categoryBreakdowns().get(0).droppedCount()).isZero();
    }

    @Test
    void incompleteScoreFlagsTermMarkIncompleteAndZeroesCreditAndGpa() {
        AssignmentSpec a1 = new AssignmentSpec(1, null, "Essay", new BigDecimal("100.00"), true, false, true);
        AssignmentSpec a2 = new AssignmentSpec(2, null, "Project", new BigDecimal("100.00"), true, false, true);
        List<ScoreSpec> scores = List.of(
                new ScoreSpec(1, 400, new BigDecimal("95.00"), ScoreStatus.SCORED),
                new ScoreSpec(2, 400, null, ScoreStatus.INCOMPLETE));

        StudentGradeResult result = GradebookCalculator.calculateStudent(
                400, List.of(), List.of(a1, a2), scores, GradingScaleRules.MICHIGAN_DEFAULT_BANDS, "honors");

        assertThat(result.incomplete()).isTrue();
        assertThat(result.incompleteCount()).isEqualTo(1);
        assertThat(result.percent()).isEqualByComparingTo("95.00");
        assertThat(result.calculatedLetterGrade()).isEqualTo("A");
        assertThat(result.letterGrade()).isEqualTo("I");
        assertThat(result.gpaPoints()).isEqualByComparingTo("0.000");
        assertThat(result.earnsCredit()).isFalse();
    }

    @Test
    void parsesCustomScaleRulesJsonAndAppliesRoundingHalfUpWithoutFloatDrift() {
        String rulesJson = """
                [
                  {"letter": "A", "min_percent": 90.00, "gpa_points": 4.000, "honors_gpa_points": 4.500, "ap_gpa_points": 5.000, "earns_credit": true},
                  {"letter": "B", "min_percent": 80.00, "gpa_points": 3.000, "honors_gpa_points": 3.500, "ap_gpa_points": 4.000, "earns_credit": true},
                  {"letter": "F", "min_percent": 0.00,  "gpa_points": 0.000, "honors_gpa_points": 0.000, "ap_gpa_points": 0.000, "earns_credit": false}
                ]
                """;
        List<GradeBand> bands = GradingScaleRules.parseRulesJson(rulesJson);
        assertThat(bands).hasSize(3);

        // 89.995 rounds HALF_UP to 90.00 -> A
        assertThat(GradebookCalculator.resolveBand(new BigDecimal("89.995"), bands))
                .get().extracting(GradeBand::letter).isEqualTo("A");

        // 2/3 repeating precision: 20/30 = 66.67%
        AssignmentSpec a1 = new AssignmentSpec(1, null, "Lab", new BigDecimal("30.00"), true, false, true);
        Map<Long, StudentGradeResult> map = GradebookCalculator.calculateSection(
                List.of(1L), List.of(), List.of(a1),
                List.of(new ScoreSpec(1, 1, new BigDecimal("20.00"), ScoreStatus.SCORED)),
                bands, "standard");
        assertThat(map.get(1L).percent()).isEqualByComparingTo("66.67");
        assertThat(map.get(1L).letterGrade()).isEqualTo("F");
        assertThat(map.get(1L).earnsCredit()).isFalse();
    }

    private static void assertFastIae(ThrowingCallable call) {
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            assertThatThrownBy(call).isInstanceOf(IllegalArgumentException.class);
        });
    }

    @Test
    void hostileDecimalsAreRejectedBeforeAnyExpensiveBigDecimalWork() {
        BigDecimal hundred = new BigDecimal("100.00");
        // Scientific notation and absurd scale/precision never reach setScale (which would allocate gigabytes).
        for (String hostile : List.of("1e20000000", "1E+20000000", "1e-20000000", "1e5", "0.0000000000001",
                "1234567890123", "9".repeat(33), "1".repeat(40_000))) {
            assertFastIae(() -> GradebookCalculator.parseShorthand(hostile, hundred));
            assertFastIae(() -> GradebookCalculator.parseBoundedDecimal(hostile));
        }
        // A BigDecimal built elsewhere with a huge exponent is rejected by the same guard before rounding.
        assertThatThrownBy(() -> GradebookCalculator.roundBounded(new BigDecimal("1E+20000000"), 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GradebookCalculator.roundBounded(new BigDecimal("1E-20000000"), 2))
                .isInstanceOf(IllegalArgumentException.class);
        // E, EX, LATE, and EXEMPT stay valid shorthand: only numeric tokens get the scientific-notation guard.
        assertThat(GradebookCalculator.parseShorthand("E", hundred).status()).isEqualTo(ScoreStatus.EXEMPT);
        assertThat(GradebookCalculator.parseShorthand("LATE", hundred).status()).isEqualTo(ScoreStatus.LATE);
        assertThat(GradebookCalculator.parseShorthand("excused", hundred).status()).isEqualTo(ScoreStatus.EXEMPT);
    }

    @Test
    void lateSuffixDetectionIsLinearAndKeepsEveryDocumentedForm() {
        BigDecimal hundred = new BigDecimal("100.00");
        // Long runs of spaces and L's used to drive the old (.+?)(\s*L|\s+LATE) regex quadratic.
        String hostile = "1" + " ".repeat(39_000) + "x";
        assertFastIae(() -> GradebookCalculator.parseShorthand(hostile, hundred));
        String lateLike = "L".repeat(40_000) + "!";
        assertFastIae(() -> GradebookCalculator.parseShorthand(lateLike, hundred));

        assertThat(GradebookCalculator.parseShorthand("85L", hundred))
                .isEqualTo(new ParsedScore(new BigDecimal("85.00"), ScoreStatus.LATE, false));
        assertThat(GradebookCalculator.parseShorthand("85 l", hundred))
                .isEqualTo(new ParsedScore(new BigDecimal("85.00"), ScoreStatus.LATE, false));
        assertThat(GradebookCalculator.parseShorthand("85% L", hundred))
                .isEqualTo(new ParsedScore(new BigDecimal("85.00"), ScoreStatus.LATE, false));
        assertThat(GradebookCalculator.parseShorthand("85 LATE", hundred))
                .isEqualTo(new ParsedScore(new BigDecimal("85.00"), ScoreStatus.LATE, false));
        assertThat(GradebookCalculator.parseShorthand("late: 7.5", hundred))
                .isEqualTo(new ParsedScore(new BigDecimal("7.50"), ScoreStatus.LATE, false));
        assertThat(GradebookCalculator.parseShorthand("L 80%", hundred))
                .isEqualTo(new ParsedScore(new BigDecimal("80.00"), ScoreStatus.LATE, false));
        assertThatThrownBy(() -> GradebookCalculator.parseShorthand("85LATE", hundred))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GradebookCalculator.parseShorthand("LL", hundred))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void totalPointsPercentIsComputedWithASingleDivision() {
        // 1/3 of 3 items: (1+1+1) / (3+3+3) etc. A single divide gives 33.33; double rounding can drift on thirds.
        AssignmentSpec a = new AssignmentSpec(1, null, "A", new BigDecimal("3.00"), true, false, true);
        AssignmentSpec b = new AssignmentSpec(2, null, "B", new BigDecimal("3.00"), true, false, true);
        AssignmentSpec c = new AssignmentSpec(3, null, "C", new BigDecimal("3.00"), true, false, true);
        Map<Long, StudentGradeResult> map = GradebookCalculator.calculateSection(
                List.of(1L), List.of(), List.of(a, b, c),
                List.of(new ScoreSpec(1, 1, new BigDecimal("1.00"), ScoreStatus.SCORED),
                        new ScoreSpec(2, 1, new BigDecimal("1.00"), ScoreStatus.SCORED),
                        new ScoreSpec(3, 1, new BigDecimal("1.00"), ScoreStatus.SCORED)),
                GradingScaleRules.MICHIGAN_DEFAULT_BANDS, "standard");
        assertThat(map.get(1L).percent()).isEqualByComparingTo("33.33");

        // 2/7 = 28.5714... -> 28.57 in one HALF_UP step.
        AssignmentSpec seven = new AssignmentSpec(9, null, "Seven", new BigDecimal("7.00"), true, false, true);
        Map<Long, StudentGradeResult> sevenMap = GradebookCalculator.calculateSection(
                List.of(1L), List.of(), List.of(seven),
                List.of(new ScoreSpec(9, 1, new BigDecimal("2.00"), ScoreStatus.SCORED)),
                GradingScaleRules.MICHIGAN_DEFAULT_BANDS, "standard");
        assertThat(sevenMap.get(1L).percent()).isEqualByComparingTo("28.57");
    }

    @Test
    void scaleJsonStaysExactAndSurvivesHostileOrMalformedRules() {
        // 93.1 would be 93.099999999999994315658... if it ever passed through double.
        List<GradeBand> bands = GradingScaleRules.parseRulesJson(
                "[{\"letter\":\"A\",\"min_percent\":93.1,\"gpa_points\":3.7}]");
        assertThat(bands).hasSize(1);
        assertThat(bands.get(0).minPercent()).isEqualTo(new BigDecimal("93.10"));
        assertThat(bands.get(0).gpaPoints()).isEqualTo(new BigDecimal("3.700"));

        // A band with an absurd exponent is dropped, not allowed to blow up setScale or the whole scale.
        List<GradeBand> mixed = GradingScaleRules.parseRulesJson(
                "[{\"letter\":\"Z\",\"min_percent\":1e20000000},{\"letter\":\"B\",\"min_percent\":80}]");
        assertThat(mixed).extracting(GradeBand::letter).containsExactly("B");

        assertThat(GradingScaleRules.parseRulesJson("{not json")).isEmpty();
        assertThat(GradingScaleRules.parseRulesJson("   ")).isEmpty();
    }

    @Test
    void termMarkPercentagesClampToTheDecimal6x3ColumnRange() {
        assertThat(TermMarkSyncService.clampPercentage(new BigDecimal("1000099.00"))).isEqualByComparingTo("999.999");
        assertThat(TermMarkSyncService.clampPercentage(new BigDecimal("-3"))).isEqualByComparingTo("0.000");
        assertThat(TermMarkSyncService.clampPercentage(new BigDecimal("94.5"))).isEqualTo(new BigDecimal("94.500"));
        assertThat(TermMarkSyncService.clampPercentage(null)).isNull();
    }

    @Test
    void calculationEngineSourceContainsZeroFloatingPointPrimitives() throws Exception {
        for (String name : List.of("GradebookCalculator.java", "GradingScaleRules.java")) {
            Path src = Path.of("src/main/java/org/hydrogen/domain/grading/gradebook/" + name);
            String code = Files.readString(src);
            // Strip javadoc/comments so comment words like "never float" don't trip the assertion.
            String stripped = code.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//.*", "");
            assertThat(stripped).as(name + " must not use double or float")
                    .doesNotContainPattern("\\b(double|float|Double|Float)\\b");
        }
    }
}
