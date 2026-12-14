package org.hydrogen.spi.counseling;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Pure-computation SPI for state counseling, Educational Development Plan (EDP), Personal Curriculum
 * statutory floor validation, early-literacy intervention (e.g., Michigan Read by Grade Three IRIP),
 * and deterministic Early Warning System (ABC) risk evaluation.
 *
 * <p>Zero external dependencies and zero database/network I/O.
 */
public interface CounselingCompliancePack {

    String RISK_ON_TRACK = "on_track";
    String RISK_WATCH = "watch";
    String RISK_MODERATE = "moderate";
    String RISK_HIGH = "high_risk";

    String BASIS_IEP_MODIFICATION = "iep_modification";
    String BASIS_TRANSFER_STUDENT = "transfer_student";
    String BASIS_ENRICHMENT_SUBSTITUTION = "enrichment_substitution";
    String BASIS_ALGEBRA_II_MODIFICATION = "algebra_ii_modification";
    String BASIS_PE_HEALTH_CTE_SUBSTITUTION = "pe_health_cte_substitution";
    String BASIS_WORLD_LANGUAGE_CTE_SUBSTITUTION = "world_language_cte_substitution";

    record CareerPathwaySpec(String code, String label, String description) {}

    record PersonalCurriculumInput(
            String mmcRequirementArea,
            BigDecimal requiredCredits,
            String modificationBasis,
            boolean hasActiveIep,
            boolean isTransferStudent) {}

    record PersonalCurriculumValidation(
            boolean valid,
            String area,
            BigDecimal requestedCredits,
            BigDecimal statutoryFloorCredits,
            List<String> errors,
            List<String> warnings) {

        public PersonalCurriculumValidation {
            errors = errors == null ? List.of() : List.copyOf(errors);
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    record LiteracyInterventionSpec(
            String programName,
            String statutoryCitation,
            Set<String> eligibleGrades,
            int creationDeadlineDays,
            boolean requiresParentNotification,
            boolean requiresReadAtHomePlan,
            List<String> focusAreas) {

        public LiteracyInterventionSpec {
            eligibleGrades = eligibleGrades == null ? Set.of() : Set.copyOf(eligibleGrades);
            focusAreas = focusAreas == null ? List.of() : List.copyOf(focusAreas);
        }
    }

    record EwsThresholdConfig(
            int chronicAbsenceHighBps,
            int chronicAbsenceModBps,
            int unexcusedStreakDays,
            int tardyCount20d,
            int behaviorMajorHigh,
            BigDecimal behaviorRemovalDaysHigh,
            int failingCoursesHigh,
            int failingCoursesMod,
            BigDecimal gpaDropThreshold) {

        public static EwsThresholdConfig defaults() {
            return new EwsThresholdConfig(
                    1000,
                    500,
                    3,
                    5,
                    2,
                    new BigDecimal("1.00"),
                    2,
                    1,
                    new BigDecimal("0.500"));
        }
    }

    record EwsStudentInput(
            int absenceRateBps,
            int unexcusedStreakDays,
            int tardies20d,
            int majorIncidentCount,
            int minorIncidentCount,
            BigDecimal removalDaysYtd,
            boolean hasActiveIepOr504,
            int failingCourseCount,
            BigDecimal currentGpa,
            BigDecimal priorGpa,
            String mmcStatus,
            String gradeLevel,
            BigDecimal earnedCredits) {}

    record EwsEvaluation(
            String riskTier,
            String attendanceTier,
            String behaviorTier,
            String courseTier,
            boolean mdrProximityWarning,
            List<String> reasons) {

        public EwsEvaluation {
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }
    }

    /** Official state career pathways for Educational Development Plans. */
    List<CareerPathwaySpec> careerPathways();

    /** Normalized grade codes (e.g. {@code 07..12}) for which an EDP is statutorily required. */
    Set<String> requiredEdpGrades();

    /** Whether state law requires an annual review of each active EDP. */
    default boolean requiresAnnualEdpReview() {
        return true;
    }

    /** Validates a Personal Curriculum credit modification against state statutory floors. */
    PersonalCurriculumValidation validatePersonalCurriculum(PersonalCurriculumInput input);

    /** Optional early-literacy intervention specification (e.g., Michigan K-3 Read by Grade Three IRIP). */
    Optional<LiteracyInterventionSpec> earlyLiteracySpec();

    /** Computes the statutory creation deadline for an early-literacy plan given the identification date. */
    default LocalDate iripCreationDeadline(LocalDate identifiedOn) {
        if (identifiedOn == null) {
            return null;
        }
        int days = earlyLiteracySpec().map(LiteracyInterventionSpec::creationDeadlineDays).orElse(30);
        return identifiedOn.plusDays(days);
    }

    /** Deterministic ABC (Attendance, Behavior, Course Performance) Early Warning System evaluation. */
    EwsEvaluation evaluateEws(EwsStudentInput input, EwsThresholdConfig config);
}
