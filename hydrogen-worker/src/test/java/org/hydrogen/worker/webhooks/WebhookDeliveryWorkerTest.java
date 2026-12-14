package org.hydrogen.worker.webhooks;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.zaxxer.hikari.HikariDataSource;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.api.WebhookService;
import org.hydrogen.domain.api.WebhookService.CreatedWebhookEndpoint;
import org.hydrogen.domain.api.WebhookService.QueuedWebhookDelivery;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.webhooks.delivery.DeliveryAttemptResult;
import org.hydrogen.webhooks.delivery.DeliveryAttemptResult.ErrorCode;
import org.hydrogen.webhooks.delivery.DnsResolver;
import org.hydrogen.webhooks.delivery.RetryBackoffPolicy;
import org.hydrogen.webhooks.delivery.WebhookEgressPolicy;
import org.hydrogen.webhooks.delivery.WebhookUrlGuard;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.WorkerSchedulerConfig;
import org.hydrogen.worker.webhooks.WebhookDeliveryWorker.BatchOutcome;
import org.hydrogen.worker.webhooks.WebhookDeliveryWorker.SignedRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.ResolvableType;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server tests for {@link WebhookDeliveryWorker} and {@link WebhookWorkerConfig}:
 * <ul>
 *   <li>Real {@code HttpWebhookDispatcher} SSRF blocking at delivery time (when an endpoint URL in the DB points
 *       at loopback, RFC 1918, metadata {@code 169.254.169.254}, IPv6 {@code ::1}, plain HTTP, or a hostname
 *       that rebinds to {@code 10.0.0.42}), dead-lettering without dialling or leaking URLs/secrets;</li>
 *   <li>Exponential backoff retries with fresh HMAC-SHA256 {@code X-Hydrogen-Signature-256} signatures on each
 *       attempt, resetting {@code consecutive_failures} on 2xx delivery;</li>
 *   <li>Dead-lettering after max retry attempts are exhausted;</li>
 *   <li>{@code db-scheduler} worker-role integration via {@link WebhookWorkerConfig}.</li>
 * </ul>
 */
class WebhookDeliveryWorkerTest {

