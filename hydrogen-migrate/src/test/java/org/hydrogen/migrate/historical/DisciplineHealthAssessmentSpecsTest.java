package org.hydrogen.migrate.historical;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.hydrogen.migrate.historical.HistoricalRowSpec.FindingSeverity;
import org.hydrogen.migrate.historical.HistoricalValidationReport.Finding;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Pure-JVM unit tests for {@link DisciplineHealthAssessmentSpecs} covering all four historical migration
 * specifications ({@code DISCIPLINE}, {@code HEALTH_IMMUNIZATION}, {@code HEALTH_ALERT}, {@code ASSESSMENT}),
 * strict {@code BigDecimal} / percentile / date / enum enforcement, PII-free findings, and hard Tier-3
 * clinical-note column rejection.
 */
class DisciplineHealthAssessmentSpecsTest {

    private final HistoricalCsvValidator validator =
            new HistoricalCsvValidator(DisciplineHealthAssessmentSpecs.allSpecs());

    @Test
    void registersAllFourCanonicalDomainSpecs() {
        assertThat(DisciplineHealthAssessmentSpecs.allSpecs())
                .extracting(HistoricalRowSpec::domain)
                .containsExactly(
                        HistoricalDomain.DISCIPLINE,
                        HistoricalDomain.HEALTH_IMMUNIZATION,
                        HistoricalDomain.HEALTH_ALERT,
                        HistoricalDomain.ASSESSMENT);
        assertThat(validator.registeredDomains()).containsExactlyInAnyOrder(
                HistoricalDomain.DISCIPLINE,
                HistoricalDomain.HEALTH_IMMUNIZATION,
                HistoricalDomain.HEALTH_ALERT,
                HistoricalDomain.ASSESSMENT);
    }

    // ---- DISCIPLINE ------------------------------------------------------------------------------------

    @Test
    void disciplineSpecValidatesMultiParticipantIncidentsAndActionsAndFlagsMdrWarning() {
        String csv = """
                incident_number,student_sis_id,school_year,occurred_on,location_code,behavior_code,severity,participant_role,seclusion_used,restraint_used,status,summary,parent_notified,parent_notification_method,action_type,removal_days,action_starts_on,action_ends_on,idea_mdr_required,action_status
                INC-2024-001,S-100,2024-2025,2024-10-14,hallway,fighting,major,offender,false,false,closed,Hallway altercation,true,phone,out_of_school_suspension,2.50,2024-10-15,2024-10-17,false,executed
                INC-2024-001,S-101,2024-25,10/14/2024,hallway,fighting,major,victim,0,0,closed,Hallway altercation,yes,email,,,,,,
                INC-2024-002,S-102,2024-2025,2024-11-01,classroom,disruption,major,offender,false,false,resolved,Repeated disruption,true,letter,out_of_school_suspension,10.00,2024-11-04,2024-11-15,false,pending_mdr_hold
                """;

        HistoricalValidationReport report = validator.validate(
                HistoricalDomain.DISCIPLINE, "discipline_2024.csv", csv.getBytes(StandardCharsets.UTF_8));

        assertThat(report.isReady()).isTrue();
        assertThat(report.totalRows()).isEqualTo(3);
        assertThat(report.validRows()).isEqualTo(2);
        assertThat(report.warningRows()).isEqualTo(1);
        assertThat(report.errorRows()).isZero();
        assertThat(report.warnings())
                .extracting(Finding::code)
                .containsExactly("MDR_REVIEW_RECOMMENDED");
        assertThat(report.rows().get(0).canonicalPayload().get("removal_days")).isEqualTo("2.50");
        assertThat(report.rows().get(1).canonicalPayload().get("school_year")).isEqualTo("2024-2025");
        assertThat(report.rows().get(1).canonicalPayload().get("occurred_on")).isEqualTo("2024-10-14");
    }

