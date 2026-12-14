package org.hydrogen.domain.standards;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.hydrogen.domain.reportcards.ReportCardModels;
import org.hydrogen.domain.reportcards.ReportCardModels.PrintView;

/**
 * Immutable models for K-5 Standards Gradebook and K-12 Report Cards Phase 2:
 * bulk batch PDF print and mailing queue, released report cards in the family and student portals,
 * and the K-5 family standards mastery progress summary.
 */
public final class StandardsPhase2Models {

    private StandardsPhase2Models() {}

    public static final String FORMAT_MERGED_DUPLEX_PDF = "merged_duplex_pdf";
    public static final String FORMAT_ZIP_PER_STUDENT = "zip_per_student";

    public static final String SORT_HOMEROOM = "homeroom";
    public static final String SORT_GRADE = "grade";
    public static final String SORT_ZIP = "zip";

    public static final String SCOPE_ALL = "all";
    public static final String SCOPE_UNVIEWED_ONLY = "unviewed_only";

    // ---- Bulk print & mailing queue ----------------------------------------------------------------------

    /** Request to assemble language-grouped bulk print packets for a published report card run. */
    public record BulkPrintRequest(
            long schoolId,
            long runId,
            String sortOrder,
            String languageFilter,
            String recipientScope,
            String outputFormat,
            boolean duplexPad,
            boolean includeCoverSheets,
            boolean includeDualEnglish) {

        public BulkPrintRequest {
            sortOrder = normalizeSortOrder(sortOrder);
            languageFilter = normalizeLanguageFilter(languageFilter);
            recipientScope = SCOPE_UNVIEWED_ONLY.equals(recipientScope) ? SCOPE_UNVIEWED_ONLY : SCOPE_ALL;
            outputFormat = FORMAT_ZIP_PER_STUDENT.equals(outputFormat) ? FORMAT_ZIP_PER_STUDENT : FORMAT_MERGED_DUPLEX_PDF;
        }

        public static BulkPrintRequest defaults(long schoolId, long runId) {
            return new BulkPrintRequest(
                    schoolId, runId, SORT_HOMEROOM, "all", SCOPE_ALL, FORMAT_MERGED_DUPLEX_PDF, true, true, false);
        }

        private static String normalizeSortOrder(String raw) {
            if (SORT_GRADE.equalsIgnoreCase(raw)) {
                return SORT_GRADE;
            }
            if (SORT_ZIP.equalsIgnoreCase(raw)) {
                return SORT_ZIP;
            }
            return SORT_HOMEROOM;
        }

        private static String normalizeLanguageFilter(String raw) {
            if (raw == null || raw.isBlank() || "all".equalsIgnoreCase(raw.strip())) {
                return "all";
            }
            String normalized = ReportCardModels.normalizeLanguage(raw);
            return ReportCardModels.LANGUAGES.contains(normalized) ? normalized : "all";
        }
    }

    /** Per-language summary row in the bulk print queue. */
    public record BulkPrintLanguageSummary(
            String languageCode,
            String label,
            int totalCards,
            int portalViewedCount,
            boolean nativePdf) {}

    /** One persisted 24-hour print packet stored in {@code dbo.report_card_print_packets}. */
    public record BulkPrintLanguagePacket(
            long packetId,
            long runId,
            String languageCode,
            String formatCode,
            String fileName,
            String contentType,
            long byteLength,
            int studentCount,
            int bengaliManualCount,
            LocalDateTime expiresAtUtc,
            LocalDateTime createdAtUtc,
            boolean pdfDownloadable) {

        public String formattedSize() {
            if (byteLength >= 1024L * 1024L) {
                return String.format(java.util.Locale.ROOT, "%.1f MB", byteLength / (1024.0 * 1024.0));
            }
            if (byteLength >= 1024L) {
                return String.format(java.util.Locale.ROOT, "%.1f KB", byteLength / 1024.0);
            }
            return byteLength + " B";
        }
    }

