package org.hydrogen.migrate.historical;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.hydrogen.migrate.CsvFormatException;
import org.hydrogen.migrate.CsvReader;
import org.hydrogen.migrate.historical.HistoricalRowSpec.FindingSeverity;
import org.hydrogen.migrate.historical.HistoricalRowSpec.RowFinding;
import org.hydrogen.migrate.historical.HistoricalValidationReport.Finding;
import org.hydrogen.migrate.historical.HistoricalValidationReport.StagedParsedRow;
import org.hydrogen.migrate.historical.HistoricalValidationReport.SuppressedFinding;
import org.hydrogen.migrate.historical.HistoricalValidationReport.ValidationStatus;

/**
 * Pure-JVM CSV validator for multi-year historical SIS migration exports ({@code V094}).
 *
 * <p>Reuses {@link CsvReader} size and character budgets, enforces Tier-3 clinical-note column refusals,
 * validates required headers and domain-specific row rules via {@link HistoricalRowSpec}, detects in-file
 * duplicate natural keys, computes raw-byte {@code sourceSha256} and order-independent
 * {@code canonicalDigestSha256}, and produces a memory-bounded, PII-free {@link HistoricalValidationReport}.
 */
public final class HistoricalCsvValidator {

    /** Canonical digest header line; bump version if canonical row encoding changes. */
    public static final String CANONICAL_HEADER = "hydrogen-historical-canonical/1";

    /** Maximum raw CSV payload size accepted from an {@link InputStream} (128 MiB). */
    public static final int DEFAULT_MAX_INPUT_BYTES = 128 * 1024 * 1024;

    private static final int MAX_STUDENT_SIS_ID_LEN = 64;
    private static final int MAX_FINDING_CODE_LEN = 80;
    private static final int MAX_FINDING_MESSAGE_LEN = 1000;
    private static final Pattern CONTROL_OR_FORMAT = Pattern.compile("[\\p{Cc}\\p{Cf}]");
    private static final Pattern NON_ASCII_SPACE = Pattern.compile("[\\p{Z}&&[^ ]]");

    private final Map<HistoricalDomain, HistoricalRowSpec> registry = new EnumMap<>(HistoricalDomain.class);
    private final CsvReader.Limits limits;
    private final long maxRunChars;

    /** Creates a validator with default {@link CsvReader} caps and an empty spec registry. */
    public HistoricalCsvValidator() {
        this(List.of(), CsvReader.Limits.DEFAULT, CsvReader.Budget.defaultRunChars());
    }

    /** Creates a validator pre-populated with {@code specs} and default {@link CsvReader} caps. */
    public HistoricalCsvValidator(Collection<? extends HistoricalRowSpec> specs) {
        this(specs, CsvReader.Limits.DEFAULT, CsvReader.Budget.defaultRunChars());
    }

    /** Creates a validator pre-populated with {@code specs} and explicit {@link CsvReader} caps. */
    public HistoricalCsvValidator(
            Collection<? extends HistoricalRowSpec> specs,
            CsvReader.Limits limits,
            long maxRunChars) {
        this.limits = Objects.requireNonNull(limits, "limits");
        if (maxRunChars < 1) {
            throw new IllegalArgumentException("maxRunChars must be positive");
        }
        this.maxRunChars = maxRunChars;
        if (specs != null) {
            for (HistoricalRowSpec spec : specs) {
                registerSpec(spec);
            }
        }
    }

    /** Registers (or replaces) the {@link HistoricalRowSpec} for its {@link HistoricalRowSpec#domain()}. */
    public synchronized HistoricalCsvValidator registerSpec(HistoricalRowSpec spec) {
        Objects.requireNonNull(spec, "spec");
        HistoricalDomain domain = Objects.requireNonNull(spec.domain(), "spec.domain()");
        registry.put(domain, spec);
        return this;
    }

