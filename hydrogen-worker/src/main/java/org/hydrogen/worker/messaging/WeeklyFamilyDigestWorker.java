package org.hydrogen.worker.messaging;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.messaging.FamilyDigestPreferenceService;
import org.hydrogen.domain.messaging.FamilyMessagingService;
import org.hydrogen.domain.messaging.MessagingModels.DeferredNotificationItem;
import org.hydrogen.domain.messaging.MessagingModels.DigestDeliveryChannel;
import org.hydrogen.domain.messaging.MessagingModels.DigestDispatchCandidate;
import org.hydrogen.domain.messaging.MessagingModels.DigestRunChannel;
import org.hydrogen.domain.messaging.MessagingModels.DigestRunStatus;
import org.hydrogen.domain.messaging.MessagingModels.DigestSummaryCounts;
import org.hydrogen.domain.messaging.MessagingModels.FamilyDigestPreference;
import org.hydrogen.domain.messaging.MessagingModels.MessageNotifyStatus;
import org.hydrogen.domain.messaging.MessagingModels.RenderedWeeklyDigest;
import org.hydrogen.domain.messaging.MessagingModels.SenderRole;
import org.hydrogen.domain.messaging.WeeklyFamilyDigestService;
import org.hydrogen.domain.outreach.EmailOutreachSender;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachSendRequest;
import org.hydrogen.domain.outreach.OutreachSendResult;
import org.hydrogen.domain.outreach.SmsOutreachSender;
import org.hydrogen.domain.outreach.provider.CommsDeliveryEventService;
import org.hydrogen.domain.outreach.provider.CommsProviderModels;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.CommsDeliveryEventCommand;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Worker-role processor for Friday Weekly Family Digests and quiet-hours deferred message flushing
 * ({@code V089}).
 *
 * <p>Enforces every mandatory privacy and compliance gate before dispatching external notifications:
 * <ul>
 *   <li>District quiet hours (default {@code 21:00}–{@code 08:00 America/Detroit}) defer Friday digests
 *       and deferred {@code family_messages} without burning idempotency slots;</li>
 *   <li>TCPA {@code dbo.sms_opt_outs} are strictly honored and never overridden;</li>
 *   <li>FERPA Age-18 transfer-of-rights and custody/{@code no_contact} restrictions suppress external
 *       dispatch and record auditable {@code dbo.family_digest_runs} statuses;</li>
 *   <li>Every external dispatch is recorded idempotently in append-only {@code dbo.family_digest_runs}
 *       and anonymized (SHA-256 recipient hash only) in {@code dbo.comms_delivery_events};</li>
 *   <li>Zero plaintext PII (names, emails, phone numbers, subjects, or message bodies) is ever logged.</li>
 * </ul>
 */
public class WeeklyFamilyDigestWorker {

    public static final int DEFAULT_QUIET_FLUSH_BATCH_SIZE = 100;

    public static final String DIGEST_LOCK_PREFIX = "messaging:weekly-digest:";
    public static final String QUIET_FLUSH_LOCK_PREFIX = "messaging:quiet-flush:";

    public static final String ERROR_EMAIL_PROVIDER_UNAVAILABLE = "email_provider_unavailable";
    public static final String ERROR_SMS_PROVIDER_UNAVAILABLE = "sms_provider_unavailable";
    public static final String ERROR_TRANSPORT_EXCEPTION = "transport_exception";

    private static final Logger log = LoggerFactory.getLogger(WeeklyFamilyDigestWorker.class);

    public record DigestBatchSummary(
            LocalDate weekEndingDate,
            boolean deferredQuietHours,
            Instant nextAllowedAt,
            int candidatesEvaluated,
            int sent,
            int alreadyRecorded,
            int skippedOptedOut,
            int suppressedFerpa,
            int suppressedCustody,
            int failed) {

        public static DigestBatchSummary notRun(LocalDate weekEndingDate) {
            return new DigestBatchSummary(weekEndingDate, false, null, 0, 0, 0, 0, 0, 0, 0);
        }

        public static DigestBatchSummary deferredQuietHours(LocalDate weekEndingDate, Instant nextAllowedAt) {
            return new DigestBatchSummary(weekEndingDate, true, nextAllowedAt, 0, 0, 0, 0, 0, 0, 0);
        }
    }

    public record QuietFlushSummary(
            int dueCount,
            int sent,
            int suppressedOptOut,
            int portalOnly,
            int redeferredQuietHours,
            int failed) {

        public static final QuietFlushSummary NOT_RUN = new QuietFlushSummary(0, 0, 0, 0, 0, 0);
    }

    private final AppLockService locks = new AppLockService();
    private final WeeklyFamilyDigestService digestService;
    private final FamilyMessagingService messagingService;
    private final FamilyDigestPreferenceService preferenceService;
    private final OutreachComplianceGuard complianceGuard;
    private final EmailOutreachSender emailSender;
    private final SmsOutreachSender smsSender;
    private final CommsDeliveryEventService deliveryEventService;
    private final int quietFlushBatchSize;

