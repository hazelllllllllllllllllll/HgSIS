package org.hydrogen.domain.registrar;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;

/**
 * Immutable domain models, permission keys, and enums for Registrar Lifecycle Core ({@code V055}):
 * Year-End Rollover, Holistic Student Transfer-Out, MCL 380.1135 Records Transfer Requests, and
 * Michigan CA-60 Cumulative Record PDF export.
 */
public final class RegistrarLifecycleModels {

    private RegistrarLifecycleModels() {}

    public static final String PERM_ROLLOVER = "registrar.rollover";
    public static final String PERM_RECORDS_TRANSFER = "registrar.records_transfer";
    public static final String PERM_CA60_EXPORT = "registrar.ca60_export";

    // ---- Enums ------------------------------------------------------------------------------------------

    public enum RolloverAction {
        PROMOTE("promote", "Promote"),
        RETAIN("retain", "Retain"),
        GRADUATE("graduate", "Graduate"),
        SUMMER_HOLD("summer_hold", "Summer Hold"),
        TRANSFER_OUT("transfer_out", "Transfer Out");

        private final String dbValue;
        private final String displayLabel;

        RolloverAction(String dbValue, String displayLabel) {
            this.dbValue = dbValue;
            this.displayLabel = displayLabel;
        }

        public String dbValue() {
            return dbValue;
        }

        public String displayLabel() {
            return displayLabel;
        }

