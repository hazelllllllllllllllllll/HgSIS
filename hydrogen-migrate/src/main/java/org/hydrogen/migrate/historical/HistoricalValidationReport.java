package org.hydrogen.migrate.historical;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.migrate.historical.HistoricalRowSpec.FindingSeverity;

/**
 * Deterministic, PII-free validation outcome produced by {@link HistoricalCsvValidator}.
 *
 * <p>All findings carry source line numbers, diagnostic codes, canonical field names, and rule messages only;
 * student names, dates of birth, and raw cell contents are never emitted in findings or summaries.
 *
 * @param domain                validated historical domain
 * @param sourceFileName        original file name (sanitized basename)
 * @param sourceSha256          64-char lower-case hex SHA-256 of the exact raw CSV input bytes
 * @param canonicalDigestSha256 64-char lower-case hex SHA-256 of sorted accepted canonical rows
 * @param headers               normalized lower-case header names in source file order
 * @param totalRows             number of parsed data rows
 * @param validRows             rows with zero errors and zero warnings
 * @param warningRows           rows with zero errors and at least one warning
 * @param errorRows             rows with at least one error
 * @param rows                  parsed rows prepared for persistence into {@code dbo.migration_staged_rows}
 * @param findings              capped PII-free findings sorted by line, severity, code, field
 * @param suppressedFindings    per-code counts of additional findings suppressed by the memory cap
 */
