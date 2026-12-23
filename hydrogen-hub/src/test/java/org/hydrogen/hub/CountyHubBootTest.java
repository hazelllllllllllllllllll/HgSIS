package org.hydrogen.hub;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.hydrogen.hub.config.CountyHubConfiguration;
import org.hydrogen.hub.config.CountyHubDataSourceConfig;
import org.hydrogen.hub.model.CountyAlert;
import org.hydrogen.hub.model.CountyDistrict;
import org.hydrogen.hub.model.CountyMetricPoint;
import org.hydrogen.hub.model.CountySnapshot;
import org.hydrogen.hub.repository.CountyIngestRepository;
import org.hydrogen.hub.repository.CountyMetricsRepository;
import org.hydrogen.hub.repository.JdbcCountyIngestRepository;
import org.hydrogen.hub.repository.JdbcCountyMetricsRepository;
import org.hydrogen.hub.web.CountyHubHealthController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;

/**
 * Standalone boot verification for {@link CountyHubApplication}: proves the DMZ hub starts on a
 * random port with {@code hydrogen.roles=hub}, serves {@code /healthz}, renders {@code /county}
 * with CSP headers and zero banned product names, fails closed ({@code 401}) on unsigned ingest
 * requests, and lazily configures {@code countyDataSource} when {@code hydrogen.hub.db.jdbc-url}
 * is supplied.
 */
@SpringBootTest(
        classes = {CountyHubApplication.class, CountyHubBootTest.StubRepositories.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "hydrogen.roles=hub",
            "hydrogen.hub.db.migrate-on-startup=false",
            "spring.main.banner-mode=off"
        })
class CountyHubBootTest {

    private static final List<String> BANNED_WORDS = List.of(
            "Power" + "School",
            "MI" + "STAR",
            "Sky" + "ward",
            "Infinite " + "Campus",
            "Syn" + "ergy",
            "Ae" + "ries",
            "Met" + "ro",
            "Share" + "Point",
            "Off" + "ice",
            "Win" + "dows");

    @Value("${local.server.port}")
    int port;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void healthzReturns200PlainTextWithNoStoreAndNosniff() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/healthz"))
                .GET()
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.body()).isEqualTo("OK");
        assertThat(resp.headers().firstValue("Content-Type").orElse("")).startsWith("text/plain");
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    @Test
    void countyDashboardReturns200WithCspAndZeroBannedWords() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/county"))
                .header("Accept", "text/html")
                .GET()
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(resp.headers().firstValue("Content-Type").orElse("")).startsWith("text/html");
        assertThat(resp.headers().firstValue("Content-Security-Policy"))
                .hasValue("default-src 'self'; frame-ancestors 'none'");
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");

        String html = resp.body();
        assertThat(html).startsWith("<!DOCTYPE html>").contains("Plymouth-Canton Community Schools");

        String lower = html.toLowerCase(Locale.ROOT);
        for (String banned : BANNED_WORDS) {
            assertThat(lower)
                    .as("rendered /county HTML must not contain banned trademark %s", banned)
                    .doesNotContain(banned.toLowerCase(Locale.ROOT));
        }
    }

    @Test
    void unsignedSnapshotIngestFailsClosedWith401() throws Exception {
        String unsignedBody = """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "plymouth-canton",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": 16420,
                  "totalEnrollmentSuppressed": false,
                  "suppressionThreshold": 10,
                  "subgroupMetrics": [],
                  "generatedAt": "2026-12-13T14:55:00Z"
                }
                """;
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/ingest/snapshots"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(unsignedBody, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        assertThat(resp.statusCode()).isEqualTo(401);
        assertThat(resp.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(resp.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
        assertThat(resp.body()).contains("\"error\":\"unauthorized\"");
    }

    @Test
    void countyDataSourceConfigCreatesLazyHikariPoolOnlyWhenJdbcUrlAndHubRoleArePresent() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(
                        CountyHubConfiguration.class,
                        CountyHubDataSourceConfig.class,
                        CountyHubHealthController.class);

        runner.withPropertyValues(
                        "hydrogen.roles=hub",
                        "hydrogen.hub.db.jdbc-url=jdbc:sqlserver://127.0.0.1:1433;databaseName=hydrogen_county;encrypt=true",
                        "hydrogen.hub.db.username=hydrogen_hub",
                        "hydrogen.hub.db.password=test-placeholder",
                        "hydrogen.hub.db.max-pool-size=6",
                        "hydrogen.hub.db.migrate-on-startup=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasBean("countyDataSource");
                    HikariDataSource ds = context.getBean("countyDataSource", HikariDataSource.class);
                    assertThat(ds.getInitializationFailTimeout()).isEqualTo(-1L);
                    assertThat(ds.getMinimumIdle()).isZero();
                    assertThat(ds.getMaximumPoolSize()).isEqualTo(6);
                    assertThat(context.getBean(CountyMetricsRepository.class))
                            .isInstanceOf(JdbcCountyMetricsRepository.class);
                    assertThat(context.getBean(CountyIngestRepository.class))
                            .isInstanceOf(JdbcCountyIngestRepository.class);
                    assertThat(context).hasSingleBean(CountyHubHealthController.class);
                });

        runner.withPropertyValues("hydrogen.roles=web",
                        "hydrogen.hub.db.jdbc-url=jdbc:sqlserver://127.0.0.1:1433;databaseName=hydrogen_county")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean("countyDataSource");
                    assertThat(context).doesNotHaveBean(CountyHubHealthController.class);
                });
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class StubRepositories {

        @Bean
        CountyMetricsRepository countyMetricsRepository() {
            Instant now = Instant.parse("2026-12-13T10:40:00Z");
            LocalDate snapshotDate = LocalDate.of(2026, 12, 12);
            return new CountyMetricsRepository() {
                @Override
                public List<CountyDistrict> findActiveDistricts() {
                    return List.of(new CountyDistrict(
                            "plymouth-canton", "Plymouth-Canton Community Schools", "82100", true, now));
                }

                @Override
                public List<CountySnapshot> findLatestSnapshots() {
                    return List.of(new CountySnapshot(
                            1L, "plymouth-canton", "2026-27", snapshotDate, 16420, 9340, 1820, false, 1250, 9520, now));
                }

                @Override
                public List<CountyMetricPoint> findMetricSeries(String districtSlug, String metricKey) {
                    return List.of();
                }

                @Override
                public List<CountyAlert> findActiveAlerts() {
                    return List.of();
                }
            };
        }

        @Bean
        CountyIngestRepository countyIngestRepository() {
            return new CountyIngestRepository() {
                @Override
                public Optional<CountyDistrict> findDistrictBySlug(String districtSlug) {
                    return Optional.empty();
                }

                @Override
                public PersistResult persistSnapshot(PersistCommand command) {
                    return new PersistResult(1L, 0, 0);
                }
            };
        }
    }
}
