package org.hydrogen.domain.grading.gradebook;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.hydrogen.spi.grading.GradeBand;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Loads and parses district/school grading scales from {@code dbo.grading_scales.rules_json} into exact
 * {@link BigDecimal} {@link GradeBand} lists, falling back to the Michigan Standard (A–E) scale when none is seeded.
 *
 * <p>Zero {@code double} or {@code float} conversions are performed during JSON parsing or band ordering:
 * the mapper is built with {@link DeserializationFeature#USE_BIG_DECIMAL_FOR_FLOATS}, so a fractional number such
 * as {@code 93.1} is read straight into a {@link BigDecimal} and never passes through {@code double}. Every value
 * is checked with {@link GradebookCalculator#requireBounded} before rounding.
 */
public final class GradingScaleRules {

    public static final String DEFAULT_SCALE_NAME = "Michigan Standard (A-E)";

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private static final BigDecimal ZERO_GPA = new BigDecimal("0.000");

    public static final List<GradeBand> MICHIGAN_DEFAULT_BANDS = List.of(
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

    public record ResolvedScale(Long scaleId, String name, String scaleType, List<GradeBand> bands) {
        public ResolvedScale {
            Objects.requireNonNull(name, "name");
            scaleType = scaleType == null || scaleType.isBlank() ? "letter" : scaleType;
            bands = List.copyOf(Objects.requireNonNull(bands, "bands"));
        }
    }

    private GradingScaleRules() {}

    /**
     * Resolves the effective grading scale for {@code schoolId}: prefers a school-specific default, then a
     * district-wide ({@code school_id IS NULL}) default, then any school scale, then any district scale, and
     * finally {@link #MICHIGAN_DEFAULT_BANDS}.
     */
    public static ResolvedScale loadForSchool(JdbcClient jdbc, long schoolId) {
        var row = jdbc.sql("""
                        SELECT TOP (1) id, name, scale_type, rules_json
                        FROM dbo.grading_scales
                        WHERE school_id = ? OR school_id IS NULL
                        ORDER BY
                            CASE WHEN school_id = ? AND is_default = 1 THEN 0
                                 WHEN school_id IS NULL AND is_default = 1 THEN 1
                                 WHEN school_id = ? THEN 2
                                 ELSE 3 END,
                            id ASC
                        """)
                .params(schoolId, schoolId, schoolId)
                .query((rs, n) -> new ScaleRow(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getString("scale_type"),
                        rs.getString("rules_json")))
                .optional();

        if (row.isEmpty()) {
            return new ResolvedScale(null, DEFAULT_SCALE_NAME, "letter", MICHIGAN_DEFAULT_BANDS);
        }
        ScaleRow scaleRow = row.get();
        List<GradeBand> parsed = parseRulesJson(scaleRow.rulesJson());
        if (parsed.isEmpty()) {
            return new ResolvedScale(scaleRow.id(), scaleRow.name(), scaleRow.scaleType(), MICHIGAN_DEFAULT_BANDS);
        }
        return new ResolvedScale(scaleRow.id(), scaleRow.name(), scaleRow.scaleType(), parsed);
    }

    /**
     * Parses {@code rules_json} into {@link GradeBand} entries sorted by {@code minPercent} descending.
     * Supports either a top-level JSON array or an object containing a {@code bands} array, with either
     * snake_case or camelCase keys.
     */
    public static List<GradeBand> parseRulesJson(String rulesJson) {
        if (rulesJson == null || rulesJson.isBlank()) {
            return List.of();
        }
        JsonNode root;
        try {
            root = JSON.readTree(rulesJson);
        } catch (JacksonException e) {
            return List.of();
        }
        if (root == null) {
            return List.of();
        }
        JsonNode array = root.isArray() ? root : root.path("bands");
        if (!array.isArray() || array.isEmpty()) {
            return List.of();
        }

        List<GradeBand> bands = new ArrayList<>();
        for (JsonNode node : array) {
            if (!node.isObject()) {
                continue;
            }
            String letter = textField(node, "letter", "label", "mark");
            BigDecimal minPercent = decimalField(node, "min_percent", "minPercent", "min");
            if (letter == null || minPercent == null) {
                continue;
            }
            BigDecimal gpa = decimalOrDefault(node, ZERO_GPA, "gpa_points", "gpaPoints", "gpa");
            BigDecimal honors = decimalOrDefault(node, gpa, "honors_gpa_points", "honorsGpaPoints", "honorsGpa");
            BigDecimal ap = decimalOrDefault(node, honors, "ap_gpa_points", "apGpaPoints", "apGpa");
            boolean earnsCredit = booleanField(node, gpa.compareTo(BigDecimal.ZERO) > 0, "earns_credit", "earnsCredit");
            try {
                bands.add(new GradeBand(
                        letter.trim(),
                        GradebookCalculator.roundBounded(minPercent, 2),
                        GradebookCalculator.roundBounded(gpa, 3),
                        GradebookCalculator.roundBounded(honors, 3),
                        GradebookCalculator.roundBounded(ap, 3),
                        earnsCredit));
            } catch (IllegalArgumentException outOfRange) {
                // A band with an absurd number is dropped rather than failing the whole scale.
            }
        }

        bands.sort(Comparator.comparing(GradeBand::minPercent, Comparator.reverseOrder()));
        return List.copyOf(bands);
    }

    private static GradeBand band(
            String letter, String minPercent, String gpa, String honors, String ap, boolean earnsCredit) {
        return new GradeBand(
                letter,
                new BigDecimal(minPercent),
                new BigDecimal(gpa),
                new BigDecimal(honors),
                new BigDecimal(ap),
                earnsCredit);
    }

    private static String textField(JsonNode node, String... keys) {
        for (String key : keys) {
            JsonNode child = node.get(key);
            if (child != null && !child.isNull()) {
                String value = child.asString();
                if (value != null && !value.isBlank()) {
                    return value;
                }
            }
        }
        return null;
    }

    private static BigDecimal decimalField(JsonNode node, String... keys) {
        for (String key : keys) {
            JsonNode child = node.get(key);
            if (child == null || child.isNull()) {
                continue;
            }
            if (child.isNumber()) {
                BigDecimal value = child.decimalValue();
                try {
                    return GradebookCalculator.requireBounded(value);
                } catch (IllegalArgumentException ignored) {
                    continue;
                }
            }
            String raw = child.asString();
            if (raw != null && !raw.isBlank()) {
                try {
                    return GradebookCalculator.parseBoundedDecimal(raw);
                } catch (IllegalArgumentException ignored) {
                    // Try next alias key.
                }
            }
        }
        return null;
    }

    private static BigDecimal decimalOrDefault(JsonNode node, BigDecimal fallback, String... keys) {
        BigDecimal parsed = decimalField(node, keys);
        return parsed != null ? parsed : fallback;
    }

    private static boolean booleanField(JsonNode node, boolean fallback, String... keys) {
        for (String key : keys) {
            JsonNode child = node.get(key);
            if (child != null && !child.isNull()) {
                if (child.isBoolean()) {
                    return child.booleanValue();
                }
                String raw = child.asString();
                if (raw != null) {
                    if ("true".equalsIgnoreCase(raw.trim()) || "1".equals(raw.trim())) {
                        return true;
                    }
                    if ("false".equalsIgnoreCase(raw.trim()) || "0".equals(raw.trim())) {
                        return false;
                    }
                }
            }
        }
        return fallback;
    }

    private record ScaleRow(long id, String name, String scaleType, String rulesJson) {}
}