    /** Job progress and language-grouped packet overview for a published report card run. */
    public record BulkPrintJobSummary(
            long runId,
            long schoolId,
            String schoolName,
            String periodCode,
            String runLabel,
            String runStatus,
            String bulkPrintStatus,
            String bulkPrintFormat,
            int totalStudents,
            int processedStudents,
            int englishCount,
            int spanishCount,
            int arabicCount,
            int bengaliCount,
            List<BulkPrintLanguageSummary> languageSummaries,
            List<BulkPrintLanguagePacket> packets,
            LocalDateTime updatedAtUtc) {

        public BulkPrintJobSummary {
            languageSummaries = List.copyOf(Objects.requireNonNull(languageSummaries, "languageSummaries"));
            packets = List.copyOf(Objects.requireNonNull(packets, "packets"));
        }

        public boolean hasBengaliQueue() {
            return bengaliCount > 0;
        }

        public boolean hasArabicQueue() {
            return arabicCount > 0;
        }

        public boolean inProgress() {
            return "queued".equals(bulkPrintStatus) || "running".equals(bulkPrintStatus);
        }

        public boolean ready() {
            return "ready".equals(bulkPrintStatus);
        }

        public boolean failed() {
            return "failed".equals(bulkPrintStatus);
        }

        public int progressMax() {
            return Math.max(1, totalStudents);
        }
    }

    /** Binary download payload for a persisted print packet. */
    public record BulkPrintPacketDownload(
            long packetId,
            long runId,
            String languageCode,
            String fileName,
            String contentType,
            byte[] bytes) {}

    /** One student card inside a UTF-8 browser-print batch queue (Bengali or Arabic RTL). */
    public record BengaliStudentCard(
            long snapshotId,
            long studentId,
            String sisId,
            String studentName,
            String gradeLevel,
            String homeroomTeacher,
            String postalCode,
            String languageCode,
            boolean rtl,
            PrintView printView) {}

    /** Multi-student UTF-8 browser-print batch queue view (primary path for Bengali and Arabic RTL). */
    public record BengaliPrintBatchView(
            long runId,
            long schoolId,
            String schoolName,
            String periodCode,
            String runLabel,
            String languageCode,
            boolean rtl,
            boolean duplexPad,
            List<BengaliStudentCard> cards) {

        public BengaliPrintBatchView {
            cards = List.copyOf(Objects.requireNonNull(cards, "cards"));
        }
    }

    // ---- Parent & Student Portal: released report cards --------------------------------------------------

    /** One released, current report card snapshot visible in the Family or Student Portal. */
    public record PortalReleasedReportCard(
            long snapshotId,
            long runId,
            long studentId,
            String runLabel,
            String periodCode,
            String periodName,
            String cardKind,
            int versionNumber,
            LocalDate issuedDate,
            String primaryLanguage,
            String renderFormat,
            String honorRollStatus,
            BigDecimal termUnweightedGpa,
            BigDecimal termWeightedGpa,
            LocalDateTime portalReleaseAtUtc,
            boolean familyViewed) {

        public boolean isRevised() {
            return versionNumber > 1;
        }

        public boolean isProgressReport() {
            return "progress_report".equals(cardKind);
        }

        public boolean isK5() {
            return ReportCardModels.KIND_K5.equals(cardKind);
        }

        public String displayTitle() {
            if (runLabel != null && !runLabel.isBlank()) {
                return runLabel;
            }
            if (isProgressReport()) {
                return periodName + " progress report";
            }
            return periodName + " report card";
        }
    }

    /** Portal workspace showing all released report cards for one authorized student. */
    public record PortalReportCardsWorkspace(
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            String schoolName,
            ViewerRole viewerRole,
            String viewerPreferredLanguage,
            boolean adultStudent,
            boolean standardsModuleEnabled,
            boolean k5Student,
            List<PortalReleasedReportCard> releasedCards) {

        public PortalReportCardsWorkspace {
            releasedCards = List.copyOf(Objects.requireNonNull(releasedCards, "releasedCards"));
        }

        public boolean prefersPdf() {
            return ReportCardModels.isPdfLanguage(viewerPreferredLanguage);
        }
    }

    // ---- Parent & Student Portal: family standards mastery progress summary ------------------------------

