package org.hydrogen.reporting.tsql;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Runs every case in {@code conformance/vectors/tsql-validator.json} against the validator. */
class TsqlValidatorVectorsTest {

    private static final int MINIMUM_CASES = 45;

    private static JsonNode vectors() throws Exception {
        String dir = System.getProperty("hydrogen.conformance.vectors.dir");
        assertThat(dir).as("hydrogen.conformance.vectors.dir system property").isNotBlank();
        return JsonMapper.builder().build().readTree(Files.readString(Path.of(dir, "tsql-validator.json")));
    }

    @Test
    void theVectorFileIsWellFormed() throws Exception {
        JsonNode cases = vectors().get("cases");
        assertThat(cases.size()).isGreaterThanOrEqualTo(MINIMUM_CASES);
        Set<String> ids = new HashSet<>();
        for (JsonNode c : cases) {
            assertThat(ids.add(c.get("id").asString())).as("duplicate id %s", c.get("id")).isTrue();
            JsonNode expect = c.get("expect");
            if (!expect.get("valid").asBoolean()) {
                assertThat(ErrorCode.valueOf(expect.get("errorCode").asString())).isNotNull();
            }
        }
    }

    @TestFactory
    Stream<DynamicTest> everyVector() throws Exception {
        TsqlAllowlistValidator validator = new TsqlAllowlistValidator();
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode c : vectors().get("cases")) {
            tests.add(DynamicTest.dynamicTest(c.get("id").asString(), () -> check(validator, c)));
        }
        return tests.stream();
    }

    private static void check(TsqlAllowlistValidator validator, JsonNode c) {
        String sql = c.get("sql").isNull() ? null : c.get("sql").asString();
        JsonNode policyNode = c.get("policy");
        boolean allowRestricted = policyNode != null && policyNode.get("allowRestricted").asBoolean();
        ValidationResult result = validator.validate(sql, new ValidationPolicy(allowRestricted));

        JsonNode expect = c.get("expect");
        if (expect.get("valid").asBoolean()) {
            assertThat(result.valid()).as("%s should be valid but was %s: %s", c.get("id"), result.errorCode(),
                    result.reason()).isTrue();
            List<String> views = new ArrayList<>();
            expect.get("referencedViews").forEach(v -> views.add(v.asString()));
            assertThat(result.referencedViews()).containsExactlyInAnyOrderElementsOf(views);
        } else {
            assertThat(result.valid()).as("%s should be rejected", c.get("id")).isFalse();
            assertThat(result.errorCode().name()).isEqualTo(expect.get("errorCode").asString());
            assertThat(result.reason()).isNotBlank();
        }
    }
}
