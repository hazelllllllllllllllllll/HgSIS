package org.hydrogen.domain.mtss;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Immutable domain models for the Universal Inbound Data Sync Hub ({@code V097}):
 * host-SIS shadow CSV/SFTP presets, universal screener imports, reusable mapping profiles,
 * and inbound Ed-Fi / MiDataHub readiness.
 */
public final class MtssSyncModels {

    private static final DateTimeFormatter UTC_STAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.US).withZone(ZoneOffset.UTC);

    private MtssSyncModels() {}

    /**
     * All ten inbound sync source kinds permitted by {@code dbo.mtss_sync_profiles} and
     * {@code dbo.mtss_sync_runs} ({@code V097}).
     */
    public enum SyncSourceKind {
        ROSTER_ONEROSTER(
                "roster_oneroster",
                "OneRoster 1.1/1.2 Roster CSV",
                "Host SIS Exports",
                "sourcedId,givenName,familyName,grades,schoolCode,status",
                "STU-1001,Maya,Patel,03,ELEM-01,active",
                false,
                true),
        SIS_ATTENDANCE_CSV(
                "sis_attendance_csv",
                "Host SIS Daily Attendance CSV",
                "Host SIS Exports",
                "sis_id,attendance_date,status_code",
                "STU-1001,2026-10-14,A",
                false,
                true),
        SIS_GRADES_CSV(
                "sis_grades_csv",
                "Host SIS Current Grades CSV",
                "Host SIS Exports",
                "sis_id,course_code,percent_score,letter_grade",
                "STU-1001,ELA-03,58.5,F",
                false,
                true),
        SIS_DISCIPLINE_CSV(
                "sis_discipline_csv",
                "Host SIS Behavior / Discipline CSV",
                "Host SIS Exports",
                "sis_id,incident_date,category,severity",
                "STU-1001,2026-10-12,disruption,major",
                false,
                true),
        SCREENER_NWEA(
                "screener_nwea",
                "NWEA MAP Growth Screener CSV",
                "Universal Screeners & Assessment Warehouses",
                "sis_id,test_date,subject,rit_score,percentile",
                "STU-1001,2026-09-18,Reading,184,22",
                true,
                true),
        SCREENER_IREADY(
                "screener_iready",
                "i-Ready Diagnostic CSV",
                "Universal Screeners & Assessment Warehouses",
                "sis_id,test_date,subject,scale_score,placement",
                "STU-1001,2026-09-20,Reading,485,Two or More Grade Levels Below",
                true,
                true),
        SCREENER_ACADIENCE(
                "screener_acadience",
                "Acadience / DIBELS Reading CSV",
                "Universal Screeners & Assessment Warehouses",
                "sis_id,test_date,measure,composite_score,benchmark_status",
                "STU-1001,2026-09-15,Reading Composite,245,Well Below Benchmark",
                true,
                true),
        SCREENER_FASTBRIDGE(
                "screener_fastbridge",
                "FastBridge Screener CSV",
                "Universal Screeners & Assessment Warehouses",
                "sis_id,test_date,subtest,score,risk_level",
                "STU-1001,2026-09-22,aReading,462,High Risk",
                true,
                true),
        SCREENER_WAREHOUSE_CSV(
                "screener_warehouse_csv",
                "Generic Assessment Warehouse CSV",
                "Universal Screeners & Assessment Warehouses",
                "sis_id,assessment_name,test_date,subject,scale_score,percentile,proficiency_band",
                "STU-1001,Fall Reading Benchmark,2026-09-25,Reading,510,24,Not Proficient",
                true,
                true),
        EDFI_INBOUND(
                "edfi_inbound",
                "Inbound Ed-Fi / MiDataHub Sync",
                "Automated Connectors",
                "",
                "",
                false,
                false);

        private final String dbValue;
        private final String label;
        private final String groupLabel;
        private final String sampleHeaders;
        private final String sampleRow;
        private final boolean screener;
        private final boolean csvImportable;

        SyncSourceKind(
                String dbValue,
                String label,
                String groupLabel,
                String sampleHeaders,
                String sampleRow,
                boolean screener,
                boolean csvImportable) {
            this.dbValue = dbValue;
            this.label = label;
            this.groupLabel = groupLabel;
            this.sampleHeaders = sampleHeaders;
            this.sampleRow = sampleRow;
            this.screener = screener;
            this.csvImportable = csvImportable;
        }

        public String dbValue() {
            return dbValue;
        }

        public String label() {
            return label;
        }

        public String groupLabel() {
            return groupLabel;
        }

        public String sampleHeaders() {
            return sampleHeaders;
        }

        public String sampleRow() {
            return sampleRow;
        }

        public boolean isScreener() {
            return screener;
        }

        public boolean isCsvImportable() {
            return csvImportable;
        }

        public static Optional<SyncSourceKind> fromDbValue(String raw) {
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            String normalized = raw.trim().toLowerCase(Locale.ROOT);
            for (SyncSourceKind kind : values()) {
                if (kind.dbValue.equals(normalized) || kind.name().equalsIgnoreCase(normalized)) {
                    return Optional.of(kind);
                }
            }
            return Optional.empty();
        }

        public static List<SyncSourceKind> sisExportKinds() {
            return List.of(ROSTER_ONEROSTER, SIS_ATTENDANCE_CSV, SIS_GRADES_CSV, SIS_DISCIPLINE_CSV);
        }

        public static List<SyncSourceKind> screenerKinds() {
            return List.of(
                    SCREENER_NWEA,
                    SCREENER_IREADY,
                    SCREENER_ACADIENCE,
                    SCREENER_FASTBRIDGE,
                    SCREENER_WAREHOUSE_CSV);
        }

        public static List<SyncSourceKind> csvImportableKinds() {
            return Arrays.stream(values()).filter(SyncSourceKind::isCsvImportable).toList();
        }
    }

    /** Saved reusable mapping profile from {@code dbo.mtss_sync_profiles}. */
    public record SyncProfileView(
            long id,
            String profileName,
            SyncSourceKind sourceKind,
            String mappingJson,
            boolean active,
            long createdByUserId,
            Instant createdAt,
            Instant updatedAt) {

        public String updatedAtFormatted() {
            Instant ts = updatedAt != null ? updatedAt : createdAt;
            return ts == null ? "—" : UTC_STAMP.format(ts);
        }
    }

    /** Audited sync execution row from {@code dbo.mtss_sync_runs}. */
    public record SyncRunView(
            long id,
            Long profileId,
            SyncSourceKind sourceKind,
            String sourceLabel,
            boolean dryRun,
            String status,
            int rowsTotal,
            int rowsMatched,
            int rowsUpserted,
            int rowsSkipped,
            String summaryJson,
            long startedByUserId,
            String startedByName,
            Instant startedAt,
            Instant finishedAt) {

        public String startedAtFormatted() {
            return startedAt == null ? "—" : UTC_STAMP.format(startedAt);
        }

        public String modeLabel() {
            return dryRun ? "Dry-run" : "Commit";
        }

        public String statusLabel() {
            if (status == null) {
                return "Unknown";
            }
            return switch (status) {
                case "completed" -> "Completed";
                case "previewed" -> "Previewed";
                case "failed" -> "Failed";
                default -> status;
            };
        }
    }

    /** Row-level validation warning or skip reason surfaced during CSV import or dry-run preview. */
    public record SyncRowIssue(int rowNumber, String identifier, String message) {}

    /** Summary returned from a dry-run preview or committed CSV sync run. */
    public record SyncPreviewResult(
            long runId,
            SyncSourceKind sourceKind,
            String sourceLabel,
            boolean dryRun,
            int rowsTotal,
            int rowsMatched,
            int rowsUpserted,
            int rowsSkipped,
            List<SyncRowIssue> issues,
            boolean ewsRecalculated) {

        public SyncPreviewResult {
            issues = issues == null ? List.of() : List.copyOf(issues);
        }
    }

    /** Read-only connection readiness snapshot for Inbound Ed-Fi / MiDataHub sync. */
    public record EdFiInboundStatus(boolean configured, String label, String endpointSummary) {}

    /** Top-level dashboard payload for {@code /district/mtss-sync}. */
    public record SyncHubDashboard(
            List<SyncProfileView> profiles,
            List<SyncRunView> recentRuns,
            EdFiInboundStatus edFiStatus,
            int activeStudentsCount,
            long totalSyncRuns) {

        public SyncHubDashboard {
            profiles = profiles == null ? List.of() : List.copyOf(profiles);
            recentRuns = recentRuns == null ? List.of() : List.copyOf(recentRuns);
        }
    }
}
