package org.hydrogen.worker.county;

import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.github.kagkarlsson.scheduler.task.schedule.Schedules;
import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.webhooks.delivery.SigningSecret;
import org.hydrogen.webhooks.delivery.WebhookSigner;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Worker-role publisher that computes strictly aggregate, small-cell-suppressed ({@code n < 10}), PII-free
 * district snapshots, signs the outbound JSON payload with HMAC-SHA256 ({@link WebhookSigner}), and publishes
 * it to a County Hub via a pluggable {@link CountyHubClient}. Publishing is opt-in per district through the
 * {@code county_hub} module switch.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnHydrogenRole(HydrogenRole.WORKER)
public class CountySnapshotPublisherWorker {

    public static final String TASK_NAME = "county-snapshot-publish";
    public static final String RECURRING_TASK_NAME = "county-snapshot-publish-sweep";

    public static final String PROP_ENDPOINT_URL = "hydrogen.worker.county-hub.endpoint-url";
    public static final String PROP_SIGNING_SECRET = "hydrogen.worker.county-hub.signing-secret";
    public static final String PROP_ALLOW_LOOPBACK_HTTP = "hydrogen.worker.county-hub.allow-loopback-http";
    public static final String PROP_DAILY_AT = "hydrogen.worker.county-hub.daily-at";
    public static final String PROP_ZONE = "hydrogen.district-time-zone";

    private static final LocalTime DEFAULT_DAILY_AT = LocalTime.of(23, 45);
    private static final ZoneId DEFAULT_ZONE = ZoneId.of("America/Detroit");

    private static final Logger log = LoggerFactory.getLogger(CountySnapshotPublisherWorker.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final TenantPoolManager pools;
    private final TenantRegistry registry;
    private final CountySnapshotAggregator aggregator;
    private final CountyHubClient hubClient;
    private final SigningSecret signingSecret;
    private final Clock clock;
    private final ZoneId zone;

    @Autowired
    public CountySnapshotPublisherWorker(
            TenantPoolManager pools,
            TenantRegistry registry,
            ObjectProvider<CountyHubClient> hubClientProvider,
            ObjectProvider<SigningSecret> signingSecretProvider,
            Environment environment) {
        this(pools, registry, resolveTransport(hubClientProvider, signingSecretProvider, environment),
                resolveZone(environment));
    }

    private CountySnapshotPublisherWorker(
            TenantPoolManager pools, TenantRegistry registry, Transport transport, ZoneId zone) {
        this(pools, registry, new CountySnapshotAggregator(), transport.client(), transport.secret(),
                Clock.systemUTC(), zone);
    }

    public CountySnapshotPublisherWorker(
            TenantPoolManager pools,
            TenantRegistry registry,
            CountySnapshotAggregator aggregator,
            CountyHubClient hubClient,
            SigningSecret signingSecret,
            Clock clock,
            ZoneId zone) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.aggregator = Objects.requireNonNull(aggregator, "aggregator");
        this.hubClient = Objects.requireNonNull(hubClient, "hubClient");
        this.signingSecret = Objects.requireNonNull(signingSecret, "signingSecret");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.zone = Objects.requireNonNull(zone, "zone");
    }

