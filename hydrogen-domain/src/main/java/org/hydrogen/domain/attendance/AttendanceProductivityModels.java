package org.hydrogen.domain.attendance;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * Immutable domain models for Track 2B ({@code V045}): Bulk Attendance Entry and Automated Truancy Escalation.
 *
 * <p>Uses exact {@link BigDecimal} values for all day counts and percentages (zero floating-point math).
 */
public final class AttendanceProductivityModels {

    private AttendanceProductivityModels() {}

    /** Raised when a signed-in user lacks permission or school/caseload scope for bulk entry or truancy. */
    public static final class AttendanceProductivityAccessDeniedException extends RuntimeException {
        public AttendanceProductivityAccessDeniedException(String message) {
            super(message);
        }
    }

    // ---- Bulk Attendance Entry ----------------------------------------------------------------------

    public record BulkEntryRequest(
            long schoolId,
            String targetKind,
            Long routeId,
            Long sectionId,
            String gradeLevel,
            List<String> manualSisIds,
            LocalDate startDate,
            LocalDate endDate,
            String periodScope,
            List<String> periodCodes,
            String attendanceCode,
            boolean lockMarks,
            boolean overwriteLocked,
            String comment) {

        public BulkEntryRequest {
            manualSisIds = manualSisIds == null ? List.of() : List.copyOf(manualSisIds);
            periodCodes = periodCodes == null ? List.of() : List.copyOf(periodCodes);
        }
    }

    public record BulkConflictRow(
            long studentId,
            String sisId,
            String displayName,
            LocalDate attendanceDate,
            long sectionId,
            String periodCode,
            String existingCode,
            boolean clerkLocked,
            String existingSource) {}

    public record BulkPreviewSlot(
            long studentId,
            String sisId,
            String displayName,
            LocalDate attendanceDate,
            long sectionId,
            String sectionLabel,
            String periodCode,
            String existingCode,
            boolean clerkLocked,
            String existingSource,
            String rowStatus) {}

    public record BulkEntryPreview(
            long schoolId,
            String targetLabel,
            String attendanceCode,
            String attendanceCodeLabel,
            LocalDate startDate,
            LocalDate endDate,
            int matchedStudentCount,
            int totalTargetSlots,
            int willApplyCount,
            int lockedConflictCount,
            int unscheduledStudentDays,
            List<String> unmatchedSisIds,
            List<BulkConflictRow> lockedConflicts,
            List<BulkPreviewSlot> previewSlots,
            boolean overwriteLocked,
            String error) {

        public BulkEntryPreview {
            unmatchedSisIds = unmatchedSisIds == null ? List.of() : List.copyOf(unmatchedSisIds);
            lockedConflicts = lockedConflicts == null ? List.of() : List.copyOf(lockedConflicts);
            previewSlots = previewSlots == null ? List.of() : List.copyOf(previewSlots);
        }

        public boolean ok() {
            return error == null;
        }

        public static BulkEntryPreview failure(long schoolId, String error) {
            return new BulkEntryPreview(
                    schoolId, "", "", "", null, null, 0, 0, 0, 0, 0,
                    List.of(), List.of(), List.of(), false, Objects.requireNonNull(error, "error"));
        }
    }

    public record BulkEntryCommitResult(
            boolean ok,
            Long batchId,
            int targetStudentCount,
            int appliedCount,
            int skippedLockedCount,
            int skippedUnscheduledCount,
            String error) {

        public static BulkEntryCommitResult success(
                long batchId, int targetStudentCount, int appliedCount,
                int skippedLockedCount, int skippedUnscheduledCount) {
            return new BulkEntryCommitResult(
                    true, batchId, targetStudentCount, appliedCount, skippedLockedCount, skippedUnscheduledCount, null);
        }

        public static BulkEntryCommitResult failure(String error) {
            return new BulkEntryCommitResult(false, null, 0, 0, 0, 0, Objects.requireNonNull(error, "error"));
        }
    }

    public record BulkBatchHistoryRow(
            long id,
            long schoolId,
            String schoolName,
            String targetKind,
            String targetLabel,
            LocalDate startDate,
            LocalDate endDate,
            String periodScope,
            String attendanceCode,
            int targetStudentCount,
            int appliedCount,
            int skippedLockedCount,
            String comment,
            String actorName,
            Instant createdAt) {}