    public WeeklyFamilyDigestWorker(
            WeeklyFamilyDigestService digestService,
            FamilyMessagingService messagingService,
            FamilyDigestPreferenceService preferenceService,
            OutreachComplianceGuard complianceGuard,
            EmailOutreachSender emailSender,
            SmsOutreachSender smsSender,
            CommsDeliveryEventService deliveryEventService,
            int quietFlushBatchSize) {
        this.digestService = Objects.requireNonNull(digestService, "digestService");
        this.messagingService = Objects.requireNonNull(messagingService, "messagingService");
        this.preferenceService = Objects.requireNonNull(preferenceService, "preferenceService");
        this.complianceGuard = Objects.requireNonNull(complianceGuard, "complianceGuard");
        this.emailSender = emailSender;
        this.smsSender = smsSender;
        this.deliveryEventService = deliveryEventService;
        if (quietFlushBatchSize < 1 || quietFlushBatchSize > 500) {
            throw new IllegalArgumentException(
                    "quietFlushBatchSize must be between 1 and 500, got " + quietFlushBatchSize);
        }
        this.quietFlushBatchSize = quietFlushBatchSize;
    }

    /** Runs the Friday weekly digest batch for the current week across all schools in {@code ds}. */
    public DigestBatchSummary runWeeklyDigestForDistrict(DataSource ds) {
        return runWeeklyDigestForDistrict(ds, null, null, null);
    }

    /** Runs the Friday weekly digest batch for {@code weekEndingDate} and optional {@code schoolId}. */
    public DigestBatchSummary runWeeklyDigestForDistrict(
            DataSource ds, LocalDate weekEndingDate, Long schoolId) {
        return runWeeklyDigestForDistrict(ds, weekEndingDate, schoolId, null);
    }

    /**
     * Evaluates and dispatches idempotent Friday weekly digests for one district database under a
     * per-district SQL Server application lock.
     */
    public DigestBatchSummary runWeeklyDigestForDistrict(
            DataSource ds, LocalDate weekEndingDate, Long schoolId, Instant nowOverride) {
        Objects.requireNonNull(ds, "ds");
        Instant now = nowOverride != null ? nowOverride : complianceGuard.settings().nowInstant();
        LocalDate referenceDate = weekEndingDate != null
                ? weekEndingDate
                : now.atZone(complianceGuard.settings().zone()).toLocalDate();
        LocalDate friday = WeeklyFamilyDigestService.resolveWeekEndingFriday(referenceDate);

        String districtSlug = currentDistrictSlug();
        String lockKey = DIGEST_LOCK_PREFIX + districtSlug;
        try {
            return locks.withTransactionLock(ds, lockKey, 0, lockJdbc ->
                    outsideTransaction(ds).execute(status ->
                            executeWeeklyDigestBatch(ds, districtSlug, friday, schoolId, now)));
        } catch (AppLockService.LockNotAcquiredException busy) {
            log.debug("Weekly family digest skipped: lock {} already held", lockKey);
            return DigestBatchSummary.notRun(friday);
        }
    }

    /**
     * Sweeps all active districts for Friday weekly digests using {@link DistrictTaskRunner}.
     * One district's failure never blocks remaining districts.
     */
    public int sweepWeeklyDigests(
            DistrictTaskRunner runner,
            TenantRegistry registry,
            TenantPoolManager pools,
            LocalDate weekEndingDate) {
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(pools, "pools");
        int totalSent = 0;
        for (TenantDescriptor tenant : registry.listActive()) {
            if (!tenant.isActive()) {
                continue;
            }
            int[] sentHolder = {0};
            try {
                DistrictTaskPayload payload =
                        MessagingWorkerConfig.districtPayload(tenant.slug(), weekEndingDate, null);
                runner.runUnchecked(payload, p -> {
                    TenantDescriptor bound = TenantContext.requireCurrent();
                    DigestBatchSummary summary =
                            runWeeklyDigestForDistrict(pools.primaryFor(bound), weekEndingDate, null);
                    sentHolder[0] = summary.sent();
                });
                totalSent += sentHolder[0];
            } catch (RuntimeException ex) {
                log.error("Weekly family digest sweep failed for district={}", tenant.slug(), ex);
            }
        }
        return totalSent;
    }

    /** Flushes due quiet-hours deferred {@code dbo.family_messages} notifications for one district. */
    public QuietFlushSummary flushDueDeferredMessages(DataSource ds) {
        return flushDueDeferredMessages(ds, null);
    }