    /**
     * Domain-level mastery counts and server-computed SVG geometry ({@code viewBox="0 0 200 10"}) for the flat
     * segmented mastery bar. Coordinates live purely in SVG attributes (zero inline CSS styles).
     *
     * <p>Buckets map cleanly to mastery levels:
     * {@code exceedsCount} (4 / M), {@code meetsCount} (3 or C / P), {@code progressingCount} (2 or S / D),
     * {@code concernCount} (1 or R / B), and {@code notAssessedCount} (NA / N).
     */
    public record PortalDomainMasteryBar(
            long domainId,
            String domainCode,
            String domainName,
            String domainKind,
            String teacherName,
            String scaleKind,
            int totalStandards,
            int exceedsCount,
            int meetsCount,
            int progressingCount,
            int concernCount,
            int notAssessedCount,
            int exceedsX,
            int exceedsWidth,
            int meetsX,
            int meetsWidth,
            int progressingX,
            int progressingWidth,
            int concernX,
            int concernWidth,
            int notAssessedX,
            int notAssessedWidth,
            String ariaLabel,
            String countsLine) {

        public static final int BAR_VIEWBOX_WIDTH = 200;

        public int mCount() {
            return exceedsCount;
        }

        public int pCount() {
            return meetsCount;
        }

        public int dCount() {
            return progressingCount;
        }

        public int bCount() {
            return concernCount;
        }

        public int nCount() {
            return notAssessedCount;
        }

        /** Builds a domain mastery bar with exact server-computed SVG segment offsets summing to 200. */
        public static PortalDomainMasteryBar of(
                long domainId,
                String domainCode,
                String domainName,
                String domainKind,
                String teacherName,
                String scaleKind,
                int exceedsCount,
                int meetsCount,
                int progressingCount,
                int concernCount,
                int notAssessedCount) {
            int total = exceedsCount + meetsCount + progressingCount + concernCount + notAssessedCount;
            int[] counts = {exceedsCount, meetsCount, progressingCount, concernCount, notAssessedCount};
            int[] widths = new int[5];
            int[] xs = new int[5];
            if (total > 0) {
                int used = 0;
                int lastNonZero = -1;
                for (int i = 0; i < 5; i++) {
                    if (counts[i] > 0) {
                        lastNonZero = i;
                        widths[i] = (int) Math.round((counts[i] * (double) BAR_VIEWBOX_WIDTH) / total);
                        if (widths[i] == 0) {
                            widths[i] = 1;
                        }
                        used += widths[i];
                    }
                }
                if (lastNonZero >= 0) {
                    int diff = BAR_VIEWBOX_WIDTH - used;
                    widths[lastNonZero] = Math.max(1, widths[lastNonZero] + diff);
                    // Re-balance if clamping made sum exceed viewBox width.
                    int sum = widths[0] + widths[1] + widths[2] + widths[3] + widths[4];
                    if (sum > BAR_VIEWBOX_WIDTH) {
                        int overflow = sum - BAR_VIEWBOX_WIDTH;
                        for (int i = 0; i < 5 && overflow > 0; i++) {
                            int trim = Math.min(overflow, Math.max(0, widths[i] - 1));
                            widths[i] -= trim;
                            overflow -= trim;
                        }
                    }
                }
                int cursor = 0;
                for (int i = 0; i < 5; i++) {
                    xs[i] = cursor;
                    cursor += widths[i];
                }
            }

            boolean habits = "habits".equals(scaleKind);
            String aria = habits
                    ? String.format(
                            "Consistently %d, Sometimes %d, Rarely %d, Not observed %d",
                            meetsCount, progressingCount, concernCount, notAssessedCount)
                    : String.format(
                            "Exceeds %d, Meets %d, Progressing %d, Area of concern %d, Not assessed %d",
                            exceedsCount, meetsCount, progressingCount, concernCount, notAssessedCount);
            String countsText = habits
                    ? String.format("C: %d · S: %d · R: %d · NA: %d",
                            meetsCount, progressingCount, concernCount, notAssessedCount)
                    : String.format("4: %d · 3: %d · 2: %d · 1: %d · NA: %d",
                            exceedsCount, meetsCount, progressingCount, concernCount, notAssessedCount);

            return new PortalDomainMasteryBar(
                    domainId,
                    domainCode,
                    domainName,
                    domainKind,
                    teacherName == null ? "" : teacherName,
                    scaleKind,
                    total,
                    exceedsCount,
                    meetsCount,
                    progressingCount,
                    concernCount,
                    notAssessedCount,
                    xs[0],
                    widths[0],
                    xs[1],
                    widths[1],
                    xs[2],
                    widths[2],
                    xs[3],
                    widths[3],
                    xs[4],
                    widths[4],
                    aria,
                    countsText);
        }
    }

