package org.hydrogen.db.lock;

import java.util.Objects;
import java.util.function.Function;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs work while holding a named, exclusive SQL Server application lock, so that only one caller at a
 * time, across every server process using that database, does the thing the name stands for.
 *
 * <p>The lock is owned by a transaction, never by the session. SQL Server releases it when that
 * transaction commits or rolls back, so it cannot outlive the work, and a pooled connection can never
 * go back to its pool still holding it.
 */
public final class AppLockService {

    /** sp_getapplock stores the name as NVARCHAR(255). */
    static final int MAX_RESOURCE_KEY_LENGTH = 255;

    // 0 and 1 mean the lock was granted; a negative code means it was not, and no error is raised.
    //
    // The first statement is there to open the transaction. The JDBC driver turns auto-commit off with
    // SET IMPLICIT_TRANSACTIONS ON, and under that setting a transaction begins only at the first
    // statement that reads or writes a table. EXEC is not one, so without the read sp_getapplock would
    // find no transaction to own the lock and return -999. An explicit BEGIN TRANSACTION would be
    // worse: it nests, and the driver's single COMMIT would then leave a transaction open.
    private static final String GET_APP_LOCK = "SET NOCOUNT ON; DECLARE @rc INT; "
            + "IF @@TRANCOUNT = 0 SELECT TOP (1) @rc = 0 FROM sys.objects; "
            + "EXEC @rc = sys.sp_getapplock @Resource = ?, @LockMode = 'Exclusive', "
            + "@LockOwner = 'Transaction', @LockTimeout = ?; "
            + "SELECT @rc";

    private record LockOutcome<T>(boolean acquired, int returnCode, T value) {}

    /**
     * Opens a transaction on {@code ds}, takes the lock named {@code resourceKey} in it, runs
     * {@code work}, and commits. If the lock cannot be had, or {@code work} throws, the transaction is
     * rolled back. Either way the lock is released when the transaction ends.
     *
     * <p>{@code work} gets a {@link JdbcClient} on the connection that holds the lock, so what it writes
     * commits or rolls back with the lock. Lock names are per database and compared exactly.
     *
     * <p>If the calling thread already has a Spring transaction open on {@code ds}, the lock joins it
     * and is held until that outer transaction ends.
     *
     * @param resourceKey the lock's name: not blank, at most 255 characters
     * @param timeoutSeconds how long to wait for the lock; 0 means do not wait
     * @throws LockNotAcquiredException if the lock was not granted in time; {@code work} did not run
     */
    public <T> T withTransactionLock(DataSource ds, String resourceKey, int timeoutSeconds, Function<JdbcClient, T> work) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(resourceKey, "resourceKey");
        Objects.requireNonNull(work, "work");
        if (resourceKey.isBlank()) {
            throw new IllegalArgumentException("resourceKey is blank");
        }
        if (resourceKey.length() > MAX_RESOURCE_KEY_LENGTH) {
            throw new IllegalArgumentException("resourceKey is " + resourceKey.length() + " characters; SQL Server "
                    + "keeps only the first " + MAX_RESOURCE_KEY_LENGTH + ", so two long keys could be the same lock");
        }
        // A negative @LockTimeout means wait for ever.
        if (timeoutSeconds < 0 || timeoutSeconds > Integer.MAX_VALUE / 1000) {
            throw new IllegalArgumentException(
                    "timeoutSeconds must be between 0 and " + Integer.MAX_VALUE / 1000 + ", but was " + timeoutSeconds);
        }
        int timeoutMillis = timeoutSeconds * 1000;

        // Both are built on the same DataSource object, so the client's statements run on the
        // transaction's connection. Throw LockNotAcquiredException outside execute() so a caught
        // try-lock timeout does not poison a joined outer transaction as rollback-only.
        TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(ds));
        JdbcClient jdbc = JdbcClient.create(ds);
        LockOutcome<T> outcome = transaction.execute(status -> {
            int returnCode = jdbc.sql(GET_APP_LOCK)
                    .param(resourceKey)
                    .param(timeoutMillis)
                    .query(Integer.class)
                    .single();
            if (returnCode < 0) {
                return new LockOutcome<>(false, returnCode, null);
            }
            return new LockOutcome<>(true, returnCode, work.apply(jdbc));
        });
        if (outcome == null || !outcome.acquired()) {
            throw new LockNotAcquiredException(resourceKey, timeoutSeconds, outcome == null ? -999 : outcome.returnCode());
        }
        return outcome.value();
    }

    /** The lock was not granted, so the work did not run. */
    public static final class LockNotAcquiredException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final int returnCode;

        LockNotAcquiredException(String resourceKey, int timeoutSeconds, int returnCode) {
            super(returnCode == -1
                    ? "Timed out after " + timeoutSeconds + "s waiting for application lock '" + resourceKey + "'"
                    : "Could not take application lock '" + resourceKey + "' (sp_getapplock returned "
                            + returnCode + ")");
            this.returnCode = returnCode;
        }

        /** What sp_getapplock returned: -1 timed out, -2 cancelled, -3 deadlock victim, -999 other. */
        public int returnCode() {
            return returnCode;
        }
    }
}
