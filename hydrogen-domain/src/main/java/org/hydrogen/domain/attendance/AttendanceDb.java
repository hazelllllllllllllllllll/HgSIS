package org.hydrogen.domain.attendance;

import java.sql.Connection;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Package-private JDBC, transaction, audit-actor, and JSON helpers for attendance services. */
final class AttendanceDb {

    static final JsonMapper JSON = JsonMapper.builder().build();

    @FunctionalInterface
    interface ConnectionFunction<T> {
        T apply(Connection connection) throws SQLException;
    }

    private AttendanceDb() {}

    static Object nullable(Object value, int sqlType) {
        return value == null ? new SqlParameterValue(sqlType, null) : value;
    }

    static Object text(String value) {
        return nullable(value, Types.NVARCHAR);
    }

    static Object date(LocalDate value) {
        return nullable(value == null ? null : Date.valueOf(value), Types.DATE);
    }

    static Object integer(Integer value) {
        return nullable(value, Types.INTEGER);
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
     * Executes {@code work} inside a single SQL Server transaction with {@code actor} set in
     * {@code SESSION_CONTEXT(N'sis_actor_user_id')} via {@link ActorContextConnection} when {@code actor != null}.
     */
    static <T> T auditedInTransaction(DataSource ds, Long actor, ConnectionFunction<T> work) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> auditedInTransaction(ds, actor, work));
        }
        if (actor != null) {
            try {
                return new ActorContextConnection(ds).callAs(actor, work::apply);
            } catch (SQLException e) {
                throw new UncategorizedSQLException("Executing audited attendance operation", null, e);
            }
        }
        Connection connection = DataSourceUtils.getConnection(ds);
        try {
            return work.apply(connection);
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Executing attendance operation", null, e);
        } finally {
            DataSourceUtils.releaseConnection(connection, ds);
        }
    }
}
