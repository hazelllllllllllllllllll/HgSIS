package org.hydrogen.domain.sped;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Immutable Phase 2 domain records and commands for the Special Programs Suite:
 * <ul>
 *   <li>Related-Service Provider Assignments ({@code dbo.plan_service_providers});</li>
 *   <li>Individual &amp; Group Service Delivery Sessions ({@code dbo.sped_service_delivery_sessions}),
 *       Prescribed-vs-Delivered Compliance Variance Dashboard, and Clinical Supervisor Co-Sign Queue;</li>
 *   <li>Periodic IEP Goal Progress Reports &amp; Entries ({@code dbo.sped_goal_progress_reports},
 *       {@code dbo.sped_goal_progress_entries}) and Portal-Safe Published Summaries;</li>
 *   <li>Teacher Tier-1 Accommodation Read-Receipts &amp; Case-Manager Compliance Audit Matrix
 *       ({@code dbo.plan_accommodation_receipts});</li>
 *   <li>Michigan SBS / Medicaid Parent Consent Ledger ({@code dbo.sped_medicaid_consents}), Eligible Sessions,
 *       Immutable Claim Batches &amp; Lines ({@code dbo.sped_medicaid_claim_batches},
 *       {@code dbo.sped_medicaid_claim_lines}), and Local Zero-Egress 837P CSV/JSON Export Payloads.</li>
 * </ul>
 */
public final class SpecialProgramsPhase2Models {

    private SpecialProgramsPhase2Models() {}

    // ---- 1. Related-Service Provider Assignments -------------------------------------------------------

