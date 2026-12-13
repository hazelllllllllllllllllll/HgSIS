package org.hydrogen.voice.relay;

import java.util.Optional;
import tools.jackson.databind.JsonNode;

/**
 * Callback hook for Twilio ConversationRelay JSON frames after relay token verification.
 */
public interface ConversationRelaySessionListener {

    ConversationRelaySessionListener NO_OP = new ConversationRelaySessionListener() {};

    default void onSetup(RelayTokenService.RelayTokenClaims claims, String callSid, JsonNode frame) {}

    default Optional<RelayReply> onPrompt(
            RelayTokenService.RelayTokenClaims claims, String voicePrompt, JsonNode frame) {
        return Optional.empty();
    }

    default void onInterrupt(
            RelayTokenService.RelayTokenClaims claims, String utteranceUntilInterrupt, JsonNode frame) {}

    default Optional<RelayReply> onDtmf(
            RelayTokenService.RelayTokenClaims claims, String digit, JsonNode frame) {
        return Optional.empty();
    }
}