    /**
     * Flushes due {@code deferred_quiet_hours} notifications whose {@code deferred_until <= now} under a
     * per-district SQL Server application lock.
     */
    public QuietFlushSummary flushDueDeferredMessages(DataSource ds, Instant asOfOverride) {
        Objects.requireNonNull(ds, "ds");
        Instant now = asOfOverride != null ? asOfOverride : complianceGuard.settings().nowInstant();
        String districtSlug = currentDistrictSlug();
        String lockKey = QUIET_FLUSH_LOCK_PREFIX + districtSlug;
        try {
            return locks.withTransactionLock(ds, lockKey, 0, lockJdbc ->
                    outsideTransaction(ds).execute(status ->
                            executeQuietFlushBatch(ds, districtSlug, now)));
        } catch (AppLockService.LockNotAcquiredException busy) {
            log.debug("Quiet-hours message flush skipped: lock {} already held", lockKey);
            return QuietFlushSummary.NOT_RUN;
        }
    }

    /**
     * Sweeps all active districts to flush due quiet-hours deferred {@code family_messages} via
     * {@link DistrictTaskRunner}.
     */
    public int sweepDeferredNotifications(
            DistrictTaskRunner runner,
            TenantRegistry registry,
            TenantPoolManager pools) {
        Objects.requireNonNull(runner, "runner");
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(pools, "pools");
        int totalSent = 0;
        for (TenantDescriptor tenant : registry.listActive()) {
            if (!tenant.isActive()) {
                continue;
            }
            int[] sentHolder = {0};
            try {
                runner.runUnchecked(new DistrictTaskPayload(tenant.slug(), "{}"), p -> {
                    TenantDescriptor bound = TenantContext.requireCurrent();
                    QuietFlushSummary summary = flushDueDeferredMessages(pools.primaryFor(bound));
                    sentHolder[0] = summary.sent();
                });
                totalSent += sentHolder[0];
            } catch (RuntimeException ex) {
                log.error("Quiet-hours message flush sweep failed for district={}", tenant.slug(), ex);
            }
        }
        return totalSent;
    }

    // ---- Internal Weekly Digest Execution --------------------------------------------------------------

    private DigestBatchSummary executeWeeklyDigestBatch(
            DataSource ds,
            String districtSlug,
            LocalDate friday,
            Long schoolId,
            Instant now) {
        if (digestService.isBlockedByQuietHours(now)) {
            Instant nextAllowed = complianceGuard.settings().nextAllowedInstant(now);
            log.info(
                    "Weekly family digest deferred during quiet hours for district={} weekEndingDate={} nextAllowedAt={}",
                    districtSlug, friday, nextAllowed);
            return DigestBatchSummary.deferredQuietHours(friday, nextAllowed);
        }

        var candidates = digestService.prepareWeeklyDigestCandidates(ds, friday, schoolId);
        int sent = 0;
        int alreadyRecorded = 0;
        int skippedOptedOut = 0;
        int suppressedFerpa = 0;
        int suppressedCustody = 0;
        int failed = 0;

        for (DigestDispatchCandidate candidate : candidates) {
            if (candidate.custodyBlocked()) {
                DigestRunChannel channel = primaryRunChannel(candidate.deliveryChannel());
                if (digestService.findDigestRun(
                        ds, friday, candidate.studentId(), candidate.guardianId(), channel).isPresent()) {
                    alreadyRecorded++;
                } else {
                    digestService.recordDigestRun(
                            ds, friday, candidate.schoolId(), candidate.studentId(), candidate.guardianId(),
                            candidate.language(), channel, recipientHashKey(candidate, channel),
                            DigestRunStatus.SUPPRESSED_CUSTODY, new DigestSummaryCounts(0, 0, false), null);
                    suppressedCustody++;
                }
                continue;
            }

            if (candidate.ferpaAge18Blocked()) {
                DigestRunChannel channel = primaryRunChannel(candidate.deliveryChannel());
                if (digestService.findDigestRun(
                        ds, friday, candidate.studentId(), candidate.guardianId(), channel).isPresent()) {
                    alreadyRecorded++;
                } else {
                    digestService.recordDigestRun(
                            ds, friday, candidate.schoolId(), candidate.studentId(), candidate.guardianId(),
                            candidate.language(), channel, recipientHashKey(candidate, channel),
                            DigestRunStatus.SUPPRESSED_FERPA_AGE_18, new DigestSummaryCounts(0, 0, false), null);
                    suppressedFerpa++;
                }
                continue;
            }

            if (!candidate.preferenceEnabled() || candidate.payload() == null) {
                DigestRunChannel channel = primaryRunChannel(candidate.deliveryChannel());
                if (digestService.findDigestRun(
                        ds, friday, candidate.studentId(), candidate.guardianId(), channel).isPresent()) {
                    alreadyRecorded++;
                } else {
                    digestService.recordDigestRun(
                            ds, friday, candidate.schoolId(), candidate.studentId(), candidate.guardianId(),
                            candidate.language(), channel, recipientHashKey(candidate, channel),
                            DigestRunStatus.SKIPPED_OPTED_OUT, new DigestSummaryCounts(0, 0, false), null);
                    skippedOptedOut++;
                }
                continue;
            }

            RenderedWeeklyDigest rendered = digestService.templateRenderer().render(candidate.payload());
            DigestSummaryCounts counts = candidate.payload().summaryCounts();

            switch (candidate.deliveryChannel()) {
                case PORTAL_ONLY -> {
                    if (digestService.findDigestRun(
                            ds, friday, candidate.studentId(), candidate.guardianId(), DigestRunChannel.PORTAL_ONLY)
                            .isPresent()) {
                        alreadyRecorded++;
                    } else {
                        digestService.recordDigestRun(
                                ds, friday, candidate.schoolId(), candidate.studentId(), candidate.guardianId(),
                                candidate.language(), DigestRunChannel.PORTAL_ONLY,
                                "portal:guardian:" + candidate.guardianId(),
                                DigestRunStatus.SENT, counts, null);
                        sent++;
                    }
                }
                case EMAIL -> {
                    ChannelOutcome emailOutcome = dispatchDigestEmail(ds, friday, candidate, rendered, counts);
                    switch (emailOutcome) {
                        case SENT -> sent++;
                        case ALREADY_RECORDED -> alreadyRecorded++;
                        case SKIPPED_OPTED_OUT -> skippedOptedOut++;
                        case FAILED -> failed++;
                    }
                }
                case EMAIL_AND_SMS -> {
                    ChannelOutcome emailOutcome = dispatchDigestEmail(ds, friday, candidate, rendered, counts);
                    switch (emailOutcome) {
                        case SENT -> sent++;
                        case ALREADY_RECORDED -> alreadyRecorded++;
                        case SKIPPED_OPTED_OUT -> skippedOptedOut++;
                        case FAILED -> failed++;
                    }
                    ChannelOutcome smsOutcome = dispatchDigestSms(ds, friday, candidate, rendered, counts);
                    switch (smsOutcome) {
                        case SENT -> sent++;
                        case ALREADY_RECORDED -> alreadyRecorded++;
                        case SKIPPED_OPTED_OUT -> skippedOptedOut++;
                        case FAILED -> failed++;
                    }
                }
            }
        }

        log.info(
                "Weekly family digest batch complete for district={} weekEndingDate={} candidates={} sent={} alreadyRecorded={} optedOut={} ferpaSuppressed={} custodySuppressed={} failed={}",
                districtSlug, friday, candidates.size(), sent, alreadyRecorded,
                skippedOptedOut, suppressedFerpa, suppressedCustody, failed);
        return new DigestBatchSummary(
                friday, false, null, candidates.size(),
                sent, alreadyRecorded, skippedOptedOut, suppressedFerpa, suppressedCustody, failed);
    }

