package org.hydrogen.db.audit;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DataSourceUtils;

/**
 * Runs database work on behalf of a signed-in user, so the audit triggers record who made each change.
 *
 * <p>The audit triggers read the actor from {@code SESSION_CONTEXT(N'sis_actor_user_id')}. Session context
 * belongs to the SQL Server session, and a pooled connection keeps its session when it goes back to the
 * pool: SQL Server JDBC does not reset it between borrows. So whatever sets the actor must also clear it,
 * on the same physical connection, before the connection is returned, or the next borrower's writes are
 * recorded as the previous user's. This class does both:
 *
 * <ol>
 *   <li>borrows a connection (the one bound to the current Spring transaction, if there is one);
 *   <li>sets {@code sis_actor_user_id} with {@code sp_set_session_context}, not read-only, so it can be
 *       cleared;
 *   <li>runs the work on that connection;
 *   <li>in {@code finally}: rolls back a transaction the work left open if the work failed, then sets
 *       {@code sis_actor_user_id} back to {@code NULL};
 *   <li>returns the connection.
 * </ol>
 *
 * <p>If clearing fails, the connection is evicted from a HikariCP pool rather than returned with the actor
 * still in it, and the clearing failure is attached to the work's own exception as suppressed, never in
 * place of it.
 *
 * <p>Inside a Spring-managed transaction the work runs on the transaction's connection, and the actor is
 * cleared as soon as the work returns; triggers fire per statement, so every write made inside the work is
 * already recorded with the actor. Writes made in the same transaction after the work returns have no actor.
 *
 * <p>Nesting: a call made inside another call's work on the same connection (only possible inside one Spring
 * transaction) restores the outer call's actor when it returns, not {@code NULL}; only the outermost call
 * clears it. Outside a transaction a nested call borrows a second connection, so on a small pool it waits.
 */
public final class ActorContextConnection {

    /** The session-context key the audit triggers read. */
    public static final String ACTOR_KEY = "sis_actor_user_id";

    private static final String SET_ACTOR =
            "EXEC sys.sp_set_session_context @key = N'" + ACTOR_KEY + "', @value = ?, @read_only = 0";

    /** Work that returns a value. Runs on the borrowed connection; must not close it. */
    @FunctionalInterface
    public interface ConnectionCallback<T> {
        T doInConnection(Connection connection) throws SQLException;
    }

    /** Work with no result. Runs on the borrowed connection; must not close it. */
    @FunctionalInterface
    public interface ConnectionWork {
        void doInConnection(Connection connection) throws SQLException;
    }

    /** The calls running on this thread, innermost last, so a nested call can restore its outer actor. */
    private static final ThreadLocal<Deque<Frame>> FRAMES = ThreadLocal.withInitial(ArrayDeque::new);

    private record Frame(Connection connection, long actorUserId) {}

    private final DataSource dataSource;

    public ActorContextConnection(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    /** Runs {@code work} with {@code actorUserId} as the audit actor and returns its result. */
    public <T> T callAs(long actorUserId, ConnectionCallback<T> work) throws SQLException {
        if (actorUserId <= 0) {
            throw new IllegalArgumentException("actorUserId must be a positive user id, not " + actorUserId);
        }
        Objects.requireNonNull(work, "work");

        Connection connection = DataSourceUtils.getConnection(dataSource);
        boolean transactional = DataSourceUtils.isConnectionTransactional(connection, dataSource);
        Deque<Frame> frames = FRAMES.get();
        Frame outer = frames.peekLast();
        Long restoreTo = outer != null && outer.connection() == connection ? outer.actorUserId() : null;
        Frame frame = new Frame(connection, actorUserId);
        frames.addLast(frame);
        Throwable workFailure = null;
        try {
            setActor(connection, actorUserId);
            return work.doInConnection(connection);
        } catch (Throwable t) {
            workFailure = t;
            throw t;
        } finally {
            frames.removeLastOccurrence(frame);
            if (frames.isEmpty()) {
                FRAMES.remove();
            }
            SQLException clearFailure = reset(connection, transactional, workFailure, restoreTo);
            if (clearFailure != null && !transactional) {
                evict(connection);
            }
            DataSourceUtils.releaseConnection(connection, dataSource);
            if (clearFailure != null) {
                if (workFailure != null) {
                    workFailure.addSuppressed(clearFailure);
                } else {
                    // The work succeeded but the actor could not be cleared: report that, not success.
                    throw clearFailure;
                }
            }
        }
    }

    /** Runs {@code work} with {@code actorUserId} as the audit actor. */
    public void runAs(long actorUserId, ConnectionWork work) throws SQLException {
        Objects.requireNonNull(work, "work");
        callAs(actorUserId, connection -> {
            work.doInConnection(connection);
            return null;
        });
    }

    private static void setActor(Connection connection, Long actorUserId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SET_ACTOR)) {
            if (actorUserId == null) {
                statement.setNull(1, Types.BIGINT);
            } else {
                statement.setLong(1, actorUserId);
            }
            statement.execute();
        }
    }

    /**
     * Rolls back a transaction failed work left open (outside Spring transactions), then clears the actor
     * (or, for a nested call, puts back the outer call's actor).
     * Returns the failure to clear, or null when the session no longer names an actor.
     */
    private static SQLException reset(
            Connection connection, boolean transactional, Throwable workFailure, Long restoreTo) {
        try {
            if (workFailure != null && !transactional && !connection.getAutoCommit()) {
                rollbackQuietly(connection, workFailure);
                connection.setAutoCommit(true);
            }
            setActor(connection, restoreTo);
            return null;
        } catch (SQLException e) {
            return e;
        } catch (RuntimeException e) {
            return new SQLException("Could not clear " + ACTOR_KEY, e);
        }
    }

    private static void rollbackQuietly(Connection connection, Throwable failure) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    /** Takes a connection whose session may still name an actor out of the pool for good. */
    private void evict(Connection connection) {
        try {
            if (dataSource.isWrapperFor(HikariDataSource.class)) {
                dataSource.unwrap(HikariDataSource.class).evictConnection(connection);
                return;
            }
            // Not a Hikari pool: abort the physical connection so it cannot be handed out again.
            connection.abort(Runnable::run);
        } catch (SQLException ignored) {
            // Nothing more can be done; releasing it below at worst returns a closed connection.
        }
    }
}
