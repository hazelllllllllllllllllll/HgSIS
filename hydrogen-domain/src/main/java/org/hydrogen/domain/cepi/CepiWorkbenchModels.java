package org.hydrogen.domain.cepi;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * Immutable view and command models for the Michigan CEPI State Reporting Workbench ({@code V053}/{@code V064}).
 */
public final class CepiWorkbenchModels {

    public static final String PERM_CEPI_VIEW = "state_reporting.cepi_view";
    public static final String PERM_CEPI_MANAGE = "state_reporting.cepi_manage";
    public static final String PERM_CEPI_CERTIFY = "state_reporting.cepi_certify";
    public static final String PERM_CEPI_XML_EXPORT = "state_reporting.cepi_xml_export";

    private CepiWorkbenchModels() {}

    public static final class CepiAccessDeniedException extends RuntimeException {
        public CepiAccessDeniedException(String message) {
            super(message);
        }
    }

    public record EemEntityView(
            long id,
            String entityCode,
            String entityName,
            String entityType,
            String parentDistrictCode,
            Long schoolId,
            String schoolName,
            String gradeRange,
            boolean active,
            Instant updatedAt) {}

    public record UpsertEemEntityRequest(
            String entityCode,
            String entityName,
            String entityType,
            String parentDistrictCode,
            Long schoolId,
            String gradeRange,
            boolean active) {}

    public record CollectionRunSummary(
            long id,
            long schoolYearId,
            String schoolYearName,
            String collectionType,
            String collectionLabel,
            String status,
            String districtEemCode,
            int recordCount,
            int errorCount,
            int warningCount,
            int openErrorCount,
            int openWarningCount,
            String xmlSha256Hex,
            boolean xmlVerified,
            String generatedByName,
            Instant generatedAt,
            String certifiedByName,
            Instant certifiedAt,
            String notes) {}

    public record ValidationIssueView(
            long id,
            long runId,
            String severity,
            String ruleCode,
            String entityKind,
            Long entityId,
            String entityLabel,
            String message,
            String fixHref,
            boolean resolved,
            String suppressionReason,
            Instant resolvedAt) {}

    public record PriorRunDiffSummary(
            Long priorRunId,
            Instant priorCertifiedAt,
            int addedCount,
            int removedCount,
            int changedCount,
            List<String> sampleChanges) {

        public PriorRunDiffSummary {
            sampleChanges = sampleChanges == null ? List.of() : List.copyOf(sampleChanges);
        }
    }

    public record CollectionRunDetail(
            CollectionRunSummary run,
            List<ValidationIssueView> issues,
            PriorRunDiffSummary diffAgainstPrior) {

        public CollectionRunDetail {
            issues = issues == null ? List.of() : List.copyOf(issues);
        }
    }

    public record Section25eClaimView(
            long id,
            long schoolYearId,
            long studentId,
            String studentName,
            String localId,
            String uic,
            String priorDistrictCode,
            String priorDistrictName,
            LocalDate enrollmentDate,
            BigDecimal claimedFte,
            String status,
            String notes,
            Instant updatedAt,
            LocalDate firstDayInAttendance,
            BigDecimal fallClaimedFte,
            boolean submittedWithin30Days) {

        /** Backwards-compatible 13-argument constructor. */
        public Section25eClaimView(
                long id,
                long schoolYearId,
                long studentId,
                String studentName,
                String localId,
                String uic,
                String priorDistrictCode,
                String priorDistrictName,
                LocalDate enrollmentDate,
                BigDecimal claimedFte,
                String status,
                String notes,
                Instant updatedAt) {
            this(
                    id,
                    schoolYearId,
                    studentId,
                    studentName,
                    localId,
                    uic,
                    priorDistrictCode,
                    priorDistrictName,
                    enrollmentDate,
                    claimedFte,
                    status,
                    notes,
                    updatedAt,
                    enrollmentDate,
                    null,
                    true);
        }
    }

    public record CreateSection25eClaimRequest(
            long studentId,
            String priorDistrictCode,
            String priorDistrictName,
            LocalDate enrollmentDate,
            BigDecimal claimedFte,
            String notes,
            LocalDate firstDayInAttendance,
            BigDecimal fallClaimedFte) {

        /** Backwards-compatible 6-argument constructor. */
        public CreateSection25eClaimRequest(
                long studentId,
                String priorDistrictCode,
                String priorDistrictName,
                LocalDate enrollmentDate,
                BigDecimal claimedFte,
                String notes) {
            this(studentId, priorDistrictCode, priorDistrictName, enrollmentDate, claimedFte, notes, null, null);
        }
    }

    public record UicQueueItemView(
            long id,
            long studentId,
            String studentName,
            String localId,
            LocalDate birthDate,
            String gradeLevel,
            String schoolName,
            String requestBatchKey,
            String status,
            String matchedUic,
            String notes,
            Instant createdAt,
            Instant resolvedAt) {}

    public record UicImportResult(
            int matchedCount,
            int skippedCount,
            int errorCount,
            List<String> messages) {

        public UicImportResult {
            messages = messages == null ? List.of() : List.copyOf(messages);
        }
    }

    public record CepiXmlDownload(
            long runId,
            String fileName,
            String xmlContent,
            String sha256Hex,
            boolean verified) {}

    public record CepiDashboardSnapshot(
            long currentSchoolYearId,
            String currentSchoolYearName,
            String districtEemCode,
            boolean canManage,
            boolean canCertify,
            int totalRuns,
            int certifiedRuns,
            int openErrorsLatest,
            int missingUicCount,
            int activeSection25eCount,
            List<CollectionRunSummary> recentRuns,
            CollectionRunDetail selectedRun) {

        public CepiDashboardSnapshot {
            recentRuns = recentRuns == null ? List.of() : List.copyOf(recentRuns);
        }
    }
}
