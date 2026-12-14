package org.hydrogen.domain.portals;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure in-memory {@link BigDecimal} grade projection sandbox for Parent and Student Portals.
 *
 * <p>This calculator holds zero database references, performs zero I/O, and never mutates stored gradebook
 * rows. It computes both the student's current standing from published assignments and a hypothetical
 * projection when the viewer supplies what-if scores on one or more published assignments.
 */
public final class WhatIfCalculator {

    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final BigDecimal MAX_HYPOTHETICAL_MULTIPLIER = new BigDecimal("10");
    private static final BigDecimal MAX_ABSOLUTE_HYPOTHETICAL = new BigDecimal("10000.00");

    /** Longest raw hypothetical score string accepted from a viewer. */
    public static final int MAX_HYPOTHETICAL_INPUT_CHARS = 16;
    /** Most fractional digits a hypothetical score may carry. */
    public static final int MAX_HYPOTHETICAL_SCALE = 4;
    /** Most significant digits a hypothetical score may carry. */
    public static final int MAX_HYPOTHETICAL_PRECISION = 12;
    /** Most hypothetical scores one What-If request may submit. */
    public static final int MAX_HYPOTHETICAL_ENTRIES = 200;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<Map<String, Object>>> RULES_LIST = new TypeReference<>() {};

    /** One letter-grade threshold ordered descending by {@code minPercent}. */
    public record GradeBand(String letter, BigDecimal minPercent) {
        public GradeBand {
            Objects.requireNonNull(letter, "letter");
            Objects.requireNonNull(minPercent, "minPercent");
        }
    }

    /** Exact {@link BigDecimal} percentage-to-letter grading scale. */
    public record GradingScale(List<GradeBand> bands) {
        private static final GradingScale MICHIGAN_DEFAULT = new GradingScale(List.of(
                new GradeBand("A", new BigDecimal("93.00")),
                new GradeBand("A-", new BigDecimal("90.00")),
                new GradeBand("B+", new BigDecimal("87.00")),
                new GradeBand("B", new BigDecimal("83.00")),
                new GradeBand("B-", new BigDecimal("80.00")),
                new GradeBand("C+", new BigDecimal("77.00")),
                new GradeBand("C", new BigDecimal("73.00")),
                new GradeBand("C-", new BigDecimal("70.00")),
                new GradeBand("D+", new BigDecimal("67.00")),
                new GradeBand("D", new BigDecimal("63.00")),
                new GradeBand("D-", new BigDecimal("60.00")),
                new GradeBand("E", new BigDecimal("0.00"))));

        public GradingScale {
            List<GradeBand> sorted = new ArrayList<>(Objects.requireNonNull(bands, "bands"));
            sorted.sort(Comparator.comparing(GradeBand::minPercent).reversed());
            bands = List.copyOf(sorted);
        }

        public static GradingScale michiganDefault() {
            return MICHIGAN_DEFAULT;
        }

        /** Parses {@code dbo.grading_scales.rules_json}, falling back to {@link #michiganDefault()} when empty. */
        public static GradingScale fromRulesJson(String rulesJson) {
            if (rulesJson == null || rulesJson.isBlank()) {
                return MICHIGAN_DEFAULT;
            }
            try {
                List<Map<String, Object>> parsed = JSON.readValue(rulesJson, RULES_LIST);
                List<GradeBand> bands = new ArrayList<>();
                for (Map<String, Object> item : parsed) {
                    Object letterObj = item.get("letter");
                    Object minObj = item.containsKey("min_percent") ? item.get("min_percent")
                            : item.containsKey("minPercent") ? item.get("minPercent") : item.get("min");
                    if (letterObj != null && minObj != null) {
                        String letter = letterObj.toString().trim();
                        if (!letter.isEmpty()) {
                            bands.add(new GradeBand(letter, new BigDecimal(minObj.toString().trim())));
                        }
                    }
                }
                return bands.isEmpty() ? MICHIGAN_DEFAULT : new GradingScale(bands);
            } catch (RuntimeException malformed) {
                return MICHIGAN_DEFAULT;
            }
        }

        public String letterFor(BigDecimal percentage) {
            if (percentage == null) {
                return null;
            }
            for (GradeBand band : bands) {
                if (percentage.compareTo(band.minPercent()) >= 0) {
                    return band.letter();
                }
            }
            return bands.isEmpty() ? null : bands.getLast().letter();
        }
    }

