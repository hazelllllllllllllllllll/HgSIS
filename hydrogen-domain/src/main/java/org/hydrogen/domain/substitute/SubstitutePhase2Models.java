package org.hydrogen.domain.substitute;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Immutable value objects, vendor CSV presets, payroll reconciliation rows, webhook records,
 * and end-of-day feedback models for Substitute Console Phase 2.
 */
public final class SubstitutePhase2Models {

    private SubstitutePhase2Models() {}

    public static final String PRESET_FRONTLINE = "frontline";
    public static final String PRESET_RED_ROVER = "red_rover";
    public static final String PRESET_EDUSTAFF = "edustaff";
    public static final String PRESET_GENERIC_CSV = "generic_csv";

    public static final Map<String, String> IMPORT_PRESETS = orderedMap(
            PRESET_FRONTLINE, "Frontline / Aesop",
            PRESET_RED_ROVER, "Red Rover",
            PRESET_EDUSTAFF, "EDUStaff",
            PRESET_GENERIC_CSV, "Generic CSV");

    public static final Map<String, String> WEBHOOK_VENDORS = orderedMap(
            "frontline", "Frontline / Aesop",
            "red_rover", "Red Rover",
            "edustaff", "EDUStaff",
            "pesg", "PESG",
            "other", "Generic webhook");

    public static final String RATING_SMOOTH = "smooth";
    public static final String RATING_MINOR_ISSUES = "minor_issues";
    public static final String RATING_NEEDED_SUPPORT = "needed_support";

    public static final Set<String> VALID_RATINGS = Set.of(
            RATING_SMOOTH, RATING_MINOR_ISSUES, RATING_NEEDED_SUPPORT);

    public static String ratingLabel(String rating) {
        if (rating == null) return "Smooth day";
        return switch (rating.trim().toLowerCase(Locale.ROOT)) {
            case RATING_MINOR_ISSUES -> "Minor issues";
            case RATING_NEEDED_SUPPORT -> "Needed support";
            default -> "Smooth day";
        };
    }

    /** Maps a UI import preset or vendor label to a valid {@code dbo.substitute_assignments.external_vendor} value. */
    public static String toDbVendor(String presetOrVendor) {
        if (presetOrVendor == null || presetOrVendor.isBlank()) {
            return "other";
        }
        return switch (presetOrVendor.trim().toLowerCase(Locale.ROOT)) {
            case "frontline", "aesop", "frontline_aesop" -> "frontline";
            case "red_rover", "redrover" -> "red_rover";
            case "edustaff" -> "edustaff";
            case "pesg" -> "pesg";
            case "district_pool" -> "district_pool";
            default -> "other";
        };
    }

    /** Maps a vendor label to a valid {@code dbo.substitute_inbound_webhooks.vendor} value. */
    public static String toWebhookVendor(String vendor) {
        String db = toDbVendor(vendor);
        return "district_pool".equals(db) ? "other" : db;
    }

    /** Optional column header overrides for Generic CSV or vendor-specific CSV absence imports. */
    public record CsvColumnMapping(
            String jobIdCol,
            String teacherEmailCol,
            String teacherStaffIdCol,
            String startsOnCol,
            String endsOnCol,
            String spanCol,
            String subFirstCol,
            String subLastCol,
            String subEmailCol,
            String statusCol) {

        public static CsvColumnMapping forPreset(String preset) {
            if (preset == null) {
                return genericPreset();
            }
            return switch (preset.trim().toLowerCase(Locale.ROOT)) {
                case PRESET_FRONTLINE -> new CsvColumnMapping(
                        "Confirmation #", "Teacher Email", "Employee ID",
                        "Absence Date", "End Date", "Duration",
                        "Substitute First Name", "Substitute Last Name", "Substitute Email", "Status");
                case PRESET_RED_ROVER -> new CsvColumnMapping(
                        "Job ID", "Absent Employee Email", "Employee External ID",
                        "Date", "End Date", "Span",
                        "Sub First Name", "Sub Last Name", "Sub Email", "Status");
                case PRESET_EDUSTAFF -> new CsvColumnMapping(
                        "Assignment ID", "Teacher Email", "PIC",
                        "Start Date", "End Date", "Day Type",
                        "Sub First", "Sub Last", "Sub Email", "Job Status");
                default -> genericPreset();
            };
        }

        public static CsvColumnMapping genericPreset() {
            return new CsvColumnMapping(
                    "job_id", "teacher_email", "teacher_staff_id",
                    "starts_on", "ends_on", "span",
                    "sub_first_name", "sub_last_name", "sub_email", "status");
        }

        public CsvColumnMapping mergeOverrides(CsvColumnMapping overrides) {
            if (overrides == null) {
                return this;
            }
            return new CsvColumnMapping(
                    pick(overrides.jobIdCol(), jobIdCol),
                    pick(overrides.teacherEmailCol(), teacherEmailCol),
                    pick(overrides.teacherStaffIdCol(), teacherStaffIdCol),
                    pick(overrides.startsOnCol(), startsOnCol),
                    pick(overrides.endsOnCol(), endsOnCol),
                    pick(overrides.spanCol(), spanCol),
                    pick(overrides.subFirstCol(), subFirstCol),
                    pick(overrides.subLastCol(), subLastCol),
                    pick(overrides.subEmailCol(), subEmailCol),
                    pick(overrides.statusCol(), statusCol));
        }

        private static String pick(String override, String fallback) {
            return (override != null && !override.isBlank()) ? override.trim() : fallback;
        }
    }

