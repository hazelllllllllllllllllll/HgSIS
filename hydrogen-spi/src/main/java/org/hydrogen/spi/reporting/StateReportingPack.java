package org.hydrogen.spi.reporting;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Pure-computation SPI for state-specific statutory reporting collections (such as Michigan CEPI MSDS Fall/Spring
 * General, Student Record Maintenance, and Teacher-Student Data Link) and Count Day FTE membership eligibility.
 *
 * <p>Implementations have zero external dependencies and perform zero database or network I/O.
 */
public interface StateReportingPack {

    record CollectionSpec(
            String collectionCode,
            String label,
            String mediaType,
            String fileExtension) {}

    record DistrictSubmittingHeader(
            String stateDistrictCode,
            String districtName,
            String schoolYearLabel,
            LocalDate countDate,
            String submittingEntityType) {}

    record StudentSubmissionRecord(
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
            LocalDate entryDate,
            LocalDate exitDate,
            String entryCode,
            String exitCode,
            String residencyCode,
            BigDecimal fte,
            String enrollmentRole,
            int totalScheduledDays,
            int daysPresentOnCountDay,
            int excusedAbsencesAfterCountDay,
            int unexcusedAbsencesAfterCountDay,
            boolean presentOnCountDay,
            boolean hasActiveIep,
            boolean englishLearner,
            boolean homeless,
            boolean economicallyDisadvantaged) {}

    record CourseLinkRecord(
            long studentId,
            String stateStudentId,
            String stateSchoolCode,
            String hostStateSchoolCode,
            String courseCode,
            String scedCode,
            String courseTitle,
            String teacherStateStaffId,
            String completionStatus,
            BigDecimal creditsAttempted,
            BigDecimal creditsEarned,
            String gradeEarned,
            boolean dualEnrollment,
            boolean virtualDelivery) {}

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
    }

    record ValidationDiagnostic(
            String severity,
            String code,
            long studentId,
            String sisId,
            String field,
            String message) {}

    record CountDayEligibilityResult(
            long studentId,
            String sisId,
            String ruleCode,
            boolean eligible,
            BigDecimal claimedFte,
            String reason) {}

    record CollectionExportResult(
            String collectionCode,
            String fileName,
            String mediaType,
            byte[] content,
            int recordCount,
            List<ValidationDiagnostic> diagnostics) {

        public CollectionExportResult {
            content = content == null ? new byte[0] : content;
            diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
        }

        public boolean ok() {
            return diagnostics.stream().noneMatch(d -> "ERROR".equals(d.severity()));
        }
    }

    List<CollectionSpec> supportedCollections();

    List<CountDayEligibilityResult> evaluateCountDay(
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students);

    CollectionExportResult generateCollection(
            String collectionCode,
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students,
            List<CourseLinkRecord> courseLinks);

    /**
     * Generates a statutory reporting collection with optional per-student Special Education MSDS detail
     * records keyed by {@code studentId}. Implementations that do not support enriched Special Education
     * payloads fall back to {@link #generateCollection(String, DistrictSubmittingHeader, List, List)}.
     */
    default CollectionExportResult generateCollection(
            String collectionCode,
            DistrictSubmittingHeader header,
            List<StudentSubmissionRecord> students,
            List<CourseLinkRecord> courseLinks,
            Map<Long, SpecialEducationMsdsDetail> spedDetailsByStudentId) {
        return generateCollection(collectionCode, header, students, courseLinks);
    }
}
