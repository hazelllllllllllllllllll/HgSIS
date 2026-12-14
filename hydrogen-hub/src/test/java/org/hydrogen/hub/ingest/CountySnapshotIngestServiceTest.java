package org.hydrogen.hub.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.hydrogen.hub.model.CountyDistrict;
import org.hydrogen.hub.repository.CountyIngestRepository;
import org.hydrogen.hub.suppression.SmallCellSuppressor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CountySnapshotIngestServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-13T15:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    private InMemoryIngestRepository repository;
    private CountySnapshotIngestService service;

    @BeforeEach
    void setUp() {
        repository = new InMemoryIngestRepository();
        repository.registerDistrict(
                new CountyDistrict("plymouth-canton", "Plymouth-Canton Community Schools", "82100", true, null));
        repository.registerDistrict(
                new CountyDistrict("cedar-creek-academy", "Cedar Creek Academy", "82991", true, null));
        repository.registerDistrict(
                new CountyDistrict("inactive-district", "Closed District", "82999", false, null));
        service = new CountySnapshotIngestService(repository, new SmallCellSuppressor(10), FIXED_CLOCK);
    }

    @Test
    void ingestsValidWorkerPayloadIdempotentlyAndUpdatesExistingSnapshot() {
        byte[] firstJson = validPayloadJson("plymouth-canton", 16420, 9340, 1820, 1250, 9520)
                .getBytes(StandardCharsets.UTF_8);

        CountySnapshotIngestReceipt first = service.ingest("plymouth-canton", firstJson);
        assertThat(first.status()).isEqualTo("accepted");
        assertThat(first.districtSlug()).isEqualTo("plymouth-canton");
        assertThat(first.schoolYear()).isEqualTo("2026-27");
        assertThat(first.snapshotDate()).isEqualTo(LocalDate.of(2026, 12, 12));
        assertThat(first.subgroupMetricsUpserted()).isEqualTo(3);
        assertThat(first.alertsUpserted()).isZero();
        assertThat(repository.snapshots).hasSize(1);
        assertThat(repository.metricPoints).hasSize(3);

        // Re-ingest updated values for same (districtSlug, schoolYear, snapshotDate): idempotent upsert!
        byte[] secondJson = validPayloadJson("plymouth-canton", 16450, 8650, 1840, 1250, 9520)
                .getBytes(StandardCharsets.UTF_8);
        CountySnapshotIngestReceipt second = service.ingest("plymouth-canton", secondJson);

        assertThat(second.snapshotId()).isEqualTo(first.snapshotId());
        assertThat(repository.snapshots).hasSize(1);
        assertThat(repository.snapshots.values().iterator().next().totalEnrollment()).isEqualTo(16450);
        // Attendance 86.5% (< 88.0%) emits a warning aggregate operational alert
        assertThat(second.alertsUpserted()).isEqualTo(1);
        assertThat(repository.alerts).hasSize(1);

        // Replaying the low-attendance snapshot does NOT duplicate the alert
        service.ingest("plymouth-canton", secondJson);
        assertThat(repository.alerts).hasSize(1);
    }

    @Test
    void acceptsFullySuppressedSmallDistrictPayload() {
        String suppressedJson = """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "cedar-creek-academy",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": null,
                  "totalEnrollmentSuppressed": true,
                  "attendanceRateBps": null,
                  "attendanceRateSuppressed": true,
                  "chronicAbsentCount": null,
                  "chronicAbsentSuppressed": true,
                  "chronicAbsentRateBps": null,
                  "graduationCohortCount": null,
                  "graduationCohortSuppressed": true,
                  "graduationRateBps": null,
                  "graduationRateSuppressed": true,
                  "suppressionThreshold": 10,
                  "subgroupMetrics": [
                    {"metricKey": "support_plan_distribution", "subgroupKey": "iep", "periodDate": "2026-12-12", "numerator": null, "denominator": null, "suppressed": true},
                    {"metricKey": "support_plan_distribution", "subgroupKey": "plan_504_only", "periodDate": "2026-12-12", "numerator": null, "denominator": null, "suppressed": true},
                    {"metricKey": "support_plan_distribution", "subgroupKey": "general_ed", "periodDate": "2026-12-12", "numerator": null, "denominator": null, "suppressed": true}
                  ],
                  "generatedAt": "2026-12-13T14:55:00Z"
                }
                """;

        CountySnapshotIngestReceipt receipt =
                service.ingest("cedar-creek-academy", suppressedJson.getBytes(StandardCharsets.UTF_8));
        assertThat(receipt.status()).isEqualTo("accepted");
        assertThat(receipt.subgroupMetricsUpserted()).isEqualTo(3);
    }

    @Test
    void rejectsUnknownInactiveOrMismatchedDistrictWithAuthException() {
        byte[] valid = validPayloadJson("plymouth-canton", 16420, 9340, 1820, 1250, 9520)
                .getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> service.ingest("unknown-district", valid))
                .isInstanceOf(CountyIngestAuthException.class);
        assertThatThrownBy(() -> service.ingest("inactive-district", valid))
                .isInstanceOf(CountyIngestAuthException.class);
        // Authenticated as cedar-creek-academy, but body claims plymouth-canton -> 401!
        assertThatThrownBy(() -> service.ingest("cedar-creek-academy", valid))
                .isInstanceOf(CountyIngestAuthException.class);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "firstName",
                "lastName",
                "studentId",
                "sisId",
                "uic",
                "email",
                "phone",
                "birthDate",
                "ssn",
                "address",
                "first_name",
                "date_of_birth",
                "guardian_email"
            })
    void rejectsTopLevelAndNestedPiiFieldKeys(String piiKey) {
        String topLevel = """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "plymouth-canton",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": 100,
                  "totalEnrollmentSuppressed": false,
                  "suppressionThreshold": 10,
                  "%s": "redacted-test-value",
                  "subgroupMetrics": [],
                  "generatedAt": "2026-12-13T14:55:00Z"
                }
                """.formatted(piiKey);

        assertThatThrownBy(() -> service.ingest("plymouth-canton", topLevel.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(CountyIngestValidationException.class)
                .satisfies(e -> assertThat(((CountyIngestValidationException) e).code()).isEqualTo("pii_rejected"));

        String nested = """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "plymouth-canton",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": 100,
                  "totalEnrollmentSuppressed": false,
                  "suppressionThreshold": 10,
                  "subgroupMetrics": [
                    {
                      "metricKey": "support_plan_distribution",
                      "subgroupKey": "iep",
                      "periodDate": "2026-12-12",
                      "numerator": 20,
                      "denominator": 100,
                      "suppressed": false,
                      "%s": "nested-value"
                    }
                  ],
                  "generatedAt": "2026-12-13T14:55:00Z"
                }
                """.formatted(piiKey);

        assertThatThrownBy(() -> service.ingest("plymouth-canton", nested.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(CountyIngestValidationException.class)
                .satisfies(e -> assertThat(((CountyIngestValidationException) e).code()).isEqualTo("pii_rejected"));
    }

    @Test
    void rejectsUnknownFieldsDuplicateKeysAndUnsupportedSchemaVersion() {
        String unknownField = """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "plymouth-canton",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": 100,
                  "totalEnrollmentSuppressed": false,
                  "suppressionThreshold": 10,
                  "unexpectedMetadata": "nope",
                  "subgroupMetrics": [],
                  "generatedAt": "2026-12-13T14:55:00Z"
                }
                """;
        assertThatThrownBy(() -> service.ingest("plymouth-canton", unknownField.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(CountyIngestValidationException.class)
                .satisfies(e -> assertThat(((CountyIngestValidationException) e).code()).isEqualTo("invalid_schema"));

        String duplicateKey = """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "plymouth-canton",
                  "districtSlug": "plymouth-canton",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": 100,
                  "totalEnrollmentSuppressed": false,
                  "suppressionThreshold": 10,
                  "subgroupMetrics": [],
                  "generatedAt": "2026-12-13T14:55:00Z"
                }
                """;
        assertThatThrownBy(() -> service.ingest("plymouth-canton", duplicateKey.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(CountyIngestValidationException.class);

        String wrongVersion = validPayloadJson("plymouth-canton", 100, 9100, 20, 50, 8000)
                .replace("\"schemaVersion\": \"1.0\"", "\"schemaVersion\": \"2.0\"");
        assertThatThrownBy(() -> service.ingest("plymouth-canton", wrongVersion.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(CountyIngestValidationException.class);
    }

    @Test
    void rejectsUnsuppressedSmallCellsInvalidRatesAndSmallGraduationCohort() {
        // Unsuppressed small totalEnrollment = 5
        assertSmallCellRejected(validPayloadJson("plymouth-canton", 5, 9000, 0, null, null));
        // Unsuppressed small chronicAbsentCount = 5
        assertSmallCellRejected(validPayloadJson("plymouth-canton", 100, 9000, 5, 50, 8000));
        // chronicAbsentCount > totalEnrollment
        assertSmallCellRejected(validPayloadJson("plymouth-canton", 100, 9000, 120, 50, 8000));
        // Small complement on chronic absenteeism (96/100 -> complement 4 < 10)
        assertSmallCellRejected(validPayloadJson("plymouth-canton", 100, 9000, 96, 50, 8000));
        // Rate out of 0..10000 range
        assertSmallCellRejected(validPayloadJson("plymouth-canton", 100, 10001, 20, 50, 8000));
        assertSmallCellRejected(validPayloadJson("plymouth-canton", 100, -1, 20, 50, 8000));
        // graduationRateBps present with small graduationCohortCount = 8
        assertSmallCellRejected(validPayloadJson("plymouth-canton", 2000, 9300, 100, 8, 8750));
        // graduationRateBps present with null graduationCohortCount
        assertSmallCellRejected(validPayloadJson("plymouth-canton", 2000, 9300, 100, null, 8750));
        // graduationRateBps revealing small complement (9600 bps on cohort 100 -> 4 non-graduates)
        assertSmallCellRejected(validPayloadJson("plymouth-canton", 2000, 9300, 100, 100, 9600));
        // suppressionThreshold < 10
        String lowThreshold = validPayloadJson("plymouth-canton", 100, 9100, 20, 50, 8000)
                .replace("\"suppressionThreshold\": 10", "\"suppressionThreshold\": 5");
        assertSmallCellRejected(lowThreshold);
    }

    @Test
    void rejectsSubgroupSmallCellNumeratorGreaterThanDenominatorAndMissingComplementarySuppression() {
        // Subgroup numerator = 5 (< 10)
        String smallSubgroup = """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "plymouth-canton",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": 100,
                  "totalEnrollmentSuppressed": false,
                  "suppressionThreshold": 10,
                  "subgroupMetrics": [
                    {"metricKey": "support_plan_distribution", "subgroupKey": "iep", "periodDate": "2026-12-12", "numerator": 5, "denominator": 100, "suppressed": false}
                  ],
                  "generatedAt": "2026-12-13T14:55:00Z"
                }
                """;
        assertSmallCellRejected(smallSubgroup);

        // Subgroup numerator > denominator
        String inverted = smallSubgroup.replace("\"numerator\": 5", "\"numerator\": 120");
        assertSmallCellRejected(inverted);

        // Missing complementary suppression (only 1 suppressed subgroup alongside visible cells)
        String missingComplementary = """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "plymouth-canton",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": 100,
                  "totalEnrollmentSuppressed": false,
                  "suppressionThreshold": 10,
                  "subgroupMetrics": [
                    {"metricKey": "support_plan_distribution", "subgroupKey": "iep", "periodDate": "2026-12-12", "numerator": null, "denominator": null, "suppressed": true},
                    {"metricKey": "support_plan_distribution", "subgroupKey": "plan_504_only", "periodDate": "2026-12-12", "numerator": 20, "denominator": 100, "suppressed": false},
                    {"metricKey": "support_plan_distribution", "subgroupKey": "general_ed", "periodDate": "2026-12-12", "numerator": 75, "denominator": 100, "suppressed": false}
                  ],
                  "generatedAt": "2026-12-13T14:55:00Z"
                }
                """;
        assertSmallCellRejected(missingComplementary);
    }

    @Test
    void rejectsUnsuppressedSubgroupRowWithSmallComplementOmittingSuppressedSiblings() {
        String smallComplementSubgroup = """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "plymouth-canton",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": 100,
                  "totalEnrollmentSuppressed": false,
                  "suppressionThreshold": 10,
                  "subgroupMetrics": [
                    {"metricKey": "support_plan_distribution", "subgroupKey": "general_ed", "periodDate": "2026-12-12", "numerator": 95, "denominator": 100, "suppressed": false}
                  ],
                  "generatedAt": "2026-12-13T14:55:00Z"
                }
                """;
        assertSmallCellRejected(smallComplementSubgroup);

        // Complement == threshold (90/100 -> complement 10) and 100% (100/100 -> complement 0) remain valid
        String thresholdComplement = smallComplementSubgroup.replace("\"numerator\": 95", "\"numerator\": 90");
        assertThat(service.ingest("plymouth-canton", thresholdComplement.getBytes(StandardCharsets.UTF_8))
                        .status())
                .isEqualTo("accepted");

        String fullComplementZero = smallComplementSubgroup.replace("\"numerator\": 95", "\"numerator\": 100");
        assertThat(service.ingest("plymouth-canton", fullComplementZero.getBytes(StandardCharsets.UTF_8))
                        .status())
                .isEqualTo("accepted");
    }

    @Test
    void rejectsChronicAbsentCountWhenTotalEnrollmentIsNullAndKeepsZeroOnZeroValid() {
        String nullEnrollmentWithChronicCount = """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "plymouth-canton",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": null,
                  "totalEnrollmentSuppressed": false,
                  "chronicAbsentCount": 15,
                  "chronicAbsentSuppressed": false,
                  "suppressionThreshold": 10,
                  "subgroupMetrics": [],
                  "generatedAt": "2026-12-13T14:55:00Z"
                }
                """;
        assertSmallCellRejected(nullEnrollmentWithChronicCount);

        String nullEnrollmentWithZeroChronic =
                nullEnrollmentWithChronicCount.replace("\"chronicAbsentCount\": 15", "\"chronicAbsentCount\": 0");
        assertSmallCellRejected(nullEnrollmentWithZeroChronic);

        String zeroEnrollmentWithPositiveChronic =
                nullEnrollmentWithChronicCount.replace("\"totalEnrollment\": null", "\"totalEnrollment\": 0");
        assertSmallCellRejected(zeroEnrollmentWithPositiveChronic);

        String zeroEnrollmentWithZeroChronic = nullEnrollmentWithChronicCount
                .replace("\"totalEnrollment\": null", "\"totalEnrollment\": 0")
                .replace("\"chronicAbsentCount\": 15", "\"chronicAbsentCount\": 0");
        CountySnapshotIngestReceipt receipt =
                service.ingest("plymouth-canton", zeroEnrollmentWithZeroChronic.getBytes(StandardCharsets.UTF_8));
        assertThat(receipt.status()).isEqualTo("accepted");
    }

    private void assertSmallCellRejected(String json) {
        assertThatThrownBy(() -> service.ingest("plymouth-canton", json.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(CountyIngestValidationException.class)
                .satisfies(e ->
                        assertThat(((CountyIngestValidationException) e).code()).isEqualTo("small_cell_violation"));
    }

    private static String validPayloadJson(
            String slug,
            Integer enrollment,
            Integer attendanceBps,
            Integer chronicCount,
            Integer gradCohort,
            Integer gradRateBps) {
        return """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "%s",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": %s,
                  "totalEnrollmentSuppressed": false,
                  "attendanceRateBps": %s,
                  "attendanceRateSuppressed": false,
                  "chronicAbsentCount": %s,
                  "chronicAbsentSuppressed": false,
                  "chronicAbsentRateBps": null,
                  "graduationCohortCount": %s,
                  "graduationCohortSuppressed": false,
                  "graduationRateBps": %s,
                  "graduationRateSuppressed": false,
                  "suppressionThreshold": 10,
                  "subgroupMetrics": [
                    {"metricKey": "support_plan_distribution", "subgroupKey": "iep", "periodDate": "2026-12-12", "numerator": 25, "denominator": 100, "suppressed": false},
                    {"metricKey": "support_plan_distribution", "subgroupKey": "plan_504_only", "periodDate": "2026-12-12", "numerator": 15, "denominator": 100, "suppressed": false},
                    {"metricKey": "support_plan_distribution", "subgroupKey": "general_ed", "periodDate": "2026-12-12", "numerator": 60, "denominator": 100, "suppressed": false}
                  ],
                  "generatedAt": "2026-12-13T14:55:00Z"
                }
                """
                .formatted(slug, enrollment, attendanceBps, chronicCount, gradCohort, gradRateBps);
    }

    static final class InMemoryIngestRepository implements CountyIngestRepository {
        final Map<String, CountyDistrict> districts = new LinkedHashMap<>();
        final Map<String, PersistCommand> snapshots = new LinkedHashMap<>();
        final Map<String, Long> snapshotIds = new LinkedHashMap<>();
        final Map<String, MetricPointUpsert> metricPoints = new LinkedHashMap<>();
        final Map<String, AlertUpsert> alerts = new LinkedHashMap<>();
        private final AtomicLong seq = new AtomicLong(100);

        void registerDistrict(CountyDistrict district) {
            districts.put(district.slug(), district);
        }

        @Override
        public Optional<CountyDistrict> findDistrictBySlug(String districtSlug) {
            return Optional.ofNullable(districts.get(districtSlug));
        }

        @Override
        public PersistResult persistSnapshot(PersistCommand command) {
            CountyDistrict existing = districts.get(command.districtSlug());
            if (existing == null || !existing.active()) {
                throw new CountyIngestAuthException("district_unknown_or_inactive");
            }
            districts.put(
                    existing.slug(),
                    new CountyDistrict(
                            existing.slug(),
                            existing.displayName(),
                            existing.districtCode(),
                            existing.active(),
                            command.recordedAt()));

            String snapshotKey =
                    command.districtSlug() + "|" + command.schoolYear() + "|" + command.snapshotDate();
            long id = snapshotIds.computeIfAbsent(snapshotKey, k -> seq.incrementAndGet());
            snapshots.put(snapshotKey, command);

            for (MetricPointUpsert p : command.metricPoints()) {
                String key = command.districtSlug() + "|" + p.metricKey() + "|" + p.subgroupKey() + "|" + p.periodDate();
                metricPoints.put(key, p);
            }
            for (AlertUpsert a : command.alerts()) {
                String key = command.districtSlug() + "|" + a.category() + "|" + a.summaryText();
                alerts.put(key, a);
            }
            return new PersistResult(id, command.metricPoints().size(), command.alerts().size());
        }
    }
}