    /** One reporting standard row under a domain in the family standards progress table. */
    public record PortalStandardProgressRow(
            long standardId,
            long domainId,
            String domainCode,
            String domainName,
            String standardCode,
            String standardLabel,
            Map<String, String> marksByPeriod,
            Map<String, Boolean> accommodatedByPeriod,
            String latestCode,
            boolean latestAccommodated,
            int publishedEvidenceCount) {

        public PortalStandardProgressRow {
            marksByPeriod = Map.copyOf(Objects.requireNonNull(marksByPeriod, "marksByPeriod"));
            accommodatedByPeriod = Map.copyOf(Objects.requireNonNull(accommodatedByPeriod, "accommodatedByPeriod"));
        }

        public String markFor(String periodCode) {
            return marksByPeriod.get(periodCode);
        }

        public boolean accommodatedFor(String periodCode) {
            return Boolean.TRUE.equals(accommodatedByPeriod.get(periodCode));
        }

        public String chipClassFor(String code) {
            if (code == null || code.isBlank()) {
                return "b3c-chip";
            }
            return switch (code) {
                case "4" -> "b3c-chip b3c-chip--ok";
                case "3", "C" -> "b3c-chip b3c-chip--info";
                case "2", "S" -> "b3c-chip b3c-chip--warn";
                case "1", "R" -> "b3c-chip b3c-chip--alert";
                default -> "b3c-chip";
            };
        }
    }

    /** Domain summary bar paired with its accessible standards table and domain comment. */
    public record PortalDomainProgressSection(
            PortalDomainMasteryBar bar,
            List<PortalStandardProgressRow> standards,
            String domainComment) {

        public PortalDomainProgressSection {
            standards = List.copyOf(Objects.requireNonNull(standards, "standards"));
            domainComment = domainComment == null ? "" : domainComment;
        }
    }

    /** One formative check explicitly marked {@code published_to_portal = 1}. */
    public record PortalPublishedEvidenceRow(
            long evidenceItemId,
            LocalDate evidenceDate,
            String title,
            String domainName,
            String standardCode,
            String standardLabel,
            String proficiencyCode,
            String teacherNote) {}

    /** Complete Family Standards Mastery Progress Summary for a K-5 student in the portal. */
    public record PortalStandardsProgressView(
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            String schoolName,
            String schoolYearName,
            ViewerRole viewerRole,
            String languageCode,
            boolean rtl,
            boolean moduleEnabled,
            boolean k5Student,
            List<String> periodColumns,
            List<PortalDomainProgressSection> domains,
            List<PortalPublishedEvidenceRow> publishedEvidence,
            boolean hasAccommodated,
            List<String> scaleLegend,
            String accommodatedKey,
            String generalComment) {

        public PortalStandardsProgressView {
            periodColumns = List.copyOf(Objects.requireNonNull(periodColumns, "periodColumns"));
            domains = List.copyOf(Objects.requireNonNull(domains, "domains"));
            publishedEvidence = List.copyOf(Objects.requireNonNull(publishedEvidence, "publishedEvidence"));
            scaleLegend = List.copyOf(Objects.requireNonNull(scaleLegend, "scaleLegend"));
            accommodatedKey = accommodatedKey == null ? "" : accommodatedKey;
            generalComment = generalComment == null ? "" : generalComment;
        }
    }
}
