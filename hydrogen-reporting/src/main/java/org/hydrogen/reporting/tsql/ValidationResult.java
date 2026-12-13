package org.hydrogen.reporting.tsql;

import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;

/**
 * What {@link TsqlAllowlistValidator} decided about one query. Immutable.
 *
 * <p>When {@code valid}: {@code sql} is the query to run, trimmed and without its trailing {@code ;}
 * (comments kept); {@code referencedViews} lists each view it names once, as lowercase
 * {@code schema.object}, in the order first seen; {@code projectedColumnCount} is the number of columns
 * its first SELECT list produces, or empty when that list has a {@code *}. {@code errorCode} and
 * {@code reason} are null.
 *
 * <p>When not: {@code errorCode} and {@code reason} say why, {@code sql} is null and the rest empty.
 */
public record ValidationResult(
        boolean valid,
        String sql,
        List<String> referencedViews,
        OptionalInt projectedColumnCount,
        ErrorCode errorCode,
        String reason) {

    public ValidationResult {
        referencedViews = List.copyOf(referencedViews);
        Objects.requireNonNull(projectedColumnCount, "projectedColumnCount");
        if (valid) {
            Objects.requireNonNull(sql, "sql");
        } else {
            Objects.requireNonNull(errorCode, "errorCode");
            Objects.requireNonNull(reason, "reason");
        }
    }

    static ValidationResult accepted(String sql, List<String> referencedViews, OptionalInt projectedColumnCount) {
        return new ValidationResult(true, sql, referencedViews, projectedColumnCount, null, null);
    }

    static ValidationResult rejected(ErrorCode errorCode, String reason) {
        return new ValidationResult(false, null, List.of(), OptionalInt.empty(), errorCode, reason);
    }
}