    public static DistrictTaskPayload payload(String districtSlug, LocalDate snapshotDate) {
        if (snapshotDate == null) {
            return new DistrictTaskPayload(districtSlug, "{}");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("snapshotDate", snapshotDate.toString());
        return new DistrictTaskPayload(districtSlug, JSON.writeValueAsString(body));
    }

    public static String instanceId(String districtSlug, LocalDate snapshotDate) {
        Objects.requireNonNull(snapshotDate, "snapshotDate");
        return DistrictTaskRunner.instanceId(districtSlug, "county-snapshot-" + snapshotDate);
    }

    @Bean
    OneTimeTask<DistrictTaskPayload> countySnapshotPublishOneTimeTask(DistrictTaskRunner runner) {
        Objects.requireNonNull(runner, "runner");
        return runner.oneTimeTask(TASK_NAME, this::publishBoundDistrict);
    }

    @Bean
    RecurringTask<Void> countySnapshotPublishSweepTask(DistrictTaskRunner runner, Environment environment) {
        String rawTime = environment.getProperty(PROP_DAILY_AT);
        LocalTime dailyAt = rawTime == null || rawTime.isBlank() ? DEFAULT_DAILY_AT : LocalTime.parse(rawTime.trim());
        return Tasks.recurring(RECURRING_TASK_NAME, Schedules.daily(zone, dailyAt))
                .execute((instance, context) -> publishAllEnabledDistricts(runner, LocalDate.now(clock.withZone(zone))));
    }

    /**
     * Aggregates, suppresses small cells ({@code n < 10}), signs, and publishes the County Hub snapshot for the
     * district currently bound in {@link TenantContext}, but ONLY when that district enabled the {@code county_hub}
     * module switch; a district that has not opted in publishes nothing (the result is empty, never an error, so the
     * one-time task is not retried).
     */
    public Optional<SignedCountySnapshot> publishBoundDistrict(DistrictTaskPayload payload) {
        Objects.requireNonNull(payload, "payload");
        TenantDescriptor tenant = TenantContext.requireCurrent();
        LocalDate date = resolveDate(payload.dataJson());
        DataSource ds = pools.primaryFor(tenant);
        return publishIfEnabled(ds, tenant.slug(), date);
    }

    private Optional<SignedCountySnapshot> publishIfEnabled(DataSource ds, String districtSlug, LocalDate date) {
        if (!aggregator.isCountyHubEnabled(ds)) {
            log.debug("Skipping county snapshot for district {}: county_hub module is disabled", districtSlug);
            return Optional.empty();
        }
        return Optional.of(publishDistrict(ds, districtSlug, date));
    }

    /**
     * Computes, signs, and publishes a single district's PII-free aggregate snapshot. Callers are responsible for
     * the {@code county_hub} opt-in check ({@link #publishBoundDistrict} and the sweep both perform it).
     */
    public SignedCountySnapshot publishDistrict(DataSource ds, String districtSlug, LocalDate snapshotDate) {
        CountySnapshotPayload aggregate = aggregator.aggregate(ds, districtSlug, snapshotDate);
        SignedCountySnapshot signed = sign(aggregate);
        hubClient.publish(signed);
        return signed;
    }

    /**
     * Sweeps all active districts that have enabled the {@code county_hub} module switch in
     * {@code dbo.district_modules}. One district's failure never blocks another district.
     */
    public List<SignedCountySnapshot> publishAllEnabledDistricts(DistrictTaskRunner runner, LocalDate snapshotDate) {
        Objects.requireNonNull(runner, "runner");
        LocalDate date = snapshotDate == null ? LocalDate.now(clock.withZone(zone)) : snapshotDate;
        List<SignedCountySnapshot> published = new ArrayList<>();
        for (TenantDescriptor tenant : registry.listActive()) {
            if (!tenant.isActive()) {
                continue;
            }
            try {
                runner.runUnchecked(payload(tenant.slug(), date), p -> {
                    DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
                    publishIfEnabled(ds, tenant.slug(), date).ifPresent(published::add);
                });
            } catch (RuntimeException e) {
                log.error("County Hub snapshot publish failed for district {} on {}", tenant.slug(), date, e);
            }
        }
        return List.copyOf(published);
    }

    /** Serializes {@code payload} to UTF-8 JSON and signs it with HMAC-SHA256 via {@link WebhookSigner}. */
    public SignedCountySnapshot sign(CountySnapshotPayload payload) {
        Objects.requireNonNull(payload, "payload");
        String json = JSON.writeValueAsString(payload);
        long epochSeconds = Instant.now(clock).getEpochSecond();
        WebhookSigner.SignedHeaders headers = WebhookSigner.sign(signingSecret, epochSeconds, json);
        return new SignedCountySnapshot(
                payload.districtSlug(),
                payload.snapshotDate(),
                payload,
                json,
                headers.timestamp(),
                headers.signature());
    }

    private LocalDate resolveDate(String dataJson) {
        if (dataJson == null || dataJson.isBlank()) {
            return LocalDate.now(clock.withZone(zone));
        }
        Map<String, Object> parsed = JSON.readValue(dataJson, MAP_TYPE);
        Object raw = parsed.get("snapshotDate");
        if (raw instanceof String s && !s.isBlank()) {
            return LocalDate.parse(s.trim());
        }
        return LocalDate.now(clock.withZone(zone));
    }

    private record Transport(CountyHubClient client, SigningSecret secret) {}

    /**
     * Resolves the hub client and signing secret together so the secret rule can depend on the transport: any client
     * that can send data off this host (an HTTP endpoint or a custom client bean) REQUIRES an explicit signing
     * secret and the worker refuses to start without one. Only the built-in log-only client, which sends nothing,
     * may run with an ephemeral secret (and says so loudly).
     */
    private static Transport resolveTransport(
            ObjectProvider<CountyHubClient> clientProvider,
            ObjectProvider<SigningSecret> secretProvider,
            Environment env) {
        CountyHubClient client = clientProvider.getIfAvailable();
        boolean sendsData = client != null;
        if (client == null) {
            String url = env.getProperty(PROP_ENDPOINT_URL, "");
            if (url != null && !url.isBlank()) {
                boolean loopbackHttp = Boolean.parseBoolean(env.getProperty(PROP_ALLOW_LOOPBACK_HTTP, "false"));
                client = new CountyHubClient.HttpCountyHubClient(URI.create(url.trim()), loopbackHttp);
                sendsData = true;
            } else {
                client = snapshot -> log.info(
                        "County Hub endpoint not configured ({}); generated signed snapshot for {} on {}",
                        PROP_ENDPOINT_URL, snapshot.districtSlug(), snapshot.snapshotDate());
            }
        }

        SigningSecret secret = secretProvider.getIfAvailable();
        if (secret == null) {
            String raw = env.getProperty(PROP_SIGNING_SECRET, "");
            if (raw != null && !raw.isBlank()) {
                secret = SigningSecret.of(raw.trim());
            }
        }
        if (secret == null) {
            if (sendsData) {
                throw new IllegalStateException("County Hub publishing is configured but " + PROP_SIGNING_SECRET
                        + " is not set; refusing to sign snapshots with an ephemeral random secret the hub could never verify");
            }
            log.warn("No {} configured and no County Hub endpoint; snapshots are only logged, signed with an ephemeral secret",
                    PROP_SIGNING_SECRET);
            secret = SigningSecret.of(SigningSecret.generate(new SecureRandom()));
        }
        return new Transport(client, secret);
    }

    private static ZoneId resolveZone(Environment env) {
        String raw = env.getProperty(PROP_ZONE, "");
        return raw == null || raw.isBlank() ? DEFAULT_ZONE : ZoneId.of(raw.trim());
    }
}
