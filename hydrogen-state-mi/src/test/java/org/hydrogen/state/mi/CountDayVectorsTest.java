package org.hydrogen.state.mi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.attendance.CountDayInput;
import org.hydrogen.spi.attendance.CountDayReport;
import org.hydrogen.state.mi.attendance.MichiganCountDayAudit;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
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

    @Test
    void acceptsDbEnumLiteralsAndFortyFiveDaySuspendedReturn() {
        LocalDate countDay = LocalDate.of(2026, 10, 7);
        LocalDate asOf = LocalDate.of(2026, 11, 25);
        LocalDate day38 = countDay.plusDays(38); // Nov 14, 2026 (within 45-day suspended deadline Nov 21)

        CountDayInput input = new CountDayInput(
                countDay,
                asOf,
                List.of(new CountDayInput.School(1L, "daily")),
                List.of(),
                List.of(),
                List.of(),
                List.of(
                        new CountDayInput.Enrollment(10L, 101L, 1L, BigDecimal.ONE, LocalDate.of(2026, 9, 1), null, "Half", "Day"),
                        new CountDayInput.Enrollment(11L, 102L, 1L, BigDecimal.ONE, LocalDate.of(2026, 9, 1), null, "Excused", "Pupil"),
                        new CountDayInput.Enrollment(12L, 103L, 1L, BigDecimal.ONE, LocalDate.of(2026, 9, 1), null, "Suspended", "Pupil")),
                List.of(),
                List.of(),
                List.of(
                        new CountDayInput.AttendanceCode("P", "present", true),
                        new CountDayInput.AttendanceCode("E", "absent_excused", false),
                        new CountDayInput.AttendanceCode("OSS", "suspended", false)),
                List.of(
                        // Student 102: absent_excused (DB enum literal) on Count Day, returns within 30 calendar days.
                        new CountDayInput.AttendanceRecord(102L, 1L, countDay, null, null, "E"),
                        new CountDayInput.AttendanceRecord(102L, 1L, countDay.plusDays(20), null, null, "P"),
                        // Student 103: prior attended, OSS (suspended) on Count Day, returns on Day 38 (<= 45 days).
                        new CountDayInput.AttendanceRecord(103L, 1L, countDay.minusDays(5), null, null, "P"),
                        new CountDayInput.AttendanceRecord(103L, 1L, countDay, null, null, "OSS"),
                        new CountDayInput.AttendanceRecord(103L, 1L, day38, null, null, "P")),
                List.of(
                        // Student 101: half_day_present (DB enum literal) on Count Day.
                        new CountDayInput.DailyAttendance(101L, 1L, countDay, "half_day_present", false)),
                null);

        CountDayReport report = new MichiganCountDayAudit().audit(input);
        assertThat(report.rows()).hasSize(3);
        assertThat(report.rows()).allSatisfy(row -> {
            assertThat(row.status()).isEqualTo(CountDayReport.Status.COUNTED_FULL);
            assertThat(row.countableFte()).isEqualByComparingTo("1.00");
        });

        CountDayReport.Row suspendedRow = report.rows().stream()
                .filter(r -> r.studentId() == 103L).findFirst().orElseThrow();
        assertThat(suspendedRow.missedClasses()).singleElement().satisfies(mc -> {
            assertThat(mc.status()).isEqualTo(CountDayReport.MissedStatus.RETURNED);
            assertThat(mc.deadline()).isEqualTo(countDay.plusDays(45));
            assertThat(mc.returnedOn()).isEqualTo(day38);
        });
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
