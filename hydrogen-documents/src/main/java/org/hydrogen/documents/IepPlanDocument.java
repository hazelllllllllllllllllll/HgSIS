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
        List<TeamSignature> teamSignatures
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
            LocalDate metDate
    ) {
        public EligibilitySummary {
            Objects.requireNonNull(primaryEligibility, "primaryEligibility");
            additionalEligibilities = additionalEligibilities == null ? List.of() : List.copyOf(additionalEligibilities);
            instructionalSetting = instructionalSetting == null ? "" : instructionalSetting;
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
            String responsibleRole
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