    @Test
    void disciplineSpecRejectsInvalidEnumsNegativeOrOverScaleRemovalDaysAndInvertedDatesWithoutLeakingPii() {
        String csv = """
                incident_number,student_sis_id,school_year,occurred_on,location_code,behavior_code,severity,participant_role,action_type,removal_days,action_starts_on,action_ends_on,action_status
                INC-BAD-1,S-SECRET-1,2024-2025,2024-10-14,roof,unknown_behavior,extreme,bystander,bad_action,-1.00,2024-10-20,2024-10-15,unknown_status
                INC-BAD-2,S-SECRET-2,2024-2025,2024-10-14,classroom,disruption,minor,offender,detention,1.234,2024-10-15,2024-10-15,executed
                INC-BAD-3,S-SECRET-3,2024-2025,2024-10-14,classroom,disruption,minor,offender,,2.00,,,
                """;

        HistoricalValidationReport report = validator.validate(
                HistoricalDomain.DISCIPLINE, "discipline_bad.csv", csv.getBytes(StandardCharsets.UTF_8));

        assertThat(report.isReady()).isFalse();
        assertThat(report.errorRows()).isEqualTo(3);
        assertThat(report.errors())
                .extracting(Finding::code)
                .contains(
                        "INVALID_LOCATION_CODE",
                        "INVALID_BEHAVIOR_CODE",
                        "INVALID_SEVERITY",
                        "INVALID_PARTICIPANT_ROLE",
                        "INVALID_ACTION_TYPE",
                        "OUT_OF_RANGE",
                        "INVALID_DATE_RANGE",
                        "INVALID_ACTION_STATUS",
                        "INVALID_DECIMAL_SCALE",
                        "MISSING_ACTION_TYPE");
        assertThat(report.toSummaryText())
                .doesNotContain("S-SECRET-1")
                .doesNotContain("S-SECRET-2")
                .doesNotContain("S-SECRET-3")
                .doesNotContain("INC-BAD-1");
        assertThat(report.toSummaryJson())
                .doesNotContain("S-SECRET-1")
                .doesNotContain("INC-BAD-1");
    }

    // ---- HEALTH_IMMUNIZATION ---------------------------------------------------------------------------

    @Test
    void healthImmunizationSpecAcceptsDosesAndWaiversAndCanonicalizesWaiverJson() {
        String csv = """
                record_type,student_sis_id,cvx_code,vaccine_group,administered_on,dose_number,source,school_year,waiver_type,exempted_vaccine_groups,lhd_certified,lhd_jurisdiction_code,lhd_certified_on,lhd_certificate_number,effective_on,expires_on,cohort_milestone
                dose,S-200,03,mmr,2020-08-15,1,,,,,,,,,,,
                waiver,S-201,,,,,,2024-25,nonmedical_philosophical,varicella;mmr,true,MI-WAYNE,2024-08-20,LHD-2024-99,2024-09-01,2025-06-30,kindergarten
                waiver,S-202,,,,,,2024-2025,medical,"[""DTAP_TDAP"",""POLIO""]",false,,,,2024-09-01,,grade_7
                """;

        HistoricalValidationReport report = validator.validate(
                HistoricalDomain.HEALTH_IMMUNIZATION, "immunizations.csv", csv.getBytes(StandardCharsets.UTF_8));

        assertThat(report.isReady()).isTrue();
        assertThat(report.totalRows()).isEqualTo(3);
        assertThat(report.validRows()).isEqualTo(3);
        assertThat(report.rows().get(0).canonicalPayload().get("source")).isEqualTo("transfer_record");
        assertThat(report.rows().get(0).canonicalPayload().get("vaccine_group")).isEqualTo("MMR");
        assertThat(report.rows().get(1).canonicalPayload().get("exempted_vaccine_groups_json"))
                .isEqualTo("[\"MMR\",\"VARICELLA\"]");
        assertThat(report.rows().get(2).canonicalPayload().get("exempted_vaccine_groups_json"))
                .isEqualTo("[\"DTAP_TDAP\",\"POLIO\"]");
    }

