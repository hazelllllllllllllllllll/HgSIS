package org.hydrogen.domain.registrar;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Domain models and permission constants for registrar data operations:
 * Student &amp; Guardian Merge, Lifetouch PSPA Bulk Photo Import, and Household Residency Change Review.
 */
public final class RegistrarDataOpsModels {

    public static final String PERM_MERGE = "registrar.merge";
    public static final String PERM_RESIDENCY_REVIEW = "registrar.residency_review";

    private RegistrarDataOpsModels() {}

    public record DuplicateCandidatePair(
            long primaryStudentId,
            String primaryName,
            String primaryLocalId,
            String primaryStateId,
            String primarySchoolName,
            String primaryGrade,
            long duplicateStudentId,
            String duplicateName,
            String duplicateLocalId,
            String duplicateStateId,
            String duplicateSchoolName,
            String duplicateGrade,
            String matchReason) {}

    public record StudentMergePreview(
            long survivorStudentId,
            String survivorName,
            String survivorLocalId,
            String survivorStateId,
            String survivorSchoolName,
            String survivorGrade,
            long retiredStudentId,
            String retiredName,
            String retiredLocalId,
            String retiredStateId,
            String retiredSchoolName,
            String retiredGrade,
            Map<String, Integer> childCountsToMove,
            List<String> warnings,
            boolean canExecute) {

        public StudentMergePreview {
            childCountsToMove = childCountsToMove == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(childCountsToMove));
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    public record StudentMergeLogRow(
            long id,
            long survivorStudentId,
            String survivorName,
            long retiredStudentId,
            String retiredName,
            String retiredLocalId,
            String summaryJson,
            String mergedByName,
            Instant mergedAt) {}

    public record StudentMergeDashboard(
            List<DuplicateCandidatePair> suggestedDuplicates,
            List<StudentMergeLogRow> mergeHistory,
            boolean canMerge) {

        public StudentMergeDashboard {
            suggestedDuplicates = suggestedDuplicates == null ? List.of() : List.copyOf(suggestedDuplicates);
            mergeHistory = mergeHistory == null ? List.of() : List.copyOf(mergeHistory);
        }
    }

    public record StudentMergeResult(
            long mergeLogId,
            long survivorStudentId,
            long retiredStudentId,
            int totalRowsMoved,
            Map<String, Integer> movedByTable) {

        public StudentMergeResult {
            movedByTable = movedByTable == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(movedByTable));
        }
    }

    public record PspaMatchRow(
            String fileName,
            String rawId,
            String studentLastName,
            String studentFirstName,
            String matchedBy,
            Long studentId,
            String matchedStudentName,
            String matchedLocalId,
            String status,
            String message) {}

    public record PspaImportBatchRow(
            long id,
            String fileName,
            String status,
            int totalRows,
            int matchedRows,
            int importedRows,
            int unmatchedRows,
            String uploadedByName,
            Instant createdAt,
            Instant committedAt) {}

    public record PspaImportResult(
            long batchId,
            String fileName,
            int totalRows,
            int matchedRows,
            int importedRows,
            int unmatchedRows,
            List<PspaMatchRow> previewRows) {

        public PspaImportResult {
            previewRows = previewRows == null ? List.of() : List.copyOf(previewRows);
        }
    }

    public record ResidencyAddress(
            String streetLine1,
            String streetLine2,
            String city,
            String stateCode,
            String postalCode) {}

    public record ResidencyChangeRequestRow(
            long id,
            long studentId,
            String studentName,
            String localId,
            long schoolId,
            String schoolName,
            String submittedByName,
            ResidencyAddress currentAddress,
            ResidencyAddress proposedAddress,
            LocalDate effectiveDate,
            String status,
            String reviewNote,
            String reviewedByName,
            Instant createdAt,
            Instant reviewedAt,
            int householdSiblingCount) {}

    public record ResidencyQueueDashboard(
            List<ResidencyChangeRequestRow> requests,
            int pendingCount,
            int approvedCount,
            int deniedCount,
            boolean canReview) {

        public ResidencyQueueDashboard {
            requests = requests == null ? List.of() : List.copyOf(requests);
        }
    }

    public record SubmitResidencyRequestCommand(
            String streetLine1,
            String streetLine2,
            String city,
            String stateCode,
            String postalCode,
            LocalDate effectiveDate,
            String note) {}
}
