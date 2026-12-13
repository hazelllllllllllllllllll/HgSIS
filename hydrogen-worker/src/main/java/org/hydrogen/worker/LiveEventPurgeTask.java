package org.hydrogen.worker;

import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.FixedDelay;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import org.hydrogen.db.ops.OpsDataSourceProvider;

/**
 * Deletes old rows from {@code dbo.live_events} in the ops database.
 *
 * <p>Live events exist only so that every node can relay a server-sent event published on another node; a
 * stream reads rows newer than the last id it sent, so an event is useless after a few seconds. Rows older
 * than the retention (10 minutes by default, long enough for a reconnecting browser) are deleted in batches,
 * so one purge never holds a long lock on a table that attendance traffic writes to.
 *
 * <p>The cutoff is computed on the database clock, the same clock that stamps {@code created_at}. The ops
 * pool is looked up on every run, because in single mode the provider may replace it.
 */
public final class LiveEventPurgeTask {

    /** The db-scheduler task name; a recurring task keeps one row under this name. */
    public static final String TASK_NAME = "live-event-purge";

    public static final Duration DEFAULT_RETENTION = Duration.ofMinutes(10);

    public static final int DEFAULT_BATCH_SIZE = 5_000;

    private static final String DELETE_BATCH = """
            DELETE TOP (?) FROM dbo.live_events
            WHERE created_at < DATEADD(MILLISECOND, -?, SYSDATETIMEOFFSET())
            """;

    private final OpsDataSourceProvider ops;
    private final Duration retention;
    private final int batchSize;

    public LiveEventPurgeTask(OpsDataSourceProvider ops) {
        this(ops, DEFAULT_RETENTION, DEFAULT_BATCH_SIZE);
    }

    public LiveEventPurgeTask(OpsDataSourceProvider ops, Duration retention, int batchSize) {
        this.ops = Objects.requireNonNull(ops, "ops");
        Objects.requireNonNull(retention, "retention");
        if (retention.isNegative() || retention.isZero()) {
            throw new IllegalArgumentException("retention must be positive, not " + retention);
        }
        if (retention.toMillis() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("retention must be under 24 days, not " + retention);
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive, not " + batchSize);
        }
        this.retention = retention;
        this.batchSize = batchSize;
    }

    public Duration retention() {
        return retention;
    }

    /** Deletes every row older than the retention, a batch at a time, and returns how many went. */
    public int purgeExpired() throws SQLException {
        int total = 0;
        try (Connection connection = ops.opsDataSource().getConnection();
                PreparedStatement delete = connection.prepareStatement(DELETE_BATCH)) {
            delete.setInt(1, batchSize);
            delete.setInt(2, (int) retention.toMillis());
            int deleted;
            do {
                deleted = delete.executeUpdate();
                total += deleted;
            } while (deleted == batchSize);
        }
        return total;
    }

    /** A db-scheduler task that purges every {@code interval}, measured from the end of the previous run. */
    public RecurringTask<Void> recurringTask(Duration interval) {
        Objects.requireNonNull(interval, "interval");
        return Tasks.recurring(TASK_NAME, FixedDelay.of(interval)).execute((instance, context) -> {
            try {
                purgeExpired();
            } catch (SQLException e) {
                throw new IllegalStateException("Could not purge dbo.live_events", e);
            }
        });
    }
}
