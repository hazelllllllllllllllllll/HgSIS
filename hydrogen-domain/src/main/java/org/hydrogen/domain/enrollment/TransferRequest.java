package org.hydrogen.domain.enrollment;

import java.time.LocalDate;

/**
 * A transfer between schools. The old enrollment ends on {@code date}, the same day the new one starts, so
 * the student is never in both on a later day and never in neither.
 */
public record TransferRequest(long toSchoolId, LocalDate date, String exitCode, String entryCode) {}
