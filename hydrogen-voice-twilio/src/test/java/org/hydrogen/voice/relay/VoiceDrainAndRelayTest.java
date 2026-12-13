package org.hydrogen.voice.relay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class VoiceDrainAndRelayTest {

    private static final Instant NOW = Instant.parse("2026-12-13T15:00:00Z");
    private static final String SECRET = "test-relay-hmac-secret-key-32-bytes!";

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void readinessEndpointFlipsFrom200To503ImmediatelyOnDrain() throws Exception {
        VoiceDrainCoordinator coordinator = new VoiceDrainCoordinator();
        VoiceReadinessController controller = new VoiceReadinessController(coordinator);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

        assertThat(coordinator.tryAcquireCall()).isTrue();
        mockMvc.perform(get("/healthz/ready"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.activeCalls").value(1));

        coordinator.beginDrain();

        mockMvc.perform(get("/healthz/ready"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("DRAINING"))
                .andExpect(jsonPath("$.activeCalls").value(1));

        coordinator.releaseCall();
        mockMvc.perform(get("/healthz/ready"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("DRAINING"))
                .andExpect(jsonPath("$.activeCalls").value(0));
    }

    @Test
    void rejectsNewWebSocketConnectionsWithGoingAwayWhenDraining() throws Exception {
        VoiceDrainCoordinator coordinator = new VoiceDrainCoordinator();
        RelayTokenService tokenService = new RelayTokenService(SECRET, Clock.fixed(NOW, ZoneOffset.UTC), objectMapper);
        ConversationRelayWebSocketHandler handler =
                new ConversationRelayWebSocketHandler(coordinator, tokenService, objectMapper);

        coordinator.beginDrain();

        String validToken = tokenService.issue("plymouth-canton", "CA12345", Duration.ofMinutes(5));
        WebSocketSession session = mockSession("ws-drain-1", validToken);

        handler.afterConnectionEstablished(session);

        verify(session).close(CloseStatus.GOING_AWAY);
        assertThat(coordinator.activeCalls()).isZero();
    }

    @Test
    void rejectsMissingTamperedExpiredAndMissingDistrictRelayTokensFailClosed() throws Exception {
        VoiceDrainCoordinator coordinator = new VoiceDrainCoordinator();
        Clock fixedClock = Clock.fixed(NOW, ZoneOffset.UTC);
        RelayTokenService tokenService = new RelayTokenService(SECRET, fixedClock, objectMapper);
        ConversationRelayWebSocketHandler handler =
                new ConversationRelayWebSocketHandler(coordinator, tokenService, objectMapper);

        // 1. Missing token
        WebSocketSession missingSession = mock(WebSocketSession.class);
        when(missingSession.getId()).thenReturn("ws-missing");
        when(missingSession.getUri()).thenReturn(URI.create("wss://sis.example.org/webhooks/twilio/conversation-relay"));
        when(missingSession.isOpen()).thenReturn(true);
        handler.afterConnectionEstablished(missingSession);
        verify(missingSession).close(CloseStatus.POLICY_VIOLATION);

        // 2. Tampered token
        String validToken = tokenService.issue("plymouth-canton", "CA12345", Duration.ofMinutes(5));
        String tamperedToken = validToken.substring(0, validToken.length() - 2) + "AA";
        WebSocketSession tamperedSession = mockSession("ws-tampered", tamperedToken);
        handler.afterConnectionEstablished(tamperedSession);
        verify(tamperedSession).close(CloseStatus.POLICY_VIOLATION);

        // 3. Expired token
        RelayTokenService earlierIssuer =
                new RelayTokenService(SECRET, Clock.fixed(NOW.minusSeconds(600), ZoneOffset.UTC), objectMapper);
        String expiredToken = earlierIssuer.issue("plymouth-canton", "CA12345", Duration.ofSeconds(60));
        WebSocketSession expiredSession = mockSession("ws-expired", expiredToken);
        handler.afterConnectionEstablished(expiredSession);
        verify(expiredSession).close(CloseStatus.POLICY_VIOLATION);

        // 4. Token with blank districtSlug rejected directly by RelayTokenService
        String blankDistrictToken = tokenService.issueRawForTest("", "CA12345", NOW.plusSeconds(300));
        WebSocketSession blankDistrictSession = mockSession("ws-blank-district", blankDistrictToken);
        handler.afterConnectionEstablished(blankDistrictSession);
        verify(blankDistrictSession).close(CloseStatus.POLICY_VIOLATION);

        assertThat(coordinator.activeCalls()).isZero();
    }

    @Test
    void handlesConversationRelayFramesAndTracksActiveCallsAcrossCloseAndTransportError() throws Exception {
        VoiceDrainCoordinator coordinator = new VoiceDrainCoordinator();
        RelayTokenService tokenService = new RelayTokenService(SECRET, Clock.fixed(NOW, ZoneOffset.UTC), objectMapper);
        List<String> events = new ArrayList<>();
        ConversationRelaySessionListener listener = new ConversationRelaySessionListener() {
            @Override
            public void onSetup(RelayTokenService.RelayTokenClaims claims, String callSid, JsonNode frame) {
                events.add("setup:" + claims.districtSlug() + ":" + callSid);
            }

            @Override
            public Optional<RelayReply> onPrompt(
                    RelayTokenService.RelayTokenClaims claims, String voicePrompt, JsonNode frame) {
                events.add("prompt:" + voicePrompt);
                return Optional.of(new RelayReply("Noted, thank you.", false));
            }

            @Override
            public void onInterrupt(
                    RelayTokenService.RelayTokenClaims claims, String utteranceUntilInterrupt, JsonNode frame) {
                events.add("interrupt:" + utteranceUntilInterrupt);
            }

            @Override
            public Optional<RelayReply> onDtmf(
                    RelayTokenService.RelayTokenClaims claims, String digit, JsonNode frame) {
                events.add("dtmf:" + digit);
                return Optional.of(new RelayReply("Goodbye.", true));
            }
        };

        ConversationRelayWebSocketHandler handler =
                new ConversationRelayWebSocketHandler(coordinator, tokenService, objectMapper, listener);

        String token = tokenService.issue("plymouth-canton", "CA999", Duration.ofMinutes(5));
        WebSocketSession session = mockSession("ws-active-1", token);

        handler.afterConnectionEstablished(session);
        assertThat(coordinator.activeCalls()).isEqualTo(1);
        verify(session, never()).close(any());

        handler.handleMessage(session, new TextMessage("{\"type\":\"setup\",\"callSid\":\"CA999\"}"));
        handler.handleMessage(session, new TextMessage("{\"type\":\"prompt\",\"voicePrompt\":\"She is sick\",\"last\":true}"));
        handler.handleMessage(session, new TextMessage("{\"type\":\"interrupt\",\"utteranceUntilInterrupt\":\"Noted\"}"));
        handler.handleMessage(session, new TextMessage("{\"type\":\"dtmf\",\"digit\":\"2\"}"));

        assertThat(events).containsExactly(
                "setup:plymouth-canton:CA999",
                "prompt:She is sick",
                "interrupt:Noted",
                "dtmf:2");

        ArgumentCaptor<TextMessage> sentCaptor = ArgumentCaptor.forClass(TextMessage.class);
        verify(session, org.mockito.Mockito.times(3)).sendMessage(sentCaptor.capture());
        List<String> payloads = sentCaptor.getAllValues().stream().map(TextMessage::getPayload).toList();
        assertThat(payloads.get(0)).contains("\"type\":\"text\"").contains("Noted, thank you.");
        assertThat(payloads.get(1)).contains("\"type\":\"text\"").contains("Goodbye.");
        assertThat(payloads.get(2)).contains("\"type\":\"end\"");

        // Transport error followed by close must decrement activeCalls exactly once
        handler.handleTransportError(session, new RuntimeException("socket reset"));
        assertThat(coordinator.activeCalls()).isZero();
        handler.afterConnectionClosed(session, CloseStatus.SERVER_ERROR);
        assertThat(coordinator.activeCalls()).isZero();
    }

    @Test
    void conditionalOnHydrogenRoleVoiceExcludesVoiceBeansWhenRolesIsWeb() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(VoiceRelayConfiguration.class)
                .withPropertyValues("hydrogen.voice.relay-token-secret=" + SECRET);

        runner.withPropertyValues("hydrogen.roles=web").run(ctx -> {
            assertThat(ctx).doesNotHaveBean(VoiceReadinessController.class);
            assertThat(ctx).doesNotHaveBean(ConversationRelayWebSocketHandler.class);
            assertThat(ctx).doesNotHaveBean(VoiceDrainCoordinator.class);
        });

        runner.withPropertyValues("hydrogen.roles=voice").run(ctx -> {
            assertThat(ctx).hasSingleBean(VoiceReadinessController.class);
            assertThat(ctx).hasSingleBean(ConversationRelayWebSocketHandler.class);
            assertThat(ctx).hasSingleBean(VoiceDrainCoordinator.class);
        });
    }

    private static WebSocketSession mockSession(String id, String token) {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(id);
        when(session.getUri()).thenReturn(
                URI.create("wss://sis.example.org/webhooks/twilio/conversation-relay?token=" + token));
        when(session.isOpen()).thenReturn(true);
        return session;
    }
}
