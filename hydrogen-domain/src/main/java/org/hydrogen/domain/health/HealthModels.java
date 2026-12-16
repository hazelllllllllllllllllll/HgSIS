package org.hydrogen.domain.health;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.hydrogen.spi.health.ImmunizationCompliancePack.BuildingComplianceSummary;
import org.hydrogen.spi.health.ImmunizationCompliancePack.ComplianceDeadline;

/** Immutable value objects for School Health &amp; Clinic Phase 1 ({@code V017}/{@code V018}). */
public final class HealthModels {

    private HealthModels() {}

    public record SafetyAlert(
            long id,
            long studentId,
            long schoolId,
            String alertCategory,
            String severity,
            String chipLabel,
            String compactChipLabel,
            String actionSummary,
            String rescueMedLocation,
            boolean appliesToHostSchools,
            boolean active,
            LocalDate reviewDueOn) {}

    public record ImmunizationDose(
            long id,
            String cvxCode,
            String vaccineGroup,
            LocalDate administeredOn,
            Integer doseNumber,
            boolean diseaseHistoryVerified,
            String source,
            String providerName,
            String notes) {}

    public record ImmunizationWaiver(
            long id,
            String waiverType,
            List<String> exemptedGroups,
            boolean lhdCertified,
            String lhdJurisdictionCode,
            LocalDate lhdCertifiedOn,
            String physicianName,
            boolean permanent,
            LocalDate effectiveOn,
            LocalDate expiresOn,
            String cohortMilestone,
            String physicianLicense,
            String lhdCertificateNumber) {

        public ImmunizationWaiver(
                long id,
                String waiverType,
                List<String> exemptedGroups,
                boolean lhdCertified,
                String lhdJurisdictionCode,
                LocalDate lhdCertifiedOn,
                String physicianName,
                boolean permanent,
                LocalDate effectiveOn,
                LocalDate expiresOn,
                String cohortMilestone) {
            this(id, waiverType, exemptedGroups, lhdCertified, lhdJurisdictionCode, lhdCertifiedOn,
                    physicianName, permanent, effectiveOn, expiresOn, cohortMilestone, null, null);
        }
    }

    public record ScreeningEntry(
            long id,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            String gradeLevel,
            String schoolName,
            String screeningType,
            LocalDate screenedOn,
            String result,
            String kohaTreatmentClass,
            String providerType,
            String providerName,
            String notes) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }
    }

    public record DecryptedClinicalNote(
            long id,
            long studentId,
            long schoolId,
            String noteType,
            String title,
            String bodyPlaintext,
            String kekVersion,
            String authorName,
            Instant createdAt) {}

    public record McirStudentRow(
            long studentId,
            String sisId,
            String firstName,
            String lastName,
            LocalDate birthDate,
            String gradeLevel,
            long schoolId,
            String schoolName,
            String reportableCohort,
            String effectiveStatus,
            String statusSource,
            LocalDate provisionalNextDueOn,
            boolean localChangesSinceSync,
            List<String> flags,
            List<String> missingVaccines,
            List<String> missingScreenings) {

        public String studentDisplayName() {
            return lastName + ", " + firstName;
        }
    }

    public record ReconciliationExceptionRow(
            long batchRowId,
            long batchId,
            int lineNumber,
            String rawStudentIdentifier,
            String rawLastName,
            String rawFirstName,
            LocalDate rawBirthDate,
            String reportedStatus,
            LocalDate provisionalDueOn,
            String matchStatus) {}

    public record McirDashboardView(
            String schoolYearName,
            BuildingComplianceSummary summary,
            List<ComplianceDeadline> deadlines,
            int nov1TargetBps,
            int feb1TargetBps,
            List<McirStudentRow> rows,
            List<ReconciliationExceptionRow> reconciliationExceptions) {}

    public record ImportBatchSummary(
            long batchId,
            int totalRows,
            int autoMatchedCount,
            int exceptionCount,
            List<String> parseErrors) {}

    public record StudentHealthChart(
            long studentId,
            String sisId,
            String firstName,
            String lastName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            HealthAccessService.StudentHealthAccess access,
            List<SafetyAlert> alerts,
            McirStudentRow mcirSummary,
            List<ImmunizationDose> doses,
            List<ImmunizationWaiver> waivers,
            List<ScreeningEntry> screenings,
            List<DecryptedClinicalNote> clinicalNotes) {

        public String studentDisplayName() {
            return lastName + ", " + firstName;
        }
    }

    public record CreateAlertRequest(
            long studentId,
            String alertCategory,
            String severity,
            String chipLabel,
            String compactChipLabel,
            String actionSummary,
            String rescueMedLocation,
            boolean appliesToHostSchools,
            LocalDate reviewDueOn) {}

    public record AddDoseRequest(
            long studentId,
            String cvxCode,
            String vaccineGroup,
            LocalDate administeredOn,
            Integer doseNumber,
            boolean diseaseHistoryVerified,
            String source,
            String providerName,
            String notes) {}

    public record AddWaiverRequest(
            long studentId,
            String waiverType,
            List<String> exemptedGroups,
            boolean lhdCertified,
            String lhdJurisdictionCode,
            LocalDate lhdCertifiedOn,
            String physicianName,
            boolean permanent,
            LocalDate effectiveOn,
            LocalDate expiresOn,
            String cohortMilestone,
            String physicianLicense,
            String lhdCertificateNumber) {

        public AddWaiverRequest(
                long studentId,
                String waiverType,
                List<String> exemptedGroups,
                boolean lhdCertified,
                String lhdJurisdictionCode,
                LocalDate lhdCertifiedOn,
                String physicianName,
                boolean permanent,
                LocalDate effectiveOn,
                LocalDate expiresOn,
                String cohortMilestone) {
            this(studentId, waiverType, exemptedGroups, lhdCertified, lhdJurisdictionCode, lhdCertifiedOn,
                    physicianName, permanent, effectiveOn, expiresOn, cohortMilestone, null, null);
        }
    }

    public record AddScreeningRequest(
            long studentId,
            String screeningType,
            LocalDate screenedOn,
            String result,
            String kohaTreatmentClass,
            String providerType,
            String providerName,
            String notes) {}
}
