package org.hydrogen.domain.grading.transcript;

import java.time.Instant;
import java.time.LocalDate;

/** One row on the registrar Term Marks Posting screen representing a (school, grading period) pair. */
public record GradingPeriodPostingRow(
        long gradingPeriodId,
        String code,
        String name,
        long schoolYearId,
        String schoolYearName,
        long schoolId,
        String schoolName,
        String status,
        LocalDate startsOn,
        LocalDate endsOn,
        int readyMarkCount,
        int postedMarkCount,
        Instant postedAt,
        Instant unlockedAt,
        String unlockReason,
        boolean canWrite) {}
