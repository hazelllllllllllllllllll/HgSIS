package org.hydrogen.web.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.DataSource;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.web.tenancy.DistrictRoutingFilter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;

/**
 * Starts the real web stack on a random port against a real SQL Server 2022 container. Two districts share
 * one ops database, so everything that keeps them apart is the code under test.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        classes = SseIsolationTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "hydrogen.sse.heartbeat-seconds=1",
            "hydrogen.sse.poll-interval-ms=100",
            "hydrogen.sse.max-per-client=3",
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off"
        })
class SseIsolationTest {

    private static String opsDb;
    private static final String KEEP_ALIVE = ": keep-alive";

    private static HikariDataSource opsDataSource;

    @Value("${local.server.port}")
    int port;

    @Autowired
    LiveEventPublisher publisher;

    @Autowired
    SseStreamController controller;

    private final List<SseClient> clients = new ArrayList<>();

    @BeforeAll
    static void migrateOpsDatabase() {
        opsDb = SharedSqlServer.createDatabase("sse_ops");
        opsDataSource = new HikariDataSource();
        opsDataSource.setJdbcUrl(SharedSqlServer.jdbcUrl(opsDb));
        opsDataSource.setUsername(SharedSqlServer.username());
        opsDataSource.setPassword(SharedSqlServer.password());
        opsDataSource.setMaximumPoolSize(8);
        new HydrogenMigrator().migrateOps(opsDataSource);
    }

    @AfterAll
    static void closePool() {
        if (opsDataSource != null) {
            opsDataSource.close();
        }
        SharedSqlServer.dropDatabaseQuietly(opsDb);
    }

    @AfterEach
    void closeClients() {
        clients.forEach(SseClient::close);
        clients.clear();
        controller.stopAll();
    }

    // ---- isolation ---------------------------------------------------------------------------

    @Test
    void anEventPublishedForDistrictAReachesOnlyDistrictAEvenOnTheSameChannelName() throws Exception {
        SseClient a = connect("district-a.test", "user-42", null);
        SseClient b = connect("district-b.test", "user-42", null);

        publisher.publish("district-a", "user-42", "notice", "<p>secret-for-a</p>");
        publisher.publish("district-b", "user-42", "notice", "<p>sentinel-for-b</p>");

        // B gets its own event. A gets its own, and a later one, which a poll that leaked B's row would
        // have carried along: ids only grow, so the poll that returns the later row sees the sentinel too.
        b.awaitLine("data: <p>sentinel-for-b</p>");
        a.awaitLine("data: <p>secret-for-a</p>");
        publisher.publish("district-a", "user-42", "notice", "<p>followup-for-a</p>");
        a.awaitLine("data: <p>followup-for-a</p>");

        assertThat(String.join("\n", a.lines())).doesNotContain("sentinel-for-b");
        assertThat(String.join("\n", b.lines())).doesNotContain("secret-for-a").doesNotContain("followup-for-a");
    }

    @Test
    void aChannelNameThatNamesAnotherDistrictStillStaysInsideTheCallersDistrict() throws Exception {
        // District A asks for channel "district-b:user-42"; the key is district-a:district-b:user-42.
        SseClient a = connect("district-a.test", "district-b:user-42", null);

        publisher.publish("district-b", "user-42", "notice", "<p>b-private</p>");
        publisher.publish("district-a", "district-b:user-42", "notice", "<p>a-own</p>");

        a.awaitLine("data: <p>a-own</p>");
        assertThat(String.join("\n", a.lines())).doesNotContain("b-private");
    }

    @Test
    void anotherChannelInTheSameDistrictIsNotDelivered() throws Exception {
        SseClient user42 = connect("district-a.test", "user-42", null);

        publisher.publish("district-a", "user-7", "notice", "<p>for-user-7</p>");
        publisher.publish("district-a", "user-42", "notice", "<p>for-user-42</p>");

        user42.awaitLine("data: <p>for-user-42</p>");
        assertThat(String.join("\n", user42.lines())).doesNotContain("for-user-7");
    }

    @Test
    void theStoredChannelKeyIsTheDistrictSlugAndTheSuffix() throws Exception {
        long id = publisher.publish("district-a", "user-99", "notice", "<p>x</p>");

        try (Connection connection = opsDataSource.getConnection();
                Statement statement = connection.createStatement();
                var row = statement.executeQuery(
                        "SELECT district_slug, channel_key, event_name FROM dbo.live_events WHERE id = " + id)) {
            assertThat(row.next()).isTrue();
            assertThat(row.getString(1)).isEqualTo("district-a");
            assertThat(row.getString(2)).isEqualTo("district-a:user-99");
            assertThat(row.getString(3)).isEqualTo("notice");
        }
    }

    // ---- framing -------------------------------------------------------------------------------

    @Test
    void anEventCarriesItsIdNameAndEveryLineOfAMultiLinePayloadAsDataLines() throws Exception {
        SseClient a = connect("district-a.test", "user-framing", null);

        long id = publisher.publish("district-a", "user-framing", "todo-list", "<ul>\n<li>één ☃</li>\n</ul>");

        // Spring writes "id:" and "event:" without a space; the payload's lines carry the optional one.
        Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            List<String> lines = a.lines();
            int start = lines.indexOf("id:" + id);
            assertThat(start).isGreaterThanOrEqualTo(0);
            assertThat(lines).hasSizeGreaterThanOrEqualTo(start + 6);
            assertThat(lines.subList(start, start + 6)).containsExactly(
                    "id:" + id, "event:todo-list", "data: <ul>", "data: <li>één ☃</li>", "data: </ul>", "");
        });
    }

    @Test
    void lastEventIdResumesAfterTheEventTheClientAlreadyHad() throws Exception {
        long first = publisher.publish("district-a", "user-resume", "notice", "<p>one</p>");
        publisher.publish("district-a", "user-resume", "notice", "<p>two</p>");

        SseClient a = connect("district-a.test", "user-resume", String.valueOf(first));

        a.awaitLine("data: <p>two</p>");
        assertThat(String.join("\n", a.lines())).doesNotContain("<p>one</p>");
    }

    @Test
    void eventsPublishedBeforeSubscribingAreNotReplayedWithoutALastEventId() throws Exception {
        publisher.publish("district-a", "user-late", "notice", "<p>before</p>");

        SseClient a = connect("district-a.test", "user-late", null);
        publisher.publish("district-a", "user-late", "notice", "<p>after</p>");

        a.awaitLine("data: <p>after</p>");
        assertThat(String.join("\n", a.lines())).doesNotContain("<p>before</p>");
    }

    // ---- heartbeat and cleanup -------------------------------------------------------------

    @Test
    void aKeepAliveCommentIsSentEveryConfiguredInterval() throws Exception {
        SseClient a = connect("district-a.test", "user-beat", null);

        // One right away so the client sees the stream open, then one per second.
        Awaitility.await().atMost(Duration.ofSeconds(8)).untilAsserted(() ->
                assertThat(a.lines().stream().filter(KEEP_ALIVE::equals).count()).isGreaterThanOrEqualTo(3));
        assertThat(a.lines()).contains(KEEP_ALIVE);
    }

    @Test
    void closingTheClientStopsItsPollingAndHeartbeat() throws Exception {
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> controller.activeSubscriptions() == 0);
        SseClient a = connect("district-a.test", "user-close", null);
        SseClient b = connect("district-b.test", "user-close", null);
        assertThat(controller.activeSubscriptions()).isEqualTo(2);

        a.close();
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> controller.activeSubscriptions() == 1);
        b.close();
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> controller.activeSubscriptions() == 0);
    }

    // ---- request and publisher validation ------------------------------------------------------

    @Test
    void aBlankChannelIsABadRequest() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                request("district-a.test", " ", null), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(400);
    }

    @Test
    void anUnknownHostNeverReachesTheStream() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                request("evil.example.com", "user-42", null), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(404);
    }

    @Test
    void thePublisherRejectsBlankOrUnsafeValues() {
        assertThatThrownBy(() -> publisher.publish(" ", "c", "e", "<p/>")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> publisher.publish("district-a", "", "e", "<p/>")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> publisher.publish("district-a", "c", "bad name\nx", "<p/>")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> publisher.publish("district-a", "c", "e", null)).isInstanceOf(NullPointerException.class);
    }

    // ---- the streaming client ------------------------------------------------------------------

    @Test
    void exceedingMaxPerClientStreamsReturns429AndClosingReleasesTheSlot() throws Exception {
        SseClient c1 = connect("district-a.test", "cap-1", null);
        SseClient c2 = connect("district-a.test", "cap-2", null);
        SseClient c3 = connect("district-a.test", "cap-3", null);
        c1.awaitLine(KEEP_ALIVE);
        c2.awaitLine(KEEP_ALIVE);
        c3.awaitLine(KEEP_ALIVE);

        HttpResponse<String> fourth = HttpClient.newHttpClient()
                .send(request("district-a.test", "cap-4", null), HttpResponse.BodyHandlers.ofString());
        assertThat(fourth.statusCode()).isEqualTo(429);

        // Closing one stream frees a slot once the server notices the disconnect on its next heartbeat/write.
        c1.close();
        Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertThat(controller.activeSubscriptions()).isLessThan(3);
        });
        SseClient replacement = connect("district-a.test", "cap-4", null);
        replacement.awaitLine(KEEP_ALIVE);
    }

    @Test
    void privateUserChannelsRequireMatchingSignedInUserId() throws Exception {
        HttpResponse<String> anon = HttpClient.newHttpClient()
                .send(request("district-a.test", "user:42:todos", null), HttpResponse.BodyHandlers.ofString());
        assertThat(anon.statusCode()).isEqualTo(403);

        assertThatThrownBy(() -> SseStreamController.enforceChannelAuthorization("user:42:todos", 99L))
                .hasMessageContaining("403");
        assertThatThrownBy(() -> SseStreamController.enforceChannelAuthorization("user:notanumber", 42L))
                .hasMessageContaining("403");
        // Matching signed-in user is permitted.
        SseStreamController.enforceChannelAuthorization("user:42:todos", 42L);
        SseStreamController.enforceChannelAuthorization("user:42", 42L);
    }

    private SseClient connect(String hostName, String channel, String lastEventId) throws Exception {
        HttpResponse<InputStream> response = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .build()
                .send(request(hostName, channel, lastEventId), HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        SseClient client = new SseClient(response.body());
        clients.add(client);
        return client;
    }

    /**
     * The district comes from X-Forwarded-Host, which the routing filter honours because the connection
     * is from 127.0.0.1, a trusted proxy; the JDK client does not let a test set Host itself.
     */
    private HttpRequest request(String hostName, String channel, String lastEventId) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + port + "/events/stream?channel="
                                + java.net.URLEncoder.encode(channel, StandardCharsets.UTF_8)))
                .header("X-Forwarded-Host", hostName)
                .header("Accept", "text/event-stream");
        if (lastEventId != null) {
            builder.header("Last-Event-ID", lastEventId);
        }
        return builder.build();
    }

    private static final class SseClient implements AutoCloseable {

        private final InputStream body;
        private final List<String> lines = new CopyOnWriteArrayList<>();

        SseClient(InputStream body) {
            this.body = body;
            Thread reader = new Thread(this::read, "sse-test-client");
            reader.setDaemon(true);
            reader.start();
        }

        private void read() {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    lines.add(line);
                }
            } catch (IOException closed) {
                // The test closed the stream.
            }
        }

        List<String> lines() {
            return List.copyOf(lines);
        }

        void awaitLine(String expected) {
            Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(lines).contains(expected));
        }

        @Override
        public void close() {
            try {
                body.close();
            } catch (IOException ignored) {
                // Already closed.
            }
        }
    }

    // ---- the application under test --------------------------------------------------------------

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import({SseStreamController.class, LiveEventPublisher.class})
    static class TestApp {

        @Bean
        DataSource dataSource() {
            return opsDataSource;
        }

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            return OpsDataSourceProvider.multi(opsDataSource);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            List<TenantDescriptor> tenants = List.of(district("district-a"), district("district-b"));
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return tenants.stream().filter(t -> t.hostnames().contains(normalizedHost)).findFirst();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return tenants.stream().filter(t -> t.slug().equals(slug)).findFirst();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return tenants;
                }
            };
        }

        @Bean
        DistrictRoutingFilter districtRoutingFilter(TenantRegistry registry) {
            return new DistrictRoutingFilter(registry, new TrustedProxyMatcher(List.of("127.0.0.1/32")));
        }

        private static TenantDescriptor district(String slug) {
            return new TenantDescriptor(slug, "District " + slug, Set.of(slug + ".test"), "jdbc:sqlserver://unused",
                    null, null, null, null, null, TenantDescriptor.STATUS_ACTIVE);
        }
    }
}
