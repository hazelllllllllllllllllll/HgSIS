package org.hydrogen.domain.standards;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.sql.DataSource;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.TabularReportDocument;
import org.hydrogen.domain.reportcards.ReportCardAccessService;
import org.hydrogen.domain.reportcards.ReportCardModels;
import org.hydrogen.domain.reportcards.ReportCardModels.DeskAccess;
import org.hydrogen.domain.reportcards.ReportCardModels.PrintRow;
import org.hydrogen.domain.reportcards.ReportCardModels.PrintView;
import org.hydrogen.domain.reportcards.ReportCardModels.SnapshotDoc;
import org.hydrogen.domain.reportcards.ReportCardPublishingService;
import org.hydrogen.domain.standards.StandardsPhase2Models.BengaliPrintBatchView;
import org.hydrogen.domain.standards.StandardsPhase2Models.BengaliStudentCard;
import org.hydrogen.domain.standards.StandardsPhase2Models.BulkPrintJobSummary;
import org.hydrogen.domain.standards.StandardsPhase2Models.BulkPrintLanguagePacket;
import org.hydrogen.domain.standards.StandardsPhase2Models.BulkPrintLanguageSummary;
import org.hydrogen.domain.standards.StandardsPhase2Models.BulkPrintPacketDownload;
import org.hydrogen.domain.standards.StandardsPhase2Models.BulkPrintRequest;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Bulk Batch Report Card PDF Print and Mailing Queue service (Phase 2).
 *
 * <p>Groups current published snapshots in {@code dbo.report_card_snapshots} by primary guardian
 * {@code preferred_language} ({@code en}, {@code es}, {@code ar}, {@code bn}), builds duplex-aligned multi-student
 * PDF packets (or per-student ZIP archives) via {@link PdfDocumentRenderer} into {@code dbo.report_card_print_packets}
 * with a strict 24-hour TTL, tracks job status on {@code dbo.report_card_runs}
 * ({@code queued -> running -> ready / failed}), and serves the dedicated UTF-8 browser-print batch queue for
 * Bengali ({@code bn}) and Arabic RTL ({@code ar}) report cards.
 */
public class ReportCardBulkPrintService {

    public static final long PACKET_TTL_SECONDS = 24L * 3600L;
    private static final List<String> PDF_PACKET_LANGUAGES = List.of("en", "es", "ar");

    private final ReportCardAccessService access;
    private final ReportCardPublishingService publishing;
    private final PdfDocumentRenderer pdfRenderer;
    private final Clock clock;

    public ReportCardBulkPrintService(
            ReportCardAccessService access,
            ReportCardPublishingService publishing,
            Clock clock) {
        this.access = Objects.requireNonNull(access, "access");
        this.publishing = Objects.requireNonNull(publishing, "publishing");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.pdfRenderer = new PdfDocumentRenderer();
    }

    private record RunHeader(
            long runId,
            long schoolId,
            String schoolName,
            String districtName,
            long schoolYearId,
            String periodCode,
            String runLabel,
            String status,
            String bulkPrintStatus,
            String bulkPrintFormat,
            int studentCount,
            LocalDateTime updatedAtUtc) {}

    private record QueuedSnapshot(
            long snapshotId,
            long studentId,
            String sisId,
            String firstName,
            String lastName,
            String gradeLevel,
            String languageCode,
            String renderFormat,
            int pageCount,
            boolean familyViewed,
            String homeroomTeacher,
            String postalCode) {}

