package org.hydrogen.reporting.engine;

/** Why {@link SqlEngineShapeVerifier} refused a query the allowlist validator had accepted. */
public enum ShapeFailure {
    /**
     * SQL Server could not describe the query: an unknown object, a permission {@code sis_query} lacks,
     * a syntax the engine reads differently, or a batch whose first result set it cannot determine.
     */
    ENGINE_ERROR,
    /** SQL Server says the query returns no visible columns, so it is not the SELECT it looked like. */
    NO_RESULT_SET,
    /** SQL Server's column count differs from the SELECT list the validator parsed. */
    PARSER_DIFFERENTIAL,
    /** The describe call itself failed (connection, timeout); the query is refused rather than run unchecked. */
    VERIFIER_UNAVAILABLE
}
