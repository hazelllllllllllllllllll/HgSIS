package org.hydrogen.state.mi.grading;

import java.math.BigDecimal;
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
 * Michigan Merit Curriculum graduation audit: Class-of-2028+ mandatory 0.50-credit Personal Finance
 * ({@code MCL 380.1278a(1)(a)(iv)}, PA 105 of 2022), course-level sub-requirements, Personal Curriculum
 * overrides, core-to-elective spillover, pace status, core shortfalls and unrecovered failures.
 */
public final class MichiganMmcAudit implements GraduationAuditor {

    public static final int PERSONAL_FINANCE_COHORT_START = 2028;
    public static final int PERSONAL_FINANCE_NINTH_GRADE_START = 2024;
    public static final String AREA_PERSONAL_FINANCE = "personal_finance";
    public static final BigDecimal DEFAULT_PERSONAL_FINANCE_CREDITS = new BigDecimal("0.50");

    public static final Set<String> VALID_SUB_REQUIREMENTS = Set.of(
            "algebra_1", "geometry", "algebra_2", "grade_12_math",
            "biology", "chemistry_or_physics",
            "us_history", "world_history", "civics", "economics",
            "personal_finance", "online_learning_experience");

    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final BigDecimal HALF = new BigDecimal("0.50");
    private static final BigDecimal ONE = new BigDecimal("1.00");
    private static final BigDecimal MIN_ONLINE_EXPERIENCE = new BigDecimal("0.01");
    private static final List<String> CORE_AREAS = List.of("ela", "math", "science", "social_studies");
    private static final BigDecimal CORE_SHORTFALL_TOLERANCE = new BigDecimal("1.00");
    private static final BigDecimal PACE_ACTION_TOLERANCE = new BigDecimal("2.00");
    private static final BigDecimal SENIOR_MINIMUM_CREDITS = new BigDecimal("16.00");
    private static final Map<String, BigDecimal> EXPECTED_TOTAL_BY_GRADE = Map.of(
            "09", new BigDecimal("0.00"), "10", new BigDecimal("5.00"),
            "11", new BigDecimal("10.50"), "12", new BigDecimal("16.00"));
    private static final Map<String, BigDecimal> EXPECTED_CORE_BY_GRADE = Map.of(
            "09", new BigDecimal("0.00"), "10", new BigDecimal("1.00"),
            "11", new BigDecimal("2.00"), "12", new BigDecimal("3.00"));

    private static final List<SubRequirementSpec> BASE_SUB_REQUIREMENTS = List.of(
            new SubRequirementSpec("algebra_1", "Algebra I", ONE),
            new SubRequirementSpec("geometry", "Geometry", ONE),
            new SubRequirementSpec("algebra_2", "Algebra II", ONE),
            new SubRequirementSpec("grade_12_math", "Grade 12 Mathematics", ONE),
            new SubRequirementSpec("biology", "Biology", ONE),
            new SubRequirementSpec("chemistry_or_physics", "Chemistry or Physics", ONE),
            new SubRequirementSpec("us_history", "U.S. History & Geography", ONE),
            new SubRequirementSpec("world_history", "World History & Geography", ONE),
            new SubRequirementSpec("civics", "Civics", HALF),
            new SubRequirementSpec("economics", "Economics", HALF),
            new SubRequirementSpec("online_learning_experience", "Online Learning Experience", MIN_ONLINE_EXPERIENCE));

    private record SubRequirementSpec(String code, String label, BigDecimal requiredCredits) {}

    /** Progress against a single statutory Michigan Merit Curriculum course-level sub-requirement. */
    public record SubRequirementProgress(
            String subRequirement,
            String label,
            BigDecimal earned,
            BigDecimal required,
            boolean met) {}