    private static final String DISTRICT = "wh-worker-dist";
    private static final AuthSecrets SECRETS =
            new AuthSecrets("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII));

    private static String opsDb;
    private static String districtDb;
    private static HikariDataSource opsDs;
    private static HikariDataSource districtDs;
    private static JdbcClient jdbc;
    private static TenantDescriptor tenant;
    private static TenantPoolManager pools;
    private static TenantRegistry registry;

    @BeforeAll
    static void migrateAndSeed() {
        opsDb = SharedSqlServer.createDatabase("m3_wh_worker_ops");
        districtDb = SharedSqlServer.createDatabase("m3_wh_worker_dist");
        opsDs = pool(opsDb);
        districtDs = pool(districtDb);

        tenant = new TenantDescriptor(
                DISTRICT, "Webhook Worker District", Set.of("wh-worker.test"),
                SharedSqlServer.jdbcUrl(districtDb), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateOps(opsDs);
        migrator.migrateDistrict(tenant, districtDs);
        jdbc = JdbcClient.create(districtDs);
        jdbc.sql("INSERT INTO dbo.districts (slug, name) VALUES (N'wh-worker-dist', N'Webhook Worker District')").update();

        pools = new TenantPoolManager(8, 4);
        registry = new TenantRegistry() {
            @Override
            public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                return tenant.hostnames().contains(normalizedHost) ? Optional.of(tenant) : Optional.empty();
            }

            @Override
            public Optional<TenantDescriptor> findBySlug(String slug) {
                return tenant.slug().equals(slug) ? Optional.of(tenant) : Optional.empty();
            }

            @Override
            public List<TenantDescriptor> listActive() {
                return List.of(tenant);
            }
        };
    }

    @AfterAll
    static void cleanup() {
        if (pools != null) {
            pools.close();
        }
        if (districtDs != null) {
            districtDs.close();
        }
        if (opsDs != null) {
            opsDs.close();
        }
        SharedSqlServer.dropDatabaseQuietly(districtDb);
        SharedSqlServer.dropDatabaseQuietly(opsDb);
    }

    @Test
    void realDispatcherBlocksSsrfAndDnsRebindingUrlsAndDeadLettersWithoutLeakingSecretsOrUrls() {
        Instant t0 = Instant.parse("2026-12-13T21:00:00Z");
        Clock fixedClock = Clock.fixed(t0, ZoneOffset.UTC);

        // Register endpoint while DNS resolves to public IP 93.184.216.34, then simulate DNS rebinding to internal IPs
        // AND tampered DB URLs pointing at loopback, metadata 169.254.169.254, RFC1918, IPv6 ::1, and HTTP.
        WebhookService registrationService = WebhookService.withCustomDns(SECRETS, fixedClock,
                host -> new InetAddress[] {InetAddress.ofLiteral("93.184.216.34")});

        DnsResolver deliveryTimeDns = host -> switch (host) {
            case "rebind.partner.test" -> new InetAddress[] {InetAddress.ofLiteral("10.0.0.42")};
            case "metadata.partner.test" -> new InetAddress[] {InetAddress.ofLiteral("169.254.169.254")};
            default -> throw new UnknownHostException(host);
        };

        List<String> ssrfUrls = List.of(
                "https://127.0.0.1/hook?token=sensitive-query-token",
                "https://169.254.169.254/latest/meta-data/",
                "https://10.0.0.8/internal",
                "https://192.168.1.9/internal",
                "https://[::1]/internal",
                "http://93.184.216.34/plain-http",
                "https://rebind.partner.test/hook",
                "https://metadata.partner.test/hook");

        List<Long> deliveryIds = new ArrayList<>();
        List<String> secrets = new ArrayList<>();
        for (int i = 0; i < ssrfUrls.size(); i++) {
            CreatedWebhookEndpoint ep = registrationService.registerEndpoint(
                    districtDs, DISTRICT, null, "SSRF Endpoint " + i,
                    "https://rebind.partner.test/hook", Set.of("ssrf.probe." + i));
            secrets.add(ep.oneTimeRawSecret());
            // Overwrite URL directly in DB to simulate tampered/legacy row + DNS rebinding at delivery time.
            jdbc.sql("UPDATE dbo.webhook_endpoints SET url = ? WHERE id = ?")
                    .params(ssrfUrls.get(i), ep.endpoint().id()).update();
            QueuedWebhookDelivery q = registrationService
                    .enqueueEvent(districtDs, "evt_ssrf_" + i, "ssrf.probe." + i, Map.of("probe", i))
                    .getFirst();
            deliveryIds.add(q.deliveryId());
        }

        try (WebhookDeliveryWorker worker = new WebhookDeliveryWorker(
                pools,
                registry,
                registrationService,
                fixedClock,
                RetryBackoffPolicy.deterministic(),
                WebhookDeliveryWorker.defaultDispatcherTransport(fixedClock, deliveryTimeDns),
                50)) {
            BatchOutcome outcome = worker.processDistrict(districtDs, DISTRICT);
            assertThat(outcome.claimed()).isEqualTo(ssrfUrls.size());
            assertThat(outcome.delivered()).isZero();
            assertThat(outcome.scheduledForRetry()).isZero();
            assertThat(outcome.deadLettered()).isEqualTo(ssrfUrls.size());
        }

        for (int i = 0; i < deliveryIds.size(); i++) {
            Map<String, Object> row = jdbc.sql("SELECT status, attempt_count, last_error_code, next_attempt_at "
                    + "FROM dbo.webhook_deliveries WHERE id = ?")
                    .param(deliveryIds.get(i))
                    .query().singleRow();
            assertThat(row.get("status")).isEqualTo("dead_letter");
            assertThat(row.get("attempt_count")).isEqualTo(1);
            assertThat(row.get("next_attempt_at")).isNull();
            String err = String.valueOf(row.get("last_error_code"));
            assertThat(err)
                    .startsWith("URL_REJECTED:")
                    .doesNotContain("sensitive-query-token")
                    .doesNotContain(secrets.get(i))
                    .doesNotContain("http");
        }
    }

    @Test
    void retriesWithExponentialBackoffVerifiesHmacSha256SignatureAndDeadLettersAfterMaxRetries() {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-13T22:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return nowRef.get();
            }
        };

        DnsResolver publicDns = host -> new InetAddress[] {InetAddress.ofLiteral("93.184.216.34")};
        WebhookService service = WebhookService.withCustomDns(SECRETS, mutableClock,
                host -> new InetAddress[] {InetAddress.ofLiteral("93.184.216.34")});
        WebhookUrlGuard guard = new WebhookUrlGuard(WebhookEgressPolicy.production(), publicDns);

        // Max 3 attempts, 30s -> 120s deterministic backoff
        RetryBackoffPolicy retryPolicy = new RetryBackoffPolicy(
                3, Duration.ofSeconds(30), 4.0, Duration.ofHours(1), 0.0, Duration.ofHours(1), () -> 0.5);

