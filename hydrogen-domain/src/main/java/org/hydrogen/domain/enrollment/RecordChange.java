package org.hydrogen.domain.enrollment;

import java.time.LocalDateTime;

/** One row of {@code dbo.record_changes}: one column of one record changing, and who changed it. */
public record RecordChange(
        long id,
        String tableName,
        long recordId,
        String operation,
        String columnName,
        String oldValue,
        String newValue,
        Long actorUserId,
        String actorName,
        LocalDateTime changedAt) {}
