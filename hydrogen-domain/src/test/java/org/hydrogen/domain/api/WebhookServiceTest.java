package org.hydrogen.domain.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.api.WebhookService.CreatedWebhookEndpoint;
import org.hydrogen.domain.api.WebhookService.QueuedWebhookDelivery;
import org.hydrogen.domain.api.WebhookService.SignedWebhookHeaders;
import org.hydrogen.domain.api.WebhookService.WebhookEndpointRejectedException;
import org.hydrogen.domain.auth.AuthSecrets;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server tests for {@link WebhookService}:
 * <ul>
 *   <li>SSRF egress validation rejecting HTTP, loopback, RFC 1918, link-local, metadata ({@code 169.254.169.254}),
 *       IPv6 loopback/ULA, and private DNS answers without echoing the URL;</li>
 *   <li>Ciphertext-only persistence + SHA-256 digest in {@code dbo.webhook_endpoints.secret_ciphertext} with
 *       district-bound AES-256-GCM AAD;</li>
 *   <li>Outbox event enqueueing into {@code dbo.webhook_deliveries} and HMAC-SHA256 signing/verification.</li>
 * </ul>
 */
class WebhookServiceTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-13T20:00:00Z"), ZoneOffset.UTC);
    private static final AuthSecrets SECRETS =
            new AuthSecrets("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));

    private static String db;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static long adminId;

    @BeforeAll
    static void migrateAndSeed() {
        db = SharedSqlServer.createDatabase("m3_webhook_domain");
        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(db));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);

        TenantDescriptor descriptor = new TenantDescriptor(
                "wh-dist", "Webhook District", Set.of("wh.test"),
                SharedSqlServer.jdbcUrl(db), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(descriptor, ds);
        jdbc = JdbcClient.create(ds);

        jdbc.sql("INSERT INTO dbo.districts (slug, name) VALUES (N'wh-dist', N'Webhook District')").update();
        adminId = jdbc.sql("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@wh.test', N'Admin'); "
                + "SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    @AfterAll
    static void cleanup() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void rejectsSsrfUrlsPersistsCiphertextPlusSha256DigestAndSignsOutboxEvents() {
        WebhookService service = WebhookService.withCustomDns(SECRETS, CLOCK, host -> switch (host) {
            case "hooks.partner.test" -> new InetAddress[] {InetAddress.ofLiteral("93.184.216.34")};
            case "rebind.internal.test" -> new InetAddress[] {InetAddress.ofLiteral("169.254.169.254")};
            default -> null;
        });

        // 1) SSRF rejection across loopback, metadata, RFC1918, IPv6, plain HTTP, and DNS-resolved metadata IP!
        for (String blockedUrl : List.of(
                "http://hooks.partner.test/sis",
                "https://127.0.0.1/sis?secret=leak-check",
                "https://127.1/sis",
                "https://localhost/sis",
                "https://169.254.169.254/latest/meta-data/iam/security-credentials/",
                "https://10.0.0.12/sis",
                "https://172.16.4.1/sis",
                "https://192.168.1.20/sis",
                "https://[::1]/sis",
                "https://[fc00::1]/sis",
                "https://[fe80::1]/sis",
                "https://rebind.internal.test/sis")) {
            assertThatThrownBy(() -> service.registerEndpoint(
                    ds, "wh-dist", adminId, "Bad Hook", blockedUrl, Set.of("student.updated")))
                    .as("SSRF blocked for " + blockedUrl)
                    .isInstanceOf(WebhookEndpointRejectedException.class)
                    .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain("leak-check").doesNotContain(blockedUrl));
        }

        // 2) Public HTTPS endpoint succeeds; DB stores ONLY AES-256-GCM ciphertext + SHA-256 digest!
        CreatedWebhookEndpoint created = service.registerEndpoint(
                ds, "wh-dist", adminId, "Partner Sync", "https://hooks.partner.test/events",
                Set.of("student.updated", "enrollment.changed"));
        String rawSecret = created.oneTimeRawSecret();
        assertThat(rawSecret).startsWith("whsec_");
        assertThat(created.toString()).doesNotContain(rawSecret);

        String storedCiphertext = jdbc.sql("SELECT secret_ciphertext FROM dbo.webhook_endpoints WHERE id = ?")
                .param(created.endpoint().id()).query(String.class).single();
        assertThat(storedCiphertext)
                .startsWith("aes256gcm:v1:sha256=" + WebhookService.sha256Hex(rawSecret) + ":")
                .doesNotContain(rawSecret);
        assertThat(created.endpoint().secretSha256()).isEqualTo(WebhookService.sha256Hex(rawSecret));

        // Audit trigger on webhook_endpoints never logs ciphertext or plaintext secret.
        List<String> auditValues = jdbc.sql("SELECT COALESCE(new_value, N'') FROM dbo.record_changes "
                + "WHERE table_name = N'webhook_endpoints' AND record_id = ?")
                .param(created.endpoint().id()).query(String.class).list();
        assertThat(auditValues).noneMatch(v -> v.contains(rawSecret) || v.contains("aes256gcm:"));

        // Cross-district AAD check fails closed if ciphertext is copied to another district!
        assertThatThrownBy(() -> service.unlockSecret("other-district", storedCiphertext))
                .isInstanceOf(IllegalArgumentException.class);

        // 3) Enqueue event and verify HMAC-SHA256 signing & verification.
        List<QueuedWebhookDelivery> deliveries = service.enqueueEvent(
                ds, "evt_1001", "student.updated", Map.of("student_id", 42L));
        assertThat(deliveries).hasSize(1);
        assertThat(service.enqueueEvent(ds, "evt_1002", "unsubscribed.event", Map.of())).isEmpty();

        String payloadJson = jdbc.sql("SELECT payload_json FROM dbo.webhook_deliveries WHERE id = ?")
                .param(deliveries.getFirst().deliveryId()).query(String.class).single();
        SignedWebhookHeaders signed = service.signPayload(
                ds, "wh-dist", created.endpoint().id(), CLOCK.instant().getEpochSecond(), payloadJson);
        assertThat(signed.signatureHeader()).startsWith("sha256=");
        assertThat(WebhookService.verifySignature(
                rawSecret, signed.timestampHeader(), signed.signatureHeader(), payloadJson,
                CLOCK.instant(), Duration.ofMinutes(5))).isTrue();
        assertThat(WebhookService.verifySignature(
                rawSecret, signed.timestampHeader(), signed.signatureHeader(), payloadJson + " ",
                CLOCK.instant(), Duration.ofMinutes(5))).isFalse();
    }
}
