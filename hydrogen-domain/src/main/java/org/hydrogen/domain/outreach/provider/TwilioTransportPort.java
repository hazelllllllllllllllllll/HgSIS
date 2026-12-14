package org.hydrogen.domain.outreach.provider;

import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioRuntimeConfig;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioSendOutcome;

/**
 * Provider-agnostic transport port implemented in {@code hydrogen-app} over
 * the separate Twilio REST transport module.
 *
 * <p>Keeps {@code hydrogen-domain} and {@code hydrogen-web} strictly decoupled from
 * {@code hydrogen-voice-twilio} so {@code VoiceModuleArchitectureTest} remains 100% green and
 * external telephony JARs remain physically removable.
 */
public interface TwilioTransportPort {

    TwilioSendOutcome sendSms(
            TwilioRuntimeConfig config,
            String districtSlug,
            String toE164,
            String body,
            boolean emergency);

    TwilioSendOutcome placeVoiceCall(
            TwilioRuntimeConfig config,
            String districtSlug,
            String toE164,
            String body,
            boolean emergency);
}
