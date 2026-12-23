package org.hydrogen.worker.lottery;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.lottery.LotteryModels.WaitlistExpirySweepResult;
import org.hydrogen.domain.lottery.LotteryWaitlistService;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Worker-role processor for Charter &amp; School-of-Choice Lottery waitlist offer expiration and
 * atomic promotion ({@code V095}).
 *
 * <p>Sweeps active districts via {@link DistrictTaskRunner} under a non-blocking per-district
 * {@link AppLockService} lock, delegating to {@link LotteryWaitlistService#expireAndPromoteWaitlist}.
 *
 * <p>Privacy contract: logs ONLY aggregate counts, district slugs, and UTC timestamps—never student
 * names, guardian contact details, birth dates, or lookup codes.
 */
public class LotteryOfferExpiryWorker {

    public static final String WORKER_LOCK_PREFIX = "lottery:offer-expiry-worker:";

    private static final Logger log = LoggerFactory.getLogger(LotteryOfferExpiryWorker.class);

    public record DistrictExpirySummary(
            String districtSlug,
            Instant evaluatedAt,
            int expiredOffersCount,
            int promotedOffersCount,
            boolean skippedDueToLock) {

        public static DistrictExpirySummary skipped(String districtSlug, Instant evaluatedAt) {
            return new DistrictExpirySummary(districtSlug, evaluatedAt, 0, 0, true);
        }
    }

    public record SweepSummary(
            Instant evaluatedAt,
            int districtsAttempted,
            int districtsSucceeded,
            int districtsFailed,
            int expiredOffersCount,
            int promotedOffersCount) {}

    private final AppLockService locks;
    private final LotteryWaitlistService waitlistService;
    private final Clock clock;

    public LotteryOfferExpiryWorker(LotteryWaitlistService waitlistService, Clock clock) {
        this(waitlistService, new AppLockService(), clock);
    }

    public LotteryOfferExpiryWorker(
            LotteryWaitlistService waitlistService, AppLockService locks, Clock clock) {
        this.waitlistService = Objects.requireNonNull(waitlistService, "waitlistService");
        this.locks = locks != null ? locks : new AppLockService();
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /** Runs the waitlist offer expiry and promotion sweep for one district at the current UTC instant. */
    public DistrictExpirySummary runForDistrict(DataSource ds) {
        return runForDistrict(ds, null);
    }

    /**
     * Runs the waitlist offer expiry and promotion sweep for one district database under a non-blocking
     * SQL Server application lock.
     */
    public DistrictExpirySummary runForDistrict(DataSource ds, Instant now) {
        Objects.requireNonNull(ds, "ds");
        Instant effectiveNow = (now != null ? now : Instant.now(clock)).truncatedTo(ChronoUnit.MILLIS);
        String districtSlug = currentDistrictSlug();
        String lockKey = WORKER_LOCK_PREFIX + districtSlug;

        try {
            return locks.withTransactionLock(ds, lockKey, 0, lockJdbc ->
                    outsideTransaction(ds).execute(status -> {
                        WaitlistExpirySweepResult result =
                                waitlistService.expireAndPromoteWaitlist(ds, effectiveNow);
                        log.info(
                                "Lottery offer expiry district sweep complete: district={} evaluatedAt={} expiredOffers={} promotedOffers={}",
                                districtSlug, effectiveNow,
                                result.expiredOffersCount(), result.promotedOffersCount());
                        return new DistrictExpirySummary(
                                districtSlug,
                                effectiveNow,
                                result.expiredOffersCount(),
                                result.promotedOffersCount(),
                                false);
                    }));
        } catch (AppLockService.LockNotAcquiredException busy) {
            log.debug(
                    "Lottery offer expiry sweep skipped: lock already held for district={} evaluatedAt={}",
                    districtSlug, effectiveNow);
            return DistrictExpirySummary.skipped(districtSlug, effectiveNow);
        }
    }

    /**
     * Sweeps all active districts via {@link DistrictTaskRunner}. A failure in one district never
     * prevents remaining districts from processing.
     */
    public SweepSummary sweepActiveDistricts(
            DistrictTaskRunner runner,
            TenantRegistry registry,
            TenantPoolManager pools,
            Instant now) {
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(pools, "pools");

        Instant effectiveNow = (now != null ? now : Instant.now(clock)).truncatedTo(ChronoUnit.MILLIS);

        int districtsAttempted = 0;
        int districtsSucceeded = 0;
        int districtsFailed = 0;
        int expiredOffersCount = 0;
        int promotedOffersCount = 0;

        for (TenantDescriptor tenant : registry.listActive()) {
            if (!tenant.isActive()) {
                continue;
            }
            districtsAttempted++;
            DistrictExpirySummary[] holder = new DistrictExpirySummary[1];
            try {
                DistrictTaskPayload payload = LotteryWorkerConfig.districtPayload(tenant.slug(), effectiveNow);
                runner.runUnchecked(payload, p -> {
                    TenantDescriptor bound = TenantContext.requireCurrent();
                    holder[0] = runForDistrict(pools.primaryFor(bound), effectiveNow);
                });
                DistrictExpirySummary summary = holder[0];
                districtsSucceeded++;
                if (summary != null) {
                    expiredOffersCount += summary.expiredOffersCount();
                    promotedOffersCount += summary.promotedOffersCount();
                }
            } catch (RuntimeException ex) {
                districtsFailed++;
                log.error(
                        "Lottery offer expiry sweep failed for district={} evaluatedAt={}: {}",
                        tenant.slug(), effectiveNow, ex.getClass().getSimpleName());
            }
        }

        log.info(
                "Lottery offer expiry sweep complete: evaluatedAt={} districtsAttempted={} districtsSucceeded={} districtsFailed={} expiredOffers={} promotedOffers={}",
                effectiveNow, districtsAttempted, districtsSucceeded, districtsFailed,
                expiredOffersCount, promotedOffersCount);

        return new SweepSummary(
                effectiveNow,
                districtsAttempted,
                districtsSucceeded,
                districtsFailed,
                expiredOffersCount,
                promotedOffersCount);
    }

    private static String currentDistrictSlug() {
        return TenantContext.current().map(TenantDescriptor::slug).orElse("default");
    }

    private static TransactionTemplate outsideTransaction(DataSource ds) {
        TransactionTemplate template = new TransactionTemplate(new DataSourceTransactionManager(ds));
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        return template;
    }
}
