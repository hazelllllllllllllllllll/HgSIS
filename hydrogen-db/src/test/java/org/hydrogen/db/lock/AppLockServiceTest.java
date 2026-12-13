package org.hydrogen.db.lock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.hydrogen.db.lock.AppLockService.LockNotAcquiredException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * Runs against a real SQL Server 2022 container, through a HikariCP pool: a pooled connection stays
 * open after the transaction, so a lock owned by the session instead of the transaction would still be
 * held and these tests would see it.
 */
@Testcontainers
class AppLockServiceTest {

    private static final String DB = "applock_db";

    @Container
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest");

    private static HikariDataSource pool;

    private final AppLockService locks = new AppLockService();

    @BeforeAll
    static void createDatabaseAndPool() throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                        SQL_SERVER.getJdbcUrl(), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                Statement sql = connection.createStatement()) {
            sql.execute("CREATE DATABASE " + DB);
        }
        execute("CREATE TABLE dbo.lock_notes (note NVARCHAR(100) NOT NULL)");
        pool = pool(4);
    }

    @AfterAll
    static void closePool() {
        if (pool != null) {
            pool.close();
        }
    }

    @Test
    void twoVirtualThreadsCompetingForTheSameKeySerialize() throws Exception {
        String key = "serialize";
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger mostInside = new AtomicInteger();
        CountDownLatch holderInside = new CountDownLatch(1);
        CountDownLatch holderMayLeave = new CountDownLatch(1);

        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> holder = threads.submit(() -> locks.withTransactionLock(pool, key, 30, jdbc -> {
                mostInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
                events.add("holder in");
                holderInside.countDown();
                await(holderMayLeave);
                events.add("holder out");
                inside.decrementAndGet();
                return "holder";
            }));
            assertThat(holderInside.await(30, TimeUnit.SECONDS)).isTrue();

            Future<String> waiter = threads.submit(() -> locks.withTransactionLock(pool, key, 30, jdbc -> {
                mostInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
                events.add("waiter in");
                events.add("waiter out");
                inside.decrementAndGet();
                return "waiter";
            }));

            // The waiter is now blocked inside SQL Server, waiting for the lock, and has not run.
            awaitApplicationLocks("WAIT", 1);
            assertThat(events).containsExactly("holder in");

            holderMayLeave.countDown();
            assertThat(holder.get(30, TimeUnit.SECONDS)).isEqualTo("holder");
            assertThat(waiter.get(30, TimeUnit.SECONDS)).isEqualTo("waiter");
        }

        assertThat(events).containsExactly("holder in", "holder out", "waiter in", "waiter out");
        assertThat(mostInside).hasValue(1);
        assertThat(applicationLocks()).isZero();
    }

    @Test
    void manyVirtualThreadsOnOneKeyNeverOverlap() throws Exception {
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger mostInside = new AtomicInteger();
        AtomicInteger ran = new AtomicInteger();

        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Integer>> all = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                all.add(threads.submit(() -> locks.withTransactionLock(pool, "many", 60, jdbc -> {
                    mostInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
                    jdbc.sql("WAITFOR DELAY '00:00:00.050'").update();
                    inside.decrementAndGet();
                    return ran.incrementAndGet();
                })));
            }
            for (Future<Integer> one : all) {
                one.get(60, TimeUnit.SECONDS);
            }
        }

        assertThat(ran).hasValue(8);
        assertThat(mostInside).hasValue(1);
    }

    @Test
    void differentKeysDoNotBlockEachOther() {
        String nested = locks.withTransactionLock(pool, "key-one", 5, outer ->
                // A second connection takes a different key while the first is still held.
                inNewThread(() -> locks.withTransactionLock(pool, "key-two", 0, inner -> "both held")));

        assertThat(nested).isEqualTo("both held");
    }

    @Test
    void givesUpAfterTheTimeoutWithoutRunningTheWork() {
        AtomicBoolean ran = new AtomicBoolean();

        locks.withTransactionLock(pool, "contended", 5, holder -> {
            long started = System.nanoTime();
            assertThatThrownBy(() -> inNewThread(() -> locks.withTransactionLock(pool, "contended", 1, waiter -> {
                        ran.set(true);
                        return null;
                    })))
                    .isInstanceOf(LockNotAcquiredException.class)
                    .hasMessageContaining("contended")
                    .satisfies(failure -> assertThat(((LockNotAcquiredException) failure).returnCode()).isEqualTo(-1));
            long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            // The timeout is in seconds: one second, not one millisecond.
            assertThat(waitedMs).isBetween(900L, 4_000L);
            return null;
        });

        assertThat(ran).isFalse();
        assertThat(applicationLocks()).isZero();
    }

    @Test
    void aZeroTimeoutFailsAtOnceWhenTheLockIsHeld() {
        locks.withTransactionLock(pool, "no-wait", 5, holder -> {
            assertThatThrownBy(() -> inNewThread(() -> locks.withTransactionLock(pool, "no-wait", 0, w -> "ran")))
                    .isInstanceOf(LockNotAcquiredException.class);
            return null;
        });
    }

    @Test
    void workRunsInsideTheLockedTransactionOnTheSameConnection() {
        String seen = locks.withTransactionLock(pool, "inside", 5, jdbc -> jdbc.sql(
                        "SELECT CONCAT(@@TRANCOUNT, ' ', APPLOCK_MODE('public', N'inside', 'Transaction'))")
                .query(String.class)
                .single());

        assertThat(seen).isEqualTo("1 Exclusive");
    }

    @Test
    void lockIsReleasedOnCommitAndTheWorkIsKept() throws SQLException {
        try (HikariDataSource single = pool(1)) {
            int spid = locks.withTransactionLock(single, "commit", 5, jdbc -> {
                jdbc.sql("INSERT INTO dbo.lock_notes (note) VALUES (N'committed')").update();
                assertThat(applicationLocks()).isEqualTo(1);
                return jdbc.sql("SELECT @@SPID").query(Integer.class).single();
            });

            assertThat(applicationLocks()).isZero();
            assertThat(scalar("SELECT COUNT(*) FROM dbo.lock_notes WHERE note = N'committed'")).isEqualTo(1);
            // The session that held the lock is still open in the pool, and it holds nothing.
            try (Connection pooled = single.getConnection();
                    Statement sql = pooled.createStatement();
                    ResultSet row = sql.executeQuery(
                            "SELECT @@SPID, APPLOCK_MODE('public', N'commit', 'Session'), @@TRANCOUNT")) {
                row.next();
                assertThat(row.getInt(1)).isEqualTo(spid);
                assertThat(row.getString(2)).isEqualTo("NoLock");
                assertThat(row.getInt(3)).isZero();
            }
            // Anyone else can take it at once, even as a session lock.
            assertThat(sessionLockReturnCode("commit")).isZero();
        }
    }

    @Test
    void lockIsReleasedOnRollbackAndTheWorkIsUndone() throws SQLException {
        try (HikariDataSource single = pool(1)) {
            assertThatThrownBy(() -> locks.withTransactionLock(single, "rollback", 5, jdbc -> {
                        jdbc.sql("INSERT INTO dbo.lock_notes (note) VALUES (N'rolled back')").update();
                        throw new IllegalStateException("work failed");
                    }))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("work failed");

            assertThat(applicationLocks()).isZero();
            assertThat(scalar("SELECT COUNT(*) FROM dbo.lock_notes WHERE note = N'rolled back'")).isEqualTo(0);
            assertThat(sessionLockReturnCode("rollback")).isZero();
            // The one pooled connection is usable and can take the same lock again.
            assertThat(locks.<String>withTransactionLock(single, "rollback", 0, jdbc -> "again")).isEqualTo("again");
        }
    }

    @Test
    void rejectsKeysSqlServerWouldTruncateAndOtherBadArguments() {
        assertThatThrownBy(() -> locks.withTransactionLock(pool, "k".repeat(256), 1, jdbc -> null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> locks.withTransactionLock(pool, " ", 1, jdbc -> null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> locks.withTransactionLock(pool, null, 1, jdbc -> null))
                .isInstanceOf(NullPointerException.class);
        // SQL Server reads a negative timeout as "wait for ever".
        assertThatThrownBy(() -> locks.withTransactionLock(pool, "key", -1, jdbc -> null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> locks.withTransactionLock(null, "key", 1, jdbc -> null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> locks.withTransactionLock(pool, "key", 1, null))
                .isInstanceOf(NullPointerException.class);

        assertThat(locks.<String>withTransactionLock(pool, "k".repeat(255), 1, jdbc -> "longest key")).isEqualTo("longest key");
    }

    // ---- helpers ----

    /** Runs {@code work} on another thread, so it gets its own connection and transaction. */
    private static <T> T inNewThread(java.util.concurrent.Callable<T> work) {
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            return threads.submit(work).get(30, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new AssertionError(e.getCause());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    /** Application locks held or waited for in the test database, by anyone. */
    private static int applicationLocks() {
        return applicationLocks(null);
    }

    private static int applicationLocks(String status) {
        try {
            return ((Number) scalar("SELECT COUNT(*) FROM sys.dm_tran_locks WHERE resource_type = 'APPLICATION' "
                    + "AND resource_database_id = DB_ID()"
                    + (status == null ? "" : " AND request_status = '" + status + "'"))).intValue();
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private static void awaitApplicationLocks(String status, int expected) throws InterruptedException {
        for (int attempt = 0; attempt < 300 && applicationLocks(status) != expected; attempt++) {
            Thread.sleep(50);
        }
        assertThat(applicationLocks(status)).as(status + " application locks").isEqualTo(expected);
    }

    /** What sp_getapplock returns to a brand-new connection asking for a session lock without waiting. */
    private static int sessionLockReturnCode(String key) throws SQLException {
        return ((Number) scalar("DECLARE @rc INT; EXEC @rc = sys.sp_getapplock @Resource = N'" + key
                + "', @LockMode = 'Exclusive', @LockOwner = 'Session', @LockTimeout = 0; SELECT @rc")).intValue();
    }

    private static Object scalar(String sql) throws SQLException {
        try (Connection connection = connect();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(sql)) {
            assertThat(rows.next()).isTrue();
            return rows.getObject(1);
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection connection = connect();
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(jdbcUrl(), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
    }

    private static HikariDataSource pool(int size) {
        HikariDataSource created = new HikariDataSource();
        created.setJdbcUrl(jdbcUrl());
        created.setUsername(SQL_SERVER.getUsername());
        created.setPassword(SQL_SERVER.getPassword());
        created.setMaximumPoolSize(size);
        return created;
    }

    private static String jdbcUrl() {
        return "jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + DB + ";encrypt=true;trustServerCertificate=true";
    }
}
