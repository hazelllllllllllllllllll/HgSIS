package org.hydrogen.domain.grading.gradebook;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.spi.GpaWeightingPolicy;
import org.hydrogen.spi.grading.GradeBand;
import org.hydrogen.state.mi.grading.DefaultGpaWeightingPolicy;
import org.hydrogen.state.mi.grading.MarkResolver;

/**
 * Pure-JVM {@link BigDecimal} gradebook calculation engine.
 *
 * <p>Contains ZERO {@code double} or {@code float} arithmetic anywhere in points, weights, percentages, GPA, or
 * score parsing. Supports:
 * <ul>
 *   <li>Category-weighted grading: {@code SUM(category_pct * weight) / SUM(active_weight)} across categories that
 *       have graded countable points.</li>
 *   <li>Total-points grading when no active category has {@code weight_percent > 0}.</li>
 *   <li>Drop-lowest-N per category (applied only to non-extra-credit countable scores, keeping at least one score
 *       in the category when any exist).</li>
 *   <li>Extra credit assignments (earned points add to numerator; {@code points_possible} does not add to
 *       denominator; never dropped by drop-lowest).</li>
 *   <li>Shorthand codes: {@code M} (missing, counts as 0), {@code L} (late, retains earned points if provided),
 *       {@code X}/{@code E} (excused/exempt, excluded from denominator), {@code I} (incomplete, flags the term mark
 *       incomplete), plain numeric ({@code 85}, {@code 8.5}), and percentage ({@code 85%}, scaled to
 *       {@code points_possible}).</li>
 *   <li>Letter grade and GPA / credit resolution against district/school {@link GradeBand} scales and
 *       {@link MarkResolver}.</li>
 * </ul>
 */
public final class GradebookCalculator {

    public static final BigDecimal ZERO = new BigDecimal("0.00");
    public static final BigDecimal ZERO_GPA = new BigDecimal("0.000");
    public static final BigDecimal HUNDRED = new BigDecimal("100");
    public static final BigDecimal MAX_SCORE = new BigDecimal("999999.99");
    private static final int INTERMEDIATE_SCALE = 10;
    private static final GpaWeightingPolicy DEFAULT_WEIGHTING = new DefaultGpaWeightingPolicy();

    /** Longest raw score / weight / points string accepted, checked BEFORE any parsing. */
    public static final int MAX_INPUT_CHARS = 32;
    /** Most fractional digits an incoming decimal may carry before rounding to the database scale. */
    public static final int MAX_INPUT_SCALE = 12;
    /** Most integer digits an incoming decimal may carry. */
    public static final int MAX_INPUT_INTEGER_DIGITS = 12;

    private GradebookCalculator() {}

    public record CategorySpec(
            long id,
            String name,
            BigDecimal weightPercent,
            int dropLowest,
            int sortOrder,
            boolean active) {
        public CategorySpec {
            Objects.requireNonNull(name, "name");
            weightPercent = weightPercent == null ? BigDecimal.ZERO : weightPercent;
            if (dropLowest < 0) {
                throw new IllegalArgumentException("dropLowest cannot be negative");
            }
        }
    }

    public record AssignmentSpec(
            long id,
            Long categoryId,
            String title,
            BigDecimal pointsPossible,
            boolean countsInGrade,
            boolean extraCredit,
            boolean active) {
        public AssignmentSpec {
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(pointsPossible, "pointsPossible");
        }
    }

    public record ScoreSpec(
            long assignmentId,
            long studentId,
            BigDecimal rawScore,
            ScoreStatus status) {
        public ScoreSpec {
            status = status == null ? ScoreStatus.SCORED : status;
        }
    }

    /** Result of parsing a single teacher cell entry such as {@code 85}, {@code 85%}, {@code M}, {@code L 8.5}, {@code X}, {@code I}. */
    public record ParsedScore(BigDecimal rawScore, ScoreStatus status, boolean cleared) {}

