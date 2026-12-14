package org.hydrogen.worker.outreach;

import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.outreach.EmailOutreachSender;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachComplianceGuard.ComplianceDecision;
import org.hydrogen.domain.outreach.OutreachPriority;
import org.hydrogen.domain.outreach.OutreachSendRequest;
import org.hydrogen.domain.outreach.OutreachSendResult;
import org.hydrogen.domain.outreach.SmsOutreachSender;
import org.hydrogen.domain.outreach.VoiceCallProvider;
import org.hydrogen.spi.OutreachProvider;
import org.hydrogen.spi.OutreachProvider.Channel;
import org.hydrogen.spi.OutreachProvider.OutreachMessage;
import org.hydrogen.spi.OutreachProvider.OutreachReceipt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Dispatches queued {@code dbo.outreach_deliveries} rows through pluggable {@link EmailOutreachSender},
 * {@link SmsOutreachSender}, {@link VoiceCallProvider}, or {@link OutreachProvider} SPI implementations
 * discovered strictly via Spring {@code ObjectProvider} or {@link ServiceLoader}.
 *
 * <p>Carries zero compile-time or runtime dependency on {@code hydrogen-voice-twilio}. When no
 * {@link VoiceCallProvider} (or {@link OutreachProvider} supporting {@code VOICE}) is installed on the
 * classpath, voice deliveries degrade cleanly to {@code status = 'failed'} with
 * {@code error_code = 'voice_provider_unavailable'} without crashing the worker or blocking email/SMS.
 */
public class OutreachDeliveryWorker {

    public static final int DEFAULT_MAX_ATTEMPTS = 3;
    public static final int DEFAULT_BATCH_SIZE = 100;

    public static final String ERROR_VOICE_PROVIDER_UNAVAILABLE = "voice_provider_unavailable";
    public static final String ERROR_SMS_PROVIDER_UNAVAILABLE = "sms_provider_unavailable";
    public static final String ERROR_EMAIL_PROVIDER_UNAVAILABLE = "email_provider_unavailable";
    public static final String ERROR_DISPATCH_EXCEPTION = "dispatch_exception";

    /** Prefix of the per-district application lock that serialises dispatchers. */
    public static final String DISPATCH_LOCK_PREFIX = "outreach:dispatch:";

    public record DispatchBatchSummary(
            int processed,
            int sent,
            int retried,
            int suppressed,
            int failed,
            int broadcastsCompleted) {

        /** What a dispatch that did not run (another dispatcher held the district's lock) reports. */
        public static final DispatchBatchSummary NOT_RUN = new DispatchBatchSummary(0, 0, 0, 0, 0, 0);
    }

    private record QueuedDeliveryRow(
            long deliveryId,
            long broadcastId,
            Long studentId,
            Long guardianId,
            OutreachChannel channel,
            String destination,
            int attemptCount,
            String title,
            String bodyText,
            OutreachPriority priority) {}

    private record LinkSnapshot(
            boolean ended, Boolean educationalRights, String flagsJson, String studentStatus) {}

    private static final Logger log = LoggerFactory.getLogger(OutreachDeliveryWorker.class);

    private final AppLockService locks = new AppLockService();
    private final OutreachComplianceGuard complianceGuard;
    private final EmailOutreachSender explicitEmailSender;
    private final SmsOutreachSender explicitSmsSender;
    private final VoiceCallProvider explicitVoiceProvider;
    private final List<OutreachProvider> explicitSpiProviders;
    private final ClassLoader spiClassLoader;
    private final int maxAttempts;
    private final int batchSize;

