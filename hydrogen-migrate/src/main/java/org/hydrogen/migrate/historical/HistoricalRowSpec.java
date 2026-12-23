package org.hydrogen.migrate.historical;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-JVM contract defining CSV headers, banned clinical-note columns, deterministic natural keys, and
 * PII-free row validation rules for one {@link HistoricalDomain}.
 *
 * <p>Implementations must NEVER embed student names, dates of birth, SIS IDs, or raw cell values inside
 * {@link RowFinding#message()}; report only the rule code, canonical field name, and rule violation.
 */
public interface HistoricalRowSpec {

    /**
     * Columns that are universally prohibited across all historical CSV imports to guarantee zero Tier-3
     * clinical-note contamination ({@code health_clinical_notes}, {@code plan_clinical_notes}).
     */
    Set<String> DEFAULT_BANNED_CLINICAL_COLUMNS = Set.of(
            "clinical_notes",
            "clinical_note",
            "health_clinical_notes",
            "plan_clinical_notes",
            "diagnosis_notes",
            "therapy_notes",
            "psych_eval_notes",
            "mental_health_notes",
            "counseling_notes",
            "confidential_notes",
            "nurse_clinical_notes",
            "soap_notes");

    /** Bounded decimal pattern: up to 9 digits before and 6 after the decimal point. */
    Pattern BOUNDED_DECIMAL_PATTERN = Pattern.compile("[+-]?(\\d{1,9}(\\.\\d{0,6})?|\\.\\d{1,6})");

    /** Control characters other than horizontal tab. */
    Pattern CONTROL_EXCEPT_TAB = Pattern.compile("[\\p{Cc}&&[^\\t]]");

    /** School year pattern matching YYYY-YYYY or YYYY-YY. */
    Pattern SCHOOL_YEAR_FULL = Pattern.compile("(\\d{4})-(\\d{4})");
    Pattern SCHOOL_YEAR_SHORT = Pattern.compile("(\\d{4})-(\\d{2})");

    /** Strict supported date formats (ISO-8601 first, followed by common legacy CSV formats). */
    List<DateTimeFormatter> SUPPORTED_DATE_FORMATS = List.of(
            DateTimeFormatter.ofPattern("uuuu-MM-dd", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("M/d/uuuu", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("MM/dd/uuuu", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("uuuu/M/d", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("M-d-uuuu", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT));

    /** Severity of a row-level or header-level validation finding. */
    enum FindingSeverity {
        /** Blocks batch commit; the row is rejected. */
        ERROR,
        /** Non-blocking advisory; the row may still be staged and committed. */
        WARNING
    }

    /**
     * One PII-free validation finding produced for a single CSV row.
     *
     * @param severity ERROR or WARNING
     * @param code     stable upper-snake-case diagnostic code (e.g. {@code INVALID_DATE})
     * @param field    canonical column name (or empty string if row-level)
     * @param message  PII-free explanation naming only the field and rule
     */
    record RowFinding(FindingSeverity severity, String code, String field, String message) {
        public RowFinding {
            Objects.requireNonNull(severity, "severity");
            Objects.requireNonNull(code, "code");
            field = field == null ? "" : field.strip().toLowerCase(Locale.ROOT);
            Objects.requireNonNull(message, "message");
            if (code.isBlank()) {
                throw new IllegalArgumentException("finding code must not be blank");
            }
            if (message.isBlank()) {
                throw new IllegalArgumentException("finding message must not be blank");
            }
        }

        public static RowFinding error(String code, String field, String message) {
            return new RowFinding(FindingSeverity.ERROR, code, field, message);
        }

        public static RowFinding warning(String code, String field, String message) {
            return new RowFinding(FindingSeverity.WARNING, code, field, message);
        }
    }

    /** Target historical domain governed by this specification. */
    HistoricalDomain domain();

    /** Normalized lower-case header names required to be present in the CSV header row. */
    List<String> requiredHeaders();

    /** Normalized lower-case optional header names recognized by this specification. */
    default List<String> optionalHeaders() {
        return List.of();
    }

    /**
     * Normalized lower-case column names that must be hard-refused if present in the CSV header.
     * The validator always enforces {@link #DEFAULT_BANNED_CLINICAL_COLUMNS} in addition to any columns
     * returned here.
     */
    default Set<String> bannedColumns() {
        return DEFAULT_BANNED_CLINICAL_COLUMNS;
    }

    /**
     * Normalized header name carrying the student's SIS identifier (defaults to {@code "student_sis_id"},
     * with automatic validator fallback to {@code "sis_id"}).
     */
    default String studentSisIdColumn() {
        return "student_sis_id";
    }

    /**
     * Computes a deterministic natural-key string for idempotency and in-file duplicate detection.
     * Return an empty string if the key fields are missing.
     */
    String naturalKey(Map<String, String> row);

    /**
     * Validates a cleaned row (keys are normalized lower-case header names; values are NFC-normalized and
     * trimmed). Returned findings must never contain student PII or raw cell values.
     */
    List<RowFinding> validateRow(int lineNumber, Map<String, String> row);

    /**
     * Produces the canonical key-value payload stored in {@code dbo.migration_staged_rows.payload_json} and
     * hashed into {@code canonical_digest_sha256}. By default keeps all non-blank fields sorted by key.
     */
    default Map<String, String> canonicalizeRow(Map<String, String> row) {
        Map<String, String> sorted = new TreeMap<>();
        for (Map.Entry<String, String> entry : row.entrySet()) {
            String key = entry.getKey();
            String val = entry.getValue();
            if (key != null && !key.isBlank() && val != null && !val.isEmpty()) {
                sorted.put(key, val);
            }
        }
        return Map.copyOf(sorted);
    }

    // ---- Pure-JVM Parsing & Normalization Helpers for Domain Specs -------------------------------------

    /** Returns trimmed string value or {@code ""} when missing. */
    static String field(Map<String, String> row, String column) {
        if (row == null || column == null) {
            return "";
        }
        String value = row.get(column.toLowerCase(Locale.ROOT));
        return value == null ? "" : value.strip();
    }

    /** Parses a date strictly against {@link #SUPPORTED_DATE_FORMATS}. */
    static Optional<LocalDate> parseDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String trimmed = raw.strip();
        for (DateTimeFormatter formatter : SUPPORTED_DATE_FORMATS) {
            try {
                return Optional.of(LocalDate.parse(trimmed, formatter));
            } catch (DateTimeParseException ignored) {
                // try next format
            }
        }
        return Optional.empty();
    }

    /** Parses a bounded {@link BigDecimal} (zero binary floating point). */
    static Optional<BigDecimal> parseDecimal(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String trimmed = raw.strip();
        if (!BOUNDED_DECIMAL_PATTERN.matcher(trimmed).matches()) {
            return Optional.empty();
        }
        try {
            return Optional.of(new BigDecimal(trimmed));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /** Parses a signed 32-bit integer strictly. */
    static Optional<Integer> parseInt(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Integer.parseInt(raw.strip()));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /** Parses common boolean representations ({@code true/false/1/0/yes/no/y/n}). */
    static Optional<Boolean> parseBoolean(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "true", "1", "yes", "y" -> Optional.of(Boolean.TRUE);
            case "false", "0", "no", "n" -> Optional.of(Boolean.FALSE);
            default -> Optional.empty();
        };
    }

    /**
     * Returns true when {@code raw} is a valid consecutive school year in {@code YYYY-YYYY} (e.g.
     * {@code 2024-2025}) or {@code YYYY-YY} (e.g. {@code 2024-25}) form.
     */
    static boolean isValidSchoolYear(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String trimmed = raw.strip();
        Matcher full = SCHOOL_YEAR_FULL.matcher(trimmed);
        if (full.matches()) {
            int start = Integer.parseInt(full.group(1));
            int end = Integer.parseInt(full.group(2));
            return end == start + 1 && start >= 1900 && start <= 2199;
        }
        Matcher shortMatch = SCHOOL_YEAR_SHORT.matcher(trimmed);
        if (shortMatch.matches()) {
            int start = Integer.parseInt(shortMatch.group(1));
            int endShort = Integer.parseInt(shortMatch.group(2));
            return endShort == ((start + 1) % 100) && start >= 1900 && start <= 2199;
        }
        return false;
    }

    /** Strips trailing zeros for stable canonical decimal representation ({@code 1.00} -> {@code 1}). */
    static String canonicalDecimal(BigDecimal value) {
        Objects.requireNonNull(value, "value");
        BigDecimal stripped = value.stripTrailingZeros();
        if (stripped.scale() < 0) {
            stripped = stripped.setScale(0);
        }
        return stripped.toPlainString();
    }

    /** Normalizes a natural-key segment (NFKC, trimmed, lower-case) for stable key hashing. */
    static String normalizeKeyPart(String raw) {
        if (raw == null) {
            return "";
        }
        return Normalizer.normalize(raw.strip(), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    /** Joins natural-key parts with {@code '|'}; returns {@code ""} if any required part is blank. */
    static String joinKeyParts(String... parts) {
        if (parts == null || parts.length == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            String normalized = normalizeKeyPart(parts[i]);
            if (normalized.isEmpty()) {
                return "";
            }
            if (i > 0) {
                sb.append('|');
            }
            sb.append(normalized);
        }
        return sb.toString();
    }

    /** Returns true if {@code raw} contains C0/C1 control characters other than horizontal tab. */
    static boolean hasControlChars(String raw) {
        return raw != null && CONTROL_EXCEPT_TAB.matcher(raw).find();
    }
}
