package org.hydrogen.webhooks.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** Locks in the egress posture of the underlying {@code HttpClient} and the small parsing helpers. */
class HttpWebhookDispatcherPostureTest {

    private static final Instant NOW = Instant.parse("2026-12-13T12:00:00Z");

    @Test
    void clientNeverFollowsRedirectsNeverUsesAProxyAndSpeaksHttp11() {
        try (HttpWebhookDispatcher dispatcher = new HttpWebhookDispatcher(WebhookUrlGuard.production(),
                Clock.fixed(NOW, ZoneOffset.UTC), HttpWebhookDispatcher.Config.defaults())) {
            HttpClient client = dispatcher.client();
            assertThat(client.followRedirects()).isEqualTo(HttpClient.Redirect.NEVER);
            assertThat(client.version()).isEqualTo(HttpClient.Version.HTTP_1_1);
            assertThat(client.connectTimeout()).contains(Duration.ofSeconds(5));
            assertThat(client.authenticator()).isEmpty();
            assertThat(client.cookieHandler()).isEmpty();
            assertThat(client.proxy()).isPresent();
            assertThat(client.proxy().orElseThrow().select(URI.create("https://hooks.example.com/")))
                    .containsExactly(Proxy.NO_PROXY);
        }
    }

    @Test
    void retryAfterParsesDeltaSecondsAndHttpDatesAndIgnoresGarbage() {
        assertThat(HttpWebhookDispatcher.parseRetryAfter("120", NOW)).isEqualTo(Duration.ofSeconds(120));
        assertThat(HttpWebhookDispatcher.parseRetryAfter(" 7 ", NOW)).isEqualTo(Duration.ofSeconds(7));
        assertThat(HttpWebhookDispatcher.parseRetryAfter("Sun, 13 Dec 2026 12:01:30 GMT", NOW))
                .isEqualTo(Duration.ofSeconds(90));
        assertThat(HttpWebhookDispatcher.parseRetryAfter("Sun, 13 Dec 2026 11:00:00 GMT", NOW)).isEqualTo(Duration.ZERO);
        for (String garbage : new String[] {"", "abc", "-5", "1.5", "99999999999", "Tomorrow-ish"}) {
            assertThat(HttpWebhookDispatcher.parseRetryAfter(garbage, NOW)).as(garbage).isEqualTo(Duration.ZERO);
        }
    }
}
