package org.hydrogen.state.mi.counseling;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.hydrogen.spi.counseling.CounselingCompliancePack;
import org.hydrogen.spi.counseling.CounselingCompliancePack.EwsEvaluation;
import org.hydrogen.spi.counseling.CounselingCompliancePack.EwsStudentInput;
import org.hydrogen.spi.counseling.CounselingCompliancePack.EwsThresholdConfig;
import org.hydrogen.spi.counseling.CounselingCompliancePack.PersonalCurriculumInput;
import org.hydrogen.spi.counseling.CounselingCompliancePack.PersonalCurriculumValidation;
import org.junit.jupiter.api.Test;

/** Pure-Java unit proof for Michigan 7-12 EDP pathways, MCL 380.1278b(5) Personal Curriculum floors, IRIP, and EWS. */
class MichiganCounselingPackTest {

    private final MichiganCounselingPack pack = new MichiganCounselingPack();

    @Test
    void exposesSixMichiganCareerPathwaysGrades7To12AndK3IripSpec() {
        assertThat(pack.careerPathways()).hasSize(6);
        assertThat(pack.careerPathways())
                .extracting(CounselingCompliancePack.CareerPathwaySpec::code)
                .containsExactly(
                        "arts_communication",
                        "business_management_tech",
                        "engineering_manufacturing",
                        "health_sciences",
                        "human_services",
                        "natural_resources_agriscience");
        assertThat(pack.requiredEdpGrades()).containsExactlyInAnyOrder("07", "08", "09", "10", "11", "12");
        assertThat(pack.requiresAnnualEdpReview()).isTrue();

        var irip = pack.earlyLiteracySpec().orElseThrow();
        assertThat(irip.statutoryCitation()).isEqualTo("MCL 380.1280f");
        assertThat(irip.creationDeadlineDays()).isEqualTo(30);
        assertThat(irip.eligibleGrades()).containsExactlyInAnyOrder("K", "01", "02", "03");
        assertThat(pack.iripCreationDeadline(LocalDate.of(2026, 9, 15)))
                .isEqualTo(LocalDate.of(2026, 10, 15));
    }

    @Test
    void validatesPersonalCurriculumStatutoryFloorsUnderMcl3801278b5() {
        // Valid Algebra II modification to 3.50 credits with senior-year math reminder.
        PersonalCurriculumValidation mathValid = pack.validatePersonalCurriculum(
                new PersonalCurriculumInput("math", new BigDecimal("3.50"),
                        CounselingCompliancePack.BASIS_ALGEBRA_II_MODIFICATION, false, false));
        assertThat(mathValid.valid()).isTrue();
        assertThat(mathValid.statutoryFloorCredits()).isEqualByComparingTo("3.50");
        assertThat(mathValid.warnings()).anyMatch(w -> w.contains("final year"));

        // Illegal ELA reduction below 4.00 without IEP or transfer basis.
        PersonalCurriculumValidation elaIllegal = pack.validatePersonalCurriculum(
                new PersonalCurriculumInput("ela", new BigDecimal("2.00"),
                        CounselingCompliancePack.BASIS_ENRICHMENT_SUBSTITUTION, false, false));
        assertThat(elaIllegal.valid()).isFalse();
        assertThat(elaIllegal.errors()).anyMatch(e -> e.contains("English Language Arts"));

        // Valid ELA reduction with active IEP modification basis.
        PersonalCurriculumValidation elaIep = pack.validatePersonalCurriculum(
                new PersonalCurriculumInput("ela", new BigDecimal("3.00"),
                        CounselingCompliancePack.BASIS_IEP_MODIFICATION, true, false));
        assertThat(elaIep.valid()).isTrue();

        // IEP basis without active IEP is rejected.
        PersonalCurriculumValidation iepMissing = pack.validatePersonalCurriculum(
                new PersonalCurriculumInput("math", new BigDecimal("2.50"),
                        CounselingCompliancePack.BASIS_IEP_MODIFICATION, false, false));
        assertThat(iepMissing.valid()).isFalse();
        assertThat(iepMissing.errors()).anyMatch(e -> e.contains("active IEP"));

        // Social studies enrichment substitution allowed down to 2.00, rejected at 1.50.
        assertThat(pack.validatePersonalCurriculum(new PersonalCurriculumInput(
                "social_studies", new BigDecimal("2.00"),
                CounselingCompliancePack.BASIS_ENRICHMENT_SUBSTITUTION, false, false)).valid()).isTrue();
        assertThat(pack.validatePersonalCurriculum(new PersonalCurriculumInput(
                "social_studies", new BigDecimal("1.50"),
                CounselingCompliancePack.BASIS_ENRICHMENT_SUBSTITUTION, false, false)).valid()).isFalse();

        // World language CTE substitution allowed down to 1.00, rejected at 0.50.
        assertThat(pack.validatePersonalCurriculum(new PersonalCurriculumInput(
                "world_language", new BigDecimal("1.00"),
                CounselingCompliancePack.BASIS_WORLD_LANGUAGE_CTE_SUBSTITUTION, false, false)).valid()).isTrue();
        assertThat(pack.validatePersonalCurriculum(new PersonalCurriculumInput(
                "world_language", new BigDecimal("0.50"),
                CounselingCompliancePack.BASIS_WORLD_LANGUAGE_CTE_SUBSTITUTION, false, false)).valid()).isFalse();
    }

    @Test
    void evaluatesDeterministicAbcEarlyWarningAndMdrProximity() {
        EwsThresholdConfig cfg = EwsThresholdConfig.defaults();

        EwsEvaluation highRisk = pack.evaluateEws(new EwsStudentInput(
                1050, 2, 1, 2, 0, new BigDecimal("7.50"), true,
                2, new BigDecimal("1.800"), new BigDecimal("2.600"),
                "action_needed", "11", new BigDecimal("9.00")), cfg);
        assertThat(highRisk.riskTier()).isEqualTo(CounselingCompliancePack.RISK_HIGH);
        assertThat(highRisk.attendanceTier()).isEqualTo(CounselingCompliancePack.RISK_HIGH);
        assertThat(highRisk.behaviorTier()).isEqualTo(CounselingCompliancePack.RISK_HIGH);
        assertThat(highRisk.courseTier()).isEqualTo(CounselingCompliancePack.RISK_HIGH);
        assertThat(highRisk.mdrProximityWarning()).isTrue();
        assertThat(highRisk.reasons()).anyMatch(r -> r.contains("MDR proximity"));

        EwsEvaluation onTrack = pack.evaluateEws(new EwsStudentInput(
                200, 0, 1, 0, 0, new BigDecimal("0.00"), false,
                0, new BigDecimal("3.400"), new BigDecimal("3.300"),
                "on_track", "10", new BigDecimal("7.00")), cfg);
        assertThat(onTrack.riskTier()).isEqualTo(CounselingCompliancePack.RISK_ON_TRACK);
        assertThat(onTrack.mdrProximityWarning()).isFalse();
        assertThat(onTrack.reasons()).isEmpty();
    }
}