    public OutreachDeliveryWorker(
            OutreachComplianceGuard complianceGuard,
            EmailOutreachSender explicitEmailSender,
            SmsOutreachSender explicitSmsSender,
            VoiceCallProvider explicitVoiceProvider,
            List<OutreachProvider> explicitSpiProviders,
            ClassLoader spiClassLoader,
            int maxAttempts,
            int batchSize) {
        this.complianceGuard = Objects.requireNonNull(complianceGuard, "complianceGuard");
        this.explicitEmailSender = explicitEmailSender;
        this.explicitSmsSender = explicitSmsSender;
        this.explicitVoiceProvider = explicitVoiceProvider;
        this.explicitSpiProviders = explicitSpiProviders == null ? List.of() : List.copyOf(explicitSpiProviders);
        this.spiClassLoader = spiClassLoader;
        if (maxAttempts < 1 || maxAttempts > 10) {
            throw new IllegalArgumentException("maxAttempts must be between 1 and 10, not " + maxAttempts);
        }
        if (batchSize < 1 || batchSize > 1000) {
            throw new IllegalArgumentException("batchSize must be between 1 and 1000, not " + batchSize);
        }
        this.maxAttempts = maxAttempts;
        this.batchSize = batchSize;
    }

    public static OutreachDeliveryWorker withServiceLoaderOnly(
            OutreachComplianceGuard complianceGuard,
            ClassLoader classLoader,
            int maxAttempts) {
        return new OutreachDeliveryWorker(
                complianceGuard, null, null, null, List.of(), classLoader, maxAttempts, DEFAULT_BATCH_SIZE);
    }

    public boolean isVoiceProviderAvailable() {
        return resolveVoiceSender().isPresent();
    }

    /**
     * Processes up to {@code batchSize} queued deliveries for due broadcasts in the given district database.
     *
     * <p>Only one dispatcher per district database runs at a time: the batch holds the SQL Server application
     * lock {@code outreach:dispatch:<districtSlug>}, so an overlapping recurring sweep and one-time dispatch
     * task never send the same row twice. A dispatcher that finds the lock taken does nothing and returns
     * {@link DispatchBatchSummary#NOT_RUN}; the next sweep picks up whatever is still queued. Every status write
     * also carries {@code AND status = 'queued'}, so a row can leave {@code queued} only once.
     */
    public DispatchBatchSummary dispatchPending(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        String lockKey = DISPATCH_LOCK_PREFIX + TenantContext.current().map(t -> t.slug()).orElse("default");
        try {
            return locks.withTransactionLock(ds, lockKey, 0, lockJdbc ->
                    // The lock lives in the transaction opened above. Suspend it while the batch runs, so each
                    // status write commits on its own the moment its message is sent, and a late failure can
                    // never roll back rows that were already sent.
                    outsideTransaction(ds).execute(status -> runBatch(ds)));
        } catch (AppLockService.LockNotAcquiredException busy) {
            log.debug("Outreach dispatch skipped: another dispatcher holds {}", lockKey);
            return DispatchBatchSummary.NOT_RUN;
        }
    }

    private static TransactionTemplate outsideTransaction(DataSource ds) {
        TransactionTemplate template = new TransactionTemplate(new DataSourceTransactionManager(ds));
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        return template;
    }