    /** Returns the registered {@link HistoricalRowSpec} for {@code domain}, if any. */
    public synchronized Optional<HistoricalRowSpec> specFor(HistoricalDomain domain) {
        Objects.requireNonNull(domain, "domain");
        return Optional.ofNullable(registry.get(domain));
    }

    /** Returns an immutable snapshot of all domains currently registered in this validator. */
    public synchronized Set<HistoricalDomain> registeredDomains() {
        return Set.copyOf(registry.keySet());
    }

    /**
     * Validates {@code csvBytes} using the {@link HistoricalRowSpec} registered for {@code domain}.
     *
     * @throws IllegalArgumentException if no spec is registered for {@code domain}
     */
    public HistoricalValidationReport validate(
            HistoricalDomain domain,
            String sourceFileName,
            byte[] csvBytes) {
        Objects.requireNonNull(domain, "domain");
        HistoricalRowSpec spec = specFor(domain)
                .orElseThrow(() -> new IllegalArgumentException(
                        "No HistoricalRowSpec registered for domain " + domain.code()));
        return validate(spec, sourceFileName, csvBytes);
    }

    /**
     * Validates an {@link InputStream} using {@code spec}, reading at most {@value #DEFAULT_MAX_INPUT_BYTES} bytes.
     */
    public HistoricalValidationReport validate(
            HistoricalRowSpec spec,
            String sourceFileName,
            InputStream input) throws IOException {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(input, "input");
        byte[] bytes = readBounded(input, DEFAULT_MAX_INPUT_BYTES);
        return validate(spec, sourceFileName, bytes);
    }

    /**
     * Validates raw CSV bytes against {@code spec} and builds a deterministic, PII-free
     * {@link HistoricalValidationReport}.
     */
    public HistoricalValidationReport validate(
            HistoricalRowSpec spec,
            String sourceFileName,
            byte[] csvBytes) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(csvBytes, "csvBytes");
        HistoricalDomain domain = Objects.requireNonNull(spec.domain(), "spec.domain()");
        String cleanFileName = sanitizeFileName(sourceFileName);
        String sourceSha256 = sha256Hex(csvBytes);

        FindingsSink sink = new FindingsSink();
        CsvReader.Budget budget = new CsvReader.Budget(maxRunChars);

        List<String> headers = List.of();
        List<StagedParsedRow> stagedRows = new ArrayList<>();
        List<String> canonicalLines = new ArrayList<>();
        Map<String, Integer> firstLineByNaturalKeyHash = new HashMap<>();

        int validCount = 0;
        int warningCount = 0;
        int errorCount = 0;