    /**
     * Loads the bulk print workspace summary for a published run, including per-language counts,
     * portal read counts, job status, and non-expired 24-hour packets.
     */
    public BulkPrintJobSummary loadJobSummary(DataSource ds, long userId, long runId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        RunHeader run = loadRunHeader(jdbc, runId);
        requireBulkPrint(ds, userId, run.schoolId());

        List<QueuedSnapshot> snapshots = loadCurrentSnapshots(jdbc, run);
        Map<String, Integer> totals = emptyLangCounts();
        Map<String, Integer> viewed = emptyLangCounts();
        for (QueuedSnapshot s : snapshots) {
            String lang = ReportCardModels.normalizeLanguage(s.languageCode());
            totals.merge(lang, 1, Integer::sum);
            if (s.familyViewed()) {
                viewed.merge(lang, 1, Integer::sum);
            }
        }

        List<BulkPrintLanguageSummary> langSummaries = List.of(
                new BulkPrintLanguageSummary("en", "English (en)", totals.get("en"), viewed.get("en"), true),
                new BulkPrintLanguageSummary("es", "Spanish (es)", totals.get("es"), viewed.get("es"), true),
                new BulkPrintLanguageSummary("ar", "Arabic RTL (ar)", totals.get("ar"), viewed.get("ar"), false),
                new BulkPrintLanguageSummary("bn", "Bengali queue (bn)", totals.get("bn"), viewed.get("bn"), false));

        LocalDateTime nowUtc = nowUtc();
        List<BulkPrintLanguagePacket> packets = loadActivePackets(jdbc, runId, nowUtc, totals);
        int processed = "ready".equals(run.bulkPrintStatus()) ? snapshots.size() : 0;

        return new BulkPrintJobSummary(
                run.runId(),
                run.schoolId(),
                run.schoolName(),
                run.periodCode(),
                run.runLabel() == null ? "" : run.runLabel(),
                run.status(),
                run.bulkPrintStatus(),
                run.bulkPrintFormat(),
                snapshots.size(),
                processed,
                totals.get("en"),
                totals.get("es"),
                totals.get("ar"),
                totals.get("bn"),
                langSummaries,
                packets,
                run.updatedAtUtc());
    }

