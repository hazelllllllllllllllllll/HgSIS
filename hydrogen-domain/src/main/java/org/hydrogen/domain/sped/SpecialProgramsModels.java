package org.hydrogen.domain.sped;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable Phase 1 domain records and commands for the Special Programs Suite
 * (IDEA Part B IEP, Section 504, Child Find Referrals, REED/MET Evaluations,
 * Compliance Meetings, 7-Element PWNs, Procedural Safeguards, Consent Signatures,
 * FBA/BIP Behavior Plans, IDEA 10-Day MDR Reviews, Compliance Deadlines, and
 * Parent/Adult-Student Portal Special Programs summaries).
 */
public final class SpecialProgramsModels {

    private SpecialProgramsModels() {}

    // ---- District Settings & Calendar Window -----------------------------------------------------------

    public record SpedDistrictSettings(
            int referralResponseSchoolDays,
            int evalConsentSchoolDays,
            int evalFederalCalendarDays,
            int annualReviewWarnDays,
            int annualReviewEarlyWarnDays,
            int triennialWarnDays,
            BigDecimal mdrApproachingRemovalDays,
            BigDecimal mdrTriggerRemovalDays,
            int transitionMinAge,
            boolean allowPortalEsignature,
            boolean medicaidSbsEnabled,
            String districtMedicaidNpi,
            String districtIsdCode,
            boolean elProgramEnabled,
            boolean stabilityLiaisonEnabled,
            boolean giftedTitleIEnabled,
            Long updatedByUserId,
            Instant updatedAt) {

        public static SpedDistrictSettings defaults() {
            return new SpedDistrictSettings(
                    10,
                    30,
                    60,
                    30,
                    60,
                    90,
                    new BigDecimal("7.00"),
                    new BigDecimal("10.00"),
                    16,
                    true,
                    false,
                    null,
                    null,
                    true,
                    true,
                    true,
                    null,
                    null);
        }
    }

    public record UpdateSpedDistrictSettingsCommand(
            int referralResponseSchoolDays,
            int evalConsentSchoolDays,
            int evalFederalCalendarDays,
            int annualReviewWarnDays,
            int annualReviewEarlyWarnDays,
            int triennialWarnDays,
            BigDecimal mdrApproachingRemovalDays,
            BigDecimal mdrTriggerRemovalDays,
            int transitionMinAge,
            boolean allowPortalEsignature,
            boolean medicaidSbsEnabled,
            String districtMedicaidNpi,
            String districtIsdCode,
            boolean elProgramEnabled,
            boolean stabilityLiaisonEnabled,
            boolean giftedTitleIEnabled) {}

    public record DistrictCalendarWindow(
            Set<LocalDate> instructionalDates,
            Set<LocalDate> nonSchoolDates) {

        public DistrictCalendarWindow {
            instructionalDates = instructionalDates == null ? Set.of() : Set.copyOf(instructionalDates);
            nonSchoolDates = nonSchoolDates == null ? Set.of() : Set.copyOf(nonSchoolDates);
        }
    }

    // ---- Child Find Referrals, Evaluations & MET Assessments -------------------------------------------

