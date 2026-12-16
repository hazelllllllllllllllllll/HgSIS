package org.hydrogen.spi.sped;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.Period;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.spi.reporting.StateReportingPack;

/**
 * Pure-computation SPI for state Special Education (IDEA Part B / MARSE), Section 504,
 * instructional school-day compliance clocks, Manifestation Determination Review (MDR),
 * Secondary Transition &amp; Transfer of Rights, School-Based Services (SBS / Medicaid) claim
 * validation, and statutory Special Education reporting validation.
 *
 * <p>Zero external dependencies and zero database or network I/O.
 */
public interface SpecialProgramsCompliancePack {

    String SPECIAL_CIRCUMSTANCE_NONE = "none";
    String SPECIAL_CIRCUMSTANCE_WEAPONS = "weapons";
    String SPECIAL_CIRCUMSTANCE_DRUGS = "drugs";
    String SPECIAL_CIRCUMSTANCE_ILLEGAL_DRUGS = "illegal_drugs";
    String SPECIAL_CIRCUMSTANCE_SERIOUS_BODILY_INJURY = "serious_bodily_injury";

    String FBA_BIP_NONE = "none";
    String FBA_BIP_CONDUCT_NEW = "conduct_new_fba_bip";
    String FBA_BIP_REVIEW_MODIFY = "review_modify_existing_bip";

    String SEVERITY_ERROR = "ERROR";
    String SEVERITY_WARNING = "WARNING";

    String CLOCK_BASIS_STATE_SCHOOL_DAYS = "state_school_days";
    String CLOCK_BASIS_FEDERAL_CALENDAR_DAYS = "federal_calendar_days";

    record DisabilityCategorySpec(
            String code,
            String label,
            String stateMsdsCode,
            boolean ideaEligible) {}

    record LreSettingSpec(
            String code,
            String label,
            String stateMsdsCode,
            int minGenEdPct,
            int maxGenEdPct) {}

    record StatutoryClockConfig(
            int referralResponseSchoolDays,
            int evaluationConsentSchoolDays,
            int evaluationFederalCalendarDays,
            int annualReviewMaxCalendarDays,
            int triennialMaxYears,
            int mdrHearingSchoolDays,
            BigDecimal mdrTriggerRemovalDays,
            int transitionMinAge,
            int transferOfRightsNoticeAge,
            int flepMonitoringYears,
            int fapeOfferNoticeSchoolDays,
            int parentInitialConsentSchoolDays,
            int iepImplementationSchoolDays) {

        public StatutoryClockConfig(
                int referralResponseSchoolDays,
                int evaluationConsentSchoolDays,
                int evaluationFederalCalendarDays,
                int annualReviewMaxCalendarDays,
                int triennialMaxYears,
                int mdrHearingSchoolDays,
                BigDecimal mdrTriggerRemovalDays,
                int transitionMinAge,
                int transferOfRightsNoticeAge,
                int flepMonitoringYears) {
            this(
                    referralResponseSchoolDays,
                    evaluationConsentSchoolDays,
                    evaluationFederalCalendarDays,
                    annualReviewMaxCalendarDays,
                    triennialMaxYears,
                    mdrHearingSchoolDays,
                    mdrTriggerRemovalDays,
                    transitionMinAge,
                    transferOfRightsNoticeAge,
                    flepMonitoringYears,
                    7,
                    10,
                    15);
        }
    }

    record MdrEvaluationInput(
            BigDecimal cumulativeRemovalDays,
            BigDecimal currentRemovalDays,
            boolean hasActiveIepOr504,
            boolean hasPendingEvaluationBasisOfKnowledge,
            boolean prong1CausedByDisability,
            boolean prong2FailureToImplement,
            String specialCircumstance) {}

    record MdrEvaluationResult(
            boolean mdrRequired,
            boolean isManifestation,
            boolean requiresReturnToPlacement,
            boolean eligibleFor45DayIaes,
            String recommendedFbaBipAction,
            List<String> statutoryCitations) {

        public MdrEvaluationResult {
            statutoryCitations = statutoryCitations == null ? List.of() : List.copyOf(statutoryCitations);
        }
    }

