package org.hydrogen.hub.repository;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.hydrogen.hub.model.CountyDistrict;

/**
 * Write contract for verified, PII-free, small-cell-suppressed aggregate snapshots into {@code
 * hydrogen_county}.
 */
public interface CountyIngestRepository {

    /** Looks up a registered district (active or inactive) by slug. */
    Optional<CountyDistrict> findDistrictBySlug(String districtSlug);

    /**
     * Atomically updates {@code dbo.county_districts.last_snapshot_at} and idempotently upserts
     * into {@code dbo.county_snapshots}, {@code dbo.county_metric_series}, and {@code
     * dbo.county_alerts}.
     */
    PersistResult persistSnapshot(PersistCommand command);

    record PersistCommand(
            String districtSlug,
            String schoolYear,
            LocalDate snapshotDate,
            Integer totalEnrollment,
            Integer attendanceRateBps,
            Integer chronicAbsentCount,
            boolean chronicAbsentSuppressed,
            Integer graduationCohortCount,
            Integer graduationRateBps,
            Instant recordedAt,
            List<MetricPointUpsert> metricPoints,
            List<AlertUpsert> alerts) {

        public PersistCommand {
            Objects.requireNonNull(districtSlug, "districtSlug");
            Objects.requireNonNull(schoolYear, "schoolYear");
            Objects.requireNonNull(snapshotDate, "snapshotDate");
            Objects.requireNonNull(recordedAt, "recordedAt");
            metricPoints = metricPoints == null ? List.of() : List.copyOf(metricPoints);
            alerts = alerts == null ? List.of() : List.copyOf(alerts);
        }
    }

    record MetricPointUpsert(
            String metricKey,
            String subgroupKey,
            LocalDate periodDate,
            Integer numerator,
            Integer denominator,
            boolean suppressed) {

        public MetricPointUpsert {
            Objects.requireNonNull(metricKey, "metricKey");
            Objects.requireNonNull(subgroupKey, "subgroupKey");
            Objects.requireNonNull(periodDate, "periodDate");
        }
    }

    record AlertUpsert(String severity, String category, String summaryText) {

        public AlertUpsert {
            Objects.requireNonNull(severity, "severity");
            Objects.requireNonNull(category, "category");
            Objects.requireNonNull(summaryText, "summaryText");
        }
    }

    record PersistResult(long snapshotId, int metricPointsUpserted, int alertsUpserted) {}
}
