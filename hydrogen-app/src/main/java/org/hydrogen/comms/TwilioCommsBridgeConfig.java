package org.hydrogen.comms;

import java.net.URI;
import java.util.Objects;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioRuntimeConfig;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioSendOutcome;
import org.hydrogen.domain.outreach.provider.SmtpCommsSender;
import org.hydrogen.domain.outreach.provider.TwilioTransportPort;
import org.hydrogen.voice.twilio.OutreachChannel;
import org.hydrogen.voice.twilio.OutreachMessage;
import org.hydrogen.voice.twilio.Priority;
import org.hydrogen.voice.twilio.TransportResult;
import org.hydrogen.voice.twilio.TwilioRestTransport;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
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
