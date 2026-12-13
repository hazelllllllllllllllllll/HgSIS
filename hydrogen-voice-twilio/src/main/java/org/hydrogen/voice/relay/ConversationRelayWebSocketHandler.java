package org.hydrogen.voice.relay;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Dedicated {@code roles=voice} Twilio ConversationRelay WebSocket handler.
 *
 * <ul>
 *   <li>Refuses new connections with {@link CloseStatus#GOING_AWAY} when draining.</li>
 *   <li>Verifies short-lived HMAC-signed relay tokens carrying {@code (districtSlug, callSid, exp)} fail-closed.</li>
 *   <li>Handles {@code setup}, {@code prompt}, {@code interrupt}, and {@code dtmf} JSON frames via Jackson 3.</li>
 *   <li>Guarantees single active-call decrement on close or transport error.</li>
 * </ul>
 */
@ConditionalOnHydrogenRole(HydrogenRole.VOICE)
public class ConversationRelayWebSocketHandler extends TextWebSocketHandler {

    private final VoiceDrainCoordinator drainCoordinator;
    private final RelayTokenService relayTokenService;
    private final ObjectMapper objectMapper;
    private final ConversationRelaySessionListener listener;
    private final Map<String, RelayTokenService.RelayTokenClaims> activeSessions = new ConcurrentHashMap<>();

    public ConversationRelayWebSocketHandler(
            VoiceDrainCoordinator drainCoordinator,
            RelayTokenService relayTokenService,
            ObjectMapper objectMapper) {
        this(drainCoordinator, relayTokenService, objectMapper, ConversationRelaySessionListener.NO_OP);
    }

    public ConversationRelayWebSocketHandler(
            VoiceDrainCoordinator drainCoordinator,
            RelayTokenService relayTokenService,
            ObjectMapper objectMapper,
            ConversationRelaySessionListener listener) {
        this.drainCoordinator = Objects.requireNonNull(drainCoordinator, "drainCoordinator is required");
        this.relayTokenService = Objects.requireNonNull(relayTokenService, "relayTokenService is required");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper is required");
        this.listener = Objects.requireNonNull(listener, "listener is required");
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        if (drainCoordinator.isDraining()) {
            session.close(CloseStatus.GOING_AWAY);
            return;
        }

        String token = extractQueryParam(session.getUri(), "token");
        Optional<RelayTokenService.RelayTokenClaims> verified = relayTokenService.verify(token);
        if (verified.isEmpty()) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }

        if (!drainCoordinator.tryAcquireCall()) {
            session.close(CloseStatus.GOING_AWAY);
            return;
        }

        activeSessions.put(session.getId(), verified.get());
        // If the remote side closed while we were validating and acquiring the call slot,
        // afterConnectionClosed may have already run before activeSessions.put — release cleanly now.
        if (!session.isOpen()) {
            releaseSession(session);
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        RelayTokenService.RelayTokenClaims claims = activeSessions.get(session.getId());
        if (claims == null) {
            if (session.isOpen()) {
                session.close(CloseStatus.POLICY_VIOLATION);
            }
            return;
        }

        JsonNode frame;
        try {
            frame = objectMapper.readTree(message.getPayload());
        } catch (RuntimeException ex) {
            return;
        }
        if (frame == null || !frame.isObject() || !frame.hasNonNull("type")) {
            return;
        }

        String type = frame.get("type").asString();
        switch (type) {
            case "setup" -> {
                String callSid = frame.hasNonNull("callSid") ? frame.get("callSid").asString() : claims.callSid();
                if (!claims.callSid().equals(callSid)) {
                    releaseSession(session);
                    if (session.isOpen()) {
                        session.close(CloseStatus.POLICY_VIOLATION);
                    }
                    return;
                }
                listener.onSetup(claims, callSid, frame);
            }
            case "prompt" -> {
                if (frame.has("last") && !frame.get("last").asBoolean(true)) {
                    return;
                }
                String voicePrompt = frame.hasNonNull("voicePrompt") ? frame.get("voicePrompt").asString() : "";
                Optional<RelayReply> reply = listener.onPrompt(claims, voicePrompt, frame);
                if (reply.isPresent()) {
                    sendReply(session, reply.get());
                }
            }
            case "interrupt" -> {
                String utterance = frame.hasNonNull("utteranceUntilInterrupt")
                        ? frame.get("utteranceUntilInterrupt").asString()
                        : "";
                listener.onInterrupt(claims, utterance, frame);
            }
            case "dtmf" -> {
                String digit = frame.hasNonNull("digit") ? frame.get("digit").asString().trim() : "";
                Optional<RelayReply> reply = listener.onDtmf(claims, digit, frame);
                if (reply.isPresent()) {
                    sendReply(session, reply.get());
                }
            }
            default -> {
                // Ignore unrecognized frames per Twilio ConversationRelay forward-compatibility rules.
            }
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) throws Exception {
        releaseSession(session);
        if (session.isOpen()) {
            session.close(CloseStatus.SERVER_ERROR);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        releaseSession(session);
    }

    private void releaseSession(WebSocketSession session) {
        if (activeSessions.remove(session.getId()) != null) {
            drainCoordinator.releaseCall();
        }
    }

    private void sendReply(WebSocketSession session, RelayReply reply) throws IOException {
        if (!session.isOpen()) {
            return;
        }
        Map<String, Object> textFrame = new LinkedHashMap<>();
        textFrame.put("type", "text");
        textFrame.put("token", reply.text() == null ? "" : reply.text());
        textFrame.put("last", true);
        if (reply.endSession()) {
            textFrame.put("interruptible", false);
        }
        session.sendMessage(new TextMessage(objectMapper.writeValueAsString(textFrame)));

        if (reply.endSession()) {
            session.sendMessage(new TextMessage(objectMapper.writeValueAsString(Map.of("type", "end"))));
        }
    }

    private static String extractQueryParam(URI uri, String name) {
        if (uri == null || uri.getRawQuery() == null || uri.getRawQuery().isEmpty()) {
            return null;
        }
        for (String pair : uri.getRawQuery().split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
            if (name.equals(key)) {
                return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }
}