    private DispatchBatchSummary runBatch(DataSource ds) {
        JdbcClient jdbc = JdbcClient.create(ds);
        Instant now = complianceGuard.settings().nowInstant();

        // Promote due scheduled broadcasts to sending.
        jdbc.sql("""
                UPDATE dbo.outreach_broadcasts
                SET status = N'sending', updated_at = SYSUTCDATETIME()
                WHERE status = N'scheduled'
                  AND (scheduled_for IS NULL OR scheduled_for <= ?)
                """)
                .param(Timestamp.from(now))
                .update();

        List<QueuedDeliveryRow> due = jdbc.sql("SELECT TOP (" + batchSize + ") " + """
                d.id, d.broadcast_id, d.student_id, d.guardian_id, d.channel,
                d.destination_e164_or_email, d.attempt_count,
                b.title, b.body_text, b.priority
                FROM dbo.outreach_deliveries d
                JOIN dbo.outreach_broadcasts b ON b.id = d.broadcast_id
                WHERE d.status = N'queued'
                  AND b.status = N'sending'
                  AND (b.scheduled_for IS NULL OR b.scheduled_for <= ?)
                ORDER BY CASE WHEN b.priority = N'emergency' THEN 0
                              WHEN b.priority = N'attendance' THEN 1
                              ELSE 2 END,
                         d.id ASC
                """)
                .param(Timestamp.from(now))
                .query((rs, n) -> {
                    long studentVal = rs.getLong("student_id");
                    Long studentId = rs.wasNull() ? null : studentVal;
                    long guardianVal = rs.getLong("guardian_id");
                    Long guardianId = rs.wasNull() ? null : guardianVal;
                    return new QueuedDeliveryRow(
                            rs.getLong("id"),
                            rs.getLong("broadcast_id"),
                            studentId,
                            guardianId,
                            OutreachChannel.fromString(rs.getString("channel")),
                            rs.getString("destination_e164_or_email"),
                            rs.getInt("attempt_count"),
                            rs.getString("title"),
                            rs.getString("body_text"),
                            OutreachPriority.fromString(rs.getString("priority")));
                })
                .list();

        int sent = 0;
        int retried = 0;
        int suppressed = 0;
        int failed = 0;

        for (QueuedDeliveryRow row : due) {
            Outcome outcome;
            try {
                outcome = processOne(ds, jdbc, row);
            } catch (RuntimeException ex) {
                // One bad row must never wedge the batch behind it.
                log.error("Outreach delivery {} could not be processed", row.deliveryId(), ex);
                outcome = quarantine(jdbc, row);
            }
            switch (outcome) {
                case SENT -> sent++;
                case RETRIED -> retried++;
                case SUPPRESSED -> suppressed++;
                case FAILED -> failed++;
                case SKIPPED -> { }
            }
        }

        int completed = finalizeSendingBroadcastsWithNoQueuedDeliveries(jdbc);
        return new DispatchBatchSummary(due.size(), sent, retried, suppressed, failed, completed);
    }

    /** Takes a row that threw out of the queue so it cannot be picked first on every later sweep. */
    private static Outcome quarantine(JdbcClient jdbc, QueuedDeliveryRow row) {
        try {
            return markFailed(jdbc, row.deliveryId(), row.attemptCount() + 1, ERROR_DISPATCH_EXCEPTION)
                    ? Outcome.FAILED
                    : Outcome.SKIPPED;
        } catch (RuntimeException secondary) {
            log.error("Outreach delivery {} could not be marked failed", row.deliveryId(), secondary);
            return Outcome.SKIPPED;
        }
    }

    private enum Outcome { SENT, RETRIED, SUPPRESSED, FAILED, SKIPPED }

