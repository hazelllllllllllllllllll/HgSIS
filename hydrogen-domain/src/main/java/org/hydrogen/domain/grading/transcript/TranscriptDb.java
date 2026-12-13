package org.hydrogen.domain.grading.transcript;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Package-internal JDBC, transaction, {@link AppLockService}, and {@link ActorContextConnection}
 * helpers for transcript domain services.
 */
final class TranscriptDb {

    static final int DEFAULT_LOCK_TIMEOUT_SECONDS = 10;

    private TranscriptDb() {}

    static String studentLockKey(long studentId) {
        return "transcript:student:" + studentId;
    }

    static Object nullable(Object value, int sqlType) {
        return value == null ? new SqlParameterValue(sqlType, null) : value;
    }

    static Object text(String value) {
        return nullable(value, Types.NVARCHAR);
    }

    static Object bigint(Long value) {
        return nullable(value, Types.BIGINT);
    }

    static Object decimal(BigDecimal value) {
        return nullable(value, Types.DECIMAL);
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
     * Acquires an exclusive transaction-scoped application lock for {@code studentId}, binds
     * {@code sis_actor_user_id} via {@link ActorContextConnection}, and executes {@code work}
     * inside that single transaction.
     */
    static <T> T withStudentLockAudited(
            AppLockService appLock,
            DataSource ds,
            long studentId,
            long actorUserId,
            Function<JdbcClient, T> work) {
        Objects.requireNonNull(appLock, "appLock");
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(work, "work");
        return appLock.withTransactionLock(
                ds,
                studentLockKey(studentId),
                DEFAULT_LOCK_TIMEOUT_SECONDS,
                jdbc -> audited(ds, actorUserId, () -> work.apply(jdbc)));
    }

    static <T> T audited(DataSource ds, long actorUserId, Supplier<T> work) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(work, "work");
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> audited(ds, actorUserId, work));
        }
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, connection -> work.get());
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Setting the audit actor", null, e);
        }
    }
}
