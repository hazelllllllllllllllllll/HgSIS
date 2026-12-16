package org.hydrogen.documents;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;

/**
 * Pure-JVM document model for the Michigan {@code MCL 380.1307d} Parent Written Report
 * following an emergency seclusion or emergency physical restraint event.
 */
public record SeclusionRestraintReportDocument(
        DistrictHeader district,
        StudentHeader student,
        long eventId,
        String incidentNumber,
        String eventKind,
        Instant occurredAt,
        Instant endedAt,
        int durationMinutes,
        boolean continuousObservationVerified,
        String observerName,
        String emergencyJustification,
        boolean prohibitedPracticeFlagged,
        String prohibitedPracticeKind,
        Instant parentVerbalNoticeAt,
        LocalDate writtenReportDueOn,
        Instant writtenReportSentAt,
        LocalDate debriefCompletedOn,
        String debriefNotes,
        boolean eipRequired,
        LocalDate generatedOn) {

    public SeclusionRestraintReportDocument {
        Objects.requireNonNull(district, "district");
        Objects.requireNonNull(student, "student");
        Objects.requireNonNull(eventKind, "eventKind");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(endedAt, "endedAt");
        Objects.requireNonNull(observerName, "observerName");
        Objects.requireNonNull(emergencyJustification, "emergencyJustification");
        Objects.requireNonNull(writtenReportDueOn, "writtenReportDueOn");
        Objects.requireNonNull(generatedOn, "generatedOn");
        if (durationMinutes < 0) {
            throw new IllegalArgumentException("durationMinutes must not be negative");
        }
        if (endedAt.isBefore(occurredAt)) {
            throw new IllegalArgumentException("endedAt must not precede occurredAt");
        }
    }
}
