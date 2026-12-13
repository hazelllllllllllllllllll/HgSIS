package org.hydrogen.state.oh.grading;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.hydrogen.spi.GraduationAuditor;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAudit.AreaProgress;
import org.hydrogen.spi.grading.GraduationAudit.CoreShortfall;
import org.hydrogen.spi.grading.GraduationAudit.FailedCourse;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.grading.GraduationAuditInput.CurriculumOverride;
import org.hydrogen.spi.grading.GraduationAuditInput.Requirement;
import org.hydrogen.spi.grading.TranscriptEntry;

/**
 * Ohio 20.00-credit statutory graduation audit (ORC 3313.603):
 *
 * <ul>
 *   <li>English Language Arts: {@code 4.00}</li>
 *   <li>Mathematics: {@code 4.00} (must include at least {@code 1.00} credit of Algebra II or equivalent)</li>
 *   <li>Science: {@code 3.00}</li>
 *   <li>Social Studies: {@code 3.00}</li>
 *   <li>Health: {@code 0.50}</li>
 *   <li>Physical Education: {@code 0.50} (supports PE waiver shifting {@code 0.50} to Electives)</li>
 *   <li>Financial Literacy: {@code 0.50} (mandatory for graduating classes 2026+; optional/elective in 2025)</li>
 *   <li>Electives: {@code 5.00} in 2025, {@code 4.50} in 2026 (total {@code 20.00})</li>
 * </ul>
 *
 * <p>Uses exact {@link BigDecimal} arithmetic with scale {@code 2} and {@link RoundingMode#HALF_UP}, and enforces
 * strict scale/magnitude bounds before arithmetic so adversarial inputs cannot trigger {@link OutOfMemoryError}.
 */
public final class OhioGraduationAudit implements GraduationAuditor {

    public static final String AREA_ELA = "ela";
    public static final String AREA_MATH = "math";
    public static final String AREA_SCIENCE = "science";
    public static final String AREA_SOCIAL_STUDIES = "social_studies";
    public static final String AREA_HEALTH = "health";
    public static final String AREA_PE = "pe";
    public static final String AREA_PE_WAIVER = "pe_waiver";
    public static final String AREA_FINANCIAL_LITERACY = "financial_literacy";
    public static final String AREA_ELECTIVE = "elective";
    public static final String SHORTFALL_ALGEBRA_II = "math_algebra_ii";

    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final BigDecimal ONE = new BigDecimal("1.00");
    private static final BigDecimal HALF = new BigDecimal("0.50");
    private static final MathContext SAFE_MC = new MathContext(12, RoundingMode.HALF_UP);
    private static final int MAX_SAFE_MAGNITUDE = 4;
    private static final int MIN_SAFE_MAGNITUDE = -4;

    private static final List<String> CORE_AREAS = List.of(AREA_ELA, AREA_MATH, AREA_SCIENCE, AREA_SOCIAL_STUDIES);
    private static final BigDecimal CORE_SHORTFALL_TOLERANCE = new BigDecimal("1.00");
    private static final BigDecimal PACE_ACTION_TOLERANCE = new BigDecimal("2.00");
    private static final BigDecimal SENIOR_MINIMUM_CREDITS = new BigDecimal("15.00");
    private static final Map<String, BigDecimal> EXPECTED_TOTAL_BY_GRADE = Map.of(
            "09", new BigDecimal("0.00"), "10", new BigDecimal("5.00"),
            "11", new BigDecimal("10.00"), "12", new BigDecimal("15.00"));
    private static final Map<String, BigDecimal> EXPECTED_CORE_BY_GRADE = Map.of(
            "09", new BigDecimal("0.00"), "10", new BigDecimal("1.00"),
            "11", new BigDecimal("2.00"), "12", new BigDecimal("3.00"));

    private static final Set<String> ALGEBRA_II_CODES = Set.of(
            "ALG2", "ALG-2", "ALGII", "ALG-II", "ALGEBRA2", "ALGEBRA-2", "ALGEBRAII", "ALGEBRA-II",
            "MATH-ALG2", "MTH-ALG2", "MTH202", "MATH301",
            "PRECALC", "PRE-CALC", "PRECALCULUS", "CALC", "CALCULUS",
            "AP-CALC", "AP-CALC-AB", "AP-CALC-BC", "AP-STAT", "AP-STATS", "IB-MATH");

    private final boolean financialLiteracyRequired;

    public OhioGraduationAudit(boolean financialLiteracyRequired) {
        this.financialLiteracyRequired = financialLiteracyRequired;
    }

    public boolean financialLiteracyRequired() {
        return financialLiteracyRequired;
    }