    private enum ChannelOutcome {
        SENT,
        ALREADY_RECORDED,
        SKIPPED_OPTED_OUT,
        FAILED
    }

    private ChannelOutcome dispatchDigestEmail(
            DataSource ds,
            LocalDate friday,
            DigestDispatchCandidate candidate,
            RenderedWeeklyDigest rendered,
            DigestSummaryCounts counts) {
        if (digestService.findDigestRun(
                ds, friday, candidate.studentId(), candidate.guardianId(), DigestRunChannel.EMAIL).isPresent()) {
            return ChannelOutcome.ALREADY_RECORDED;
        }

        String email = candidate.normalizedEmail();
        boolean optedOut = candidate.emailOptedOut()
                || (email != null && complianceGuard.optOutService().isOptedOut(ds, OutreachChannel.EMAIL, email));
        if (email == null || optedOut) {
            digestService.recordDigestRun(
                    ds, friday, candidate.schoolId(), candidate.studentId(), candidate.guardianId(),
                    candidate.language(), DigestRunChannel.EMAIL,
                    email == null ? "email:missing:guardian:" + candidate.guardianId() : email,
                    DigestRunStatus.SKIPPED_OPTED_OUT, counts, null);
            if (email != null && optedOut) {
                recordCommsEvent(ds, new CommsDeliveryEventCommand(
                        CommsProviderModels.CHANNEL_EMAIL_OUTREACH,
                        CommsProviderModels.EVENT_PROVIDER_NONE,
                        CommsProviderModels.STATUS_SUPPRESSED_OPT_OUT,
                        null, email, null, OutreachComplianceGuard.CODE_SUPPRESSED_OPT_OUT,
                        "Weekly family digest email suppressed by opt-out"));
            }
            return ChannelOutcome.SKIPPED_OPTED_OUT;
        }

        if (emailSender == null) {
            digestService.recordDigestRun(
                    ds, friday, candidate.schoolId(), candidate.studentId(), candidate.guardianId(),
                    candidate.language(), DigestRunChannel.EMAIL, email,
                    DigestRunStatus.FAILED, counts, null);
            recordCommsEvent(ds, new CommsDeliveryEventCommand(
                    CommsProviderModels.CHANNEL_EMAIL_OUTREACH,
                    CommsProviderModels.EVENT_PROVIDER_NONE,
                    CommsProviderModels.STATUS_FAILED,
                    null, email, null, ERROR_EMAIL_PROVIDER_UNAVAILABLE,
                    "No EmailOutreachSender available for weekly family digest"));
            return ChannelOutcome.FAILED;
        }

        OutreachSendResult result = sendEmailSafely(new OutreachSendRequest(
                0L, 0L, OutreachChannel.EMAIL, email, rendered.subject(), rendered.textBody(), false));
        if (result.sent()) {
            digestService.recordDigestRun(
                    ds, friday, candidate.schoolId(), candidate.studentId(), candidate.guardianId(),
                    candidate.language(), DigestRunChannel.EMAIL, email,
                    DigestRunStatus.SENT, counts, result.providerMessageId());
            recordCommsEvent(ds, new CommsDeliveryEventCommand(
                    CommsProviderModels.CHANNEL_EMAIL_OUTREACH,
                    CommsProviderModels.EVENT_PROVIDER_SMTP,
                    CommsProviderModels.STATUS_SENT,
                    result.providerMessageId(), email, null, null, null));
            return ChannelOutcome.SENT;
        }

        String errorCode = result.errorCode() != null ? result.errorCode() : "email_send_failed";
        digestService.recordDigestRun(
                ds, friday, candidate.schoolId(), candidate.studentId(), candidate.guardianId(),
                candidate.language(), DigestRunChannel.EMAIL, email,
                DigestRunStatus.FAILED, counts, null);
        recordCommsEvent(ds, new CommsDeliveryEventCommand(
                CommsProviderModels.CHANNEL_EMAIL_OUTREACH,
                CommsProviderModels.EVENT_PROVIDER_SMTP,
                CommsProviderModels.STATUS_FAILED,
                null, email, null, errorCode, "Weekly family digest email dispatch failed"));
        return ChannelOutcome.FAILED;
    }