    /** Per-section assignment category specification. */
    public record CategorySpec(Long id, String name, BigDecimal weightPercent, int dropLowest) {
        public CategorySpec {
            Objects.requireNonNull(name, "name");
            weightPercent = weightPercent == null ? BigDecimal.ZERO : weightPercent;
            if (weightPercent.compareTo(BigDecimal.ZERO) < 0) {
                throw new IllegalArgumentException("weightPercent must be non-negative");
            }
            if (dropLowest < 0) {
                throw new IllegalArgumentException("dropLowest must be non-negative");
            }
        }
    }

    /** A published gradebook assignment and the student's actual stored score (if any). */
    public record AssignmentEntry(
            long assignmentId,
            Long categoryId,
            String categoryName,
            String title,
            LocalDate dueDate,
            BigDecimal pointsPossible,
            boolean countsInGrade,
            boolean extraCredit,
            BigDecimal actualScore,
            String statusCode) {
        public AssignmentEntry {
            Objects.requireNonNull(title, "title");
            pointsPossible = pointsPossible == null ? ZERO : pointsPossible.setScale(2, RoundingMode.HALF_UP);
            if (pointsPossible.compareTo(BigDecimal.ZERO) < 0) {
                throw new IllegalArgumentException("pointsPossible must be non-negative");
            }
            actualScore = actualScore == null ? null : actualScore.setScale(2, RoundingMode.HALF_UP);
            statusCode = statusCode == null || statusCode.isBlank() ? "scored" : statusCode.trim();
        }
    }

    /** Category-level result under current or projected scores. */
    public record CategoryProjection(
            Long categoryId,
            String name,
            BigDecimal weightPercent,
            BigDecimal pointsEarned,
            BigDecimal pointsPossible,
            BigDecimal percentage,
            int gradedCount,
            int droppedCount) {}

    /** Assignment-level view in a What-If projection. */
    public record AssignmentProjection(
            AssignmentEntry assignment,
            BigDecimal effectiveScore,
            String effectiveStatus,
            boolean hypothetical,
            boolean dropped) {}

    /** Overall grade summary (exact {@link BigDecimal} scale 2, {@link RoundingMode#HALF_UP}). */
    public record GradeSummary(
            BigDecimal percentage,
            String letterGrade,
            BigDecimal pointsEarned,
            BigDecimal pointsPossible,
            int countableAssignments,
            int missingCount,
            List<CategoryProjection> categories) {
        public GradeSummary {
            categories = List.copyOf(Objects.requireNonNull(categories, "categories"));
        }
    }

    /** Side-by-side comparison of current published grade vs hypothetical What-If projection. */
    public record ProjectionResult(
            GradeSummary current,
            GradeSummary projected,
            BigDecimal deltaPercentage,
            List<AssignmentProjection> assignments) {
        public ProjectionResult {
            Objects.requireNonNull(current, "current");
            Objects.requireNonNull(projected, "projected");
            assignments = List.copyOf(Objects.requireNonNull(assignments, "assignments"));
        }

        public boolean hasHypotheticalOverrides() {
            return assignments.stream().anyMatch(AssignmentProjection::hypothetical);
        }
    }