public record HistoricalValidationReport(
        HistoricalDomain domain,
        String sourceFileName,
        String sourceSha256,
        String canonicalDigestSha256,
        List<String> headers,
        int totalRows,
        int validRows,
        int warningRows,
        int errorRows,
        List<StagedParsedRow> rows,
        List<Finding> findings,
        List<SuppressedFinding> suppressedFindings) {

    /** Maximum kept findings per finding code before additional findings are counted as suppressed. */
    public static final int MAX_FINDINGS_PER_CODE = 500;

    /** Maximum total kept findings across all codes for one file. */
    public static final int MAX_TOTAL_FINDINGS = 2_000;

    /** Row-level validation status stored in {@code dbo.migration_staged_rows.validation_status}. */
    public enum ValidationStatus {
        VALID("valid"),
        WARNING("warning"),
        ERROR("error");

        private final String dbValue;

        ValidationStatus(String dbValue) {
            this.dbValue = dbValue;
        }

        public String dbValue() {
            return dbValue;
        }

        public static ValidationStatus fromDbValue(String value) {
            if (value == null) {
                throw new IllegalArgumentException("validation status is null");
            }
            return switch (value.strip().toLowerCase(Locale.ROOT)) {
                case "valid" -> VALID;
                case "warning" -> WARNING;
                case "error" -> ERROR;
                default -> throw new IllegalArgumentException("Unknown validation status: " + value);
            };
        }
    }

    /**
     * One PII-free finding with 1-based source line number ({@code 1} for header/structural issues).
     */
    public record Finding(
            int lineNumber,
            FindingSeverity severity,
            String code,
            String field,
            String message) implements Comparable<Finding> {

        public Finding {
            if (lineNumber < 1) {
                throw new IllegalArgumentException("lineNumber must be >= 1");
            }
            Objects.requireNonNull(severity, "severity");
            Objects.requireNonNull(code, "code");
            field = field == null ? "" : field;
            Objects.requireNonNull(message, "message");
        }

        @Override
        public int compareTo(Finding other) {
            int c = Integer.compare(this.lineNumber, other.lineNumber);
            if (c == 0) {
                c = this.severity.compareTo(other.severity);
            }
            if (c == 0) {
                c = this.code.compareTo(other.code);
            }
            if (c == 0) {
                c = this.field.compareTo(other.field);
            }
            return c == 0 ? this.message.compareTo(other.message) : c;
        }

        @Override
        public String toString() {
            String fieldPart = field.isEmpty() ? "" : " [" + field + "]";
            return severity + " " + code + " line " + lineNumber + fieldPart + ": " + message;
        }
    }

    /** Count of findings omitted after hitting the per-code or per-file cap. */
    public record SuppressedFinding(FindingSeverity severity, String code, int count)
            implements Comparable<SuppressedFinding> {

        public SuppressedFinding {
            Objects.requireNonNull(severity, "severity");
            Objects.requireNonNull(code, "code");
            if (count < 1) {
                throw new IllegalArgumentException("suppressed count must be positive");
            }
        }

        @Override
        public int compareTo(SuppressedFinding other) {
            int c = this.severity.compareTo(other.severity);
            return c == 0 ? this.code.compareTo(other.code) : c;
        }

        @Override
        public String toString() {
            return severity + " " + code + ": and " + count + " more not listed";
        }
    }

    /**
     * One parsed CSV row ready to be staged in {@code dbo.migration_staged_rows}.
     *
     * @param sourceLine       1-based physical line number in the source CSV
     * @param naturalKeyHash   64-char lower-case hex SHA-256 of the row's canonical natural key
     * @param studentSisId     trimmed student SIS ID (at most 64 chars, or null if absent/invalid)
     * @param canonicalPayload canonicalized key-value map (immutable)
     * @param payloadJson      deterministic RFC-8259 JSON serialization of {@code canonicalPayload}
     * @param validationStatus VALID, WARNING, or ERROR
     * @param findingCode      primary finding code for this row, or null when VALID
     * @param findingMessage   primary PII-free finding message for this row, or null when VALID
     */
    public record StagedParsedRow(
            int sourceLine,
            String naturalKeyHash,
            String studentSisId,
            Map<String, String> canonicalPayload,
            String payloadJson,
            ValidationStatus validationStatus,
            String findingCode,
            String findingMessage) {

        public StagedParsedRow {
            if (sourceLine < 1) {
                throw new IllegalArgumentException("sourceLine must be >= 1");
            }
            Objects.requireNonNull(naturalKeyHash, "naturalKeyHash");
            canonicalPayload = canonicalPayload == null ? Map.of() : Map.copyOf(canonicalPayload);
            Objects.requireNonNull(payloadJson, "payloadJson");
            Objects.requireNonNull(validationStatus, "validationStatus");
        }

        /** Deliberately omits payload and studentSisId so student data cannot leak into logs. */
        @Override
        public String toString() {
            return "StagedParsedRow[line=" + sourceLine
                    + ", status=" + validationStatus.dbValue()
                    + ", keyHash=" + naturalKeyHash.substring(0, Math.min(12, naturalKeyHash.length())) + "...]";
        }
    }

    public HistoricalValidationReport {
        Objects.requireNonNull(domain, "domain");
        Objects.requireNonNull(sourceFileName, "sourceFileName");
        Objects.requireNonNull(sourceSha256, "sourceSha256");
        Objects.requireNonNull(canonicalDigestSha256, "canonicalDigestSha256");
        headers = headers == null ? List.of() : List.copyOf(headers);
        rows = rows == null ? List.of() : List.copyOf(rows);
        findings = findings == null ? List.of() : findings.stream().sorted().toList();
        suppressedFindings = suppressedFindings == null ? List.of() : suppressedFindings.stream().sorted().toList();
    }

    /** True when zero error findings (including header/structural errors) were raised. Warnings do not block. */
    public boolean isReady() {
        return errorCount() == 0 && errorRows == 0;
    }

    /** Total ERROR findings raised, including suppressed counts. */
    public int errorCount() {
        int kept = (int) findings.stream().filter(f -> f.severity() == FindingSeverity.ERROR).count();
        int suppressed = suppressedFindings.stream()
                .filter(s -> s.severity() == FindingSeverity.ERROR)
                .mapToInt(SuppressedFinding::count)
                .sum();
        return kept + suppressed;
    }

    /** Total WARNING findings raised, including suppressed counts. */
    public int warningCount() {
        int kept = (int) findings.stream().filter(f -> f.severity() == FindingSeverity.WARNING).count();
        int suppressed = suppressedFindings.stream()
                .filter(s -> s.severity() == FindingSeverity.WARNING)
                .mapToInt(SuppressedFinding::count)
                .sum();
        return kept + suppressed;
    }

    public List<Finding> errors() {
        return findings.stream().filter(f -> f.severity() == FindingSeverity.ERROR).toList();
    }

    public List<Finding> warnings() {
        return findings.stream().filter(f -> f.severity() == FindingSeverity.WARNING).toList();
    }

    /**
     * Deterministic, PII-free plain-text summary suitable for CLI output and change tickets. Uses {@code \n}
     * line breaks on every platform.
     */
    public String toSummaryText() {
        StringBuilder sb = new StringBuilder();
        sb.append("Historical migration preflight: ")
                .append(domain.displayName())
                .append(" (").append(domain.code()).append(")\n");
        sb.append("Source file: ").append(sourceFileName).append('\n');
        sb.append("Status: ").append(isReady() ? "READY" : "BLOCKED")
                .append(" (").append(errorCount()).append(" errors, ")
                .append(warningCount()).append(" warnings)\n");
        sb.append("Rows: total=").append(totalRows)
                .append(" valid=").append(validRows)
                .append(" warning=").append(warningRows)
                .append(" error=").append(errorRows).append('\n');
        sb.append("Source SHA-256: ").append(sourceSha256).append('\n');
        sb.append("Canonical digest SHA-256: ").append(canonicalDigestSha256).append('\n');
        for (Finding f : findings) {
            sb.append("  ").append(f).append('\n');
        }
        for (SuppressedFinding s : suppressedFindings) {
            sb.append("  ").append(s).append('\n');
        }
        return sb.toString();
    }

    /**
     * Deterministic, PII-free RFC-8259 JSON summary generated without external JSON libraries.
     * Persisted in {@code dbo.migration_cutover_batches.summary_json} and emitted by CLI JSON mode.
     */
    public String toSummaryJson() {
        StringBuilder sb = new StringBuilder(512);
        sb.append('{');
        appendJsonField(sb, "domain", domain.code(), false);
        appendJsonField(sb, "displayName", domain.displayName(), true);
        appendJsonField(sb, "primaryTargetTable", domain.primaryTargetTable(), true);
        appendJsonField(sb, "sourceFileName", sourceFileName, true);
        appendJsonField(sb, "sourceSha256", sourceSha256, true);
        appendJsonField(sb, "canonicalDigestSha256", canonicalDigestSha256, true);
        sb.append(",\"ready\":").append(isReady());
        sb.append(",\"totalRows\":").append(totalRows);
        sb.append(",\"validRows\":").append(validRows);
        sb.append(",\"warningRows\":").append(warningRows);
        sb.append(",\"errorRows\":").append(errorRows);
        sb.append(",\"errorCount\":").append(errorCount());
        sb.append(",\"warningCount\":").append(warningCount());

        sb.append(",\"headers\":[");
        for (int i = 0; i < headers.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(HistoricalCsvValidator.escapeJson(headers.get(i))).append('"');
        }
        sb.append(']');

        sb.append(",\"findings\":[");
        for (int i = 0; i < findings.size(); i++) {
            Finding f = findings.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"lineNumber\":").append(f.lineNumber());
            appendJsonField(sb, "severity", f.severity().name(), true);
            appendJsonField(sb, "code", f.code(), true);
            appendJsonField(sb, "field", f.field(), true);
            appendJsonField(sb, "message", f.message(), true);
            sb.append('}');
        }
        sb.append(']');

        sb.append(",\"suppressedFindings\":[");
        for (int i = 0; i < suppressedFindings.size(); i++) {
            SuppressedFinding s = suppressedFindings.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append('{');
            appendJsonField(sb, "severity", s.severity().name(), false);
            appendJsonField(sb, "code", s.code(), true);
            sb.append(",\"count\":").append(s.count());
            sb.append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private static void appendJsonField(StringBuilder sb, String key, String value, boolean leadingComma) {
        if (leadingComma) {
            sb.append(',');
        }
        sb.append('"').append(HistoricalCsvValidator.escapeJson(key)).append("\":\"")
                .append(HistoricalCsvValidator.escapeJson(value)).append('"');
    }
}
