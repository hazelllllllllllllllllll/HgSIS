package org.hydrogen.domain.grading.gradebook;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Package-private JDBC, transaction, {@link ActorContextConnection}, and deadlock-retry helpers for gradebook
 * services so every write sets {@code SESSION_CONTEXT(N'sis_actor_user_id')} for V009's {@code record_changes}
 * triggers.
 */
final class GradebookDb {

    static final int DEADLOCK_ERROR = 1205;
    static final int MAX_ATTEMPTS = 3;

    @FunctionalInterface
    interface ConnectionFunction<T> {
        T apply(Connection connection) throws SQLException;
    }

    private GradebookDb() {}

    static Object nullable(Object value, int sqlType) {
        return value == null ? new SqlParameterValue(sqlType, null) : value;
    }

    static Object text(String value) {
        return nullable(value, Types.NVARCHAR);
    }

    static Object date(LocalDate value) {
        return nullable(value == null ? null : Date.valueOf(value), Types.DATE);
    }

    static Object decimal(BigDecimal value) {
        return nullable(value, Types.DECIMAL);
    }

    static Object bigint(Long value) {
        return nullable(value, Types.BIGINT);
    }

    static String clean(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    static long insertId(JdbcClient jdbc, String insertSql, Object... params) {
        return jdbc.sql(insertSql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .params(params)
                .query(Long.class)
                .single();
    }

    /**
     * Executes {@code work} inside a SQL Server transaction with {@code actor} bound into
     * {@code SESSION_CONTEXT(N'sis_actor_user_id')} through {@link ActorContextConnection}.
     */
    static <T> T auditedInTransaction(DataSource ds, Long actor, ConnectionFunction<T> work) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(work, "work");
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return withDeadlockRetry(() -> new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> auditedInTransaction(ds, actor, work)));
        }
        if (actor != null) {
            try {
                return new ActorContextConnection(ds).callAs(actor, work::apply);
            } catch (SQLException e) {
                throw new UncategorizedSQLException("Executing audited gradebook operation", null, e);
            }
        }
        Connection connection = DataSourceUtils.getConnection(ds);
        try {
            return work.apply(connection);
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Executing gradebook operation", null, e);
        } finally {
            DataSourceUtils.releaseConnection(connection, ds);
        }
    }

    static <T> T withDeadlockRetry(Supplier<T> attempt) {
        for (int tried = 1; ; tried++) {
            try {
                return attempt.get();
            } catch (RuntimeException e) {
                if (tried >= MAX_ATTEMPTS || !isDeadlock(e)) {
                    throw e;
                }
                long millis = ThreadLocalRandom.current().nextLong(20L, 120L) * tried;
                try {
                    Thread.sleep(millis);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while retrying gradebook transaction", interrupted);
                }
            }
        }
    }

    /** SQL Server unique-constraint / unique-index violations (2627 and 2601). */
    static boolean isUniqueViolation(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SQLException sql) {
                for (SQLException s = sql; s != null; s = s.getNextException()) {
                    if (s.getErrorCode() == 2627 || s.getErrorCode() == 2601) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isDeadlock(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SQLException sql) {
                for (SQLException s = sql; s != null; s = s.getNextException()) {
                    if (s.getErrorCode() == DEADLOCK_ERROR) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