    /**
     * Parses one viewer-typed hypothetical score. Rejects, before any {@link BigDecimal} arithmetic, strings that
     * are too long, use scientific notation ({@code 1e-100000000} would make {@code setScale} allocate or spin for
     * ages), or carry more than {@value #MAX_HYPOTHETICAL_SCALE} decimals or {@value #MAX_HYPOTHETICAL_PRECISION}
     * significant digits.
     *
     * @throws IllegalArgumentException with a fixed, safe-to-display message
     */
    public static BigDecimal parseHypotheticalScore(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            throw new IllegalArgumentException("Enter valid decimal point values (for example 88 or 92.5).");
        }
        if (value.length() > MAX_HYPOTHETICAL_INPUT_CHARS
                || value.indexOf('e') >= 0
                || value.indexOf('E') >= 0) {
            throw new IllegalArgumentException("Enter valid decimal point values (for example 88 or 92.5).");
        }
        BigDecimal parsed;
        try {
            parsed = new BigDecimal(value);
        } catch (NumberFormatException badNumber) {
            throw new IllegalArgumentException("Enter valid decimal point values (for example 88 or 92.5).");
        }
        requireBoundedMagnitude(parsed);
        return parsed;
    }

    private static void requireBoundedMagnitude(BigDecimal value) {
        // scale() and precision() are O(1) for the ranges tested here; they run before any compareTo/setScale.
        if (value.scale() > MAX_HYPOTHETICAL_SCALE
                || value.precision() > MAX_HYPOTHETICAL_PRECISION
                || (long) value.precision() - (long) value.scale() > MAX_HYPOTHETICAL_PRECISION) {
            throw new IllegalArgumentException(
                    "Hypothetical scores may have at most " + MAX_HYPOTHETICAL_SCALE + " decimal places.");
        }
    }

    public ProjectionResult project(
            List<CategorySpec> categories,
            List<AssignmentEntry> publishedAssignments,
            Map<Long, BigDecimal> hypotheticalScores) {
        return project(categories, publishedAssignments, hypotheticalScores, GradingScale.michiganDefault());
    }

    /**
     * Computes current and hypothetical projected grades strictly in memory using exact {@link BigDecimal} math.
     *
     * @throws IllegalArgumentException if any hypothetical score is negative or unreasonably large
     */
    public ProjectionResult project(
            List<CategorySpec> categories,
            List<AssignmentEntry> publishedAssignments,
            Map<Long, BigDecimal> hypotheticalScores,
            GradingScale scale) {
        List<CategorySpec> safeCategories = categories == null ? List.of() : List.copyOf(categories);
        List<AssignmentEntry> safeAssignments = publishedAssignments == null ? List.of() : List.copyOf(publishedAssignments);
        GradingScale effectiveScale = scale == null ? GradingScale.michiganDefault() : scale;
        Map<Long, BigDecimal> sanitizedOverrides = sanitizeOverrides(safeAssignments, hypotheticalScores);

        Computed baseline = computeSingle(safeCategories, safeAssignments, Map.of(), effectiveScale);
        Computed whatIf = sanitizedOverrides.isEmpty()
                ? baseline
                : computeSingle(safeCategories, safeAssignments, sanitizedOverrides, effectiveScale);

        BigDecimal delta = null;
        if (baseline.summary().percentage() != null && whatIf.summary().percentage() != null) {
            delta = whatIf.summary().percentage()
                    .subtract(baseline.summary().percentage())
                    .setScale(2, RoundingMode.HALF_UP);
        }

        return new ProjectionResult(baseline.summary(), whatIf.summary(), delta, whatIf.assignments());
    }

    private static Map<Long, BigDecimal> sanitizeOverrides(
            List<AssignmentEntry> publishedAssignments,
            Map<Long, BigDecimal> hypotheticalScores) {
        if (hypotheticalScores == null || hypotheticalScores.isEmpty()) {
            return Map.of();
        }
        Map<Long, AssignmentEntry> byId = new LinkedHashMap<>();
        for (AssignmentEntry entry : publishedAssignments) {
            byId.put(entry.assignmentId(), entry);
        }
        if (hypotheticalScores.size() > MAX_HYPOTHETICAL_ENTRIES) {
            throw new IllegalArgumentException(
                    "Too many hypothetical scores; submit at most " + MAX_HYPOTHETICAL_ENTRIES + ".");
        }
        Map<Long, BigDecimal> clean = new LinkedHashMap<>();
        for (Map.Entry<Long, BigDecimal> entry : hypotheticalScores.entrySet()) {
            Long id = entry.getKey();
            BigDecimal raw = entry.getValue();
            if (id == null || raw == null) {
                continue;
            }
            AssignmentEntry target = byId.get(id);
            if (target == null) {
                // Unknown or unpublished assignment IDs are ignored so callers cannot probe draft items.
                continue;
            }
            requireBoundedMagnitude(raw);
            if (raw.compareTo(BigDecimal.ZERO) < 0) {
                throw new IllegalArgumentException("Hypothetical score cannot be negative.");
            }
            BigDecimal cap = target.pointsPossible().compareTo(BigDecimal.ZERO) > 0
                    ? target.pointsPossible().multiply(MAX_HYPOTHETICAL_MULTIPLIER).max(MAX_ABSOLUTE_HYPOTHETICAL)
                    : MAX_ABSOLUTE_HYPOTHETICAL;
            if (raw.compareTo(cap) > 0) {
                throw new IllegalArgumentException("Hypothetical score exceeds maximum allowed points.");
            }
            clean.put(id, raw.setScale(2, RoundingMode.HALF_UP));
        }
        return Map.copyOf(clean);
    }

    private record Computed(GradeSummary summary, List<AssignmentProjection> assignments) {}

    private record EvaluatedItem(
            AssignmentEntry entry,
            BigDecimal earned,
            BigDecimal possible,
            String effectiveStatus,
            boolean hypothetical,
            boolean countable,
            boolean missing) {}

    private static Computed computeSingle(
            List<CategorySpec> categories,
            List<AssignmentEntry> assignments,
            Map<Long, BigDecimal> overrides,
            GradingScale scale) {
        boolean weightedMode = categories.stream()
                .anyMatch(c -> c.weightPercent().compareTo(BigDecimal.ZERO) > 0);
        Map<Long, CategorySpec> categoryById = new LinkedHashMap<>();
        Set<Long> weightedCategoryIds = new HashSet<>();
        for (CategorySpec cat : categories) {
            categoryById.put(cat.id(), cat);
            if (weightedMode && cat.weightPercent().compareTo(BigDecimal.ZERO) > 0) {
                weightedCategoryIds.add(cat.id());
            }
        }

        List<EvaluatedItem> evaluated = new ArrayList<>(assignments.size());
        Map<Long, List<EvaluatedItem>> byCategory = new LinkedHashMap<>();
        for (CategorySpec cat : categories) {
            byCategory.put(cat.id(), new ArrayList<>());
        }

        for (AssignmentEntry item : assignments) {
            BigDecimal override = overrides.get(item.assignmentId());
            boolean isHypothetical = override != null;
            String status = isHypothetical ? "scored" : item.statusCode();
            BigDecimal score = isHypothetical ? override : item.actualScore();

            boolean categoryCounts = !weightedMode || weightedCategoryIds.contains(item.categoryId());
            boolean counts = item.countsInGrade() && categoryCounts;

            if (!counts || "exempt".equalsIgnoreCase(status)) {
                evaluated.add(new EvaluatedItem(item, score, ZERO, status, isHypothetical, false, false));
                continue;
            }

            BigDecimal possible = item.extraCredit() ? ZERO : item.pointsPossible();
            if (!item.extraCredit() && possible.compareTo(BigDecimal.ZERO) <= 0) {
                evaluated.add(new EvaluatedItem(item, score, ZERO, status, isHypothetical, false, false));
                continue;
            }

            boolean isMissing = !isHypothetical && "missing".equalsIgnoreCase(status);
            BigDecimal earned;
            if (isMissing) {
                earned = ZERO;
            } else if (score != null) {
                earned = score.max(ZERO);
            } else {
                evaluated.add(new EvaluatedItem(item, null, ZERO, status, false, false, false));
                continue;
            }

            EvaluatedItem ev = new EvaluatedItem(item, earned, possible, status, isHypothetical, true, isMissing);
            evaluated.add(ev);
            byCategory.computeIfAbsent(item.categoryId(), k -> new ArrayList<>()).add(ev);
        }

        Set<Long> droppedIds = new HashSet<>();
        for (CategorySpec cat : categories) {
            if (cat.dropLowest() <= 0) {
                continue;
            }
            List<EvaluatedItem> droppable = byCategory.getOrDefault(cat.id(), List.of()).stream()
                    .filter(ev -> ev.countable() && !ev.entry().extraCredit() && ev.possible().compareTo(BigDecimal.ZERO) > 0)
                    .sorted(Comparator
                            .comparing((EvaluatedItem ev) -> ev.earned().divide(ev.possible(), 10, RoundingMode.HALF_UP))
                            .thenComparing(ev -> ev.possible(), Comparator.reverseOrder())
                            .thenComparing(ev -> ev.entry().assignmentId()))
                    .toList();
            int toDrop = Math.min(cat.dropLowest(), Math.max(0, droppable.size() - 1));
            for (int i = 0; i < toDrop; i++) {
                droppedIds.add(droppable.get(i).entry().assignmentId());
            }
        }

        List<CategoryProjection> categoryProjections = new ArrayList<>();
        BigDecimal weightedNumerator = BigDecimal.ZERO;
        BigDecimal activeWeightSum = BigDecimal.ZERO;

        for (CategorySpec cat : categories) {
            List<EvaluatedItem> itemsInCat = byCategory.getOrDefault(cat.id(), List.of());
            BigDecimal catEarned = ZERO;
            BigDecimal catPossible = ZERO;
            int keptCount = 0;
            int droppedCount = 0;
            for (EvaluatedItem ev : itemsInCat) {
                if (!ev.countable()) {
                    continue;
                }
                if (droppedIds.contains(ev.entry().assignmentId())) {
                    droppedCount++;
                    continue;
                }
                catEarned = catEarned.add(ev.earned());
                catPossible = catPossible.add(ev.possible());
                keptCount++;
            }
            BigDecimal catPct = null;
            if (catPossible.compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal exactCatPct = catEarned.multiply(HUNDRED).divide(catPossible, 6, RoundingMode.HALF_UP);
                catPct = exactCatPct.setScale(2, RoundingMode.HALF_UP);
                if (weightedMode && cat.weightPercent().compareTo(BigDecimal.ZERO) > 0) {
                    weightedNumerator = weightedNumerator.add(exactCatPct.multiply(cat.weightPercent()));
                    activeWeightSum = activeWeightSum.add(cat.weightPercent());
                }
            }
            categoryProjections.add(new CategoryProjection(
                    cat.id(),
                    cat.name(),
                    cat.weightPercent().setScale(2, RoundingMode.HALF_UP),
                    catEarned.setScale(2, RoundingMode.HALF_UP),
                    catPossible.setScale(2, RoundingMode.HALF_UP),
                    catPct,
                    keptCount,
                    droppedCount));
        }

        if (byCategory.containsKey(null) && !categoryById.containsKey(null)) {
            List<EvaluatedItem> uncatItems = byCategory.get(null);
            BigDecimal uncatEarned = ZERO;
            BigDecimal uncatPossible = ZERO;
            int uncatCount = 0;
            for (EvaluatedItem ev : uncatItems) {
                if (ev.countable()) {
                    uncatEarned = uncatEarned.add(ev.earned());
                    uncatPossible = uncatPossible.add(ev.possible());
                    uncatCount++;
                }
            }
            if (uncatCount > 0) {
                BigDecimal uncatPct = uncatPossible.compareTo(BigDecimal.ZERO) > 0
                        ? uncatEarned.multiply(HUNDRED).divide(uncatPossible, 2, RoundingMode.HALF_UP)
                        : null;
                categoryProjections.add(new CategoryProjection(
                        null, "Uncategorized", ZERO,
                        uncatEarned.setScale(2, RoundingMode.HALF_UP),
                        uncatPossible.setScale(2, RoundingMode.HALF_UP),
                        uncatPct, uncatCount, 0));
            }
        }

        BigDecimal totalEarned = ZERO;
        BigDecimal totalPossible = ZERO;
        int countableCount = 0;
        int missingCount = 0;
        List<AssignmentProjection> assignmentProjections = new ArrayList<>(evaluated.size());

        for (EvaluatedItem ev : evaluated) {
            boolean isDropped = droppedIds.contains(ev.entry().assignmentId());
            if (ev.countable() && !isDropped) {
                totalEarned = totalEarned.add(ev.earned());
                totalPossible = totalPossible.add(ev.possible());
                countableCount++;
                if (ev.missing()) {
                    missingCount++;
                }
            }
            assignmentProjections.add(new AssignmentProjection(
                    ev.entry(),
                    ev.earned(),
                    ev.effectiveStatus(),
                    ev.hypothetical(),
                    isDropped));
        }

        BigDecimal overallPercent = null;
        if (weightedMode) {
            if (activeWeightSum.compareTo(BigDecimal.ZERO) > 0) {
                overallPercent = weightedNumerator.divide(activeWeightSum, 2, RoundingMode.HALF_UP);
            }
        } else if (totalPossible.compareTo(BigDecimal.ZERO) > 0) {
            overallPercent = totalEarned.multiply(HUNDRED).divide(totalPossible, 2, RoundingMode.HALF_UP);
        }

        String letter = scale.letterFor(overallPercent);
        GradeSummary summary = new GradeSummary(
                overallPercent,
                letter,
                totalEarned.setScale(2, RoundingMode.HALF_UP),
                totalPossible.setScale(2, RoundingMode.HALF_UP),
                countableCount,
                missingCount,
                categoryProjections);
        return new Computed(summary, assignmentProjections);
    }
}