    /** One parsed row from an absence CSV dry-run preview or commit. */
    public record ImportPreviewRow(
            int rowNumber,
            String externalJobId,
            String teacherLookup,
            String resolvedTeacherName,
            LocalDate startsOn,
            LocalDate endsOn,
            String coverageSpan,
            String coverageTier,
            String substituteName,
            String action,
            String detail) {}

    /** Result of dry-run preview or committed absence CSV import. */
    public record AbsenceImportResult(
            boolean committed,
            Long importRunId,
            String preset,
            String dbVendor,
            long schoolId,
            int totalRows,
            int createdCount,
            int updatedCount,
            int unchangedCount,
            int cancelledCount,
            int errorCount,
            List<ImportPreviewRow> rows,
            String errorSummary) {

        public AbsenceImportResult {
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    /** Summary row from {@code dbo.substitute_import_runs}. */
    public record ImportRunSummary(
            long id,
            Long schoolId,
            String schoolName,
            String vendor,
            String sourceKind,
            String status,
            int createdCount,
            int updatedCount,
            int unchangedCount,
            int cancelledCount,
            int errorCount,
            String errorSummary,
            Instant startedAt,
            String startedAtLabel) {}

    /** Configured inbound webhook endpoint row (secret is never exposed after creation/rotation). */
    public record WebhookEndpointSummary(
            long id,
            Long schoolId,
            String schoolName,
            String vendor,
            String vendorLabel,
            String label,
            boolean active,
            Instant lastReceivedAt,
            String lastReceivedLabel,
            Instant createdAt,
            String endpointPath) {}

    /** One-time return payload on webhook creation or secret rotation. Plaintext is never persisted. */
    public record CreatedWebhookEndpoint(
            long id,
            Long schoolId,
            String vendor,
            String label,
            String plaintextSecret,
            String endpointPath) {

        @Override
        public String toString() {
            return "CreatedWebhookEndpoint[id=" + id + ", vendor=" + vendor + ", label=" + label + ", secret=<redacted>]";
        }
    }

    /** Outcome of verifying and ingesting a signed vendor webhook event. */
    public record WebhookIngestResult(
            long importRunId,
            long endpointId,
            String status,
            int createdCount,
            int updatedCount,
            int unchangedCount,
            int cancelledCount,
            int errorCount,
            String message) {}

    /** One reconciled payroll/timecard line for a substitute coverage assignment. */
    public record PayrollRow(
            long assignmentId,
            long schoolId,
            String schoolName,
            LocalDate startsOn,
            LocalDate endsOn,
            int coveredDays,
            String coverageTier,
            String coverageTierLabel,
            String coverageSpan,
            String coverageSpanLabel,
            String externalVendor,
            String externalJobId,
            String absentTeacherName,
            String substituteName,
            String substituteEmail,
            int sectionCount,
            BigDecimal coverageUnits,
            BigDecimal estimatedHours,
            String visitorCheckInLabel,
            String visitorCheckOutLabel,
            int attendanceSheetsSubmitted,
            String reconciliationStatus,
            String reconciliationLabel) {}

    /** Aggregated payroll reconciliation view for a pay period. */
    public record PayrollSummary(
            LocalDate fromDate,
            LocalDate toDate,
            Long schoolId,
            String vendorFilter,
            int totalAssignments,
            BigDecimal totalUnits,
            BigDecimal totalHours,
            int exceptionCount,
            List<PayrollRow> rows) {

        public PayrollSummary {
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    /** Formula-safe RFC-4180 CSV payload for payroll export. */
    public record PayrollExportResult(String fileName, byte[] content, int rowCount) {}

    /** Input for submitting an End-of-Day period note from a substitute (Tier 1 Day Pass or Tier 2/3 user). */
    public record PeriodNoteInput(
            long assignmentId,
            long sectionId,
            LocalDate noteDate,
            String overallRating,
            String workCompleted,
            String shoutOuts,
            boolean flagForAdmin,
            String adminHeadsUpNote,
            List<Long> flaggedStudentIds) {

        public PeriodNoteInput {
            flaggedStudentIds = flaggedStudentIds == null ? List.of() : List.copyOf(flaggedStudentIds);
        }
    }

    /** One End-of-Day substitute feedback note shown to the returning teacher and/or school admin. */
    public record PeriodNoteSummary(
            long id,
            long assignmentId,
            long sectionId,
            long schoolId,
            String schoolName,
            LocalDate noteDate,
            String noteDateLabel,
            String sectionLabel,
            String absentTeacherName,
            String submittedByName,
            String overallRating,
            String ratingLabel,
            String workCompleted,
            String shoutOuts,
            boolean flagForAdmin,
            String adminHeadsUpNote,
            List<String> flaggedStudentNames,
            Instant teacherReviewedAt,
            String teacherReviewedByName,
            Instant adminReviewedAt,
            String adminReviewedByName,
            boolean unreadForCurrentActor) {

        public PeriodNoteSummary {
            flaggedStudentNames = flaggedStudentNames == null ? List.of() : List.copyOf(flaggedStudentNames);
        }
    }

    /** Complete End-of-Day substitute feedback summary model for {@code GET /substitutes/feedback}. */
    public record FeedbackDashboardView(
            int totalNotes,
            int unreadCount,
            int flaggedForAdminCount,
            int smoothCount,
            List<PeriodNoteSummary> notes,
            boolean canViewAllSchools,
            boolean adminView) {

        public FeedbackDashboardView {
            notes = notes == null ? List.of() : List.copyOf(notes);
        }
    }

    private static Map<String, String> orderedMap(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put(pairs[i], pairs[i + 1]);
        }
        return java.util.Collections.unmodifiableMap(map);
    }
}
