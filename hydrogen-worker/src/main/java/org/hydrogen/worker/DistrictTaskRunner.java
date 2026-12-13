package org.hydrogen.worker;

import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import java.util.Objects;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantRegistry;

/**
 * Runs district jobs with the right district bound.
 *
 * <p>A job's payload names its district. The job runs on a scheduler thread, which has no district of its
 * own, so {@link #run} looks the district up and binds it with {@link TenantContext#runAs} for exactly as
 * long as the handler runs. A district that is unknown or suspended fails the job; it never runs unbound.
 */
public final class DistrictTaskRunner {

    /** Code that runs for one district. Anything it throws fails the job. */
    @FunctionalInterface
    public interface Handler {
        void handle(DistrictTaskPayload payload) throws Exception;
    }

    private static final int MAX_INSTANCE_ID_LENGTH = 250; // task_instance is VARCHAR(250)

    private final TenantRegistry registry;

    public DistrictTaskRunner(TenantRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    /**
     * Runs {@code handler} with the payload's district bound.
     *
     * @throws UnknownDistrictException if no active district has the payload's slug
     */
    public void run(DistrictTaskPayload payload, Handler handler) throws Exception {
        Objects.requireNonNull(payload, "payload");
        Objects.requireNonNull(handler, "handler");
        TenantDescriptor tenant = registry.findBySlug(payload.districtSlug())
                .filter(TenantDescriptor::isActive)
                .orElseThrow(() -> new UnknownDistrictException(payload.districtSlug()));
        TenantContext.runAs(tenant, () -> {
            handler.handle(payload);
            return null;
        });
    }

    /** Like {@link #run}, for callers that cannot throw a checked exception. */
    public void runUnchecked(DistrictTaskPayload payload, Handler handler) {
        try {
            run(payload, handler);
        } catch (RuntimeException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DistrictTaskFailedException(payload, e);
        } catch (Exception e) {
            throw new DistrictTaskFailedException(payload, e);
        }
    }

    /**
     * A db-scheduler task that runs once per scheduled instance, with the payload's district bound. A
     * failed run is retried later by db-scheduler's default failure handling.
     */
    public OneTimeTask<DistrictTaskPayload> oneTimeTask(String taskName, Handler handler) {
        Objects.requireNonNull(handler, "handler");
        return Tasks.oneTime(taskName, DistrictTaskPayload.class).execute((instance, context) -> {
            DistrictTaskPayload payload = instance.getData();
            if (payload == null) {
                throw new IllegalStateException("Task instance '" + instance.getId() + "' has no payload");
            }
            runUnchecked(payload, handler);
        });
    }

    /**
     * The db-scheduler instance id for a district's job: {@code "<slug>:<key>"}. db-scheduler's table has
     * no district column, so the slug leads the instance id and a district exit can delete its jobs with
     * {@code task_instance LIKE '<slug>:%'}.
     */
    public static String instanceId(String districtSlug, String key) {
        if (districtSlug == null || districtSlug.isBlank()) {
            throw new IllegalArgumentException("districtSlug must not be blank");
        }
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("key must not be blank");
        }
        String id = districtSlug + ":" + key;
        if (id.length() > MAX_INSTANCE_ID_LENGTH) {
            throw new IllegalArgumentException(
                    "Task instance id is " + id.length() + " characters; the limit is " + MAX_INSTANCE_ID_LENGTH);
        }
        return id;
    }

    /** No active district has the slug a job names. */
    public static final class UnknownDistrictException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        UnknownDistrictException(String districtSlug) {
            super("No active district '" + districtSlug + "' for this job");
        }
    }

    /** A handler threw a checked exception. */
    public static final class DistrictTaskFailedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        DistrictTaskFailedException(DistrictTaskPayload payload, Throwable cause) {
            super("Job for district '" + payload.districtSlug() + "' failed: " + cause, cause);
        }
    }
}
