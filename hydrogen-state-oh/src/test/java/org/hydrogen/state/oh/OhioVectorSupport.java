package org.hydrogen.state.oh;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

/** Loads the language-agnostic golden vectors and compares actual results with the expected ones. */
final class OhioVectorSupport {

    /** Unknown properties are fatal so a typo in a vector can never silently pass. */
    static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            // keep 4.00 as 4.00 so the runner can compare scale, not just value
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .build();

    private OhioVectorSupport() {}

    static JsonNode load(String fileName) {
        String dir = System.getProperty("hydrogen.vectors.dir");
        assertThat(dir).as("system property hydrogen.vectors.dir (set by Gradle)").isNotBlank();
        Path file = Path.of(dir, fileName);
        assertThat(file).as("vector file").isRegularFile();
        try {
            return MAPPER.readTree(Files.readString(file));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cannot read " + file, e);
        }
    }

    /**
     * Subset matching for objects, exact matching for arrays. A decimal written as a JSON string must equal the actual
     * number in value AND scale ({@code "4.00"} does not match {@code 4} or {@code 4.000}).
     */
    static List<String> diff(JsonNode expected, JsonNode actual) {
        List<String> problems = new ArrayList<>();
        diff("$", expected, actual, problems);
        return problems;
    }

    private static void diff(String path, JsonNode expected, JsonNode actual, List<String> problems) {
        if (expected.isObject()) {
            if (!actual.isObject()) {
                problems.add(path + ": expected an object but was " + actual);
                return;
            }
            for (Map.Entry<String, JsonNode> e : expected.properties()) {
                JsonNode actualChild = actual.get(e.getKey());
                if (actualChild == null) {
                    problems.add(path + "." + e.getKey() + ": missing from actual result");
                } else {
                    diff(path + "." + e.getKey(), e.getValue(), actualChild, problems);
                }
            }
        } else if (expected.isArray()) {
            if (!actual.isArray()) {
                problems.add(path + ": expected an array but was " + actual);
                return;
            }
            if (expected.size() != actual.size()) {
                problems.add(path + ": expected " + expected.size() + " items but was " + actual.size() + " -> " + actual);
                return;
            }
            for (int i = 0; i < expected.size(); i++) {
                diff(path + "[" + i + "]", expected.get(i), actual.get(i), problems);
            }
        } else if (expected.isNull()) {
            if (!actual.isNull()) {
                problems.add(path + ": expected null but was " + actual);
            }
        } else if (expected.isString() && actual.isNumber()) {
            BigDecimal want = new BigDecimal(expected.asString());
            BigDecimal got = actual.decimalValue();
            if (want.compareTo(got) != 0 || want.scale() != got.scale()) {
                problems.add(path + ": expected " + want + " (scale " + want.scale() + ") but was " + got
                        + " (scale " + got.scale() + ")");
            }
        } else if (expected.isNumber() && actual.isNumber()) {
            if (expected.decimalValue().compareTo(actual.decimalValue()) != 0) {
                problems.add(path + ": expected " + expected + " but was " + actual);
            }
        } else if (!expected.equals(actual)) {
            problems.add(path + ": expected " + expected + " but was " + actual);
        }
    }
}