    /** Aggregate evaluation of statutory MMC course-level sub-requirements when transcript tags are populated. */
    public record SubRequirementEvaluation(
            boolean checked,
            boolean allMet,
            List<SubRequirementProgress> progress,
            List<String> missingSubRequirements) {

        public SubRequirementEvaluation {
            progress = progress == null ? List.of() : List.copyOf(progress);
            missingSubRequirements = missingSubRequirements == null ? List.of() : List.copyOf(missingSubRequirements);
        }
    }

    /** The legacy 8-area statutory defaults used for pre-2028 cohorts or when cohort year is unknown. */
    public static List<Requirement> defaultRequirements() {
        return List.of(
                new Requirement("ela", "English Language Arts", new BigDecimal("4.00")),
                new Requirement("math", "Mathematics", new BigDecimal("4.00")),
                new Requirement("science", "Science", new BigDecimal("3.00")),
                new Requirement("social_studies", "Social Studies", new BigDecimal("3.00")),
                new Requirement("world_language", "World Languages", new BigDecimal("2.00")),
                new Requirement("vp_arts", "Visual, Performing & Applied Arts", new BigDecimal("1.00")),
                new Requirement("pe_health", "Physical Education & Health", new BigDecimal("1.00")),
                new Requirement("elective", "Electives", new BigDecimal("4.00")));
    }

    /** Cohort-aware statutory defaults (adds 0.50-credit Personal Finance for Class of 2028+ per PA 105). */
    public static List<Requirement> defaultRequirements(Integer cohortYear) {
        return defaultRequirements(cohortYear, DEFAULT_PERSONAL_FINANCE_CREDITS, "math");
    }

    /**
     * Cohort-aware statutory defaults applying the district's PA 105 substitution offset
     * ({@code math}, {@code world_language}, {@code vpaa}/{@code vp_arts}, or {@code cte}/{@code elective}).
     */
    public static List<Requirement> defaultRequirements(
            Integer cohortYear, BigDecimal personalFinanceCredits, String substitutionArea) {
        List<Requirement> base = defaultRequirements();
        if (cohortYear == null || cohortYear < PERSONAL_FINANCE_COHORT_START) {
            return base;
        }
        return withPersonalFinanceRequirement(base, personalFinanceCredits, substitutionArea);
    }

    @Override
    public GraduationAudit audit(GraduationAuditInput input) {
        Integer cohortYear = input.ninthGradeEntryYear() == null ? null : input.ninthGradeEntryYear() + 4;
        return audit(input, cohortYear, DEFAULT_PERSONAL_FINANCE_CREDITS, "math", Map.of());
    }

    /** Cohort-aware graduation audit enforcing PA 105 Personal Finance for {@code cohortYear >= 2028}. */
    public GraduationAudit audit(GraduationAuditInput input, Integer cohortYear) {
        return audit(input, cohortYear, DEFAULT_PERSONAL_FINANCE_CREDITS, "math", Map.of());
    }

    /** Cohort-aware graduation audit with explicit district Personal Finance credits and substitution area. */
    public GraduationAudit audit(
            GraduationAuditInput input,
            Integer cohortYear,
            BigDecimal personalFinanceCredits,
            String substitutionArea) {
        return audit(input, cohortYear, personalFinanceCredits, substitutionArea, Map.of());
    }

