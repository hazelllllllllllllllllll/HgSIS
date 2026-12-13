package org.hydrogen.state.mi.grading;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.hydrogen.spi.GpaWeightingPolicy;
import org.hydrogen.spi.grading.GradeBand;

/**
 * Resolves a letter/status mark against a grading scale and weight tier into credit-earning, GPA-inclusion and
 * unweighted / weighted GPA points. Port of {@code Grading::MarkResolver} (l24-sis).
 */
public final class MarkResolver {

    static final BigDecimal ZERO_GPA = new BigDecimal("0.000");
    private static final Set<String> NON_GPA_CREDIT_MARKS = Set.of("P", "CR");
    private static final Set<String> NON_GPA_NO_CREDIT_MARKS = Set.of("W", "WP", "I", "NC");
    private static final Set<String> NON_COMPLETING_RESULT_STATUSES = Set.of("incomplete", "withdrawn");

    private MarkResolver() {}

    public record ResolvedMark(String mark, boolean countsInGpa, boolean earnsCredit, BigDecimal gpaPoints,
                               BigDecimal weightedGpaPoints) {}

    /**
     * @param resultStatus {@code completed} (or blank) normally; {@code incomplete} / {@code withdrawn} override the mark
     */
    public static ResolvedMark resolve(String mark, String weightTier, String resultStatus, List<GradeBand> scale,
                                       GpaWeightingPolicy weighting) {
        String normalisedMark = mark == null ? "" : mark.strip().toUpperCase(Locale.ROOT);
        String tier = weightTier == null || weightTier.isBlank() ? "standard" : weightTier.strip();
        String status = resultStatus == null ? "" : resultStatus.strip().toLowerCase(Locale.ROOT);

        if (NON_COMPLETING_RESULT_STATUSES.contains(status)) {
            return new ResolvedMark(normalisedMark, false, false, ZERO_GPA, ZERO_GPA);
        }
        if (NON_GPA_CREDIT_MARKS.contains(normalisedMark)) {
            return new ResolvedMark(normalisedMark, false, true, ZERO_GPA, ZERO_GPA);
        }
        if (NON_GPA_NO_CREDIT_MARKS.contains(normalisedMark)) {
            return new ResolvedMark(normalisedMark, false, false, ZERO_GPA, ZERO_GPA);
        }

        GradeBand band = bandForLetter(scale, normalisedMark);
        if (band == null && normalisedMark.equals("F")) {
            band = bandForLetter(scale, "E");
        }
        if (band != null) {
            return new ResolvedMark(normalisedMark, true, band.earnsCredit(),
                    band.gpaPoints().setScale(3, RoundingMode.HALF_UP),
                    weighting.weightedPoints(band, tier).setScale(3, RoundingMode.HALF_UP));
        }
        if (normalisedMark.equals("F") || normalisedMark.equals("E")) {
            return new ResolvedMark(normalisedMark, true, false, ZERO_GPA, ZERO_GPA);
        }
        return new ResolvedMark(normalisedMark, false, false, ZERO_GPA, ZERO_GPA);
    }

    private static GradeBand bandForLetter(List<GradeBand> scale, String letter) {
        if (letter.isEmpty()) {
            return null;
        }
        return scale.stream()
                .filter(b -> b.letter().strip().toUpperCase(Locale.ROOT).equals(letter))
                .findFirst()
                .orElse(null);
    }
}
