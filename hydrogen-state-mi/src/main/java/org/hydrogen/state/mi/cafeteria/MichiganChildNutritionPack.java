package org.hydrogen.state.mi.cafeteria;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SplittableRandom;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack;

/**
 * Pure-JVM Michigan &amp; USDA child nutrition compliance pack implementing {@link ChildNutritionCompliancePack}.
 *
 * <p>Encodes:
 * <ul>
 *   <li>Versioned USDA Contiguous-48 Income Eligibility Guidelines (2025-26 and 2026-27) with USDA single-frequency
 *       vs multi-frequency annualization rules.</li>
 *   <li>Michigan CEPI MSDS Direct Certification precedence, household sibling extension rules, and CEP Identified
 *       Student eligibility rules (excluding income-only applications and Medicaid-Reduced).</li>
 *   <li>30-operating-day prior-year carryover schedule calculation over resolved school operating dates.</li>
 *   <li>CEP {@code ISP x 1.6} claiming rate calculation (25.00% federal threshold, 100.00% cap) and multi-school
 *       grouping comparison.</li>
 *   <li>Deterministic USDA 3% Federal Verification sampler (error-prone within $1,200/year or $100/month of
 *       income cutoff, plus alternate methods).</li>
 *   <li>Michigan School Meals universal free first reimbursable meal pricing &amp; state supplement split.</li>
 *   <li>Michigan Bulletin 1022 Fund 25 General Ledger default account mappings.</li>
 * </ul>
 */
public final class MichiganChildNutritionPack implements ChildNutritionCompliancePack {

    private static final int ERROR_PRONE_ANNUAL_MARGIN_CENTS = 120_000; // $1,200/year ($100/month)
    private static final int MAX_VERIFICATION_SAMPLE_SIZE = 3_000;
    private static final BigDecimal HUNDRED = new BigDecimal("100.00");

    private static final Set<String> SIBLING_EXTENDABLE_CODES = Set.of(
            "snap", "direct_cert_snap",
            "tanf", "direct_cert_tanf",
            "fdpir", "direct_cert_fdpir",
            "medicaid_free", "direct_cert_medicaid_free",
            "medicaid_reduced", "direct_cert_medicaid_reduced");

    private static final Set<String> CEP_IDENTIFIED_CODES = Set.of(
            "snap", "direct_cert_snap",
            "tanf", "direct_cert_tanf",
            "fdpir", "direct_cert_fdpir",
            "foster", "direct_cert_foster",
            "homeless", "direct_cert_homeless",
            "migrant", "direct_cert_migrant",
            "head_start", "direct_cert_head_start",
            "medicaid_free", "direct_cert_medicaid_free",
            "direct_cert_sibling_ext");

    @Override
    public List<IncomeGuidelineRow> incomeGuidelines(int schoolYearStart) {
        List<IncomeGuidelineRow> rows = new ArrayList<>(8);
        for (int size = 1; size <= 8; size++) {
            rows.add(guidelineForSize(schoolYearStart, size));
        }
        return List.copyOf(rows);
    }

    @Override
    public IncomeEligibilityResult evaluateIncomeEligibility(
            int schoolYearStart,
            int householdSize,
            List<IncomeEntry> incomes) {
        if (householdSize < 1 || householdSize > 30) {
            throw new IllegalArgumentException("Household size must be between 1 and 30");
        }
        List<IncomeEntry> safeIncomes = incomes == null ? List.of() : incomes;
        IncomeGuidelineRow limits = guidelineForSize(schoolYearStart, householdSize);

        Set<String> activeFrequencies = new HashSet<>();
        int nonZeroEntries = 0;
        for (IncomeEntry entry : safeIncomes) {
            if (entry.amountCents() > 0) {
                activeFrequencies.add(normalizeFrequency(entry.frequency()));
                nonZeroEntries++;
            }
        }

        if (nonZeroEntries == 0) {
            return new IncomeEligibilityResult(
                    STATUS_FREE,
                    householdSize,
                    0,
                    FREQ_ANNUAL,
                    limits.freeAnnualCents(),
                    limits.reducedAnnualCents(),
                    false,
                    "Zero household income reported; qualifies for free meals under USDA 130% guideline.");
        }

        // USDA Eligibility Manual rule: when all non-zero incomes share one frequency, compare directly
        // against that frequency's table without annualization distortion.
        if (activeFrequencies.size() == 1) {
            String freq = activeFrequencies.iterator().next();
            int periodSumCents = 0;
            for (IncomeEntry entry : safeIncomes) {
                periodSumCents += entry.amountCents();
            }
            int freeLimit = freeLimitForFrequency(limits, freq);
            int reducedLimit = reducedLimitForFrequency(limits, freq);
            int annualizedCents = annualize(periodSumCents, freq);
            return classifyIncome(
                    householdSize,
                    periodSumCents,
                    annualizedCents,
                    freq,
                    freeLimit,
                    reducedLimit,
                    limits.freeAnnualCents(),
                    limits.reducedAnnualCents());
        }

        // Mixed frequencies: annualize each entry (weekly x 52, biweekly x 26, twice_monthly x 24, monthly x 12).
        int totalAnnualCents = 0;
        for (IncomeEntry entry : safeIncomes) {
            totalAnnualCents += annualize(entry.amountCents(), normalizeFrequency(entry.frequency()));
        }
        return classifyIncome(
                householdSize,
                totalAnnualCents,
                totalAnnualCents,
                FREQ_ANNUAL,
                limits.freeAnnualCents(),
                limits.reducedAnnualCents(),
                limits.freeAnnualCents(),
                limits.reducedAnnualCents());
    }