    private Outcome processOne(DataSource ds, JdbcClient jdbc, QueuedDeliveryRow row) {
        // Re-verify the student, the guardian link, custody and notification flags right before sending.
        boolean linkChannelOptOut = false;
        if (row.studentId() != null && row.guardianId() != null) {
            Optional<LinkSnapshot> linkOpt = loadLinkSnapshot(jdbc, row.studentId(), row.guardianId());
            if (linkOpt.isEmpty()) {
                return suppress(jdbc, row, OutreachComplianceGuard.CODE_GUARDIAN_LINK_MISSING);
            }
            LinkSnapshot snap = linkOpt.get();
            if (!"active".equals(snap.studentStatus())) {
                return suppress(jdbc, row, OutreachComplianceGuard.CODE_STUDENT_INACTIVE);
            }
            if (!complianceGuard.isGuardianLinkContactable(
                    snap.ended(), snap.flagsJson(), snap.educationalRights(), row.priority())) {
                String code = !snap.ended() && OutreachComplianceGuard.hasMalformedFlags(snap.flagsJson())
                        ? OutreachComplianceGuard.CODE_LINK_FLAGS_MALFORMED
                        : OutreachComplianceGuard.CODE_CUSTODY_RESTRICTED;
                return suppress(jdbc, row, code);
            }
            linkChannelOptOut = OutreachComplianceGuard.hasLinkChannelOptOut(snap.flagsJson(), row.channel());
        }

        ComplianceDecision decision = complianceGuard.evaluate(
                ds, row.channel(), row.destination(), row.priority(), linkChannelOptOut);
        if (!decision.allowed()) {
            if (OutreachComplianceGuard.STATUS_FAILED.equals(decision.dbStatus())) {
                return markFailed(jdbc, row.deliveryId(), row.attemptCount() + 1, decision.errorCode())
                        ? Outcome.FAILED
                        : Outcome.SKIPPED;
            }
            return markSuppressed(jdbc, row.deliveryId(), decision.dbStatus(), decision.errorCode())
                    ? Outcome.SUPPRESSED
                    : Outcome.SKIPPED;
        }

        OutreachSendRequest request = new OutreachSendRequest(
                row.deliveryId(),
                row.broadcastId(),
                row.channel(),
                decision.normalizedDestination(),
                row.title(),
                row.bodyText(),
                row.priority().isEmergency());

        OutreachSendResult sendResult = invokeProvider(request);
        int nextAttempt = row.attemptCount() + 1;

        if (sendResult.sent()) {
            int updated = jdbc.sql("""
                    UPDATE dbo.outreach_deliveries
                    SET status = N'sent',
                        provider_message_id = ?,
                        attempt_count = ?,
                        error_code = NULL,
                        sent_at = SYSUTCDATETIME(),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND status = N'queued'
                    """)
                    .params(nullableText(sendResult.providerMessageId()), nextAttempt, row.deliveryId())
                    .update();
            return updated > 0 ? Outcome.SENT : Outcome.SKIPPED;
        }

        if (sendResult.retryable() && nextAttempt < maxAttempts) {
            int updated = jdbc.sql("""
                    UPDATE dbo.outreach_deliveries
                    SET status = N'queued',
                        attempt_count = ?,
                        error_code = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND status = N'queued'
                    """)
                    .params(nextAttempt, nullableText(sendResult.errorCode()), row.deliveryId())
                    .update();
            return updated > 0 ? Outcome.RETRIED : Outcome.SKIPPED;
        }

        return markFailed(jdbc, row.deliveryId(), nextAttempt, sendResult.errorCode())
                ? Outcome.FAILED
                : Outcome.SKIPPED;
    }

    private static Outcome suppress(JdbcClient jdbc, QueuedDeliveryRow row, String errorCode) {
        return markSuppressed(jdbc, row.deliveryId(), OutreachComplianceGuard.STATUS_SUPPRESSED_OPT_OUT, errorCode)
                ? Outcome.SUPPRESSED
                : Outcome.SKIPPED;
    }

    private OutreachSendResult invokeProvider(OutreachSendRequest request) {
        try {
            return switch (request.channel()) {
                case EMAIL -> resolveEmailSender()
                        .map(sender -> sender.sendEmail(request))
                        .orElseGet(() -> {
                            log.warn("No EmailOutreachSender or OutreachProvider(EMAIL) available for broadcast {}",
                                    request.broadcastId());
                            return OutreachSendResult.permanentFailure(ERROR_EMAIL_PROVIDER_UNAVAILABLE);
                        });
                case SMS -> resolveSmsSender()
                        .map(sender -> sender.sendSms(request))
                        .orElseGet(() -> {
                            log.warn("No SmsOutreachSender or OutreachProvider(SMS) available for broadcast {}",
                                    request.broadcastId());
                            return OutreachSendResult.permanentFailure(ERROR_SMS_PROVIDER_UNAVAILABLE);
                        });
                case VOICE -> resolveVoiceSender()
                        .map(provider -> provider.placeCall(request))
                        .orElseGet(() -> {
                            log.warn("No VoiceCallProvider JAR or OutreachProvider(VOICE) installed; degrading cleanly for broadcast {}",
                                    request.broadcastId());
                            return OutreachSendResult.permanentFailure(ERROR_VOICE_PROVIDER_UNAVAILABLE);
                        });
            };
        } catch (RuntimeException ex) {
            log.warn("Outreach transport exception on channel {} for delivery {}: {}",
                    request.channel(), request.deliveryId(), ex.getClass().getSimpleName());
            return OutreachSendResult.retryableFailure("transport_exception");
        }
    }

