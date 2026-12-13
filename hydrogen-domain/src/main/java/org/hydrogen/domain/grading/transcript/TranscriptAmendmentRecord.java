package org.hydrogen.domain.grading.transcript;

import java.time.Instant;
import java.util.Objects;

/** One immutable row from the append-only {@code dbo.transcript_amendments} ledger. */
public record TranscriptAmendmentRecord(
        long id,
        long transcriptEntryId,
        long studentId,
        String courseCode,
        String courseTitle,
        String amendmentReason,
        String priorSnapshotJson,
        String newSnapshotJson,
        String previousLetterGrade,
        String newLetterGrade,
        Long requestedByUserId,
        Long approvedByUserId,
        String approvedByName,
        Instant approvedAt,
        Instant createdAt) {

    public TranscriptAmendmentRecord {
        Objects.requireNonNull(amendmentReason, "amendmentReason");
        Objects.requireNonNull(priorSnapshotJson, "priorSnapshotJson");
        Objects.requireNonNull(newSnapshotJson, "newSnapshotJson");
        Objects.requireNonNull(createdAt, "createdAt");
    }
}