        CreatedWebhookEndpoint okAfterRetryEp = service.registerEndpoint(
                districtDs, DISTRICT, null, "Retry Then Succeed", "https://hooks.public.test/ok",
                Set.of("grade.published"));
        CreatedWebhookEndpoint alwaysFailEp = service.registerEndpoint(
                districtDs, DISTRICT, null, "Always 503", "https://hooks.public.test/fail",
                Set.of("grade.exhaust"));

        long retryDeliveryId = service.enqueueEvent(
                districtDs, "evt_retry_1", "grade.published", Map.of("section_id", 77L))
                .getFirst().deliveryId();
        long exhaustDeliveryId = service.enqueueEvent(
                districtDs, "evt_exhaust_1", "grade.exhaust", Map.of("section_id", 88L))
                .getFirst().deliveryId();

        List<SignedRequest> capturedRequests = new ArrayList<>();
        AtomicInteger okEndpointCalls = new AtomicInteger();

        WebhookDeliveryWorker.Transport scriptedTransport = WebhookDeliveryWorker.guardedTransport(guard, req -> {
            capturedRequests.add(req);
            if (req.url().endsWith("/ok")) {
                int call = okEndpointCalls.incrementAndGet();
                if (call == 1) {
                    return new DeliveryAttemptResult(
                            false, ErrorCode.HTTP_SERVER_ERROR, 503, Duration.ZERO, "temporary outage", false, null, 12L);
                }
                return new DeliveryAttemptResult(
                        true, ErrorCode.NONE, 204, Duration.ZERO, "", false, null, 8L);
            }
            return new DeliveryAttemptResult(
                    false, ErrorCode.HTTP_SERVER_ERROR, 500, Duration.ZERO, "boom", false, null, 10L);
        });

