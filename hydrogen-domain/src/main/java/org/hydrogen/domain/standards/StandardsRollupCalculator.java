package org.hydrogen.domain.standards;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.hydrogen.domain.standards.StandardsModels.Scale;
import org.hydrogen.domain.standards.StandardsModels.ScaleLevel;

/**
 * Deterministic exact-{@link BigDecimal} evidence rollup that produces a <em>suggested</em> mastery level.
 *
 * <p>Methods: {@code decaying_average} (default; the newest score carries the recent weight, e.g. 65%, and the
 * decayed average of everything before it carries the remainder), {@code most_recent_N} (mean of the latest N,
 * N = 1 or 3), {@code mode} (ties break toward the most recent), and {@code mean}. Scores that are not
 * {@code scored} (not_assessed, absent, exempt) never enter the denominator. The suggestion is never written over a
 * manual teacher override: {@link #resolveMark(String, String)} is the single place that rule lives.
 */
public final class StandardsRollupCalculator {

    private StandardsRollupCalculator() {}

    public static final String DECAYING_AVERAGE = "decaying_average";
    public static final String MOST_RECENT_3 = "most_recent_3";
    public static final String MOST_RECENT_1 = "most_recent_1";
    public static final String MODE = "mode";
    public static final String MEAN = "mean";
    public static final BigDecimal DEFAULT_RECENT_WEIGHT_PCT = new BigDecimal("65.00");

    private static final BigDecimal HUNDRED = new BigDecimal("100");

    /** One recorded evidence score. {@code id} breaks ties between scores on the same date. */
    public record EvidenceScore(long id, LocalDate date, String statusCode, BigDecimal rank) {

        boolean counts() {
            return "scored".equals(statusCode) && rank != null;
        }
    }

    /** The exact weighted value (4 decimals, HALF_UP), the scale level it rounds to, and how many scores counted. */
    public record Suggestion(BigDecimal weightedValue, String code, int countedScores) {}

    /**
     * Computes the suggested mastery level, or empty when no score counts.
     *
     * @param method one of the framework rollup methods
     * @param recentWeightPct percent weight for the newest score under {@code decaying_average} (50-95)
     * @param scale the proficiency scale whose assessed levels the weighted value is rounded to
     */
    public static Optional<Suggestion> suggest(
            List<EvidenceScore> scores, String method, BigDecimal recentWeightPct, Scale scale) {
        List<EvidenceScore> ordered = new ArrayList<>(scores == null ? List.of() : scores);
        ordered.removeIf(s -> !s.counts());
        if (ordered.isEmpty()) {
            return Optional.empty();
        }
        ordered.sort(Comparator.comparing(EvidenceScore::date, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparingLong(EvidenceScore::id));
        List<BigDecimal> ranks = ordered.stream().map(EvidenceScore::rank).toList();

        String m = method == null ? DECAYING_AVERAGE : method.strip().toLowerCase();
        BigDecimal weighted;
        if (m.startsWith("most_recent_")) {
            int n = parseRecentCount(m);
            List<BigDecimal> tail = ranks.subList(Math.max(0, ranks.size() - n), ranks.size());
            weighted = mean(tail);
        } else if (MODE.equals(m)) {
            weighted = mode(ranks);
        } else if (MEAN.equals(m)) {
            weighted = mean(ranks);
        } else {
            weighted = decaying(ranks, recentWeightPct == null ? DEFAULT_RECENT_WEIGHT_PCT : recentWeightPct);
        }
        final BigDecimal exact = weighted.setScale(4, RoundingMode.HALF_UP);
        return nearestLevel(exact, scale).map(l -> new Suggestion(exact, l.code(), ranks.size()));
    }

    /**
     * Resolves the mark to store: a manual teacher mark always wins; a suggestion only fills when there is no
     * manual mark. Returns {@code null} when there is neither.
     */
    public static String resolveMark(String manualCode, String suggestedCode) {
        if (manualCode != null && !manualCode.isBlank()) {
            return manualCode;
        }
        return suggestedCode == null || suggestedCode.isBlank() ? null : suggestedCode;
    }

    // ---- Methods -----------------------------------------------------------------------------------------

    private static BigDecimal decaying(List<BigDecimal> ranks, BigDecimal recentPct) {
        BigDecimal w = recentPct.divide(HUNDRED);
        BigDecimal rest = BigDecimal.ONE.subtract(w);
        BigDecimal value = ranks.get(0);
        for (int i = 1; i < ranks.size(); i++) {
            value = w.multiply(ranks.get(i)).add(rest.multiply(value));
        }
        return value;
    }

    private static BigDecimal mean(List<BigDecimal> ranks) {
        BigDecimal sum = BigDecimal.ZERO;
        for (BigDecimal r : ranks) {
            sum = sum.add(r);
        }
        return sum.divide(BigDecimal.valueOf(ranks.size()), 4, RoundingMode.HALF_UP);
    }

    private static BigDecimal mode(List<BigDecimal> ranks) {
        Map<BigDecimal, int[]> stats = new LinkedHashMap<>();
        for (int i = 0; i < ranks.size(); i++) {
            BigDecimal key = ranks.get(i).stripTrailingZeros();
            int[] s = stats.computeIfAbsent(key, k -> new int[2]);
            s[0]++;
            s[1] = i;
        }
        BigDecimal best = null;
        int[] bestStats = null;
        for (Map.Entry<BigDecimal, int[]> e : stats.entrySet()) {
            int[] s = e.getValue();
            if (bestStats == null || s[0] > bestStats[0] || (s[0] == bestStats[0] && s[1] > bestStats[1])) {
                best = e.getKey();
                bestStats = s;
            }
        }
        return best;
    }

    private static int parseRecentCount(String method) {
        try {
            int n = Integer.parseInt(method.substring("most_recent_".length()));
            return Math.max(1, n);
        } catch (NumberFormatException e) {
            return 3;
        }
    }

    /** Nearest assessed level to {@code value}; an exact tie rounds up (HALF_UP). */
    private static Optional<ScaleLevel> nearestLevel(BigDecimal value, Scale scale) {
        ScaleLevel best = null;
        BigDecimal bestDistance = null;
        for (ScaleLevel level : scale.assessedLevels()) {
            BigDecimal distance = level.rank().subtract(value).abs();
            if (best == null
                    || distance.compareTo(bestDistance) < 0
                    || (distance.compareTo(bestDistance) == 0 && level.rank().compareTo(best.rank()) > 0)) {
                best = level;
                bestDistance = distance;
            }
        }
        return Optional.ofNullable(best);
    }
}