    record TransitionAndRightsEvaluation(
            int ageOnReferenceDate,
            int ageAtIepEndDate,
            boolean secondaryTransitionRequired,
            boolean transferOfRightsNoticeRequired,
            boolean adultRightsTransferred,
            LocalDate eighteenthBirthday,
            List<String> statutoryCitations) {

        public TransitionAndRightsEvaluation {
            statutoryCitations = statutoryCitations == null ? List.of() : List.copyOf(statutoryCitations);
        }
    }

    record MedicaidClaimValidationInput(
            String providerDiscipline,
            boolean providerRequiresCosign,
            boolean sessionCosigned,
            boolean parentMedicaidConsentActive,
            boolean physicianReferralOnFile,
            String cptHcpcsCode,
            String icd10Code,
            BigDecimal deliveredMinutes,
            int groupSize,
            String renderingNpi,
            String supervisingNpi) {}

    record MedicaidClaimValidationResult(
            boolean billable,
            BigDecimal computedUnits,
            List<String> blockingErrors,
            List<String> warnings) {

        public MedicaidClaimValidationResult {
            computedUnits = computedUnits == null ? BigDecimal.ZERO : computedUnits;
            blockingErrors = blockingErrors == null ? List.of() : List.copyOf(blockingErrors);
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    record SpecialEducationMsdsDetail(
            long studentId,
            String primaryDisabilityCode,
            List<String> secondaryDisabilityCodes,
            String lreSettingCode,
            String primaryProgramServiceCode,
            LocalDate initialIepDate,
            LocalDate planReviewDate,
            boolean specializedTransportation,
            LocalDate specialEdExitDate,
            String specialEdExitCode) {

        public SpecialEducationMsdsDetail {
            secondaryDisabilityCodes = secondaryDisabilityCodes == null
                    ? List.of()
                    : List.copyOf(secondaryDisabilityCodes);
        }

        public StateReportingPack.SpecialEducationMsdsDetail toReportingDetail() {
            return new StateReportingPack.SpecialEducationMsdsDetail(
                    studentId,
                    primaryDisabilityCode,
                    secondaryDisabilityCodes,
                    lreSettingCode,
                    primaryProgramServiceCode,
                    initialIepDate,
                    planReviewDate,
                    specializedTransportation,
                    specialEdExitDate,
                    specialEdExitCode);
        }

        public static SpecialEducationMsdsDetail from(StateReportingPack.SpecialEducationMsdsDetail detail) {
            if (detail == null) {
                return null;
            }
            return new SpecialEducationMsdsDetail(
                    detail.studentId(),
                    detail.primaryDisabilityCode(),
                    detail.secondaryDisabilityCodes(),
                    detail.lreSettingCode(),
                    detail.primaryProgramServiceCode(),
                    detail.initialIepDate(),
                    detail.planReviewDate(),
                    detail.specializedTransportation(),
                    detail.specialEdExitDate(),
                    detail.specialEdExitCode());
        }
    }

    record MsdsSpecialEdDiagnostic(
            String severity,
            String code,
            String field,
            String message) {}

    StatutoryClockConfig statutoryClocks();

    List<DisabilityCategorySpec> disabilityCategories();

    List<LreSettingSpec> lreSettings();

    /**
     * Advances {@code startDate} by {@code schoolDays} instructional days using the district's
     * calendar set ({@code instructional}, {@code half_day}, {@code count_day}), skipping any
     * configured {@code nonSchoolDates} holidays and falling back to Mon-Fri business days
     * when {@code instructionalDates} is empty or beyond the last configured calendar date.
     */
    LocalDate addInstructionalDays(
            LocalDate startDate,
            int schoolDays,
            Set<LocalDate> instructionalDates,
            Set<LocalDate> nonSchoolDates);

    /** Convenience overload skipping weekends and configured {@code nonSchoolDates} holidays. */
    default LocalDate addInstructionalDays(
            LocalDate startDate,
            int schoolDays,
            Set<LocalDate> nonSchoolDates) {
        return addInstructionalDays(startDate, schoolDays, Set.of(), nonSchoolDates);
    }

    /** Computes the statutory referral / REED written notice response due date. */
    default LocalDate referralResponseDueDate(
            LocalDate referralReceivedOn,
            Set<LocalDate> instructionalDates,
            Set<LocalDate> nonSchoolDates) {
        return addInstructionalDays(
                referralReceivedOn,
                statutoryClocks().referralResponseSchoolDays(),
                instructionalDates,
                nonSchoolDates);
    }

    /**
     * Computes the initial evaluation statutory due date using either the state school-day clock
     * (e.g., Michigan MARSE 30 school days) or the federal calendar-day fallback (60 calendar days).
     */
    default LocalDate initialEvaluationDueDate(
            LocalDate consentReceivedOn,
            boolean useStateSchoolDayClock,
            Set<LocalDate> instructionalDates,
            Set<LocalDate> nonSchoolDates) {
        Objects.requireNonNull(consentReceivedOn, "consentReceivedOn");
        StatutoryClockConfig clocks = statutoryClocks();
        if (useStateSchoolDayClock && clocks.evaluationConsentSchoolDays() > 0) {
            return addInstructionalDays(
                    consentReceivedOn,
                    clocks.evaluationConsentSchoolDays(),
                    instructionalDates,
                    nonSchoolDates);
        }
        return consentReceivedOn.plusDays(clocks.evaluationFederalCalendarDays());
    }

    /** Computes the federal upper-bound calendar-day evaluation ceiling (34 CFR 300.301(c)(1)). */
    default LocalDate federalEvaluationCeilingDate(LocalDate consentReceivedOn) {
        Objects.requireNonNull(consentReceivedOn, "consentReceivedOn");
        return consentReceivedOn.plusDays(statutoryClocks().evaluationFederalCalendarDays());
    }

    /** Computes the maximum annual IEP review due date (365 calendar days). */
    default LocalDate annualReviewDueDate(LocalDate planEffectiveOn) {
        Objects.requireNonNull(planEffectiveOn, "planEffectiveOn");
        return planEffectiveOn.plusDays(statutoryClocks().annualReviewMaxCalendarDays());
    }

    /** Computes the triennial reevaluation due date (3 years from prior eligibility). */
    default LocalDate triennialReevaluationDueDate(LocalDate lastEligibilityOn) {
        Objects.requireNonNull(lastEligibilityOn, "lastEligibilityOn");
        return lastEligibilityOn.plusYears(statutoryClocks().triennialMaxYears());
    }

    /** Computes the IDEA Manifestation Determination Review hearing deadline (10 school days). */
    default LocalDate mdrHearingDueDate(
            LocalDate removalDecisionOn,
            Set<LocalDate> instructionalDates,
            Set<LocalDate> nonSchoolDates) {
        return addInstructionalDays(
                removalDecisionOn,
                statutoryClocks().mdrHearingSchoolDays(),
                instructionalDates,
                nonSchoolDates);
    }

    /** Computes the Michigan MARSE FAPE offer notice deadline (7 school days from IEP completion). */
    default LocalDate fapeOfferNoticeDueDate(
            LocalDate iepCompletedOn,
            Set<LocalDate> instructionalDates,
            Set<LocalDate> nonSchoolDates) {
        return addInstructionalDays(
                iepCompletedOn,
                statutoryClocks().fapeOfferNoticeSchoolDays(),
                instructionalDates,
                nonSchoolDates);
    }

    /** Computes the Michigan MARSE parent initial consent deadline (10 school days from FAPE offer notice). */
    default LocalDate parentInitialConsentDueDate(
            LocalDate fapeNoticeDeliveredOn,
            Set<LocalDate> instructionalDates,
            Set<LocalDate> nonSchoolDates) {
        return addInstructionalDays(
                fapeNoticeDeliveredOn,
                statutoryClocks().parentInitialConsentSchoolDays(),
                instructionalDates,
                nonSchoolDates);
    }

    /** Computes the Michigan MARSE IEP implementation deadline (15 school days from parent consent / FAPE notice). */
    default LocalDate iepImplementationDueDate(
            LocalDate consentOrOfferOn,
            Set<LocalDate> instructionalDates,
            Set<LocalDate> nonSchoolDates) {
        return addInstructionalDays(
                consentOrOfferOn,
                statutoryClocks().iepImplementationSchoolDays(),
                instructionalDates,
                nonSchoolDates);
    }

    /** Evaluates IDEA 34 CFR 300.530 / 300.536 two-prong MDR and 45-school-day IAES rules. */
    MdrEvaluationResult evaluateMdr(MdrEvaluationInput input);

    /**
     * Evaluates Secondary Transition requirement (federal age 16; state-configurable minimum age)
     * and Age-17/18 Transfer of Rights notice and legal authority transfer (34 CFR 300.320(b)-(c), 300.520).
     */
    default TransitionAndRightsEvaluation evaluateTransitionAndRights(
            LocalDate birthDate,
            LocalDate referenceDate,
            LocalDate iepEndDate,
            Integer configuredTransitionMinAge,
            boolean courtGuardianshipOnFile) {
        Objects.requireNonNull(birthDate, "birthDate");
        Objects.requireNonNull(referenceDate, "referenceDate");
        if (referenceDate.isBefore(birthDate)) {
            throw new IllegalArgumentException("referenceDate must not precede birthDate");
        }
        LocalDate effectiveEnd = iepEndDate != null ? iepEndDate : referenceDate;
        if (effectiveEnd.isBefore(referenceDate)) {
            throw new IllegalArgumentException("iepEndDate must not precede referenceDate");
        }

        StatutoryClockConfig clocks = statutoryClocks();
        int transitionAge = configuredTransitionMinAge != null
                ? configuredTransitionMinAge
                : clocks.transitionMinAge();
        if (transitionAge < 14 || transitionAge > 16) {
            throw new IllegalArgumentException("configuredTransitionMinAge must be between 14 and 16");
        }

        int ageNow = Period.between(birthDate, referenceDate).getYears();
        int ageAtEnd = Period.between(birthDate, effectiveEnd).getYears();
        LocalDate eighteenthBirthday = birthDate.plusYears(18);

        boolean transitionRequired = ageNow >= transitionAge || ageAtEnd >= transitionAge;
        boolean transferNoticeRequired = ageNow >= clocks.transferOfRightsNoticeAge()
                || ageAtEnd >= clocks.transferOfRightsNoticeAge();
        boolean adultRightsTransferred = ageNow >= 18 && !courtGuardianshipOnFile;

        List<String> citations = new ArrayList<>();
        if (transitionRequired) {
            citations.add("34 CFR 300.320(b)");
        }
        if (transferNoticeRequired) {
            citations.add("34 CFR 300.320(c)");
        }
        if (adultRightsTransferred || (ageNow >= 18 && courtGuardianshipOnFile)) {
            citations.add("34 CFR 300.520");
        }

        return new TransitionAndRightsEvaluation(
                ageNow,
                ageAtEnd,
                transitionRequired,
                transferNoticeRequired,
                adultRightsTransferred,
                eighteenthBirthday,
                citations);
    }

    /** Validates an SBS / Medicaid claim candidate and calculates exact billable units. */
    MedicaidClaimValidationResult validateMedicaidClaim(MedicaidClaimValidationInput input);

    /** Validates Special Education statutory reporting fields before XML export. */
    List<MsdsSpecialEdDiagnostic> validateMsdsSpecialEd(SpecialEducationMsdsDetail detail);

    /** Validates {@link StateReportingPack.SpecialEducationMsdsDetail} before XML export. */
    default List<MsdsSpecialEdDiagnostic> validateMsdsSpecialEd(
            StateReportingPack.SpecialEducationMsdsDetail detail) {
        return validateMsdsSpecialEd(SpecialEducationMsdsDetail.from(detail));
    }

    /** Resolves a disability category by canonical code or state MSDS code. */
    default Optional<DisabilityCategorySpec> findDisabilityCategory(String codeOrMsdsCode) {
        if (codeOrMsdsCode == null || codeOrMsdsCode.isBlank()) {
            return Optional.empty();
        }
        String norm = codeOrMsdsCode.trim().toUpperCase(Locale.ROOT);
        for (DisabilityCategorySpec spec : disabilityCategories()) {
            if (spec.code().equalsIgnoreCase(norm) || spec.stateMsdsCode().equalsIgnoreCase(norm)) {
                return Optional.of(spec);
            }
        }
        return Optional.empty();
    }

    /** Resolves an LRE educational setting by canonical code or state MSDS code. */
    default Optional<LreSettingSpec> findLreSetting(String codeOrMsdsCode) {
        if (codeOrMsdsCode == null || codeOrMsdsCode.isBlank()) {
            return Optional.empty();
        }
        String norm = codeOrMsdsCode.trim().toUpperCase(Locale.ROOT);
        for (LreSettingSpec spec : lreSettings()) {
            if (spec.code().equalsIgnoreCase(norm) || spec.stateMsdsCode().equalsIgnoreCase(norm)) {
                return Optional.of(spec);
            }
        }
        return Optional.empty();
    }
}