    public record CategoryBreakdown(
            Long categoryId,
            String name,
            BigDecimal weightPercent,
            int dropLowest,
            BigDecimal pointsEarned,
            BigDecimal pointsPossible,
            BigDecimal percent,
            int countableItems,
            int droppedCount,
            Set<Long> droppedAssignmentIds) {
        public CategoryBreakdown {
            droppedAssignmentIds = Set.copyOf(Objects.requireNonNull(droppedAssignmentIds, "droppedAssignmentIds"));
        }
    }

    public record StudentGradeResult(
            long studentId,
            BigDecimal percent,
            String letterGrade,
            String calculatedLetterGrade,
            BigDecimal gpaPoints,
            BigDecimal weightedGpaPoints,
            boolean earnsCredit,
            boolean incomplete,
            int countableItems,
            int missingCount,
            int lateCount,
            int incompleteCount,
            List<CategoryBreakdown> categoryBreakdowns) {
        public StudentGradeResult {
            categoryBreakdowns = List.copyOf(Objects.requireNonNull(categoryBreakdowns, "categoryBreakdowns"));
        }
    }

    /**
     * Parses teacher shorthand into a normalized {@link ParsedScore} using exact {@link BigDecimal} math.
     *
     * @throws IllegalArgumentException if the input cannot be parsed or represents a negative or out-of-range score
     */
    public static ParsedScore parseShorthand(String rawInput, BigDecimal pointsPossible) {
        if (rawInput == null || rawInput.isBlank()) {
            return new ParsedScore(null, ScoreStatus.SCORED, true);
        }
        if (rawInput.length() > MAX_INPUT_CHARS) {
            throw new IllegalArgumentException("Score entry is too long (at most " + MAX_INPUT_CHARS + " characters).");
        }
        String trimmed = rawInput.trim();
        String upper = trimmed.toUpperCase(Locale.ROOT);

        if (upper.equals("M") || upper.equals("MISSING")) {
            return new ParsedScore(null, ScoreStatus.MISSING, false);
        }
        if (upper.equals("X") || upper.equals("E") || upper.equals("EX")
                || upper.equals("EXEMPT") || upper.equals("EXCUSED")) {
            return new ParsedScore(null, ScoreStatus.EXEMPT, false);
        }
        if (upper.equals("I") || upper.equals("INC") || upper.equals("INCOMPLETE")) {
            return new ParsedScore(null, ScoreStatus.INCOMPLETE, false);
        }
        if (upper.equals("L") || upper.equals("LATE")) {
            return new ParsedScore(null, ScoreStatus.LATE, false);
        }

        // Late with numeric or percentage score: "L 85", "L:8.5", "85L", "85% L", "L 85%", "85 LATE".
        String lateBody = lateRemainder(trimmed);
        if (lateBody != null) {
            BigDecimal earned = parseNumericOrPercent(lateBody.trim(), pointsPossible);
            return new ParsedScore(earned, ScoreStatus.LATE, false);
        }

        BigDecimal earned = parseNumericOrPercent(trimmed, pointsPossible);
        return new ParsedScore(earned, ScoreStatus.SCORED, false);
    }

    /**
     * Linear-time late-marker detection (no regex, so no backtracking): returns the score text around a
     * {@code L}/{@code LATE} prefix ({@code "L 85"}, {@code "late:8.5"}) or suffix ({@code "85L"}, {@code "85 L"},
     * {@code "85 LATE"}), or {@code null} when {@code trimmed} carries no late marker.
     */
    static String lateRemainder(String trimmed) {
        int len = trimmed.length();
        if (len < 2) {
            return null;
        }
        char first = trimmed.charAt(0);
        if (first == 'L' || first == 'l') {
            int p = trimmed.regionMatches(true, 1, "ATE", 0, 3) ? 4 : 1;
            if (p < len) {
                char c = trimmed.charAt(p);
                int q = -1;
                if (Character.isWhitespace(c)) {
                    q = p;
                } else if (c == ':' || c == '=') {
                    q = p + 1;
                }
                if (q >= 0) {
                    while (q < len && Character.isWhitespace(trimmed.charAt(q))) {
                        q++;
                    }
                    if (q < len) {
                        return trimmed.substring(q);
                    }
                }
            }
        }
        char last = trimmed.charAt(len - 1);
        if (last == 'L' || last == 'l') {
            String body = trimmed.substring(0, len - 1).stripTrailing();
            return body.isEmpty() ? null : body;
        }
        if (len >= 6 && trimmed.regionMatches(true, len - 4, "LATE", 0, 4)
                && Character.isWhitespace(trimmed.charAt(len - 5))) {
            String body = trimmed.substring(0, len - 4).stripTrailing();
            return body.isEmpty() ? null : body;
        }
        return null;
    }