    @Test
    void healthImmunizationSpecEnforcesLhdCertificationAndDoseBounds() {
        String csv = """
                record_type,student_sis_id,cvx_code,vaccine_group,administered_on,dose_number,source,school_year,waiver_type,exempted_vaccine_groups,lhd_certified,lhd_jurisdiction_code,lhd_certified_on,effective_on,expires_on
                dose,S-210,03,INVALID_GRP,2020-08-15,15,unknown_src,,,,,,,,
                waiver,S-211,,,,,,2024-2025,nonmedical_religious,MMR,true,,,2024-09-01,2024-08-01
                """;

        HistoricalValidationReport report = validator.validate(
                HistoricalDomain.HEALTH_IMMUNIZATION, "imm_bad.csv", csv.getBytes(StandardCharsets.UTF_8));

        assertThat(report.isReady()).isFalse();
        assertThat(report.errorRows()).isEqualTo(2);
        assertThat(report.errors())
                .extracting(Finding::code)
                .contains(
                        "INVALID_VACCINE_GROUP",
                        "OUT_OF_RANGE",
                        "INVALID_SOURCE",
                        "MISSING_LHD_JURISDICTION",
                        "MISSING_LHD_CERTIFIED_ON",
                        "INVALID_DATE_RANGE");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "clinical_note",
            "clinical_notes",
            "diagnosis",
            "diagnosis_code",
            "icd10",
            "chart_note",
            "chart_notes",
            "health_clinical_notes",
            "nurse_clinical_notes",
            "soap_notes",
            "body_ciphertext"
    })
    void healthImmunizationSpecHardRefusesClinicalDiagnosisAndChartColumns(String bannedColumn) {
        String csv = "record_type,student_sis_id,cvx_code,vaccine_group,administered_on," + bannedColumn + "\n"
                + "dose,S-900,03,MMR,2021-05-01,Private clinician note\n";

        HistoricalValidationReport report = validator.validate(
                HistoricalDomain.HEALTH_IMMUNIZATION, "banned_imm.csv", csv.getBytes(StandardCharsets.UTF_8));

        assertThat(report.isReady()).isFalse();
        assertThat(report.totalRows()).isZero();
        assertThat(report.errors())
                .anySatisfy(f -> {
                    assertThat(f.severity()).isEqualTo(FindingSeverity.ERROR);
                    assertThat(f.code()).isEqualTo("BANNED_CLINICAL_COLUMN");
                    assertThat(f.field()).isEqualTo(bannedColumn);
                });
        assertThat(report.toSummaryText())
                .doesNotContain("Private clinician note")
                .doesNotContain("S-900");
    }

    // ---- HEALTH_ALERT ----------------------------------------------------------------------------------

    @Test
    void healthAlertSpecAcceptsTier1LifeSafetyAlertsAndDerivesCompactLabelAndAllergenJson() {
        String csv = """
                student_sis_id,alert_category,severity,chip_label,action_summary,rescue_med_location,applies_to_host_schools,applies_to_transportation,applies_to_cafeteria,allergen_tags,active,effective_on,review_due_on
                S-300,severe_allergy,life_threatening,Peanut Anaphylaxis - Severe Allergy,Administer epinephrine auto-injector immediately and call 911,Clinic cabinet A,true,true,true,peanuts;tree_nuts,true,2024-09-01,2025-09-01
                S-301,asthma,high,Asthma Inhaler,Allow immediate albuterol rescue inhaler access,Nurse station,true,false,false,,true,2024-09-01,2025-09-01
                """;

        HistoricalValidationReport report = validator.validate(
                HistoricalDomain.HEALTH_ALERT, "alerts.csv", csv.getBytes(StandardCharsets.UTF_8));

        assertThat(report.isReady()).isTrue();
        assertThat(report.validRows()).isEqualTo(2);
        assertThat(report.rows().get(0).canonicalPayload().get("compact_chip_label")).hasSize(24);
        assertThat(report.rows().get(0).canonicalPayload().get("allergen_tags_json"))
                .isEqualTo("[\"peanuts\",\"tree_nuts\"]");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "clinical_note",
            "clinical_notes",
            "diagnosis",
            "chart_note",
            "health_clinical_notes",
            "physician_notes"
    })
    void healthAlertSpecHardRefusesClinicalDiagnosisAndChartColumns(String bannedColumn) {
        String csv = "student_sis_id,alert_category,severity,chip_label,action_summary," + bannedColumn + "\n"
                + "S-305,asthma,high,Asthma,Rescue inhaler,Restricted medical narrative\n";

        HistoricalValidationReport report = validator.validate(
                HistoricalDomain.HEALTH_ALERT, "banned_alert.csv", csv.getBytes(StandardCharsets.UTF_8));

        assertThat(report.isReady()).isFalse();
        assertThat(report.totalRows()).isZero();
        assertThat(report.errors())
                .extracting(Finding::code)
                .contains("BANNED_CLINICAL_COLUMN");
        assertThat(report.toSummaryText()).doesNotContain("Restricted medical narrative");
    }

    // ---- ASSESSMENT ------------------------------------------------------------------------------------

    @Test
    void assessmentSpecValidatesScoresPercentilesRbg3AndProducesOrderIndependentDigest() {
        String csvA = """
                student_sis_id,assessment_family,subject_area,administration_window,administered_on,grade_tested,scale_score,percentile,proficiency_level,growth_percentile,lexile_score,rbg3_flagged,school_year
                S-400,m_step,ELA,summative,2024-05-03,03,1275.50,24,not_proficient,38,520,true,2023-2024
                S-401,wida_screener,ELP,fall,2024-09-18,04,310.0,62,proficient,,,false,2024-25
                """;
        String csvB = """
                school_year,rbg3_flagged,lexile_score,growth_percentile,proficiency_level,percentile,scale_score,grade_tested,administered_on,administration_window,subject_area,assessment_family,student_sis_id
                2024-2025,0,,,proficient,62,310.00,04,9/18/2024,fall,ELP,wida_screener,S-401
                2023-2024,yes,520,38,not_proficient,24,1275.5,03,2024-05-03,summative,ELA,m_step,S-400
                """;

        HistoricalValidationReport reportA = validator.validate(
                HistoricalDomain.ASSESSMENT, "assess_a.csv", csvA.getBytes(StandardCharsets.UTF_8));
        HistoricalValidationReport reportB = validator.validate(
                HistoricalDomain.ASSESSMENT, "assess_b.csv", csvB.getBytes(StandardCharsets.UTF_8));

        assertThat(reportA.isReady()).isTrue();
        assertThat(reportB.isReady()).isTrue();
        assertThat(reportA.validRows()).isEqualTo(2);
        assertThat(reportA.canonicalDigestSha256()).isEqualTo(reportB.canonicalDigestSha256());
        assertThat(reportA.rows().get(0).canonicalPayload().get("scale_score")).isEqualTo("1275.50");
        assertThat(reportA.rows().get(1).canonicalPayload().get("scale_score")).isEqualTo("310.00");
    }

    @Test
    void assessmentSpecRejectsOutOfRangePercentilesInvalidScaleScoreAndBadEnums() {
        String csv = """
                student_sis_id,assessment_family,subject_area,administration_window,administered_on,grade_tested,scale_score,percentile,proficiency_level,growth_percentile,lexile_score
                S-410,unknown_test,ELA,midyear,2024-05-03,03,1275.555,0,passing,100,9999
                S-411,nwea_map,Math,spring,2024-05-04,05,not_numeric,100,proficient,-5,abc
                """;

        HistoricalValidationReport report = validator.validate(
                HistoricalDomain.ASSESSMENT, "assess_bad.csv", csv.getBytes(StandardCharsets.UTF_8));

        assertThat(report.isReady()).isFalse();
        assertThat(report.errorRows()).isEqualTo(2);
        assertThat(report.errors())
                .extracting(Finding::code)
                .contains(
                        "INVALID_ASSESSMENT_FAMILY",
                        "INVALID_ADMINISTRATION_WINDOW",
                        "INVALID_DECIMAL_SCALE",
                        "INVALID_DECIMAL",
                        "OUT_OF_RANGE",
                        "INVALID_PROFICIENCY_LEVEL");
        assertThat(report.toSummaryJson())
                .doesNotContain("S-410")
                .doesNotContain("S-411");
    }

    @Test
    void assessmentSpecDetectsDuplicateNaturalKeysWithinSameFile() {
        String csv = """
                student_sis_id,assessment_family,subject_area,administration_window,administered_on,grade_tested,scale_score,percentile,proficiency_level
                S-420,m_step,Math,summative,2024-05-10,04,1420.00,72,proficient
                S-420,M_STEP,math,SUMMATIVE,5/10/2024,04,1425.00,75,proficient
                """;

        HistoricalValidationReport report = validator.validate(
                HistoricalDomain.ASSESSMENT, "assess_dup.csv", csv.getBytes(StandardCharsets.UTF_8));

        assertThat(report.isReady()).isFalse();
        assertThat(report.validRows()).isEqualTo(1);
        assertThat(report.errorRows()).isEqualTo(1);
        assertThat(report.errors())
                .extracting(Finding::code)
                .containsExactly("DUPLICATE_NATURAL_KEY");
    }

    @Test
    void specsByDomainCoversAllFourDomains() {
        assertThat(DisciplineHealthAssessmentSpecs.specsByDomain().keySet())
                .containsExactlyInAnyOrderElementsOf(List.of(
                        HistoricalDomain.DISCIPLINE,
                        HistoricalDomain.HEALTH_IMMUNIZATION,
                        HistoricalDomain.HEALTH_ALERT,
                        HistoricalDomain.ASSESSMENT));
    }
}
