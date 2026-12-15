package org.hydrogen.domain.grading.gradebook;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable data models and access exception for Track 2C Teacher Everyday Gradebook Power Tools
 * (bulk column fill, cross-section assignment copy, late-work penalty policy, assignment file attachments,
 * and FERPA-isolated missing-work family outreach drafts).
 */
public final class GradebookPowerToolsModels {

    private GradebookPowerToolsModels() {}

    /** Raised when an actor lacks section edit permission or {@code gradebook.power_tools}, or portal download rights. */
    public static final class GradebookPowerToolsAccessDeniedException extends RuntimeException {
        public GradebookPowerToolsAccessDeniedException(String message) {
            super(message);
        }
    }

    public enum BulkFillAction {
        FILL_EMPTY_WITH_SCORE("fill_empty_score", "Fill blank cells with score"),
        SET_ALL_FULL_CREDIT("set_all_full_credit", "Set all students to full credit"),
        MARK_EMPTY_MISSING("mark_empty_missing", "Mark blank cells as Missing (M)"),
        MARK_EMPTY_EXEMPT("mark_empty_exempt", "Mark blank cells as Exempt (X)"),
        CLEAR_COLUMN("clear_column", "Clear all scores in column");

        private final String paramValue;
        private final String label;

        BulkFillAction(String paramValue, String label) {
            this.paramValue = paramValue;
            this.label = label;
        }

        public String paramValue() {
            return paramValue;
        }

        public String label() {
            return label;
        }

        public static Optional<BulkFillAction> fromParam(String raw) {
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            String normalized = raw.trim().toLowerCase(Locale.ROOT);
            for (BulkFillAction a : values()) {
                if (a.paramValue.equals(normalized) || a.name().equalsIgnoreCase(normalized)) {
                    return Optional.of(a);
                }
            }
            return Optional.empty();
        }
    }

    public record BulkFillResult(
            boolean ok,
            BulkFillAction action,
            int affectedCount,
            int skippedExistingCount,
            String error) {

        public static BulkFillResult success(BulkFillAction action, int affectedCount, int skippedExistingCount) {
            return new BulkFillResult(true, action, affectedCount, skippedExistingCount, null);
        }

        public static BulkFillResult failure(BulkFillAction action, String error) {
            return new BulkFillResult(false, action, 0, 0, error);
        }
    }

    public record CopyAssignmentsResult(
            boolean ok,
            int copiedAssignmentsCount,
            int createdCategoriesCount,
            int targetSectionsCount,
            List<String> warnings,
            String error) {

        public CopyAssignmentsResult {
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }

        public static CopyAssignmentsResult success(
                int copiedAssignmentsCount, int createdCategoriesCount, int targetSectionsCount, List<String> warnings) {
            return new CopyAssignmentsResult(
                    true, copiedAssignmentsCount, createdCategoriesCount, targetSectionsCount, warnings, null);
        }

        public static CopyAssignmentsResult failure(String error) {
            return new CopyAssignmentsResult(false, 0, 0, 0, List.of(), error);
        }
    }

    public record LatePenaltyPolicy(
            long sectionId,
            boolean enabled,
            BigDecimal penaltyPctPerDay,
            BigDecimal maxPenaltyPct,
            int graceDays,
            BigDecimal missingFloorPct) {

        public static LatePenaltyPolicy defaults(long sectionId) {
            return new LatePenaltyPolicy(
                    sectionId,
                    false,
                    new BigDecimal("10.00"),
                    new BigDecimal("50.00"),
                    0,
                    null);
        }
    }

    public record LatePenaltyOutcome(
            BigDecimal originalScore,
            int effectiveLateDays,
            BigDecimal penaltyPctApplied,
            BigDecimal adjustedScore) {}

    public record AttachmentMetadata(
            long id,
            long assignmentId,
            String fileName,
            String fileKind,
            String contentType,
            long byteSize,
            String sha256Hex,
            boolean visibleToPortal,
            String uploadedByName,
            Instant createdAt) {

        public String displayKindLabel() {
            if (fileKind == null) {
                return "File";
            }
            return switch (fileKind.toLowerCase(Locale.ROOT)) {
                case "pdf" -> "PDF";
                case "png" -> "PNG image";
                case "jpeg" -> "JPEG image";
                case "txt" -> "Text";
                case "docx" -> "Document (DOCX)";
                default -> "File";
            };
        }

        public String formattedSize() {
            if (byteSize < 1024L) {
                return byteSize + " B";
            }
            if (byteSize < 1024L * 1024L) {
                long kb = Math.max(1L, (byteSize + 512L) / 1024L);
                return kb + " KB";
            }
            BigDecimal mb = BigDecimal.valueOf(byteSize)
                    .divide(BigDecimal.valueOf(1024L * 1024L), 2, java.math.RoundingMode.HALF_UP);
            return mb.toPlainString() + " MB";
        }
    }

    public record AttachmentDownload(
            AttachmentMetadata metadata,
            byte[] contentBytes) {

        public AttachmentDownload {
            Objects.requireNonNull(metadata, "metadata");
            Objects.requireNonNull(contentBytes, "contentBytes");
            contentBytes = contentBytes.clone();
        }

        @Override
        public byte[] contentBytes() {
            return contentBytes.clone();
        }
    }

    public record MissingWorkStudentItem(
            long studentId,
            String sisId,
            String displayName,
            String firstNameForMessage,
            BigDecimal currentPercent,
            String currentLetter,
            int missingCount,
            List<String> missingAssignmentTitles,
            int eligibleGuardianEmails,
            int suppressedOrRestrictedGuardians) {

        public MissingWorkStudentItem {
            missingAssignmentTitles = missingAssignmentTitles == null
                    ? List.of()
                    : List.copyOf(missingAssignmentTitles);
        }
    }

    public record MissingWorkOutreachPreview(
            long sectionId,
            String sectionLabel,
            BigDecimal belowPercentThreshold,
            boolean includeMissingFlagged,
            int matchedStudentCount,
            int totalMissingItems,
            int reachableStudentsCount,
            int noContactStudentsCount,
            int totalEligibleGuardianEmails,
            int excludedRestrictedGuardians,
            List<MissingWorkStudentItem> students) {

        public MissingWorkOutreachPreview {
            students = students == null ? List.of() : List.copyOf(students);
        }
    }

    public record MissingWorkOutreachDraftResult(
            boolean ok,
            String batchKey,
            int draftsCreatedCount,
            int totalDeliveriesQueued,
            int skippedNoEligibleGuardianCount,
            List<Long> broadcastIds,
            String error) {

        public MissingWorkOutreachDraftResult {
            broadcastIds = broadcastIds == null ? List.of() : List.copyOf(broadcastIds);
        }

        public static MissingWorkOutreachDraftResult success(
                String batchKey,
                int draftsCreatedCount,
                int totalDeliveriesQueued,
                int skippedNoEligibleGuardianCount,
                List<Long> broadcastIds) {
            return new MissingWorkOutreachDraftResult(
                    true, batchKey, draftsCreatedCount, totalDeliveriesQueued,
                    skippedNoEligibleGuardianCount, broadcastIds, null);
        }

        public static MissingWorkOutreachDraftResult failure(String error) {
            return new MissingWorkOutreachDraftResult(false, null, 0, 0, 0, List.of(), error);
        }
    }
}