    private ChannelOutcome dispatchDigestSms(
            DataSource ds,
            LocalDate friday,
            DigestDispatchCandidate candidate,
            RenderedWeeklyDigest rendered,
            DigestSummaryCounts counts) {
        if (digestService.findDigestRun(
                ds, friday, candidate.studentId(), candidate.guardianId(), DigestRunChannel.SMS).isPresent()) {
            return ChannelOutcome.ALREADY_RECORDED;
        }

        String phone = candidate.normalizedPhoneE164();
        boolean optedOut = candidate.smsOptedOut()
                || (phone != null && complianceGuard.optOutService().isOptedOut(ds, OutreachChannel.SMS, phone));
        if (phone == null || optedOut) {
            digestService.recordDigestRun(
                    ds, friday, candidate.schoolId(), candidate.studentId(), candidate.guardianId(),
                    candidate.language(), DigestRunChannel.SMS,
                    phone == null ? "sms:missing:guardian:" + candidate.guardianId() : phone,
                    DigestRunStatus.SKIPPED_OPTED_OUT, counts, null);
            if (phone != null && optedOut) {
                recordCommsEvent(ds, new CommsDeliveryEventCommand(
                        CommsProviderModels.CHANNEL_SMS,
                        CommsProviderModels.EVENT_PROVIDER_NONE,
                        CommsProviderModels.STATUS_SUPPRESSED_OPT_OUT,
                        null, phone, null, OutreachComplianceGuard.CODE_SUPPRESSED_CARRIER_STOP,
                        "Weekly family digest SMS suppressed by TCPA opt-out"));
            }
            return ChannelOutcome.SKIPPED_OPTED_OUT;
        }

        if (smsSender == null) {
            digestService.recordDigestRun(
                    ds, friday, candidate.schoolId(), candidate.studentId(), candidate.guardianId(),
                    candidate.language(), DigestRunChannel.SMS, phone,
                    DigestRunStatus.FAILED, counts, null);
            recordCommsEvent(ds, new CommsDeliveryEventCommand(
                    CommsProviderModels.CHANNEL_SMS,
                    CommsProviderModels.EVENT_PROVIDER_NONE,
                    CommsProviderModels.STATUS_FAILED,
                    null, phone, null, ERROR_SMS_PROVIDER_UNAVAILABLE,
                    "No SmsOutreachSender available for weekly family digest"));
            return ChannelOutcome.FAILED;
        }

        OutreachSendResult result = sendSmsSafely(new OutreachSendRequest(
                0L, 0L, OutreachChannel.SMS, phone, rendered.subject(), rendered.smsSummary(), false));
        if (result.sent()) {
            digestService.recordDigestRun(
                    ds, friday, candidate.schoolId(), candidate.studentId(), candidate.guardianId(),
                    candidate.language(), DigestRunChannel.SMS, phone,
                    DigestRunStatus.SENT, counts, result.providerMessageId());
            recordCommsEvent(ds, new CommsDeliveryEventCommand(
                    CommsProviderModels.CHANNEL_SMS,
                    CommsProviderModels.EVENT_PROVIDER_TWILIO,
                    CommsProviderModels.STATUS_SENT,
                    result.providerMessageId(), phone, null, null, null));
            return ChannelOutcome.SENT;
        }

        String errorCode = result.errorCode() != null ? result.errorCode() : "sms_send_failed";
        digestService.recordDigestRun(
                ds, friday, candidate.schoolId(), candidate.studentId(), candidate.guardianId(),
                candidate.language(), DigestRunChannel.SMS, phone,
                DigestRunStatus.FAILED, counts, null);
        recordCommsEvent(ds, new CommsDeliveryEventCommand(
                CommsProviderModels.CHANNEL_SMS,
                CommsProviderModels.EVENT_PROVIDER_TWILIO,
                CommsProviderModels.STATUS_FAILED,
                null, phone, null, errorCode, "Weekly family digest SMS dispatch failed"));
        return ChannelOutcome.FAILED;
    }