    /** The statutory Ohio 20.00-credit requirements for this pack's year. */
    public List<Requirement> defaultRequirements() {
        if (financialLiteracyRequired) {
            return List.of(
                    new Requirement(AREA_ELA, "English Language Arts", new BigDecimal("4.00")),
                    new Requirement(AREA_MATH, "Mathematics", new BigDecimal("4.00")),
                    new Requirement(AREA_SCIENCE, "Science", new BigDecimal("3.00")),
                    new Requirement(AREA_SOCIAL_STUDIES, "Social Studies", new BigDecimal("3.00")),
                    new Requirement(AREA_HEALTH, "Health", new BigDecimal("0.50")),
                    new Requirement(AREA_PE, "Physical Education", new BigDecimal("0.50")),
                    new Requirement(AREA_FINANCIAL_LITERACY, "Financial Literacy", new BigDecimal("0.50")),
                    new Requirement(AREA_ELECTIVE, "Electives", new BigDecimal("4.50")));
        }
        return List.of(
                new Requirement(AREA_ELA, "English Language Arts", new BigDecimal("4.00")),
                new Requirement(AREA_MATH, "Mathematics", new BigDecimal("4.00")),
                new Requirement(AREA_SCIENCE, "Science", new BigDecimal("3.00")),
                new Requirement(AREA_SOCIAL_STUDIES, "Social Studies", new BigDecimal("3.00")),
                new Requirement(AREA_HEALTH, "Health", new BigDecimal("0.50")),
                new Requirement(AREA_PE, "Physical Education", new BigDecimal("0.50")),
                new Requirement(AREA_ELECTIVE, "Electives", new BigDecimal("5.00")));
    }

    /**
     * The 2026 pack never lets caller-supplied requirements silently drop the statutory Financial Literacy credit: when
     * the area is missing, {@code 0.50} is added before Electives and taken out of the Electives requirement (when that
     * leaves it non-negative), so the 20.00 total is preserved.
     */
    private List<Requirement> withStatutoryFinancialLiteracy(List<Requirement> supplied) {
        if (!financialLiteracyRequired
                || supplied.stream().anyMatch(r -> AREA_FINANCIAL_LITERACY.equals(r.area()))) {
            return supplied;
        }
        List<Requirement> result = new ArrayList<>();
        boolean inserted = false;
        for (Requirement r : supplied) {
            if (AREA_ELECTIVE.equals(r.area())) {
                result.add(new Requirement(AREA_FINANCIAL_LITERACY, "Financial Literacy", HALF));
                inserted = true;
                BigDecimal reduced = sanitizeCredit(r.requiredCredits()).subtract(HALF);
                result.add(new Requirement(r.area(), r.label(), reduced.signum() < 0 ? ZERO : reduced));
            } else {
                result.add(r);
            }
        }
        if (!inserted) {
            result.add(new Requirement(AREA_FINANCIAL_LITERACY, "Financial Literacy", HALF));
        }
        return result;
    }

