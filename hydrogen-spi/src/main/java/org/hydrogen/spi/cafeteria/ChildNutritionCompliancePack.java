package org.hydrogen.spi.cafeteria;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Pure-computation SPI for USDA &amp; state child nutrition compliance rules:
 * <ul>
 *   <li>Versioned USDA Income Eligibility Guidelines (130% FPL Free / 185% FPL Reduced) with single-frequency
 *       and multi-frequency annualization rules.</li>
 *   <li>Direct Certification precedence and USDA household sibling extension rules.</li>
 *   <li>30-operating-day prior-year carryover calendar computation.</li>
 *   <li>Community Eligibility Provision (CEP) {@code ISP x 1.6} claiming percentages and multi-school grouping.</li>
 *   <li>USDA 3% Federal Verification sampling (standard error-prone vs alternate) with deterministic seed.</li>
 *   <li>State universal free meals pricing &amp; reimbursement split (e.g., Michigan School Meals).</li>
 *   <li>Fund 25 General Ledger default account mapping templates.</li>
 * </ul>
 *
 * <p>Zero external dependencies and zero database/network I/O.
 */
public interface ChildNutritionCompliancePack {

    String STATUS_FREE = "free";
    String STATUS_REDUCED = "reduced";
    String STATUS_PAID = "paid";
    String STATUS_INCOMPLETE = "incomplete";

    String FREQ_WEEKLY = "weekly";
    String FREQ_BIWEEKLY = "biweekly";
    String FREQ_TWICE_MONTHLY = "twice_monthly";
    String FREQ_MONTHLY = "monthly";
    String FREQ_ANNUAL = "annual";

    String MODE_STANDARD_NSLP = "standard_nslp";
    String MODE_CEP = "cep";
    String MODE_PROVISION_2 = "provision_2";

    String VERIF_STANDARD_3PCT_ERROR_PRONE = "standard_3pct_error_prone";
    String VERIF_ALTERNATE_3PCT_RANDOM = "alternate_3pct_random";
    String VERIF_ALTERNATE_1PCT_PLUS_HALF = "alternate_1pct_plus_half";

    int DEFAULT_CARRYOVER_OPERATING_DAYS = 30;
    int DEFAULT_CARRYOVER_WARNING_DAYS = 5;
    BigDecimal CEP_MINIMUM_ISP_PCT = new BigDecimal("25.00");
    BigDecimal CEP_MULTIPLIER = new BigDecimal("1.6");

    /** One income stream reported on a household meal benefits application (exact integer cents). */
    record IncomeEntry(String memberLabel, int amountCents, String frequency) {
        public IncomeEntry {
            Objects.requireNonNull(frequency, "frequency");
            if (amountCents < 0) {
                throw new IllegalArgumentException("amountCents must be non-negative");
            }
        }
    }

    /** Versioned USDA income thresholds for one household size (exact integer cents). */
    record IncomeGuidelineRow(
            int householdSize,
            int freeAnnualCents,
            int freeMonthlyCents,
            int freeTwiceMonthlyCents,
            int freeBiweeklyCents,
            int freeWeeklyCents,
            int reducedAnnualCents,
            int reducedMonthlyCents,
            int reducedTwiceMonthlyCents,
            int reducedBiweeklyCents,
            int reducedWeeklyCents) {}

    /** Result of evaluating household income against USDA guidelines. */
    record IncomeEligibilityResult(
            String recommendedStatus,
            int householdSize,
            int normalizedAnnualIncomeCents,
            String comparisonBasis,
            int freeCutoffCents,
            int reducedCutoffCents,
            boolean errorProne,
            String explanation) {}

    /** One candidate eligibility determination to compare under USDA precedence. */
    record EligibilityCandidate(
            String eligibilityStatus,
            String basisCode,
            boolean cepIdentified,
            LocalDate effectiveFrom) {

        public EligibilityCandidate {
            Objects.requireNonNull(eligibilityStatus, "eligibilityStatus");
            Objects.requireNonNull(basisCode, "basisCode");
        }
    }

    /** Computed 30-operating-day carryover schedule for a school's resolved calendar. */
    record CarryoverSchedule(
            LocalDate yearStart,
            int operatingDaysLimit,
            LocalDate warningStartsOn,
            LocalDate expiresOn,
            int operatingDaysAvailable) {}

    /** Input counts for a single school in CEP ISP evaluation or grouping simulation. */
    record CepSchoolInput(
            long schoolId,
            String schoolName,
            int identifiedStudents,
            int enrolledStudents) {

        public CepSchoolInput {
            Objects.requireNonNull(schoolName, "schoolName");
            if (identifiedStudents < 0 || enrolledStudents < 0) {
                throw new IllegalArgumentException("Student counts must be non-negative");
            }
        }
    }