    /**
     * Generates language-grouped bulk print packets for a published run, persisting them in
     * {@code dbo.report_card_print_packets} with a 24-hour expiration while advancing
     * {@code dbo.report_card_runs.bulk_print_status} ({@code queued -> running -> ready}).
     */
    public BulkPrintJobSummary generatePackets(DataSource ds, long userId, BulkPrintRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        JdbcClient jdbc = JdbcClient.create(ds);
        RunHeader run = loadRunHeader(jdbc, req.runId());
        if (req.schoolId() > 0 && req.schoolId() != run.schoolId()) {
            throw new SecurityException("Run " + req.runId() + " does not belong to school " + req.schoolId() + ".");
        }
        requireBulkPrint(ds, userId, run.schoolId());
        if (!"published".equals(run.status())) {
            throw new IllegalStateException("Only published report card runs can be queued for bulk printing.");
        }

        // Purge expired packets before assembling new artifacts.
        purgeExpiredPackets(ds, userId);

        // Step 1: queued -> running on dbo.report_card_runs.
        StandardsDb.inTx(ds, userId, conn -> StandardsDb.update(conn, """
                UPDATE dbo.report_card_runs
                   SET bulk_print_status = N'queued',
                       bulk_print_format = ?,
                       updated_at = SYSUTCDATETIME()
                 WHERE id = ?
                """, req.outputFormat(), run.runId()));

        StandardsDb.inTx(ds, userId, conn -> StandardsDb.update(conn, """
                UPDATE dbo.report_card_runs
                   SET bulk_print_status = N'running',
                       updated_at = SYSUTCDATETIME()
                 WHERE id = ?
                """, run.runId()));

        try {
            List<QueuedSnapshot> allSnapshots = loadCurrentSnapshots(jdbc, run);
            List<QueuedSnapshot> scoped = new ArrayList<>();
            for (QueuedSnapshot s : allSnapshots) {
                if (StandardsPhase2Models.SCOPE_UNVIEWED_ONLY.equals(req.recipientScope()) && s.familyViewed()) {
                    continue;
                }
                scoped.add(s);
            }
            scoped.sort(comparatorFor(req.sortOrder()));

            Map<String, List<QueuedSnapshot>> byLang = new LinkedHashMap<>();
            for (String lang : ReportCardModels.LANGUAGES) {
                byLang.put(lang, new ArrayList<>());
            }
            for (QueuedSnapshot s : scoped) {
                byLang.get(ReportCardModels.normalizeLanguage(s.languageCode())).add(s);
            }

            int bengaliCount = byLang.get("bn").size();
            Instant now = clock.instant();
            LocalDateTime expiresAtUtc = LocalDateTime.ofInstant(now.plusSeconds(PACKET_TTL_SECONDS), ZoneOffset.UTC);

            List<String> targetPdfLanguages = "all".equals(req.languageFilter())
                    ? PDF_PACKET_LANGUAGES
                    : (PDF_PACKET_LANGUAGES.contains(req.languageFilter())
                            ? List.of(req.languageFilter())
                            : List.of());

            // Build packet bytes per PDF-eligible language before committing.
            record BuiltPacket(String fileName, String contentType, byte[] bytes, String sha256) {}
            List<BuiltPacket> builtPackets = new ArrayList<>();
            for (String lang : targetPdfLanguages) {
                List<QueuedSnapshot> group = byLang.get(lang);
                if (group == null || group.isEmpty()) {
                    continue;
                }
                byte[] bytes;
                String fileName;
                String contentType;
                if (StandardsPhase2Models.FORMAT_ZIP_PER_STUDENT.equals(req.outputFormat())) {
                    bytes = buildZipPacket(ds, group, lang, req.includeDualEnglish());
                    fileName = packetFileName(run.runId(), lang, true);
                    contentType = "application/zip";
                } else {
                    bytes = buildMergedDuplexPdf(ds, run, group, lang, req);
                    fileName = packetFileName(run.runId(), lang, false);
                    contentType = "application/pdf";
                }
                builtPackets.add(new BuiltPacket(fileName, contentType, bytes, sha256(bytes)));
            }

            StandardsDb.inTx(ds, userId, conn -> {
                if ("all".equals(req.languageFilter())) {
                    StandardsDb.update(conn, "DELETE FROM dbo.report_card_print_packets WHERE run_id = ?", run.runId());
                } else {
                    String prefix = "report-cards-run-" + run.runId() + "-" + req.languageFilter() + "-";
                    StandardsDb.update(
                            conn,
                            "DELETE FROM dbo.report_card_print_packets WHERE run_id = ? AND file_name LIKE ?",
                            run.runId(),
                            prefix + "%");
                }
                for (BuiltPacket bp : builtPackets) {
                    StandardsDb.insertId(conn, """
                            INSERT INTO dbo.report_card_print_packets
                                (run_id, format_code, file_name, content_type, packet_bytes, packet_sha256,
                                 byte_length, bengali_manual_count, expires_at, created_by_user_id)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """,
                            run.runId(),
                            req.outputFormat(),
                            bp.fileName(),
                            bp.contentType(),
                            bp.bytes(),
                            bp.sha256(),
                            (long) bp.bytes().length,
                            bengaliCount,
                            expiresAtUtc,
                            userId);
                }
                StandardsDb.update(conn, """
                        UPDATE dbo.report_card_runs
                           SET bulk_print_status = N'ready',
                               bulk_print_format = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """, req.outputFormat(), run.runId());
                return null;
            });
            return loadJobSummary(ds, userId, run.runId());
        } catch (RuntimeException e) {
            StandardsDb.inTx(ds, userId, conn -> StandardsDb.update(conn, """
                    UPDATE dbo.report_card_runs
                       SET bulk_print_status = N'failed',
                           updated_at = SYSUTCDATETIME()
                     WHERE id = ?
                    """, run.runId()));
            throw e;
        }
    }