        try (CsvReader csv = CsvReader.open(
                new ByteArrayInputStream(csvBytes), cleanFileName, limits, budget)) {
            headers = csv.header();

            // 1. Hard-refuse any Tier-3 clinical-note or spec-banned columns before reading a single data row.
            Set<String> banned = new HashSet<>(HistoricalRowSpec.DEFAULT_BANNED_CLINICAL_COLUMNS);
            Set<String> specBanned = spec.bannedColumns();
            if (specBanned != null) {
                for (String col : specBanned) {
                    if (col != null && !col.isBlank()) {
                        banned.add(CsvReader.normalizeHeader(col));
                    }
                }
            }
            boolean structuralFailure = false;
            for (String header : headers) {
                if (banned.contains(header)) {
                    sink.add(new Finding(
                            1,
                            FindingSeverity.ERROR,
                            "BANNED_CLINICAL_COLUMN",
                            header,
                            "Column is prohibited to protect Tier-3 clinical notes"));
                    structuralFailure = true;
                }
            }

            // 2. Verify all required headers exist.
            List<String> requiredHeaders = spec.requiredHeaders();
            if (requiredHeaders != null) {
                for (String required : requiredHeaders) {
                    if (required == null || required.isBlank()) {
                        continue;
                    }
                    String normalizedRequired = CsvReader.normalizeHeader(required);
                    if (!csv.hasColumn(normalizedRequired)) {
                        sink.add(new Finding(
                                1,
                                FindingSeverity.ERROR,
                                "MISSING_REQUIRED_HEADER",
                                normalizedRequired,
                                "Required CSV header column is missing"));
                        structuralFailure = true;
                    }
                }
            }

            if (!structuralFailure) {
                String sisIdColumn = spec.studentSisIdColumn() == null || spec.studentSisIdColumn().isBlank()
                        ? "student_sis_id"
                        : CsvReader.normalizeHeader(spec.studentSisIdColumn());

                for (CsvReader.Row raw = csv.next(); raw != null; raw = csv.next()) {
                    int lineNumber = toIntLine(raw.lineNumber());
                    List<RowFinding> rowFindings = new ArrayList<>();

                    Map<String, String> cleaned = new LinkedHashMap<>();
                    for (String col : headers) {
                        String rawValue = raw.values().getOrDefault(col, "");
                        if (HistoricalRowSpec.hasControlChars(rawValue)) {
                            rowFindings.add(RowFinding.error(
                                    "INVALID_CONTROL_CHARACTER",
                                    col,
                                    "Field contains a prohibited control character"));
                        }
                        String normalized = Normalizer.normalize(rawValue, Normalizer.Form.NFC).strip();
                        cleaned.put(col, normalized);
                    }

                    // Extract and validate student_sis_id (with fallback to sis_id).
                    String studentSisId = extractStudentSisId(cleaned, sisIdColumn);
                    String rawSisId = rawStudentSisId(raw, sisIdColumn);
                    if (!studentSisId.isEmpty()) {
                        if (studentSisId.length() > MAX_STUDENT_SIS_ID_LEN) {
                            rowFindings.add(RowFinding.error(
                                    "INVALID_STUDENT_SIS_ID",
                                    sisIdColumn,
                                    "Student identifier exceeds " + MAX_STUDENT_SIS_ID_LEN + " characters"));
                            studentSisId = "";
                        } else if (CONTROL_OR_FORMAT.matcher(rawSisId).find()
                                || NON_ASCII_SPACE.matcher(rawSisId).find()) {
                            rowFindings.add(RowFinding.error(
                                    "INVALID_STUDENT_SIS_ID",
                                    sisIdColumn,
                                    "Student identifier contains a prohibited control, format, or non-ASCII space character"));
                            studentSisId = "";
                        }
                    }

                    // Domain-specific validation.
                    List<RowFinding> domainFindings = spec.validateRow(lineNumber, cleaned);
                    if (domainFindings != null) {
                        rowFindings.addAll(domainFindings);
                    }

                    // Natural key computation & in-file duplicate detection.
                    String naturalKey = spec.naturalKey(cleaned);
                    String naturalKeyHash;
                    if (naturalKey == null || naturalKey.isBlank()) {
                        rowFindings.add(RowFinding.error(
                                "MISSING_NATURAL_KEY",
                                "",
                                "Required natural key fields are missing or blank"));
                        naturalKeyHash = sha256Hex(domain.code() + "\u0000__missing_line:" + lineNumber);
                    } else {
                        naturalKeyHash = sha256Hex(domain.code() + "\u0000" + naturalKey.strip());
                        Integer earlierLine = firstLineByNaturalKeyHash.putIfAbsent(naturalKeyHash, lineNumber);
                        if (earlierLine != null) {
                            rowFindings.add(RowFinding.error(
                                    "DUPLICATE_NATURAL_KEY",
                                    "",
                                    "Duplicate natural key matching earlier row on line " + earlierLine));
                        }
                    }

                    // Record findings into capped sink and classify row status.
                    boolean rowHasError = false;
                    boolean rowHasWarning = false;
                    RowFinding primaryFinding = null;
                    for (RowFinding rf : rowFindings) {
                        sink.add(new Finding(lineNumber, rf.severity(), rf.code(), rf.field(), rf.message()));
                        if (rf.severity() == FindingSeverity.ERROR) {
                            if (!rowHasError) {
                                primaryFinding = rf;
                            }
                            rowHasError = true;
                        } else {
                            if (!rowHasError && primaryFinding == null) {
                                primaryFinding = rf;
                            }
                            rowHasWarning = true;
                        }
                    }

                    ValidationStatus rowStatus;
                    if (rowHasError) {
                        rowStatus = ValidationStatus.ERROR;
                        errorCount++;
                    } else if (rowHasWarning) {
                        rowStatus = ValidationStatus.WARNING;
                        warningCount++;
                    } else {
                        rowStatus = ValidationStatus.VALID;
                        validCount++;
                    }

                    Map<String, String> canonicalPayload = spec.canonicalizeRow(cleaned);
                    if (canonicalPayload == null) {
                        canonicalPayload = Map.of();
                    }
                    String payloadJson = toCanonicalJson(canonicalPayload);

                    if (!rowHasError) {
                        canonicalLines.add(naturalKeyHash + '\t' + payloadJson);
                    }

                    stagedRows.add(new StagedParsedRow(
                            lineNumber,
                            naturalKeyHash,
                            studentSisId.isEmpty() ? null : studentSisId,
                            canonicalPayload,
                            payloadJson,
                            rowStatus,
                            primaryFinding == null ? null : clamp(primaryFinding.code(), MAX_FINDING_CODE_LEN),
                            primaryFinding == null ? null : clamp(primaryFinding.message(), MAX_FINDING_MESSAGE_LEN)));
                }
            }
        } catch (CsvFormatException e) {
            int line = toIntLine(Math.max(1L, e.lineNumber()));
            sink.add(new Finding(
                    line,
                    FindingSeverity.ERROR,
                    "CSV_FORMAT_ERROR",
                    "",
                    clamp(e.getMessage() == null ? "Malformed CSV structure" : e.getMessage(), MAX_FINDING_MESSAGE_LEN)));
        }

