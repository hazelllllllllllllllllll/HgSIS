package org.hydrogen.hub.model;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;

/** One aggregate subgroup metric point in {@code dbo.county_metric_series}. */
public record CountyMetricPoint(
        long id,
        String districtSlug,
        String metricKey,
        String subgroupKey,
        LocalDate periodDate,
        Integer numerator,
        Integer denominator,
        boolean suppressed,
        Instant createdAt) {

    public CountyMetricPoint {
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(metricKey, "metricKey");
        Objects.requireNonNull(subgroupKey, "subgroupKey");
        Objects.requireNonNull(periodDate, "periodDate");
    }
}
