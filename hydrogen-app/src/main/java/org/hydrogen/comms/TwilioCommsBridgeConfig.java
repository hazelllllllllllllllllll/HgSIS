package org.hydrogen.comms;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.outreach.ContactOptOutService;
import org.hydrogen.domain.outreach.provider.CommsDeliveryEventService;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioRuntimeConfig;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioSendOutcome;
import org.hydrogen.domain.outreach.provider.SmtpCommsSender;
import org.hydrogen.domain.outreach.provider.TwilioTransportPort;
import org.hydrogen.domain.outreach.provider.VoiceRelayTokenPort;
import org.hydrogen.voice.relay.ConversationRelaySessionListener;
import org.hydrogen.voice.relay.RelayTokenService;
import org.hydrogen.voice.twilio.OutreachChannel;
import org.hydrogen.voice.twilio.OutreachMessage;
import org.hydrogen.voice.twilio.Priority;
import org.hydrogen.voice.twilio.SmsOptOutStore;
import org.hydrogen.voice.twilio.StopHelpProcessor;
import org.hydrogen.voice.twilio.TransportResult;
import org.hydrogen.voice.twilio.TwilioRestTransport;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Production assembly wiring in {@code hydrogen-app} bridging:
 * <ul>
 *   <li>{@link TwilioTransportPort} (domain interface) -&gt; {@link TwilioRestTransport} ({@code hydrogen-voice-twilio})
 *       without introducing any dependency on {@code hydrogen-voice-twilio} inside {@code hydrogen-domain},
 *       {@code hydrogen-web}, or {@code hydrogen-worker}.</li>
 *   <li>{@link OtpDelivery} -&gt; {@link SmtpCommsSender#asOtpDelivery()} guarded by
 *       {@code @Profile("!conformance")} and {@code @ConditionalOnMissingBean(OtpDelivery.class)} so
 *       {@code ConformanceOtpStore} always remains the active OTP capture bean in conformance runs.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class TwilioCommsBridgeConfig {

    private static final String RELAY_TOKEN_TTL_PROP = "hydrogen.voice.relay-token-ttl";
    private static final Duration DEFAULT_RELAY_TOKEN_TTL = Duration.ofMinutes(5);

    @Bean
    public TwilioTransportPort twilioTransportPort(ObjectProvider<ObjectMapper> objectMapperProvider) {
        ObjectMapper mapper = objectMapperProvider.getIfAvailable(() -> JsonMapper.builder().build());
        return new TwilioRestTransportBridge(mapper);
    }

    @Bean
    @Profile("!conformance")
    @ConditionalOnMissingBean(OtpDelivery.class)
    public OtpDelivery smtpOtpDelivery(SmtpCommsSender smtpCommsSender) {
        Objects.requireNonNull(smtpCommsSender, "smtpCommsSender");
        return smtpCommsSender.asOtpDelivery();
    }

    @Bean
    @ConditionalOnMissingBean(SmsOptOutStore.class)
    public SmsOptOutStore smsOptOutStore(
            ObjectProvider<TenantRegistry> registryProvider,
            ObjectProvider<TenantPoolManager> poolsProvider,
            ObjectProvider<ContactOptOutService> optOutServiceProvider) {
        return new DistrictDatabaseSmsOptOutStore(registryProvider, poolsProvider, optOutServiceProvider);
    }

    @Bean
    @ConditionalOnMissingBean(StopHelpProcessor.class)
    public StopHelpProcessor stopHelpProcessor(
            SmsOptOutStore smsOptOutStore,
            ObjectProvider<Clock> clockProvider) {
        Clock clock = clockProvider.orderedStream().findFirst().orElseGet(Clock::systemUTC);
        return new StopHelpProcessor(smsOptOutStore, clock);
    }

    @Bean
    @ConditionalOnMissingBean(ConversationRelaySessionListener.class)
    public ConversationRelaySessionListener conversationRelaySessionListener(
            ObjectProvider<TenantRegistry> registryProvider,
            ObjectProvider<TenantPoolManager> poolsProvider,
            ObjectProvider<ContactOptOutService> optOutServiceProvider,
            ObjectProvider<CommsDeliveryEventService> eventServiceProvider,
            ObjectProvider<Clock> clockProvider) {
        return new DistrictConversationRelayListener(
                registryProvider,
                poolsProvider,
                optOutServiceProvider,
                eventServiceProvider,
                clockProvider);
    }

    @Bean
    @ConditionalOnMissingBean(VoiceRelayTokenPort.class)
    public VoiceRelayTokenPort voiceRelayTokenPort(
            ObjectProvider<RelayTokenService> relayTokenServiceProvider,
            Environment environment) {
        Duration ttl = parseDuration(environment, RELAY_TOKEN_TTL_PROP, DEFAULT_RELAY_TOKEN_TTL);
        if (ttl.isZero() || ttl.isNegative()) {
            ttl = DEFAULT_RELAY_TOKEN_TTL;
        }
        return new RelayTokenServicePortBridge(relayTokenServiceProvider, ttl);
    }

    private static Duration parseDuration(Environment env, String key, Duration fallback) {
        if (env == null) {
            return fallback;
        }
        String raw = env.getProperty(key);
        return (raw == null || raw.isBlank()) ? fallback : DurationStyle.detectAndParse(raw.trim());
    }

    /** Bridges {@link VoiceRelayTokenPort} to optional {@link RelayTokenService} from {@code hydrogen-voice-twilio}. */
    static final class RelayTokenServicePortBridge implements VoiceRelayTokenPort {

        private final ObjectProvider<RelayTokenService> relayTokenServiceProvider;
        private final Duration tokenTtl;

        RelayTokenServicePortBridge(
                ObjectProvider<RelayTokenService> relayTokenServiceProvider,
                Duration tokenTtl) {
            this.relayTokenServiceProvider = Objects.requireNonNull(
                    relayTokenServiceProvider, "relayTokenServiceProvider");
            this.tokenTtl = Objects.requireNonNull(tokenTtl, "tokenTtl");
        }

        @Override
        public boolean isRelayEnabled() {
            return relayTokenServiceProvider.getIfAvailable() != null;
        }

        @Override
        public String issueRelayToken(String districtSlug, String callSid) {
            RelayTokenService service = relayTokenServiceProvider.getIfAvailable();
            if (service == null) {
                throw new IllegalStateException(
                        "ConversationRelay is not enabled; set hydrogen.voice.relay-token-secret on a voice node");
            }
            return service.issue(districtSlug, callSid, tokenTtl);
        }
    }

    /** Concrete {@link TwilioTransportPort} adapter over {@link TwilioRestTransport}. */
    static final class TwilioRestTransportBridge implements TwilioTransportPort {

        private final ObjectMapper objectMapper;

        TwilioRestTransportBridge(ObjectMapper objectMapper) {
            this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        }

        @Override
        public TwilioSendOutcome sendSms(
                TwilioRuntimeConfig config,
                String districtSlug,
                String toE164,
                String body,
                boolean emergency) {
            return dispatch(config, districtSlug, OutreachChannel.SMS, toE164, body, emergency);
        }

        @Override
        public TwilioSendOutcome placeVoiceCall(
                TwilioRuntimeConfig config,
                String districtSlug,
                String toE164,
                String body,
                boolean emergency) {
            return dispatch(config, districtSlug, OutreachChannel.VOICE, toE164, body, emergency);
        }

        private TwilioSendOutcome dispatch(
                TwilioRuntimeConfig config,
                String districtSlug,
                OutreachChannel channel,
                String toE164,
                String body,
                boolean emergency) {
            Objects.requireNonNull(config, "config");
            URI apiBase = (config.apiBaseUrl() == null || config.apiBaseUrl().isBlank())
                    ? TwilioRestTransport.DEFAULT_API_BASE
                    : URI.create(config.apiBaseUrl().trim());
            TwilioRestTransport transport = new TwilioRestTransport(
                    config.accountSid(),
                    config.authToken(),
                    config.fromPhoneE164(),
                    config.webhookBaseUrl(),
                    apiBase,
                    objectMapper);
            OutreachMessage msg = new OutreachMessage(
                    districtSlug == null || districtSlug.isBlank() ? "default" : districtSlug,
                    channel,
                    emergency ? Priority.EMERGENCY : Priority.ROUTINE,
                    toE164,
                    body);
            TransportResult result = transport.send(msg);
            if (result.ok()) {
                return TwilioSendOutcome.success(result.providerSid(), 201);
            }
            Integer httpStatus = parseHttpStatus(result.errorCode());
            boolean retryable = isRetryable(result.errorCode(), httpStatus);
            return TwilioSendOutcome.failure(httpStatus, result.errorCode(), result.errorMessage(), retryable);
        }

        private static Integer parseHttpStatus(String errorCode) {
            if (errorCode != null && errorCode.startsWith("http_")) {
                try {
                    return Integer.valueOf(errorCode.substring(5));
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
            return null;
        }

        private static boolean isRetryable(String errorCode, Integer httpStatus) {
            if ("network_error".equals(errorCode) || "interrupted".equals(errorCode)) {
                return true;
            }
            if (httpStatus != null) {
                return httpStatus == 429 || (httpStatus >= 500 && httpStatus < 600);
            }
            return false;
        }
    }
}