    public record SpedReferral(
            long id,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            long schoolId,
            String schoolName,
            long schoolYearId,
            Long counselingReferralId,
            String referralTrack,
            String referralSource,
            LocalDate receivedOn,
            LocalDate responseDueOn,
            LocalDate respondedOn,
            String status,
            String reasonSummary,
            String mtssEvidenceJson,
            Long assignedUserId,
            String assignedUserName,
            long createdByUserId,
            Instant createdAt,
            Instant updatedAt) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }
    }

    public record CreateSpedReferralCommand(
            long studentId,
            Long schoolId,
            Long schoolYearId,
            String referralTrack,
            String referralSource,
            LocalDate receivedOn,
            String reasonSummary,
            String mtssEvidenceJson,
            Long assignedUserId) {}

    public record SpedEvaluation(
            long id,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            long schoolId,
            String schoolName,
            long schoolYearId,
            Long referralId,
            Long priorSupportPlanId,
            String evaluationType,
            String status,
            LocalDate reedCompletedOn,
            boolean additionalDataNeeded,
            String reedSummaryJson,
            LocalDate consentRequestedOn,
            LocalDate parentConsentReceivedOn,
            String clockBasis,
            LocalDate statutoryDueOn,
            LocalDate mutuallyExtendedDueOn,
            String extensionReason,
            LocalDate metCompletedOn,
            String eligibilityOutcome,
            String determinedPrimaryDisability,
            List<String> determinedSecondaryDisabilities,
            String section504ImpairmentSummary,
            LocalDate nextTriennialDueOn,
            Long leadEvaluatorUserId,
            String leadEvaluatorName,
            Instant createdAt,
            Instant updatedAt) {

        public SpedEvaluation {
            determinedSecondaryDisabilities = determinedSecondaryDisabilities == null
                    ? List.of()
                    : List.copyOf(determinedSecondaryDisabilities);
        }

        public LocalDate effectiveDueOn() {
            return mutuallyExtendedDueOn != null ? mutuallyExtendedDueOn : statutoryDueOn;
        }
    }

    public record CreateEvaluationCommand(
            long studentId,
            Long schoolId,
            Long schoolYearId,
            Long referralId,
            Long priorSupportPlanId,
            String evaluationType,
            boolean additionalDataNeeded,
            String reedSummaryJson,
            LocalDate reedCompletedOn,
            String clockBasis,
            Long leadEvaluatorUserId) {}

    public record RecordEvaluationConsentCommand(
            LocalDate parentConsentReceivedOn,
            String clockBasis,
            LocalDate consentRequestedOn,
            LocalDate mutuallyExtendedDueOn,
            String extensionReason) {}

    public record FinalizeEligibilityCommand(
            LocalDate metCompletedOn,
            String eligibilityOutcome,
            String determinedPrimaryDisability,
            List<String> determinedSecondaryDisabilities,
            String section504ImpairmentSummary,
            LocalDate nextTriennialDueOn) {}

    /**
     * Metadata-only representation of a MET assessment row.
     * Never carries raw ciphertext or decrypted sealed report text.
     */
    public record EvaluationAssessment(
            long id,
            long evaluationId,
            long studentId,
            String domain,
            String instrumentName,
            Long evaluatorUserId,
            String evaluatorName,
            LocalDate administeredOn,
            String status,
            boolean tier3Sealed,
            String educationalSummary,
            boolean hasSealedReport,
            String kekVersion,
            Instant createdAt,
            Instant updatedAt) {}

    /** Tier-3A-only decrypted MET assessment payload. */
    public record DecryptedEvaluationAssessment(
            EvaluationAssessment metadata,
            String sealedReportPlaintext) {

        public DecryptedEvaluationAssessment {
            Objects.requireNonNull(metadata, "metadata");
        }
    }

    public record AddEvaluationAssessmentCommand(
            String domain,
            String instrumentName,
            Long evaluatorUserId,
            String evaluatorName,
            LocalDate administeredOn,
            String status,
            boolean tier3Sealed,
            String educationalSummary,
            String sealedReportPlaintext) {}

    // ---- Structured IEP / 504 Plan Sections, Benchmarks & Transition -----------------------------------

    public record SupportPlanSections(
            long supportPlanId,
            long studentId,
            long schoolId,
            Long schoolYearId,
            Long programReferralId,
            Long eligibilityEvaluationId,
            Long supersedesPlanId,
            String primaryDisabilityCode,
            List<String> secondaryDisabilityCodes,
            String lreCode,
            BigDecimal lreGenEdPct,
            boolean esyRequired,
            String esyRationale,
            boolean specializedTransportationRequired,
            String plaafpAcademic,
            String plaafpFunctional,
            String plaafpParentInput,
            String plaafpStudentStrengths,
            String specialFactorsJson,
            String supplementaryAidsJson,
            String stateAssessmentPathway,
            boolean transitionRequired,
            LocalDate transferOfRightsNotifiedOn,
            LocalDate meetingHeldOn,
            LocalDate initialIepDate,
            String primaryProgramServiceCode,
            String exitReasonCode,
            LocalDate exitedOn,
            String parentConsentStatus,
            Instant parentConsentedAt) {

        public SupportPlanSections {
            secondaryDisabilityCodes = secondaryDisabilityCodes == null
                    ? List.of()
                    : List.copyOf(secondaryDisabilityCodes);
        }
    }

    public record UpdatePlanSectionsCommand(
            Long schoolYearId,
            Long programReferralId,
            Long eligibilityEvaluationId,
            Long supersedesPlanId,
            String primaryDisabilityCode,
            List<String> secondaryDisabilityCodes,
            String lreCode,
            BigDecimal lreGenEdPct,
            Boolean esyRequired,
            String esyRationale,
            Boolean specializedTransportationRequired,
            String plaafpAcademic,
            String plaafpFunctional,
            String plaafpParentInput,
            String plaafpStudentStrengths,
            String specialFactorsJson,
            String supplementaryAidsJson,
            String stateAssessmentPathway,
            Boolean transitionRequired,
            LocalDate transferOfRightsNotifiedOn,
            LocalDate meetingHeldOn,
            LocalDate initialIepDate,
            String primaryProgramServiceCode,
            String exitReasonCode,
            LocalDate exitedOn,
            String parentConsentStatus) {}

    public record AddExtendedGoalCommand(
            long supportPlanId,
            Short goalNumber,
            String domain,
            String goalText,
            String baseline,
            String targetCriteria,
            String progressStatus,
            LocalDate targetDate,
            Long reportingStandardId,
            String standardCode,
            String evaluationMethod,
            String progressReportingSchedule,
            String responsibleRole,
            int sortOrder) {}

    public record AddExtendedAccommodationCommand(
            long supportPlanId,
            String category,
            String description,
            boolean appliesToHostSchools,
            int sortOrder,
            String accommodationScope,
            String stateAssessmentProgram,
            String stateAccommodationCode,
            boolean modification,
            String frequencyOrCondition) {}

    public record PlanGoalBenchmark(
            long id,
            long planGoalId,
            int sequenceNumber,
            String benchmarkText,
            String targetCriteria,
            LocalDate targetDate,
            String status,
            boolean active,
            Instant createdAt,
            Instant updatedAt) {}

    public record AddPlanGoalBenchmarkCommand(
            int sequenceNumber,
            String benchmarkText,
            String targetCriteria,
            LocalDate targetDate,
            String status) {}

    public record PlanTransitionPlan(
            long id,
            long supportPlanId,
            long studentId,
            String postsecondaryEducationGoal,
            String postsecondaryEmploymentGoal,
            String independentLivingGoal,
            String transitionAssessmentsJson,
            String courseOfStudySummary,
            Long linkedEdpId,
            String agencyLinkagesJson,
            boolean agencyInviteConsentObtained,
            boolean transferOfRightsAge17Notified,
            LocalDate transferOfRightsNotifiedOn,
            LocalDate rightsTransferredAt18On,
            boolean courtGuardianshipOnFile,
            Instant createdAt,
            Instant updatedAt) {}

    public record UpsertTransitionPlanCommand(
            String postsecondaryEducationGoal,
            String postsecondaryEmploymentGoal,
            String independentLivingGoal,
            String transitionAssessmentsJson,
            String courseOfStudySummary,
            Long linkedEdpId,
            String agencyLinkagesJson,
            boolean agencyInviteConsentObtained,
            boolean transferOfRightsAge17Notified,
            LocalDate transferOfRightsNotifiedOn,
            LocalDate rightsTransferredAt18On,
            boolean courtGuardianshipOnFile) {}

    // ---- Meetings, 7-Element PWNs, Procedural Safeguards & Consent Signatures --------------------------

    public record SpedMeeting(
            long id,
            long studentId,
            long schoolId,
            Long supportPlanId,
            Long evaluationId,
            Long mdrReviewId,
            String meetingType,
            String status,
            Instant scheduledStartUtc,
            Instant scheduledEndUtc,
            String locationOrMode,
            String interpreterLanguageCode,
            Instant invitationSentAt,
            int invitationAttemptCount,
            String parentParticipationMode,
            LocalDate heldOn,
            long facilitatorUserId,
            String facilitatorName,
            String minutesSummary,
            Instant createdAt,
            Instant updatedAt) {}

    public record ScheduleMeetingCommand(
            long studentId,
            Long schoolId,
            Long supportPlanId,
            Long evaluationId,
            Long mdrReviewId,
            String meetingType,
            Instant scheduledStartUtc,
            Instant scheduledEndUtc,
            String locationOrMode,
            String interpreterLanguageCode,
            Long facilitatorUserId,
            String minutesSummary) {}

    public record MeetingAttendanceEntry(
            long id,
            long supportPlanId,
            Long meetingId,
            Long userId,
            String externalName,
            String memberName,
            String roleLabel,
            String ideaRequiredRole,
            String attendanceStatus,
            LocalDate attendedOn,
            boolean excusalWrittenConsent,
            boolean excusalInputSubmitted,
            String excusalReason) {}

    public record RecordMeetingAttendanceCommand(
            long supportPlanId,
            Long userId,
            String externalName,
            String roleLabel,
            String ideaRequiredRole,
            String attendanceStatus,
            LocalDate attendedOn,
            boolean excusalWrittenConsent,
            boolean excusalInputSubmitted,
            String excusalReason) {}

    public record PriorWrittenNotice(
            long id,
            long studentId,
            long schoolId,
            Long supportPlanId,
            Long referralId,
            Long evaluationId,
            Long mdrReviewId,
            String noticeActionCategory,
            String status,
            String languageCode,
            String actionProposedOrRefused,
            String explanationWhy,
            String evaluationBasis,
            String otherOptionsConsidered,
            String otherRelevantFactors,
            String safeguardsStatement,
            String parentAssistanceContacts,
            String finalizedSnapshotJson,
            String snapshotSha256Hex,
            Long finalizedByUserId,
            String finalizedByName,
            Instant finalizedAt,
            Instant deliveredToPortalAt,
            String deliveryMethod,
            long createdByUserId,
            Instant createdAt,
            Instant updatedAt) {

        public boolean isFinalized() {
            return "finalized".equalsIgnoreCase(status);
        }

        public boolean isRtl() {
            return "ar".equalsIgnoreCase(languageCode);
        }
    }

    public record DraftPwnCommand(
            long studentId,
            Long schoolId,
            Long supportPlanId,
            Long referralId,
            Long evaluationId,
            Long mdrReviewId,
            String noticeActionCategory,
            String languageCode,
            String actionProposedOrRefused,
            String explanationWhy,
            String evaluationBasis,
            String otherOptionsConsidered,
            String otherRelevantFactors,
            String safeguardsStatement,
            String parentAssistanceContacts) {}

    /**
     * Clean multilingual print view model for Prior Written Notice ({@code en}, {@code es}, {@code ar} RTL,
     * and {@code bn}), intentionally decoupled from PDF document classes so web controllers can map it
     * to PDF or UTF-8 HTML print templates independently.
     */
    public record PwnPrintView(
            long pwnId,
            String districtName,
            String schoolName,
            long studentId,
            String studentSisId,
            String studentFullName,
            String studentGradeLevel,
            String noticeActionCategory,
            String status,
            String languageCode,
            boolean rtl,
            String actionProposedOrRefused,
            String explanationWhy,
            String evaluationBasis,
            String otherOptionsConsidered,
            String otherRelevantFactors,
            String safeguardsStatement,
            String parentAssistanceContacts,
            String snapshotSha256Hex,
            String finalizedByName,
            Instant finalizedAt,
            Instant createdAt) {

        public String textDirection() {
            return rtl ? "rtl" : "ltr";
        }
    }

    public record ProceduralSafeguardsLog(
            long id,
            long studentId,
            long schoolId,
            String triggerEvent,
            String deliveryMethod,
            String languageCode,
            LocalDate deliveredOn,
            Long guardianId,
            Long linkedPwnId,
            long recordedByUserId,
            String recordedByName,
            Instant createdAt) {}

    public record LogProceduralSafeguardsCommand(
            long studentId,
            Long schoolId,
            String triggerEvent,
            String deliveryMethod,
            String languageCode,
            LocalDate deliveredOn,
            Long guardianId,
            Long linkedPwnId) {}

    public record ConsentSignature(
            long id,
            long studentId,
            long schoolId,
            String consentPurpose,
            Long supportPlanId,
            Long evaluationId,
            Long pwnId,
            Long meetingId,
            String decision,
            String captureChannel,
            String signerRole,
            Long signerUserId,
            Long signerGuardianId,
            String typedSignatureName,
            boolean age18RightsTransferred,
            String languageCode,
            String documentSha256Hex,
            String receiptSha256Hex,
            String clientIp,
            String sessionIdHash,
            Long recordedByUserId,
            Instant signedAt) {}

    public record RecordWetInkConsentCommand(
            long studentId,
            Long schoolId,
            String consentPurpose,
            Long supportPlanId,
            Long evaluationId,
            Long pwnId,
            Long meetingId,
            String decision,
            String captureChannel,
            String signerRole,
            Long signerGuardianId,
            String typedSignatureName,
            String languageCode,
            String documentText) {}

    public record SubmitPortalConsentCommand(
            long studentId,
            String consentPurpose,
            Long supportPlanId,
            Long evaluationId,
            Long pwnId,
            Long meetingId,
            String decision,
            String typedSignatureName,
            String languageCode,
            String documentText,
            String clientIp,
            String sessionIdHash) {}

    // ---- Behavior Plans (FBA / BIP) & IDEA 10-Day MDR Reviews ------------------------------------------

    public record SpedBehaviorPlan(
            long id,
            long supportPlanId,
            long studentId,
            String planKind,
            String status,
            LocalDate effectiveOn,
            LocalDate reviewDueOn,
            String targetBehaviorsJson,
            String hypothesizedFunction,
            String preventionStrategies,
            String replacementBehaviors,
            String responseConsequences,
            String crisisSafetyProtocol,
            boolean appliesToHostSchools,
            long authoredByUserId,
            String authoredByName,
            Instant createdAt,
            Instant updatedAt) {}

    public record SaveBehaviorPlanCommand(
            Long id,
            long supportPlanId,
            long studentId,
            String planKind,
            String status,
            LocalDate effectiveOn,
            LocalDate reviewDueOn,
            String targetBehaviorsJson,
            String hypothesizedFunction,
            String preventionStrategies,
            String replacementBehaviors,
            String responseConsequences,
            String crisisSafetyProtocol,
            boolean appliesToHostSchools) {}

    public record SpedMdrReview(
            long id,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            long schoolId,
            String schoolName,
            long schoolYearId,
            Long supportPlanId,
            Long triggeringIncidentId,
            Long triggeringActionId,
            String triggerBasis,
            BigDecimal cumulativeRemovalDays,
            LocalDate removalDecisionOn,
            LocalDate mdrDueOn,
            LocalDate mdrHeldOn,
            String status,
            Boolean prong1CausedByDisability,
            Boolean prong2FailureToImplement,
            Boolean isManifestation,
            String determinationRationale,
            String fbaBipActionRequired,
            Long linkedBehaviorPlanId,
            String specialCircumstanceIaes,
            Integer iaesMaxSchoolDays,
            String iaesPlacementSummary,
            LocalDate parentSafeguardsProvidedOn,
            Long leadUserId,
            String leadUserName,
            Instant createdAt,
            Instant updatedAt) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }
    }

    public record CompleteMdrDeterminationCommand(
            LocalDate mdrHeldOn,
            boolean prong1CausedByDisability,
            boolean prong2FailureToImplement,
            String determinationRationale,
            String specialCircumstanceIaes,
            Integer iaesMaxSchoolDays,
            String iaesPlacementSummary,
            Long linkedBehaviorPlanId,
            LocalDate parentSafeguardsProvidedOn) {}

    public record MdrRemovalMonitoringStatus(
            long studentId,
            long schoolId,
            long schoolYearId,
            boolean hasActivePlan,
            boolean hasPendingEvaluation,
            BigDecimal cumulativeRemovalDays,
            boolean approachingThreshold,
            boolean mdrRequired,
            Long openMdrId,
            LocalDate mdrDueOn) {}

    // ---- Compliance Deadlines Dashboard & Portal Special Programs Summary ------------------------------

    public record ComplianceDeadlineItem(
            String deadlineType,
            long entityId,
            Long supportPlanId,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            long schoolId,
            String schoolName,
            LocalDate dueOn,
            String status,
            Long ownerUserId,
            long daysRemaining,
            String urgencyBand) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }
    }

    public record ComplianceDashboardSummary(
            int overdueCount,
            int due30Count,
            int due60Count,
            int onTrackCount,
            int openReferralsCount,
            int openEvaluationsCount,
            int openMdrCount,
            List<ComplianceDeadlineItem> items) {

        public ComplianceDashboardSummary {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public record PortalPlanSummary(
            long planId,
            String planType,
            String status,
            LocalDate effectiveOn,
            LocalDate annualReviewDueOn,
            LocalDate reevalDueOn,
            String caseManagerName,
            String parentConsentStatus,
            Instant parentConsentedAt,
            int activeAccommodationCount,
            int activeGoalCount) {

        public String planTypeLabel() {
            if (planType == null) {
                return "Support Plan";
            }
            return switch (planType.toLowerCase(Locale.ROOT)) {
                case "iep" -> "IEP";
                case "plan_504" -> "Section 504";
                case "el_plan" -> "English Learner Plan";
                case "gifted_alp" -> "Advanced Learning Plan";
                case "title_i" -> "Title I Plan";
                default -> planType;
            };
        }
    }

    public record PortalSpecialProgramsSummary(
            long studentId,
            String studentDisplayName,
            boolean adultStudent,
            boolean age18RightsTransferred,
            boolean courtGuardianshipOnFile,
            boolean viewerCanSignConsent,
            boolean portalEsignatureEnabled,
            List<PortalPlanSummary> activePlans,
            List<PriorWrittenNotice> finalizedPwns,
            List<SpedMeeting> upcomingMeetings,
            List<ProceduralSafeguardsLog> safeguardsLogs,
            List<ConsentSignature> consentSignatures) {

        public PortalSpecialProgramsSummary {
            activePlans = activePlans == null ? List.of() : List.copyOf(activePlans);
            finalizedPwns = finalizedPwns == null ? List.of() : List.copyOf(finalizedPwns);
            upcomingMeetings = upcomingMeetings == null ? List.of() : List.copyOf(upcomingMeetings);
            safeguardsLogs = safeguardsLogs == null ? List.of() : List.copyOf(safeguardsLogs);
            consentSignatures = consentSignatures == null ? List.of() : List.copyOf(consentSignatures);
        }
    }
}