        public static RolloverAction fromDbValue(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("Rollover action is required.");
            }
            String norm = raw.strip().toLowerCase(Locale.ROOT);
            for (RolloverAction value : values()) {
                if (value.dbValue.equals(norm)) {
                    return value;
                }
            }
            throw new IllegalArgumentException("Unsupported rollover action: " + raw);
        }
    }

    public enum RolloverRunStatus {
        PREVIEW("preview", "Preview"),
        EXECUTED("executed", "Executed"),
        ROLLED_BACK("rolled_back", "Rolled Back");

        private final String dbValue;
        private final String displayLabel;

        RolloverRunStatus(String dbValue, String displayLabel) {
            this.dbValue = dbValue;
            this.displayLabel = displayLabel;
        }

        public String dbValue() {
            return dbValue;
        }

        public String displayLabel() {
            return displayLabel;
        }

        public static RolloverRunStatus fromDbValue(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("Rollover run status is required.");
            }
            String norm = raw.strip().toLowerCase(Locale.ROOT);
            for (RolloverRunStatus value : values()) {
                if (value.dbValue.equals(norm)) {
                    return value;
                }
            }
            throw new IllegalArgumentException("Unsupported rollover run status: " + raw);
        }
    }

    public enum RecordsDirection {
        INBOUND("inbound", "Inbound"),
        OUTBOUND("outbound", "Outbound");

        private final String dbValue;
        private final String displayLabel;

        RecordsDirection(String dbValue, String displayLabel) {
            this.dbValue = dbValue;
            this.displayLabel = displayLabel;
        }

        public String dbValue() {
            return dbValue;
        }

        public String displayLabel() {
            return displayLabel;
        }

        public static RecordsDirection fromDbValue(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("Records transfer direction is required.");
            }
            String norm = raw.strip().toLowerCase(Locale.ROOT);
            for (RecordsDirection value : values()) {
                if (value.dbValue.equals(norm)) {
                    return value;
                }
            }
            throw new IllegalArgumentException("Unsupported records transfer direction: " + raw);
        }
    }

    public enum RecordsRequestStatus {
        REQUESTED("requested", "Requested"),
        SENT("sent", "Sent"),
        RECEIVED("received", "Received"),
        COMPLETE("complete", "Complete"),
        OVERDUE("overdue", "Overdue");

        private final String dbValue;
        private final String displayLabel;

        RecordsRequestStatus(String dbValue, String displayLabel) {
            this.dbValue = dbValue;
            this.displayLabel = displayLabel;
        }

        public String dbValue() {
            return dbValue;
        }

        public String displayLabel() {
            return displayLabel;
        }

        public static RecordsRequestStatus fromDbValue(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("Records transfer status is required.");
            }
            String norm = raw.strip().toLowerCase(Locale.ROOT);
            for (RecordsRequestStatus value : values()) {
                if (value.dbValue.equals(norm)) {
                    return value;
                }
            }
            throw new IllegalArgumentException("Unsupported records transfer status: " + raw);
        }
    }

    // ---- Year-End Rollover Records ----------------------------------------------------------------------

    public record FeederRuleRow(
            long id,
            long fromSchoolId,
            String fromSchoolName,
            String fromGrade,
            long toSchoolId,
            String toSchoolName,
            String toGrade,
            boolean active) {}

    public record SchoolYearOption(
            long id,
            String name,
            LocalDate startDate,
            LocalDate endDate,
            boolean active) {}

    public record SchoolOption(
            long id,
            String code,
            String name) {}

    public record RolloverDecisionRow(
            long id,
            long studentId,
            String studentName,
            String localId,
            long fromSchoolId,
            String fromSchoolName,
            String fromGrade,
            String action,
            Long targetSchoolId,
            String targetSchoolName,
            String targetGrade,
            String note,
            boolean manualOverride,
            boolean applied) {}

    public record RolloverRunSummary(
            long id,
            long sourceYearId,
            String sourceYearName,
            long targetYearId,
            String targetYearName,
            String status,
            int totalStudents,
            int promoteCount,
            int retainCount,
            int graduateCount,
            int holdCount,
            int transferOutCount,
            Instant createdAt,
            Instant executedAt,
            Instant rolledBackAt) {}

    public record RolloverDashboard(
            List<SchoolYearOption> schoolYears,
            List<SchoolOption> schools,
            List<FeederRuleRow> feederRules,
            List<RolloverRunSummary> recentRuns,
            RolloverRunSummary selectedRun,
            List<RolloverDecisionRow> decisions,
            boolean canManageRollover) {

        public RolloverDashboard {
            schoolYears = schoolYears == null ? List.of() : List.copyOf(schoolYears);
            schools = schools == null ? List.of() : List.copyOf(schools);
            feederRules = feederRules == null ? List.of() : List.copyOf(feederRules);
            recentRuns = recentRuns == null ? List.of() : List.copyOf(recentRuns);
            decisions = decisions == null ? List.of() : List.copyOf(decisions);
        }
    }

    public record RolloverOverrideUpdate(
            long decisionId,
            String action,
            Long targetSchoolId,
            String targetGrade,
            String note) {}

    // ---- MCL 380.1135 Records Transfer Records ----------------------------------------------------------

    public record RecordsTransferRow(
            long id,
            Long studentId,
            String studentName,
            String localId,
            long schoolId,
            String schoolName,
            String direction,
            String partnerDistrictName,
            String partnerDistrictCode,
            String partnerContactEmail,
            LocalDate requestedDate,
            LocalDate dueDate,
            LocalDate completedDate,
            String status,
            String trackingNote,
            boolean overdue,
            long daysRemaining) {}

    public record RecordsTransferDashboard(
            List<SchoolOption> schools,
            List<RecordsTransferRow> requests,
            int openInboundCount,
            int openOutboundCount,
            int overdueCount,
            int completedCount,
            boolean canManage) {

        public RecordsTransferDashboard {
            schools = schools == null ? List.of() : List.copyOf(schools);
            requests = requests == null ? List.of() : List.copyOf(requests);
        }
    }

    public record CreateRecordsRequestCommand(
            Long studentId,
            long schoolId,
            String direction,
            String partnerDistrictName,
            String partnerDistrictCode,
            String partnerContactEmail,
            LocalDate requestedDate,
            String trackingNote) {}

    // ---- Holistic Student Transfer-Out / Withdraw Wizard Records ----------------------------------------

    public record WithdrawWizardSnapshot(
            long studentId,
            String studentName,
            String localId,
            String stateId,
            String gradeLevel,
            long schoolId,
            String schoolName,
            String status,
            Long activeEnrollmentId,
            LocalDate enrollmentStartDate,
            int activeSectionCount,
            int unreturnedAssetCount,
            int assetReplacementTotalCents,
            List<String> unreturnedAssetLabels,
            int openFeeBalanceCents,
            int cafeteriaBalanceCents,
            boolean hasActiveSpedPlan,
            boolean hasActiveHealthAlert,
            boolean hasActiveTransportAssignment,
            boolean canWithdraw,
            boolean canExportCa60,
            boolean canCreateRecordsRequest) {

        public WithdrawWizardSnapshot {
            unreturnedAssetLabels = unreturnedAssetLabels == null ? List.of() : List.copyOf(unreturnedAssetLabels);
        }
    }

    public record HolisticWithdrawCommand(
            LocalDate exitDate,
            String exitCode,
            boolean dropActiveSections,
            boolean flagUnreturnedAssets,
            boolean createOutboundRecordsRequest,
            String destinationDistrictName,
            String destinationDistrictCode,
            String destinationContactEmail,
            String note) {}

    public record HolisticWithdrawResult(
            long studentId,
            int droppedSections,
            boolean assetsFlagged,
            Long recordsRequestId,
            String summary) {}
}
