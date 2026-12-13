package org.hydrogen.state.mi.grading;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.hydrogen.spi.grading.TranscriptEntry;

/**
 * District retake credit de-duplication and GPA retake policy ({@code keep_both_single_credit}, {@code replace_grade},
 * {@code average}; anything else behaves as {@code keep_both_single_credit}) across one student's transcript rows.
 * Port of {@code Grading::ApplyRetakePolicy} (l24-sis). Pure: returns new rows in the input order.
 */
public final class RetakePolicy {

    private static final BigDecimal ZERO = new BigDecimal("0.00");

    private RetakePolicy() {}

    /** @param courseDefaultCredits catalog default credits by course code (codes are matched trimmed and upper-cased) */
    public static List<TranscriptEntry> apply(List<TranscriptEntry> entries, String policy,
                                              Map<String, BigDecimal> courseDefaultCredits) {
        if (entries.isEmpty()) {
            return List.of();
        }
        Map<Long, Desired> desired = new LinkedHashMap<>();
        for (TranscriptEntry e : entries) {
            desired.put(e.id(), new Desired(false, false, e.countsInGpa() ? e.creditsAttempted() : ZERO));
        }

        Map<String, List<TranscriptEntry>> groups = new LinkedHashMap<>();
        for (TranscriptEntry e : entries) {
            String code = normaliseCode(e.courseCode());
            if (e.highSchoolCredit() && code != null) {
                groups.computeIfAbsent(code, k -> new ArrayList<>()).add(e);
            }
        }
        Map<String, BigDecimal> defaults = normalisedDefaults(courseDefaultCredits);

        for (Map.Entry<String, List<TranscriptEntry>> group : groups.entrySet()) {
            BigDecimal max = maxCourseCredits(defaults.get(group.getKey()), group.getValue());
            deduplicateCredit(group.getValue(), max, desired);
            applyGpaPolicy(group.getValue(), max, policy, desired);
        }

        List<TranscriptEntry> result = new ArrayList<>();
        for (TranscriptEntry e : entries) {
            Desired d = desired.get(e.id());
            result.add(e.withRetake(d.excludedFromCredit, d.excludedFromGpa, d.gpaCredits.setScale(2, RoundingMode.HALF_UP)));
        }
        return List.copyOf(result);
    }

    private static final class Desired {
        boolean excludedFromCredit;
        boolean excludedFromGpa;
        BigDecimal gpaCredits;

        Desired(boolean excludedFromCredit, boolean excludedFromGpa, BigDecimal gpaCredits) {
            this.excludedFromCredit = excludedFromCredit;
            this.excludedFromGpa = excludedFromGpa;
            this.gpaCredits = gpaCredits;
        }
    }

    private static String normaliseCode(String code) {
        if (code == null) {
            return null;
        }
        String normalised = code.strip().toUpperCase(Locale.ROOT);
        return normalised.isEmpty() ? null : normalised;
    }

    private static Map<String, BigDecimal> normalisedDefaults(Map<String, BigDecimal> raw) {
        Map<String, BigDecimal> out = new HashMap<>();
        if (raw == null) {
            return out;
        }
        raw.forEach((code, credits) -> {
            String key = normaliseCode(code);
            if (key != null && credits != null && credits.signum() > 0) {
                out.merge(key, credits, BigDecimal::max);
            }
        });
        return out;
    }

    private static BigDecimal maxCourseCredits(BigDecimal fromCourse, List<TranscriptEntry> group) {
        if (fromCourse != null && fromCourse.signum() > 0) {
            return fromCourse;
        }
        return group.stream().map(TranscriptEntry::creditsAttempted).max(Comparator.naturalOrder()).orElse(ZERO);
    }

    private static void deduplicateCredit(List<TranscriptEntry> group, BigDecimal max, Map<Long, Desired> desired) {
        List<TranscriptEntry> passing = group.stream().filter(e -> e.creditsEarned().signum() > 0).toList();
        BigDecimal kept = ZERO;
        for (TranscriptEntry e : rank(passing)) {
            if (kept.add(e.creditsEarned()).compareTo(max) <= 0) {
                kept = kept.add(e.creditsEarned());
                desired.get(e.id()).excludedFromCredit = false;
            } else {
                desired.get(e.id()).excludedFromCredit = true;
            }
        }
    }

    private static void applyGpaPolicy(List<TranscriptEntry> group, BigDecimal max, String policy,
                                       Map<Long, Desired> desired) {
        List<TranscriptEntry> gpaEntries = group.stream()
                .filter(e -> e.countsInGpa() && e.creditsAttempted().signum() > 0).toList();
        if (gpaEntries.size() <= 1) {
            return;
        }
        BigDecimal totalAttempted = gpaEntries.stream().map(TranscriptEntry::creditsAttempted)
                .reduce(ZERO, BigDecimal::add);
        if (totalAttempted.compareTo(max) <= 0) {
            return;
        }
        String normalisedPolicy = policy == null ? "" : policy;
        switch (normalisedPolicy) {
            case "replace_grade" -> replaceGrade(gpaEntries, max, desired);
            case "average" -> average(gpaEntries, max, totalAttempted, desired);
            default -> gpaEntries.forEach(e -> {
                desired.get(e.id()).excludedFromGpa = false;
                desired.get(e.id()).gpaCredits = e.creditsAttempted();
            });
        }
    }

    private static void replaceGrade(List<TranscriptEntry> gpaEntries, BigDecimal max, Map<Long, Desired> desired) {
        BigDecimal keptGpaCredits = ZERO;
        boolean hasPassing = gpaEntries.stream().anyMatch(e -> e.creditsEarned().signum() > 0);
        for (TranscriptEntry e : rank(gpaEntries)) {
            BigDecimal attempted = e.creditsAttempted();
            boolean failedReplaced = hasPassing && e.creditsEarned().signum() <= 0;
            Desired d = desired.get(e.id());
            if (failedReplaced || keptGpaCredits.add(attempted).compareTo(max) > 0) {
                d.excludedFromGpa = true;
                d.gpaCredits = ZERO;
            } else {
                keptGpaCredits = keptGpaCredits.add(attempted);
                d.excludedFromGpa = false;
                d.gpaCredits = attempted;
            }
        }
    }

    private static void average(List<TranscriptEntry> gpaEntries, BigDecimal max, BigDecimal totalAttempted,
                                Map<Long, Desired> desired) {
        if (totalAttempted.signum() <= 0 || max.signum() <= 0) {
            return;
        }
        BigDecimal targetWeight = max.min(totalAttempted);
        for (TranscriptEntry e : gpaEntries) {
            Desired d = desired.get(e.id());
            d.excludedFromGpa = false;
            d.gpaCredits = e.creditsAttempted().multiply(targetWeight).divide(totalAttempted, 2, RoundingMode.HALF_UP);
        }
    }

    /** Highest grade points first, then most recently recorded, then highest id. */
    private static List<TranscriptEntry> rank(List<TranscriptEntry> entries) {
        return entries.stream().sorted(
                Comparator.comparing(TranscriptEntry::gpaPoints).reversed()
                        .thenComparing((TranscriptEntry e) -> e.recordedAt() == null ? Instant.EPOCH : e.recordedAt(),
                                Comparator.reverseOrder())
                        .thenComparing(Comparator.comparingLong(TranscriptEntry::id).reversed())).toList();
    }
}
