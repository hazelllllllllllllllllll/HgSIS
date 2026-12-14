package org.hydrogen.domain.grading.transcript;

import java.util.List;

/** Outcome of posting a school's grading-period term marks into {@code dbo.transcript_entries}. */
public record PostingResult(
        long schoolId,
        long gradingPeriodId,
        int postedCount,
        int updatedCount,
        int skippedAmendedCount,
        int skippedNonHsCount,
        List<Long> affectedStudentIds) {

    public PostingResult {
        affectedStudentIds = affectedStudentIds == null ? List.of() : List.copyOf(affectedStudentIds);
    }

    public int totalWritten() {
        return postedCount + updatedCount;
    }
}
