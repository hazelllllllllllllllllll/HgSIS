package org.hydrogen.state.mi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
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
import org.hydrogen.state.mi.grading.TranscriptEntryFactory;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Executes 100% of conformance/vectors/gpa-mmc.json: mark resolution, retake policy + GPA pipeline, MMC audit. */
class GpaMmcVectorsTest {

    private static final GpaWeightingPolicy WEIGHTING = new DefaultGpaWeightingPolicy();

    /** One transcript row as a vector seeds it (mark-based; credits are derived the way posting does). */
    record Seed(long id, String courseCode, String courseTitle, String mark, String gpaWeightTier,
                Boolean highSchoolCredit, String mmcRequirementArea, BigDecimal creditsAttempted,
                Boolean retakeExcludedFromCredit, Instant recordedAt) {}

    record MarkInput(List<GradeBand> scale, String mark, String gpaWeightTier, String resultStatus) {}

    record PipelineInput(List<GradeBand> scale, String policy, Map<String, BigDecimal> courseDefaults,
                         List<Seed> entries) {}

    record MmcInput(List<GraduationAuditInput.Requirement> requirements, String gradeLevel,
                    List<GraduationAuditInput.CurriculumOverride> overrides, List<Seed> entries, List<GradeBand> scale) {}

    @TestFactory
    Stream<DynamicTest> gpaAndMmcVectors() {
        JsonNode root = VectorSupport.load("gpa-mmc.json");
        assertThat(root.get("cases")).as("cases").isNotEmpty();
        StateCompliancePackRegistry registry = StateCompliancePackRegistry.fromServiceLoader();
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode testCase : root.get("cases")) {
            String type = testCase.get("type").asString();
            String title = testCase.get("id").asString() + " " + testCase.get("name").asString();
            if (type.equals("mmc_audit")) {
                for (int year : new int[] {2026, 2025}) {
                    StateCompliancePack pack = registry.require("MI", year);
                    tests.add(dynamicTest("MI-" + year + " " + title, () -> check(testCase, runMmc(root, testCase, pack))));
                }
            } else {
                tests.add(dynamicTest(title, () -> check(testCase, switch (type) {
                    case "mark_resolution" -> runMark(root, testCase);
                    case "transcript_pipeline" -> runPipeline(root, testCase);
                    default -> fail("unknown vector type '" + type + "' in case " + testCase.get("id").asString());
                })));
            }
        }
        return tests.stream();
    }

    private static void check(JsonNode testCase, JsonNode actual) {
        assertThat(testCase.get("provenance").asString()).as("every vector declares its provenance").isNotBlank();
        assertThat(VectorSupport.diff(testCase.get("expected"), actual))
                .as("differences from the oracle for " + testCase.get("id").asString())
                .isEmpty();
    }

    private static JsonNode runMark(JsonNode root, JsonNode testCase) {
        MarkInput in = VectorSupport.MAPPER.treeToValue(VectorSupport.resolveInput(root, testCase), MarkInput.class);
        return VectorSupport.MAPPER.valueToTree(
                MarkResolver.resolve(in.mark(), in.gpaWeightTier(), in.resultStatus(), in.scale(), WEIGHTING));
    }

    private static JsonNode runPipeline(JsonNode root, JsonNode testCase) {
        PipelineInput in = VectorSupport.MAPPER.treeToValue(VectorSupport.resolveInput(root, testCase), PipelineInput.class);
        List<TranscriptEntry> entries = seed(in.entries(), in.scale());
        if (in.policy() != null) {
            entries = RetakePolicy.apply(entries, in.policy(), in.courseDefaults());
        }
        ObjectNode out = VectorSupport.MAPPER.createObjectNode();
        out.set("entries", VectorSupport.MAPPER.valueToTree(entries));
        out.set("summary", VectorSupport.MAPPER.valueToTree(GpaCalculator.summarize(entries)));
        return out;
    }

    private static JsonNode runMmc(JsonNode root, JsonNode testCase, StateCompliancePack pack) {
        JsonNode resolved = VectorSupport.resolveInput(root, testCase);
        MmcInput in = VectorSupport.MAPPER.treeToValue(resolved, MmcInput.class);
        List<GradeBand> scale = in.scale() != null ? in.scale()
                : VectorSupport.MAPPER.convertValue(root.get("fixtures").get("scale"), new TypeReference<List<GradeBand>>() {});
        GraduationAudit audit = pack.graduationAuditor().audit(
                new GraduationAuditInput(in.requirements(), seed(in.entries(), scale), in.overrides(), in.gradeLevel()));
        return VectorSupport.MAPPER.valueToTree(audit);
    }

    private static List<TranscriptEntry> seed(List<Seed> seeds, List<GradeBand> scale) {
        List<TranscriptEntry> entries = new ArrayList<>();
        for (Seed s : seeds) {
            TranscriptEntry entry = TranscriptEntryFactory.fromMark(s.id(), s.courseCode(), s.courseTitle(), s.mark(),
                    s.gpaWeightTier(), s.highSchoolCredit() == null || s.highSchoolCredit(), s.mmcRequirementArea(),
                    s.creditsAttempted(), s.recordedAt() == null ? Instant.parse("2026-01-01T00:00:00Z") : s.recordedAt(),
                    scale, WEIGHTING);
            if (Boolean.TRUE.equals(s.retakeExcludedFromCredit())) {
                entry = entry.withRetake(true, entry.retakeExcludedFromGpa(), entry.gpaCredits());
            }
            entries.add(entry);
        }
        return entries;
    }
}
