package org.hydrogen.worker.registrar;

import com.github.kagkarlsson.scheduler.ScheduledExecution;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import org.hydrogen.domain.registrar.RolloverAsyncDispatcher;
import org.hydrogen.worker.DistrictTaskPayload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

/**
 * {@link RolloverAsyncDispatcher} backed by {@code db-scheduler} ({@link Scheduler}). Schedules
 * one-time district-bound rollover jobs idempotently via {@link Scheduler#scheduleIfNotExists} and
 * inspects pending/running/retrying state via {@link Scheduler#getScheduledExecution}.
 */
public final class DbSchedulerRolloverDispatcher implements RolloverAsyncDispatcher {

    private static final Logger log = LoggerFactory.getLogger(DbSchedulerRolloverDispatcher.class);

    private final ObjectProvider<Scheduler> schedulerProvider;
    private final OneTimeTask<DistrictTaskPayload> executeTask;
    private final OneTimeTask<DistrictTaskPayload> rollbackTask;
    private final Clock clock;

    public DbSchedulerRolloverDispatcher(
            ObjectProvider<Scheduler> schedulerProvider,
            OneTimeTask<DistrictTaskPayload> executeTask,
            OneTimeTask<DistrictTaskPayload> rollbackTask,
            Clock clock) {
        this.schedulerProvider = Objects.requireNonNull(schedulerProvider, "schedulerProvider");
        this.executeTask = Objects.requireNonNull(executeTask, "executeTask");
        this.rollbackTask = Objects.requireNonNull(rollbackTask, "rollbackTask");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public boolean isAvailable() {
        return schedulerProvider.getIfAvailable() != null;
    }

    @Override
    public boolean enqueueExecute(String districtSlug, long runId, long actorUserId) {
        Scheduler scheduler = requireScheduler();
        String instanceId = RolloverWorkerConfig.executeInstanceId(districtSlug, runId);
        DistrictTaskPayload payload =
                new DistrictTaskPayload(districtSlug, RolloverWorkerConfig.encodeTaskArgs(runId, actorUserId));
        Instant now = Instant.now(clock);
        boolean scheduled = scheduler.scheduleIfNotExists(executeTask.instance(instanceId, payload), now);
        log.info(
                "Rollover execute job enqueue for district={} runId={} scheduled={}",
                districtSlug,
                runId,
                scheduled);
        return scheduled;
    }

    @Override
    public boolean enqueueRollback(String districtSlug, long runId, long actorUserId) {
        Scheduler scheduler = requireScheduler();
        String instanceId = RolloverWorkerConfig.rollbackInstanceId(districtSlug, runId);
        DistrictTaskPayload payload =
                new DistrictTaskPayload(districtSlug, RolloverWorkerConfig.encodeTaskArgs(runId, actorUserId));
        Instant now = Instant.now(clock);
        boolean scheduled = scheduler.scheduleIfNotExists(rollbackTask.instance(instanceId, payload), now);
        log.info(
                "Rollover rollback job enqueue for district={} runId={} scheduled={}",
                districtSlug,
                runId,
                scheduled);
        return scheduled;
    }

    @Override
    public Optional<RolloverJobStatus> findPendingJob(String districtSlug, long runId) {
        if (districtSlug == null || districtSlug.isBlank() || runId <= 0) {
            return Optional.empty();
        }
        Scheduler scheduler = schedulerProvider.getIfAvailable();
        if (scheduler == null) {
            return Optional.empty();
        }

        Optional<ScheduledExecution<Object>> execJob = scheduler.getScheduledExecution(
                TaskInstanceId.of(
                        RolloverWorkerConfig.EXECUTE_TASK_NAME,
                        RolloverWorkerConfig.executeInstanceId(districtSlug, runId)));
        if (execJob.isPresent()) {
            return Optional.of(toStatus(OPERATION_EXECUTE, execJob.get()));
        }

        Optional<ScheduledExecution<Object>> rollbackJob = scheduler.getScheduledExecution(
                TaskInstanceId.of(
                        RolloverWorkerConfig.ROLLBACK_TASK_NAME,
                        RolloverWorkerConfig.rollbackInstanceId(districtSlug, runId)));
        return rollbackJob.map(execution -> toStatus(OPERATION_ROLLBACK, execution));
    }

    private Scheduler requireScheduler() {
        Scheduler scheduler = schedulerProvider.getIfAvailable();
        if (scheduler == null) {
            throw new IllegalStateException("Background rollover scheduler is not active on this node.");
        }
        return scheduler;
    }

    private static RolloverJobStatus toStatus(String operation, ScheduledExecution<?> execution) {
        int failures = execution.getConsecutiveFailures();
        String state;
        if (execution.isPicked()) {
            state = STATE_RUNNING;
        } else if (failures > 0) {
            state = STATE_RETRYING;
        } else {
            state = STATE_QUEUED;
        }

        String failureSummary = null;
        if (failures > 0) {
            Instant lastFailure = execution.getLastFailure();
            failureSummary = lastFailure != null
                    ? "Previous attempt failed at " + lastFailure + "; automatic retry scheduled."
                    : "Previous attempt failed; automatic retry scheduled.";
        }

        return new RolloverJobStatus(
                operation,
                state,
                execution.getExecutionTime(),
                failures,
                failureSummary);
    }
}