    @Override
    public int precedenceRank(String basisCode) {
        if (basisCode == null) {
            return 999;
        }
        return switch (basisCode.trim().toLowerCase(Locale.ROOT)) {
            case "direct_cert_snap", "snap" -> 10;
            case "direct_cert_tanf", "tanf" -> 20;
            case "direct_cert_fdpir", "fdpir" -> 25;
            case "direct_cert_foster", "foster" -> 30;
            case "direct_cert_homeless", "homeless" -> 40;
            case "direct_cert_migrant", "migrant" -> 50;
            case "direct_cert_head_start", "head_start" -> 60;
            case "direct_cert_medicaid_free", "medicaid_free" -> 70;
            case "direct_cert_sibling_ext" -> 75;
            case "app_categorical" -> 80;
            case "app_income", "app_income_free", "ebf_income" -> 90;
            case "direct_cert_medicaid_reduced", "medicaid_reduced" -> 100;
            case "app_income_reduced" -> 110;
            case "carryover", "carryover_free" -> 120;
            case "carryover_reduced" -> 130;
            case "verification_adjusted" -> 140;
            case "paid_default", "paid" -> 200;
            default -> 500;
        };
    }

    @Override
    public Optional<EligibilityCandidate> resolvePrecedence(List<EligibilityCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return Optional.empty();
        }
        return candidates.stream()
                .filter(Objects::nonNull)
                .min(Comparator
                        .comparingInt((EligibilityCandidate c) -> statusPriority(c.eligibilityStatus()))
                        .thenComparingInt(c -> precedenceRank(c.basisCode()))
                        .thenComparing(c -> c.effectiveFrom() == null ? LocalDate.MIN : c.effectiveFrom(), Comparator.reverseOrder()));
    }

    @Override
    public boolean extendsToHouseholdSiblings(String programOrBasisCode) {
        if (programOrBasisCode == null) {
            return false;
        }
        return SIBLING_EXTENDABLE_CODES.contains(programOrBasisCode.trim().toLowerCase(Locale.ROOT));
    }

    @Override
    public boolean isCepIdentifiedBasis(String programOrBasisCode) {
        if (programOrBasisCode == null) {
            return false;
        }
        return CEP_IDENTIFIED_CODES.contains(programOrBasisCode.trim().toLowerCase(Locale.ROOT));
    }

    @Override
    public CarryoverSchedule computeCarryoverExpiry(
            LocalDate yearStart,
            List<LocalDate> operatingDates,
            int operatingDaysLimit) {
        Objects.requireNonNull(yearStart, "yearStart");
        int limit = operatingDaysLimit > 0 ? operatingDaysLimit : DEFAULT_CARRYOVER_OPERATING_DAYS;

        List<LocalDate> sorted;
        if (operatingDates != null && !operatingDates.isEmpty()) {
            sorted = operatingDates.stream()
                    .filter(d -> d != null && !d.isBefore(yearStart))
                    .distinct()
                    .sorted()
                    .toList();
        } else {
            // Fallback to Monday-Friday schedule starting at yearStart if no explicit calendar rows exist.
            List<LocalDate> weekdays = new ArrayList<>(limit);
            LocalDate cursor = yearStart;
            while (weekdays.size() < limit) {
                DayOfWeek dow = cursor.getDayOfWeek();
                if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY) {
                    weekdays.add(cursor);
                }
                cursor = cursor.plusDays(1);
            }
            sorted = List.copyOf(weekdays);
        }

        if (sorted.isEmpty()) {
            return new CarryoverSchedule(yearStart, limit, yearStart, yearStart, 0);
        }

        int expiresIndex = Math.min(limit, sorted.size()) - 1;
        int warningIndex = Math.max(0, expiresIndex - (DEFAULT_CARRYOVER_WARNING_DAYS - 1));
        return new CarryoverSchedule(
                yearStart,
                limit,
                sorted.get(warningIndex),
                sorted.get(expiresIndex),
                sorted.size());
    }

    @Override
    public CepSchoolCalculation evaluateCepSchool(CepSchoolInput input) {
        Objects.requireNonNull(input, "input");
        if (input.enrolledStudents() == 0) {
            return new CepSchoolCalculation(
                    input.schoolId(),
                    input.schoolName(),
                    0,
                    0,
                    BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                    BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                    HUNDRED,
                    false);
        }

        int cappedIdentified = Math.min(input.identifiedStudents(), input.enrolledStudents());
        BigDecimal ispPct = BigDecimal.valueOf(cappedIdentified)
                .multiply(HUNDRED)
                .divide(BigDecimal.valueOf(input.enrolledStudents()), 2, RoundingMode.HALF_UP);

        BigDecimal rawFreePct = ispPct.multiply(CEP_MULTIPLIER).setScale(2, RoundingMode.HALF_UP);
        BigDecimal freeClaimingPct = rawFreePct.compareTo(HUNDRED) > 0 ? HUNDRED : rawFreePct;
        BigDecimal paidClaimingPct = HUNDRED.subtract(freeClaimingPct).setScale(2, RoundingMode.HALF_UP);
        boolean eligible = ispPct.compareTo(CEP_MINIMUM_ISP_PCT) >= 0;

        return new CepSchoolCalculation(
                input.schoolId(),
                input.schoolName(),
                cappedIdentified,
                input.enrolledStudents(),
                ispPct,
                freeClaimingPct,
                paidClaimingPct,
                eligible);
    }

    @Override
    public CepGroupSimulation simulateCepGroup(String groupName, List<CepSchoolInput> schools) {
        Objects.requireNonNull(groupName, "groupName");
        List<CepSchoolInput> safe = schools == null ? List.of() : schools;
        List<CepSchoolCalculation> individual = new ArrayList<>(safe.size());
        int totalIdentified = 0;
        int totalEnrolled = 0;
        for (CepSchoolInput s : safe) {
            individual.add(evaluateCepSchool(s));
            totalIdentified += Math.min(s.identifiedStudents(), s.enrolledStudents());
            totalEnrolled += s.enrolledStudents();
        }
        CepSchoolCalculation combined = evaluateCepSchool(
                new CepSchoolInput(0L, groupName, totalIdentified, totalEnrolled));
        return new CepGroupSimulation(groupName, individual, combined);
    }

    @Override
    public VerificationSampleResult selectVerificationSample(
            int schoolYearStart,
            String samplingMethod,
            long seed,
            List<VerificationCandidate> approvedIncomeApplications) {
        String method = normalizeVerificationMethod(samplingMethod);
        List<VerificationCandidate> pool = approvedIncomeApplications == null
                ? List.of()
                : approvedIncomeApplications.stream()
                        .filter(Objects::nonNull)
                        .filter(c -> STATUS_FREE.equalsIgnoreCase(c.currentStatus())
                                || STATUS_REDUCED.equalsIgnoreCase(c.currentStatus()))
                        .sorted(Comparator.comparingLong(VerificationCandidate::applicationId))
                        .toList();

        if (pool.isEmpty()) {
            return new VerificationSampleResult(method, seed, 0, 0, 0, List.of());
        }

        List<SelectedVerificationCase> errorProne = new ArrayList<>();
        List<SelectedVerificationCase> nonErrorProne = new ArrayList<>();
        List<SelectedVerificationCase> categorical = new ArrayList<>();

        for (VerificationCandidate c : pool) {
            boolean ep = isCandidateErrorProne(schoolYearStart, c);
            SelectedVerificationCase entry = new SelectedVerificationCase(
                    c.applicationId(), c.applicationNumber(), c.currentStatus().toLowerCase(Locale.ROOT), ep);
            if (c.categoricalBypass()) {
                categorical.add(entry);
            } else if (ep) {
                errorProne.add(entry);
            } else {
                nonErrorProne.add(entry);
            }
        }

        SplittableRandom rng = new SplittableRandom(seed);
        List<SelectedVerificationCase> chosen = new ArrayList<>();
        int targetSize;

        if (VERIF_ALTERNATE_1PCT_PLUS_HALF.equals(method)) {
            int epTarget = Math.min(1_000, (int) Math.ceil(pool.size() * 0.01));
            int catTarget = Math.min(500, (int) Math.ceil(pool.size() * 0.005));
            targetSize = Math.min(pool.size(), epTarget + catTarget);
            List<SelectedVerificationCase> epPool = new ArrayList<>(errorProne);
            shuffle(epPool, rng);
            addUpTo(chosen, epPool, epTarget);
            if (chosen.size() < epTarget) {
                List<SelectedVerificationCase> rest = new ArrayList<>(nonErrorProne);
                shuffle(rest, rng);
                addUpTo(chosen, rest, epTarget - chosen.size());
            }
            List<SelectedVerificationCase> catPool = new ArrayList<>(categorical);
            shuffle(catPool, rng);
            addUpTo(chosen, catPool, catTarget);
        } else if (VERIF_ALTERNATE_3PCT_RANDOM.equals(method)) {
            targetSize = Math.min(MAX_VERIFICATION_SAMPLE_SIZE, Math.max(1, (int) Math.ceil(pool.size() * 0.03)));
            List<SelectedVerificationCase> all = new ArrayList<>(pool.size());
            all.addAll(errorProne);
            all.addAll(nonErrorProne);
            all.addAll(categorical);
            shuffle(all, rng);
            addUpTo(chosen, all, targetSize);
        } else {
            // Standard 3% Error-Prone: draw from error-prone first, backfill from remaining income apps if needed.
            targetSize = Math.min(MAX_VERIFICATION_SAMPLE_SIZE, Math.max(1, (int) Math.ceil(pool.size() * 0.03)));
            List<SelectedVerificationCase> epPool = new ArrayList<>(errorProne);
            shuffle(epPool, rng);
            addUpTo(chosen, epPool, targetSize);
            if (chosen.size() < targetSize) {
                List<SelectedVerificationCase> backfill = new ArrayList<>(nonErrorProne);
                backfill.addAll(categorical);
                shuffle(backfill, rng);
                addUpTo(chosen, backfill, targetSize - chosen.size());
            }
        }

        chosen.sort(Comparator.comparingLong(SelectedVerificationCase::applicationId));
        return new VerificationSampleResult(method, seed, pool.size(), targetSize, errorProne.size(), chosen);
    }

    @Override
    public MealPriceCalculation calculateMealPricing(
            String mealProgramMode,
            boolean stateUniversalFreeMeals,
            String eligibilityStatus,
            boolean isFirstReimbursableMeal,
            int paidPriceCents,
            int reducedPriceCents) {
        if (paidPriceCents < 0 || reducedPriceCents < 0) {
            throw new IllegalArgumentException("Prices must be non-negative");
        }
        String mode = mealProgramMode == null ? MODE_STANDARD_NSLP : mealProgramMode.trim().toLowerCase(Locale.ROOT);
        String status = eligibilityStatus == null ? STATUS_PAID : eligibilityStatus.trim().toLowerCase(Locale.ROOT);

        if (!isFirstReimbursableMeal) {
            return new MealPriceCalculation(paidPriceCents, "second_meal", false, 0);
        }
        if (MODE_CEP.equals(mode)) {
            return new MealPriceCalculation(0, "cep_reimbursable", false, 0);
        }
        if (STATUS_FREE.equals(status)) {
            return new MealPriceCalculation(0, "federal_free", false, 0);
        }
        if (STATUS_REDUCED.equals(status)) {
            if (stateUniversalFreeMeals) {
                return new MealPriceCalculation(0, "federal_reduced", true, reducedPriceCents);
            }
            return new MealPriceCalculation(reducedPriceCents, "federal_reduced", false, 0);
        }
        if (stateUniversalFreeMeals) {
            return new MealPriceCalculation(0, "federal_paid", true, paidPriceCents);
        }
        return new MealPriceCalculation(paidPriceCents, "federal_paid", false, 0);
    }

    @Override
    public List<Fund25AccountMapping> fund25DefaultMappings() {
        return List.of(
                new Fund25AccountMapping("fund25_cash_deposit", "deposit_cash",
                        "25-2-101-0000-000-0000", "25-2-471-0000-000-0000",
                        "Fund 25 student meal cash deposit to deferred unearned revenue"),
                new Fund25AccountMapping("fund25_online_deposit", "deposit_online",
                        "25-2-101-0000-000-0000", "25-2-471-0000-000-0000",
                        "Fund 25 online hosted-checkout deposit to deferred unearned revenue"),
                new Fund25AccountMapping("fund25_student_sale", "pos_sale",
                        "25-2-471-0000-000-0000", "25-0-161-0000-000-0000",
                        "Fund 25 food sales earned from student meal account"),
                new Fund25AccountMapping("fund25_alacarte_sale", "alacarte_sale",
                        "25-2-471-0000-000-0000", "25-0-164-0000-000-0000",
                        "Fund 25 a la carte food sales revenue"),
                new Fund25AccountMapping("fund25_federal_claim", "federal_claim",
                        "25-2-141-0000-000-0000", "25-0-414-0000-000-0000",
                        "Fund 25 federal NSLP/SBP/CEP reimbursement receivable"),
                new Fund25AccountMapping("fund25_state_claim", "state_claim",
                        "25-2-141-0000-000-0000", "25-0-312-0000-000-0000",
                        "Fund 25 Michigan School Meals state supplement receivable"));
    }

    // ---- Internal helpers ------------------------------------------------------------------------------

    private static IncomeGuidelineRow guidelineForSize(int schoolYearStart, int householdSize) {
        int baseFreeAnnual;
        int incFreeAnnual;
        int baseReducedAnnual;
        int incReducedAnnual;

        if (schoolYearStart <= 2025) {
            baseFreeAnnual = 2_034_500;
            incFreeAnnual = 715_000;
            baseReducedAnnual = 2_895_300;
            incReducedAnnual = 1_017_500;
        } else {
            baseFreeAnnual = 2_074_800;
            incFreeAnnual = 738_400;
            baseReducedAnnual = 2_952_600;
            incReducedAnnual = 1_050_800;
        }

        int extra = householdSize - 1;
        int freeAnnual = baseFreeAnnual + (extra * incFreeAnnual);
        int reducedAnnual = baseReducedAnnual + (extra * incReducedAnnual);

        return new IncomeGuidelineRow(
                householdSize,
                freeAnnual,
                ceilWholeDollarDiv(freeAnnual, 12),
                ceilWholeDollarDiv(freeAnnual, 24),
                ceilWholeDollarDiv(freeAnnual, 26),
                ceilWholeDollarDiv(freeAnnual, 52),
                reducedAnnual,
                ceilWholeDollarDiv(reducedAnnual, 12),
                ceilWholeDollarDiv(reducedAnnual, 24),
                ceilWholeDollarDiv(reducedAnnual, 26),
                ceilWholeDollarDiv(reducedAnnual, 52));
    }

    private static int ceilWholeDollarDiv(int annualCents, int divisor) {
        long wholeDollars = (annualCents + 99L) / 100L;
        long perPeriodDollars = (wholeDollars + divisor - 1L) / divisor;
        return (int) (perPeriodDollars * 100L);
    }

    private static IncomeEligibilityResult classifyIncome(
            int householdSize,
            int comparedCents,
            int normalizedAnnualCents,
            String basis,
            int freeCutoffCents,
            int reducedCutoffCents,
            int freeAnnualCutoffCents,
            int reducedAnnualCutoffCents) {
        if (comparedCents <= freeCutoffCents) {
            boolean errorProne = (freeAnnualCutoffCents - normalizedAnnualCents) <= ERROR_PRONE_ANNUAL_MARGIN_CENTS;
            return new IncomeEligibilityResult(
                    STATUS_FREE,
                    householdSize,
                    normalizedAnnualCents,
                    basis,
                    freeCutoffCents,
                    reducedCutoffCents,
                    errorProne,
                    "Household income is at or below the USDA 130% Free guideline (" + basis + ").");
        }
        if (comparedCents <= reducedCutoffCents) {
            boolean errorProne = (reducedAnnualCutoffCents - normalizedAnnualCents) <= ERROR_PRONE_ANNUAL_MARGIN_CENTS;
            return new IncomeEligibilityResult(
                    STATUS_REDUCED,
                    householdSize,
                    normalizedAnnualCents,
                    basis,
                    freeCutoffCents,
                    reducedCutoffCents,
                    errorProne,
                    "Household income is within the USDA 185% Reduced guideline (" + basis + ").");
        }
        return new IncomeEligibilityResult(
                STATUS_PAID,
                householdSize,
                normalizedAnnualCents,
                basis,
                freeCutoffCents,
                reducedCutoffCents,
                false,
                "Household income exceeds the USDA 185% Reduced guideline (" + basis + ").");
    }

    private static boolean isCandidateErrorProne(int schoolYearStart, VerificationCandidate candidate) {
        if (candidate.categoricalBypass()) {
            return false;
        }
        IncomeGuidelineRow limits = guidelineForSize(schoolYearStart, Math.max(1, Math.min(30, candidate.householdSize())));
        if (STATUS_FREE.equalsIgnoreCase(candidate.currentStatus())) {
            int diff = limits.freeAnnualCents() - candidate.annualIncomeCents();
            return diff >= 0 && diff <= ERROR_PRONE_ANNUAL_MARGIN_CENTS;
        }
        if (STATUS_REDUCED.equalsIgnoreCase(candidate.currentStatus())) {
            int diff = limits.reducedAnnualCents() - candidate.annualIncomeCents();
            return diff >= 0 && diff <= ERROR_PRONE_ANNUAL_MARGIN_CENTS;
        }
        return false;
    }

    private static int statusPriority(String status) {
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case STATUS_FREE -> 1;
            case STATUS_REDUCED -> 2;
            case STATUS_PAID -> 3;
            default -> 4;
        };
    }

    private static String normalizeFrequency(String freq) {
        String clean = freq == null ? "" : freq.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case FREQ_WEEKLY, FREQ_BIWEEKLY, FREQ_TWICE_MONTHLY, FREQ_MONTHLY, FREQ_ANNUAL -> clean;
            default -> throw new IllegalArgumentException("Unsupported income frequency: " + freq);
        };
    }

    private static String normalizeVerificationMethod(String method) {
        if (method == null || method.isBlank()) {
            return VERIF_STANDARD_3PCT_ERROR_PRONE;
        }
        String clean = method.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case VERIF_STANDARD_3PCT_ERROR_PRONE, VERIF_ALTERNATE_3PCT_RANDOM, VERIF_ALTERNATE_1PCT_PLUS_HALF -> clean;
            default -> throw new IllegalArgumentException("Unsupported verification sampling method: " + method);
        };
    }

    private static int freeLimitForFrequency(IncomeGuidelineRow row, String freq) {
        return switch (freq) {
            case FREQ_WEEKLY -> row.freeWeeklyCents();
            case FREQ_BIWEEKLY -> row.freeBiweeklyCents();
            case FREQ_TWICE_MONTHLY -> row.freeTwiceMonthlyCents();
            case FREQ_MONTHLY -> row.freeMonthlyCents();
            default -> row.freeAnnualCents();
        };
    }

    private static int reducedLimitForFrequency(IncomeGuidelineRow row, String freq) {
        return switch (freq) {
            case FREQ_WEEKLY -> row.reducedWeeklyCents();
            case FREQ_BIWEEKLY -> row.reducedBiweeklyCents();
            case FREQ_TWICE_MONTHLY -> row.reducedTwiceMonthlyCents();
            case FREQ_MONTHLY -> row.reducedMonthlyCents();
            default -> row.reducedAnnualCents();
        };
    }

    private static int annualize(int cents, String freq) {
        return switch (freq) {
            case FREQ_WEEKLY -> Math.multiplyExact(cents, 52);
            case FREQ_BIWEEKLY -> Math.multiplyExact(cents, 26);
            case FREQ_TWICE_MONTHLY -> Math.multiplyExact(cents, 24);
            case FREQ_MONTHLY -> Math.multiplyExact(cents, 12);
            default -> cents;
        };
    }

    private static <T> void shuffle(List<T> items, SplittableRandom rng) {
        for (int i = items.size() - 1; i > 0; i--) {
            int j = rng.nextInt(i + 1);
            T tmp = items.get(i);
            items.set(i, items.get(j));
            items.set(j, tmp);
        }
    }

    private static <T> void addUpTo(List<T> dest, List<T> source, int count) {
        for (int i = 0; i < source.size() && i < count; i++) {
            dest.add(source.get(i));
        }
    }
}
