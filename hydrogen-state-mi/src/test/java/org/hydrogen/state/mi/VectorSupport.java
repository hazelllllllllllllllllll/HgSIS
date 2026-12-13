package org.hydrogen.state.mi;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Loads the language-agnostic golden vectors and compares actual results with the expected ones. */
final class VectorSupport {

    /** Unknown properties are fatal so a typo in a vector can never silently pass. */
    static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private VectorSupport() {}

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

    /** The case's input with {@code inputFrom} / {@code inputPatch} and {@code $fixture:name} references resolved. */
    static JsonNode resolveInput(JsonNode root, JsonNode testCase) {
        ObjectNode input;
        if (testCase.has("inputFrom")) {
            String baseId = testCase.get("inputFrom").asString();
            JsonNode base = null;
            for (JsonNode candidate : root.get("cases")) {
                if (candidate.get("id").asString().equals(baseId)) {
                    base = candidate;
                }
            }
            assertThat(base).as("inputFrom target " + baseId).isNotNull();
            assertThat(base.has("input")).as("inputFrom target " + baseId + " must carry its own input").isTrue();
            input = (ObjectNode) base.get("input").deepCopy();
            JsonNode patch = testCase.get("inputPatch");
            if (patch != null) {
                for (Map.Entry<String, JsonNode> e : patch.properties()) {
                    input.set(e.getKey(), e.getValue());
                }
            }
        } else {
            input = (ObjectNode) testCase.get("input").deepCopy();
        }
        JsonNode fixtures = root.get("fixtures");
        List<String> names = new ArrayList<>();
        input.properties().forEach(e -> names.add(e.getKey()));
        for (String name : names) {
            JsonNode value = input.get(name);
            if (value.isString() && value.asString().startsWith("$fixture:")) {
                String fixture = value.asString().substring("$fixture:".length());
                assertThat(fixtures.has(fixture)).as("fixture " + fixture).isTrue();
                input.set(name, fixtures.get(fixture).deepCopy());
            }
        }
        return input;
    }

    /** Subset matching for objects, exact matching for arrays, numeric matching for decimals. */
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
            if (new BigDecimal(expected.asString()).compareTo(actual.decimalValue()) != 0) {
                problems.add(path + ": expected " + expected.asString() + " but was " + actual.decimalValue());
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