    /**
     * Full Michigan Merit Curriculum audit supporting Class-of-2028+ Personal Finance ({@code PA 105}) and
     * course-level sub-requirement verification when {@code subRequirementsByEntryId} is populated.
     */
    public GraduationAudit audit(
            GraduationAuditInput input,
            Integer cohortYear,
            BigDecimal personalFinanceCredits,
            String substitutionArea,
            Map<Long, String> subRequirementsByEntryId) {
        Integer effectiveCohort = cohortYear != null
                ? cohortYear
                : (input.ninthGradeEntryYear() == null ? null : input.ninthGradeEntryYear() + 4);
        boolean personalFinanceRequired = effectiveCohort != null && effectiveCohort >= PERSONAL_FINANCE_COHORT_START;

        List<Requirement> requirements;
        if (input.requirements().isEmpty()) {
            requirements = defaultRequirements(effectiveCohort, personalFinanceCredits, substitutionArea);
        } else if (personalFinanceRequired
                && input.requirements().stream().noneMatch(r -> AREA_PERSONAL_FINANCE.equals(r.area()))) {
            requirements = withPersonalFinanceRequirement(
                    input.requirements(), personalFinanceCredits, substitutionArea);
        } else {
            requirements = input.requirements();
        }

        Map<String, CurriculumOverride> overrides = new HashMap<>();
        input.overrides().forEach(o -> overrides.put(o.area(), o));
        List<TranscriptEntry> entries = input.entries().stream().filter(TranscriptEntry::highSchoolCredit).toList();
        String grade = normaliseGrade(input.gradeLevel());
        Map<Long, String> subReqMap = subRequirementsByEntryId == null ? Map.of() : subRequirementsByEntryId;

        Set<String> knownAreas = new HashSet<>();
        requirements.forEach(r -> knownAreas.add(r.area()));
        Map<String, BigDecimal> rawByArea = new HashMap<>();
        BigDecimal totalEarned = ZERO;
        for (TranscriptEntry entry : entries) {
            if (entry.retakeExcludedFromCredit() || entry.creditsEarned().signum() <= 0) {
                continue;
            }
            totalEarned = totalEarned.add(entry.creditsEarned());
            String subReq = normaliseSubRequirement(subReqMap.get(entry.id()));
            String area;
            if (personalFinanceRequired
                    && AREA_PERSONAL_FINANCE.equals(subReq)
                    && knownAreas.contains(AREA_PERSONAL_FINANCE)) {
                area = AREA_PERSONAL_FINANCE;
            } else if (entry.mmcRequirementArea() != null && !entry.mmcRequirementArea().isBlank()
                    && knownAreas.contains(entry.mmcRequirementArea())) {
                area = entry.mmcRequirementArea();
            } else {
                area = "elective";
            }
            rawByArea.merge(area, entry.creditsEarned(), BigDecimal::add);
        }

        BigDecimal spillover = ZERO;
        Map<String, AreaProgress> nonElective = new LinkedHashMap<>();
        for (Requirement req : requirements) {
            if (req.area().equals("elective")) {
                continue;
            }
            CurriculumOverride override = overrides.get(req.area());
            BigDecimal required = override != null ? override.requiredCredits() : req.requiredCredits();
            BigDecimal earned = rawByArea.getOrDefault(req.area(), ZERO);
            spillover = spillover.add(earned.subtract(required).max(ZERO));
            nonElective.put(req.area(), progress(req, earned, required, override));
        }

        List<AreaProgress> areas = new ArrayList<>();
        for (Requirement req : requirements) {
            if (req.area().equals("elective")) {
                CurriculumOverride override = overrides.get("elective");
                BigDecimal required = override != null ? override.requiredCredits() : req.requiredCredits();
                BigDecimal earned = rawByArea.getOrDefault("elective", ZERO).add(spillover);
                areas.add(progress(req, earned, required, override));
            } else {
                areas.add(nonElective.get(req.area()));
            }
        }

        BigDecimal totalRequired = areas.stream().map(AreaProgress::required).reduce(ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);
        totalEarned = totalEarned.setScale(2, RoundingMode.HALF_UP);

        List<FailedCourse> failed = unrecoveredFailures(entries);
        List<CoreShortfall> shortfalls = new ArrayList<>(coreShortfalls(areas, grade));

        SubRequirementEvaluation subEval = evaluateSubRequirements(entries, subReqMap, effectiveCohort);
        boolean enforceSubFailures = subEval.checked()
                && !subEval.allMet()
                && ("12".equals(grade) || totalEarned.compareTo(totalRequired) >= 0);
        if (enforceSubFailures) {
            for (SubRequirementProgress sp : subEval.progress()) {
                if (!sp.met()) {
                    shortfalls.add(new CoreShortfall(
                            sp.subRequirement(), sp.label(), sp.earned(), sp.required(), sp.required()));
                }
            }
        }

        String status = status(areas, totalEarned, totalRequired, grade, failed, shortfalls,
                personalFinanceRequired, enforceSubFailures);
        return new GraduationAudit(status, totalEarned, totalRequired, areas, failed, shortfalls);
    }

