package org.hydrogen.worker.athletics;

import java.sql.Date;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.athletics.AthleticsModels;
import org.hydrogen.domain.athletics.AthleticsModels.EligibilityAuditRunDetail;
import org.hydrogen.domain.athletics.AthleticsModels.EligibilityAuditRunRow;
import org.hydrogen.domain.athletics.MhsaaEligibilityAuditService;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Worker-role processor for weekly MHSAA Eligibility Audits ({@code V092}).
 *
 * <p>Sweeps active districts via {@link DistrictTaskRunner} and every active school within each district,
 * invoking {@link MhsaaEligibilityAuditService#runWeeklyAudit} with {@code triggerSource = "scheduled"}
 * idempotently per {@code (school_id, audit_week_of)}.
 *
 * <p>Privacy contract: logs ONLY aggregate counts, district slugs, school IDs, and ISO dates—never
 * student names, SIS IDs, grades, GPA values, clearance dates, or fee details.
 */
public class WeeklyEligibilityAuditWorker {

    public static final String WORKER_LOCK_PREFIX = "athletics:weekly-eligibility-worker:";

    private static final Logger log = LoggerFactory.getLogger(WeeklyEligibilityAuditWorker.class);

    public record DistrictAuditSummary(
            String districtSlug,
            LocalDate auditWeekOf,
            int schoolsEvaluated,
            int runsCreated,
            int alreadyRecorded,
            int totalStudents,
            int eligibleCount,
            int probationCount,
            int ineligibleCount,
            int schoolsFailed) {

        public static DistrictAuditSummary notRun(String districtSlug, LocalDate auditWeekOf) {
            return new DistrictAuditSummary(districtSlug, auditWeekOf, 0, 0, 0, 0, 0, 0, 0, 0);
        }
    }

    public record SweepSummary(
            LocalDate auditWeekOf,
            int districtsAttempted,
            int districtsSucceeded,
            int districtsFailed,
            int schoolsEvaluated,
            int runsCreated,
            int alreadyRecorded,
            int totalStudents,
            int eligibleCount,
            int probationCount,
            int ineligibleCount) {}

    private final AppLockService locks = new AppLockService();
    private final MhsaaEligibilityAuditService auditService;
    private final Clock clock;

    public WeeklyEligibilityAuditWorker(MhsaaEligibilityAuditService auditService, Clock clock) {
        this.auditService = Objects.requireNonNull(auditService, "auditService");
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /** Normalizes any reference date to the Monday {@code audit_week_of} key. */
    public static LocalDate resolveAuditWeekOf(LocalDate referenceDate) {
        Objects.requireNonNull(referenceDate, "referenceDate");
        return referenceDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }

    /** Runs the weekly MHSAA eligibility audit for the current week across all active schools in {@code ds}. */
    public DistrictAuditSummary runForDistrict(DataSource ds) {
        return runForDistrict(ds, null, null);
    }

    /**
     * Runs the scheduled weekly MHSAA eligibility audit for one district database under a per-district
     * SQL Server application lock, sweeping all active schools (or a single {@code schoolId} if specified)
     * idempotently per {@code audit_week_of}.
     */
    public DistrictAuditSummary runForDistrict(DataSource ds, LocalDate auditWeekOf, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        LocalDate effectiveWeekOf = resolveAuditWeekOf(
                auditWeekOf != null ? auditWeekOf : LocalDate.now(clock));
        String districtSlug = currentDistrictSlug();
        String lockKey = WORKER_LOCK_PREFIX + districtSlug + ":" + effectiveWeekOf;

        try {
            return locks.withTransactionLock(ds, lockKey, 0, lockJdbc ->
                    outsideTransaction(ds).execute(status ->
                            executeDistrictSweep(ds, districtSlug, effectiveWeekOf, schoolId)));
        } catch (AppLockService.LockNotAcquiredException busy) {
            log.debug(
                    "Weekly MHSAA eligibility audit skipped: lock already held for district={} auditWeekOf={}",
                    districtSlug, effectiveWeekOf);
            return DistrictAuditSummary.notRun(districtSlug, effectiveWeekOf);
        }
    }

    /**
     * Sweeps all active districts using {@link DistrictTaskRunner}. One district's failure never blocks
     * remaining districts.
     */
    public SweepSummary sweepActiveDistricts(
            DistrictTaskRunner runner,
            TenantRegistry registry,
            TenantPoolManager pools,
            LocalDate auditWeekOf) {
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(pools, "pools");

        LocalDate effectiveWeekOf = resolveAuditWeekOf(
                auditWeekOf != null ? auditWeekOf : LocalDate.now(clock));

        int districtsAttempted = 0;
        int districtsSucceeded = 0;
        int districtsFailed = 0;
        int schoolsEvaluated = 0;
        int runsCreated = 0;
        int alreadyRecorded = 0;
        int totalStudents = 0;
        int eligibleCount = 0;
        int probationCount = 0;
        int ineligibleCount = 0;

        for (TenantDescriptor tenant : registry.listActive()) {
            if (!tenant.isActive()) {
                continue;
            }
            districtsAttempted++;
            DistrictAuditSummary[] holder = new DistrictAuditSummary[1];
            try {
                DistrictTaskPayload payload =
                        EligibilityWorkerConfig.districtPayload(tenant.slug(), effectiveWeekOf, null);
                runner.runUnchecked(payload, p -> {
                    TenantDescriptor bound = TenantContext.requireCurrent();
                    holder[0] = runForDistrict(pools.primaryFor(bound), effectiveWeekOf, null);
                });
                DistrictAuditSummary summary = holder[0];
                districtsSucceeded++;
                if (summary != null) {
                    schoolsEvaluated += summary.schoolsEvaluated();
                    runsCreated += summary.runsCreated();
                    alreadyRecorded += summary.alreadyRecorded();
                    totalStudents += summary.totalStudents();
                    eligibleCount += summary.eligibleCount();
                    probationCount += summary.probationCount();
                    ineligibleCount += summary.ineligibleCount();
                }
            } catch (RuntimeException ex) {
                districtsFailed++;
                log.error(
                        "Weekly MHSAA eligibility audit sweep failed for district={} auditWeekOf={}: {}",
                        tenant.slug(), effectiveWeekOf, ex.getClass().getSimpleName());
            }
        }

        log.info(
                "Weekly MHSAA eligibility audit sweep complete: auditWeekOf={} districtsAttempted={} districtsSucceeded={} districtsFailed={} schoolsEvaluated={} runsCreated={} alreadyRecorded={} totalStudents={} eligible={} probation={} ineligible={}",
                effectiveWeekOf, districtsAttempted, districtsSucceeded, districtsFailed,
                schoolsEvaluated, runsCreated, alreadyRecorded,
                totalStudents, eligibleCount, probationCount, ineligibleCount);

        return new SweepSummary(
                effectiveWeekOf,
                districtsAttempted,
                districtsSucceeded,
                districtsFailed,
                schoolsEvaluated,
                runsCreated,
                alreadyRecorded,
                totalStudents,
                eligibleCount,
                probationCount,
                ineligibleCount);
    }

    // ---- Internal Execution ----------------------------------------------------------------------------

    private DistrictAuditSummary executeDistrictSweep(
            DataSource ds, String districtSlug, LocalDate auditWeekOf, Long schoolIdFilter) {
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Long> schoolIds = loadTargetSchools(jdbc, schoolIdFilter);

        int schoolsEvaluated = 0;
        int runsCreated = 0;
        int alreadyRecorded = 0;
        int totalStudents = 0;
        int eligibleCount = 0;
        int probationCount = 0;
        int ineligibleCount = 0;
        int schoolsFailed = 0;

        for (Long schoolId : schoolIds) {
            try {
                Optional<Long> existingRunId = findExistingScheduledRunId(jdbc, schoolId, auditWeekOf);
                EligibilityAuditRunDetail detail = auditService.runWeeklyAudit(
                        ds, schoolId, auditWeekOf, null, AthleticsModels.TRIGGER_SCHEDULED);
                EligibilityAuditRunRow run = detail.run();

                schoolsEvaluated++;
                if (existingRunId.isPresent() && existingRunId.get().equals(run.id())) {
                    alreadyRecorded++;
                } else {
                    runsCreated++;
                }
                totalStudents += run.totalStudents();
                eligibleCount += run.eligibleCount();
                probationCount += run.probationCount();
                ineligibleCount += run.ineligibleCount();
            } catch (RuntimeException ex) {
                schoolsFailed++;
                log.error(
                        "Weekly MHSAA eligibility audit failed for district={} schoolId={} auditWeekOf={}: {}",
                        districtSlug, schoolId, auditWeekOf, ex.getClass().getSimpleName());
            }
        }

        log.info(
                "Weekly MHSAA eligibility audit district complete: district={} auditWeekOf={} schoolsEvaluated={} runsCreated={} alreadyRecorded={} totalStudents={} eligible={} probation={} ineligible={} schoolsFailed={}",
                districtSlug, auditWeekOf, schoolsEvaluated, runsCreated, alreadyRecorded,
                totalStudents, eligibleCount, probationCount, ineligibleCount, schoolsFailed);

        return new DistrictAuditSummary(
                districtSlug,
                auditWeekOf,
                schoolsEvaluated,
                runsCreated,
                alreadyRecorded,
                totalStudents,
                eligibleCount,
                probationCount,
                ineligibleCount,
                schoolsFailed);
    }

    private static List<Long> loadTargetSchools(JdbcClient jdbc, Long schoolIdFilter) {
        if (schoolIdFilter != null) {
            return jdbc.sql("SELECT id FROM dbo.schools WHERE id = ? AND active = 1 ORDER BY id ASC")
                    .param(schoolIdFilter)
                    .query(Long.class)
                    .list();
        }
        return jdbc.sql("SELECT id FROM dbo.schools WHERE active = 1 ORDER BY id ASC")
                .query(Long.class)
                .list();
    }

    private static Optional<Long> findExistingScheduledRunId(
            JdbcClient jdbc, long schoolId, LocalDate auditWeekOf) {
        return jdbc.sql("""
                        SELECT TOP (1) id
                        FROM dbo.eligibility_audit_runs
                        WHERE school_id = ?
                          AND audit_week_of = ?
                          AND trigger_source COLLATE DATABASE_DEFAULT = N'scheduled'
                        ORDER BY id DESC
                        """)
                .params(schoolId, Date.valueOf(auditWeekOf))
                .query(Long.class)
                .optional();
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
