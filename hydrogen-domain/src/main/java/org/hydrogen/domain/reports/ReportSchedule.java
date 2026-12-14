package org.hydrogen.domain.reports;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Scheduled count-only email delivery row from {@code dbo.report_schedules}.
 */
public record ReportSchedule(
        long id,
        long customReportId,
        String cronExpr,
        List<String> recipientRoles,
        boolean countOnlyVerified,
        Instant lastRunAt,
        Instant nextRunAt,
        boolean active,
        Long createdByUserId,
        Instant createdAt,
        Instant updatedAt) {

    public ReportSchedule {
        Objects.requireNonNull(cronExpr, "cronExpr");
        recipientRoles = List.copyOf(Objects.requireNonNull(recipientRoles, "recipientRoles"));
        if (!countOnlyVerified) {
            throw new IllegalArgumentException("ReportSchedule requires countOnlyVerified = true");
        }
    }
}
