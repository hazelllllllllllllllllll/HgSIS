package org.hydrogen.hub.model;

import java.time.Instant;
import java.util.Objects;

/** One participating district or academy in {@code dbo.county_districts}. */
public record CountyDistrict(
        String slug,
        String displayName,
        String districtCode,
        boolean active,
        Instant lastSnapshotAt) {

    public CountyDistrict {
        Objects.requireNonNull(slug, "slug");
        Objects.requireNonNull(displayName, "displayName");
        Objects.requireNonNull(districtCode, "districtCode");
    }
}
