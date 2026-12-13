package org.hydrogen.domain.attendance;

import java.sql.Connection;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Package-private JDBC, transaction, audit-actor, lock, retry and JSON helpers for attendance services. */
final class AttendanceDb {

    static final JsonMapper JSON = JsonMapper.builder().build();

    /** SQL Server's "chosen as deadlock victim" error. */
    static final int DEADLOCK_ERROR = 1205;
    /** Raised by {@link #LOCK_STUDENT_DAYS} when an attendance-day lock is refused (timeout or deadlock victim). */
    static final int LOCK_REFUSED_ERROR = 51205;
    static final int MAX_ATTEMPTS = 3;
    static final int LOCK_TIMEOUT_SECONDS = 15;

    /**
     * Takes the exclusive, transaction-owned attendance-day application lock for each student in a JSON id array,
     * in ascending student-id order, on {@code @lock_date}. The resource name is the one
     * {@link #lockKey(long, LocalDate)} builds, so it is the same lock {@link AppLockService} takes for a single
     * student. Two parameters: the JSON id array and the date. Prepended to a batch so taking N locks costs no extra
     * round trip.
     *
     * <p>The first statement opens the transaction under the driver's implicit-transaction mode, as
     * {@link AppLockService} does: {@code sp_getapplock} needs one to own the lock.
     */
    static final String LOCK_STUDENT_DAYS = """
            DECLARE @lock_ids NVARCHAR(MAX) = ?, @lock_date DATE = ?, @lock_sid BIGINT, @lock_rc INT,
                    @lock_key NVARCHAR(255);
            IF @@TRANCOUNT = 0 SELECT TOP (1) @lock_rc = 0 FROM sys.objects;
            DECLARE lock_cursor CURSOR LOCAL FAST_FORWARD FOR
                SELECT DISTINCT CAST([value] AS BIGINT) AS sid FROM OPENJSON(@lock_ids) ORDER BY sid;
            OPEN lock_cursor;
            FETCH NEXT FROM lock_cursor INTO @lock_sid;
            WHILE @@FETCH_STATUS = 0
            BEGIN
                SET @lock_key = CONCAT(N'attendance-day:', @lock_sid, N':', CONVERT(NCHAR(10), @lock_date, 23));
                EXEC @lock_rc = sys.sp_getapplock @Resource = @lock_key, @LockMode = 'Exclusive',
                     @LockOwner = 'Transaction', @LockTimeout = 15000;
                IF @lock_rc < 0
                BEGIN
                    CLOSE lock_cursor;
                    DEALLOCATE lock_cursor;
                    THROW 51205, N'Could not take an attendance-day lock; try again.', 1;
                END;
                FETCH NEXT FROM lock_cursor INTO @lock_sid;
            END;
            CLOSE lock_cursor;
            DEALLOCATE lock_cursor;
            """;

    private static final AppLockService LOCKS = new AppLockService();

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

    /** The attendance-day lock name for one student on one date: {@code attendance-day:<studentId>:<yyyy-mm-dd>}. */
    static String lockKey(long studentId, LocalDate date) {
        return "attendance-day:" + studentId + ":" + date;
    }

    /** Distinct positive ids in ascending order, as a JSON array. */
    static String sortedIdsJson(Collection<Long> ids) {
        TreeSet<Long> sorted = new TreeSet<>();
        for (Long id : ids) {
            if (id != null && id > 0) {
                sorted.add(id);
            }
        }
        return JSON.writeValueAsString(List.copyOf(sorted));
    }

    /**
     * Takes the attendance-day lock for one student and date through {@link AppLockService}, joining the transaction
     * already open on {@code ds}. Held until that transaction ends. Callers locking several students must call this
     * in ascending (student id, date) order.
     */
    static void lockStudentDay(DataSource ds, long studentId, LocalDate date) {
        LOCKS.withTransactionLock(ds, lockKey(studentId, date), LOCK_TIMEOUT_SECONDS, jdbc -> null);
    }

    /**
     * Executes {@code work} inside a single SQL Server transaction with {@code actor} set in
     * {@code SESSION_CONTEXT(N'sis_actor_user_id')} via {@link ActorContextConnection} when {@code actor != null}.
     *
     * <p>When no transaction is open yet, the whole transaction is retried up to {@value #MAX_ATTEMPTS} times, with
     * jitter, if SQL Server picks it as a deadlock victim (error 1205) or an attendance-day lock is refused. Inside an
     * outer transaction nothing is retried: the outer caller owns the retry.
     */
    static <T> T auditedInTransaction(DataSource ds, Long actor, ConnectionFunction<T> work) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return withDeadlockRetry(() -> new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> auditedInTransaction(ds, actor, work)));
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

    /** Runs {@code attempt}, retrying a deadlock victim or refused attendance-day lock up to three attempts in all. */
    static <T> T withDeadlockRetry(Supplier<T> attempt) {
        Objects.requireNonNull(attempt, "attempt");
        for (int tried = 1; ; tried++) {
            try {
                return attempt.get();
            } catch (RuntimeException e) {
                if (tried >= MAX_ATTEMPTS || !isRetryable(e)) {
                    throw e;
                }
                sleepJitter(tried);
            }
        }
    }

    /** Whether {@code failure} (or any cause) is a deadlock victim or a refused attendance-day lock. */
    static boolean isRetryable(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SQLException sql) {
                for (SQLException s = sql; s != null; s = s.getNextException()) {
                    if (s.getErrorCode() == DEADLOCK_ERROR || s.getErrorCode() == LOCK_REFUSED_ERROR) {
                        return true;
                    }
                }
            }
            // -1 timed out, -3 deadlock victim: both are worth another bounded attempt, like the batch paths' 51205.
            if (t instanceof AppLockService.LockNotAcquiredException refused
                    && (refused.returnCode() == -1 || refused.returnCode() == -3)) {
                return true;
            }
        }
        return false;
    }

    private static void sleepJitter(int tried) {
        long millis = ThreadLocalRandom.current().nextLong(20L, 120L) * tried;
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting to retry an attendance transaction", e);
        }
    }
}
