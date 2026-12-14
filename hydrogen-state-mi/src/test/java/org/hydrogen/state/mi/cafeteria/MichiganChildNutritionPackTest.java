package org.hydrogen.state.mi.cafeteria;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack.*;
import org.junit.jupiter.api.Test;

class MichiganChildNutritionPackTest {

    private final MichiganChildNutritionPack pack = new MichiganChildNutritionPack();

    @Test
    void evaluatesUsdaSingleAndMultiFrequencyIncomeGuidelines() {
        // 2026-27 household of 4: Free annual = $42,900 (4_290_000 cents), Reduced annual = $61,050 (6_105_000 cents).
        IncomeEligibilityResult freeMonthly = pack.evaluateIncomeEligibility(
                2026, 4, List.of(new IncomeEntry("Adult 1", 350_000, ChildNutritionCompliancePack.FREQ_MONTHLY)));
        assertThat(freeMonthly.recommendedStatus()).isEqualTo(ChildNutritionCompliancePack.STATUS_FREE);
        assertThat(freeMonthly.comparisonBasis()).isEqualTo(ChildNutritionCompliancePack.FREQ_MONTHLY);
        assertThat(freeMonthly.errorProne()).isTrue(); // $42,000/yr is within $1,200 of $42,900 cutoff

        // Mixed frequencies annualize: $1,500/biweekly (39,000) + $1,800/monthly (21,600) = $60,600 -> Reduced & error-prone.
        IncomeEligibilityResult mixedReduced = pack.evaluateIncomeEligibility(
                2026, 4, List.of(
                        new IncomeEntry("Adult 1", 150_000, ChildNutritionCompliancePack.FREQ_BIWEEKLY),
                        new IncomeEntry("Adult 2", 180_000, ChildNutritionCompliancePack.FREQ_MONTHLY)));
        assertThat(mixedReduced.recommendedStatus()).isEqualTo(ChildNutritionCompliancePack.STATUS_REDUCED);
        assertThat(mixedReduced.comparisonBasis()).isEqualTo(ChildNutritionCompliancePack.FREQ_ANNUAL);
        assertThat(mixedReduced.normalizedAnnualIncomeCents()).isEqualTo(6_060_000);
        assertThat(mixedReduced.errorProne()).isTrue();

        // Exceeds 185% guideline -> Paid.
        IncomeEligibilityResult paid = pack.evaluateIncomeEligibility(
                2026, 4, List.of(new IncomeEntry("Adult 1", 7_500_000, ChildNutritionCompliancePack.FREQ_ANNUAL)));
        assertThat(paid.recommendedStatus()).isEqualTo(ChildNutritionCompliancePack.STATUS_PAID);
        assertThat(paid.errorProne()).isFalse();
    }

    @Test
    void enforcesDirectCertPrecedenceSiblingExtensionAndCepIdentifiedRules() {
        assertThat(pack.extendsToHouseholdSiblings("snap")).isTrue();
        assertThat(pack.extendsToHouseholdSiblings("tanf")).isTrue();
        assertThat(pack.extendsToHouseholdSiblings("medicaid_free")).isTrue();
        assertThat(pack.extendsToHouseholdSiblings("medicaid_reduced")).isTrue();
        assertThat(pack.extendsToHouseholdSiblings("foster")).isFalse();
        assertThat(pack.extendsToHouseholdSiblings("homeless")).isFalse();

        // CEP includes SNAP/TANF/Medicaid-Free/Foster/Homeless/Migrant/Head Start & extended siblings;
        // excludes Medicaid-Reduced and income-only apps!
        assertThat(pack.isCepIdentifiedBasis("direct_cert_snap")).isTrue();
        assertThat(pack.isCepIdentifiedBasis("direct_cert_foster")).isTrue();
        assertThat(pack.isCepIdentifiedBasis("direct_cert_sibling_ext")).isTrue();
        assertThat(pack.isCepIdentifiedBasis("direct_cert_medicaid_reduced")).isFalse();
        assertThat(pack.isCepIdentifiedBasis("app_income")).isFalse();
        assertThat(pack.isCepIdentifiedBasis("ebf_income")).isFalse();

        // Precedence never downgrades Direct Cert SNAP to income Reduced or Paid.
        var winner = pack.resolvePrecedence(List.of(
                new EligibilityCandidate("paid", "paid_default", false, LocalDate.of(2026, 10, 1)),
                new EligibilityCandidate("reduced", "app_income", false, LocalDate.of(2026, 9, 15)),
                new EligibilityCandidate("free", "direct_cert_snap", true, LocalDate.of(2026, 9, 1))));
        assertThat(winner).isPresent();
        assertThat(winner.get().basisCode()).isEqualTo("direct_cert_snap");
        assertThat(winner.get().eligibilityStatus()).isEqualTo("free");
    }

