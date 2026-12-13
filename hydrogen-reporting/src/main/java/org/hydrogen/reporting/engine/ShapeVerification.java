package org.hydrogen.reporting.engine;

import java.util.List;
import java.util.Objects;

/**
 * What {@link SqlEngineShapeVerifier} decided. When {@code ok}, {@code columns} are the visible columns
 * SQL Server says the query returns, and {@code failure} and {@code reason} are null; otherwise
 * {@code columns} is empty and {@code failure} and {@code reason} say why. Immutable.
 */
public record ShapeVerification(boolean ok, List<ResultColumn> columns, ShapeFailure failure, String reason) {

    public ShapeVerification {
        columns = List.copyOf(columns);
        if (!ok) {
            Objects.requireNonNull(failure, "failure");
            Objects.requireNonNull(reason, "reason");
        }
    }

    static ShapeVerification passed(List<ResultColumn> columns) {
        return new ShapeVerification(true, columns, null, null);
    }

    static ShapeVerification failed(ShapeFailure failure, String reason) {
        return new ShapeVerification(false, List.of(), failure, reason);
    }
}
