package org.hydrogen.reporting.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.reporting.tsql.ValidationResult;

/**
 * Layer 2 of the reporting SQL boundary: asks SQL Server itself what a query the allowlist validator
 * accepted would return, without running it, through {@code sys.dm_exec_describe_first_result_set}.
 *
 * <p>The validator's grammar is ours, not SQL Server's, so the two could read the same text
 * differently (a parser differential). The describe call runs as {@code sis_query}, through the same
 * {@link ReportingQueryExecutor} the query will, so it also fails for anything {@code sis_query} may not
 * read. The query is refused when:
 *
 * <ul>
 *   <li>any row carries an {@code error_number} ({@link ShapeFailure#ENGINE_ERROR});
 *   <li>there are no rows, or only hidden ones: no result set ({@link ShapeFailure#NO_RESULT_SET});
 *   <li>the validator could count the SELECT list (no {@code *}) and the engine reports a different
 *       number of visible columns ({@link ShapeFailure#PARSER_DIFFERENTIAL});
 *   <li>the describe call itself fails ({@link ShapeFailure#VERIFIER_UNAVAILABLE}): fail closed.
 * </ul>
 */
public final class SqlEngineShapeVerifier {

    /** The validated SQL is bound as the one parameter, never spliced into this text. */
    public static final String DESCRIBE_FIRST_RESULT_SET =
            "SELECT name, system_type_name, is_hidden, error_number, error_message "
                    + "FROM sys.dm_exec_describe_first_result_set(?, NULL, 0)";

    private final ReportingQueryExecutor executor;

    public SqlEngineShapeVerifier(ReportingQueryExecutor executor) {
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    /**
     * @throws IllegalArgumentException if {@code validated} is a rejection: only SQL the validator
     *     accepted is ever sent to SQL Server, even to be described
     */
    public ShapeVerification verify(ValidationResult validated) {
        Objects.requireNonNull(validated, "validated");
        if (!validated.valid()) {
            throw new IllegalArgumentException("Only SQL the allowlist validator accepted may be verified, but it "
                    + "rejected this query (" + validated.errorCode() + ")");
        }

        ReportingRows described;
        try {
            described = executor.query(DESCRIBE_FIRST_RESULT_SET, List.of(validated.sql()));
        } catch (RuntimeException e) {
            return ShapeVerification.failed(ShapeFailure.VERIFIER_UNAVAILABLE,
                    "SQL Server could not check the query: " + e.getMessage());
        }
        if (described == null || described.rows() == null) {
            return ShapeVerification.failed(ShapeFailure.VERIFIER_UNAVAILABLE,
                    "SQL Server describe executor returned no result.");
        }

        List<ResultColumn> visible = new ArrayList<>();
        for (Map<String, Object> row : described.rows()) {
            Object errorNumber = row.get("error_number");
            if (errorNumber != null) {
                return ShapeVerification.failed(ShapeFailure.ENGINE_ERROR,
                        "SQL Server rejected the query (error " + errorNumber + "): " + row.get("error_message"));
            }
            if (!isTrue(row.get("is_hidden"))) {
                visible.add(new ResultColumn(
                        Objects.toString(row.get("name"), null), Objects.toString(row.get("system_type_name"), null)));
            }
        }
        if (visible.isEmpty()) {
            return ShapeVerification.failed(ShapeFailure.NO_RESULT_SET, "SQL Server says the query returns no columns.");
        }
        if (validated.projectedColumnCount().isPresent()
                && validated.projectedColumnCount().getAsInt() != visible.size()) {
            return ShapeVerification.failed(ShapeFailure.PARSER_DIFFERENTIAL, "The query's SELECT list has "
                    + validated.projectedColumnCount().getAsInt() + " columns but SQL Server says it returns "
                    + visible.size() + ".");
        }
        return ShapeVerification.passed(visible);
    }

    /** {@code is_hidden} is a {@code bit}: drivers return Boolean, or a number for some configurations. */
    private static boolean isTrue(Object bit) {
        if (bit instanceof Boolean b) {
            return b;
        }
        if (bit instanceof Number n) {
            return n.intValue() != 0;
        }
        return bit != null && "true".equalsIgnoreCase(bit.toString().strip());
    }
}
