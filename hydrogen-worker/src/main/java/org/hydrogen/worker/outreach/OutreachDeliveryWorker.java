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
import org.hydrogen.spi.OutreachProvider.DeliveryStatus;
import org.hydrogen.spi.OutreachProvider.OutreachMessage;
import org.hydrogen.spi.OutreachProvider.OutreachReceipt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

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

    public record DispatchBatchSummary(
            int processed,
            int sent,
            int retried,
            int suppressed,
            int failed,
            int broadcastsCompleted) {}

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

    private record LinkSnapshot(boolean ended, Boolean educationalRights, String flagsJson) {}

    private static final Logger log = LoggerFactory.getLogger(OutreachDeliveryWorker.class);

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
     */
    public DispatchBatchSummary dispatchPending(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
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
            Outcome outcome = processOne(ds, jdbc, row);
            switch (outcome) {
                case SENT -> sent++;
                case RETRIED -> retried++;
                case SUPPRESSED -> suppressed++;
                case FAILED -> failed++;
            }
        }

        int completed = finalizeSendingBroadcastsWithNoQueuedDeliveries(jdbc);
        return new DispatchBatchSummary(due.size(), sent, retried, suppressed, failed, completed);
    }

    private enum Outcome { SENT, RETRIED, SUPPRESSED, FAILED }

    private Outcome processOne(DataSource ds, JdbcClient jdbc, QueuedDeliveryRow row) {
        // Re-verify custody / notification flags right before outbound transmission.
        boolean linkChannelOptOut = false;
        if (row.studentId() != null && row.guardianId() != null) {
            Optional<LinkSnapshot> linkOpt = loadLinkSnapshot(jdbc, row.studentId(), row.guardianId());
            if (linkOpt.isPresent()) {
                LinkSnapshot snap = linkOpt.get();
                if (!complianceGuard.isGuardianLinkContactable(
                        snap.ended(), snap.flagsJson(), snap.educationalRights(), row.priority())) {
                    markSuppressed(jdbc, row.deliveryId(),
                            OutreachComplianceGuard.STATUS_SUPPRESSED_OPT_OUT,
                            OutreachComplianceGuard.CODE_CUSTODY_RESTRICTED);
                    return Outcome.SUPPRESSED;
                }
                linkChannelOptOut = OutreachComplianceGuard.hasLinkChannelOptOut(snap.flagsJson(), row.channel());
            }
        }

        ComplianceDecision decision = complianceGuard.evaluate(
                ds, row.channel(), row.destination(), row.priority(), linkChannelOptOut);
        if (!decision.allowed()) {
            if (OutreachComplianceGuard.STATUS_FAILED.equals(decision.dbStatus())) {
                markFailed(jdbc, row.deliveryId(), row.attemptCount() + 1, decision.errorCode());
                return Outcome.FAILED;
            }
            markSuppressed(jdbc, row.deliveryId(), decision.dbStatus(), decision.errorCode());
            return Outcome.SUPPRESSED;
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
            jdbc.sql("""
                    UPDATE dbo.outreach_deliveries
                    SET status = N'sent',
                        provider_message_id = ?,
                        attempt_count = ?,
                        error_code = NULL,
                        sent_at = SYSUTCDATETIME(),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)
                    .params(nullableText(sendResult.providerMessageId()), nextAttempt, row.deliveryId())
                    .update();
            return Outcome.SENT;
        }

        if (sendResult.retryable() && nextAttempt < maxAttempts) {
            jdbc.sql("""
                    UPDATE dbo.outreach_deliveries
                    SET status = N'queued',
                        attempt_count = ?,
                        error_code = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)
                    .params(nextAttempt, nullableText(sendResult.errorCode()), row.deliveryId())
                    .update();
            return Outcome.RETRIED;
        }

        markFailed(jdbc, row.deliveryId(), nextAttempt, sendResult.errorCode());
        return Outcome.FAILED;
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
        if (receipt != null && receipt.status() == DeliveryStatus.SENT) {
            return OutreachSendResult.success(receipt.providerMessageId());
        }
        return OutreachSendResult.retryableFailure("provider_reported_failure");
    }

    private static Optional<LinkSnapshot> loadLinkSnapshot(JdbcClient jdbc, long studentId, long guardianId) {
        return jdbc.sql("""
                SELECT TOP (1) ended_at, educational_rights, flags_json
                FROM dbo.student_guardians
                WHERE student_id = ? AND guardian_id = ?
                ORDER BY CASE WHEN ended_at IS NULL THEN 0 ELSE 1 END, id DESC
                """)
                .params(studentId, guardianId)
                .query((rs, n) -> {
                    boolean rightsKnown = rs.getObject("educational_rights") != null;
                    boolean rights = rs.getBoolean("educational_rights");
                    return new LinkSnapshot(
                            rs.getTimestamp("ended_at") != null,
                            rightsKnown ? rights : null,
                            rs.getString("flags_json"));
                })
                .optional();
    }

    private static void markSuppressed(JdbcClient jdbc, long deliveryId, String status, String errorCode) {
        jdbc.sql("""
                UPDATE dbo.outreach_deliveries
                SET status = ?, error_code = ?, updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)
                .params(status, nullableText(errorCode), deliveryId)
                .update();
    }

    private static void markFailed(JdbcClient jdbc, long deliveryId, int attemptCount, String errorCode) {
        jdbc.sql("""
                UPDATE dbo.outreach_deliveries
                SET status = N'failed',
                        attempt_count = ?,
                        error_code = ?,
                        updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)
                .params(attemptCount, nullableText(errorCode), deliveryId)
                .update();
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
