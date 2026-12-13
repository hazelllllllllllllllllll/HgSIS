package org.hydrogen.reporting.engine;

import java.util.List;
import java.util.Objects;

/** What happened to one query given to {@link ValidatedReportingRunner}. */
public sealed interface ReportingOutcome {

    /** Which check refused a query. */
    enum Layer {
        /** Layer 1, {@code TsqlAllowlistValidator}; the code is an {@code ErrorCode} name. */
        ALLOWLIST_VALIDATOR,
        /** Layer 2, {@link SqlEngineShapeVerifier}; the code is a {@link ShapeFailure} name. */
        ENGINE_SHAPE_VERIFIER
    }

    /** The query passed both checks and ran as {@code sis_query}. */
    record Executed(String sql, List<String> referencedViews, List<ResultColumn> columns, ReportingRows rows)
            implements ReportingOutcome {

        public Executed {
            Objects.requireNonNull(sql, "sql");
            referencedViews = List.copyOf(referencedViews);
            columns = List.copyOf(columns);
            Objects.requireNonNull(rows, "rows");
        }
    }

    /** A check refused the query; it was not run. */
    record Rejected(Layer layer, String code, String reason) implements ReportingOutcome {

        public Rejected {
            Objects.requireNonNull(layer, "layer");
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(reason, "reason");
        }
    }
}