    /** Exact BigDecimal CEP calculation for one school or group. */
    record CepSchoolCalculation(
            long schoolId,
            String schoolName,
            int identifiedStudents,
            int enrolledStudents,
            BigDecimal ispPct,
            BigDecimal freeClaimingPct,
            BigDecimal paidClaimingPct,
            boolean eligibleForCep) {}

    /** Side-by-side comparison of individual schools vs a combined CEP claiming group. */
    record CepGroupSimulation(
            String groupName,
            List<CepSchoolCalculation> individualSchools,
            CepSchoolCalculation combinedGroup) {

        public CepGroupSimulation {
            Objects.requireNonNull(groupName, "groupName");
            individualSchools = individualSchools == null ? List.of() : List.copyOf(individualSchools);
            Objects.requireNonNull(combinedGroup, "combinedGroup");
        }
    }

    /** One approved income application eligible for the October 1 Federal Verification pool. */
    record VerificationCandidate(
            long applicationId,
            String applicationNumber,
            String currentStatus,
            int householdSize,
            int annualIncomeCents,
            boolean categoricalBypass) {

        public VerificationCandidate {
            Objects.requireNonNull(applicationNumber, "applicationNumber");
            Objects.requireNonNull(currentStatus, "currentStatus");
        }
    }

    /** One selected verification case with its error-prone classification. */
    record SelectedVerificationCase(
            long applicationId,
            String applicationNumber,
            String currentStatus,
            boolean errorProne) {}

    /** Outcome of deterministic USDA 3% Federal Verification sampling. */
    record VerificationSampleResult(
            String samplingMethod,
            long seed,
            int poolSize,
            int targetSampleSize,
            int errorPronePoolSize,
            List<SelectedVerificationCase> selectedCases) {

        public VerificationSampleResult {
            selectedCases = selectedCases == null ? List.of() : List.copyOf(selectedCases);
        }
    }

    /** Pricing & reimbursement bucket calculation for one reimbursable meal. */
    record MealPriceCalculation(
            int studentPayableCents,
            String federalClaimBucket,
            boolean stateUniversalSubsidized,
            int stateSupplementOffsetCents) {}

    /** Default Fund 25 General Ledger account mapping entry. */
    record Fund25AccountMapping(
            String mappingKey,
            String categoryCode,
            String debitAccountCode,
            String creditAccountCode,
            String description) {}

    /** Returns the USDA Income Eligibility Guidelines table for the given school year start (e.g., 2026). */
    List<IncomeGuidelineRow> incomeGuidelines(int schoolYearStart);

    /** Evaluates household income against versioned USDA 130% (Free) and 185% (Reduced) thresholds. */
    IncomeEligibilityResult evaluateIncomeEligibility(
            int schoolYearStart,
            int householdSize,
            List<IncomeEntry> incomes);

    /** Returns the deterministic USDA/state precedence rank (lower integer = higher precedence). */
    int precedenceRank(String basisCode);

    /** Selects the highest-precedence determination from one or more candidates (never downgrading). */
    Optional<EligibilityCandidate> resolvePrecedence(List<EligibilityCandidate> candidates);

    /** Whether a Direct Certification program/basis extends automatically to household siblings under USDA rules. */
    boolean extendsToHouseholdSiblings(String programOrBasisCode);

    /** Whether a program/basis qualifies as a CEP Identified Student under USDA CEP rules. */
    boolean isCepIdentifiedBasis(String programOrBasisCode);

    /** Resolves the 30th operating school day and 5-day warning date from a sorted list of school operating dates. */
    CarryoverSchedule computeCarryoverExpiry(
            LocalDate yearStart,
            List<LocalDate> operatingDates,
            int operatingDaysLimit);

    /** Calculates exact BigDecimal CEP ISP %, Free Claiming % (min(100, ISP x 1.6)), and Paid Claiming %. */
    CepSchoolCalculation evaluateCepSchool(CepSchoolInput input);

    /** Evaluates a custom multi-school CEP grouping side-by-side against each school individually. */
    CepGroupSimulation simulateCepGroup(String groupName, List<CepSchoolInput> schools);

    /** Selects the deterministic USDA 3% Federal Verification sample from the October 1 approved income pool. */
    VerificationSampleResult selectVerificationSample(
            int schoolYearStart,
            String samplingMethod,
            long seed,
            List<VerificationCandidate> approvedIncomeApplications);

    /** Computes student payable price and federal/state reimbursement split (honoring Michigan School Meals). */
    MealPriceCalculation calculateMealPricing(
            String mealProgramMode,
            boolean stateUniversalFreeMeals,
            String eligibilityStatus,
            boolean isFirstReimbursableMeal,
            int paidPriceCents,
            int reducedPriceCents);

    /** Returns default Fund 25 General Ledger account mappings for this state. */
    List<Fund25AccountMapping> fund25DefaultMappings();
}
