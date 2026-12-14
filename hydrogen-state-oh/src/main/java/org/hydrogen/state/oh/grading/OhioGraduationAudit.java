package org.hydrogen.state.oh.grading;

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
import java.util.regex.Pattern;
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
 * Ohio graduation <b>credit-requirements</b> audit under ORC 3313.603(C), for students who entered ninth grade on or
 * after July 1, 2010.
 *
 * <h2>What {@code met} means</h2>
 * {@code met} means the student's <b>credit requirements</b> are met. It does not mean the student will graduate.
 * The audit computes only what the transcript credits show. It does not check, because the input does not carry
 * them:
 * <ul>
 *   <li>the state test or competency requirement (ORC 3313.618) and the diploma seals or readiness demonstrations;</li>
 *   <li>the alternative diploma paths of divisions (D) and (F), and the career-technical track exemptions;</li>
 *   <li>the inquiry-based laboratory character of science courses, and the (M) founding-documents content.</li>
 * </ul>
 *
 * <h2>Credit table (20.00 units)</h2>
 * <ul>
 *   <li>English language arts 4.00 (C)(1). Health 0.50 (C)(2). Physical education 0.50 (C)(4).</li>
 *   <li>Mathematics 4.00 (C)(3), including 1.00 of Algebra II or its equivalent. Equivalents recognised:
 *       <ul>
 *         <li>Algebra II / Algebra 2 and the integrated pathway's third course (Math 3, Mathematics III, Integrated
 *             Math III), which ODE writes as "Algebra 2/Math 3";</li>
 *         <li>the courses ODE lists as satisfying the Algebra 2 requirement from 2022-23: Advanced Quantitative
 *             Reasoning, Data Science Foundations, Discrete Mathematics/Computer Science, and Statistics and
 *             Probability;</li>
 *         <li>courses beyond Algebra 2 (Pre-Calculus, Calculus, AP Calculus, IB Math).</li>
 *       </ul>
 *       AP Statistics is <em>not</em> recognised, because no ODE source names it as an equivalent. District-specific
 *       course codes are not in the statewide list. A district marks its own Algebra II course with the area key
 *       {@code math.algebra_ii}. The (C)(3) alternatives are explicit area keys too:
 *       {@code math.advanced_computer_science} (one unit in place of Algebra II, which also bars the Financial
 *       Literacy math placement) and {@code math.career_based} (the department-approved career-based pathway course
 *       for a career-technical-track student). Tagging a row asserts that the student qualifies.</li>
 *   <li>Science 3.00 (C)(5): 1.00 physical sciences, 1.00 life sciences, and 1.00 advanced study. Advanced study is
 *       chemistry, physics or another physical science, advanced biology or another life science, earth or space
 *       science, or computer science.</li>
 *   <li>Social studies 3.00. This is the (C)(6) history and government unit, which must include 0.50 American history
 *       and 0.50 American government, plus the two (C)(7) units, of which 0.50 is world history and civilizations
 *       for students entering ninth grade on or after July 1, 2017.</li>
 *   <li>Financial literacy 0.50 (C)(9)(a), in both year packs, counted either in place of half a mathematics unit or
 *       as an elective (see below).</li>
 *   <li>Electives (C)(8): 4.50 when Financial Literacy counts as an elective, 5.00 when it counts toward math.</li>
 *   <li>Fine arts (K): two semesters or the equivalent, completed in grades 7 to 12. This is a constraint inside
 *       the 20.00 units rather than an extra area. It is read as 1.00 credit (0.50 per semester) from rows whose
 *       area is {@value #AREA_FINE_ARTS} or a {@code fine_arts.<sub>} key such as {@code fine_arts.music}. Grade 7
 *       and 8 rows that carry no high-school credit count toward it, but only by their credits: a zero-credit grade
 *       7/8 course that was completed and passed does not count, because the input has no reliable "completed and
 *       passed" fact (marks are free text on a district scale). The
 *       exemption for career-technical students cannot be determined from the input. A district records it with a
 *       {@value #AREA_FINE_ARTS} curriculum override of {@code 0.00}.</li>
 * </ul>
 *
 * <h2>Sub-areas</h2>
 * A transcript row names its sub-area in one of two ways:
 * <ul>
 *   <li>an explicit area key of the form {@code parent.sub}: {@code science.physical}, {@code science.life},
 *       {@code science.advanced}, {@code social_studies.american_history},
 *       {@code social_studies.american_government}, {@code social_studies.world_history};</li>
 *   <li>its course title, for science and social studies courses tagged only with the parent area. For example,
 *       "Biology" is life science, "Chemistry" and "Physics" are physical science that can also serve as advanced
 *       study, "American Government" is American government, and "World Studies" is world history.</li>
 * </ul>
 * A row that matches neither still counts toward its parent area's credit total, but toward no sub-area. Science
 * credits are allocated greedily. Courses that can only serve one sub-area fill it first, and chemistry, physics or
 * advanced life science left over then counts toward advanced study. Sub-area rules apply only while the parent
 * area's requirement is at least the sum of its sub-areas (3.00 science, 1.50 social studies), so a curriculum
 * override that lowers the area turns them off.
 *
 * <h2>Financial Literacy placement</h2>
 * Under (C)(9)(a) and (C)(3) the student chooses whether the 0.50 Financial Literacy counts in place of 0.50 of
 * mathematics or as an elective. The audit evaluates both and keeps the one that meets more areas, then the one with
 * less remaining. On a tie it keeps the elective placement. Counting toward math needs a full 0.50 of Financial
 * Literacy. The math area then shows 3.50 required, because the other half of the fourth unit is the Financial
 * Literacy area, and Electives show 5.00, so the total stays 20.00. Algebra II is still required: the Algebra II and
 * sub-area rules follow the requirement before the placement. Financial Literacy never further reduces a math
 * requirement that a curriculum override already set, so with a math override only the elective placement is used.
 * A student who needed {@code math.advanced_computer_science} to reach the Algebra II unit may not take this
 * placement. One rule of (C)(3) is not checked, because the input lacks the data: the half math unit paired with
 * Financial Literacy may not be Algebra II or an end-of-course-exam course.
 *
 * <h2>Financial Literacy cohort</h2>
 * (C)(9)(a) applies to students who first entered ninth grade on or after July 1, 2022. The input carries no
 * ninth-grade entry cohort, so the audit requires Financial Literacy of everyone. That over-reports for a class of
 * 2025 or earlier student still enrolled ("super senior"), and for (C)(9)(b) nonpublic students. A curriculum override
 * may never lower Financial Literacy below 0.50 and is refused with {@value #REFUSED}.
 *
 * <p>Division (O) lets a district board excuse a student who completed a financial literacy program run by a bank or
 * a student-run branch of a bank, equivalent to at least a half unit. The 0.50 floor stays. The district records the
 * excusal as a 0.50 {@value #AREA_FINANCIAL_LITERACY} transcript row representing that equivalent program. There is
 * no explicit (O) excusal marker in the input.
 *
 * <p>Division (N) lets a student apply one unit of computer science to a mathematics or science unit (with teacher
 * licensure conditions). It is not modelled. A district that applies it tags the row {@code math} or
 * {@code science} itself; nothing here checks the (N) conditions. Students who meet Financial
 * Literacy through AP Microeconomics or Macroeconomics need that row tagged {@value #AREA_FINANCIAL_LITERACY}.
 *
 * <h2>Physical education waiver</h2>
 * Division (L) lets a district board <em>adopt a policy</em> excusing athletes, marching band, show choir,
 * cheerleading and JROTC students from PE. Such a student then owes 0.50 unit of another course instead, which this
 * audit moves to Electives. Because this is a permissive district policy, the waiver must be explicit, in one of
 * three forms: a {@value #AREA_PE_WAIVER} curriculum override whose {@code requiredCredits} is exactly {@code 0.00}, a
 * {@code pe} override of {@code 0.00}, or a zero-credit {@code PE-WAIVER} marker row on the transcript.
 *
 * <h2>Decimal arithmetic</h2>
 * Credits are exact {@link BigDecimal}s. Raw credits are summed and rounded once, half-up to hundredths. Every
 * area's {@code met} compares those rounded hundredths with the rounded requirement, which is the same figure the
 * audit reports. Overall {@code met} is decided from the areas (plus fine arts), not from the separately rounded
 * total. A unit is a fixed amount of instruction ((A)(1): at least 120 hours, 150 for a laboratory course), so three
 * trimester courses each recorded as 0.333 are one full unit. They sum to 0.999 and round to 1.00, twelve of them meet
 * a 4.00 requirement, and a full trimester transcript is met even though its rounded total shows 19.99. A district
 * that records a trimester as 0.33 sums to 3.96 and does not meet 4.00.
 *
 * <h2>Hostile input</h2>
 * Fails closed. A negative credit, an absurdly large one, or a curriculum override without a value is refused with an
 * {@link IllegalArgumentException} naming the transcript entry id, requirement area or override area, never the
 * value. This applies to every transcript row, including rows the retake policy excluded or that carry no high-school
 * credit. Negligible values ({@code < 0.0001}) in transcript rows, requirements and overrides are read as zero, so they
 * can never be expanded into a huge number, and a value with more than 20 significant digits is refused. Requirement
 * and override areas must be present and unique, so no area's credits can be counted twice through spillover. A
 * {@code PE-WAIVER} marker row must be a zero-credit high-school row.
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
    public static final String AREA_FINE_ARTS = "fine_arts";
    public static final String AREA_ELECTIVE = "elective";

    public static final String SHORTFALL_ALGEBRA_II = "math_algebra_ii";
    public static final String SHORTFALL_SCIENCE_PHYSICAL = "science_physical";
    public static final String SHORTFALL_SCIENCE_LIFE = "science_life";
    public static final String SHORTFALL_SCIENCE_ADVANCED = "science_advanced";
    public static final String SHORTFALL_AMERICAN_HISTORY = "social_studies_american_history";
    public static final String SHORTFALL_AMERICAN_GOVERNMENT = "social_studies_american_government";
    public static final String SHORTFALL_WORLD_HISTORY = "social_studies_world_history";
    public static final String SHORTFALL_FINE_ARTS = "fine_arts";

    /** Prefix of every refused curriculum override or requirement. */
    public static final String REFUSED = "override_refused";

    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final BigDecimal ONE = new BigDecimal("1.00");
    private static final BigDecimal HALF = new BigDecimal("0.50");
    private static final BigDecimal SCIENCE_SUB_TOTAL = new BigDecimal("3.00");
    private static final BigDecimal SOCIAL_STUDIES_SUB_TOTAL = new BigDecimal("1.50");
    private static final int MAX_SAFE_MAGNITUDE = 4;
    private static final int MIN_SAFE_MAGNITUDE = -4;
    /** At most 20 significant digits; any such unscaled value fits in 67 bits (10^20 < 2^67). */
    private static final int MAX_PRECISION = 20;
    private static final int MAX_UNSCALED_BITS = 67;

    private static final List<String> CORE_AREAS = List.of(AREA_ELA, AREA_MATH, AREA_SCIENCE, AREA_SOCIAL_STUDIES);
    private static final BigDecimal CORE_SHORTFALL_TOLERANCE = new BigDecimal("1.00");
    private static final BigDecimal PACE_ACTION_TOLERANCE = new BigDecimal("2.00");
    private static final BigDecimal SENIOR_MINIMUM_CREDITS = new BigDecimal("15.00");
    /** Credits due at the <em>start</em> of each grade (5.00 per completed year of the 20.00). */
    private static final Map<String, BigDecimal> EXPECTED_TOTAL_BY_GRADE = Map.of(
            "09", new BigDecimal("0.00"), "10", new BigDecimal("5.00"),
            "11", new BigDecimal("10.00"), "12", new BigDecimal("15.00"));
    private static final Map<String, BigDecimal> EXPECTED_CORE_BY_GRADE = Map.of(
            "09", new BigDecimal("0.00"), "10", new BigDecimal("1.00"),
            "11", new BigDecimal("2.00"), "12", new BigDecimal("3.00"));

    /** Statewide course-code spellings only; district-specific numbering belongs in the course title or tag. */
    private static final Set<String> ALGEBRA_II_CODES = Set.of(
            "ALG2", "ALG-2", "ALGII", "ALG-II", "ALGEBRA2", "ALGEBRA-2", "ALGEBRAII", "ALGEBRA-II",
            "MATH-ALG2", "MTH-ALG2",
            "MATH3", "MATH-3", "MATHIII", "MATH-III", "IM3", "INTMATH3", "INT-MATH-3", "INTMATHIII",
            "PRECALC", "PRE-CALC", "PRECALCULUS", "CALC", "CALCULUS",
            "AP-CALC", "AP-CALC-AB", "AP-CALC-BC", "IB-MATH");
    /**
     * The WHOLE title must be an Algebra II-equivalent course name, optionally with a level prefix (Honors, AP, IB,
     * Accelerated, Advanced, CP) and a section suffix (Honors, A/B, 1/2, a parenthetical). Merely containing "Math III"
     * is not enough: "Business Math III", "Consumer Mathematics 3" and "Applied Math III" do not match.
     */
    private static final Pattern ALGEBRA_II_TITLE = Pattern.compile(
            "^(?:(?:honors|ap|ib|accelerated|advanced|cp|college prep)\\s+)?"
                    + "(?:alg(?:ebra|\\.)?\\s*(?:ii|2)"
                    + "|(?:integrated\\s+)?math(?:ematics)?\\s*(?:iii|3)"
                    + "|(?:pre-?\\s?)?calculus(?:\\s+(?:ab|bc))?"
                    + "|advanced quantitative reasoning"
                    + "|data science foundations"
                    + "|discrete math(?:ematics)?(?:\\s*/\\s*computer science)?"
                    + "|statistics and probability)"
                    + "(?:\\s+(?:honors|h|accelerated|cp|[ab12]))?"
                    + "(?:\\s*\\([^)]*\\))?$");

    private static final Pattern LIFE_ADVANCED_TITLE = Pattern.compile(
            "\\b(advanced|ap|ib|honors)\\s+biology\\b|\\banatomy\\b|\\bphysiology\\b|\\bgenetics\\b|\\bzoology\\b"
                    + "|\\bbotany\\b|\\bmicrobiology\\b");
    private static final Pattern LIFE_TITLE = Pattern.compile("\\bbiology\\b|\\blife science\\b");
    private static final Pattern PHYSICAL_INTRO_TITLE = Pattern.compile("\\bphysical science\\b");
    private static final Pattern PHYSICAL_ADVANCED_TITLE = Pattern.compile("\\bchemistry\\b|\\bphysics\\b");
    private static final Pattern ADVANCED_ONLY_TITLE = Pattern.compile(
            "\\bastronomy\\b|\\bgeology\\b|\\bearth (and space )?science\\b|\\bspace science\\b"
                    + "|\\bcomputer science\\b");
    private static final Pattern AMERICAN = Pattern.compile("\\bamerican\\b|\\bu\\.?\\s?s\\.?\\b|\\bunited states\\b");
    private static final Pattern HISTORY = Pattern.compile("\\bhistory\\b");
    private static final Pattern GOVERNMENT = Pattern.compile("\\bgovernment\\b|\\bcivics\\b");
    private static final Pattern WORLD_HISTORY_TITLE = Pattern.compile(
            "\\bworld (history|studies|civilizations?)\\b");

    private enum Placement { ELECTIVE, MATH }

    /** The ORC 3313.603(C) credit table, including the (C)(9)(a) Financial Literacy unit (elective placement). */
    public List<Requirement> defaultRequirements() {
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

    /** The ORC 3313.603(C) credit table for pre-2022 cohorts or (O) Financial Literacy excusal (5.00 Electives). */
    private List<Requirement> defaultRequirementsWithoutFinLit() {
        return List.of(
                new Requirement(AREA_ELA, "English Language Arts", new BigDecimal("4.00")),
                new Requirement(AREA_MATH, "Mathematics", new BigDecimal("4.00")),
                new Requirement(AREA_SCIENCE, "Science", new BigDecimal("3.00")),
                new Requirement(AREA_SOCIAL_STUDIES, "Social Studies", new BigDecimal("3.00")),
                new Requirement(AREA_HEALTH, "Health", new BigDecimal("0.50")),
                new Requirement(AREA_PE, "Physical Education", new BigDecimal("0.50")),
                new Requirement(AREA_ELECTIVE, "Electives", new BigDecimal("5.00")));
    }

    private static boolean isFinancialLiteracyExempt(GraduationAuditInput input) {
        return input.financialLiteracyExcused()
                || (input.ninthGradeEntryYear() != null && input.ninthGradeEntryYear() < 2022);
    }

    @Override
    public GraduationAudit audit(GraduationAuditInput input) {
        boolean finLitExempt = isFinancialLiteracyExempt(input);
        validate(input, finLitExempt);
        // Negligible values (< 0.0001, e.g. 1E-50000000) become zero before any rounding or subtraction can expand them.
        List<Requirement> requirements;
        if (input.requirements().isEmpty()) {
            requirements = finLitExempt ? defaultRequirementsWithoutFinLit() : defaultRequirements();
        } else {
            List<Requirement> boundedReqs = input.requirements().stream()
                    .map(r -> new Requirement(r.area(), r.label(), bounded(r.requiredCredits())))
                    .toList();
            requirements = finLitExempt
                    ? shiftExemptFinancialLiteracyToElectives(boundedReqs)
                    : withStatutoryFinancialLiteracy(boundedReqs);
        }
        Map<String, CurriculumOverride> overrides = new HashMap<>();
        for (CurriculumOverride override : input.overrides()) {
            overrides.put(override.area(), new CurriculumOverride(override.area(), bounded(override.requiredCredits())));
        }
        List<TranscriptEntry> entries = input.entries().stream()
                .filter(TranscriptEntry::highSchoolCredit)
                .toList();
        String grade = normaliseGrade(input.gradeLevel());

        BigDecimal peWaiverShift = ZERO;
        if (isPeWaived(overrides, entries)) {
            for (Requirement r : requirements) {
                if (AREA_PE.equals(r.area())) {
                    overrides.put(AREA_PE, new CurriculumOverride(AREA_PE, ZERO));
                    peWaiverShift = r.requiredCredits();
                }
            }
        }

        Set<String> knownAreas = new HashSet<>();
        requirements.forEach(r -> knownAreas.add(r.area()));

        Credits credits = new Credits();
        for (TranscriptEntry entry : entries) {
            BigDecimal earned = bounded(entry.creditsEarned());
            if (entry.retakeExcludedFromCredit() || earned.signum() <= 0) {
                continue;
            }
            credits.total = credits.total.add(earned);
            String rawArea = entry.mmcRequirementArea();
            String area = parentArea(rawArea, knownAreas);
            credits.byArea.merge(area, earned, BigDecimal::add);
            String sub = subArea(rawArea, area);
            switch (area) {
                case AREA_MATH -> credits.addMath(sub, isAlgebraIiOrEquivalent(entry), earned);
                case AREA_SCIENCE -> credits.addScience(scienceCategory(sub, entry.courseTitle()), earned);
                case AREA_SOCIAL_STUDIES -> credits.addSocialStudies(sub, entry.courseTitle(), earned);
                default -> { }
            }
        }
        // (K) fine arts may be completed in grades 7-12, so rows without high-school credit count too.
        for (TranscriptEntry entry : input.entries()) {
            BigDecimal earned = bounded(entry.creditsEarned());
            if (!entry.retakeExcludedFromCredit() && earned.signum() > 0
                    && isFineArts(entry.mmcRequirementArea())) {
                credits.fineArts = credits.fineArts.add(earned);
            }
        }

        List<AreaProgress> areas = areas(requirements, overrides, peWaiverShift, credits, Placement.ELECTIVE);
        if (mathPlacementPossible(requirements, overrides, credits)) {
            List<AreaProgress> inMath = areas(requirements, overrides, peWaiverShift, credits, Placement.MATH);
            if (isBetter(inMath, areas)) {
                areas = inMath;
            }
        }

        BigDecimal totalRequired = areas.stream().map(AreaProgress::required).reduce(ZERO, BigDecimal::add);
        BigDecimal totalEarned = round(credits.total);

        CurriculumOverride fineArtsOverride = overrides.get(AREA_FINE_ARTS);
        BigDecimal fineArtsRequired = fineArtsOverride != null ? round(fineArtsOverride.requiredCredits()) : ONE;
        boolean fineArtsMet = round(credits.fineArts).compareTo(fineArtsRequired) >= 0;

        List<FailedCourse> failed = unrecoveredFailures(entries);
        List<CoreShortfall> shortfalls = coreShortfalls(areas, grade, credits);
        boolean allAreasMet = areas.stream().allMatch(AreaProgress::met);
        boolean fineArtsDue = "12".equals(grade) || allAreasMet || totalEarned.compareTo(totalRequired) >= 0;
        if (!fineArtsMet && fineArtsDue) {
            shortfalls.add(new CoreShortfall(SHORTFALL_FINE_ARTS, "Fine Arts",
                    round(credits.fineArts).min(fineArtsRequired), fineArtsRequired, fineArtsRequired));
        }
        String status = status(allAreasMet, totalEarned, fineArtsMet, grade, failed, shortfalls);
        return new GraduationAudit(status, totalEarned, totalRequired, areas, failed, shortfalls);
    }

    // ---- validation ------------------------------------------------------------------------------------------

    private static List<Requirement> shiftExemptFinancialLiteracyToElectives(List<Requirement> reqs) {
        BigDecimal finLitCredits = ZERO;
        List<Requirement> out = new ArrayList<>(reqs.size());
        for (Requirement r : reqs) {
            if (AREA_FINANCIAL_LITERACY.equals(r.area())) {
                finLitCredits = finLitCredits.add(r.requiredCredits());
            } else {
                out.add(r);
            }
        }
        if (finLitCredits.signum() > 0) {
            boolean shifted = false;
            for (int i = 0; i < out.size(); i++) {
                Requirement r = out.get(i);
                if (AREA_ELECTIVE.equals(r.area())) {
                    out.set(i, new Requirement(r.area(), r.label(), r.requiredCredits().add(finLitCredits)));
                    shifted = true;
                    break;
                }
            }
            if (!shifted) {
                out.add(new Requirement(AREA_ELECTIVE, "Electives", finLitCredits));
            }
        }
        return List.copyOf(out);
    }

    /** Refuses hostile or meaningless input before any arithmetic, naming where it is but never echoing the value. */
    private static void validate(GraduationAuditInput input, boolean finLitExempt) {
        Set<String> requirementAreas = new HashSet<>();
        for (Requirement r : input.requirements()) {
            if (r.area() == null || r.area().isBlank()) {
                throw new IllegalArgumentException(REFUSED + ": a requirement has no area");
            }
            if (!requirementAreas.add(r.area())) {
                // a second row for the same area would count its credits twice through spillover
                throw new IllegalArgumentException(REFUSED + ": duplicate requirement area " + r.area());
            }
            if (r.requiredCredits() == null) {
                throw new IllegalArgumentException(REFUSED + ": requirement area " + r.area() + " has no requiredCredits");
            }
            checkCredit(r.requiredCredits(), "requirement area " + r.area());
            if (!finLitExempt && AREA_FINANCIAL_LITERACY.equals(r.area()) && r.requiredCredits().compareTo(HALF) < 0) {
                throw new IllegalArgumentException(REFUSED
                        + ": financial_literacy cannot be reduced below 0.50 (ORC 3313.603(C)(9)(a))");
            }
        }
        Set<String> overrideAreas = new HashSet<>();
        for (CurriculumOverride o : input.overrides()) {
            if (o.area() == null || o.area().isBlank()) {
                throw new IllegalArgumentException(REFUSED + ": an override has no area");
            }
            if (!overrideAreas.add(o.area())) {
                throw new IllegalArgumentException(REFUSED + ": duplicate override area " + o.area());
            }
            if (o.requiredCredits() == null) {
                throw new IllegalArgumentException(REFUSED + ": override area " + o.area() + " has no requiredCredits");
            }
            checkCredit(o.requiredCredits(), "override area " + o.area());
            if (!finLitExempt && AREA_FINANCIAL_LITERACY.equals(o.area()) && o.requiredCredits().compareTo(HALF) < 0) {
                throw new IllegalArgumentException(REFUSED
                        + ": financial_literacy cannot be reduced below 0.50 (ORC 3313.603(C)(9)(a))");
            }
            if (AREA_PE_WAIVER.equals(o.area()) && o.requiredCredits().signum() != 0) {
                throw new IllegalArgumentException(REFUSED
                        + ": pe_waiver must state requiredCredits 0.00 (ORC 3313.603(L) district policy)");
            }
        }
        for (TranscriptEntry e : input.entries()) {
            checkCredit(e.creditsEarned(), "transcript entry " + e.id());
            if (isWaiverMarker(e)) {
                if (!e.highSchoolCredit()) {
                    throw new IllegalArgumentException(REFUSED + ": PE waiver marker (transcript entry " + e.id()
                            + ") must be a high-school row");
                }
                if (bounded(e.creditsEarned()).signum() != 0) {
                    throw new IllegalArgumentException(REFUSED + ": PE waiver marker (transcript entry " + e.id()
                            + ") must carry zero credit");
                }
            }
        }
    }

    private static void checkCredit(BigDecimal value, String where) {
        if (value == null) {
            return;
        }
        if (value.signum() < 0) {
            throw new IllegalArgumentException("Credit value must not be negative (" + where + ")");
        }
        // bitLength is O(1), so this runs before precision() (and magnitude()) could cost time on a huge unscaled value
        if (value.unscaledValue().bitLength() > MAX_UNSCALED_BITS || value.precision() > MAX_PRECISION) {
            throw new IllegalArgumentException("Credit value exceeds safe precision (" + where + ")");
        }
        if (value.signum() > 0 && magnitude(value) > MAX_SAFE_MAGNITUDE) {
            throw new IllegalArgumentException("Credit value exceeds safe bounds (" + where + ")");
        }
    }

    /**
     * A validated credit as a raw summand. {@code null} and negligible values ({@code < 0.0001}, e.g.
     * {@code 1E-50000000}) are zero so they can never inflate a sum's scale. Everything else is returned unrounded.
     */
    private static BigDecimal bounded(BigDecimal value) {
        if (value == null || value.signum() == 0 || magnitude(value) < MIN_SAFE_MAGNITUDE) {
            return ZERO;
        }
        return value;
    }

    /** Decimal exponent of the leading digit, in {@code long} so extreme scales cannot wrap an {@code int}. */
    private static long magnitude(BigDecimal value) {
        return (long) value.precision() - value.scale() - 1;
    }

    private static BigDecimal round(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    // ---- requirements ----------------------------------------------------------------------------------------

    /**
     * Caller-supplied requirements may never drop the statutory Financial Literacy unit. When it is missing, 0.50 is
     * inserted before Electives and taken out of the Electives requirement (never below zero), so the total is kept.
     * With no Electives area it is appended.
     */
    private static List<Requirement> withStatutoryFinancialLiteracy(List<Requirement> supplied) {
        if (supplied.stream().anyMatch(r -> AREA_FINANCIAL_LITERACY.equals(r.area()))) {
            return supplied;
        }
        List<Requirement> result = new ArrayList<>();
        boolean inserted = false;
        for (Requirement r : supplied) {
            if (AREA_ELECTIVE.equals(r.area()) && !inserted) {
                result.add(new Requirement(AREA_FINANCIAL_LITERACY, "Financial Literacy", HALF));
                inserted = true;
                result.add(new Requirement(r.area(), r.label(), r.requiredCredits().subtract(HALF).max(ZERO)));
            } else {
                result.add(r);
            }
        }
        if (!inserted) {
            result.add(new Requirement(AREA_FINANCIAL_LITERACY, "Financial Literacy", HALF));
        }
        return result;
    }

    /**
     * Financial Literacy may count toward math only when there is a full 0.50 of it, and (C)(3) bars it for a student
     * who needed advanced computer science in place of Algebra II.
     */
    private static boolean mathPlacementPossible(List<Requirement> requirements, Map<String, CurriculumOverride> overrides,
                                                 Credits credits) {
        boolean hasMath = requirements.stream().anyMatch(r -> AREA_MATH.equals(r.area()));
        BigDecimal finLit = credits.byArea.getOrDefault(AREA_FINANCIAL_LITERACY, ZERO);
        return hasMath && round(finLit).compareTo(HALF) >= 0 && !credits.advancedComputerScienceInLieuOfAlgebraIi()
                && !overrides.containsKey(AREA_MATH);
    }

    /** Fewer unmet areas wins, then less total remaining; a tie keeps the elective placement. */
    private static boolean isBetter(List<AreaProgress> candidate, List<AreaProgress> current) {
        long candidateUnmet = candidate.stream().filter(a -> !a.met()).count();
        long currentUnmet = current.stream().filter(a -> !a.met()).count();
        if (candidateUnmet != currentUnmet) {
            return candidateUnmet < currentUnmet;
        }
        BigDecimal candidateRemaining = candidate.stream().map(AreaProgress::remaining).reduce(ZERO, BigDecimal::add);
        BigDecimal currentRemaining = current.stream().map(AreaProgress::remaining).reduce(ZERO, BigDecimal::add);
        return candidateRemaining.compareTo(currentRemaining) < 0;
    }

    private static List<AreaProgress> areas(List<Requirement> requirements, Map<String, CurriculumOverride> overrides,
                                            BigDecimal peWaiverShift, Credits credits, Placement placement) {
        BigDecimal spillover = ZERO;
        Map<String, AreaProgress> nonElective = new LinkedHashMap<>();
        for (Requirement req : requirements) {
            if (AREA_ELECTIVE.equals(req.area())) {
                continue;
            }
            CurriculumOverride override = overrides.get(req.area());
            BigDecimal base = override != null ? override.requiredCredits() : req.requiredCredits();
            BigDecimal required = base;
            if (placement == Placement.MATH && AREA_MATH.equals(req.area())) {
                required = required.subtract(HALF).max(ZERO);
            }
            BigDecimal earned = credits.byArea.getOrDefault(req.area(), ZERO);
            spillover = spillover.add(earned.subtract(required).max(ZERO));
            // sub-rules follow the requirement before the Financial Literacy placement, so it never turns them off
            nonElective.put(req.area(), progress(req, earned, required, override,
                    extraRuleSatisfied(req.area(), base, credits)));
        }

        List<AreaProgress> areas = new ArrayList<>();
        for (Requirement req : requirements) {
            if (AREA_ELECTIVE.equals(req.area())) {
                CurriculumOverride override = overrides.get(AREA_ELECTIVE);
                BigDecimal required = (override != null ? override.requiredCredits() : req.requiredCredits())
                        .add(peWaiverShift)
                        .add(placement == Placement.MATH ? HALF : ZERO);
                BigDecimal earned = credits.byArea.getOrDefault(AREA_ELECTIVE, ZERO).add(spillover);
                areas.add(progress(req, earned, required, override, true));
            } else {
                areas.add(nonElective.get(req.area()));
            }
        }
        return areas;
    }

    /** The rules inside an area's credit total: Algebra II in math, the sub-areas in science and social studies. */
    private static boolean extraRuleSatisfied(String area, BigDecimal required, Credits credits) {
        return switch (area) {
            case AREA_MATH -> round(required).signum() == 0 || credits.hasAlgebraIi();
            case AREA_SCIENCE -> required.compareTo(SCIENCE_SUB_TOTAL) < 0
                    || (credits.physicalMet() && credits.lifeMet() && credits.advancedMet());
            case AREA_SOCIAL_STUDIES -> required.compareTo(SOCIAL_STUDIES_SUB_TOTAL) < 0
                    || (credits.americanHistoryMet() && credits.americanGovernmentMet() && credits.worldHistoryMet());
            default -> true;
        };
    }

    private static AreaProgress progress(
            Requirement req, BigDecimal earned, BigDecimal required, CurriculumOverride override, boolean extraSatisfied) {
        BigDecimal earnedRounded = round(earned);
        BigDecimal requiredRounded = round(required);
        BigDecimal remaining = requiredRounded.subtract(earnedRounded).max(ZERO);
        boolean met = remaining.signum() == 0 && extraSatisfied;
        return new AreaProgress(req.area(), req.label(), earnedRounded, requiredRounded, remaining, met, override);
    }

    // ---- classification --------------------------------------------------------------------------------------

    /** A known area, the known parent of a {@code parent.sub} key, or Electives. */
    private static String parentArea(String rawArea, Set<String> knownAreas) {
        if (rawArea == null || rawArea.isBlank()) {
            return AREA_ELECTIVE;
        }
        if (knownAreas.contains(rawArea)) {
            return rawArea;
        }
        int dot = rawArea.indexOf('.');
        if (dot > 0 && knownAreas.contains(rawArea.substring(0, dot))) {
            return rawArea.substring(0, dot);
        }
        return AREA_ELECTIVE;
    }

    private static String subArea(String rawArea, String parent) {
        if (rawArea != null && rawArea.startsWith(parent + ".")) {
            return rawArea.substring(parent.length() + 1);
        }
        return null;
    }

    private enum ScienceCategory { PHYSICAL_ONLY, PHYSICAL_OR_ADVANCED, LIFE_ONLY, LIFE_OR_ADVANCED, ADVANCED_ONLY, NONE }

    private static ScienceCategory scienceCategory(String sub, String title) {
        if (sub != null) {
            return switch (sub) {
                case "physical" -> ScienceCategory.PHYSICAL_ONLY;
                case "life" -> ScienceCategory.LIFE_ONLY;
                case "advanced" -> ScienceCategory.ADVANCED_ONLY;
                default -> ScienceCategory.NONE;
            };
        }
        String t = lower(title);
        if (t == null) {
            return ScienceCategory.NONE;
        }
        if (PHYSICAL_INTRO_TITLE.matcher(t).find()) {
            return ScienceCategory.PHYSICAL_ONLY;
        }
        if (PHYSICAL_ADVANCED_TITLE.matcher(t).find()) {
            return ScienceCategory.PHYSICAL_OR_ADVANCED;
        }
        if (LIFE_ADVANCED_TITLE.matcher(t).find()) {
            return ScienceCategory.LIFE_OR_ADVANCED;
        }
        if (LIFE_TITLE.matcher(t).find()) {
            return ScienceCategory.LIFE_ONLY;
        }
        if (ADVANCED_ONLY_TITLE.matcher(t).find()) {
            return ScienceCategory.ADVANCED_ONLY;
        }
        return ScienceCategory.NONE;
    }

    /**
     * A transcript row that only records the PE waiver. {@code validate} refuses one that carries credit or is not a
     * high-school row, so a marker is always a zero-credit high-school row and is never a failed course.
     */
    private static boolean isWaiverMarker(TranscriptEntry entry) {
        String code = normaliseCode(entry.courseCode());
        return AREA_PE_WAIVER.equals(entry.mmcRequirementArea()) || "PE-WAIVER".equals(code) || "PE_WAIVER".equals(code);
    }

    /** {@code fine_arts} or a {@code fine_arts.<sub>} key such as {@code fine_arts.music}. */
    private static boolean isFineArts(String area) {
        return area != null && (AREA_FINE_ARTS.equals(area) || area.startsWith(AREA_FINE_ARTS + "."));
    }

    private static boolean isPeWaived(Map<String, CurriculumOverride> overrides, List<TranscriptEntry> entries) {
        if (overrides.containsKey(AREA_PE_WAIVER)) {
            return true; // validated to be exactly 0.00
        }
        CurriculumOverride peOverride = overrides.get(AREA_PE);
        if (peOverride != null && round(peOverride.requiredCredits()).signum() == 0) {
            return true;
        }
        return entries.stream().anyMatch(OhioGraduationAudit::isWaiverMarker);
    }

    private static boolean isAlgebraIiOrEquivalent(TranscriptEntry entry) {
        String code = normaliseCode(entry.courseCode());
        if (code != null && ALGEBRA_II_CODES.contains(code)) {
            return true;
        }
        String title = lower(entry.courseTitle());
        return title != null && ALGEBRA_II_TITLE.matcher(title.strip().replaceAll("\\s+", " ")).matches();
    }

    private static String lower(String s) {
        return s == null || s.isBlank() ? null : s.toLowerCase(Locale.ROOT);
    }

    // ---- results ---------------------------------------------------------------------------------------------

    private static List<FailedCourse> unrecoveredFailures(List<TranscriptEntry> entries) {
        Set<String> passed = new HashSet<>();
        for (TranscriptEntry e : entries) {
            String code = normaliseCode(e.courseCode());
            if (bounded(e.creditsEarned()).signum() > 0 && code != null) {
                passed.add(code);
            }
        }
        List<FailedCourse> failed = new ArrayList<>();
        for (TranscriptEntry e : entries) {
            if (bounded(e.creditsEarned()).signum() <= 0 && e.countsInGpa() && !isWaiverMarker(e)) {
                String code = normaliseCode(e.courseCode());
                if (code == null || !passed.contains(code)) {
                    failed.add(new FailedCourse(e.id(), e.courseCode(), e.courseTitle(), e.mark()));
                }
            }
        }
        return failed;
    }

    private static List<CoreShortfall> coreShortfalls(List<AreaProgress> areas, String grade, Credits credits) {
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

        boolean senior = "12".equals(grade);
        AreaProgress math = byArea.get(AREA_MATH);
        if (math != null && math.required().signum() > 0 && !credits.hasAlgebraIi() && (senior || complete(math))) {
            shortfalls.add(subShortfall(SHORTFALL_ALGEBRA_II, "Algebra II (or Equivalent)", credits.algebraIi, ONE));
        }
        AreaProgress science = byArea.get(AREA_SCIENCE);
        if (science != null && science.required().compareTo(SCIENCE_SUB_TOTAL) >= 0 && (senior || complete(science))) {
            if (!credits.physicalMet()) {
                shortfalls.add(subShortfall(SHORTFALL_SCIENCE_PHYSICAL, "Physical Sciences", credits.physical(), ONE));
            }
            if (!credits.lifeMet()) {
                shortfalls.add(subShortfall(SHORTFALL_SCIENCE_LIFE, "Life Sciences", credits.life(), ONE));
            }
            if (!credits.advancedMet()) {
                shortfalls.add(subShortfall(SHORTFALL_SCIENCE_ADVANCED, "Advanced Science", credits.advanced(), ONE));
            }
        }
        AreaProgress social = byArea.get(AREA_SOCIAL_STUDIES);
        if (social != null && social.required().compareTo(SOCIAL_STUDIES_SUB_TOTAL) >= 0 && (senior || complete(social))) {
            if (!credits.americanHistoryMet()) {
                shortfalls.add(subShortfall(SHORTFALL_AMERICAN_HISTORY, "American History", credits.americanHistory, HALF));
            }
            if (!credits.americanGovernmentMet()) {
                shortfalls.add(subShortfall(SHORTFALL_AMERICAN_GOVERNMENT, "American Government",
                        credits.americanGovernment, HALF));
            }
            if (!credits.worldHistoryMet()) {
                shortfalls.add(subShortfall(SHORTFALL_WORLD_HISTORY, "World History and Civilizations",
                        credits.worldHistory, HALF));
            }
        }
        return shortfalls;
    }

    private static boolean complete(AreaProgress p) {
        return p.earned().compareTo(p.required()) >= 0;
    }

    private static CoreShortfall subShortfall(String area, String label, BigDecimal earned, BigDecimal required) {
        return new CoreShortfall(area, label, round(earned).min(required), required, required);
    }

    /**
     * Overall {@code met} is decided from the areas, not from the rounded total. Every credit is counted once, either
     * inside an area's requirement or as spillover into Electives, and the area requirements add up to the total. So
     * when every area is met on its reported hundredths, the credits cover the total. Comparing the separately rounded
     * total as well would wrongly fail a trimester transcript, which rounds each area up to 4.00 but sums to 19.99.
     */
    private static String status(boolean allAreasMet, BigDecimal totalEarned, boolean fineArtsMet, String grade,
                                 List<FailedCourse> failed, List<CoreShortfall> shortfalls) {
        if (allAreasMet && fineArtsMet) {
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

    /** Raw (unrounded) credit sums gathered in one pass over the transcript. */
    private static final class Credits {
        BigDecimal total = ZERO;
        final Map<String, BigDecimal> byArea = new HashMap<>();
        BigDecimal algebraIi = ZERO;
        BigDecimal algebraIiWithoutComputerScience = ZERO;
        BigDecimal advancedComputerScience = ZERO;
        BigDecimal fineArts = ZERO;
        BigDecimal physicalOnly = ZERO;
        BigDecimal physicalOrAdvanced = ZERO;
        BigDecimal lifeOnly = ZERO;
        BigDecimal lifeOrAdvanced = ZERO;
        BigDecimal advancedOnly = ZERO;
        BigDecimal americanHistory = ZERO;
        BigDecimal americanGovernment = ZERO;
        BigDecimal worldHistory = ZERO;

        /**
         * {@code math.algebra_ii} (a district's own Algebra II course), {@code math.advanced_computer_science} and
         * {@code math.career_based} (the (C)(3) alternatives) count toward the Algebra II rule explicitly; other math
         * rows count when their code or title is a recognised equivalent.
         */
        void addMath(String sub, boolean recognisedEquivalent, BigDecimal earned) {
            boolean computerScience = "advanced_computer_science".equals(sub);
            boolean counts = recognisedEquivalent || computerScience
                    || "algebra_ii".equals(sub) || "career_based".equals(sub);
            if (computerScience) {
                advancedComputerScience = advancedComputerScience.add(earned);
            }
            if (counts) {
                algebraIi = algebraIi.add(earned);
                if (!computerScience) {
                    algebraIiWithoutComputerScience = algebraIiWithoutComputerScience.add(earned);
                }
            }
        }

        /** Advanced computer science was needed to reach the Algebra II unit. */
        boolean advancedComputerScienceInLieuOfAlgebraIi() {
            return advancedComputerScience.signum() > 0 && round(algebraIiWithoutComputerScience).compareTo(ONE) < 0;
        }

        void addScience(ScienceCategory category, BigDecimal earned) {
            switch (category) {
                case PHYSICAL_ONLY -> physicalOnly = physicalOnly.add(earned);
                case PHYSICAL_OR_ADVANCED -> physicalOrAdvanced = physicalOrAdvanced.add(earned);
                case LIFE_ONLY -> lifeOnly = lifeOnly.add(earned);
                case LIFE_OR_ADVANCED -> lifeOrAdvanced = lifeOrAdvanced.add(earned);
                case ADVANCED_ONLY -> advancedOnly = advancedOnly.add(earned);
                case NONE -> { }
            }
        }

        void addSocialStudies(String sub, String title, BigDecimal earned) {
            if (sub != null) {
                switch (sub) {
                    case "american_history" -> americanHistory = americanHistory.add(earned);
                    case "american_government" -> americanGovernment = americanGovernment.add(earned);
                    case "world_history" -> worldHistory = worldHistory.add(earned);
                    default -> { }
                }
                return;
            }
            String t = lower(title);
            if (t == null) {
                return;
            }
            if (WORLD_HISTORY_TITLE.matcher(t).find()) {
                worldHistory = worldHistory.add(earned);
            } else if (GOVERNMENT.matcher(t).find() && !t.contains("comparative")) {
                americanGovernment = americanGovernment.add(earned);
            } else if (AMERICAN.matcher(t).find() && HISTORY.matcher(t).find()) {
                americanHistory = americanHistory.add(earned);
            }
        }

        boolean hasAlgebraIi() {
            return round(algebraIi).compareTo(ONE) >= 0;
        }

        /** Physical sciences: single-purpose credit first, then chemistry/physics. */
        BigDecimal physical() {
            return physicalOnly.add(physicalOrAdvanced);
        }

        BigDecimal life() {
            return lifeOnly.add(lifeOrAdvanced);
        }

        boolean physicalMet() {
            return round(physical()).compareTo(ONE) >= 0;
        }

        boolean lifeMet() {
            return round(life()).compareTo(ONE) >= 0;
        }

        /** What chemistry/physics and advanced life science leave over after physical and life take their unit. */
        BigDecimal advanced() {
            BigDecimal physicalLeft = physicalOrAdvanced.subtract(ONE.subtract(physicalOnly).max(ZERO)).max(ZERO);
            BigDecimal lifeLeft = lifeOrAdvanced.subtract(ONE.subtract(lifeOnly).max(ZERO)).max(ZERO);
            return advancedOnly.add(physicalLeft).add(lifeLeft);
        }

        boolean advancedMet() {
            return round(advanced()).compareTo(ONE) >= 0;
        }

        boolean americanHistoryMet() {
            return round(americanHistory).compareTo(HALF) >= 0;
        }

        boolean americanGovernmentMet() {
            return round(americanGovernment).compareTo(HALF) >= 0;
        }

        boolean worldHistoryMet() {
            return round(worldHistory).compareTo(HALF) >= 0;
        }
    }
}
