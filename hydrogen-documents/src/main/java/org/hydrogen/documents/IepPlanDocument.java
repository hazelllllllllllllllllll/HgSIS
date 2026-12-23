package org.hydrogen.documents;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * Immutable IEP or Section 504 educational plan print model.
 *
 * <p>By design, this model represents strictly educational FERPA/IDEA plan records (eligibility, dates,
 * present educational levels, measurable annual goals, classroom/testing accommodations &amp; modifications,
 * related services with minutes/frequency, and IEP/504 team signatures) and contains NO clinical or
 * psychotherapy private-note fields.
 */
public record IepPlanDocument(
        DistrictHeader district,
        StudentHeader student,
        PlanKind planKind,
        String planStatus,
        String caseManagerName,
        LocalDate meetingDate,
        LocalDate annualReviewDueDate,
        LocalDate reevaluationDueDate,
        EligibilitySummary eligibility,
        String presentLevels,
        List<AnnualGoal> annualGoals,
        List<AccommodationItem> accommodations,
        List<RelatedService> relatedServices,
        List<TeamSignature> teamSignatures,
        List<SpecialFactorItem> specialFactors,
        String stateAssessmentPathway,
        List<String> supplementaryAids,
        TransitionSummary transitionPlan,
        List<String> majorLifeActivities
) {
    public IepPlanDocument {
        Objects.requireNonNull(district, "district");
        Objects.requireNonNull(student, "student");
        Objects.requireNonNull(planKind, "planKind");
        planStatus = planStatus == null || planStatus.isBlank() ? "Active" : planStatus;
        caseManagerName = caseManagerName == null ? "" : caseManagerName;
        presentLevels = presentLevels == null ? "" : presentLevels;
        annualGoals = annualGoals == null ? List.of() : List.copyOf(annualGoals);
        accommodations = accommodations == null ? List.of() : List.copyOf(accommodations);
        relatedServices = relatedServices == null ? List.of() : List.copyOf(relatedServices);
        teamSignatures = teamSignatures == null ? List.of() : List.copyOf(teamSignatures);
        specialFactors = specialFactors == null ? List.of() : List.copyOf(specialFactors);
        stateAssessmentPathway = stateAssessmentPathway == null ? "" : stateAssessmentPathway;
        supplementaryAids = supplementaryAids == null ? List.of() : List.copyOf(supplementaryAids);
        majorLifeActivities = majorLifeActivities == null ? List.of() : List.copyOf(majorLifeActivities);
    }

    /** Backwards-compatible 14-argument constructor preserving existing callers and tests. */
    public IepPlanDocument(
            DistrictHeader district,
            StudentHeader student,
            PlanKind planKind,
            String planStatus,
            String caseManagerName,
            LocalDate meetingDate,
            LocalDate annualReviewDueDate,
            LocalDate reevaluationDueDate,
            EligibilitySummary eligibility,
            String presentLevels,
            List<AnnualGoal> annualGoals,
            List<AccommodationItem> accommodations,
            List<RelatedService> relatedServices,
            List<TeamSignature> teamSignatures) {
        this(
                district,
                student,
                planKind,
                planStatus,
                caseManagerName,
                meetingDate,
                annualReviewDueDate,
                reevaluationDueDate,
                eligibility,
                presentLevels,
                annualGoals,
                accommodations,
                relatedServices,
                teamSignatures,
                List.of(),
                "",
                List.of(),
                null,
                List.of());
    }

    public enum PlanKind {
        IEP("IEP", "Individualized Education Program (IEP)"),
        SECTION_504("504", "Section 504 Accommodation Plan");

        private final String shortCode;
        private final String displayTitle;

        PlanKind(String shortCode, String displayTitle) {
            this.shortCode = shortCode;
            this.displayTitle = displayTitle;
        }

        public String shortCode() {
            return shortCode;
        }

        public String displayTitle() {
            return displayTitle;
        }
    }

    public record EligibilitySummary(
            String primaryEligibility,
            List<String> additionalEligibilities,
            String instructionalSetting,
            Integer percentGeneralEducation,
            boolean extendedSchoolYearRequired,
            boolean specializedTransportationRequired,
            LocalDate reedDate,
            LocalDate metDate,
            String primaryEligibilityLabel,
            List<String> additionalEligibilityLabels,
            String instructionalSettingLabel,
            String esyRationale
    ) {
        public EligibilitySummary {
            Objects.requireNonNull(primaryEligibility, "primaryEligibility");
            additionalEligibilities = additionalEligibilities == null ? List.of() : List.copyOf(additionalEligibilities);
            instructionalSetting = instructionalSetting == null ? "" : instructionalSetting;
            primaryEligibilityLabel = primaryEligibilityLabel == null ? "" : primaryEligibilityLabel;
            additionalEligibilityLabels = additionalEligibilityLabels == null
                    ? List.of()
                    : List.copyOf(additionalEligibilityLabels);
            instructionalSettingLabel = instructionalSettingLabel == null ? "" : instructionalSettingLabel;
            esyRationale = esyRationale == null ? "" : esyRationale;
        }

        /** Backwards-compatible 8-argument constructor preserving existing callers and tests. */
        public EligibilitySummary(
                String primaryEligibility,
                List<String> additionalEligibilities,
                String instructionalSetting,
                Integer percentGeneralEducation,
                boolean extendedSchoolYearRequired,
                boolean specializedTransportationRequired,
                LocalDate reedDate,
                LocalDate metDate) {
            this(
                    primaryEligibility,
                    additionalEligibilities,
                    instructionalSetting,
                    percentGeneralEducation,
                    extendedSchoolYearRequired,
                    specializedTransportationRequired,
                    reedDate,
                    metDate,
                    "",
                    List.of(),
                    "",
                    "");
        }

        public String effectivePrimaryEligibility() {
            return primaryEligibilityLabel.isBlank() ? primaryEligibility : primaryEligibilityLabel;
        }

        public List<String> effectiveAdditionalEligibilities() {
            return additionalEligibilityLabels.isEmpty() ? additionalEligibilities : additionalEligibilityLabels;
        }

        public String effectiveInstructionalSetting() {
            return instructionalSettingLabel.isBlank() ? instructionalSetting : instructionalSettingLabel;
        }
    }

    public record GoalBenchmark(
            int sequenceNumber,
            String benchmarkText,
            String targetCriteria,
            LocalDate targetDate,
            String statusLabel
    ) {
        public GoalBenchmark {
            Objects.requireNonNull(benchmarkText, "benchmarkText");
            targetCriteria = targetCriteria == null ? "" : targetCriteria;
            statusLabel = statusLabel == null ? "" : statusLabel;
        }
    }

    public record AnnualGoal(
            int goalNumber,
            String domainArea,
            String baseline,
            String measurableGoalText,
            String masteryCriteria,
            String evaluationMethod,
            String progressSchedule,
            String standardCode,
            String responsibleRole,
            List<GoalBenchmark> benchmarks
    ) {
        public AnnualGoal {
            Objects.requireNonNull(domainArea, "domainArea");
            Objects.requireNonNull(measurableGoalText, "measurableGoalText");
            baseline = baseline == null ? "" : baseline;
            masteryCriteria = masteryCriteria == null ? "" : masteryCriteria;
            evaluationMethod = evaluationMethod == null ? "" : evaluationMethod;
            progressSchedule = progressSchedule == null ? "" : progressSchedule;
            standardCode = standardCode == null ? "" : standardCode;
            responsibleRole = responsibleRole == null ? "" : responsibleRole;
            benchmarks = benchmarks == null ? List.of() : List.copyOf(benchmarks);
        }

        /** Backwards-compatible 9-argument constructor preserving existing callers and tests. */
        public AnnualGoal(
                int goalNumber,
                String domainArea,
                String baseline,
                String measurableGoalText,
                String masteryCriteria,
                String evaluationMethod,
                String progressSchedule,
                String standardCode,
                String responsibleRole) {
            this(
                    goalNumber,
                    domainArea,
                    baseline,
                    measurableGoalText,
                    masteryCriteria,
                    evaluationMethod,
                    progressSchedule,
                    standardCode,
                    responsibleRole,
                    List.of());
        }
    }

    public record SpecialFactorItem(
            String factorLabel,
            boolean applicable,
            String rationale
    ) {
        public SpecialFactorItem {
            Objects.requireNonNull(factorLabel, "factorLabel");
            rationale = rationale == null ? "" : rationale;
        }
    }

    public record TransitionSummary(
            String postsecondaryEducationGoal,
            String postsecondaryEmploymentGoal,
            String independentLivingGoal,
            String courseOfStudySummary,
            List<String> transitionAssessments,
            List<String> agencyLinkages,
            boolean agencyInviteConsentObtained,
            boolean transferOfRightsAge17Notified,
            LocalDate transferOfRightsNotifiedOn,
            LocalDate rightsTransferredAt18On,
            boolean courtGuardianshipOnFile
    ) {
        public TransitionSummary {
            postsecondaryEducationGoal = postsecondaryEducationGoal == null ? "" : postsecondaryEducationGoal;
            postsecondaryEmploymentGoal = postsecondaryEmploymentGoal == null ? "" : postsecondaryEmploymentGoal;
            independentLivingGoal = independentLivingGoal == null ? "" : independentLivingGoal;
            courseOfStudySummary = courseOfStudySummary == null ? "" : courseOfStudySummary;
            transitionAssessments = transitionAssessments == null ? List.of() : List.copyOf(transitionAssessments);
            agencyLinkages = agencyLinkages == null ? List.of() : List.copyOf(agencyLinkages);
        }
    }

    public record AccommodationItem(
            String category,
            String accommodation,
            String modificationOrSetting
    ) {
        public AccommodationItem {
            Objects.requireNonNull(accommodation, "accommodation");
            category = category == null ? "Classroom" : category;
            modificationOrSetting = modificationOrSetting == null ? "" : modificationOrSetting;
        }
    }

    public record RelatedService(
            String serviceName,
            String serviceCategory,
            int minutesPerSession,
            String frequency,
            LocalDate startDate,
            LocalDate endDate,
            String location,
            String providerRole
    ) {
        public RelatedService {
            Objects.requireNonNull(serviceName, "serviceName");
            Objects.requireNonNull(frequency, "frequency");
            if (minutesPerSession < 0) {
                throw new IllegalArgumentException("minutesPerSession must be >= 0");
            }
            serviceCategory = serviceCategory == null ? "Related Service" : serviceCategory;
            location = location == null ? "" : location;
            providerRole = providerRole == null ? "" : providerRole;
        }
    }

    public record TeamSignature(
            String participantName,
            String role,
            LocalDate signedDate,
            boolean attended
    ) {
        public TeamSignature {
            Objects.requireNonNull(participantName, "participantName");
            Objects.requireNonNull(role, "role");
        }
    }
}
