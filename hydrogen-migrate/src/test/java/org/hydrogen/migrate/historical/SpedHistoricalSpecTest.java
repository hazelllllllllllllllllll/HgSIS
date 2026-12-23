package org.hydrogen.migrate.historical;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.hydrogen.migrate.historical.HistoricalRowSpec.FindingSeverity;
import org.junit.jupiter.api.Test;

/**
 * Pure-JVM unit tests for {@link SpedHistoricalSpec} covering {@code SPED_PLAN} and
 * {@code SPED_SERVICE_MINUTES} validation, canonicalization, MARSE date checks, {@code DECIMAL(6,2)}
 * precision, and Tier-3 clinical-note column refusal.
 */
class SpedHistoricalSpecTest {

    private final HistoricalCsvValidator validator = new HistoricalCsvValidator(SpedHistoricalSpec.allSpecs());

    @Test
    void allSpecsRegistersBothSpedDomains() {
        assertThat(SpedHistoricalSpec.allSpecs()).hasSize(2);
        assertThat(validator.registeredDomains())
                .containsExactlyInAnyOrder(HistoricalDomain.SPED_PLAN, HistoricalDomain.SPED_SERVICE_MINUTES);
    }

    @Test
    void validSpedPlanCsvWithMarseDatesAndAccommodationsPassesCleanly() {
        String csv = """
                student_sis_id,plan_type,status,effective_on,annual_review_due_on,reeval_due_on,primary_disability_code,lre_code,lre_gen_ed_pct,fape_notice_due_on,parent_consent_due_on,implementation_due_on,accommodation_category,accommodation_description,accommodation_scope
                S-9001,IEP,active,2025-09-10,2026-09-09,2028-09-09,SLD,LRE-80,82.5,2025-09-19,2025-09-24,2025-10-01,testing,Extended time 1.5x on assessments,state_assessment
                S-9002,504,active,09/15/2025,09/14/2026,,OHI,,100,,,,instructional,Preferential front-row seating,classroom
                """;

        HistoricalValidationReport report = validator.validate(
                HistoricalDomain.SPED_PLAN,
                "historical_sped_plans.csv",
                csv.getBytes(StandardCharsets.UTF_8));

        assertThat(report.isReady()).isTrue();
        assertThat(report.totalRows()).isEqualTo(2);
        assertThat(report.validRows()).isEqualTo(2);
        assertThat(report.errorRows()).isZero();
        assertThat(report.warningRows()).isZero();
        assertThat(report.rows().get(0).canonicalPayload())
                .containsEntry("plan_type", "iep")
                .containsEntry("lre_gen_ed_pct", "82.50")
                .containsEntry("fape_notice_due_on", "2025-09-19");
        assertThat(report.rows().get(1).canonicalPayload())
                .containsEntry("plan_type", "plan_504")
                .containsEntry("effective_on", "2025-09-15")
                .containsEntry("lre_gen_ed_pct", "100.00");
    }

    @Test
    void hardRejectsTier3ClinicalNoteColumnsForBothSpedDomains() {
        List<String> forbiddenCols = List.of(
                "clinical_note",
                "clinical_notes",
                "plan_clinical_notes",
                "psych_eval",
                "therapy_notes",
                "meeting_notes",
                "met_report",
                "body_ciphertext");

        for (String col : forbiddenCols) {
            String planCsv = "student_sis_id,plan_type,effective_on," + col + "\n"
                    + "S-9001,iep,2025-09-10,Confidential note\n";
            HistoricalValidationReport planReport = validator.validate(
                    HistoricalDomain.SPED_PLAN, "bad.csv", planCsv.getBytes(StandardCharsets.UTF_8));
            assertThat(planReport.isReady()).as("plan column " + col).isFalse();
            assertThat(planReport.findings())
                    .anyMatch(f -> f.code().equals("BANNED_CLINICAL_COLUMN") && f.field().equals(col));

            String svcCsv = "student_sis_id,plan_type,plan_effective_on,service_type,minutes_per_period,frequency_unit," + col + "\n"
                    + "S-9001,iep,2025-09-10,Speech Therapy,45.00,week,Confidential\n";
            HistoricalValidationReport svcReport = validator.validate(
                    HistoricalDomain.SPED_SERVICE_MINUTES, "bad_svc.csv", svcCsv.getBytes(StandardCharsets.UTF_8));
            assertThat(svcReport.isReady()).as("service column " + col).isFalse();
            assertThat(svcReport.findings())
                    .anyMatch(f -> f.code().equals("BANNED_CLINICAL_COLUMN") && f.field().equals(col));
        }
    }