    @Override
    public GraduationAudit audit(GraduationAuditInput input) {
        List<Requirement> requirements = input.requirements().isEmpty()
                ? defaultRequirements()
                : withStatutoryFinancialLiteracy(input.requirements());
        Map<String, CurriculumOverride> overrides = new HashMap<>();
        for (CurriculumOverride override : input.overrides()) {
            overrides.put(override.area(), override);
        }
        List<TranscriptEntry> entries = input.entries().stream()
                .filter(TranscriptEntry::highSchoolCredit)
                .toList();
        String grade = normaliseGrade(input.gradeLevel());

        // Detect Ohio PE waiver: via pe_waiver override, pe->0 override, or PE-WAIVER transcript marker.
        boolean peWaived = isPeWaived(overrides, entries);
        BigDecimal peWaiverShift = ZERO;
        if (peWaived) {
            Requirement peReq = requirements.stream()
                    .filter(r -> AREA_PE.equals(r.area()))
                    .findFirst()
                    .orElse(null);
            if (peReq != null) {
                BigDecimal basePe = sanitizeCredit(peReq.requiredCredits());
                overrides.put(AREA_PE, new CurriculumOverride(AREA_PE, ZERO));
                peWaiverShift = basePe;
            }
        }

        Set<String> knownAreas = new HashSet<>();
        requirements.forEach(r -> knownAreas.add(r.area()));

        Map<String, BigDecimal> rawByArea = new HashMap<>();
        BigDecimal totalEarned = ZERO;
        BigDecimal algebraIiCredits = ZERO;

        for (TranscriptEntry entry : entries) {
            if (entry.retakeExcludedFromCredit()) {
                continue;
            }
            BigDecimal earned = sanitizeCredit(entry.creditsEarned());
            if (earned.signum() <= 0) {
                continue;
            }
            totalEarned = totalEarned.add(earned);
            String rawArea = entry.mmcRequirementArea();
            String area = (rawArea != null && !rawArea.isBlank() && knownAreas.contains(rawArea))
                    ? rawArea : AREA_ELECTIVE;
            rawByArea.merge(area, earned, BigDecimal::add);

            if (AREA_MATH.equals(area) && isAlgebraIiOrEquivalent(entry)) {
                algebraIiCredits = algebraIiCredits.add(earned);
            }
        }

        boolean hasAlgebraIi = algebraIiCredits.compareTo(ONE) >= 0;

        BigDecimal spillover = ZERO;
        Map<String, AreaProgress> nonElective = new LinkedHashMap<>();
        for (Requirement req : requirements) {
            if (AREA_ELECTIVE.equals(req.area())) {
                continue;
            }
            CurriculumOverride override = overrides.get(req.area());
            BigDecimal required = sanitizeCredit(override != null ? override.requiredCredits() : req.requiredCredits());
            BigDecimal earned = rawByArea.getOrDefault(req.area(), ZERO);
            spillover = spillover.add(earned.subtract(required).max(ZERO));

            boolean requireAlgebraIi = AREA_MATH.equals(req.area()) && required.signum() > 0;
            AreaProgress areaProgress = progress(req, earned, required, override, !requireAlgebraIi || hasAlgebraIi);
            nonElective.put(req.area(), areaProgress);
        }

        List<AreaProgress> areas = new ArrayList<>();
        for (Requirement req : requirements) {
            if (AREA_ELECTIVE.equals(req.area())) {
                CurriculumOverride override = overrides.get(AREA_ELECTIVE);
                BigDecimal baseRequired = sanitizeCredit(
                        override != null ? override.requiredCredits() : req.requiredCredits());
                BigDecimal required = baseRequired.add(peWaiverShift);
                BigDecimal earned = rawByArea.getOrDefault(AREA_ELECTIVE, ZERO).add(spillover);
                areas.add(progress(req, earned, required, override, true));
            } else {
                areas.add(nonElective.get(req.area()));
            }
        }

        BigDecimal totalRequired = areas.stream()
                .map(AreaProgress::required)
                .reduce(ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);
        totalEarned = totalEarned.setScale(2, RoundingMode.HALF_UP);

        List<FailedCourse> failed = unrecoveredFailures(entries);
        List<CoreShortfall> shortfalls = coreShortfalls(areas, grade, algebraIiCredits, hasAlgebraIi);
        String status = status(areas, totalEarned, totalRequired, grade, failed, shortfalls);
        return new GraduationAudit(status, totalEarned, totalRequired, areas, failed, shortfalls);
    }

    /**
     * Bounds and normalizes credit {@link BigDecimal} values before arithmetic to prevent OOM on adversarial
     * exponents/scales (e.g., {@code 1E+50000000} or {@code 1E-50000000}).
     */
    static BigDecimal sanitizeCredit(BigDecimal value) {
        if (value == null || value.signum() == 0) {
            return ZERO;
        }
        if (value.signum() < 0) {
            throw new IllegalArgumentException("Credit value must not be negative");
        }
        long mag = (long) value.precision() - value.scale() - 1;
        if (mag < MIN_SAFE_MAGNITUDE) {
            return ZERO;
        }
        if (mag > MAX_SAFE_MAGNITUDE) {
            throw new IllegalArgumentException("Credit value exceeds safe bounds");
        }
        BigDecimal bounded = value.scale() > 10 ? value.round(SAFE_MC) : value;
        return bounded.setScale(2, RoundingMode.HALF_UP);
    }

    /** A zero-credit transcript row that only records the PE waiver; it is never a failed course. */
    private static boolean isWaiverMarker(TranscriptEntry entry) {
        String code = normaliseCode(entry.courseCode());
        return AREA_PE_WAIVER.equals(entry.mmcRequirementArea()) || "PE-WAIVER".equals(code) || "PE_WAIVER".equals(code);
    }

    private static boolean isPeWaived(Map<String, CurriculumOverride> overrides, List<TranscriptEntry> entries) {
        if (overrides.containsKey(AREA_PE_WAIVER)) {
            return true;
        }
        CurriculumOverride peOverride = overrides.get(AREA_PE);
        if (peOverride != null && sanitizeCredit(peOverride.requiredCredits()).signum() == 0) {
            return true;
        }
        return entries.stream().anyMatch(OhioGraduationAudit::isWaiverMarker);
    }

    private static boolean isAlgebraIiOrEquivalent(TranscriptEntry entry) {
        String code = normaliseCode(entry.courseCode());
        if (code != null && ALGEBRA_II_CODES.contains(code)) {
            return true;
        }
        String title = entry.courseTitle();
        if (title == null || title.isBlank()) {
            return false;
        }
        String lower = title.toLowerCase(Locale.ROOT);
        return lower.contains("algebra ii")
                || lower.contains("algebra 2")
                || lower.contains("alg ii")
                || lower.contains("alg 2")
                || lower.contains("pre-calculus")
                || lower.contains("precalculus")
                || lower.contains("calculus")
                || lower.contains("ap statistics");
    }

