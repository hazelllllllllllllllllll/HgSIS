package org.hydrogen.domain.registrar;

import java.time.Instant;
import java.util.Optional;

/**
 * Domain port for dispatching large Year-End Rollover executions and rollbacks asynchronously via
 * the background worker scheduler ({@code db-scheduler}) and inspecting pending job status.
 */
public interface RolloverAsyncDispatcher {

    /** Operation identifier for asynchronous rollover execution. */
    String OPERATION_EXECUTE = "execute";

    /** Operation identifier for asynchronous rollover rollback. */
    String OPERATION_ROLLBACK = "rollback";

    /** Job state when scheduled and waiting to be picked up by a worker. */
    String STATE_QUEUED = "queued";

    /** Job state when currently picked and executing on a worker. */
    String STATE_RUNNING = "running";

    /** Job state when one or more attempts failed and the scheduler is retrying. */
    String STATE_RETRYING = "retrying";

    /**
     * Enqueues an asynchronous Year-End Rollover execution for {@code runId} in {@code districtSlug}.
     * Duplicate schedule requests for the same run are ignored idempotently.
     *
     * @return {@code true} if a new job was scheduled, {@code false} if an execution is already queued
     */
    boolean enqueueExecute(String districtSlug, long runId, long actorUserId);

    /**
     * Enqueues an asynchronous Year-End Rollover rollback for {@code runId} in {@code districtSlug}.
     * Duplicate schedule requests for the same run are ignored idempotently.
     *
     * @return {@code true} if a new job was scheduled, {@code false} if a rollback is already queued
     */
    boolean enqueueRollback(String districtSlug, long runId, long actorUserId);

    /**
     * Looks up any pending, running, or retrying background job for {@code runId} in {@code districtSlug}.
     */
    Optional<RolloverJobStatus> findPendingJob(String districtSlug, long runId);

    /**
     * Reports whether the underlying scheduler is active and able to accept background jobs.
     */
    default boolean isAvailable() {
        return true;
    }

    /**
     * Snapshot of an active or pending background Year-End Rollover job.
     *
     * @param operation {@link #OPERATION_EXECUTE} or {@link #OPERATION_ROLLBACK}
     * @param state {@link #STATE_QUEUED}, {@link #STATE_RUNNING}, or {@link #STATE_RETRYING}
     * @param scheduledAt next or current execution timestamp in UTC
     * @param consecutiveFailures number of consecutive failed attempts reported by the scheduler
     * @param lastFailureSummary sanitized, PII-free summary of the last failure (nullable)
     */
    record RolloverJobStatus(
            String operation,
            String state,
            Instant scheduledAt,
            int consecutiveFailures,
            String lastFailureSummary) {}
}
