package org.hydrogen.ai.bedrock.chat;

import java.util.Objects;

/**
 * Audit record of a tool-proposed SQL query that failed {@code TsqlAllowlistValidator} or AI view policy
 * and was refused fail-closed before execution.
 */
public record SqlValidationRefusal(String proposedSql, String errorCode, String reason) {

    public SqlValidationRefusal {
        proposedSql = proposedSql == null ? "" : proposedSql;
        Objects.requireNonNull(errorCode, "errorCode");
        Objects.requireNonNull(reason, "reason");
    }
}
