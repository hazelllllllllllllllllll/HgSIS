package org.hydrogen.voice.relay;

import java.time.Clock;
import java.time.Duration;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import tools.jackson.databind.ObjectMapper;

/**
 * Spring configuration for the dedicated {@code roles=voice} ConversationRelay WebSocket
 * and load-balancer drain readiness probe.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.VOICE)
@ConditionalOnProperty(name = "hydrogen.voice.relay-token-secret")
public class VoiceRelayConfiguration {

    public static final String CONVERSATION_RELAY_PATH = "/webhooks/twilio/conversation-relay";

    @Bean
    @ConditionalOnMissingBean
    public VoiceDrainCoordinator voiceDrainCoordinator() {
        return new VoiceDrainCoordinator();
    }

    @Bean
    SmartLifecycle voiceDrainLifecycle(
            VoiceDrainCoordinator drainCoordinator,
            @Value("${hydrogen.voice.drain-timeout-ms:5000}") long drainTimeoutMs) {
        return new SmartLifecycle() {
            private volatile boolean running;

            @Override
            public void start() {
                running = true;
            }

            @Override
            public void stop() {
                drainCoordinator.beginDrain();
                try {
                    drainCoordinator.awaitDrained(Duration.ofMillis(Math.max(0L, drainTimeoutMs)));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } finally {
                    running = false;
                }
            }

            @Override
            public boolean isRunning() {
                return running;
            }

            @Override
            public int getPhase() {
                return Integer.MAX_VALUE;
            }
        };
    }

    @Bean
    @ConditionalOnMissingBean
    public VoiceReadinessController voiceReadinessController(VoiceDrainCoordinator drainCoordinator) {
        return new VoiceReadinessController(drainCoordinator);
    }

    @Bean
    @ConditionalOnMissingBean
    public RelayTokenService relayTokenService(
            @Value("${hydrogen.voice.relay-token-secret}") String relayTokenSecret,
            ObjectProvider<Clock> clockProvider,
            ObjectProvider<ObjectMapper> objectMapperProvider) {
        return new RelayTokenService(
                relayTokenSecret,
                clockProvider.getIfAvailable(Clock::systemUTC),
                objectMapperProvider.getIfAvailable(ObjectMapper::new));
    }

    @Bean
    @ConditionalOnMissingBean
    public ConversationRelayWebSocketHandler conversationRelayWebSocketHandler(
            VoiceDrainCoordinator drainCoordinator,
            RelayTokenService relayTokenService,
            ObjectProvider<ObjectMapper> objectMapperProvider,
            ObjectProvider<ConversationRelaySessionListener> listenerProvider) {
        return new ConversationRelayWebSocketHandler(
                drainCoordinator,
                relayTokenService,
                objectMapperProvider.getIfAvailable(ObjectMapper::new),
                listenerProvider.getIfAvailable(() -> ConversationRelaySessionListener.NO_OP));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebSocket
    @ConditionalOnHydrogenRole(HydrogenRole.VOICE)
    @ConditionalOnProperty(name = "hydrogen.voice.relay-token-secret")
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    static class VoiceRelayWebSocketMappingConfig implements WebSocketConfigurer {

        private final ConversationRelayWebSocketHandler handler;

        VoiceRelayWebSocketMappingConfig(ConversationRelayWebSocketHandler handler) {
            this.handler = handler;
        }

        @Override
        public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
            registry.addHandler(handler, CONVERSATION_RELAY_PATH);
        }
    }
}
