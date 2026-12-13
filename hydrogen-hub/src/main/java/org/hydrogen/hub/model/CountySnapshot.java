package org.hydrogen.hub.model;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;

/** One district-level aggregate snapshot row in {@code dbo.county_snapshots}. */
public record CountySnapshot(
        long id,
        String districtSlug,
        String schoolYear,
        LocalDate snapshotDate,
        Integer totalEnrollment,
        Integer attendanceRateBps,
        Integer chronicAbsentCount,
        boolean chronicAbsentSuppressed,
        Integer graduationCohortCount,
        Integer graduationRateBps,
        Instant createdAt) {

    public CountySnapshot {
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(schoolYear, "schoolYear");
        Objects.requireNonNull(snapshotDate, "snapshotDate");
    }
}
