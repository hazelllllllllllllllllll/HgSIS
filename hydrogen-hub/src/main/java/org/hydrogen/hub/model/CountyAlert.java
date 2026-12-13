package org.hydrogen.hub.model;

import java.time.Instant;
import java.util.Objects;

/** One aggregate operational alert in {@code dbo.county_alerts}. */
public record CountyAlert(
        long id,
        String districtSlug,
        String severity,
        String category,
        String summaryText,
        Instant createdAt,
        Instant acknowledgedAt) {

    public CountyAlert {
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(severity, "severity");
        Objects.requireNonNull(category, "category");
        Objects.requireNonNull(summaryText, "summaryText");
    }
}
