package org.hydrogen.domain.outreach;

/**
 * Pluggable outbound voice callout SPI discovered strictly via {@link java.util.ServiceLoader} or
 * Spring {@code ObjectProvider<VoiceCallProvider>} so external telephony JARs (such as Twilio) remain
 * physically removable without recompiling {@code hydrogen-domain}, {@code hydrogen-web}, or {@code hydrogen-worker}.
 */
public interface VoiceCallProvider {

    default String providerId() {
        return getClass().getSimpleName();
    }

    OutreachSendResult placeCall(OutreachSendRequest request);
}