    private Optional<EmailOutreachSender> resolveEmailSender() {
        if (explicitEmailSender != null) {
            return Optional.of(explicitEmailSender);
        }
        Optional<EmailOutreachSender> spiBean = findSpiProvider(Channel.EMAIL)
                .map(p -> req -> adaptSpiSend(p, Channel.EMAIL, req));
        if (spiBean.isPresent()) {
            return spiBean;
        }
        Optional<EmailOutreachSender> loaded = loadFirstViaServiceLoader(EmailOutreachSender.class);
        if (loaded.isPresent()) {
            return loaded;
        }
        return loadSpiProviderViaServiceLoader(Channel.EMAIL)
                .map(p -> req -> adaptSpiSend(p, Channel.EMAIL, req));
    }

    private Optional<SmsOutreachSender> resolveSmsSender() {
        if (explicitSmsSender != null) {
            return Optional.of(explicitSmsSender);
        }
        Optional<SmsOutreachSender> spiBean = findSpiProvider(Channel.SMS)
                .map(p -> req -> adaptSpiSend(p, Channel.SMS, req));
        if (spiBean.isPresent()) {
            return spiBean;
        }
        Optional<SmsOutreachSender> loaded = loadFirstViaServiceLoader(SmsOutreachSender.class);
        if (loaded.isPresent()) {
            return loaded;
        }
        return loadSpiProviderViaServiceLoader(Channel.SMS)
                .map(p -> req -> adaptSpiSend(p, Channel.SMS, req));
    }

    private Optional<VoiceCallProvider> resolveVoiceSender() {
        if (explicitVoiceProvider != null) {
            return Optional.of(explicitVoiceProvider);
        }
        Optional<VoiceCallProvider> spiBean = findSpiProvider(Channel.VOICE)
                .map(p -> new VoiceCallProvider() {
                    @Override
                    public String providerId() {
                        return p.providerId();
                    }

                    @Override
                    public OutreachSendResult placeCall(OutreachSendRequest req) {
                        return adaptSpiSend(p, Channel.VOICE, req);
                    }
                });
        if (spiBean.isPresent()) {
            return spiBean;
        }
        Optional<VoiceCallProvider> loaded = loadFirstViaServiceLoader(VoiceCallProvider.class);
        if (loaded.isPresent()) {
            return loaded;
        }
        return loadSpiProviderViaServiceLoader(Channel.VOICE)
                .map(p -> new VoiceCallProvider() {
                    @Override
                    public String providerId() {
                        return p.providerId();
                    }

                    @Override
                    public OutreachSendResult placeCall(OutreachSendRequest req) {
                        return adaptSpiSend(p, Channel.VOICE, req);
                    }
                });
    }

    private Optional<OutreachProvider> findSpiProvider(Channel channel) {
        return explicitSpiProviders.stream()
                .filter(p -> p.channels() != null && p.channels().contains(channel))
                .findFirst();
    }

    private <T> Optional<T> loadFirstViaServiceLoader(Class<T> spiType) {
        if (spiClassLoader == null) {
            return Optional.empty();
        }
        try {
            var iter = ServiceLoader.load(spiType, spiClassLoader).iterator();
            if (iter.hasNext()) {
                return Optional.of(iter.next());
            }
        } catch (ServiceConfigurationError err) {
            log.warn("ServiceLoader failed while inspecting {}: {}", spiType.getSimpleName(), err.getMessage());
        }
        return Optional.empty();
    }

    private Optional<OutreachProvider> loadSpiProviderViaServiceLoader(Channel channel) {
        if (spiClassLoader == null) {
            return Optional.empty();
        }
        try {
            List<OutreachProvider> found = new ArrayList<>();
            for (OutreachProvider provider : ServiceLoader.load(OutreachProvider.class, spiClassLoader)) {
                if (provider.channels() != null && provider.channels().contains(channel)) {
                    found.add(provider);
                }
            }
            return found.stream().findFirst();
        } catch (ServiceConfigurationError err) {
            log.warn("ServiceLoader failed while inspecting OutreachProvider({}): {}", channel, err.getMessage());
            return Optional.empty();
        }
    }