    private static BigDecimal parseNumericOrPercent(String token, BigDecimal pointsPossible) {
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException("Score value cannot be blank.");
        }
        if (token.endsWith("%")) {
            if (pointsPossible == null || pointsPossible.compareTo(BigDecimal.ZERO) <= 0) {
                throw new IllegalArgumentException("Percentage scores require points_possible > 0.");
            }
            String pctText = token.substring(0, token.length() - 1).trim();
            BigDecimal pct = parseNonNegativeDecimal(pctText, "percentage");
            BigDecimal scaled = pct
                    .multiply(requireBounded(pointsPossible))
                    .divide(HUNDRED, 2, RoundingMode.HALF_UP);
            if (scaled.compareTo(MAX_SCORE) > 0) {
                throw new IllegalArgumentException("Score exceeds maximum supported points (999999.99).");
            }
            return scaled;
        }
        BigDecimal value = parseNonNegativeDecimal(token, "score");
        BigDecimal rounded = value.setScale(2, RoundingMode.HALF_UP);
        if (rounded.compareTo(MAX_SCORE) > 0) {
            throw new IllegalArgumentException("Score exceeds maximum supported points (999999.99).");
        }
        return rounded;
    }

    private static BigDecimal parseNonNegativeDecimal(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Invalid " + label + " value.");
        }
        BigDecimal parsed;
        try {
            parsed = parseBoundedDecimal(raw);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid score entry '" + abbreviate(raw)
                    + "'. Use a number, percentage (e.g. 85%), or shorthand (M, L, X, E, I).", e);
        }
        if (parsed.signum() < 0) {
            throw new IllegalArgumentException("Score " + label + " cannot be negative: " + abbreviate(raw));
        }
        return parsed;
    }

    /**
     * Parses a user-supplied decimal string defensively: rejects anything longer than {@link #MAX_INPUT_CHARS}
     * BEFORE parsing, accepts only ASCII digits, {@code .}, {@code +}, and {@code -} (so scientific notation such
     * as {@code 1e20000000} never reaches {@link BigDecimal}), and requires {@link #requireBounded(BigDecimal)}.
     *
     * @throws IllegalArgumentException for blank, over-long, malformed, or out-of-bounds input
     */
    public static BigDecimal parseBoundedDecimal(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("A number is required.");
        }
        if (raw.length() > MAX_INPUT_CHARS) {
            throw new IllegalArgumentException("Number is too long (at most " + MAX_INPUT_CHARS + " characters).");
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            throw new IllegalArgumentException("A number is required.");
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || c == '.' || c == '+' || c == '-';
            if (!ok) {
                throw new IllegalArgumentException("Not a plain decimal number.");
            }
        }
        BigDecimal parsed;
        try {
            parsed = new BigDecimal(s);
        } catch (NumberFormatException | ArithmeticException e) {
            throw new IllegalArgumentException("Not a valid number.", e);
        }
        return requireBounded(parsed);
    }

    /**
     * Rejects a {@link BigDecimal} whose scale exceeds {@link #MAX_INPUT_SCALE} or whose integer digits exceed
     * {@link #MAX_INPUT_INTEGER_DIGITS}. Call this BEFORE any {@code setScale}, {@code compareTo}, or arithmetic:
     * a value such as {@code 1e20000000} or {@code 1e-20000000} is tiny to construct but allocates gigabytes on
     * {@code setScale}.
     */
    public static BigDecimal requireBounded(BigDecimal value) {
        if (value == null) {
            return null;
        }
        long integerDigits = (long) value.precision() - value.scale();
        if (value.scale() > MAX_INPUT_SCALE || integerDigits > MAX_INPUT_INTEGER_DIGITS) {
            throw new IllegalArgumentException("Number is out of the supported range.");
        }
        return value;
    }

    /** {@link #requireBounded} then {@code setScale(scale, HALF_UP)}; the safe replacement for a bare setScale. */
    public static BigDecimal roundBounded(BigDecimal value, int scale) {
        return value == null ? null : requireBounded(value).setScale(scale, RoundingMode.HALF_UP);
    }

    private static String abbreviate(String raw) {
        return raw.length() <= 16 ? raw : raw.substring(0, 16) + "…";
    }

    /** Formats a {@link BigDecimal} score compactly (e.g. {@code 85.00 -> "85"}, {@code 8.50 -> "8.5"}). */
    public static String formatCompact(BigDecimal value) {
        if (value == null) {
            return "";
        }
        BigDecimal stripped = value.stripTrailingZeros();
        if (stripped.scale() < 0) {
            stripped = stripped.setScale(0, RoundingMode.UNNECESSARY);
        }
        return stripped.toPlainString();
    }

    /** Formats a stored score + status into the grid cell display shorthand. */
    public static String formatCellDisplay(BigDecimal rawScore, ScoreStatus status) {
        ScoreStatus st = status == null ? ScoreStatus.SCORED : status;
        return switch (st) {
            case MISSING -> "M";
            case EXEMPT -> "X";
            case INCOMPLETE -> "I";
            case LATE -> rawScore != null ? "L " + formatCompact(rawScore) : "L";
            case SCORED -> formatCompact(rawScore);
        };
    }

    /**
     * Resolves the highest-threshold {@link GradeBand} whose {@code minPercent <= percent} (after rounding
     * {@code percent} to 2 decimal places {@link RoundingMode#HALF_UP}).
     */
    public static Optional<GradeBand> resolveBand(BigDecimal percent, List<GradeBand> scaleBands) {
        if (percent == null || scaleBands == null || scaleBands.isEmpty()) {
            return Optional.empty();
        }
        BigDecimal rounded = percent.setScale(2, RoundingMode.HALF_UP);
        List<GradeBand> ordered = new ArrayList<>(scaleBands);
        ordered.sort(Comparator.comparing(GradeBand::minPercent, Comparator.reverseOrder()));
        for (GradeBand band : ordered) {
            if (band.minPercent() != null && band.minPercent().compareTo(rounded) <= 0) {
                return Optional.of(band);
            }
        }
        return Optional.empty();
    }

    /**
     * Calculates exact grades for every student in {@code studentIds}.
     */
    public static Map<Long, StudentGradeResult> calculateSection(
            List<Long> studentIds,
            List<CategorySpec> categories,
            List<AssignmentSpec> assignments,
            List<ScoreSpec> scores,
            List<GradeBand> scaleBands,
            String courseWeightTier) {
        Objects.requireNonNull(studentIds, "studentIds");
        List<CategorySpec> activeCategories = categories == null ? List.of() : categories.stream()
                .filter(CategorySpec::active)
                .sorted(Comparator.comparingInt(CategorySpec::sortOrder).thenComparingLong(CategorySpec::id))
                .toList();
        List<AssignmentSpec> countableAssignments = assignments == null ? List.of() : assignments.stream()
                .filter(a -> a.active() && a.countsInGrade())
                .toList();
        List<GradeBand> effectiveScale = (scaleBands == null || scaleBands.isEmpty())
                ? GradingScaleRules.MICHIGAN_DEFAULT_BANDS
                : scaleBands;

        Map<Long, Map<Long, ScoreSpec>> scoresByStudent = new LinkedHashMap<>();
        if (scores != null) {
            for (ScoreSpec score : scores) {
                scoresByStudent
                        .computeIfAbsent(score.studentId(), k -> new LinkedHashMap<>())
                        .put(score.assignmentId(), score);
            }
        }

        Map<Long, StudentGradeResult> results = new LinkedHashMap<>();
        for (Long studentId : studentIds) {
            if (studentId == null) {
                continue;
            }
            Map<Long, ScoreSpec> studentScores = scoresByStudent.getOrDefault(studentId, Map.of());
            results.put(studentId, calculateStudentInternal(
                    studentId, activeCategories, countableAssignments, studentScores, effectiveScale, courseWeightTier));
        }
        return results;
    }

    /** Calculates an exact grade for a single student. */
    public static StudentGradeResult calculateStudent(
            long studentId,
            List<CategorySpec> categories,
            List<AssignmentSpec> assignments,
            List<ScoreSpec> scores,
            List<GradeBand> scaleBands,
            String courseWeightTier) {
        Map<Long, StudentGradeResult> map = calculateSection(
                List.of(studentId), categories, assignments, scores, scaleBands, courseWeightTier);
        return map.get(studentId);
    }

    /** Maps {@code dbo.courses.gpa_weight_tier} values to {@link DefaultGpaWeightingPolicy} tier keys. */
    public static String normalizeWeightTier(String courseWeightTier) {
        if (courseWeightTier == null || courseWeightTier.isBlank()) {
            return "standard";
        }
        String normalized = courseWeightTier.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "honors" -> "honors";
            case "advanced_placement", "ap", "ib", "ap_ib" -> "ap_ib";
            case "dual_enrollment" -> "dual_enrollment";
            default -> "standard";
        };
    }

    private static StudentGradeResult calculateStudentInternal(
            long studentId,
            List<CategorySpec> activeCategories,
            List<AssignmentSpec> countableAssignments,
            Map<Long, ScoreSpec> studentScores,
            List<GradeBand> scaleBands,
            String courseWeightTier) {

        boolean weightedMode = activeCategories.stream()
                .anyMatch(c -> c.weightPercent().compareTo(BigDecimal.ZERO) > 0);

        Map<Long, CategorySpec> categoryById = new LinkedHashMap<>();
        for (CategorySpec cat : activeCategories) {
            categoryById.put(cat.id(), cat);
        }

        // Group countable items by category (null key = uncategorized or inactive category).
        Map<Long, List<ScoredItem>> regularByCategory = new LinkedHashMap<>();
        Map<Long, List<ScoredItem>> extraCreditByCategory = new LinkedHashMap<>();
        for (CategorySpec cat : activeCategories) {
            regularByCategory.put(cat.id(), new ArrayList<>());
            extraCreditByCategory.put(cat.id(), new ArrayList<>());
        }

        int missingCount = 0;
        int lateCount = 0;
        int incompleteCount = 0;

        for (AssignmentSpec assignment : countableAssignments) {
            ScoreSpec score = studentScores.get(assignment.id());
            if (score == null) {
                continue;
            }
            ScoreStatus status = score.status();
            if (status == ScoreStatus.EXEMPT) {
                continue;
            }
            if (status == ScoreStatus.INCOMPLETE) {
                incompleteCount++;
                continue;
            }
            if (status == ScoreStatus.LATE) {
                lateCount++;
            }

            BigDecimal possible = assignment.pointsPossible();
            if (!assignment.extraCredit() && possible.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }

            BigDecimal earned;
            if (status == ScoreStatus.MISSING) {
                earned = ZERO;
                missingCount++;
            } else {
                if (score.rawScore() == null) {
                    continue;
                }
                earned = score.rawScore().compareTo(BigDecimal.ZERO) < 0 ? ZERO : score.rawScore();
            }

            Long bucketKey = (assignment.categoryId() != null && categoryById.containsKey(assignment.categoryId()))
                    ? assignment.categoryId()
                    : null;

            if (assignment.extraCredit()) {
                extraCreditByCategory.computeIfAbsent(bucketKey, k -> new ArrayList<>())
                        .add(new ScoredItem(assignment.id(), earned, ZERO, true));
            } else {
                regularByCategory.computeIfAbsent(bucketKey, k -> new ArrayList<>())
                        .add(new ScoredItem(assignment.id(), earned, possible, false));
            }
        }

        // Compute per-category totals after applying drop-lowest-N.
        List<CategoryBreakdown> breakdowns = new ArrayList<>();
        Map<Long, CategoryTotals> totalsByCategory = new LinkedHashMap<>();

        BigDecimal totalEarnedAll = ZERO;
        BigDecimal totalPossibleAll = ZERO;
        int totalCountableItems = 0;

        for (CategorySpec cat : activeCategories) {
            CategoryTotals totals = computeBucketTotals(
                    regularByCategory.getOrDefault(cat.id(), List.of()),
                    extraCreditByCategory.getOrDefault(cat.id(), List.of()),
                    cat.dropLowest());
            totalsByCategory.put(cat.id(), totals);

            BigDecimal roundedCatPct = totals.exactPercent() != null
                    ? totals.exactPercent().setScale(2, RoundingMode.HALF_UP)
                    : null;
            breakdowns.add(new CategoryBreakdown(
                    cat.id(),
                    cat.name(),
                    cat.weightPercent(),
                    cat.dropLowest(),
                    totals.earned().setScale(2, RoundingMode.HALF_UP),
                    totals.possible().setScale(2, RoundingMode.HALF_UP),
                    roundedCatPct,
                    totals.keptCount(),
                    totals.droppedIds().size(),
                    totals.droppedIds()));

            boolean countsInOverall = !weightedMode || cat.weightPercent().compareTo(BigDecimal.ZERO) > 0;
            if (countsInOverall) {
                totalEarnedAll = totalEarnedAll.add(totals.earned());
                totalPossibleAll = totalPossibleAll.add(totals.possible());
                totalCountableItems += totals.keptCount();
            }
        }

        List<ScoredItem> uncatRegular = regularByCategory.getOrDefault(null, List.of());
        List<ScoredItem> uncatExtra = extraCreditByCategory.getOrDefault(null, List.of());
        if (!uncatRegular.isEmpty() || !uncatExtra.isEmpty()) {
            CategoryTotals uncatTotals = computeBucketTotals(uncatRegular, uncatExtra, 0);
            BigDecimal uncatPct = uncatTotals.exactPercent() != null
                    ? uncatTotals.exactPercent().setScale(2, RoundingMode.HALF_UP)
                    : null;
            breakdowns.add(new CategoryBreakdown(
                    null,
                    "Uncategorized",
                    BigDecimal.ZERO,
                    0,
                    uncatTotals.earned().setScale(2, RoundingMode.HALF_UP),
                    uncatTotals.possible().setScale(2, RoundingMode.HALF_UP),
                    uncatPct,
                    uncatTotals.keptCount(),
                    0,
                    Set.of()));

            if (!weightedMode) {
                totalEarnedAll = totalEarnedAll.add(uncatTotals.earned());
                totalPossibleAll = totalPossibleAll.add(uncatTotals.possible());
                totalCountableItems += uncatTotals.keptCount();
            }
        }

        // Compute overall percentage.
        BigDecimal overallPercent;
        if (weightedMode) {
            BigDecimal weightedSum = BigDecimal.ZERO;
            BigDecimal activeWeightSum = BigDecimal.ZERO;
            for (CategorySpec cat : activeCategories) {
                if (cat.weightPercent().compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                CategoryTotals totals = totalsByCategory.get(cat.id());
                if (totals == null || totals.exactPercent() == null) {
                    continue;
                }
                weightedSum = weightedSum.add(totals.exactPercent().multiply(cat.weightPercent()));
                activeWeightSum = activeWeightSum.add(cat.weightPercent());
            }
            overallPercent = activeWeightSum.compareTo(BigDecimal.ZERO) > 0
                    ? weightedSum.divide(activeWeightSum, 2, RoundingMode.HALF_UP)
                    : null;
        } else {
            overallPercent = totalPossibleAll.compareTo(BigDecimal.ZERO) > 0
                    ? totalEarnedAll
                            .multiply(HUNDRED)
                            .divide(totalPossibleAll, 2, RoundingMode.HALF_UP)
                    : null;
        }

        boolean incomplete = incompleteCount > 0;
        String calculatedLetter = resolveBand(overallPercent, scaleBands)
                .map(GradeBand::letter)
                .orElse(null);
        String effectiveLetter = incomplete ? "I" : calculatedLetter;

        BigDecimal gpaPoints = null;
        BigDecimal weightedGpaPoints = null;
        boolean earnsCredit = false;
        if (effectiveLetter != null) {
            MarkResolver.ResolvedMark resolved = MarkResolver.resolve(
                    effectiveLetter,
                    normalizeWeightTier(courseWeightTier),
                    incomplete ? "incomplete" : "completed",
                    scaleBands,
                    DEFAULT_WEIGHTING);
            gpaPoints = resolved.gpaPoints();
            weightedGpaPoints = resolved.weightedGpaPoints();
            earnsCredit = resolved.earnsCredit();
        }

        return new StudentGradeResult(
                studentId,
                overallPercent,
                effectiveLetter,
                calculatedLetter,
                gpaPoints,
                weightedGpaPoints,
                earnsCredit,
                incomplete,
                totalCountableItems,
                missingCount,
                lateCount,
                incompleteCount,
                breakdowns);
    }

    private static CategoryTotals computeBucketTotals(
            List<ScoredItem> regularItems,
            List<ScoredItem> extraCreditItems,
            int dropLowest) {
        Set<Long> droppedIds = new LinkedHashSet<>();
        int dropsAllowed = (dropLowest > 0 && regularItems.size() > 1)
                ? Math.min(dropLowest, regularItems.size() - 1)
                : 0;

        if (dropsAllowed > 0) {
            List<ScoredItem> sortedForDrop = new ArrayList<>(regularItems);
            sortedForDrop.sort(Comparator
                    .comparing((ScoredItem item) -> item.earned()
                            .divide(item.possible(), INTERMEDIATE_SCALE, RoundingMode.HALF_UP))
                    .thenComparing(ScoredItem::possible, Comparator.reverseOrder())
                    .thenComparingLong(ScoredItem::assignmentId));
            for (int i = 0; i < dropsAllowed; i++) {
                droppedIds.add(sortedForDrop.get(i).assignmentId());
            }
        }

        BigDecimal earned = BigDecimal.ZERO;
        BigDecimal possible = BigDecimal.ZERO;
        int keptCount = 0;
        for (ScoredItem item : regularItems) {
            if (droppedIds.contains(item.assignmentId())) {
                continue;
            }
            earned = earned.add(item.earned());
            possible = possible.add(item.possible());
            keptCount++;
        }
        for (ScoredItem ec : extraCreditItems) {
            earned = earned.add(ec.earned());
            keptCount++;
        }

        BigDecimal exactPercent = possible.compareTo(BigDecimal.ZERO) > 0
                ? earned.multiply(HUNDRED).divide(possible, INTERMEDIATE_SCALE, RoundingMode.HALF_UP)
                : null;
        return new CategoryTotals(earned, possible, exactPercent, keptCount, droppedIds);
    }

    private record ScoredItem(long assignmentId, BigDecimal earned, BigDecimal possible, boolean extraCredit) {}

    private record CategoryTotals(
            BigDecimal earned,
            BigDecimal possible,
            BigDecimal exactPercent,
            int keptCount,
            Set<Long> droppedIds) {}
}
