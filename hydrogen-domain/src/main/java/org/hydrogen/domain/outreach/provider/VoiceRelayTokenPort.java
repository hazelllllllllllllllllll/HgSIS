package org.hydrogen.domain.outreach.provider;

/**
 * Thin domain port enabling {@code hydrogen-web} to mint short-lived HMAC-signed Twilio
 * ConversationRelay WebSocket tokens without introducing any compile dependency on
 * {@code hydrogen-voice-twilio}.
 */
public interface VoiceRelayTokenPort {

    /**
     * Issues a short-lived HMAC-signed ConversationRelay token bound to {@code (districtSlug, callSid)}.
     *
     * @throws IllegalStateException if ConversationRelay is not enabled on this deployment
     */
    String issueRelayToken(String districtSlug, String callSid);

    /** Returns {@code true} when ConversationRelay WebSocket sessions are enabled and ready. */
    boolean isRelayEnabled();
}
