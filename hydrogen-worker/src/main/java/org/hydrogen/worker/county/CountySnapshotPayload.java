package org.hydrogen.worker.county;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * Strictly aggregate, 100% PII-free district snapshot JSON payload matching {@code hydrogen-hub}'s
 * {@code dbo.county_snapshots} and {@code dbo.county_metric_series} ingestion contract.
 *
 * <p>By structural design, NO student names, SIS IDs, state UICs, guardian contacts, or individual learner
 * attributes exist anywhere in this record hierarchy. Every count and rate has already passed
 * {@link CountySmallCellSuppressor} ({@code n < 10} withheld as {@code null} with suppression flags set)
 * before leaving the district boundary.
 */
public record CountySnapshotPayload(
        String schemaVersion,
        String districtSlug,
        String schoolYear,
        LocalDate snapshotDate,
        Integer totalEnrollment,
        boolean totalEnrollmentSuppressed,
        Integer attendanceRateBps,
        boolean attendanceRateSuppressed,
        Integer chronicAbsentCount,
        boolean chronicAbsentSuppressed,
        Integer chronicAbsentRateBps,
        Integer graduationCohortCount,
        boolean graduationCohortSuppressed,
        Integer graduationRateBps,
        boolean graduationRateSuppressed,
        int suppressionThreshold,
        List<SubgroupMetricPoint> subgroupMetrics,
        Instant generatedAt) {

    public static final String CURRENT_SCHEMA_VERSION = "1.0";

    public CountySnapshotPayload {
        Objects.requireNonNull(schemaVersion, "schemaVersion");
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(schoolYear, "schoolYear");
        Objects.requireNonNull(snapshotDate, "snapshotDate");
        Objects.requireNonNull(generatedAt, "generatedAt");
        subgroupMetrics = subgroupMetrics == null ? List.of() : List.copyOf(subgroupMetrics);

        // Enforce hydrogen-hub CHECK constraints before serialization:
        // suppressed flags MUST null out the corresponding numeric counts/rates.
        if (totalEnrollmentSuppressed && totalEnrollment != null) {
            throw new IllegalArgumentException("Suppressed totalEnrollment must be null");
        }
        if (attendanceRateSuppressed && attendanceRateBps != null) {
            throw new IllegalArgumentException("Suppressed attendanceRateBps must be null");
        }
        if (chronicAbsentSuppressed && (chronicAbsentCount != null || chronicAbsentRateBps != null)) {
            throw new IllegalArgumentException("Suppressed chronicAbsent metrics must be null");
        }
        if (graduationCohortSuppressed && graduationCohortCount != null) {
            throw new IllegalArgumentException("Suppressed graduationCohortCount must be null");
        }
        if (graduationRateSuppressed && graduationRateBps != null) {
            throw new IllegalArgumentException("Suppressed graduationRateBps must be null");
        }
        if (suppressionThreshold < CountySmallCellSuppressor.MINIMUM_THRESHOLD) {
            throw new IllegalArgumentException("suppressionThreshold must be >= 10");
        }
    }

    /**
     * One subgroup aggregate row matching {@code hydrogen-hub}'s {@code dbo.county_metric_series} table.
     * Matches {@code ck_county_metric_series_suppressed_null}: when {@code suppressed == true}, BOTH
     * {@code numerator} and {@code denominator} MUST be {@code null}.
     */
    public record SubgroupMetricPoint(
            String metricKey,
            String subgroupKey,
            LocalDate periodDate,
            Integer numerator,
            Integer denominator,
            boolean suppressed) {

        public SubgroupMetricPoint {
            Objects.requireNonNull(metricKey, "metricKey");
            Objects.requireNonNull(subgroupKey, "subgroupKey");
            Objects.requireNonNull(periodDate, "periodDate");
            if (suppressed && (numerator != null || denominator != null)) {
                throw new IllegalArgumentException(
                        "Suppressed SubgroupMetricPoint must have null numerator and denominator");
            }
        }
    }
}
