package org.hydrogen.reporting.engine;

import java.util.List;
import java.util.Objects;
import org.hydrogen.reporting.tsql.TsqlAllowlistValidator;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.hydrogen.reporting.tsql.ValidationResult;

/**
 * Runs SQL Hydrogen did not write only after both checks pass: the allowlist validator (layer 1),
 * then SQL Server's own description of the query (layer 2). Either refusal returns
 * {@link ReportingOutcome.Rejected} and nothing runs; a validator refusal never reaches SQL Server at
 * all. The query that runs is the validator's normalized SQL, through the same {@code sis_query}
 * executor as the describe call (layer 3: {@code sis_query}'s grants and the reporting views).
 */
public final class ValidatedReportingRunner {

    private final TsqlAllowlistValidator validator;
    private final SqlEngineShapeVerifier verifier;
    private final ReportingQueryExecutor executor;

    public ValidatedReportingRunner(
            TsqlAllowlistValidator validator, SqlEngineShapeVerifier verifier, ReportingQueryExecutor executor) {
        this.validator = Objects.requireNonNull(validator, "validator");
        this.verifier = Objects.requireNonNull(verifier, "verifier");
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    /** A runner whose describe call and query both go through {@code executor}. */
    public static ValidatedReportingRunner over(ReportingQueryExecutor executor) {
        return new ValidatedReportingRunner(new TsqlAllowlistValidator(), new SqlEngineShapeVerifier(executor), executor);
    }

    /**
     * @throws RuntimeException from the executor if the verified query then fails to run
     */
    public ReportingOutcome run(String sql, ValidationPolicy policy) {
        ValidationResult validated = validator.validate(sql, policy);
        if (!validated.valid()) {
            return new ReportingOutcome.Rejected(
                    ReportingOutcome.Layer.ALLOWLIST_VALIDATOR, validated.errorCode().name(), validated.reason());
        }
        ShapeVerification shape = verifier.verify(validated);
        if (!shape.ok()) {
            return new ReportingOutcome.Rejected(
                    ReportingOutcome.Layer.ENGINE_SHAPE_VERIFIER, shape.failure().name(), shape.reason());
        }
        ReportingRows rows = executor.query(validated.sql(), List.of());
        return new ReportingOutcome.Executed(validated.sql(), validated.referencedViews(), shape.columns(), rows);
    }
}