    // ---- Internal Quiet-Hours Message Flush Execution --------------------------------------------------

    private QuietFlushSummary executeQuietFlushBatch(DataSource ds, String districtSlug, Instant now) {
        var due = messagingService.listDueDeferredNotifications(ds, now, quietFlushBatchSize);
        if (due.isEmpty()) {
            return new QuietFlushSummary(0, 0, 0, 0, 0, 0);
        }

        int sent = 0;
        int suppressedOptOut = 0;
        int portalOnly = 0;
        int redeferred = 0;
        int failed = 0;

        for (DeferredNotificationItem item : due) {
            try {
                if (item.senderRole() == SenderRole.STAFF) {
                    if (complianceGuard.settings().isQuietHours(now)) {
                        Instant nextAllowed = complianceGuard.settings().nextAllowedInstant(now);
                        messagingService.markNotificationStatus(
                                ds, null, item.messageId(), MessageNotifyStatus.DEFERRED_QUIET_HOURS, nextAllowed);
                        redeferred++;
                        continue;
                    }
                    FlushOutcome outcome = flushGuardianNotification(ds, item);
                    switch (outcome) {
                        case SENT -> sent++;
                        case SUPPRESSED_OPT_OUT -> suppressedOptOut++;
                        case PORTAL_ONLY -> portalOnly++;
                        case FAILED -> failed++;
                    }
                } else {
                    FlushOutcome outcome = flushStaffNotification(ds, item);
                    switch (outcome) {
                        case SENT -> sent++;
                        case SUPPRESSED_OPT_OUT -> suppressedOptOut++;
                        case PORTAL_ONLY -> portalOnly++;
                        case FAILED -> failed++;
                    }
                }
            } catch (RuntimeException ex) {
                log.warn(
                        "Failed to flush deferred messageId={} threadId={} in district={}: {}",
                        item.messageId(), item.threadId(), districtSlug, ex.getClass().getSimpleName());
                messagingService.markNotificationStatus(ds, null, item.messageId(), MessageNotifyStatus.FAILED, null);
                failed++;
            }
        }

        log.info(
                "Quiet-hours message flush complete for district={} due={} sent={} optedOut={} portalOnly={} redeferred={} failed={}",
                districtSlug, due.size(), sent, suppressedOptOut, portalOnly, redeferred, failed);
        return new QuietFlushSummary(due.size(), sent, suppressedOptOut, portalOnly, redeferred, failed);
    }

    private enum FlushOutcome {
        SENT,
        SUPPRESSED_OPT_OUT,
        PORTAL_ONLY,
        FAILED
    }

