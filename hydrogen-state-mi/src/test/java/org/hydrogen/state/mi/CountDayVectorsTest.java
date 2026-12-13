package org.hydrogen.state.mi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.attendance.CountDayInput;
import org.hydrogen.spi.attendance.CountDayReport;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import tools.jackson.databind.JsonNode;

/** Executes 100% of conformance/vectors/pam-count-day.json against both Michigan year packs. */
class CountDayVectorsTest {

    private static final JsonNodeHolder FILE = new JsonNodeHolder();

    @TestFactory
    Stream<DynamicTest> pamCountDayVectors() {
        JsonNode root = FILE.root();
        assertThat(root.get("cases")).as("cases").isNotEmpty();
        StateCompliancePackRegistry registry = StateCompliancePackRegistry.fromServiceLoader();
        List<DynamicTest> tests = new ArrayList<>();
        for (int year : new int[] {2026, 2025}) {
            StateCompliancePack pack = registry.require("MI", year);
            for (JsonNode testCase : root.get("cases")) {
                String title = "MI-" + year + " " + testCase.get("id").asString() + " " + testCase.get("name").asString();
                tests.add(dynamicTest(title, () -> run(root, testCase, pack)));
            }
        }
        return tests.stream();
    }

    private static void run(JsonNode root, JsonNode testCase, StateCompliancePack pack) {
        assertThat(testCase.get("provenance").asString()).as("every vector declares its provenance").isNotBlank();
        CountDayInput input = VectorSupport.MAPPER.treeToValue(VectorSupport.resolveInput(root, testCase), CountDayInput.class);

        CountDayReport actual = pack.countDayAuditor().audit(input);

        JsonNode actualTree = VectorSupport.MAPPER.valueToTree(actual);
        assertThat(VectorSupport.diff(testCase.get("expected"), actualTree))
                .as("differences from the oracle for " + testCase.get("id").asString())
                .isEmpty();
    }

    /** Lazily loads the vector file once. */
    private static final class JsonNodeHolder {
        private JsonNode root;

        synchronized JsonNode root() {
            if (root == null) {
                root = VectorSupport.load("pam-count-day.json");
            }
            return root;
        }
    }
}
