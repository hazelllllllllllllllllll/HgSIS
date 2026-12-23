package org.hydrogen.domain.crdc;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.hydrogen.domain.crdc.CrdcModels.CrdcCell;
import org.hydrogen.domain.crdc.CrdcModels.CrdcColumnTotal;
import org.hydrogen.domain.crdc.CrdcModels.CrdcCrossTabPack;
import org.hydrogen.domain.crdc.CrdcModels.CrdcCsvFile;
import org.hydrogen.domain.crdc.CrdcModels.CrdcExportPack;
import org.hydrogen.domain.crdc.CrdcModels.CrdcMatrixRow;
import org.hydrogen.domain.crdc.CrdcModels.CrdcMetricTable;
import org.hydrogen.domain.crdc.CrdcModels.CrdcModule;
import org.hydrogen.domain.crdc.CrdcModels.CrdcModuleTable;
import org.hydrogen.domain.crdc.CrdcModels.DemographicStratum;
import org.hydrogen.domain.crdc.CrdcModels.FederalRaceEthnicity;
import org.hydrogen.domain.dataworkspace.DataWorkspaceCsvExporter;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deterministic RFC-4180 CSV + {@code manifest.json} + SHA-256 ZIP exporter for Biennial Federal CRDC packs.
 *
 * <p>Guarantees byte-for-byte deterministic ZIP output and reproducible 64-character lowercase hex SHA-256
 * hashes across runs and JVM timezones by:
 * <ul>
 *   <li>Writing entries in fixed canonical order ({@code 01_enrollment.csv} through
 *       {@code 05_seclusion_restraint.csv}, followed by {@code manifest.json});</li>
 *   <li>Applying a fixed local DOS timestamp ({@code 2025-01-01T00:00:00}) via
 *       {@link ZipEntry#setTimeLocal(LocalDateTime)} so ZIP headers never vary by host timezone or clock;</li>
 *   <li>Neutralizing spreadsheet formula-injection prefixes on all text CSV cells via
 *       {@link DataWorkspaceCsvExporter#csvCell(String)} with RFC-4180 {@code CRLF} line endings;</li>
 *   <li>Always emitting suppressed display values (never raw sub-threshold counts) inside the exported ZIP.</li>
 * </ul>
 */
public class CrdcCsvPackExporter {

    /** Fixed timezone-independent ZIP entry timestamp for deterministic archive bytes. */
    public static final LocalDateTime FIXED_ZIP_ENTRY_TIMESTAMP = LocalDateTime.of(2025, 1, 1, 0, 0, 0);
    public static final String MANIFEST_FILE_NAME = "manifest.json";
    public static final String SCHEMA_VERSION = "1.0";

    private static final String CRLF = "\r\n";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final List<String> CSV_HEADERS = List.of(
            "crdc_cycle_code",
            "school_year",
            "scope_school_id",
            "scope_school_name",
            "module",
            "metric_code",
            "metric_label",
            "sex",
            "idea",
            "el",
            "section_504",
            "HI",
            "AM",
            "AS",
            "BL",
            "HP",
            "WH",
            "TR",
            "row_total",
            "suppression_applied");

    /**
     * Generates all 5 suppressed module CSVs plus {@code manifest.json} inside a deterministic ZIP archive
     * and computes the exact 64-char lowercase hex SHA-256 digest of the ZIP bytes.
     */
    public CrdcExportPack exportPack(long runId, CrdcCrossTabPack suppressedPack) {
        Objects.requireNonNull(suppressedPack, "suppressedPack");

        List<CrdcCsvFile> csvFiles = new ArrayList<>(CrdcModule.values().length);
        for (CrdcModule module : CrdcModule.values()) {
            csvFiles.add(exportModuleCsv(suppressedPack, module));
        }

        byte[] manifestBytes = buildManifestJson(suppressedPack, csvFiles);
        byte[] zipBytes = assembleDeterministicZip(csvFiles, manifestBytes);
        String packSha256Hex = sha256Hex(zipBytes);
        int fileCount = csvFiles.size() + 1; // 5 module CSVs + manifest.json
        String zipFileName = buildZipFileName(suppressedPack, runId);

        return new CrdcExportPack(
                runId,
                zipFileName,
                zipBytes,
                packSha256Hex,
                fileCount,
                suppressedPack.totalSuppressedCells(),
                csvFiles,
                manifestBytes);
    }

    /**
     * Generates one formula-injection-safe RFC-4180 CSV file for the requested CRDC module using suppressed counts.
     */
    public CrdcCsvFile exportModuleCsv(CrdcCrossTabPack suppressedPack, CrdcModule module) {
        Objects.requireNonNull(suppressedPack, "suppressedPack");
        Objects.requireNonNull(module, "module");

        CrdcModuleTable moduleTable = suppressedPack.module(module)
                .orElseGet(() -> new CrdcModuleTable(module, List.of(), 0, 0, 0));

        String scopeSchoolId = suppressedPack.schoolId() == null
                ? "DISTRICT"
                : Long.toString(suppressedPack.schoolId());
        String scopeSchoolName = suppressedPack.schoolId() == null
                ? "District-Wide"
                : (suppressedPack.schoolName() == null ? "School #" + suppressedPack.schoolId() : suppressedPack.schoolName());

        StringBuilder csv = new StringBuilder(8192);
        appendRow(csv, CSV_HEADERS);
        int dataRowCount = 0;

        for (CrdcMetricTable metric : moduleTable.metrics()) {
            for (CrdcMatrixRow row : metric.rows()) {
                DemographicStratum s = row.stratum();
                List<String> values = new ArrayList<>(CSV_HEADERS.size());
                values.add(suppressedPack.crdcCycleCode());
                values.add(suppressedPack.schoolYearName());
                values.add(scopeSchoolId);
                values.add(scopeSchoolName);
                values.add(module.code());
                values.add(metric.metricCode());
                values.add(metric.metricLabel());
                values.add(s.sex().code());
                values.add(s.idea() ? "Y" : "N");
                values.add(s.el() ? "Y" : "N");
                values.add(s.section504() ? "Y" : "N");
                for (FederalRaceEthnicity race : FederalRaceEthnicity.values()) {
                    CrdcCell cell = row.cellFor(race);
                    values.add(cell.suppressedDisplay());
                }
                values.add(row.suppressedRowTotalDisplay());
                values.add(row.hasAnySuppression() ? "Y" : "N");
                appendRow(csv, values);
                dataRowCount++;
            }

            // Append canonical column-totals & grand-total summary row for this metric.
            List<String> totalsRow = new ArrayList<>(CSV_HEADERS.size());
            totalsRow.add(suppressedPack.crdcCycleCode());
            totalsRow.add(suppressedPack.schoolYearName());
            totalsRow.add(scopeSchoolId);
            totalsRow.add(scopeSchoolName);
            totalsRow.add(module.code());
            totalsRow.add(metric.metricCode());
            totalsRow.add(metric.metricLabel());
            totalsRow.add("ALL");
            totalsRow.add("ALL");
            totalsRow.add("ALL");
            totalsRow.add("ALL");
            boolean anyColSuppressed = metric.grandTotalSuppressed();
            for (FederalRaceEthnicity race : FederalRaceEthnicity.values()) {
                CrdcColumnTotal colTotal = metric.columnTotal(race);
                totalsRow.add(colTotal.suppressedDisplay());
                if (colTotal.suppressed()) {
                    anyColSuppressed = true;
                }
            }
            totalsRow.add(metric.suppressedGrandTotalDisplay());
            totalsRow.add(anyColSuppressed ? "Y" : "N");
            appendRow(csv, totalsRow);
            dataRowCount++;
        }

        byte[] content = csv.toString().getBytes(StandardCharsets.UTF_8);
        return new CrdcCsvFile(module.csvFileName(), module.code(), content, sha256Hex(content), dataRowCount);
    }

    /** Computes an exact 64-character lowercase hexadecimal SHA-256 digest. */
    public static String sha256Hex(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 MessageDigest is unavailable.", e);
        }
    }

    private byte[] buildManifestJson(CrdcCrossTabPack pack, List<CrdcCsvFile> csvFiles) {
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schemaVersion", SCHEMA_VERSION);
        manifest.put("crdcCycleCode", pack.crdcCycleCode());
        manifest.put("schoolYearId", pack.schoolYearId());
        manifest.put("schoolYearName", pack.schoolYearName());
        manifest.put("schoolId", pack.schoolId());
        manifest.put("schoolName", pack.schoolId() == null ? "District-Wide" : pack.schoolName());
        manifest.put("suppressionThreshold", pack.suppressionThreshold());
        manifest.put("suppressionMask", CrdcModels.SUPPRESSED_MASK);
        manifest.put("primarySuppressedCellCount", pack.primarySuppressedCells());
        manifest.put("secondarySuppressedCellCount", pack.secondarySuppressedCells());
        manifest.put("suppressedCellCount", pack.totalSuppressedCells());
        manifest.put("totalStudentsAudited", pack.totalStudentsAudited());
        manifest.put("unmappedRaceStudentCount", pack.unmappedRaceStudentCount());
        manifest.put("fileCount", csvFiles.size() + 1);

        List<Map<String, Object>> files = new ArrayList<>(csvFiles.size());
        for (CrdcCsvFile file : csvFiles) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("fileName", file.fileName());
            f.put("moduleCode", file.moduleCode());
            f.put("rowCount", file.rowCount());
            f.put("byteLength", file.content().length);
            f.put("sha256Hex", file.sha256Hex());
            files.add(f);
        }
        manifest.put("files", files);

        return JSON.writeValueAsString(manifest).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] assembleDeterministicZip(List<CrdcCsvFile> csvFiles, byte[] manifestBytes) {
        int estimatedSize = manifestBytes.length + 4096;
        for (CrdcCsvFile f : csvFiles) {
            estimatedSize += f.content().length;
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream(estimatedSize);
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            zos.setLevel(Deflater.DEFAULT_COMPRESSION);
            for (CrdcCsvFile csvFile : csvFiles) {
                writeFixedEntry(zos, csvFile.fileName(), csvFile.content());
            }
            writeFixedEntry(zos, MANIFEST_FILE_NAME, manifestBytes);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to assemble deterministic CRDC CSV ZIP pack.", e);
        }
        return baos.toByteArray();
    }

    private static void writeFixedEntry(ZipOutputStream zos, String name, byte[] bytes) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setMethod(ZipEntry.DEFLATED);
        entry.setTimeLocal(FIXED_ZIP_ENTRY_TIMESTAMP);
        zos.putNextEntry(entry);
        zos.write(bytes);
        zos.closeEntry();
    }

    private static void appendRow(StringBuilder out, List<String> cells) {
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(DataWorkspaceCsvExporter.csvCell(cells.get(i)));
        }
        out.append(CRLF);
    }

    private static String buildZipFileName(CrdcCrossTabPack pack, long runId) {
        String safeCycle = pack.crdcCycleCode().replaceAll("[^A-Za-z0-9_-]", "_");
        String scope = pack.schoolId() == null ? "district" : "school-" + pack.schoolId();
        return "crdc-" + safeCycle + "-" + scope + "-run-" + runId + ".zip";
    }
}
