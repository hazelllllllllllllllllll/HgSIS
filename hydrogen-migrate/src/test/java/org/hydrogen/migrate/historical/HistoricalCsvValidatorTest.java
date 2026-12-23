package org.hydrogen.migrate.historical;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.migrate.CsvReader;
import org.hydrogen.migrate.historical.HistoricalRowSpec.FindingSeverity;
import org.hydrogen.migrate.historical.HistoricalRowSpec.RowFinding;
import org.hydrogen.migrate.historical.HistoricalValidationReport.ValidationStatus;
import org.junit.jupiter.api.Test;

class HistoricalCsvValidatorTest {

    /** Pure-JVM test spec modeling historical daily attendance rows. */
    private static final HistoricalRowSpec SAMPLE_ATTENDANCE_SPEC = new HistoricalRowSpec() {
        @Override
        public HistoricalDomain domain() {
            return HistoricalDomain.ATTENDANCE_DAILY;
        }

        @Override
        public List<String> requiredHeaders() {
            return List.of("student_sis_id", "attendance_date", "daily_status", "attendance_ratio");
        }

        @Override
        public List<String> optionalHeaders() {
            return List.of("minutes_present", "minutes_scheduled");
        }

        @Override
        public String naturalKey(Map<String, String> row) {
            String sisId = HistoricalRowSpec.field(row, "student_sis_id");
            String dateIso = HistoricalRowSpec.parseDate(HistoricalRowSpec.field(row, "attendance_date"))
                    .map(LocalDate::toString)
                    .orElse("");
            return HistoricalRowSpec.joinKeyParts(sisId, dateIso);
        }

        @Override
        public List<RowFinding> validateRow(int lineNumber, Map<String, String> row) {
            List<RowFinding> findings = new ArrayList<>();
            if (HistoricalRowSpec.field(row, "student_sis_id").isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "student_sis_id", "student_sis_id is required"));
            }
            if (HistoricalRowSpec.parseDate(HistoricalRowSpec.field(row, "attendance_date")).isEmpty()) {
                findings.add(RowFinding.error("INVALID_DATE", "attendance_date", "attendance_date must be a valid date"));
            }
            String status = HistoricalRowSpec.field(row, "daily_status").toLowerCase();
            if (!Set.of("present", "absent_excused", "absent_unexcused", "tardy").contains(status)) {
                findings.add(RowFinding.error("INVALID_STATUS", "daily_status", "daily_status is not recognized"));
            }
            var ratio = HistoricalRowSpec.parseDecimal(HistoricalRowSpec.field(row, "attendance_ratio"));
            if (ratio.isEmpty()) {
                findings.add(RowFinding.error("INVALID_DECIMAL", "attendance_ratio", "attendance_ratio must be a decimal"));
            } else if (ratio.get().compareTo(BigDecimal.ZERO) < 0 || ratio.get().compareTo(BigDecimal.ONE) > 0) {
                findings.add(RowFinding.error("OUT_OF_RANGE", "attendance_ratio", "attendance_ratio must be between 0 and 1"));
            } else if (ratio.get().compareTo(BigDecimal.ZERO) == 0 && "present".equals(status)) {
                findings.add(RowFinding.warning("ZERO_RATIO_PRESENT", "attendance_ratio",
                        "present status has zero attendance_ratio"));
            }
            return findings;
        }
    };

    @Test
    void historicalDomainResolvesAllTenCanonicalDomains() {
        assertThat(HistoricalDomain.values()).hasSize(10);
        for (HistoricalDomain domain : HistoricalDomain.values()) {
            assertThat(HistoricalDomain.fromCode(domain.code())).isEqualTo(domain);
            assertThat(HistoricalDomain.fromCode(domain.name())).isEqualTo(domain);
            assertThat(HistoricalDomain.fromCode(domain.code().replace('_', '-'))).isEqualTo(domain);
            assertThat(domain.displayName()).isNotBlank();
            assertThat(domain.primaryTargetTable()).startsWith("dbo.");
        }
        assertThatThrownBy(() -> HistoricalDomain.fromCode("unknown_domain"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(HistoricalDomain.findByCode("   ")).isEmpty();
    }

    @Test
    void validCsvProducesOrderIndependentCanonicalDigestAndDeterministicSummaryJson() {
        String csvA = """
                student_sis_id,attendance_date,daily_status,attendance_ratio
                S-100,2024-10-02,present,1.0000
                S-101,2024-10-02,absent_excused,0.0000
                S-102,2024-10-02,present,0.0000
                """;
        String csvB = "\uFEFF" + """
                ATTENDANCE_DATE,DAILY_STATUS,ATTENDANCE_RATIO,STUDENT_SIS_ID\r
                2024-10-02,present,0.0000,S-102\r
                2024-10-02,absent_excused,0.0000,S-101\r
                2024-10-02,present,1.0000,S-100\r
                """;

        HistoricalCsvValidator validator = new HistoricalCsvValidator(List.of(SAMPLE_ATTENDANCE_SPEC));
        HistoricalValidationReport reportA = validator.validate(
                HistoricalDomain.ATTENDANCE_DAILY,
                "exports/daily_2024.csv",
                csvA.getBytes(StandardCharsets.UTF_8));
        HistoricalValidationReport reportB = validator.validate(
                HistoricalDomain.ATTENDANCE_DAILY,
                "daily_2024_reordered.csv",
                csvB.getBytes(StandardCharsets.UTF_8));

        assertThat(reportA.isReady()).isTrue();
        assertThat(reportB.isReady()).isTrue();
        assertThat(reportA.sourceFileName()).isEqualTo("daily_2024.csv");
        assertThat(reportA.totalRows()).isEqualTo(3);
        assertThat(reportA.validRows()).isEqualTo(2);
        assertThat(reportA.warningRows()).isEqualTo(1);
        assertThat(reportA.errorRows()).isEqualTo(0);
        assertThat(reportA.warningCount()).isEqualTo(1);
        assertThat(reportA.sourceSha256()).hasSize(64).isNotEqualTo(reportB.sourceSha256());
        assertThat(reportA.canonicalDigestSha256()).hasSize(64).isEqualTo(reportB.canonicalDigestSha256());

        String json = reportA.toSummaryJson();
        assertThat(json)
                .contains("\"domain\":\"attendance_daily\"")
                .contains("\"ready\":true")
                .contains("\"totalRows\":3")
                .contains("\"validRows\":2")
                .contains("\"warningRows\":1")
                .contains("\"ZERO_RATIO_PRESENT\"")
                .doesNotContain("S-100")
                .doesNotContain("S-101")
                .doesNotContain("S-102");

        String text = reportA.toSummaryText();
        assertThat(text)
                .contains("Status: READY (0 errors, 1 warnings)")
                .contains("ZERO_RATIO_PRESENT")
                .doesNotContain("S-100")
                .doesNotContain("S-102");
    }

    @Test
    void bannedClinicalColumnsAndMissingHeadersFailClosed() {
        String clinicalCsv = """
                student_sis_id,attendance_date,daily_status,attendance_ratio,health_clinical_notes
                S-200,2024-10-02,present,1.0000,Private clinician note
                """;
        HistoricalCsvValidator validator = new HistoricalCsvValidator();
        HistoricalValidationReport bannedReport = validator.validate(
                SAMPLE_ATTENDANCE_SPEC, "bad_clinical.csv", clinicalCsv.getBytes(StandardCharsets.UTF_8));

        assertThat(bannedReport.isReady()).isFalse();
        assertThat(bannedReport.totalRows()).isZero();
        assertThat(bannedReport.errors())
                .extracting(HistoricalValidationReport.Finding::code)
                .contains("BANNED_CLINICAL_COLUMN");
        assertThat(bannedReport.toSummaryText()).doesNotContain("Private clinician note").doesNotContain("S-200");

        String missingHeaderCsv = """
                student_sis_id,attendance_date,daily_status
                S-200,2024-10-02,present
                """;
        HistoricalValidationReport missingReport = validator.validate(
                SAMPLE_ATTENDANCE_SPEC, "missing.csv", missingHeaderCsv.getBytes(StandardCharsets.UTF_8));
        assertThat(missingReport.isReady()).isFalse();
        assertThat(missingReport.errors())
                .extracting(HistoricalValidationReport.Finding::code)
                .contains("MISSING_REQUIRED_HEADER");
    }

    @Test
    void detectsDuplicateNaturalKeysAndCapsExcessiveFindingsWithoutPiiLeakage() {
        StringBuilder sb = new StringBuilder("student_sis_id,attendance_date,daily_status,attendance_ratio\n");
        sb.append("S-DUP-999,2024-10-05,present,1.0000\n");
        sb.append("S-DUP-999,2024-10-05,present,1.0000\n");
        for (int i = 0; i < HistoricalValidationReport.MAX_FINDINGS_PER_CODE + 25; i++) {
            sb.append("S-BAD-").append(i).append(",not-a-date,present,1.0000\n");
        }

        HistoricalCsvValidator validator = new HistoricalCsvValidator();
        HistoricalValidationReport report = validator.validate(
                SAMPLE_ATTENDANCE_SPEC, "errors.csv", sb.toString().getBytes(StandardCharsets.UTF_8));

        assertThat(report.isReady()).isFalse();
        assertThat(report.validRows()).isEqualTo(1);
        assertThat(report.errorRows()).isEqualTo(1 + HistoricalValidationReport.MAX_FINDINGS_PER_CODE + 25);
        assertThat(report.rows().get(1).validationStatus()).isEqualTo(ValidationStatus.ERROR);
        assertThat(report.rows().get(1).findingCode()).isEqualTo("DUPLICATE_NATURAL_KEY");
        assertThat(report.findings().stream().filter(f -> "INVALID_DATE".equals(f.code())).count())
                .isEqualTo(HistoricalValidationReport.MAX_FINDINGS_PER_CODE);
        assertThat(report.suppressedFindings())
                .anySatisfy(s -> {
                    assertThat(s.severity()).isEqualTo(FindingSeverity.ERROR);
                    assertThat(s.code()).isEqualTo("INVALID_DATE");
                    assertThat(s.count()).isEqualTo(25);
                });
        assertThat(report.toSummaryText())
                .doesNotContain("S-DUP-999")
                .doesNotContain("S-BAD-0")
                .doesNotContain("not-a-date");
        assertThat(report.toSummaryJson())
                .doesNotContain("S-DUP-999")
                .doesNotContain("S-BAD-0");
    }

    @Test
    void enforcesCsvReaderRowLimitsAndInputStreamValidation() throws Exception {
        String csv = """
                student_sis_id,attendance_date,daily_status,attendance_ratio
                S-1,2024-10-01,present,1.0
                S-2,2024-10-02,present,1.0
                S-3,2024-10-03,present,1.0
                """;
        CsvReader.Limits tightLimits = new CsvReader.Limits(2, 10_000, 32);
        HistoricalCsvValidator validator = new HistoricalCsvValidator(
                List.of(SAMPLE_ATTENDANCE_SPEC), tightLimits, 1_000_000L);

        HistoricalValidationReport report = validator.validate(
                SAMPLE_ATTENDANCE_SPEC,
                "over_limit.csv",
                new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)));

        assertThat(report.isReady()).isFalse();
        assertThat(report.errors())
                .extracting(HistoricalValidationReport.Finding::code)
                .contains("CSV_FORMAT_ERROR");
    }

    @Test
    void rowSpecHelpersValidateSchoolYearsDatesDecimalsAndBooleans() {
        assertThat(HistoricalRowSpec.isValidSchoolYear("2024-2025")).isTrue();
        assertThat(HistoricalRowSpec.isValidSchoolYear("2024-25")).isTrue();
        assertThat(HistoricalRowSpec.isValidSchoolYear("2024-2026")).isFalse();
        assertThat(HistoricalRowSpec.isValidSchoolYear("2024-26")).isFalse();

        assertThat(HistoricalRowSpec.parseDate("2024-02-29")).contains(LocalDate.of(2024, 2, 29));
        assertThat(HistoricalRowSpec.parseDate("2023-02-29")).isEmpty();
        assertThat(HistoricalRowSpec.parseDate("9/5/2024")).contains(LocalDate.of(2024, 9, 5));

        assertThat(HistoricalRowSpec.parseDecimal("98.500")).map(HistoricalRowSpec::canonicalDecimal).contains("98.5");
        assertThat(HistoricalRowSpec.parseDecimal("1e500")).isEmpty();

        assertThat(HistoricalRowSpec.parseBoolean("yes")).contains(true);
        assertThat(HistoricalRowSpec.parseBoolean("0")).contains(false);
        assertThat(HistoricalRowSpec.parseBoolean("maybe")).isEmpty();
    }
}