        try (WebhookDeliveryWorker worker = new WebhookDeliveryWorker(
                pools, registry, service, mutableClock, retryPolicy, scriptedTransport, 25)) {

            // Attempt 1 at T0: both endpoints return 5xx -> both enter 'retrying' with next_attempt_at = T0 + 30s!
            BatchOutcome attempt1 = worker.processDistrict(districtDs, DISTRICT);
            assertThat(attempt1).isEqualTo(new BatchOutcome(2, 0, 2, 0));

            LocalDateTime retryDue1 = jdbc.sql("SELECT next_attempt_at FROM dbo.webhook_deliveries WHERE id = ?")
                    .param(retryDeliveryId).query(LocalDateTime.class).single();
            assertThat(retryDue1.toInstant(ZoneOffset.UTC)).isEqualTo(nowRef.get().plusSeconds(30));

            // Polling before backoff elapses (T0 + 10s) claims 0 rows!
            nowRef.updateAndGet(t -> t.plusSeconds(10));
            assertThat(worker.processDistrict(districtDs, DISTRICT).claimed()).isZero();

            // Attempt 2 at T0 + 31s: okAfterRetryEp succeeds (204), alwaysFailEp fails (attempt 2, next = +120s)!
            nowRef.updateAndGet(t -> t.plusSeconds(21));
            BatchOutcome attempt2 = worker.processDistrict(districtDs, DISTRICT);
            assertThat(attempt2).isEqualTo(new BatchOutcome(2, 1, 1, 0));

            Map<String, Object> deliveredRow = jdbc.sql(
                    "SELECT status, attempt_count, last_http_status, last_error_code, delivered_at FROM dbo.webhook_deliveries WHERE id = ?")
                    .param(retryDeliveryId).query().singleRow();
            assertThat(deliveredRow.get("status")).isEqualTo("delivered");
            assertThat(deliveredRow.get("attempt_count")).isEqualTo(2);
            assertThat(deliveredRow.get("last_http_status")).isEqualTo(204);
            assertThat(deliveredRow.get("last_error_code")).isNull();
            assertThat(deliveredRow.get("delivered_at")).isNotNull();
            assertThat(jdbc.sql("SELECT consecutive_failures FROM dbo.webhook_endpoints WHERE id = ?")
                    .param(okAfterRetryEp.endpoint().id()).query(Integer.class).single()).isZero();

            // Verify HMAC-SHA256 signature on BOTH attempts for okAfterRetryEp (fresh timestamp & valid signature!)
            List<SignedRequest> okAttempts = capturedRequests.stream()
                    .filter(r -> r.url().endsWith("/ok"))
                    .toList();
            assertThat(okAttempts).hasSize(2);
            assertThat(okAttempts.get(1).timestampHeader()).isNotEqualTo(okAttempts.get(0).timestampHeader());
            assertThat(okAttempts.get(1).signature256Header()).startsWith("sha256=");
            assertThat(WebhookService.verifySignature(
                    okAfterRetryEp.oneTimeRawSecret(),
                    okAttempts.get(1).timestampHeader(),
                    okAttempts.get(1).signature256Header(),
                    okAttempts.get(1).rawJsonBody(),
                    nowRef.get(),
                    Duration.ofMinutes(5))).isTrue();

            // Attempt 3 at T0 + 31s + 121s: alwaysFailEp hits maxAttempts (3) -> dead_letter!
            nowRef.updateAndGet(t -> t.plusSeconds(121));
            BatchOutcome attempt3 = worker.processDistrict(districtDs, DISTRICT);
            assertThat(attempt3).isEqualTo(new BatchOutcome(1, 0, 0, 1));

            Map<String, Object> deadRow = jdbc.sql(
                    "SELECT status, attempt_count, last_http_status, last_error_code, next_attempt_at FROM dbo.webhook_deliveries WHERE id = ?")
                    .param(exhaustDeliveryId).query().singleRow();
            assertThat(deadRow.get("status")).isEqualTo("dead_letter");
            assertThat(deadRow.get("attempt_count")).isEqualTo(3);
            assertThat(deadRow.get("last_http_status")).isEqualTo(500);
            assertThat(deadRow.get("last_error_code")).isEqualTo("ATTEMPTS_EXHAUSTED:HTTP_SERVER_ERROR");
            assertThat(deadRow.get("next_attempt_at")).isNull();
        }
    }

    @Test
    void workerSchedulerConfigExecutesDistrictBoundWebhookDispatchTaskAndSkipsWebOnlyRole() {
        new ApplicationContextRunner()
                .withUserConfiguration(WorkerSchedulerConfig.class, WebhookWorkerConfig.class, SchedulerTestInfra.class)
                .withPropertyValues("hydrogen.roles=web")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(WebhookDeliveryWorker.class));

        WebhookService service = WebhookService.withCustomDns(SECRETS, Clock.systemUTC(),
                host -> new InetAddress[] {InetAddress.ofLiteral("93.184.216.34")});
        CreatedWebhookEndpoint ep = service.registerEndpoint(
                districtDs, DISTRICT, null, "Scheduled Hook", "https://scheduled.partner.test/hook",
                Set.of("student.scheduled"));
        jdbc.sql("UPDATE dbo.webhook_endpoints SET url = N'https://127.0.0.1/scheduled-ssrf-check' WHERE id = ?")
                .param(ep.endpoint().id()).update();
        long deliveryId = service.enqueueEvent(
                districtDs, "evt_sched_1", "student.scheduled", Map.of("id", 501))
                .getFirst().deliveryId();

        new ApplicationContextRunner()
                .withUserConfiguration(WorkerSchedulerConfig.class, WebhookWorkerConfig.class, SchedulerTestInfra.class)
                .withPropertyValues(
                        "hydrogen.roles=worker",
                        "hydrogen.worker.scheduler.polling-interval-ms=200",
                        "hydrogen.worker.webhooks.sweep-interval=60s")
                .run(ctx -> {
                    assertThat(ctx).hasBean("webhookDeliverySweepTask");
                    Scheduler scheduler = ctx.getBean(Scheduler.class);
                    @SuppressWarnings("unchecked")
                    OneTimeTask<DistrictTaskPayload> dispatchTask =
                            (OneTimeTask<DistrictTaskPayload>) ctx.getBean("webhookDeliveryDispatchTask", OneTimeTask.class);

                    scheduler.schedule(
                            dispatchTask.instance(
                                    WebhookWorkerConfig.instanceId(DISTRICT, deliveryId),
                                    new DistrictTaskPayload(DISTRICT, "{}")),
                            Instant.now());

                    Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                        String status = jdbc.sql("SELECT status FROM dbo.webhook_deliveries WHERE id = ?")
                                .param(deliveryId).query(String.class).single();
                        assertThat(status).isEqualTo("dead_letter");
                    });
                });
    }

    @Test
    void aWorkerThatLostItsClaimMidDispatchWritesNothingAndRenewedItsLeaseBeforeSending() {
        Instant now = Instant.parse("2026-12-14T09:00:00Z");
        Clock fixed = Clock.fixed(now, ZoneOffset.UTC);
        WebhookService service = WebhookService.withCustomDns(SECRETS, fixed,
                host -> new InetAddress[] {InetAddress.ofLiteral("93.184.216.34")});

        CreatedWebhookEndpoint okEp = service.registerEndpoint(
                districtDs, DISTRICT, null, "Fence OK", "https://hooks.public.test/fence-ok",
                Set.of("fence.ok"));
        CreatedWebhookEndpoint failEp = service.registerEndpoint(
                districtDs, DISTRICT, null, "Fence Fail", "https://hooks.public.test/fence-fail",
                Set.of("fence.fail"));
        long okId = service.enqueueEvent(districtDs, "evt_fence_ok", "fence.ok", Map.of("n", 1))
                .getFirst().deliveryId();
        long failId = service.enqueueEvent(districtDs, "evt_fence_fail", "fence.fail", Map.of("n", 2))
                .getFirst().deliveryId();

        Map<Long, LocalDateTime> leaseSeenDuringDispatch = new java.util.concurrent.ConcurrentHashMap<>();
        WebhookDeliveryWorker.Transport stolenClaimTransport = (webhook, signed) -> {
            long id = Long.parseLong(signed.deliveryHeaderId().substring("dlv_".length()));
            leaseSeenDuringDispatch.put(id, jdbc.sql("SELECT next_attempt_at FROM dbo.webhook_deliveries WHERE id = ?")
                    .param(id).query(LocalDateTime.class).single());
            // Another worker re-claims the row while this one is still sending (a claim bumps attempt_count).
            jdbc.sql("UPDATE dbo.webhook_deliveries SET attempt_count = attempt_count + 1 WHERE id = ?")
                    .param(id).update();
            return signed.url().endsWith("/fence-ok")
                    ? new DeliveryAttemptResult(true, ErrorCode.NONE, 204, Duration.ZERO, "", false, null, 5L)
                    : new DeliveryAttemptResult(
                            false, ErrorCode.HTTP_SERVER_ERROR, 500, Duration.ZERO, "boom", false, null, 5L);
        };

        try (WebhookDeliveryWorker worker = new WebhookDeliveryWorker(
                pools, registry, service, fixed, RetryBackoffPolicy.defaults(), stolenClaimTransport, 25)) {
            BatchOutcome outcome = worker.processDistrict(districtDs, DISTRICT);

            // Both rows were claimed, but neither outcome is counted: the stale worker lost its fence.
            assertThat(outcome.claimed()).isEqualTo(2);
            assertThat(outcome.delivered()).isZero();
            assertThat(outcome.scheduledForRetry()).isZero();
            assertThat(outcome.deadLettered()).isZero();

            Map<String, Object> okRow = jdbc.sql("SELECT status, attempt_count, delivered_at "
                    + "FROM dbo.webhook_deliveries WHERE id = ?").param(okId).query().singleRow();
            assertThat(okRow.get("status")).isEqualTo("retrying");
            assertThat(okRow.get("attempt_count")).isEqualTo(2);
            assertThat(okRow.get("delivered_at")).isNull();

            Map<String, Object> failRow = jdbc.sql("SELECT status, attempt_count, last_error_code "
                    + "FROM dbo.webhook_deliveries WHERE id = ?").param(failId).query().singleRow();
            assertThat(failRow.get("status")).isEqualTo("retrying");
            assertThat(failRow.get("attempt_count")).isEqualTo(2);
            assertThat(failRow.get("last_error_code")).isNull();

            // No endpoint counter moved for either lost write.
            for (long endpointId : new long[] {okEp.endpoint().id(), failEp.endpoint().id()}) {
                Integer failures = jdbc.sql("SELECT consecutive_failures FROM dbo.webhook_endpoints WHERE id = ?")
                        .param(endpointId).query(Integer.class).single();
                assertThat(failures).isZero();
            }

            // Each row's lease was renewed to at least a minute out BEFORE its request went on the wire.
            LocalDateTime atLeast = LocalDateTime.ofInstant(now.plusSeconds(60), ZoneOffset.UTC);
            assertThat(leaseSeenDuringDispatch).containsKeys(okId, failId);
            leaseSeenDuringDispatch.values().forEach(lease -> assertThat(lease).isAfterOrEqualTo(atLeast));
        } finally {
            // Park the rows so a later test's worker never claims them.
            jdbc.sql("UPDATE dbo.webhook_deliveries SET status = N'dead_letter', next_attempt_at = NULL "
                    + "WHERE id IN (?, ?)").params(okId, failId).update();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class SchedulerTestInfra {

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            return OpsDataSourceProvider.multi(opsDs);
        }

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            return new TenantPoolManager(6, 3);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            return registry;
        }

        @Bean
        WebhookService webhookService() {
            return new WebhookService(SECRETS);
        }
    }

    private static HikariDataSource pool(String dbName) {
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);
        return ds;
    }
}
