package org.hydrogen.cli;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.spi.GpaWeightingPolicy;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.grading.GradeBand;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.grading.TranscriptEntry;
import org.hydrogen.state.mi.grading.DefaultGpaWeightingPolicy;
import org.hydrogen.state.mi.grading.GpaCalculator;
import org.hydrogen.state.mi.grading.MarkResolver;
import org.hydrogen.state.mi.grading.RetakePolicy;

/**
 * Runs offline {@link BigDecimal} GPA calculation, optional retake-policy normalization, and the state pack's
 * {@link org.hydrogen.spi.GraduationAuditor} (e.g. 8-area Michigan Merit Curriculum) over a JSON transcript payload.
 */
final class TranscriptSimulator {

    private static final BigDecimal ZERO_CREDITS = new BigDecimal("0.00");
    private static final BigDecimal MAX_CREDITS = new BigDecimal("100");
    private static final BigDecimal MAX_GPA_POINTS = new BigDecimal("10");
    private static final int MAX_EXPONENT_SCALE = 20;
    private static final Set<String> SUPPORTED_POLICIES =
            Set.of("keep_both_single_credit", "replace_grade", "average");
    private static final Instant DEFAULT_RECORDED_AT = Instant.parse("2026-01-01T00:00:00Z");
    private static final GpaWeightingPolicy DEFAULT_WEIGHTING = new DefaultGpaWeightingPolicy();

    /** Default 12-band 4.000/4.500/5.000 scale matching {@code conformance/vectors/gpa-mmc.json}. */
    private static final List<GradeBand> DEFAULT_SCALE = List.of(
            band("A", "93.00", "4.000", "4.500", "5.000", true),
            band("A-", "90.00", "3.700", "4.200", "4.700", true),
            band("B+", "87.00", "3.300", "3.800", "4.300", true),
            band("B", "83.00", "3.000", "3.500", "4.000", true),
            band("B-", "80.00", "2.700", "3.200", "3.700", true),
            band("C+", "77.00", "2.300", "2.800", "3.300", true),
            band("C", "73.00", "2.000", "2.500", "3.000", true),
            band("C-", "70.00", "1.700", "2.200", "2.700", true),
            band("D+", "67.00", "1.300", "1.800", "2.300", true),
            band("D", "63.00", "1.000", "1.500", "2.000", true),
            band("D-", "60.00", "0.700", "1.200", "1.700", true),
            band("E", "0.00", "0.000", "0.000", "0.000", false));

    private TranscriptSimulator() {}

    record TranscriptFileInput(
            List<GradeBand> scale,
            String policy,
            Map<String, BigDecimal> courseDefaults,
            List<GraduationAuditInput.Requirement> requirements,
            List<GraduationAuditInput.CurriculumOverride> overrides,
            String gradeLevel,
            List<EntrySeed> entries) {}

    record EntrySeed(
            long id,
            String courseCode,
            String courseTitle,
            String mark,
            String gpaWeightTier,
            String resultStatus,
            Boolean highSchoolCredit,
            String mmcRequirementArea,
            BigDecimal creditsAttempted,
            BigDecimal creditsEarned,
            Boolean countsInGpa,
            BigDecimal gpaCredits,
            BigDecimal gpaPoints,
            BigDecimal weightedGpaPoints,
            Boolean retakeExcludedFromCredit,
            Boolean retakeExcludedFromGpa,
            Instant recordedAt) {}

    record AreaDeficit(
            String area,
            String label,
            BigDecimal earned,
            BigDecimal required,
            BigDecimal remaining) {}

    record SimulationReport(
            String state,
            int year,
            GpaCalculator.GpaSummary gpa,
            GraduationAudit graduationAudit,
            List<AreaDeficit> areaDeficits) {}

    static SimulationReport simulate(StateCompliancePack pack, TranscriptFileInput raw) {
        if (raw == null || raw.entries() == null) {
            throw new CliArgs.UsageException("Transcript input JSON must define an 'entries' array.");
        }
        List<GradeBand> scale = raw.scale() != null && !raw.scale().isEmpty() ? raw.scale() : DEFAULT_SCALE;
        for (GradeBand band : scale) {
            if (band == null) {
                throw new CliArgs.UsageException("Transcript 'scale' array must not contain null elements.");
            }
        }

        List<TranscriptEntry> entries = new ArrayList<>(raw.entries().size());
        for (EntrySeed seed : raw.entries()) {
            if (seed == null) {
                throw new CliArgs.UsageException("Transcript 'entries' array must not contain null elements.");
            }
            entries.add(toTranscriptEntry(seed, scale));
        }
        if (raw.policy() != null && !raw.policy().isBlank()) {
            String normalizedPolicy = raw.policy().strip();
            if (!SUPPORTED_POLICIES.contains(normalizedPolicy)) {
                throw new CliArgs.UsageException(
                        "Unknown retake policy '" + raw.policy()
                                + "'; expected one of: keep_both_single_credit, replace_grade, average.");
            }
            entries = RetakePolicy.apply(entries, normalizedPolicy, raw.courseDefaults());
        }

        GpaCalculator.GpaSummary gpa = GpaCalculator.summarize(entries);
        List<GraduationAuditInput.Requirement> requirements =
                raw.requirements() == null ? List.of() : raw.requirements();
        List<GraduationAuditInput.CurriculumOverride> overrides =
                raw.overrides() == null ? List.of() : raw.overrides();

        GraduationAudit audit = pack.graduationAuditor().audit(
                new GraduationAuditInput(requirements, entries, overrides, raw.gradeLevel()));

        List<AreaDeficit> deficits = audit.areas().stream()
                .filter(a -> !a.met())
                .map(a -> new AreaDeficit(a.area(), a.label(), a.earned(), a.required(), a.remaining()))
                .toList();

        return new SimulationReport(pack.stateCode(), pack.schoolYearStart(), gpa, audit, deficits);
    }

