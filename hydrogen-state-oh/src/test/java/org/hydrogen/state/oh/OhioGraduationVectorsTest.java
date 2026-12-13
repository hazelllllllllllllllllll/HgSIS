package org.hydrogen.state.oh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.stream.Stream;
import org.hydrogen.spi.PackKey;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.grading.TranscriptEntry;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Executes 100% of conformance/vectors/ohio-graduation.json against the ("OH", 2025) and ("OH", 2026) packs. */
class OhioGraduationVectorsTest {

    private static final String FILE = "ohio-graduation.json";
    private static final Instant RECORDED_AT = Instant.parse("2026-01-01T00:00:00Z");

    /** One transcript row as a vector seeds it. */
    record Seed(long id, String code, String title, String area, BigDecimal earned, BigDecimal attempted, String mark,
                Boolean countsInGpa, Boolean highSchoolCredit, Boolean retakeExcluded) {}

    record Input(List<GraduationAuditInput.Requirement> requirements, String gradeLevel,
                 List<GraduationAuditInput.CurriculumOverride> overrides, List<JsonNode> entries) {}

    @Test
    void vectorFileIsSubstantialAndWellFormed() {
        JsonNode root = OhioVectorSupport.load(FILE);
        JsonNode cases = root.get("cases");
        assertThat(cases.size()).as("golden cases").isGreaterThanOrEqualTo(60);

        Set<String> ids = new HashSet<>();
        for (JsonNode testCase : cases) {
            String id = testCase.get("id").asString();
            assertThat(ids.add(id)).as("duplicate case id " + id).isTrue();
            assertThat(testCase.get("provenance").asString()).as(id + " provenance").isNotBlank();
            assertThat(testCase.get("packs")).as(id + " packs").isNotEmpty();
            assertThat(testCase.has("expected") ^ testCase.has("expectedByYear"))
                    .as(id + " carries exactly one of expected / expectedByYear").isTrue();
            for (JsonNode year : testCase.get("packs")) {
                assertThat(year.asInt()).as(id + " pack year").isIn(2025, 2026);
                if (testCase.has("expectedByYear")) {
                    assertThat(testCase.get("expectedByYear").has(Integer.toString(year.asInt())))
                            .as(id + " expectedByYear has " + year).isTrue();
                }
            }
            if (!testCase.get("expected").has("error")) {
                // every successful audit pins its overall status, not only a few fields
                assertThat(testCase.get("expected").has("status")).as(id + " asserts status").isTrue();
            }
        }
    }

    @Test
    void bothPacksApplyTheSameRulesSoEveryCaseRunsAgainstBoth() {
        // ORC 3313.603(C)(9)(a) covers every high-school student in SY 2025-26 as well as 2026-27, so no case may
        // pin a 2025-vs-2026 difference until the law changes for one of the years.
        for (JsonNode testCase : OhioVectorSupport.load(FILE).get("cases")) {
            String id = testCase.get("id").asString();
            assertThat(testCase.has("expectedByYear")).as(id + " has no per-year expectation").isFalse();
            List<Integer> years = new ArrayList<>();
            testCase.get("packs").forEach(y -> years.add(y.asInt()));
            assertThat(years).as(id + " packs").containsExactly(2025, 2026);
        }
    }

    @TestFactory
    Stream<DynamicTest> ohioGraduationVectors() {
        JsonNode root = OhioVectorSupport.load(FILE);
        Map<Integer, StateCompliancePack> packs = ohioPacks();
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode testCase : root.get("cases")) {
            for (JsonNode yearNode : testCase.get("packs")) {
                int year = yearNode.asInt();
                String title = "OH-" + year + " " + testCase.get("id").asString() + " " + testCase.get("name").asString();
                tests.add(dynamicTest(title, () -> run(root, testCase, year, packs.get(year))));
            }
        }
        return tests.stream();
    }

    private static Map<Integer, StateCompliancePack> ohioPacks() {
        Map<Integer, StateCompliancePack> packs = new HashMap<>();
        for (StateCompliancePack pack : ServiceLoader.load(StateCompliancePack.class)) {
            if (pack.key().stateCode().equals("OH")) {
                packs.put(pack.schoolYearStart(), pack);
            }
        }
        assertThat(packs).as("Ohio packs discovered via ServiceLoader").containsOnlyKeys(2025, 2026);
        return packs;
    }

    private static void run(JsonNode root, JsonNode testCase, int year, StateCompliancePack pack) {
        assertThat(pack.key()).isEqualTo(new PackKey("OH", year));
        JsonNode expected = testCase.has("expectedByYear")
                ? testCase.get("expectedByYear").get(Integer.toString(year))
                : testCase.get("expected");

        JsonNode actual = actualShape(root, testCase, pack);

        assertThat(OhioVectorSupport.diff(expected, actual))
                .as("differences from the hand-derived expectation for " + testCase.get("id").asString() + " (" + year + ")")
                .isEmpty();
    }

    private static JsonNode actualShape(JsonNode root, JsonNode testCase, StateCompliancePack pack) {
        Input in = OhioVectorSupport.MAPPER.treeToValue(testCase.get("input"), Input.class);
        GraduationAuditInput input = new GraduationAuditInput(
                in.requirements(), entries(root, in.entries()), in.overrides(), in.gradeLevel());

        ObjectNode out;
        try {
            GraduationAudit audit = pack.graduationAuditor().audit(input);
            out = (ObjectNode) OhioVectorSupport.MAPPER.valueToTree(audit);
        } catch (IllegalArgumentException rejected) {
            ObjectNode error = OhioVectorSupport.MAPPER.createObjectNode();
            error.put("error", rejected.getClass().getSimpleName());
            error.put("message", rejected.getMessage());
            return error;
        }
        ArrayNode keys = OhioVectorSupport.MAPPER.createArrayNode();
        ObjectNode byKey = OhioVectorSupport.MAPPER.createObjectNode();
        for (JsonNode area : out.get("areas")) {
            keys.add(area.get("area").asString());
            byKey.set(area.get("area").asString(), area);
        }
        out.set("areaKeys", keys);
        out.set("areaByKey", byKey);
        return out;
    }

    /** Flattens {@code $fixture:name} items into the fixture's rows; other items are inline rows. */
    private static List<TranscriptEntry> entries(JsonNode root, List<JsonNode> items) {
        List<TranscriptEntry> entries = new ArrayList<>();
        for (JsonNode item : items) {
            if (item.isString()) {
                String text = item.asString();
                assertThat(text).startsWith("$fixture:");
                JsonNode fixture = root.get("fixtures").get(text.substring("$fixture:".length()));
                assertThat(fixture).as("fixture " + text).isNotNull();
                for (JsonNode row : fixture) {
                    entries.add(entry(row));
                }
            } else {
                entries.add(entry(item));
            }
        }
        return entries;
    }

    private static TranscriptEntry entry(JsonNode row) {
        Seed s = OhioVectorSupport.MAPPER.treeToValue(row, Seed.class);
        BigDecimal attempted = s.attempted() != null ? s.attempted() : s.earned();
        String mark = s.mark() != null ? s.mark() : (s.earned().signum() > 0 ? "A" : "F");
        boolean countsInGpa = s.countsInGpa() == null || s.countsInGpa();
        return new TranscriptEntry(
                s.id(), s.code(), s.title(), mark, "standard",
                s.highSchoolCredit() == null || s.highSchoolCredit(),
                s.area(), attempted, s.earned(), countsInGpa,
                countsInGpa ? attempted : BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                Boolean.TRUE.equals(s.retakeExcluded()), false, RECORDED_AT);
    }
}
