package org.hydrogen.worker.registrar;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import java.time.Clock;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverRunStatus;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverRunSummary;
import org.hydrogen.domain.registrar.RegistrarLifecycleService;
import org.hydrogen.domain.registrar.RolloverAsyncDispatcher;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Worker-role {@code db-scheduler} wiring for asynchronous Year-End Rollover execution and
 * rollback on large districts.
 *
 * <p>Registers two district-bound {@link OneTimeTask} beans ({@code registrar-rollover-execute} and
 * {@code registrar-rollover-rollback}) and exposes {@link DbSchedulerRolloverDispatcher} as the
 * {@link RolloverAsyncDispatcher} domain port.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WORKER)
public class RolloverWorkerConfig {

    public static final String EXECUTE_TASK_NAME = "registrar-rollover-execute";
    public static final String ROLLBACK_TASK_NAME = "registrar-rollover-rollback";

    private static final Logger log = LoggerFactory.getLogger(RolloverWorkerConfig.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public static String executeInstanceId(String districtSlug, long runId) {
        if (runId <= 0) {
            throw new IllegalArgumentException("runId must be positive, got " + runId);
        }
        return DistrictTaskRunner.instanceId(districtSlug, "rollover-exec-" + runId);
    }

    public static String rollbackInstanceId(String districtSlug, long runId) {
        if (runId <= 0) {
            throw new IllegalArgumentException("runId must be positive, got " + runId);
        }
        return DistrictTaskRunner.instanceId(districtSlug, "rollover-rb-" + runId);
    }

    public static String encodeTaskArgs(long runId, long actorUserId) {
        if (runId <= 0) {
            throw new IllegalArgumentException("runId must be positive, got " + runId);
        }
        if (actorUserId <= 0) {
            throw new IllegalArgumentException("actorUserId must be positive, got " + actorUserId);
        }
        return JSON.writeValueAsString(new RolloverTaskArgs(runId, actorUserId));
    }

    static RolloverTaskArgs parseTaskArgs(String dataJson) {
        if (dataJson == null || dataJson.isBlank()) {
            throw new IllegalArgumentException("Rollover task payload JSON is missing");
        }
        JsonNode root = JSON.readTree(dataJson);
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Rollover task payload must be a JSON object");
        }
        JsonNode runIdNode = root.get("runId");
        JsonNode actorNode = root.get("actorUserId");
        if (runIdNode == null || !runIdNode.canConvertToLong() || actorNode == null || !actorNode.canConvertToLong()) {
            throw new IllegalArgumentException("Rollover task payload requires integer runId and actorUserId");
        }
        long runId = runIdNode.longValue();
        long actorUserId = actorNode.longValue();
        if (runId <= 0 || actorUserId <= 0) {
            throw new IllegalArgumentException("Rollover task payload requires positive runId and actorUserId");
        }
        return new RolloverTaskArgs(runId, actorUserId);
    }

    @Bean(name = "rolloverExecuteTask")
    public OneTimeTask<DistrictTaskPayload> rolloverExecuteTask(
            DistrictTaskRunner runner,
            TenantPoolManager pools,
            RegistrarLifecycleService lifecycleService) {
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(pools, "pools");
        Objects.requireNonNull(lifecycleService, "lifecycleService");
        return runner.oneTimeTask(EXECUTE_TASK_NAME, payload -> {
            RolloverTaskArgs args = parseTaskArgs(payload.dataJson());
            TenantDescriptor tenant = TenantContext.requireCurrent();
            DataSource ds = pools.primaryFor(tenant);
            try {
                RolloverRunSummary summary =
                        lifecycleService.executeRolloverRun(ds, args.actorUserId(), args.runId());
                log.info(
                        "Async rollover execute completed for district={} runId={} totalStudents={}",
                        tenant.slug(),
                        summary.id(),
                        summary.totalStudents());
            } catch (IllegalStateException ex) {
                if (lifecycleService.isRolloverRunInStatus(ds, args.runId(), RolloverRunStatus.EXECUTED)) {
                    log.info(
                            "Async rollover execute skipped as idempotent no-op for district={} runId={} (already executed)",
                            tenant.slug(),
                            args.runId());
                    return;
                }
                throw ex;
            }
        });
    }

    @Bean(name = "rolloverRollbackTask")
    public OneTimeTask<DistrictTaskPayload> rolloverRollbackTask(
            DistrictTaskRunner runner,
            TenantPoolManager pools,
            RegistrarLifecycleService lifecycleService) {
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(pools, "pools");
        Objects.requireNonNull(lifecycleService, "lifecycleService");
        return runner.oneTimeTask(ROLLBACK_TASK_NAME, payload -> {
            RolloverTaskArgs args = parseTaskArgs(payload.dataJson());
            TenantDescriptor tenant = TenantContext.requireCurrent();
            DataSource ds = pools.primaryFor(tenant);
            try {
                RolloverRunSummary summary =
                        lifecycleService.rollbackRolloverRun(ds, args.actorUserId(), args.runId());
                log.info(
                        "Async rollover rollback completed for district={} runId={} totalStudents={}",
                        tenant.slug(),
                        summary.id(),
                        summary.totalStudents());
            } catch (IllegalStateException ex) {
                if (lifecycleService.isRolloverRunInStatus(ds, args.runId(), RolloverRunStatus.ROLLED_BACK)) {
                    log.info(
                            "Async rollover rollback skipped as idempotent no-op for district={} runId={} (already rolled back)",
                            tenant.slug(),
                            args.runId());
                    return;
                }
                throw ex;
            }
        });
    }

    @Bean
    @ConditionalOnMissingBean(RolloverAsyncDispatcher.class)
    public RolloverAsyncDispatcher rolloverAsyncDispatcher(
            ObjectProvider<Scheduler> schedulerProvider,
            @Qualifier("rolloverExecuteTask") OneTimeTask<DistrictTaskPayload> executeTask,
            @Qualifier("rolloverRollbackTask") OneTimeTask<DistrictTaskPayload> rollbackTask,
            ObjectProvider<Clock> clockProvider) {
        return new DbSchedulerRolloverDispatcher(
                schedulerProvider,
                executeTask,
                rollbackTask,
                clockProvider.getIfAvailable(Clock::systemUTC));
    }

    record RolloverTaskArgs(long runId, long actorUserId) {}
}