    /**
     * Evaluates Michigan Merit Curriculum course-level sub-requirements (Algebra I/Geometry/Algebra II/Grade-12 Math,
     * Biology/Chem-or-Physics, US History/World History/Civics/Economics, Online Learning Experience, and
     * Personal Finance for Class of 2028+) whenever at least one transcript entry carries an
     * {@code mmc_sub_requirement} tag.
     */
    public SubRequirementEvaluation evaluateSubRequirements(
            List<TranscriptEntry> entries, Map<Long, String> subRequirementsByEntryId, Integer cohortYear) {
        if (entries == null || entries.isEmpty() || subRequirementsByEntryId == null || subRequirementsByEntryId.isEmpty()) {
            return new SubRequirementEvaluation(false, true, List.of(), List.of());
        }
        Map<String, BigDecimal> earnedBySub = new HashMap<>();
        boolean anyPopulated = false;
        for (TranscriptEntry entry : entries) {
            if (!entry.highSchoolCredit() || entry.retakeExcludedFromCredit() || entry.creditsEarned().signum() <= 0) {
                continue;
            }
            String sub = normaliseSubRequirement(subRequirementsByEntryId.get(entry.id()));
            if (sub != null) {
                if (!AREA_PERSONAL_FINANCE.equals(sub)) {
                    anyPopulated = true;
                }
                earnedBySub.merge(sub, entry.creditsEarned(), BigDecimal::add);
            }
        }
        if (!anyPopulated) {
            return new SubRequirementEvaluation(false, true, List.of(), List.of());
        }

        List<SubRequirementSpec> specs = new ArrayList<>(BASE_SUB_REQUIREMENTS);
        if (cohortYear != null && cohortYear >= PERSONAL_FINANCE_COHORT_START) {
            specs.add(new SubRequirementSpec(AREA_PERSONAL_FINANCE, "Personal Finance", DEFAULT_PERSONAL_FINANCE_CREDITS));
        }

        List<SubRequirementProgress> results = new ArrayList<>(specs.size());
        List<String> missing = new ArrayList<>();
        for (SubRequirementSpec spec : specs) {
            BigDecimal earned = earnedBySub.getOrDefault(spec.code(), ZERO).setScale(2, RoundingMode.HALF_UP);
            boolean met = "online_learning_experience".equals(spec.code())
                    ? earned.signum() > 0
                    : earned.compareTo(spec.requiredCredits()) >= 0;
            results.add(new SubRequirementProgress(
                    spec.code(), spec.label(), earned, spec.requiredCredits().setScale(2, RoundingMode.HALF_UP), met));
            if (!met) {
                missing.add(spec.code());
            }
        }
        return new SubRequirementEvaluation(true, missing.isEmpty(), results, missing);
    }

    private static List<Requirement> withPersonalFinanceRequirement(
            List<Requirement> source, BigDecimal personalFinanceCredits, String substitutionArea) {
        BigDecimal pfCredits = (personalFinanceCredits == null || personalFinanceCredits.signum() <= 0)
                ? DEFAULT_PERSONAL_FINANCE_CREDITS
                : personalFinanceCredits.setScale(2, RoundingMode.HALF_UP);
        String offsetArea = mapSubstitutionArea(substitutionArea);
        List<Requirement> out = new ArrayList<>(source.size() + 1);
        boolean inserted = false;
        for (Requirement req : source) {
            if ("elective".equals(req.area()) && !inserted) {
                out.add(new Requirement(AREA_PERSONAL_FINANCE, "Personal Finance", pfCredits));
                inserted = true;
            }
            if (req.area().equals(offsetArea)) {
                BigDecimal adjusted = req.requiredCredits().subtract(pfCredits).max(ZERO).setScale(2, RoundingMode.HALF_UP);
                out.add(new Requirement(req.area(), req.label(), adjusted));
            } else {
                out.add(req);
            }
        }
        if (!inserted) {
            out.add(new Requirement(AREA_PERSONAL_FINANCE, "Personal Finance", pfCredits));
        }
        return List.copyOf(out);
    }