    public record ServiceProviderAssignment(
            long id,
            long supportPlanId,
            Long planServiceMinutesId,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            long schoolId,
            long providerUserId,
            String providerDisplayName,
            String discipline,
            String providerNpi,
            boolean requiresCosign,
            Long supervisorUserId,
            String supervisorDisplayName,
            LocalDate startsOn,
            LocalDate endsOn,
            boolean active,
            Long assignedByUserId,
            Instant createdAt,
            Instant updatedAt) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }
    }

    public record AssignServiceProviderCommand(
            long supportPlanId,
            Long planServiceMinutesId,
            long providerUserId,
            String discipline,
            String providerNpi,
            boolean requiresCosign,
            Long supervisorUserId,
            LocalDate startsOn,
            LocalDate endsOn) {}

    // ---- 2. Individual & Group Service Delivery Sessions, Variance Dashboard & Co-Sign Queue -----------

    public record ServiceDeliverySession(
            long id,
            long supportPlanId,
            long planServiceMinutesId,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            long schoolId,
            long providerUserId,
            String providerDisplayName,
            String serviceType,
            String providerDiscipline,
            LocalDate sessionDate,
            LocalTime startTimeLocal,
            LocalTime endTimeLocal,
            String deliveryMode,
            String groupSessionKey,
            int groupSize,
            String sessionStatus,
            String missedReasonCode,
            BigDecimal deliveredMinutes,
            boolean makeupSession,
            BigDecimal makeupOwedMinutes,
            String cptHcpcsCode,
            String icd10Code,
            String sessionNote,
            String cosignStatus,
            Long cosignedByUserId,
            String cosignedByName,
            Instant cosignedAt,
            Instant voidedAt,
            String voidReason,
            Instant createdAt,
            Instant updatedAt) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }

        public boolean isVoided() {
            return voidedAt != null;
        }
    }

    public record LogServiceSessionCommand(
            long supportPlanId,
            long planServiceMinutesId,
            LocalDate sessionDate,
            LocalTime startTimeLocal,
            LocalTime endTimeLocal,
            String deliveryMode,
            String sessionStatus,
            String missedReasonCode,
            BigDecimal deliveredMinutes,
            boolean makeupSession,
            BigDecimal makeupOwedMinutes,
            String cptHcpcsCode,
            String icd10Code,
            String sessionNote) {}

    public record GroupStudentSessionItem(
            long supportPlanId,
            long planServiceMinutesId,
            String sessionStatus,
            String missedReasonCode,
            BigDecimal deliveredMinutes,
            boolean makeupSession,
            BigDecimal makeupOwedMinutes,
            String cptHcpcsCode,
            String icd10Code,
            String sessionNote) {}

    public record LogGroupServiceSessionCommand(
            LocalDate sessionDate,
            LocalTime startTimeLocal,
            LocalTime endTimeLocal,
            String deliveryMode,
            List<GroupStudentSessionItem> items) {

        public LogGroupServiceSessionCommand {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public record CosignDecisionCommand(
            boolean approve,
            String supervisorNote) {}

    public record ServiceComplianceRow(
            long planServiceMinutesId,
            long supportPlanId,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            long schoolId,
            String schoolName,
            String serviceType,
            String serviceCategory,
            String providerDiscipline,
            Long primaryProviderUserId,
            String primaryProviderName,
            BigDecimal prescribedMinutesPerPeriod,
            String frequencyUnit,
            int sessionCount,
            BigDecimal deliveredMinutes,
            BigDecimal makeupOwedMinutes,
            BigDecimal varianceMinutes,
            BigDecimal compliancePct,
            int pendingCosignCount) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }
    }

    public record ServiceComplianceDashboard(
            int totalServiceRows,
            int belowTargetCount,
            BigDecimal totalPrescribedMinutes,
            BigDecimal totalDeliveredMinutes,
            BigDecimal totalMakeupOwedMinutes,
            int pendingCosignCount,
            List<ServiceComplianceRow> rows) {

        public ServiceComplianceDashboard {
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    // ---- 3. Periodic Goal Progress Reports & Portal-Safe Published Summaries ---------------------------

    public record GoalProgressEntry(
            long id,
            long progressReportId,
            long planGoalId,
            Integer goalNumber,
            String domain,
            String goalText,
            String targetCriteria,
            String progressCode,
            BigDecimal probeScoreValue,
            String probeScoreUnit,
            String narrative,
            long recordedByUserId,
            String recordedByName,
            Instant recordedAt,
            Instant updatedAt) {

        public String progressLabel() {
            if (progressCode == null || progressCode.isBlank()) {
                return "";
            }
            return switch (progressCode.toLowerCase(Locale.ROOT)) {
                case "mastered" -> "Mastered";
                case "sufficient_progress" -> "Sufficient Progress";
                case "emerging_progress" -> "Emerging Progress";
                case "insufficient_progress" -> "Insufficient Progress";
                case "not_introduced" -> "Not Yet Introduced";
                default -> progressCode;
            };
        }
    }

    public record GoalProgressReport(
            long id,
            long supportPlanId,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            long schoolId,
            String schoolName,
            String planType,
            long gradingPeriodId,
            String gradingPeriodCode,
            String gradingPeriodName,
            LocalDate gradingPeriodStartsOn,
            LocalDate gradingPeriodEndsOn,
            String status,
            boolean publishedToPortal,
            Instant publishedAt,
            Long publishedByUserId,
            String publishedByName,
            String pdfSha256Hex,
            Instant guardianViewedAt,
            Instant createdAt,
            Instant updatedAt,
            List<GoalProgressEntry> entries) {

        public GoalProgressReport {
            entries = entries == null ? List.of() : List.copyOf(entries);
        }

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }

        public boolean isPublished() {
            return "published".equalsIgnoreCase(status);
        }
    }

    public record GoalProgressEntryInput(
            long planGoalId,
            String progressCode,
            BigDecimal probeScoreValue,
            String probeScoreUnit,
            String narrative) {}

    public record SaveGoalProgressReportCommand(
            long supportPlanId,
            long gradingPeriodId,
            String status,
            List<GoalProgressEntryInput> entries) {

        public SaveGoalProgressReportCommand {
            entries = entries == null ? List.of() : List.copyOf(entries);
        }
    }

    public record BatchPublishProgressResult(
            long schoolId,
            long gradingPeriodId,
            int publishedCount,
            int skippedCount,
            List<Long> publishedReportIds,
            List<String> skippedReasons) {

        public BatchPublishProgressResult {
            publishedReportIds = publishedReportIds == null ? List.of() : List.copyOf(publishedReportIds);
            skippedReasons = skippedReasons == null ? List.of() : List.copyOf(skippedReasons);
        }
    }

    public record PublishedProgressReportSummary(
            long reportId,
            long supportPlanId,
            long studentId,
            String planType,
            long gradingPeriodId,
            String gradingPeriodCode,
            String gradingPeriodName,
            LocalDate gradingPeriodStartsOn,
            LocalDate gradingPeriodEndsOn,
            Instant publishedAt,
            String pdfSha256Hex,
            Instant guardianViewedAt,
            int goalCount) {

        public String planTypeLabel() {
            return "plan_504".equalsIgnoreCase(planType) ? "Section 504" : "IEP";
        }
    }

    // ---- 4. Teacher Accommodation Read-Receipts & Compliance Audit Matrix ------------------------------

    public record TeacherAccommodationQueueItem(
            long supportPlanId,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            long schoolId,
            long schoolYearId,
            Long sectionId,
            String courseTitle,
            String sectionNumber,
            String planType,
            boolean hostOnly,
            String currentRevisionSha256,
            boolean acknowledged,
            Instant acknowledgedAt,
            List<PlanAccommodation> accommodations) {

        public TeacherAccommodationQueueItem {
            accommodations = accommodations == null ? List.of() : List.copyOf(accommodations);
        }

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }
    }

    public record AccommodationReceiptRecord(
            long id,
            long supportPlanId,
            long studentId,
            long schoolYearId,
            long teacherUserId,
            Long sectionId,
            String planRevisionSha256,
            Instant acknowledgedAt) {}

    public record PlanTeacherReceiptStatus(
            long teacherUserId,
            String teacherDisplayName,
            Long sectionId,
            String courseTitle,
            String sectionNumber,
            boolean acknowledgedCurrentRevision,
            String lastAcknowledgedSha256,
            Instant acknowledgedAt) {}

    public record PlanReceiptAuditRow(
            long supportPlanId,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            long schoolId,
            String schoolName,
            String planType,
            String currentRevisionSha256,
            int activeAccommodationCount,
            int assignedTeacherCount,
            int acknowledgedTeacherCount,
            BigDecimal compliancePct,
            List<PlanTeacherReceiptStatus> teachers) {

        public PlanReceiptAuditRow {
            teachers = teachers == null ? List.of() : List.copyOf(teachers);
        }

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }
    }

    public record AccommodationReceiptAuditMatrix(
            int totalPlans,
            int fullyAcknowledgedPlans,
            int totalAssignments,
            int acknowledgedAssignments,
            BigDecimal overallCompliancePct,
            List<PlanReceiptAuditRow> plans) {

        public AccommodationReceiptAuditMatrix {
            plans = plans == null ? List.of() : List.copyOf(plans);
        }
    }

    // ---- 5. Michigan SBS / Medicaid Consent Ledger, Eligible Sessions, Batches & 837P Export -----------

    public record MedicaidConsentRecord(
            long id,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            String medicaidBeneficiaryId,
            String consentStatus,
            Long consentSignatureId,
            LocalDate consentedOn,
            LocalDate revokedOn,
            LocalDate lastAnnualNoticeOn,
            LocalDate physicianReferralOn,
            String physicianNpi,
            Instant createdAt,
            Instant updatedAt) {

        public boolean isActiveConsent() {
            return "consented".equalsIgnoreCase(consentStatus) && revokedOn == null;
        }
    }

    public record UpsertMedicaidConsentCommand(
            long studentId,
            String medicaidBeneficiaryId,
            String consentStatus,
            Long consentSignatureId,
            LocalDate consentedOn,
            LocalDate revokedOn,
            LocalDate lastAnnualNoticeOn,
            LocalDate physicianReferralOn,
            String physicianNpi) {}

    public record MedicaidEligibleSession(
            long sessionId,
            long supportPlanId,
            long planServiceMinutesId,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            String medicaidBeneficiaryId,
            long schoolId,
            LocalDate sessionDate,
            String providerDiscipline,
            long renderingProviderUserId,
            String renderingProviderName,
            String renderingProviderNpi,
            boolean providerRequiresCosign,
            String cosignStatus,
            Long supervisingProviderUserId,
            String supervisingProviderName,
            String supervisingProviderNpi,
            String cptHcpcsCode,
            String icd10Code,
            BigDecimal deliveredMinutes,
            int groupSize,
            boolean parentConsentActive,
            boolean physicianReferralOnFile,
            boolean billable,
            BigDecimal computedUnits,
            List<String> blockingErrors,
            List<String> warnings) {

        public MedicaidEligibleSession {
            computedUnits = computedUnits == null ? BigDecimal.ZERO : computedUnits;
            blockingErrors = blockingErrors == null ? List.of() : List.copyOf(blockingErrors);
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }
    }

    public record MedicaidClaimLine(
            long id,
            long batchId,
            long serviceDeliverySessionId,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            String medicaidBeneficiaryId,
            LocalDate serviceDate,
            String cptHcpcsCode,
            String icd10Code,
            BigDecimal serviceUnits,
            long renderingProviderUserId,
            String renderingProviderNpi,
            Long supervisingProviderUserId,
            String supervisingProviderNpi,
            boolean finalized,
            Instant createdAt) {

        public String studentDisplayName() {
            return studentLastName + ", " + studentFirstName;
        }
    }

    public record MedicaidClaimBatch(
            long id,
            long schoolYearId,
            String batchCode,
            String exportFormat,
            LocalDate serviceFromDate,
            LocalDate serviceToDate,
            String status,
            int lineCount,
            BigDecimal totalUnits,
            String payloadSha256Hex,
            long createdByUserId,
            Long finalizedByUserId,
            Instant finalizedAt,
            Instant createdAt,
            List<MedicaidClaimLine> lines) {

        public MedicaidClaimBatch {
            lines = lines == null ? List.of() : List.copyOf(lines);
        }

        public boolean isFinalized() {
            return "finalized".equalsIgnoreCase(status);
        }
    }

    public record CreateMedicaidBatchCommand(
            Long schoolYearId,
            String batchCode,
            String exportFormat,
            LocalDate serviceFromDate,
            LocalDate serviceToDate,
            List<Long> sessionIds) {

        public CreateMedicaidBatchCommand {
            sessionIds = sessionIds == null ? List.of() : List.copyOf(sessionIds);
        }
    }

    public record MedicaidExportPayload(
            long batchId,
            String batchCode,
            String exportFormat,
            String fileName,
            String contentType,
            String sha256Hex,
            byte[] bytes) {

        public MedicaidExportPayload {
            Objects.requireNonNull(batchCode, "batchCode");
            Objects.requireNonNull(exportFormat, "exportFormat");
            Objects.requireNonNull(fileName, "fileName");
            Objects.requireNonNull(contentType, "contentType");
            Objects.requireNonNull(sha256Hex, "sha256Hex");
            bytes = bytes == null ? new byte[0] : bytes.clone();
        }

        @Override
        public byte[] bytes() {
            return bytes.clone();
        }
    }
}