    private static AreaProgress progress(
            Requirement req, BigDecimal earned, BigDecimal required, CurriculumOverride override, boolean extraSatisfied) {
        BigDecimal remaining = required.subtract(earned).max(ZERO);
        boolean met = remaining.signum() <= 0 && extraSatisfied;
        return new AreaProgress(
                req.area(),
                req.label(),
                earned.setScale(2, RoundingMode.HALF_UP),
                required.setScale(2, RoundingMode.HALF_UP),
                remaining.setScale(2, RoundingMode.HALF_UP),
                met,
                override);
    }

    private static List<FailedCourse> unrecoveredFailures(List<TranscriptEntry> entries) {
        Set<String> passed = new HashSet<>();
        for (TranscriptEntry e : entries) {
            String code = normaliseCode(e.courseCode());
            if (sanitizeCredit(e.creditsEarned()).signum() > 0 && code != null) {
                passed.add(code);
            }
        }
        List<FailedCourse> failed = new ArrayList<>();
        for (TranscriptEntry e : entries) {
            if (sanitizeCredit(e.creditsEarned()).signum() <= 0 && e.countsInGpa() && !isWaiverMarker(e)) {
                String code = normaliseCode(e.courseCode());
                if (code == null || !passed.contains(code)) {
                    failed.add(new FailedCourse(e.id(), e.courseCode(), e.courseTitle(), e.mark()));
                }
            }
        }
        return failed;
    }

    private static List<CoreShortfall> coreShortfalls(
            List<AreaProgress> areas, String grade, BigDecimal algebraIiCredits, boolean hasAlgebraIi) {
        Map<String, AreaProgress> byArea = new HashMap<>();
        areas.forEach(a -> byArea.put(a.area(), a));

        List<CoreShortfall> shortfalls = new ArrayList<>();
        BigDecimal expectedBase = grade == null ? ZERO : EXPECTED_CORE_BY_GRADE.getOrDefault(grade, ZERO);
        if (expectedBase.signum() > 0) {
            for (String coreArea : CORE_AREAS) {
                AreaProgress p = byArea.get(coreArea);
                if (p == null) {
                    continue;
                }
                BigDecimal expected = expectedBase.min(p.required());
                if (p.earned().compareTo(expected.subtract(CORE_SHORTFALL_TOLERANCE)) < 0) {
                    shortfalls.add(new CoreShortfall(p.area(), p.label(), p.earned(), expected, p.required()));
                }
            }
        }

        AreaProgress math = byArea.get(AREA_MATH);
        if (math != null && math.required().signum() > 0 && !hasAlgebraIi) {
            boolean mathCreditsCompleted = math.earned().compareTo(math.required()) >= 0;
            if (mathCreditsCompleted || "12".equals(grade)) {
                shortfalls.add(new CoreShortfall(
                        SHORTFALL_ALGEBRA_II,
                        "Algebra II (or Equivalent)",
                        algebraIiCredits.min(ONE).setScale(2, RoundingMode.HALF_UP),
                        ONE,
                        ONE));
            }
        }
        return shortfalls;
    }

    private static String status(List<AreaProgress> areas, BigDecimal totalEarned, BigDecimal totalRequired,
                                 String grade, List<FailedCourse> failed, List<CoreShortfall> shortfalls) {
        if (areas.stream().allMatch(AreaProgress::met) && totalEarned.compareTo(totalRequired) >= 0) {
            return GraduationAudit.Status.MET;
        }
        BigDecimal expectedTotal = grade == null ? ZERO : EXPECTED_TOTAL_BY_GRADE.getOrDefault(grade, ZERO);
        if (("12".equals(grade) && totalEarned.compareTo(SENIOR_MINIMUM_CREDITS) < 0)
                || totalEarned.compareTo(expectedTotal.subtract(PACE_ACTION_TOLERANCE)) < 0
                || !shortfalls.isEmpty() || !failed.isEmpty()) {
            return GraduationAudit.Status.ACTION_NEEDED;
        }
        return totalEarned.compareTo(expectedTotal) < 0 ? GraduationAudit.Status.BEHIND : GraduationAudit.Status.ON_TRACK;
    }

    private static String normaliseGrade(String raw) {
        if (raw == null || raw.strip().isEmpty()) {
            return null;
        }
        String grade = raw.strip();
        return grade.matches("\\d") ? "0" + grade : grade;
    }

    private static String normaliseCode(String code) {
        if (code == null) {
            return null;
        }
        String normalised = code.strip().toUpperCase(Locale.ROOT);
        return normalised.isEmpty() ? null : normalised;
    }
}