    private static String mapSubstitutionArea(String substitutionArea) {
        if (substitutionArea == null || substitutionArea.isBlank()) {
            return "math";
        }
        return switch (substitutionArea.strip().toLowerCase(Locale.ROOT)) {
            case "math" -> "math";
            case "world_language" -> "world_language";
            case "vpaa", "vp_arts" -> "vp_arts";
            case "cte", "elective" -> "elective";
            default -> "math";
        };
    }

    private static String normaliseSubRequirement(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        return VALID_SUB_REQUIREMENTS.contains(norm) ? norm : null;
    }

    private static AreaProgress progress(Requirement req, BigDecimal earned, BigDecimal required, CurriculumOverride override) {
        BigDecimal remaining = required.subtract(earned).max(ZERO);
        return new AreaProgress(req.area(), req.label(), earned.setScale(2, RoundingMode.HALF_UP),
                required.setScale(2, RoundingMode.HALF_UP), remaining.setScale(2, RoundingMode.HALF_UP),
                remaining.signum() <= 0, override);
    }

    private static List<FailedCourse> unrecoveredFailures(List<TranscriptEntry> entries) {
        Set<String> passed = new HashSet<>();
        for (TranscriptEntry e : entries) {
            String code = normaliseCode(e.courseCode());
            if (e.creditsEarned().signum() > 0 && code != null) {
                passed.add(code);
            }
        }
        List<FailedCourse> failed = new ArrayList<>();
        for (TranscriptEntry e : entries) {
            if (e.creditsEarned().signum() <= 0 && e.countsInGpa()) {
                String code = normaliseCode(e.courseCode());
                if (code == null || !passed.contains(code)) {
                    failed.add(new FailedCourse(e.id(), e.courseCode(), e.courseTitle(), e.mark()));
                }
            }
        }
        return failed;
    }

    private static List<CoreShortfall> coreShortfalls(List<AreaProgress> areas, String grade) {
        BigDecimal expectedBase = grade == null ? ZERO : EXPECTED_CORE_BY_GRADE.getOrDefault(grade, ZERO);
        if (expectedBase.signum() <= 0) {
            return List.of();
        }
        Map<String, AreaProgress> byArea = new HashMap<>();
        areas.forEach(a -> byArea.put(a.area(), a));
        List<CoreShortfall> shortfalls = new ArrayList<>();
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
        return shortfalls;
    }

    private static String status(List<AreaProgress> areas, BigDecimal totalEarned, BigDecimal totalRequired,
                                 String grade, List<FailedCourse> failed, List<CoreShortfall> shortfalls,
                                 boolean personalFinanceRequired, boolean subRequirementFailures) {
        boolean allAreasMet = areas.stream().allMatch(AreaProgress::met);
        if (allAreasMet && !subRequirementFailures && totalEarned.compareTo(totalRequired) >= 0) {
            return GraduationAudit.Status.MET;
        }
        boolean personalFinanceUnmet = personalFinanceRequired && areas.stream()
                .anyMatch(a -> AREA_PERSONAL_FINANCE.equals(a.area()) && !a.met());
        if (subRequirementFailures
                || (personalFinanceUnmet && ("12".equals(grade) || totalEarned.compareTo(totalRequired) >= 0))) {
            return GraduationAudit.Status.ACTION_NEEDED;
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
