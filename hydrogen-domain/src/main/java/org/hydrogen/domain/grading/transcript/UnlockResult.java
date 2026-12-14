package org.hydrogen.domain.grading.transcript;

/** Outcome of a controlled, audited unlock of a posted {@code dbo.term_marks} row. */
public record UnlockResult(
        long termMarkId,
        long studentId,
        long schoolId,
        long gradingPeriodId,
        String previousStatus,
        String newStatus,
        String reason,
        long unlockedByUserId) {}
