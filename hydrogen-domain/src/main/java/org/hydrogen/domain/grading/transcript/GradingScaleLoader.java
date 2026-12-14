package org.hydrogen.domain.grading.transcript;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.spi.GpaWeightingPolicy;
import org.hydrogen.spi.grading.GradeBand;
import org.hydrogen.state.mi.grading.DefaultGpaWeightingPolicy;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Loads district/school grading scales from {@code dbo.grading_scales} (falling back to the standard
 * Michigan 12-band 4.0/4.5/5.0 scale) and maps between database {@code course_level} / {@code gpa_weight_tier}
 * values and {@link DefaultGpaWeightingPolicy}.
 */
public final class GradingScaleLoader {

    public static final GpaWeightingPolicy WEIGHTING = new DefaultGpaWeightingPolicy();

    public static final Set<String> VALID_COURSE_LEVELS = Set.of(
            "regular", "honors", "ap", "ib", "dual_enrollment", "credit_recovery");

    public static final Set<String> VALID_MMC_AREAS = Set.of(
            "ela", "math", "science", "social_studies", "world_language", "vp_arts", "pe_health", "elective");

    /**
     * Non-GPA and failing marks accepted on a transcript besides the bands of the active scale
     * (pass, credit, withdrawn, withdrawn-passing, incomplete, no credit, and the two failing spellings).
     */
    public static final Set<String> SPECIAL_MARKS = Set.of("P", "CR", "W", "WP", "I", "NC", "F", "E");

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final List<GradeBand> DEFAULT_MICHIGAN_SCALE = List.of(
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

    private GradingScaleLoader() {}

    public static List<GradeBand> defaultMichiganScale() {
        return DEFAULT_MICHIGAN_SCALE;
    }

    /** Whether {@code letter} is a band of {@code scale} or one of {@link #SPECIAL_MARKS} (case-insensitive). */
    public static boolean isRecognizedMark(String letter, List<GradeBand> scale) {
        if (letter == null) {
            return false;
        }
        String normalised = letter.strip().toUpperCase(Locale.ROOT);
        if (normalised.isEmpty()) {
            return false;
        }
        return SPECIAL_MARKS.contains(normalised)
                || scale.stream().anyMatch(b -> b.letter().strip().toUpperCase(Locale.ROOT).equals(normalised));
    }

    /**
     * Resolves the active default scale for {@code schoolId} (preferring a school-specific default,
     * then district-wide default, then the statutory Michigan 12-band scale).
     */
    public static List<GradeBand> loadDefaultScale(DataSource ds, Long schoolId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        List<String> candidates = schoolId != null
                ? jdbc.sql("""
                        SELECT TOP 1 rules_json
                        FROM dbo.grading_scales
                        WHERE is_default = 1 AND (school_id = ? OR school_id IS NULL)
                        ORDER BY CASE WHEN school_id = ? THEN 0 ELSE 1 END, id ASC
                        """)
                        .params(schoolId, schoolId)
                        .query(String.class)
                        .list()
                : jdbc.sql("""
                        SELECT TOP 1 rules_json
                        FROM dbo.grading_scales
                        WHERE is_default = 1 AND school_id IS NULL
                        ORDER BY id ASC
                        """)
                        .query(String.class)
                        .list();
        if (candidates.isEmpty()) {
            return DEFAULT_MICHIGAN_SCALE;
        }
        List<GradeBand> parsed = parseRulesJson(candidates.getFirst());
        return parsed.isEmpty() ? DEFAULT_MICHIGAN_SCALE : parsed;
    }

    static List<GradeBand> parseRulesJson(String rulesJson) {
        if (rulesJson == null || rulesJson.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = JSON.readTree(rulesJson);
            if (!root.isArray() || root.isEmpty()) {
                return List.of();
            }
            List<GradeBand> out = new ArrayList<>();
            for (JsonNode node : root) {
                String letter = textField(node, "letter", "mark", "code");
                BigDecimal gpa = decimalField(node, "gpaPoints", "gpa_points");
                if (letter == null || gpa == null) {
                    continue;
                }
                BigDecimal minPct = decimalField(node, "minPercent", "min_percent");
                if (minPct == null) {
                    minPct = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
                }
                BigDecimal honors = decimalField(node, "honorsGpaPoints", "honors_gpa_points");
                if (honors == null) {
                    honors = gpa.signum() > 0 ? gpa.add(new BigDecimal("0.500")) : BigDecimal.ZERO.setScale(3, RoundingMode.HALF_UP);
                }
                BigDecimal ap = decimalField(node, "apGpaPoints", "ap_gpa_points");
                if (ap == null) {
                    ap = gpa.signum() > 0 ? gpa.add(new BigDecimal("1.000")) : BigDecimal.ZERO.setScale(3, RoundingMode.HALF_UP);
                }
                boolean earnsCredit = booleanField(node, "earnsCredit", "earns_credit", gpa.signum() > 0);
                out.add(new GradeBand(
                        letter.strip().toUpperCase(Locale.ROOT),
                        minPct.setScale(2, RoundingMode.HALF_UP),
                        gpa.setScale(3, RoundingMode.HALF_UP),
                        honors.setScale(3, RoundingMode.HALF_UP),
                        ap.setScale(3, RoundingMode.HALF_UP),
                        earnsCredit));
            }
            return List.copyOf(out);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** Maps {@code dbo.courses.gpa_weight_tier} to {@code dbo.transcript_entries.course_level}. */
    public static String courseLevelFromWeightTier(String gpaWeightTier) {
        if (gpaWeightTier == null || gpaWeightTier.isBlank()) {
            return "regular";
        }
        return switch (gpaWeightTier.strip().toLowerCase(Locale.ROOT)) {
            case "honors" -> "honors";
            case "advanced_placement", "ap", "ap_ib" -> "ap";
            case "ib" -> "ib";
            case "dual_enrollment" -> "dual_enrollment";
            case "credit_recovery" -> "credit_recovery";
            default -> "regular";
        };
    }

    /** Maps {@code dbo.transcript_entries.course_level} (or {@code gpa_weight_tier}) to {@link DefaultGpaWeightingPolicy}'s tier key. */
    public static String weightTierFromCourseLevel(String courseLevel) {
        if (courseLevel == null || courseLevel.isBlank()) {
            return "standard";
        }
        return switch (courseLevel.strip().toLowerCase(Locale.ROOT)) {
            case "honors" -> "honors";
            case "ap", "ib", "advanced_placement", "ap_ib" -> "ap_ib";
            case "dual_enrollment" -> "dual_enrollment";
            default -> "standard";
        };
    }

    public static String courseLevelDisplayLabel(String courseLevel) {
        if (courseLevel == null || courseLevel.isBlank()) {
            return "Standard";
        }
        return switch (courseLevel.strip().toLowerCase(Locale.ROOT)) {
            case "honors" -> "Honors";
            case "ap" -> "AP";
            case "ib" -> "IB";
            case "dual_enrollment" -> "Dual";
            case "credit_recovery" -> "Credit Recovery";
            default -> "Standard";
        };
    }

    private static GradeBand band(String letter, String minPct, String gpa, String honors, String ap, boolean earnsCredit) {
        return new GradeBand(
                letter,
                new BigDecimal(minPct),
                new BigDecimal(gpa),
                new BigDecimal(honors),
                new BigDecimal(ap),
                earnsCredit);
    }

    private static String textField(JsonNode node, String... names) {
        for (String name : names) {
            JsonNode child = node.get(name);
            if (child != null && child.isString() && !child.asString().isBlank()) {
                return child.asString();
            }
        }
        return null;
    }

    private static BigDecimal decimalField(JsonNode node, String... names) {
        for (String name : names) {
            JsonNode child = node.get(name);
            if (child == null || child.isNull()) {
                continue;
            }
            if (child.isNumber()) {
                return child.decimalValue();
            }
            if (child.isString() && !child.asString().isBlank()) {
                try {
                    return new BigDecimal(child.asString().strip());
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static boolean booleanField(JsonNode node, String primary, String alt, boolean fallback) {
        JsonNode child = node.get(primary);
        if (child == null || child.isNull()) {
            child = node.get(alt);
        }
        return child != null && child.isBoolean() ? child.asBoolean() : fallback;
    }
}