    private static TranscriptEntry toTranscriptEntry(EntrySeed seed, List<GradeBand> scale) {
        if (seed.creditsAttempted() == null) {
            throw new CliArgs.UsageException("Transcript entry " + seed.id() + " is missing 'creditsAttempted'.");
        }
        BigDecimal attempted = validateBoundedDecimal(seed.creditsAttempted(), "creditsAttempted", MAX_CREDITS, 2);
        boolean hsCredit = seed.highSchoolCredit() == null || seed.highSchoolCredit();
        String tier = seed.gpaWeightTier() == null || seed.gpaWeightTier().isBlank()
                ? "standard"
                : seed.gpaWeightTier().strip();
        Instant recordedAt = seed.recordedAt() == null ? DEFAULT_RECORDED_AT : seed.recordedAt();
        boolean excludedCredit = Boolean.TRUE.equals(seed.retakeExcludedFromCredit());
        boolean excludedGpa = Boolean.TRUE.equals(seed.retakeExcludedFromGpa());

        // Support already-resolved TranscriptEntry rows as well as mark-seeded rows.
        if (seed.creditsEarned() != null
                && seed.countsInGpa() != null
                && seed.gpaPoints() != null
                && seed.weightedGpaPoints() != null) {
            BigDecimal earned = validateBoundedDecimal(seed.creditsEarned(), "creditsEarned", MAX_CREDITS, 2);
            BigDecimal gpaCredits = seed.gpaCredits() != null
                    ? validateBoundedDecimal(seed.gpaCredits(), "gpaCredits", MAX_CREDITS, 2)
                    : (seed.countsInGpa() ? attempted : ZERO_CREDITS);
            BigDecimal gpaPoints = validateBoundedDecimal(seed.gpaPoints(), "gpaPoints", MAX_GPA_POINTS, 3);
            BigDecimal weightedPoints =
                    validateBoundedDecimal(seed.weightedGpaPoints(), "weightedGpaPoints", MAX_GPA_POINTS, 3);
            return new TranscriptEntry(
                    seed.id(),
                    seed.courseCode(),
                    seed.courseTitle(),
                    seed.mark(),
                    tier,
                    hsCredit,
                    seed.mmcRequirementArea(),
                    attempted,
                    earned,
                    seed.countsInGpa(),
                    gpaCredits,
                    gpaPoints,
                    weightedPoints,
                    excludedCredit,
                    excludedGpa,
                    recordedAt);
        }

        String status = seed.resultStatus() == null || seed.resultStatus().isBlank()
                ? "completed"
                : seed.resultStatus();
        MarkResolver.ResolvedMark resolved = MarkResolver.resolve(
                seed.mark(), tier, status, scale, DEFAULT_WEIGHTING);

        return new TranscriptEntry(
                seed.id(),
                seed.courseCode(),
                seed.courseTitle(),
                resolved.mark(),
                tier,
                hsCredit,
                seed.mmcRequirementArea(),
                attempted,
                resolved.earnsCredit() ? attempted : ZERO_CREDITS,
                resolved.countsInGpa(),
                resolved.countsInGpa() ? attempted : ZERO_CREDITS,
                resolved.gpaPoints(),
                resolved.weightedGpaPoints(),
                excludedCredit,
                excludedGpa,
                recordedAt);
    }

    private static BigDecimal validateBoundedDecimal(BigDecimal value, String field, BigDecimal max, int targetScale) {
        if (Math.abs(value.scale()) > MAX_EXPONENT_SCALE
                || value.signum() < 0
                || value.compareTo(max) > 0) {
            throw new CliArgs.UsageException(
                    "Field '" + field + "' must be between 0 and " + max + " (got " + value + ").");
        }
        return value.setScale(targetScale, RoundingMode.HALF_UP);
    }

    private static GradeBand band(
            String letter, String minPct, String gpa, String honors, String ap, boolean earnsCredit) {
        return new GradeBand(
                letter,
                new BigDecimal(minPct),
                new BigDecimal(gpa),
                new BigDecimal(honors),
                new BigDecimal(ap),
                earnsCredit);
    }
}