    private static OutreachSendResult adaptSpiSend(
            OutreachProvider provider, Channel spiChannel, OutreachSendRequest req) {
        OutreachReceipt receipt = provider.send(
                new OutreachMessage(spiChannel, req.destination(), req.body(), req.emergency()));
        if (receipt == null) {
            // The provider may or may not have sent: never retry blind, a retry could text a family twice.
            return OutreachSendResult.permanentFailure("provider_no_receipt");
        }
        // QUEUED means the provider accepted the message for asynchronous delivery. It is accepted, so it is
        // recorded as sent and never retried. Only an explicit FAILED receipt is a failure, and it is final.
        return switch (receipt.status()) {
            case SENT, QUEUED -> OutreachSendResult.success(receipt.providerMessageId());
            case FAILED -> OutreachSendResult.permanentFailure("provider_reported_failure");
        };
    }

    private static Optional<LinkSnapshot> loadLinkSnapshot(JdbcClient jdbc, long studentId, long guardianId) {
        return jdbc.sql("""
                SELECT TOP (1) sg.ended_at, sg.educational_rights, sg.flags_json, s.status AS student_status
                FROM dbo.student_guardians sg
                JOIN dbo.students s ON s.id = sg.student_id
                WHERE sg.student_id = ? AND sg.guardian_id = ?
                ORDER BY CASE WHEN sg.ended_at IS NULL THEN 0 ELSE 1 END, sg.id DESC
                """)
                .params(studentId, guardianId)
                .query((rs, n) -> {
                    boolean rightsKnown = rs.getObject("educational_rights") != null;
                    boolean rights = rs.getBoolean("educational_rights");
                    return new LinkSnapshot(
                            rs.getTimestamp("ended_at") != null,
                            rightsKnown ? rights : null,
                            rs.getString("flags_json"),
                            rs.getString("student_status"));
                })
                .optional();
    }

    /** Moves a still-queued row to a suppressed status; false when another writer already moved it. */
    private static boolean markSuppressed(JdbcClient jdbc, long deliveryId, String status, String errorCode) {
        return jdbc.sql("""
                UPDATE dbo.outreach_deliveries
                SET status = ?, error_code = ?, updated_at = SYSUTCDATETIME()
                WHERE id = ? AND status = N'queued'
                """)
                .params(status, nullableText(errorCode), deliveryId)
                .update() > 0;
    }

    /** Moves a still-queued row to failed; false when another writer already moved it. */
    private static boolean markFailed(JdbcClient jdbc, long deliveryId, int attemptCount, String errorCode) {
        return jdbc.sql("""
                UPDATE dbo.outreach_deliveries
                SET status = N'failed',
                        attempt_count = ?,
                        error_code = ?,
                        updated_at = SYSUTCDATETIME()
                WHERE id = ? AND status = N'queued'
                """)
                .params(attemptCount, nullableText(errorCode), deliveryId)
                .update() > 0;
    }

    private static int finalizeSendingBroadcastsWithNoQueuedDeliveries(JdbcClient jdbc) {
        return jdbc.sql("""
                UPDATE b
                SET b.status = N'completed',
                    b.sent_at = COALESCE(b.sent_at, SYSUTCDATETIME()),
                    b.updated_at = SYSUTCDATETIME()
                FROM dbo.outreach_broadcasts b
                WHERE b.status = N'sending'
                  AND NOT EXISTS (
                      SELECT 1
                      FROM dbo.outreach_deliveries d
                      WHERE d.broadcast_id = b.id
                        AND d.status = N'queued'
                  )
                """)
                .update();
    }

    private static Object nullableText(String value) {
        if (value == null || value.isBlank()) {
            return new SqlParameterValue(Types.NVARCHAR, null);
        }
        String trimmed = value.trim();
        return trimmed.length() <= 128 ? trimmed : trimmed.substring(0, 128);
    }
}