    private FlushOutcome flushGuardianNotification(DataSource ds, DeferredNotificationItem item) {
        FamilyDigestPreference pref =
                preferenceService.getEffectivePreference(ds, item.guardianId(), item.studentId());
        if (pref.deliveryChannel() == DigestDeliveryChannel.PORTAL_ONLY) {
            messagingService.markNotificationStatus(ds, null, item.messageId(), MessageNotifyStatus.PORTAL_ONLY, null);
            return FlushOutcome.PORTAL_ONLY;
        }

        String email = item.recipientEmail();
        boolean emailOptedOut = email != null
                && complianceGuard.optOutService().isOptedOut(ds, OutreachChannel.EMAIL, email);
        boolean emailDeliverable = email != null && !emailOptedOut;

        String phone = item.recipientPhoneE164();
        boolean smsRequested = pref.deliveryChannel() == DigestDeliveryChannel.EMAIL_AND_SMS;
        boolean smsOptedOut = item.smsOptedOut()
                || (phone != null && complianceGuard.optOutService().isOptedOut(ds, OutreachChannel.SMS, phone));
        boolean smsDeliverable = smsRequested && phone != null && !smsOptedOut;

        if (!emailDeliverable && !smsDeliverable) {
            if (emailOptedOut || (smsRequested && smsOptedOut)) {
                if (email != null && emailOptedOut) {
                    recordCommsEvent(ds, new CommsDeliveryEventCommand(
                            CommsProviderModels.CHANNEL_EMAIL_OUTREACH,
                            CommsProviderModels.EVENT_PROVIDER_NONE,
                            CommsProviderModels.STATUS_SUPPRESSED_OPT_OUT,
                            null, email, null, OutreachComplianceGuard.CODE_SUPPRESSED_OPT_OUT,
                            "Deferred family message email suppressed by opt-out"));
                }
                if (smsRequested && phone != null && smsOptedOut) {
                    recordCommsEvent(ds, new CommsDeliveryEventCommand(
                            CommsProviderModels.CHANNEL_SMS,
                            CommsProviderModels.EVENT_PROVIDER_NONE,
                            CommsProviderModels.STATUS_SUPPRESSED_OPT_OUT,
                            null, phone, null, OutreachComplianceGuard.CODE_SUPPRESSED_CARRIER_STOP,
                            "Deferred family message SMS suppressed by TCPA opt-out"));
                }
                messagingService.markNotificationStatus(
                        ds, null, item.messageId(), MessageNotifyStatus.SUPPRESSED_OPT_OUT, null);
                return FlushOutcome.SUPPRESSED_OPT_OUT;
            }
            messagingService.markNotificationStatus(ds, null, item.messageId(), MessageNotifyStatus.PORTAL_ONLY, null);
            return FlushOutcome.PORTAL_ONLY;
        }

        String notificationBody = selectNotificationBody(item);
        boolean anySent = false;

        if (emailDeliverable) {
            if (emailSender != null) {
                OutreachSendResult emailResult = sendEmailSafely(new OutreachSendRequest(
                        item.messageId(), item.threadId(), OutreachChannel.EMAIL,
                        email, item.subject(), notificationBody, false));
                if (emailResult.sent()) {
                    anySent = true;
                    recordCommsEvent(ds, new CommsDeliveryEventCommand(
                            CommsProviderModels.CHANNEL_EMAIL_OUTREACH,
                            CommsProviderModels.EVENT_PROVIDER_SMTP,
                            CommsProviderModels.STATUS_SENT,
                            emailResult.providerMessageId(), email, null, null, null));
                } else {
                    recordCommsEvent(ds, new CommsDeliveryEventCommand(
                            CommsProviderModels.CHANNEL_EMAIL_OUTREACH,
                            CommsProviderModels.EVENT_PROVIDER_SMTP,
                            CommsProviderModels.STATUS_FAILED,
                            null, email, null, emailResult.errorCode(),
                            "Deferred family message email dispatch failed"));
                }
            } else {
                recordCommsEvent(ds, new CommsDeliveryEventCommand(
                        CommsProviderModels.CHANNEL_EMAIL_OUTREACH,
                        CommsProviderModels.EVENT_PROVIDER_NONE,
                        CommsProviderModels.STATUS_FAILED,
                        null, email, null, ERROR_EMAIL_PROVIDER_UNAVAILABLE,
                        "No EmailOutreachSender available for quiet-hours flush"));
            }
        }

        if (smsDeliverable) {
            if (smsSender != null) {
                OutreachSendResult smsResult = sendSmsSafely(new OutreachSendRequest(
                        item.messageId(), item.threadId(), OutreachChannel.SMS,
                        phone, item.subject(), truncateSms(notificationBody), false));
                if (smsResult.sent()) {
                    anySent = true;
                    recordCommsEvent(ds, new CommsDeliveryEventCommand(
                            CommsProviderModels.CHANNEL_SMS,
                            CommsProviderModels.EVENT_PROVIDER_TWILIO,
                            CommsProviderModels.STATUS_SENT,
                            smsResult.providerMessageId(), phone, null, null, null));
                } else {
                    recordCommsEvent(ds, new CommsDeliveryEventCommand(
                            CommsProviderModels.CHANNEL_SMS,
                            CommsProviderModels.EVENT_PROVIDER_TWILIO,
                            CommsProviderModels.STATUS_FAILED,
                            null, phone, null, smsResult.errorCode(),
                            "Deferred family message SMS dispatch failed"));
                }
            } else {
                recordCommsEvent(ds, new CommsDeliveryEventCommand(
                        CommsProviderModels.CHANNEL_SMS,
                        CommsProviderModels.EVENT_PROVIDER_NONE,
                        CommsProviderModels.STATUS_FAILED,
                        null, phone, null, ERROR_SMS_PROVIDER_UNAVAILABLE,
                        "No SmsOutreachSender available for quiet-hours flush"));
            }
        }

        if (anySent) {
            messagingService.markNotificationStatus(ds, null, item.messageId(), MessageNotifyStatus.SENT, null);
            return FlushOutcome.SENT;
        }
        messagingService.markNotificationStatus(ds, null, item.messageId(), MessageNotifyStatus.FAILED, null);
        return FlushOutcome.FAILED;
    }

