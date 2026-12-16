package org.hydrogen.domain.onboarding;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable data transfer models for the pure-JVM Legacy SIS Import Engine:
 * OneRoster 1.1/1.2 CSV Zip bundles, interactive Any-CSV column mapping and reusable
 * district/ISD mapping profiles, and Michigan CEPI MSDS XML student roster imports.
 */
public final class LegacyImportModels {

    private LegacyImportModels() {}

    public enum ImportKind {
        ONEROSTER_ZIP("oneroster_zip", "OneRoster 1.1/1.2 CSV Zip"),
        MSDS_XML("msds_xml", "Michigan CEPI MSDS XML"),
        CSV_SCHOOLS("csv_schools", "Buildings & Tracks CSV"),
        CSV_STAFF("csv_staff", "Staff & Teachers CSV"),
        CSV_STUDENTS("csv_students", "Students & Enrollments CSV"),
        CSV_GUARDIANS("csv_guardians", "Parents & Guardians CSV"),
        CSV_SCHEDULES("csv_schedules", "Courses, Sections & Schedules CSV");

        private final String dbValue;
        private final String displayLabel;

        ImportKind(String dbValue, String displayLabel) {
            this.dbValue = dbValue;
            this.displayLabel = displayLabel;
        }

        public String dbValue() {
            return dbValue;
        }

        public String displayLabel() {
            return displayLabel;
        }

        public boolean isCsvKind() {
            return this == CSV_SCHOOLS
                    || this == CSV_STAFF
                    || this == CSV_STUDENTS
                    || this == CSV_GUARDIANS
                    || this == CSV_SCHEDULES;
        }

        public static ImportKind fromDbValue(String value) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("Import kind is required.");
            }
            String normalized = value.trim().toLowerCase(Locale.ROOT);
            for (ImportKind kind : values()) {
                if (kind.dbValue.equals(normalized) || kind.name().equalsIgnoreCase(normalized)) {
                    return kind;
                }
            }
            throw new IllegalArgumentException("Unsupported import kind: " + value);
        }
    }

    public record TargetField(
            String key,
            String label,
            boolean required,
            String description) {}

    public record ImportErrorRow(
            String sourceFile,
            int rowNumber,
            String severity,
            String fieldName,
            String message) {}

    public record ImportJobSummary(
            long id,
            ImportKind kind,
            String fileName,
            String status,
            int totalRows,
            int createCount,
            int updateCount,
            int skipCount,
            int errorCount,
            Instant createdAt,
            Instant committedAt) {}

    public record MappingProfileView(
            long id,
            String profileName,
            ImportKind kind,
            Map<String, String> columnMap,
            Instant updatedAt) {

        public MappingProfileView {
            columnMap = immutableOrderedMap(columnMap);
        }
    }

    public record ImportJobDetail(
            ImportJobSummary summary,
            List<String> headers,
            List<List<String>> sampleRows,
            Map<String, String> columnMap,
            List<TargetField> targetFields,
            List<ImportErrorRow> errors,
            Map<String, Integer> entityBreakdown) {

        public ImportJobDetail {
            headers = headers == null ? List.of() : List.copyOf(headers);
            sampleRows = sampleRows == null
                    ? List.of()
                    : sampleRows.stream()
                            .map(r -> r == null ? List.<String>of() : List.copyOf(r))
                            .toList();
            columnMap = immutableOrderedMap(columnMap);
            targetFields = targetFields == null ? List.of() : List.copyOf(targetFields);
            errors = errors == null ? List.of() : List.copyOf(errors);
            entityBreakdown = immutableOrderedMap(entityBreakdown);
        }
    }

    private static <K, V> Map<K, V> immutableOrderedMap(Map<K, V> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
