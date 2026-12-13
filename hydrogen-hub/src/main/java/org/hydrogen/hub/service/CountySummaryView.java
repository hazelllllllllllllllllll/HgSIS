package org.hydrogen.hub.service;

import java.text.NumberFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.hydrogen.hub.suppression.SuppressedCount;
import org.hydrogen.hub.suppression.SuppressedRate;

/**
 * Aggregate-only summary rendered by the B3-C county dashboard and exposed by {@code GET
 * /county/api/summary}. Every metric has already passed through {@link
 * org.hydrogen.hub.suppression.SmallCellSuppressor} on the read path.
 */
public record CountySummaryView(
        String schoolYear,
        LocalDate latestSnapshotDate,
        int activeDistrictCount,
        int reportingDistrictCount,
        int suppressedDistrictCount,
        int suppressionThreshold,
        SuppressedCount countyTotalEnrollment,
        SuppressedRate countyAttendanceRate,
        SuppressedCount countyChronicAbsentCount,
        SuppressedRate countyGraduationRate,
        List<DistrictSummaryRow> districts,
        List<AlertRow> alerts) {

    public CountySummaryView {
        Objects.requireNonNull(countyTotalEnrollment, "countyTotalEnrollment");
        Objects.requireNonNull(countyAttendanceRate, "countyAttendanceRate");
        Objects.requireNonNull(countyChronicAbsentCount, "countyChronicAbsentCount");
        Objects.requireNonNull(countyGraduationRate, "countyGraduationRate");
        districts = List.copyOf(Objects.requireNonNull(districts, "districts"));
        alerts = List.copyOf(Objects.requireNonNull(alerts, "alerts"));
    }

    /** Formats a count with US thousands separators, or returns its suppression label verbatim. */
    public static String formatCount(SuppressedCount value) {
        if (value == null) {
            return "Not reported";
        }
        if (value.suppressed() || value.count() == null) {
            return value.displayLabel();
        }
        return NumberFormat.getIntegerInstance(Locale.US).format(value.count());
    }

    public record DistrictSummaryRow(
            String slug,
            String displayName,
            String districtCode,
            String schoolYear,
            LocalDate snapshotDate,
            boolean reported,
            boolean hasSuppressedCells,
            SuppressedCount enrollment,
            SuppressedRate attendanceRate,
            SuppressedCount chronicAbsent,
            SuppressedRate graduationRate,
            Instant lastSnapshotAt) {}

    public record AlertRow(
            long id,
            String districtSlug,
            String districtName,
            String severity,
            String severityLabel,
            String category,
            String summaryText,
            Instant createdAt) {}
}