    @Test
    void flagsInvalidSpedPlanValuesWithoutLeakingStudentPii() {
        String csv = """
                student_sis_id,plan_type,status,effective_on,annual_review_due_on,lre_gen_ed_pct,accommodation_category,accommodation_description
                S-SECRET-888,unknown_plan,bogus,2025-09-10,2025-01-01,105.00,testing,
                S-WARN-999,iep,active,2025-09-10,,50.00,,
                """;

        HistoricalValidationReport report = validator.validate(
                HistoricalDomain.SPED_PLAN, "errors.csv", csv.getBytes(StandardCharsets.UTF_8));

        assertThat(report.isReady()).isFalse();
        assertThat(report.errorRows()).isEqualTo(1);
        assertThat(report.warningRows()).isEqualTo(1);
        assertThat(report.findings())
                .extracting(HistoricalValidationReport.Finding::code)
                .contains("INVALID_PLAN_TYPE", "INVALID_STATUS", "INVALID_DATE_ORDER",
                        "OUT_OF_RANGE", "INCOMPLETE_ACCOMMODATION", "MISSING_ANNUAL_REVIEW_DATE");

        // Findings and summary text must remain strictly PII-free.
        assertThat(report.toSummaryText())
                .doesNotContain("S-SECRET-888")
                .doesNotContain("S-WARN-999");
        assertThat(report.toSummaryJson())
                .doesNotContain("S-SECRET-888")
                .doesNotContain("S-WARN-999");
    }

    @Test
    void validatesSpedServiceMinutesPrecisionFrequencyAndDateOrder() {
        String validCsv = """
                student_sis_id,plan_type,plan_effective_on,service_type,minutes_per_period,frequency_unit,provider_role,setting,service_category,provider_discipline,starts_on,ends_on
                S-9001,iep,2025-09-10,Speech-Language Therapy,45.5,week,Speech-Language Pathologist,Therapy Room,related_service,slp,2025-09-10,2026-06-12
                S-9001,iep,2025-09-10,Resource Room Math,150,week,Special Education Teacher,Resource Room,special_ed_instruction,resource,2025-09-10,2026-06-12
                """;

        HistoricalValidationReport ok = validator.validate(
                HistoricalDomain.SPED_SERVICE_MINUTES,
                "service_minutes.csv",
                validCsv.getBytes(StandardCharsets.UTF_8));
        assertThat(ok.isReady()).isTrue();
        assertThat(ok.validRows()).isEqualTo(2);
        assertThat(ok.rows().get(0).canonicalPayload()).containsEntry("minutes_per_period", "45.50");
        assertThat(ok.rows().get(1).canonicalPayload()).containsEntry("minutes_per_period", "150.00");

        String badCsv = """
                student_sis_id,plan_type,plan_effective_on,service_type,minutes_per_period,frequency_unit,starts_on,ends_on
                S-9001,iep,2025-09-10,Speech Therapy,45.125,daily,2026-06-01,2025-09-01
                S-9001,iep,2025-09-10,Consult,0,month,,
                """;
        HistoricalValidationReport bad = validator.validate(
                HistoricalDomain.SPED_SERVICE_MINUTES,
                "service_minutes_bad.csv",
                badCsv.getBytes(StandardCharsets.UTF_8));
        assertThat(bad.isReady()).isFalse();
        assertThat(bad.errorRows()).isEqualTo(1);
        assertThat(bad.warningRows()).isEqualTo(1);
        assertThat(bad.findings())
                .anyMatch(f -> f.severity() == FindingSeverity.ERROR && f.code().equals("EXCESSIVE_DECIMAL_SCALE"))
                .anyMatch(f -> f.severity() == FindingSeverity.ERROR && f.code().equals("INVALID_FREQUENCY_UNIT"))
                .anyMatch(f -> f.severity() == FindingSeverity.ERROR && f.code().equals("INVALID_DATE_ORDER"))
                .anyMatch(f -> f.severity() == FindingSeverity.WARNING && f.code().equals("ZERO_SERVICE_MINUTES"));
    }

    @Test
    void detectsDuplicateNaturalKeysAcrossReorderedDates() {
        String dupCsv = """
                student_sis_id,plan_type,effective_on,annual_review_due_on
                S-9001,iep,2025-09-10,2026-09-09
                S-9001,IEP,09/10/2025,2026-09-09
                """;
        HistoricalValidationReport report = validator.validate(
                HistoricalDomain.SPED_PLAN, "dups.csv", dupCsv.getBytes(StandardCharsets.UTF_8));
        assertThat(report.isReady()).isFalse();
        assertThat(report.errorRows()).isEqualTo(1);
        assertThat(report.findings()).anyMatch(f -> f.code().equals("DUPLICATE_NATURAL_KEY"));
    }
}