    @Test
    void computesCepIspMultiplierThresholdCapAndGrouping() {
        // 40.00% ISP -> 64.00% Free, 36.00% Paid, eligible (>= 25%).
        CepSchoolCalculation oak = pack.evaluateCepSchool(new CepSchoolInput(1L, "Oak Elementary", 160, 400));
        assertThat(oak.ispPct()).isEqualByComparingTo(new BigDecimal("40.00"));
        assertThat(oak.freeClaimingPct()).isEqualByComparingTo(new BigDecimal("64.00"));
        assertThat(oak.paidClaimingPct()).isEqualByComparingTo(new BigDecimal("36.00"));
        assertThat(oak.eligibleForCep()).isTrue();

        // 70.00% ISP -> 112% capped at 100.00% Free, 0.00% Paid.
        CepSchoolInput mapleIn = new CepSchoolInput(2L, "Maple Primary", 210, 300);
        CepSchoolCalculation maple = pack.evaluateCepSchool(mapleIn);
        assertThat(maple.ispPct()).isEqualByComparingTo(new BigDecimal("70.00"));
        assertThat(maple.freeClaimingPct()).isEqualByComparingTo(new BigDecimal("100.00"));
        assertThat(maple.paidClaimingPct()).isEqualByComparingTo(new BigDecimal("0.00"));

        // 20.00% ISP -> below 25.00% threshold individually, but eligible when grouped with Maple!
        CepSchoolInput pineIn = new CepSchoolInput(3L, "Pine High", 100, 500);
        CepSchoolCalculation pine = pack.evaluateCepSchool(pineIn);
        assertThat(pine.eligibleForCep()).isFalse();

        CepGroupSimulation sim = pack.simulateCepGroup("District Group", List.of(mapleIn, pineIn));
        // Combined: 310 / 800 = 38.75% ISP -> 62.00% Free, 38.00% Paid, eligible!
        assertThat(sim.combinedGroup().ispPct()).isEqualByComparingTo(new BigDecimal("38.75"));
        assertThat(sim.combinedGroup().freeClaimingPct()).isEqualByComparingTo(new BigDecimal("62.00"));
        assertThat(sim.combinedGroup().paidClaimingPct()).isEqualByComparingTo(new BigDecimal("38.00"));
        assertThat(sim.combinedGroup().eligibleForCep()).isTrue();
    }

    @Test
    void computesCarryover30OperatingDaysIncludingSnowDayShift() {
        LocalDate start = LocalDate.of(2026, 8, 31);
        List<LocalDate> operating = new ArrayList<>();
        LocalDate d = start;
        while (operating.size() < 35) {
            if (d.getDayOfWeek().getValue() <= 5 && !d.equals(LocalDate.of(2026, 9, 7))) { // Labor Day off
                operating.add(d);
            }
            d = d.plusDays(1);
        }
        CarryoverSchedule sched = pack.computeCarryoverExpiry(start, operating, 30);
        assertThat(sched.expiresOn()).isEqualTo(operating.get(29));
        assertThat(sched.warningStartsOn()).isEqualTo(operating.get(25));
    }

    @Test
    void selectsDeterministic3PercentErrorProneVerificationSample() {
        List<VerificationCandidate> pool = new ArrayList<>();
        for (int i = 1; i <= 100; i++) {
            // Make apps 1..5 error-prone (within $1,200 of $42,900 Free cutoff for HH 4).
            int annual = i <= 5 ? 4_250_000 : 2_000_000;
            pool.add(new VerificationCandidate(i, "APP-" + i, "free", 4, annual, false));
        }

        VerificationSampleResult run1 = pack.selectVerificationSample(
                2026, ChildNutritionCompliancePack.VERIF_STANDARD_3PCT_ERROR_PRONE, 42L, pool);
        VerificationSampleResult run2 = pack.selectVerificationSample(
                2026, ChildNutritionCompliancePack.VERIF_STANDARD_3PCT_ERROR_PRONE, 42L, pool);

        assertThat(run1.targetSampleSize()).isEqualTo(3);
        assertThat(run1.errorPronePoolSize()).isEqualTo(5);
        assertThat(run1.selectedCases()).hasSize(3).allMatch(SelectedVerificationCase::errorProne);
        assertThat(run1.selectedCases()).isEqualTo(run2.selectedCases());
    }

    @Test
    void calculatesMichiganSchoolMealsUniversalFreePricingSplit() {
        // Paid student under Michigan School Meals: $0.00 payable, federal_paid bucket + state supplement offset!
        MealPriceCalculation paidUniversal = pack.calculateMealPricing(
                ChildNutritionCompliancePack.MODE_STANDARD_NSLP, true, "paid", true, 325, 40);
        assertThat(paidUniversal.studentPayableCents()).isZero();
        assertThat(paidUniversal.federalClaimBucket()).isEqualTo("federal_paid");
        assertThat(paidUniversal.stateUniversalSubsidized()).isTrue();
        assertThat(paidUniversal.stateSupplementOffsetCents()).isEqualTo(325);

        // Second meal is NOT state subsidized.
        MealPriceCalculation secondMeal = pack.calculateMealPricing(
                ChildNutritionCompliancePack.MODE_STANDARD_NSLP, true, "free", false, 325, 40);
        assertThat(secondMeal.studentPayableCents()).isEqualTo(325);
        assertThat(secondMeal.stateUniversalSubsidized()).isFalse();

        assertThat(pack.fund25DefaultMappings()).hasSize(6);
    }
}
