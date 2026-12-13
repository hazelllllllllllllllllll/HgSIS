package org.hydrogen.reporting.engine;

import java.util.List;

/**
 * Runs SQL as the district's restricted {@code sis_query} user, scoped to one signed-in user, and
 * returns its first result set. The only way {@code hydrogen-reporting} reaches SQL Server.
 *
 * <p>An implementation must give {@code sis_query}'s guarantees: a dedicated connection that is never
 * pooled, {@code sis_user_id} set read-only in the session context, {@code EXECUTE AS USER =
 * 'sis_query' WITH NO REVERT}, a query timeout, {@code OPTION (MAXDOP 1)}, and the connection closed
 * when the call ends. {@code org.hydrogen.db.query.SisQueryRunner} does all of that; an adapter over it
 * (bound to one tenant, user and timeout) is the production implementation.
 *
 * <p>{@code parameters} bind to {@code ?} placeholders in order, as JDBC parameters, never spliced into
 * the SQL text.
 *
 * @throws RuntimeException if SQL Server refuses or cancels the query
 */
@FunctionalInterface
public interface ReportingQueryExecutor {

    ReportingRows query(String sql, List<Object> parameters);
}