    private FlushOutcome flushStaffNotification(DataSource ds, DeferredNotificationItem item) {
        String staffEmail = item.recipientEmail();
        if (staffEmail == null || staffEmail.isBlank()) {
            messagingService.markNotificationStatus(ds, null, item.messageId(), MessageNotifyStatus.PORTAL_ONLY, null);
            return FlushOutcome.PORTAL_ONLY;
        }
        if (emailSender == null) {
            recordCommsEvent(ds, new CommsDeliveryEventCommand(
                    CommsProviderModels.CHANNEL_EMAIL_OUTREACH,
                    CommsProviderModels.EVENT_PROVIDER_NONE,
                    CommsProviderModels.STATUS_FAILED,
                    null, staffEmail, null, ERROR_EMAIL_PROVIDER_UNAVAILABLE,
                    "No EmailOutreachSender available for staff quiet-hours flush"));
            messagingService.markNotificationStatus(ds, null, item.messageId(), MessageNotifyStatus.FAILED, null);
            return FlushOutcome.FAILED;
        }

        OutreachSendResult result = sendEmailSafely(new OutreachSendRequest(
                item.messageId(), item.threadId(), OutreachChannel.EMAIL,
                staffEmail, item.subject(), selectNotificationBody(item), false));
        if (result.sent()) {
            recordCommsEvent(ds, new CommsDeliveryEventCommand(
                    CommsProviderModels.CHANNEL_EMAIL_OUTREACH,
                    CommsProviderModels.EVENT_PROVIDER_SMTP,
                    CommsProviderModels.STATUS_SENT,
                    result.providerMessageId(), staffEmail, null, null, null));
            messagingService.markNotificationStatus(ds, null, item.messageId(), MessageNotifyStatus.SENT, null);
            return FlushOutcome.SENT;
        }

        recordCommsEvent(ds, new CommsDeliveryEventCommand(
                CommsProviderModels.CHANNEL_EMAIL_OUTREACH,
                CommsProviderModels.EVENT_PROVIDER_SMTP,
                CommsProviderModels.STATUS_FAILED,
                null, staffEmail, null, result.errorCode(),
                "Deferred staff reply email dispatch failed"));
        messagingService.markNotificationStatus(ds, null, item.messageId(), MessageNotifyStatus.FAILED, null);
        return FlushOutcome.FAILED;
    }

    // ---- Transport & Support Helpers -------------------------------------------------------------------

    private OutreachSendResult sendEmailSafely(OutreachSendRequest request) {
        try {
            OutreachSendResult result = emailSender.sendEmail(request);
            return result == null ? OutreachSendResult.permanentFailure("null_send_result") : result;
        } catch (RuntimeException ex) {
            log.warn("Email transport exception during messaging worker dispatch: {}", ex.getClass().getSimpleName());
            return OutreachSendResult.retryableFailure(ERROR_TRANSPORT_EXCEPTION);
        }
    }

    private OutreachSendResult sendSmsSafely(OutreachSendRequest request) {
        try {
            OutreachSendResult result = smsSender.sendSms(request);
            return result == null ? OutreachSendResult.permanentFailure("null_send_result") : result;
        } catch (RuntimeException ex) {
            log.warn("SMS transport exception during messaging worker dispatch: {}", ex.getClass().getSimpleName());
            return OutreachSendResult.retryableFailure(ERROR_TRANSPORT_EXCEPTION);
        }
    }

    private void recordCommsEvent(DataSource ds, CommsDeliveryEventCommand command) {
        if (deliveryEventService == null) {
            return;
        }
        try {
            deliveryEventService.recordEvent(ds, command);
        } catch (RuntimeException ex) {
            log.warn("Could not record anonymized comms delivery event: {}", ex.getClass().getSimpleName());
        }
    }

    private static DigestRunChannel primaryRunChannel(DigestDeliveryChannel deliveryChannel) {
        if (deliveryChannel == DigestDeliveryChannel.PORTAL_ONLY) {
            return DigestRunChannel.PORTAL_ONLY;
        }
        return DigestRunChannel.EMAIL;
    }

    private static String recipientHashKey(DigestDispatchCandidate candidate, DigestRunChannel channel) {
        return switch (channel) {
            case EMAIL -> candidate.normalizedEmail() != null
                    ? candidate.normalizedEmail()
                    : "email:guardian:" + candidate.guardianId();
            case SMS -> candidate.normalizedPhoneE164() != null
                    ? candidate.normalizedPhoneE164()
                    : "sms:guardian:" + candidate.guardianId();
            case PORTAL_ONLY -> "portal:guardian:" + candidate.guardianId();
        };
    }

    private static String selectNotificationBody(DeferredNotificationItem item) {
        if (item.translatedBody() != null && !item.translatedBody().isBlank()) {
            return item.translatedBody();
        }
        return item.originalBody();
    }

    private static String truncateSms(String body) {
        if (body == null) {
            return "";
        }
        String clean = body.trim();
        return clean.length() <= 320 ? clean : clean.substring(0, 317) + "...";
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