        String canonicalDigestSha256 = computeCanonicalDigest(domain, canonicalLines);
        return new HistoricalValidationReport(
                domain,
                cleanFileName,
                sourceSha256,
                canonicalDigestSha256,
                headers,
                stagedRows.size(),
                validCount,
                warningCount,
                errorCount,
                stagedRows,
                sink.kept(),
                sink.suppressed());
    }

    // ---- Pure-JVM SHA-256 & Canonical RFC-8259 JSON Utilities ------------------------------------------

    /** Lower-case 64-char hex SHA-256 over raw bytes. */
    public static String sha256Hex(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        MessageDigest md = newSha256();
        md.update(bytes);
        return HexFormat.of().formatHex(md.digest());
    }

    /** Lower-case 64-char hex SHA-256 over UTF-8 text. */
    public static String sha256Hex(String text) {
        Objects.requireNonNull(text, "text");
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Serializes a string map into deterministic, sorted-key RFC-8259 JSON without external dependencies.
     */
    public static String toCanonicalJson(Map<String, String> values) {
        if (values == null || values.isEmpty()) {
            return "{}";
        }
        Map<String, String> sorted = new TreeMap<>(values);
        StringBuilder sb = new StringBuilder(sorted.size() * 32);
        sb.append('{');
        boolean first = true;
        for (Map.Entry<String, String> entry : sorted.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append('"').append(escapeJson(entry.getKey())).append("\":");
            if (entry.getValue() == null) {
                sb.append("null");
            } else {
                sb.append('"').append(escapeJson(entry.getValue())).append('"');
            }
        }
        sb.append('}');
        return sb.toString();
    }

    /** Escapes a string value according to RFC-8259 JSON string rules. */
    public static String escapeJson(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private static String computeCanonicalDigest(HistoricalDomain domain, List<String> canonicalLines) {
        canonicalLines.sort(Comparator.naturalOrder());
        MessageDigest md = newSha256();
        String headerLine = CANONICAL_HEADER + "\tdomain=" + domain.code() + '\n';
        md.update(headerLine.getBytes(StandardCharsets.UTF_8));
        for (String line : canonicalLines) {
            md.update(line.getBytes(StandardCharsets.UTF_8));
            md.update((byte) '\n');
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static String extractStudentSisId(Map<String, String> cleaned, String primaryCol) {
        String val = cleaned.getOrDefault(primaryCol, "");
        if (!val.isEmpty()) {
            return val;
        }
        if (!"sis_id".equals(primaryCol)) {
            return cleaned.getOrDefault("sis_id", "");
        }
        return "";
    }

    private static String rawStudentSisId(CsvReader.Row raw, String primaryCol) {
        String val = raw.values().getOrDefault(primaryCol, "");
        if (!val.isBlank()) {
            return val;
        }
        if (!"sis_id".equals(primaryCol)) {
            return raw.values().getOrDefault("sis_id", "");
        }
        return "";
    }

    private static String sanitizeFileName(String sourceFileName) {
        if (sourceFileName == null || sourceFileName.isBlank()) {
            return "upload.csv";
        }
        String s = sourceFileName.strip().replace('\\', '/');
        int slash = s.lastIndexOf('/');
        if (slash >= 0) {
            s = s.substring(slash + 1);
        }
        if (s.isBlank()) {
            return "upload.csv";
        }
        return clamp(s, 255);
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new IllegalArgumentException(
                        "CSV input exceeds maximum allowed size of " + maxBytes + " bytes");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static int toIntLine(long line) {
        return line > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.max(1L, line);
    }

    private static String clamp(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    /**
     * Memory-bounded finding sink keeping the lowest-line-number findings per code (up to
     * {@link HistoricalValidationReport#MAX_FINDINGS_PER_CODE} per code and
     * {@link HistoricalValidationReport#MAX_TOTAL_FINDINGS} total) while accurately counting suppressed items.
     */
    private static final class FindingsSink {
        private final Map<String, PriorityQueue<Finding>> keptByKey = new LinkedHashMap<>();
        private final Map<String, Integer> totalByKey = new LinkedHashMap<>();
        private final Map<String, Finding> sampleByKey = new LinkedHashMap<>();
        private int totalKept;

        void add(Finding f) {
            String key = f.severity().name() + '|' + f.code();
            totalByKey.merge(key, 1, Integer::sum);
            sampleByKey.putIfAbsent(key, f);
            PriorityQueue<Finding> queue = keptByKey.computeIfAbsent(
                    key, k -> new PriorityQueue<>(Comparator.reverseOrder()));
            if (queue.size() < HistoricalValidationReport.MAX_FINDINGS_PER_CODE
                    && totalKept < HistoricalValidationReport.MAX_TOTAL_FINDINGS) {
                queue.add(f);
                totalKept++;
            } else if (!queue.isEmpty() && f.compareTo(queue.peek()) < 0) {
                queue.poll();
                queue.add(f);
            }
        }

        List<Finding> kept() {
            List<Finding> result = new ArrayList<>(totalKept);
            for (PriorityQueue<Finding> q : keptByKey.values()) {
                result.addAll(q);
            }
            result.sort(Comparator.naturalOrder());
            return result;
        }

        List<SuppressedFinding> suppressed() {
            List<SuppressedFinding> result = new ArrayList<>();
            for (Map.Entry<String, Integer> entry : totalByKey.entrySet()) {
                String key = entry.getKey();
                int kept = keptByKey.getOrDefault(key, new PriorityQueue<>()).size();
                int omitted = entry.getValue() - kept;
                if (omitted > 0) {
                    Finding sample = sampleByKey.get(key);
                    result.add(new SuppressedFinding(sample.severity(), sample.code(), omitted));
                }
            }
            result.sort(Comparator.naturalOrder());
            return result;
        }
    }
}
