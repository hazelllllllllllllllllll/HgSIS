package org.hydrogen.comms;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.outreach.provider.CommsAccessService;
import org.hydrogen.domain.outreach.provider.CommsDeliveryEventService;
import org.hydrogen.domain.outreach.provider.CommsProviderConfigService;
import org.hydrogen.domain.outreach.provider.CommsProviderModels;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioRuntimeConfig;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioSendOutcome;
import org.hydrogen.domain.outreach.provider.SmtpCommsSender;
import org.hydrogen.domain.outreach.provider.SmtpWireClient;
import org.hydrogen.domain.outreach.provider.TwilioTransportPort;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies {@link TwilioCommsBridgeConfig}: loopback HTTP dispatch over {@code TwilioRestTransport}
 * for SMS and Voice, retryable vs. permanent failure mapping, and {@link OtpDelivery} bean
 * precedence so {@code ConformanceOtpStore} is never collided with under the {@code conformance} profile.
 */
class TwilioCommsBridgeTest {

    private static final String SID = "AC1234567890abcdef1234567890abcdef";
    private static final String TOKEN = "bridge-test-auth-token-998877";

    @Test
    void twilioRestTransportBridgeDispatchesSmsVoiceAndMapsErrorsAgainstLoopbackServer() throws IOException {
        AtomicReference<String> lastPath = new AtomicReference<>();
        AtomicReference<String> lastAuth = new AtomicReference<>();
        AtomicReference<String> lastBody = new AtomicReference<>();
        AtomicInteger responseStatus = new AtomicInteger(201);
        AtomicReference<String> responseJson = new AtomicReference<>("{\"sid\":\"SM1122334455\"}");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/2010-04-01/Accounts/", exchange -> {
            lastPath.set(exchange.getRequestURI().getPath());
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] payload = responseJson.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(responseStatus.get(), payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            TwilioTransportPort bridge = new TwilioCommsBridgeConfig.TwilioRestTransportBridge(
                    JsonMapper.builder().build());
            TwilioRuntimeConfig cfg = new TwilioRuntimeConfig(
                    CommsProviderModels.EVENT_PROVIDER_TWILIO,
                    SID, TOKEN, "+17345550100", "https://district.test", baseUrl);

            // 1. SMS dispatch
            TwilioSendOutcome smsOk = bridge.sendSms(cfg, "demo", "+17345550199", "Snow day alert", true);
            assertThat(smsOk.ok()).isTrue();
            assertThat(smsOk.providerSid()).isEqualTo("SM1122334455");
            assertThat(lastPath.get()).isEqualTo("/2010-04-01/Accounts/" + SID + "/Messages.json");
            String expectedAuth = "Basic " + Base64.getEncoder()
                    .encodeToString((SID + ":" + TOKEN).getBytes(StandardCharsets.UTF_8));
            assertThat(lastAuth.get()).isEqualTo(expectedAuth);
            assertThat(lastBody.get()).contains("To=%2B17345550199").contains("StatusCallback=");

            // 2. Voice call dispatch
            responseJson.set("{\"sid\":\"CA9988776655\"}");
            TwilioSendOutcome voiceOk = bridge.placeVoiceCall(cfg, "demo", "+17345550199", "Attendance call", false);
            assertThat(voiceOk.ok()).isTrue();
            assertThat(voiceOk.providerSid()).isEqualTo("CA9988776655");
            assertThat(lastPath.get()).isEqualTo("/2010-04-01/Accounts/" + SID + "/Calls.json");

            // 3. 503 error -> retryable failure
            responseStatus.set(503);
            responseJson.set("{}");
            TwilioSendOutcome retryable = bridge.sendSms(cfg, "demo", "+17345550199", "Retry me", false);
            assertThat(retryable.ok()).isFalse();
            assertThat(retryable.retryable()).isTrue();
            assertThat(retryable.httpStatus()).isEqualTo(503);

            // 4. 400 error -> permanent failure
            responseStatus.set(400);
            responseJson.set("{\"code\":21211,\"message\":\"Invalid To number\"}");
            TwilioSendOutcome permanent = bridge.sendSms(cfg, "demo", "+17345550199", "Bad num", false);
            assertThat(permanent.ok()).isFalse();
            assertThat(permanent.retryable()).isFalse();
            assertThat(permanent.errorCode()).isEqualTo("21211");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void otpDeliveryAdapterBacksOffInConformanceProfileAndRegistersInProduction() {
        new ApplicationContextRunner()
                .withUserConfiguration(MinimalSmtpSenderConfig.class, TwilioCommsBridgeConfig.class)
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(OtpDelivery.class);
                    assertThat(ctx).hasSingleBean(TwilioTransportPort.class);
                });

        // Under conformance profile with a conformance OtpDelivery present -> zero collision!
        new ApplicationContextRunner()
                .withPropertyValues("spring.profiles.active=conformance")
                .withUserConfiguration(
                        MinimalSmtpSenderConfig.class,
                        FakeConformanceOtpConfig.class,
                        TwilioCommsBridgeConfig.class)
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(OtpDelivery.class);
                    assertThat(ctx.getBean(OtpDelivery.class)).isSameAs(FakeConformanceOtpConfig.CONFORMANCE_OTP);
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class MinimalSmtpSenderConfig {
        @Bean
        SmtpCommsSender smtpCommsSender() {
            CommsAccessService access = new CommsAccessService();
            CommsProviderConfigService cfg = Mockito.mock(CommsProviderConfigService.class);
            CommsDeliveryEventService events = new CommsDeliveryEventService(access);
            return new SmtpCommsSender(access, cfg, events, new SmtpWireClient(), null, null);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class FakeConformanceOtpConfig {
        static final OtpDelivery CONFORMANCE_OTP = (slug, email, code) -> {};

        @Bean
        OtpDelivery conformanceOtpDelivery() {
            return CONFORMANCE_OTP;
        }
    }
}
