package org.hydrogen.spi.health;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Pure-computation SPI for state-specific school immunization compliance, reportable cohorts,
 * registry file codecs (e.g., Michigan MCIR 4-column CSV and SRXF fixed-width), and entry screenings.
 * Zero external dependencies and zero database/network I/O.
 */
public interface ImmunizationCompliancePack {

    record ComplianceDeadline(String code, String label, LocalDate dueDate, int targetBps, String penaltyNote) {}

    record CohortInput(
            String gradeLevel,
            LocalDate earliestDistrictEnrollmentDate,
            int currentSchoolYearStart,
            boolean hadPriorDkOrY5Enrollment,
            String priorDkOrY5McirStatus) {}

    enum CohortClassification {
        NONE("none"),
        KINDERGARTEN_ENTRY("kindergarten_entry"),
        GRADE_7("grade_7"),
        NEW_ENTRANT_FALL("new_entrant_fall"),
        NEW_ENTRANT_WINTER("new_entrant_winter"),
        DEDUP_PRIOR_DK_Y5("dedup_prior_dk_y5");

        private final String dbValue;

        CohortClassification(String dbValue) {
            this.dbValue = dbValue;
        }

        public String dbValue() {
            return dbValue;
        }

        public boolean isReportable() {
            return this != NONE && this != DEDUP_PRIOR_DK_Y5;
        }
    }

    record DoseRecord(String cvxCode, String vaccineGroup, LocalDate administeredOn, boolean diseaseHistoryVerified) {}

    record WaiverRecord(
            String waiverType,
            List<String> exemptedGroups,
            boolean lhdCertified,
            String lhdJurisdictionCode,
            LocalDate lhdCertifiedOn,
            String physicianName,
            boolean permanent,
            LocalDate effectiveOn,
            LocalDate expiresOn,
            String cohortMilestone) {}

    record ScreeningRecord(String screeningType, LocalDate screenedOn, String result, String kohaTreatmentClass) {}

    record StudentImmunizationSnapshot(
            String gradeLevel,
            CohortClassification cohort,
            LocalDate evaluationDate,
            String authoritativeRegistryStatus,
            LocalDate provisionalNextDueOn,
            List<DoseRecord> doses,
            List<WaiverRecord> waivers,
            List<ScreeningRecord> screenings,
            LocalDate birthDate) {

        public StudentImmunizationSnapshot(
                String gradeLevel,
                CohortClassification cohort,
                LocalDate evaluationDate,
                String authoritativeRegistryStatus,
                LocalDate provisionalNextDueOn,
                List<DoseRecord> doses,
                List<WaiverRecord> waivers,
                List<ScreeningRecord> screenings) {
            this(gradeLevel, cohort, evaluationDate, authoritativeRegistryStatus,
                    provisionalNextDueOn, doses, waivers, screenings, null);
        }
    }

    record LocalComplianceAssessment(
            String effectiveStatus,
            String localComputedStatus,
            boolean authoritativeUsed,
            List<String> missingVaccineGroups,
            List<String> flags,
            List<String> missingScreenings) {}

    record ExportFormatSpec(String formatId, String label, String fileExtension, String mediaType) {}

    record RegistryExportRow(
            long studentId,
            String sisId,
            String stateStudentId,
            String lastName,
            String firstName,
            String middleName,
            LocalDate birthDate,
            String gender,
            String gradeLevel,
            String stateSchoolCode,
            String streetLine1,
            String city,
            String stateCode,
            String postalCode,
            String guardianPhone) {}

    record ExportDiagnostic(long studentId, String sisId, String field, String message) {}

    record ExportedFeed(
            String formatId,
            String fileName,
            String mediaType,
            byte[] content,
            int rowCount,
            List<ExportDiagnostic> errors) {

        public boolean ok() {
            return errors.isEmpty();
        }
    }

    record ImportedRegistryRow(
            int lineNumber,
            String rawStudentIdentifier,
            String rawRegistryId,
            String rawLastName,
            String rawFirstName,
            LocalDate rawBirthDate,
            String reportedStatus,
            LocalDate provisionalDueOn,
            List<String> missingVaccines) {}

    record RegistryImportResult(List<ImportedRegistryRow> rows, List<String> parseErrors) {}

    record BuildingComplianceSummary(
            int reportableCount,
            int compliantCount,
            int completeCount,
            int waiverCount,
            int provisionalCount,
            int incompleteCount,
            int dedupedDkY5Count,
            int complianceBps,
            BigDecimal compliancePercent,
            int neededForNov1,
            int neededForFeb1) {}

    List<ComplianceDeadline> deadlines(int schoolYearStart);

    CohortClassification classifyStudent(CohortInput input);

    LocalComplianceAssessment evaluateLocally(StudentImmunizationSnapshot snapshot);

    BuildingComplianceSummary summarizeBuilding(
            List<String> reportableStatuses, int dedupedDkY5Count, int nov1TargetBps, int feb1TargetBps);

    List<ExportFormatSpec> supportedExportFormats();

    ExportedFeed exportRoster(String formatId, List<RegistryExportRow> rows, Map<String, String> options);

    RegistryImportResult parseImport(String formatId, byte[] content);
}