    public record BusRouteOption(
            long id,
            String routeCode,
            String routeName,
            String legType,
            int activeRiderCount) {

        public String displayLabel() {
            String leg = legType == null ? "" : legType.toUpperCase(java.util.Locale.ROOT);
            return routeCode + " — " + routeName + (leg.isEmpty() ? "" : " (" + leg + ")")
                    + " · " + activeRiderCount + (activeRiderCount == 1 ? " rider" : " riders");
        }
    }

    public record SectionOption(
            long id,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String periodCode,
            int activeRosterCount) {

        public String displayLabel() {
            String periodPart = periodCode != null && !periodCode.isBlank() ? " · " + periodCode : "";
            return courseCode + " §" + sectionNumber + " — " + courseTitle + periodPart
                    + " (" + activeRosterCount + ")";
        }
    }

    public record PeriodCodeOption(
            String code,
            String label) {}

    // ---- Truancy & Chronic Absenteeism --------------------------------------------------------------

    public record TruancyPolicy(
            BigDecimal tier1UnexcusedDays,
            BigDecimal tier2UnexcusedDays,
            BigDecimal tier3UnexcusedDays,
            BigDecimal chronicAbsenteeismPct,
            int minEnrolledDays,
            String noticeLanguageFallback) {}

    public record SchoolYearOption(
            long id,
            String name,
            LocalDate startsOn,
            LocalDate endsOn,
            boolean current) {}

    public record TruancyWatchCandidate(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            BigDecimal unexcusedDays,
            BigDecimal totalAbsentDays,
            int enrolledDays,
            BigDecimal absenceRatePct,
            String recommendedTier,
            String preferredLanguage,
            boolean chronicFlag,
            Long existingNoticeId,
            String existingNoticeStatus) {}

    public record TruancyNoticeRow(
            long id,
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            long schoolYearId,
            String schoolYearName,
            String tier,
            BigDecimal unexcusedDaysSnapshot,
            BigDecimal absenceRatePctSnapshot,
            int enrolledDaysSnapshot,
            String status,
            String languageCode,
            Instant issuedAt,
            String deliveryChannel,
            LocalDate conferenceDate,
            String conferenceNotes,
            String referralPacketSha256,
            String createdByName,
            Instant createdAt) {}

    public record TruancyDashboardCounts(
            int watchQueueCount,
            int tier1Open,
            int tier2Open,
            int tier3Open,
            int chronicCount,
            int isdReferredCount,
            int resolvedCount) {}

    public record TruancyActionResult(
            boolean ok,
            Long noticeId,
            String error) {

        public static TruancyActionResult success(Long noticeId) {
            return new TruancyActionResult(true, noticeId, null);
        }

        public static TruancyActionResult failure(String error) {
            return new TruancyActionResult(false, null, Objects.requireNonNull(error, "error"));
        }
    }

    public record TruancyAbsenceDateItem(
            LocalDate date,
            String code,
            String rawStatus,
            String localizedStatus) {}

    public record TruancyNoticeRenderModel(
            long noticeId,
            long studentId,
            String studentDisplayName,
            String studentSisId,
            String gradeLevel,
            String districtName,
            String schoolName,
            String schoolYearName,
            String tier,
            String status,
            String languageCode,
            boolean rtl,
            LocalDate issuedOn,
            BigDecimal unexcusedDays,
            BigDecimal absenceRatePct,
            int enrolledDays,
            String localizedHeading,
            String localizedTierLabel,
            String localizedSalutation,
            String localizedOpeningParagraph,
            String localizedAbsenceTableHeading,
            String localizedNextStepsHeading,
            String localizedStatutoryParagraph,
            String localizedConferenceInstructions,
            String localizedFooter,
            String labelStudent,
            String labelStudentId,
            String labelGrade,
            String labelUnexcusedDays,
            String labelAbsenceRate,
            String labelSchoolYear,
            String labelDate,
            String labelCode,
            String labelStatus,
            String labelSchoolSignature,
            String labelGuardianSignature,
            List<TruancyAbsenceDateItem> absenceDates) {

        public TruancyNoticeRenderModel {
            absenceDates = absenceDates == null ? List.of() : List.copyOf(absenceDates);
        }

        public String gradeLevelOrDash() {
            return gradeLevel != null && !gradeLevel.isBlank() ? gradeLevel : "—";
        }

        public String absenceRateText() {
            return absenceRatePct != null ? absenceRatePct.toPlainString() + "%" : "0.00%";
        }
    }

    public record TruancyPdfArtifact(
            String fileName,
            byte[] pdfBytes,
            String sha256Hex) {}
}
