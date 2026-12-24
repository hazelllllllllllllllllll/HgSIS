package org.hydrogen.domain.outreach.provider;

import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachComplianceGuard.ComplianceDecision;
import org.hydrogen.domain.outreach.OutreachDestinationNormalizer;
import org.hydrogen.domain.outreach.OutreachPriority;
import org.hydrogen.domain.outreach.OutreachSendRequest;
import org.hydrogen.domain.outreach.OutreachSendResult;
import org.hydrogen.domain.outreach.SmsOutreachSender;
import org.hydrogen.domain.outreach.VoiceCallProvider;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.CommsDeliveryEventCommand;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TestDispatchResult;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioRuntimeConfig;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioSendOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Production SMS &amp; Voice sender implementing {@link SmsOutreachSender} and {@link VoiceCallProvider}
 * by delegating HTTP transport to an optional {@link TwilioTransportPort} wired in {@code hydrogen-app}.
 *
 * <p>Keeps {@code hydrogen-domain} completely free of compile-time imports from the separate
 * Twilio telephony module. Enforces {@link OutreachComplianceGuard} on direct test SMS
 * dispatches (including carrier STOP and quiet hours) and logs anonymized delivery events into
 * {@code dbo.comms_delivery_events} (SHA-256 recipient hash only; zero plaintext phone numbers).
 */
public class TwilioCommsSender implements SmsOutreachSender, VoiceCallProvider {

    private static final Logger log = LoggerFactory.getLogger(TwilioCommsSender.class);

    private final CommsAccessService accessService;
    private final CommsProviderConfigService configService;
    private final CommsDeliveryEventService eventService;
    private final OutreachComplianceGuard complianceGuard;
    private final ObjectProvider<TwilioTransportPort> transportPortProvider;
    private final ObjectProvider<TenantPoolManager> poolsProvider;

