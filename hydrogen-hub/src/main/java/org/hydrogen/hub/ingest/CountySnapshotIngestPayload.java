package org.hydrogen.hub.ingest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * Inbound aggregate snapshot wire schema accepted by {@code POST /api/ingest/snapshots}.
 *
 * <p>Matches the district worker's outbound snapshot schema (version {@value
 * #CURRENT_SCHEMA_VERSION}), plus an optional {@code alerts} array for strictly aggregate
 * operational alerts. Unknown fields and PII-like field keys are rejected prior to binding.
 */
public record CountySnapshotIngestPayload(
        String schemaVersion,
        String districtSlug,
        String schoolYear,
        LocalDate snapshotDate,
        Integer totalEnrollment,
        Boolean totalEnrollmentSuppressed,
        Integer attendanceRateBps,
        Boolean attendanceRateSuppressed,
        Integer chronicAbsentCount,
        Boolean chronicAbsentSuppressed,
        Integer chronicAbsentRateBps,
        Integer graduationCohortCount,
        Boolean graduationCohortSuppressed,
        Integer graduationRateBps,
        Boolean graduationRateSuppressed,
        Integer suppressionThreshold,
        List<SubgroupMetricPoint> subgroupMetrics,
        Instant generatedAt,
        List<IngestedAlert> alerts) {

    public static final String CURRENT_SCHEMA_VERSION = "1.0";

    public boolean isTotalEnrollmentSuppressed() {
        return Boolean.TRUE.equals(totalEnrollmentSuppressed);
    }

    public boolean isAttendanceRateSuppressed() {
        return Boolean.TRUE.equals(attendanceRateSuppressed);
    }

    public boolean isChronicAbsentSuppressed() {
        return Boolean.TRUE.equals(chronicAbsentSuppressed);
    }

    public boolean isGraduationCohortSuppressed() {
        return Boolean.TRUE.equals(graduationCohortSuppressed);
    }

    public boolean isGraduationRateSuppressed() {
        return Boolean.TRUE.equals(graduationRateSuppressed);
    }

    public record SubgroupMetricPoint(
            String metricKey,
            String subgroupKey,
            LocalDate periodDate,
            Integer numerator,
            Integer denominator,
            Boolean suppressed) {

        public boolean isSuppressed() {
            return Boolean.TRUE.equals(suppressed);
        }
    }

    public record IngestedAlert(String severity, String category, String summaryText) {}
}