    /**
     * Loads a non-expired bulk print packet by run ID and language code ({@code en}, {@code es}, {@code ar}).
     * Rejects expired packets (past 24-hour TTL) and refuses Bengali PDF downloads.
     */
    public BulkPrintPacketDownload loadPacketByRunAndLanguage(
            DataSource ds, long userId, long runId, String rawLang) {
        Objects.requireNonNull(ds, "ds");
        String lang = ReportCardModels.normalizeLanguage(rawLang);
        if ("bn".equals(lang)) {
            throw new UnsupportedOperationException(
                    "Bengali report cards print through the UTF-8 browser print queue so Bengali script shapes cleanly.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        RunHeader run = loadRunHeader(jdbc, runId);
        requireBulkPrint(ds, userId, run.schoolId());

        String pattern = "report-cards-run-" + runId + "-" + lang + "-%";
        return loadPacketMatching(jdbc, runId, pattern, lang);
    }

    /** Loads a non-expired bulk print packet by primary key, enforcing school reach and 24-hour TTL. */
    public BulkPrintPacketDownload loadPacketById(DataSource ds, long userId, long packetId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        record Row(long id, long runId, long schoolId, String fileName, String contentType,
                byte[] bytes, LocalDateTime expiresAt) {}
        Row row = jdbc.sql("""
                        SELECT p.id, p.run_id, r.school_id, p.file_name, p.content_type, p.packet_bytes, p.expires_at
                        FROM dbo.report_card_print_packets p
                        JOIN dbo.report_card_runs r ON r.id = p.run_id
                        WHERE p.id = ?
                        """)
                .param(packetId)
                .query((rs, n) -> new Row(
                        rs.getLong("id"),
                        rs.getLong("run_id"),
                        rs.getLong("school_id"),
                        rs.getString("file_name"),
                        rs.getString("content_type"),
                        rs.getBytes("packet_bytes"),
                        StandardsDb.localDateTime(rs, "expires_at")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Print packet " + packetId + " not found."));
        requireBulkPrint(ds, userId, row.schoolId());
        if (row.expiresAt() == null || !row.expiresAt().isAfter(nowUtc())) {
            throw new IllegalStateException("Print packet " + packetId + " has expired (24-hour retention limit).");
        }
        return new BulkPrintPacketDownload(
                row.id(),
                row.runId(),
                extractLanguageFromFileName(row.fileName()),
                row.fileName(),
                row.contentType(),
                row.bytes());
    }

    /**
     * Builds the UTF-8 multi-student browser-print batch queue for {@code lang} (primary path for Bengali
     * {@code bn} and Arabic RTL {@code ar}).
     */
    public BengaliPrintBatchView loadBrowserPrintBatch(
            DataSource ds, long userId, long runId, String rawLang, boolean duplexPad) {
        Objects.requireNonNull(ds, "ds");
        String lang = ReportCardModels.normalizeLanguage(rawLang == null || rawLang.isBlank() ? "bn" : rawLang);
        JdbcClient jdbc = JdbcClient.create(ds);
        RunHeader run = loadRunHeader(jdbc, runId);
        requireBulkPrint(ds, userId, run.schoolId());

        List<QueuedSnapshot> snapshots = loadCurrentSnapshots(jdbc, run).stream()
                .filter(s -> lang.equals(ReportCardModels.normalizeLanguage(s.languageCode())))
                .sorted(comparatorFor(StandardsPhase2Models.SORT_HOMEROOM))
                .toList();

        List<BengaliStudentCard> cards = new ArrayList<>(snapshots.size());
        for (QueuedSnapshot s : snapshots) {
            SnapshotDoc doc = publishing.loadSnapshotUnchecked(ds, s.snapshotId());
            PrintView view = publishing.printView(doc, lang);
            cards.add(new BengaliStudentCard(
                    s.snapshotId(),
                    s.studentId(),
                    s.sisId(),
                    (s.firstName() + " " + s.lastName()).strip(),
                    s.gradeLevel() == null ? "" : s.gradeLevel(),
                    s.homeroomTeacher(),
                    s.postalCode(),
                    lang,
                    "ar".equals(lang),
                    view));
        }
        return new BengaliPrintBatchView(
                run.runId(),
                run.schoolId(),
                run.schoolName(),
                run.periodCode(),
                run.runLabel() == null ? "" : run.runLabel(),
                lang,
                "ar".equals(lang),
                duplexPad,
                cards);
    }

    /** Deletes expired print packets whose 24-hour TTL has elapsed. */
    public int purgeExpiredPackets(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        LocalDateTime nowUtc = nowUtc();
        return StandardsDb.inTx(ds, actorUserId, conn -> StandardsDb.update(
                conn, "DELETE FROM dbo.report_card_print_packets WHERE expires_at <= ?", nowUtc));
    }

    // ---- Packet assembly ---------------------------------------------------------------------------------

    private byte[] buildMergedDuplexPdf(
            DataSource ds,
            RunHeader run,
            List<QueuedSnapshot> group,
            String lang,
            BulkPrintRequest req) {
        String renderLang = ReportCardModels.isPdfLanguage(lang) ? lang : "en";
        List<String> columns = List.of("Section / Standard / Course", "Details / Marks", "Notes");
        List<List<String>> rows = new ArrayList<>();
        String currentBucket = null;
        int studentIndex = 0;

        for (QueuedSnapshot s : group) {
            studentIndex++;
            String bucket = bucketLabel(s, req.sortOrder());
            if (req.includeCoverSheets() && !Objects.equals(bucket, currentBucket)) {
                currentBucket = bucket;
                long bucketCount = group.stream()
                        .filter(item -> bucket.equals(bucketLabel(item, req.sortOrder())))
                        .count();
                rows.add(List.of(
                        "COVER SHEET - " + bucket,
                        bucketCount + " student(s) | Language: " + lang.toUpperCase(Locale.ROOT),
                        "Sort: " + req.sortOrder()));
                if (req.duplexPad()) {
                    rows.add(List.of(
                            "[DUPLEX ALIGNMENT]",
                            "Blank trailing side reserved after cover sheet for student privacy",
                            ""));
                }
            }

            SnapshotDoc doc = publishing.loadSnapshotUnchecked(ds, s.snapshotId());
            PrintView view = publishing.printView(doc, renderLang);
            appendStudentCardRows(rows, view, studentIndex, group.size(), lang, renderLang);

            if (req.includeDualEnglish() && !"en".equals(renderLang)) {
                PrintView enView = publishing.printView(doc, "en");
                rows.add(List.of("--- DUAL ENGLISH COPY ---", enView.studentName(), enView.issuedLine()));
                appendStudentCardRows(rows, enView, studentIndex, group.size(), "en", "en");
            }

            if (req.duplexPad() && (s.pageCount() % 2 != 0)) {
                rows.add(List.of(
                        "[DUPLEX BLANK-PAGE PAD]",
                        "Odd-page card (" + s.pageCount() + " pg) padded with blank trailing page for duplex privacy",
                        s.sisId()));
            }
            if (rows.size() >= TabularReportDocument.MAX_ROWS - 120) {
                rows.add(List.of("[BATCH LIMIT REACHED]", "Split by language or homeroom for larger batches", ""));
                break;
            }
        }

        String title = "Bulk Report Card Print Packet (" + lang.toUpperCase(Locale.ROOT) + ")";
        String subtitle = run.schoolName()
                + " | Run #" + run.runId()
                + " | Period: " + run.periodCode()
                + " | Students: " + group.size()
                + " | Sort: " + req.sortOrder()
                + (req.duplexPad() ? " | Duplex padded" : "")
                + ("ar".equals(lang) ? " | English fallback copy (use RTL browser queue for Arabic script)" : "");
        DistrictHeader header = new DistrictHeader(
                asciiSafe(run.districtName()), "", asciiSafe(run.schoolName()), "");
        TabularReportDocument doc = new TabularReportDocument(
                asciiSafe(title),
                asciiSafe(subtitle),
                clock.instant(),
                header,
                columns,
                rows.stream().map(r -> r.stream().map(ReportCardBulkPrintService::pdfSafe).toList()).toList());
        try {
            return pdfRenderer.renderTabularReport(doc);
        } catch (RuntimeException e) {
            TabularReportDocument fallback = new TabularReportDocument(
                    asciiSafe(title),
                    asciiSafe(subtitle),
                    clock.instant(),
                    header,
                    columns,
                    rows.stream().map(r -> r.stream().map(ReportCardBulkPrintService::asciiSafe).toList()).toList());
            return pdfRenderer.renderTabularReport(fallback);
        }
    }

    private void appendStudentCardRows(
            List<List<String>> rows,
            PrintView v,
            int index,
            int total,
            String requestedLang,
            String renderedLang) {
        rows.add(List.of(
                "CARD " + index + " OF " + total + ": " + v.studentName() + " (ID " + v.sisId() + ")",
                "Grade " + v.grade() + " | " + v.period() + " | " + v.issuedLine(),
                v.homeroomTeacher() == null || v.homeroomTeacher().isBlank()
                        ? "Lang: " + requestedLang + "/" + renderedLang
                        : "Homeroom: " + v.homeroomTeacher()));
        if (!v.columns().isEmpty()) {
            rows.add(List.of(
                    ReportCardModels.KIND_K5.equals(v.cardKind()) ? v.t("standard") : v.t("course"),
                    String.join(" | ", v.columns()),
                    ""));
        }
        for (PrintRow r : v.rows()) {
            switch (r.kind()) {
                case "domain" -> rows.add(List.of(
                        r.label().toUpperCase(Locale.ROOT),
                        r.teacher() == null ? "" : r.teacher(),
                        "Domain"));
                case "comment" -> rows.add(List.of(
                        "   " + r.label(),
                        r.comment(),
                        ""));
                default -> rows.add(List.of(
                        "   " + r.label(),
                        String.join(" | ", r.marks()),
                        ""));
            }
        }
        if (!v.accommodatedNote().isBlank()) {
            rows.add(List.of("   Accommodations", v.accommodatedNote(), ""));
        }
        if (!v.generalComment().isBlank()) {
            rows.add(List.of("   " + v.t("general"), v.generalComment(), ""));
        }
        if (!v.schoolMessage().isBlank()) {
            rows.add(List.of("   School message", v.schoolMessage(), ""));
        }
    }

    private byte[] buildZipPacket(
            DataSource ds,
            List<QueuedSnapshot> group,
            String lang,
            boolean includeDualEnglish) {
        String pdfLang = ReportCardModels.isPdfLanguage(lang) ? lang : "en";
        ByteArrayOutputStream baos = new ByteArrayOutputStream(32 * 1024);
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            int seq = 0;
            for (QueuedSnapshot s : group) {
                seq++;
                SnapshotDoc doc = publishing.loadSnapshotUnchecked(ds, s.snapshotId());
                byte[] pdfBytes = publishing.pdfBytes(doc, pdfLang);
                String entryName = safeZipEntryName(seq, s, pdfLang);
                zos.putNextEntry(new ZipEntry(entryName));
                zos.write(pdfBytes);
                zos.closeEntry();

                if (includeDualEnglish && !"en".equals(pdfLang)) {
                    byte[] enBytes = publishing.pdfBytes(doc, "en");
                    String enEntry = safeZipEntryName(seq, s, "en-copy");
                    zos.putNextEntry(new ZipEntry(enEntry));
                    zos.write(enBytes);
                    zos.closeEntry();
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to build ZIP print packet: " + e.getMessage(), e);
        }
        return baos.toByteArray();
    }

    // ---- Queries -----------------------------------------------------------------------------------------

    private RunHeader loadRunHeader(JdbcClient jdbc, long runId) {
        return jdbc.sql("""
                        SELECT r.id, r.school_id, sc.name AS school_name, d.name AS district_name,
                               r.school_year_id, gp.code AS period_code, r.run_label, r.status,
                               r.bulk_print_status, r.bulk_print_format, r.student_count, r.updated_at
                        FROM dbo.report_card_runs r
                        JOIN dbo.schools sc ON sc.id = r.school_id
                        JOIN dbo.districts d ON d.id = sc.district_id
                        JOIN dbo.grading_periods gp ON gp.id = r.grading_period_id
                        WHERE r.id = ?
                        """)
                .param(runId)
                .query((rs, n) -> new RunHeader(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("district_name"),
                        rs.getLong("school_year_id"),
                        rs.getString("period_code"),
                        rs.getString("run_label"),
                        rs.getString("status"),
                        rs.getString("bulk_print_status"),
                        rs.getString("bulk_print_format"),
                        rs.getInt("student_count"),
                        StandardsDb.localDateTime(rs, "updated_at")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Report card run " + runId + " not found."));
    }

    private List<QueuedSnapshot> loadCurrentSnapshots(JdbcClient jdbc, RunHeader run) {
        return jdbc.sql("""
                        SELECT s.id AS snapshot_id,
                               s.student_id,
                               st.sis_id,
                               st.first_name,
                               st.last_name,
                               st.grade_level,
                               s.language_code,
                               s.render_format,
                               s.page_count,
                               CASE WHEN EXISTS (
                                   SELECT 1 FROM dbo.report_card_view_receipts v WHERE v.snapshot_id = s.id
                               ) THEN 1 ELSE 0 END AS family_viewed,
                               COALESCE(hr.teacher_name COLLATE DATABASE_DEFAULT, N'Unassigned') AS homeroom_teacher,
                               COALESCE(hh.postal_code COLLATE DATABASE_DEFAULT, N'') AS postal_code
                        FROM dbo.report_card_snapshots s
                        JOIN dbo.students st ON st.id = s.student_id
                        OUTER APPLY (
                            SELECT TOP 1 u.display_name AS teacher_name
                            FROM dbo.student_schedules ss
                            JOIN dbo.sections sec ON sec.id = ss.section_id
                                 AND sec.school_year_id = ?
                                 AND sec.active = 1
                            JOIN dbo.section_teachers stch ON stch.section_id = sec.id
                                 AND stch.active = 1
                                 AND stch.teacher_role IN (N'primary', N'co_teacher')
                            JOIN dbo.users u ON u.id = stch.user_id
                            LEFT JOIN dbo.bell_periods bp ON bp.id = sec.bell_period_id
                            WHERE ss.student_id = st.id AND ss.status = N'active'
                            ORDER BY CASE WHEN sec.is_homeroom = 1 OR bp.is_homeroom = 1 THEN 0 ELSE 1 END, sec.id
                        ) AS hr
                        OUTER APPLY (
                            SELECT TOP 1 h.postal_code
                            FROM dbo.household_members hm
                            JOIN dbo.households h ON h.id = hm.household_id
                            WHERE hm.student_id = st.id
                            ORDER BY hm.id
                        ) AS hh
                        WHERE s.run_id = ?
                          AND s.superseded_by_snapshot_id IS NULL
                        ORDER BY st.last_name, st.first_name, st.id
                        """)
                .params(run.schoolYearId(), run.runId())
                .query(ReportCardBulkPrintService::mapQueuedSnapshot)
                .list();
    }

    private static QueuedSnapshot mapQueuedSnapshot(ResultSet rs, int rowNum) throws SQLException {
        return new QueuedSnapshot(
                rs.getLong("snapshot_id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                rs.getString("first_name"),
                rs.getString("last_name"),
                rs.getString("grade_level"),
                rs.getString("language_code"),
                rs.getString("render_format"),
                rs.getInt("page_count"),
                rs.getInt("family_viewed") == 1,
                rs.getString("homeroom_teacher"),
                rs.getString("postal_code"));
    }

    private List<BulkPrintLanguagePacket> loadActivePackets(
            JdbcClient jdbc, long runId, LocalDateTime nowUtc, Map<String, Integer> langTotals) {
        return jdbc.sql("""
                        SELECT id, run_id, format_code, file_name, content_type, byte_length,
                               bengali_manual_count, expires_at, created_at
                        FROM dbo.report_card_print_packets
                        WHERE run_id = ? AND expires_at > ?
                        ORDER BY created_at DESC, id DESC
                        """)
                .params(runId, nowUtc)
                .query((rs, n) -> {
                    String fileName = rs.getString("file_name");
                    String lang = extractLanguageFromFileName(fileName);
                    String contentType = rs.getString("content_type");
                    int count = langTotals.getOrDefault(lang, 0);
                    return new BulkPrintLanguagePacket(
                            rs.getLong("id"),
                            rs.getLong("run_id"),
                            lang,
                            rs.getString("format_code"),
                            fileName,
                            contentType,
                            rs.getLong("byte_length"),
                            count,
                            rs.getInt("bengali_manual_count"),
                            StandardsDb.localDateTime(rs, "expires_at"),
                            StandardsDb.localDateTime(rs, "created_at"),
                            "application/pdf".equalsIgnoreCase(contentType));
                })
                .list();
    }

    private BulkPrintPacketDownload loadPacketMatching(
            JdbcClient jdbc, long runId, String fileNameLike, String lang) {
        record Row(long id, String fileName, String contentType, byte[] bytes, LocalDateTime expiresAt) {}
        Row row = jdbc.sql("""
                        SELECT TOP 1 id, file_name, content_type, packet_bytes, expires_at
                        FROM dbo.report_card_print_packets
                        WHERE run_id = ? AND file_name LIKE ?
                        ORDER BY created_at DESC, id DESC
                        """)
                .params(runId, fileNameLike)
                .query((rs, n) -> new Row(
                        rs.getLong("id"),
                        rs.getString("file_name"),
                        rs.getString("content_type"),
                        rs.getBytes("packet_bytes"),
                        StandardsDb.localDateTime(rs, "expires_at")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException(
                        "No print packet available for run " + runId + " (" + lang + "). Build print packets first."));
        if (row.expiresAt() == null || !row.expiresAt().isAfter(nowUtc())) {
            throw new IllegalStateException(
                    "Print packet for run " + runId + " (" + lang + ") has expired (24-hour retention limit).");
        }
        return new BulkPrintPacketDownload(row.id(), runId, lang, row.fileName(), row.contentType(), row.bytes());
    }

    // ---- Helpers -----------------------------------------------------------------------------------------

    private void requireBulkPrint(DataSource ds, long userId, long schoolId) {
        DeskAccess desk = access.deskAccess(ds, userId);
        if (!desk.canBulkPrint() || !desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized to run bulk report card printing for school " + schoolId + ".");
        }
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static Map<String, Integer> emptyLangCounts() {
        Map<String, Integer> map = new LinkedHashMap<>();
        for (String lang : ReportCardModels.LANGUAGES) {
            map.put(lang, 0);
        }
        return map;
    }

    private static Comparator<QueuedSnapshot> comparatorFor(String sortOrder) {
        Comparator<QueuedSnapshot> byName = Comparator
                .comparing((QueuedSnapshot s) -> nz(s.lastName()), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(s -> nz(s.firstName()), String.CASE_INSENSITIVE_ORDER)
                .thenComparingLong(QueuedSnapshot::studentId);
        if (StandardsPhase2Models.SORT_GRADE.equals(sortOrder)) {
            return Comparator.comparing((QueuedSnapshot s) -> nz(s.gradeLevel()), String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(byName);
        }
        if (StandardsPhase2Models.SORT_ZIP.equals(sortOrder)) {
            return Comparator.comparing((QueuedSnapshot s) -> nz(s.postalCode()), String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(byName);
        }
        return Comparator.comparing((QueuedSnapshot s) -> nz(s.homeroomTeacher()), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(byName);
    }

    private static String bucketLabel(QueuedSnapshot s, String sortOrder) {
        if (StandardsPhase2Models.SORT_GRADE.equals(sortOrder)) {
            return "Grade " + (s.gradeLevel() == null || s.gradeLevel().isBlank() ? "Unassigned" : s.gradeLevel());
        }
        if (StandardsPhase2Models.SORT_ZIP.equals(sortOrder)) {
            return "ZIP " + (s.postalCode() == null || s.postalCode().isBlank() ? "Unassigned" : s.postalCode());
        }
        return "Homeroom: " + (s.homeroomTeacher() == null || s.homeroomTeacher().isBlank()
                ? "Unassigned" : s.homeroomTeacher());
    }

    private static String packetFileName(long runId, String lang, boolean zip) {
        return "report-cards-run-" + runId + "-" + lang + (zip ? "-cards.zip" : "-duplex.pdf");
    }

    private static String extractLanguageFromFileName(String fileName) {
        if (fileName == null) {
            return "en";
        }
        for (String lang : ReportCardModels.LANGUAGES) {
            if (fileName.contains("-" + lang + "-")) {
                return lang;
            }
        }
        return "en";
    }

    private static String safeZipEntryName(int seq, QueuedSnapshot s, String langTag) {
        String grade = sanitizeToken(s.gradeLevel(), "NA");
        String hr = sanitizeToken(s.homeroomTeacher(), "Unassigned");
        String last = sanitizeToken(s.lastName(), "Student");
        String first = sanitizeToken(s.firstName(), "Name");
        String sis = sanitizeToken(s.sisId(), Long.toString(s.studentId()));
        return String.format("%04d_%s_%s_%s_%s_%s_%s.pdf", seq, grade, hr, last, first, sis, sanitizeToken(langTag, "en"));
    }

    private static String sanitizeToken(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String normalized = Normalizer.normalize(raw, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        String cleaned = normalized.replaceAll("[^A-Za-z0-9]+", "_").replaceAll("^_+|_+$", "");
        if (cleaned.isEmpty()) {
            return fallback;
        }
        return cleaned.length() > 24 ? cleaned.substring(0, 24) : cleaned;
    }

    private static String pdfSafe(String s) {
        return s == null ? "" : s;
    }

    private static String asciiSafe(String s) {
        if (s == null) {
            return "";
        }
        String n = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        StringBuilder sb = new StringBuilder(n.length());
        n.codePoints().forEach(cp -> sb.append(cp >= 32 && cp < 127 ? (char) cp : '?'));
        return sb.toString();
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