    public TwilioCommsSender(
            CommsAccessService accessService,
            CommsProviderConfigService configService,
            CommsDeliveryEventService eventService,
            OutreachComplianceGuard complianceGuard,
            ObjectProvider<TwilioTransportPort> transportPortProvider,
            ObjectProvider<TenantPoolManager> poolsProvider) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.configService = Objects.requireNonNull(configService, "configService");
        this.eventService = Objects.requireNonNull(eventService, "eventService");
        this.complianceGuard = Objects.requireNonNull(complianceGuard, "complianceGuard");
        this.transportPortProvider = transportPortProvider;
        this.poolsProvider = poolsProvider;
    }

    @Override
    public String providerId() {
        return "twilio-comms-sender";
    }

    @Override
    public OutreachSendResult sendSms(OutreachSendRequest request) {
        Objects.requireNonNull(request, "request");
        ResolvedTenant resolved = resolveCurrentTenant();
        return sendSms(resolved.ds(), resolved.slug(), request);
    }

    /** Direct overload for unit/integration tests supplying a district {@link DataSource} explicitly. */
    public OutreachSendResult sendSms(DataSource ds, String districtSlug, OutreachSendRequest request) {
        Objects.requireNonNull(request, "request");
        return dispatch(ds, districtSlug, request, false);
    }

    @Override
    public OutreachSendResult placeCall(OutreachSendRequest request) {
        Objects.requireNonNull(request, "request");
        ResolvedTenant resolved = resolveCurrentTenant();
        return placeCall(resolved.ds(), resolved.slug(), request);
    }

    /** Direct overload for unit/integration tests supplying a district {@link DataSource} explicitly. */
    public OutreachSendResult placeCall(DataSource ds, String districtSlug, OutreachSendRequest request) {
        Objects.requireNonNull(request, "request");
        return dispatch(ds, districtSlug, request, true);
    }

    /**
     * Dispatches a compliance-checked test SMS from the communications admin console, recording
     * either suppression or live Twilio outcome into {@code dbo.comms_delivery_events} and
     * {@code dbo.comms_provider_configs.last_test_*}.
     */
    public TestDispatchResult sendTestSms(
            DataSource ds, String districtSlug, String districtDisplayName, long actorUserId, String recipientPhone) {
        Objects.requireNonNull(ds, "ds");
        accessService.requireTestSendAccess(ds, actorUserId);

        Optional<String> normalizedOpt = OutreachDestinationNormalizer.normalizePhone(recipientPhone);
        if (normalizedOpt.isEmpty()) {
            return new TestDispatchResult(false, null, CommsProviderModels.STATUS_FAILED,
                    "Enter a valid recipient phone number in E.164 or 10-digit US format.");
        }
        String toE164 = normalizedOpt.get();

        // Mandatory TCPA STOP and quiet-hours compliance check before any live SMS attempt.
        ComplianceDecision decision = complianceGuard.evaluate(
                ds, OutreachChannel.SMS, toE164, OutreachPriority.ROUTINE, false);
        if (!decision.allowed()) {
            String eventStatus = OutreachComplianceGuard.STATUS_SUPPRESSED_QUIET_HOURS.equals(decision.dbStatus())
                    ? CommsProviderModels.STATUS_SUPPRESSED_QUIET_HOURS
                    : CommsProviderModels.STATUS_SUPPRESSED_OPT_OUT;
            String summary = OutreachComplianceGuard.STATUS_SUPPRESSED_QUIET_HOURS.equals(decision.dbStatus())
                    ? "Test SMS suppressed by district quiet hours."
                    : "Test SMS suppressed because the recipient number has an active SMS opt-out.";
            eventService.recordEvent(ds, new CommsDeliveryEventCommand(
                    CommsProviderModels.CHANNEL_SMS,
                    CommsProviderModels.EVENT_PROVIDER_NONE,
                    eventStatus,
                    null,
                    toE164,
                    null,
                    decision.errorCode(),
                    summary));
            configService.recordTestOutcome(ds, actorUserId, CommsProviderModels.PROVIDER_TWILIO, false, summary);
            return new TestDispatchResult(false, null, eventStatus, summary);
        }

        Optional<TwilioRuntimeConfig> cfgOpt = configService.resolveEffectiveTwilioConfig(ds, districtSlug);
        TwilioTransportPort port = transportPortProvider == null ? null : transportPortProvider.getIfAvailable();
        if (cfgOpt.isEmpty() || port == null) {
            String msg = cfgOpt.isEmpty()
                    ? "Enable and save Twilio credentials before sending a test SMS."
                    : "Twilio transport bridge is not installed in this deployment.";
            eventService.recordEvent(ds, new CommsDeliveryEventCommand(
                    CommsProviderModels.CHANNEL_TEST,
                    CommsProviderModels.EVENT_PROVIDER_NONE,
                    CommsProviderModels.STATUS_FAILED,
                    null,
                    toE164,
                    null,
                    "sms_provider_unavailable",
                    msg));
            configService.recordTestOutcome(ds, actorUserId, CommsProviderModels.PROVIDER_TWILIO, false, msg);
            return new TestDispatchResult(false, null, CommsProviderModels.STATUS_FAILED, msg);
        }

        TwilioRuntimeConfig cfg = cfgOpt.get();
        String label = (districtDisplayName == null || districtDisplayName.isBlank())
                ? "District Portal"
                : districtDisplayName.trim();
        String body = label + " SMS verification test. Reply STOP to opt out or HELP for help.";

        TwilioSendOutcome outcome = port.sendSms(cfg, districtSlug, toE164, body, false);
        String summary = outcome.ok()
                ? "Test SMS accepted by Twilio."
                : (outcome.errorSummary() == null || outcome.errorSummary().isBlank()
                        ? "Twilio test SMS failed (" + outcome.errorCode() + ")."
                        : outcome.errorSummary());

        eventService.recordEvent(ds, new CommsDeliveryEventCommand(
                CommsProviderModels.CHANNEL_TEST,
                cfg.providerSource(),
                outcome.ok() ? CommsProviderModels.STATUS_SENT : CommsProviderModels.STATUS_FAILED,
                outcome.providerSid(),
                toE164,
                outcome.httpStatus(),
                outcome.errorCode(),
                summary));
        configService.recordTestOutcome(ds, actorUserId, CommsProviderModels.PROVIDER_TWILIO, outcome.ok(), summary);

        return new TestDispatchResult(
                outcome.ok(),
                outcome.providerSid(),
                outcome.ok() ? CommsProviderModels.STATUS_SENT : CommsProviderModels.STATUS_FAILED,
                summary);
    }

    private OutreachSendResult dispatch(
            DataSource ds, String districtSlug, OutreachSendRequest request, boolean voice) {
        String eventChannel = voice ? CommsProviderModels.CHANNEL_VOICE : CommsProviderModels.CHANNEL_SMS;
        String unavailableCode = voice ? "voice_provider_unavailable" : "sms_provider_unavailable";

        Optional<TwilioRuntimeConfig> cfgOpt = configService.resolveEffectiveTwilioConfig(ds, districtSlug);
        TwilioTransportPort port = transportPortProvider == null ? null : transportPortProvider.getIfAvailable();
        if (cfgOpt.isEmpty() || port == null) {
            recordIfPossible(ds, new CommsDeliveryEventCommand(
                    eventChannel,
                    CommsProviderModels.EVENT_PROVIDER_NONE,
                    CommsProviderModels.STATUS_FAILED,
                    null,
                    request.destination(),
                    null,
                    unavailableCode,
                    "Twilio provider is not enabled or transport bridge is absent."));
            return OutreachSendResult.permanentFailure(unavailableCode);
        }

        TwilioRuntimeConfig cfg = cfgOpt.get();
        String slug = (districtSlug == null || districtSlug.isBlank()) ? "default" : districtSlug;
        TwilioSendOutcome outcome = voice
                ? port.placeVoiceCall(cfg, slug, request.destination(), request.body(), request.emergency())
                : port.sendSms(cfg, slug, request.destination(), request.body(), request.emergency());

        recordIfPossible(ds, new CommsDeliveryEventCommand(
                eventChannel,
                cfg.providerSource(),
                outcome.ok() ? CommsProviderModels.STATUS_SENT : CommsProviderModels.STATUS_FAILED,
                outcome.providerSid(),
                request.destination(),
                outcome.httpStatus(),
                outcome.errorCode(),
                outcome.errorSummary()));

        if (outcome.ok()) {
            return OutreachSendResult.success(outcome.providerSid());
        }
        return outcome.retryable()
                ? OutreachSendResult.retryableFailure(outcome.errorCode())
                : OutreachSendResult.permanentFailure(outcome.errorCode());
    }

    private void recordIfPossible(DataSource ds, CommsDeliveryEventCommand cmd) {
        if (ds != null) {
            try {
                eventService.recordEvent(ds, cmd);
            } catch (RuntimeException ex) {
                log.warn("Unable to append Twilio comms delivery event (channel={} status={})",
                        cmd.channel(), cmd.status(), ex);
            }
        }
    }

    private ResolvedTenant resolveCurrentTenant() {
        Optional<TenantDescriptor> bound = TenantContext.current();
        TenantPoolManager pools = poolsProvider == null ? null : poolsProvider.getIfAvailable();
        if (bound.isPresent()) {
            TenantDescriptor t = bound.get();
            return new ResolvedTenant(t.slug(), pools == null ? null : pools.primaryFor(t));
        }
        return new ResolvedTenant(null, null);
    }

    private record ResolvedTenant(String slug, DataSource ds) {}
}
