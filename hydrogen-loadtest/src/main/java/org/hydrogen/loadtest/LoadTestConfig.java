package org.hydrogen.loadtest;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Immutable settings for one 8 a.m. rush run: target, districts, load shape, SLO thresholds and
 * optional credentials. {@link #toString()} never prints secrets or URI userinfo.
 *
 * <p>Districts are either an explicit list of up to {@value #MAX_DISTRICTS} hostnames (one per
 * district, routed with the {@code Host} header by default) or, when the list is empty,
 * {@code districtCount} synthetic hostnames {@code district-01.localtest.me}, ...
 */
public record LoadTestConfig(
        URI baseUri,
        List<String> districtHostnames,
        int districtCount,
        int totalStudents,
        int concurrency,
        int warmupRequests,
        int measuredRequests,
        Duration maxDuration,
        Duration requestTimeout,
        int maxRequestsPerSecond,
        long seed,
        HostRoutingMode hostRoutingMode,
        Map<EndpointKind, Double> p95BudgetsMs,
        Map<EndpointKind, Double> p99BudgetsMs,
        Map<EndpointKind, String> pathTemplates,
        Map<EndpointKind, Set<Integer>> expectedStatuses,
        Map<EndpointKind, String> expectedLocationPrefixes,
        double maxErrorRate,
        Map<String, List<Long>> studentIdFixtures,
        boolean allowExpectErrorStatus,
        int maxBodyBytes,
        boolean requireOwnMarker,
        boolean failFastOnLeak,
        boolean offline,
        CredentialProvider credentials,
        Map<String, CredentialProvider> districtCredentials) {

    public static final int MAX_DISTRICTS = 20;
    /** Virtual users; far above any real bell rush, low enough not to exhaust the client's sockets. */
    public static final int MAX_CONCURRENCY = 10_000;
    /** Measured requests; every one keeps an exact latency sample, so this bounds memory (~32 MB). */
    public static final int MAX_MEASURED_REQUESTS = 2_000_000;
    public static final int MAX_WARMUP_REQUESTS = 1_000_000;
    /** Each district's student IDs live in a block of a million, so a district can hold at most this many. */
    public static final int MAX_STUDENTS_PER_DISTRICT = 999_999;
    public static final Duration MAX_REQUEST_TIMEOUT = Duration.ofMinutes(5);
    public static final Duration MAX_DURATION = Duration.ofHours(24);
    public static final int DEFAULT_MAX_BODY_BYTES = 2 * 1024 * 1024;
    public static final int MIN_BODY_BYTES_LIMIT = 1_024;
    public static final int MAX_BODY_BYTES_LIMIT = 64 * 1024 * 1024;
    public static final URI DEFAULT_BASE_URI = URI.create("http://127.0.0.1:8080");
    public static final int DEFAULT_DISTRICT_COUNT = 20;
    public static final int DEFAULT_TOTAL_STUDENTS = 50_000;
    public static final int DEFAULT_CONCURRENCY = 200;
    public static final int DEFAULT_WARMUP_REQUESTS = 40;
    public static final int DEFAULT_MEASURED_REQUESTS = 1_000;
    public static final long DEFAULT_SEED = 0x4859_4452_4F47_454EL; // "HYDROGEN"

    private static final Pattern HOSTNAME = Pattern.compile(
            "(?i)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*");

    public LoadTestConfig {
        Objects.requireNonNull(baseUri, "baseUri");
        String scheme = baseUri.getScheme() == null ? "" : baseUri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("baseUri must use http or https");
        }
        if (baseUri.getHost() == null || baseUri.getHost().isBlank()) {
            throw new IllegalArgumentException("baseUri must name a host");
        }

        List<String> hosts = new ArrayList<>();
        if (districtHostnames != null) {
            Set<String> seenHosts = new HashSet<>();
            Set<String> seenSlugs = new HashSet<>();
            for (String raw : districtHostnames) {
                String host = Objects.requireNonNull(raw, "district hostname").strip().toLowerCase(Locale.ROOT);
                if (host.isEmpty() || host.length() > 253 || !HOSTNAME.matcher(host).matches()) {
                    throw new IllegalArgumentException("invalid district hostname '" + raw + "'");
                }
                if (!seenHosts.add(host)) {
                    throw new IllegalArgumentException("duplicate district hostname '" + host + "'");
                }
                if (!seenSlugs.add(slugOf(host))) {
                    throw new IllegalArgumentException(
                            "district hostnames must differ in their first label; '" + slugOf(host) + "' repeats");
                }
                hosts.add(host);
            }
        }
        districtHostnames = List.copyOf(hosts);
        if (!districtHostnames.isEmpty()) {
            districtCount = districtHostnames.size();
        }
        if (districtCount < 1 || districtCount > MAX_DISTRICTS) {
            throw new IllegalArgumentException(
                    "district count must be between 1 and " + MAX_DISTRICTS + ", got " + districtCount);
        }
        if (totalStudents < districtCount) {
            throw new IllegalArgumentException(
                    "totalStudents (" + totalStudents + ") must be >= district count (" + districtCount + ")");
        }
        long maxStudents = (long) districtCount * MAX_STUDENTS_PER_DISTRICT;
        if (totalStudents > maxStudents) {
            throw new IllegalArgumentException("totalStudents must be at most " + maxStudents + " ("
                    + MAX_STUDENTS_PER_DISTRICT + " per district) for " + districtCount + " district(s), got "
                    + totalStudents);
        }
        if (concurrency < 1) {
            throw new IllegalArgumentException("concurrency must be >= 1, got " + concurrency);
        }
        if (concurrency > MAX_CONCURRENCY) {
            throw new IllegalArgumentException("concurrency must be at most " + MAX_CONCURRENCY + ", got " + concurrency);
        }
        if (warmupRequests > MAX_WARMUP_REQUESTS) {
            throw new IllegalArgumentException(
                    "warmupRequests must be at most " + MAX_WARMUP_REQUESTS + ", got " + warmupRequests);
        }
        int minimum = minimumMeasuredRequests(districtCount);
        if (measuredRequests < minimum) {
            throw new IllegalArgumentException("measuredRequests must be at least " + minimum + " for " + districtCount
                    + " district(s), so every district gets each of the 4 endpoints"
                    + (districtCount >= 2 ? " and is the target of a probe" : "") + "; got " + measuredRequests);
        }
        if (measuredRequests > MAX_MEASURED_REQUESTS) {
            throw new IllegalArgumentException(
                    "measuredRequests must be at most " + MAX_MEASURED_REQUESTS + ", got " + measuredRequests);
        }
        if (warmupRequests < 0) {
            throw new IllegalArgumentException("warmupRequests must be >= 0, got " + warmupRequests);
        }
        if (measuredRequests < 1) {
            throw new IllegalArgumentException("measuredRequests must be >= 1, got " + measuredRequests);
        }
        if (maxBodyBytes < MIN_BODY_BYTES_LIMIT || maxBodyBytes > MAX_BODY_BYTES_LIMIT) {
            throw new IllegalArgumentException("maxBodyBytes must be between " + MIN_BODY_BYTES_LIMIT + " and "
                    + MAX_BODY_BYTES_LIMIT + ", got " + maxBodyBytes);
        }
        requirePositive(maxDuration, "maxDuration");
        requirePositive(requestTimeout, "requestTimeout");
        if (maxDuration.compareTo(MAX_DURATION) > 0) {
            throw new IllegalArgumentException("maxDuration must be at most " + MAX_DURATION.toHours() + " hours, got "
                    + maxDuration.toSeconds() + " s");
        }
        if (requestTimeout.compareTo(MAX_REQUEST_TIMEOUT) > 0) {
            throw new IllegalArgumentException("requestTimeout must be at most " + MAX_REQUEST_TIMEOUT.toMillis()
                    + " ms, got " + requestTimeout.toMillis() + " ms");
        }
        if (maxRequestsPerSecond < 0) {
            throw new IllegalArgumentException("maxRequestsPerSecond must be >= 0, got " + maxRequestsPerSecond);
        }
        Objects.requireNonNull(hostRoutingMode, "hostRoutingMode");
        if (Double.isNaN(maxErrorRate) || maxErrorRate < 0.0 || maxErrorRate >= 1.0) {
            throw new IllegalArgumentException(
                    "maxErrorRate must be at least 0.0 and strictly below 1.0, got " + maxErrorRate);
        }

        p95BudgetsMs = normalizeBudgets(p95BudgetsMs, true, "p95");
        p99BudgetsMs = normalizeBudgets(p99BudgetsMs, false, "p99");
        EnumMap<EndpointKind, String> paths = new EnumMap<>(EndpointKind.class);
        for (EndpointKind kind : EndpointKind.values()) {
            if (kind.defaultPathTemplate() != null) {
                paths.put(kind, kind.defaultPathTemplate());
            }
        }
        if (pathTemplates != null) {
            pathTemplates.forEach((kind, template) -> {
                Objects.requireNonNull(kind, "path endpoint");
                if (kind == EndpointKind.CROSS_TENANT_PROBE) {
                    throw new IllegalArgumentException("cross_tenant_probe has no path of its own; it follows "
                            + "student_record, so set the path for student_record instead");
                }
                if (template == null || !template.startsWith("/") || template.chars().anyMatch(Character::isWhitespace)) {
                    throw new IllegalArgumentException("path for " + kind.key() + " must start with '/' and have no spaces");
                }
                paths.put(kind, template);
            });
        }
        pathTemplates = Collections.unmodifiableMap(paths);
        expectedStatuses = normalizeExpectedStatuses(expectedStatuses, allowExpectErrorStatus);
        studentIdFixtures = normalizeFixtures(studentIdFixtures, districtHostnames, districtCount);
        expectedLocationPrefixes = normalizeLocationPrefixes(expectedLocationPrefixes);
        credentials = credentials == null ? CredentialProvider.none() : credentials;
        districtCredentials = normalizeDistrictCredentials(districtCredentials, districtHostnames, districtCount);
        if (!districtCredentials.isEmpty() && credentials.kind() != CredentialProvider.Kind.NONE) {
            throw new IllegalArgumentException("use either one shared credential or per-district credentials, not both");
        }
    }

    /**
     * The fewest measured requests that can send every normal endpoint to every district and, with two or
     * more districts, aim one probe at each: {@code 4 x districts}, plus {@code districts} for probes.
     */
    public static int minimumMeasuredRequests(int districtCount) {
        return districtCount * 4 + (districtCount >= 2 ? districtCount : 0);
    }

    /** The first DNS label of a hostname, used as the district slug. */
    public static String slugOf(String hostname) {
        int dot = hostname.indexOf('.');
        return dot < 0 ? hostname : hostname.substring(0, dot);
    }

    public double p95BudgetMs(EndpointKind kind) {
        return p95BudgetsMs.get(Objects.requireNonNull(kind, "kind"));
    }

    public double p99BudgetMs(EndpointKind kind) {
        return p99BudgetsMs.get(Objects.requireNonNull(kind, "kind"));
    }

    /** The path template for {@code kind}; the probe always uses the student record template. */
    public String pathTemplate(EndpointKind kind) {
        Objects.requireNonNull(kind, "kind");
        return pathTemplates.get(kind == EndpointKind.CROSS_TENANT_PROBE ? EndpointKind.STUDENT_RECORD : kind);
    }

    /** Every endpoint's path template by key, the probe included. */
    public Map<String, String> pathTemplatesByKey() {
        Map<String, String> byKey = new java.util.LinkedHashMap<>();
        for (EndpointKind kind : EndpointKind.values()) {
            byKey.put(kind.key(), pathTemplate(kind));
        }
        return byKey;
    }

    /** The credential a request to {@code hostname} carries: that district's own, or the shared one. */
    public CredentialProvider credentialsFor(String hostname) {
        CredentialProvider own = districtCredentials.get(hostname);
        return own == null ? credentials : own;
    }

    /** Every secret as it is right now, across the shared and per-district credentials, for redaction. */
    public List<String> allSecrets() {
        List<String> out = new ArrayList<>(credentials.currentSecrets());
        districtCredentials.values().forEach(c -> out.addAll(c.currentSecrets()));
        return out;
    }

    /** A redacted description of the credentials, for reports. */
    public String describeCredentials() {
        if (districtCredentials.isEmpty()) {
            return credentials.describe()
                    + (credentials.kind() != CredentialProvider.Kind.NONE && districtCount > 1 ? " (shared by every district)" : "");
        }
        StringBuilder sb = new StringBuilder("per-district (" + districtCredentials.size() + "): ");
        List<String> parts = new ArrayList<>();
        districtCredentials.forEach((host, c) -> parts.add(host + " " + c.describe()));
        return sb.append(String.join("; ", parts)).toString();
    }

    /** Where probe and student record IDs come from, for reports. */
    public String studentIdSource() {
        if (studentIdFixtures.isEmpty()) {
            return "synthetic (generated; they only exist on the offline stand-in)";
        }
        int total = studentIdFixtures.values().stream().mapToInt(List::size).sum();
        return "fixture file (" + total + " ids across " + studentIdFixtures.size() + " districts)";
    }

    /** The statuses that count as success for {@code kind}. */
    public Set<Integer> expectedStatuses(EndpointKind kind) {
        return expectedStatuses.get(Objects.requireNonNull(kind, "kind"));
    }

    /** The path an expected redirect must stay under, or {@code null} for any same-host path. */
    public String expectedLocationPrefix(EndpointKind kind) {
        return expectedLocationPrefixes.get(Objects.requireNonNull(kind, "kind"));
    }

    public static Builder builder() {
        return builder(DEFAULT_BASE_URI);
    }

    public static Builder builder(URI baseUri) {
        return new Builder(baseUri);
    }

    /** A copy with a different base URI (used by offline mode once its server is listening). */
    public LoadTestConfig withBaseUri(URI newBaseUri) {
        return new LoadTestConfig(newBaseUri, districtHostnames, districtCount, totalStudents, concurrency,
                warmupRequests, measuredRequests, maxDuration, requestTimeout, maxRequestsPerSecond, seed,
                hostRoutingMode, p95BudgetsMs, p99BudgetsMs, pathTemplates, expectedStatuses, expectedLocationPrefixes,
                maxErrorRate, studentIdFixtures, allowExpectErrorStatus, maxBodyBytes, requireOwnMarker,
                failFastOnLeak, offline, credentials, districtCredentials);
    }

    @Override
    public String toString() {
        return "LoadTestConfig[baseUri=" + SecretRedactor.sanitizeUri(baseUri)
                + ", districts=" + (districtHostnames.isEmpty() ? districtCount + " synthetic" : districtHostnames)
                + ", totalStudents=" + totalStudents
                + ", concurrency=" + concurrency
                + ", warmupRequests=" + warmupRequests
                + ", measuredRequests=" + measuredRequests
                + ", maxDuration=" + maxDuration
                + ", requestTimeout=" + requestTimeout
                + ", maxRequestsPerSecond=" + maxRequestsPerSecond
                + ", hostRoutingMode=" + hostRoutingMode
                + ", p95BudgetsMs=" + budgetsByKey(p95BudgetsMs)
                + ", p99BudgetsMs=" + budgetsByKey(p99BudgetsMs)
                + ", seed=" + seed
                + ", pathTemplates=" + pathTemplatesByKey()
                + ", studentIds=" + studentIdSource()
                + ", expectedStatuses=" + statusesByKey(expectedStatuses)
                + ", maxErrorRate=" + maxErrorRate
                + ", requireOwnMarker=" + requireOwnMarker
                + ", failFastOnLeak=" + failFastOnLeak
                + ", offline=" + offline
                + ", credentials=" + describeCredentials()
                + "]";
    }

    static Map<String, String> pathsByKey(Map<EndpointKind, String> paths) {
        Map<String, String> byKey = new java.util.LinkedHashMap<>();
        for (EndpointKind kind : EndpointKind.values()) {
            if (paths.get(kind) != null) {
                byKey.put(kind.key(), paths.get(kind));
            }
        }
        return byKey;
    }

    static Map<String, List<Integer>> statusesByKey(Map<EndpointKind, Set<Integer>> statuses) {
        Map<String, List<Integer>> byKey = new java.util.LinkedHashMap<>();
        for (EndpointKind kind : EndpointKind.values()) {
            byKey.put(kind.key(), statuses.get(kind).stream().sorted().toList());
        }
        return byKey;
    }

    private static Map<String, Double> budgetsByKey(Map<EndpointKind, Double> budgets) {
        Map<String, Double> byKey = new java.util.LinkedHashMap<>();
        budgets.forEach((k, v) -> byKey.put(k.key(), v));
        return byKey;
    }

    private static Map<EndpointKind, Double> normalizeBudgets(
            Map<EndpointKind, Double> given, boolean p95, String label) {
        EnumMap<EndpointKind, Double> out = new EnumMap<>(EndpointKind.class);
        for (EndpointKind kind : EndpointKind.values()) {
            out.put(kind, p95 ? kind.defaultP95BudgetMs() : kind.defaultP99BudgetMs());
        }
        if (given != null) {
            given.forEach((kind, value) -> {
                Objects.requireNonNull(kind, label + " budget endpoint");
                if (value == null || value.isNaN() || value <= 0.0) {
                    throw new IllegalArgumentException(label + " budget for " + kind.key() + " must be > 0 ms");
                }
                out.put(kind, value);
            });
        }
        return Collections.unmodifiableMap(out);
    }

    private static List<String> districtHosts(List<String> hostnames, int districtCount) {
        List<String> districts = new ArrayList<>();
        for (int n = 1; n <= districtCount; n++) {
            districts.add(hostnames.isEmpty() ? SyntheticDistrictPlan.syntheticHostname(n, districtCount) : hostnames.get(n - 1));
        }
        return districts;
    }

    private static Map<String, CredentialProvider> normalizeDistrictCredentials(
            Map<String, CredentialProvider> given, List<String> hostnames, int districtCount) {
        if (given == null || given.isEmpty()) {
            return Map.of();
        }
        List<String> districts = districtHosts(hostnames, districtCount);
        Map<String, CredentialProvider> byHost = new java.util.HashMap<>();
        given.forEach((rawHost, provider) -> {
            String host = Objects.requireNonNull(rawHost, "credential hostname").strip().toLowerCase(Locale.ROOT);
            if (!districts.contains(host)) {
                throw new IllegalArgumentException("credentials name '" + host + "', which is not one of the districts "
                        + districts);
            }
            if (byHost.put(host, Objects.requireNonNull(provider, "credential")) != null) {
                throw new IllegalArgumentException("credentials list " + host + " more than once");
            }
        });
        Map<String, CredentialProvider> ordered = new java.util.LinkedHashMap<>();
        for (String host : districts) {
            CredentialProvider c = byHost.get(host);
            if (c == null) {
                throw new IllegalArgumentException("credentials have no entry for district " + host
                        + "; every district needs its own");
            }
            ordered.put(host, c);
        }
        return Collections.unmodifiableMap(ordered);
    }

    private static Map<String, List<Long>> normalizeFixtures(
            Map<String, List<Long>> given, List<String> hostnames, int districtCount) {
        if (given == null || given.isEmpty()) {
            return Map.of();
        }
        List<String> districts = districtHosts(hostnames, districtCount);
        Map<String, List<Long>> out = new java.util.LinkedHashMap<>();
        given.forEach((rawHost, ids) -> {
            String host = Objects.requireNonNull(rawHost, "fixture hostname").strip().toLowerCase(Locale.ROOT);
            if (!districts.contains(host)) {
                throw new IllegalArgumentException("student ID fixture names '" + host
                        + "', which is not one of the districts " + districts);
            }
            if (ids == null || ids.isEmpty() || ids.stream().anyMatch(id -> id == null || id < 1L)) {
                throw new IllegalArgumentException("student ID fixture for " + host + " needs positive IDs");
            }
            out.merge(host, List.copyOf(ids), (a, b) -> {
                List<Long> both = new ArrayList<>(a);
                both.addAll(b);
                return List.copyOf(both);
            });
        });
        for (String host : districts) {
            if (!out.containsKey(host)) {
                throw new IllegalArgumentException("student ID fixture has no IDs for district " + host
                        + "; every district needs at least one");
            }
        }
        Map<String, List<Long>> ordered = new java.util.LinkedHashMap<>();
        districts.forEach(h -> ordered.put(h, out.get(h)));
        return Collections.unmodifiableMap(ordered);
    }

    /** Statuses that mean a route is missing, refused or broken; expecting them can turn a 404 into a pass. */
    static boolean isErrorStatus(int status) {
        return status == 401 || status == 403 || status == 404 || status == 405 || status >= 500;
    }

    /** Non-probe endpoints whose expected statuses include an {@link #isErrorStatus error status}. */
    public Map<String, List<Integer>> expectedErrorStatuses() {
        Map<String, List<Integer>> out = new java.util.LinkedHashMap<>();
        for (EndpointKind kind : EndpointKind.values()) {
            if (kind == EndpointKind.CROSS_TENANT_PROBE) {
                continue;
            }
            List<Integer> bad = expectedStatuses.get(kind).stream().filter(LoadTestConfig::isErrorStatus).sorted().toList();
            if (!bad.isEmpty()) {
                out.put(kind.key(), bad);
            }
        }
        return out;
    }

    private static Map<EndpointKind, Set<Integer>> normalizeExpectedStatuses(
            Map<EndpointKind, Set<Integer>> given, boolean allowErrorStatus) {
        EnumMap<EndpointKind, Set<Integer>> out = new EnumMap<>(EndpointKind.class);
        for (EndpointKind kind : EndpointKind.values()) {
            out.put(kind, kind.defaultExpectedStatuses());
        }
        if (given != null) {
            given.forEach((kind, statuses) -> {
                Objects.requireNonNull(kind, "expected status endpoint");
                if (statuses == null || statuses.isEmpty()) {
                    throw new IllegalArgumentException("expected statuses for " + kind.key() + " must not be empty");
                }
                for (Integer status : statuses) {
                    if (status == null || status < 100 || status > 599) {
                        throw new IllegalArgumentException("expected statuses for " + kind.key()
                                + " must be HTTP statuses from 100 to 599, got " + status);
                    }
                    if (kind == EndpointKind.CROSS_TENANT_PROBE && status >= 500) {
                        throw new IllegalArgumentException("cross_tenant_probe cannot expect a 5xx (" + status
                                + "): a crashing server is not isolation");
                    }
                    if (kind != EndpointKind.CROSS_TENANT_PROBE && isErrorStatus(status) && !allowErrorStatus) {
                        throw new IllegalArgumentException("expected statuses for " + kind.key() + " include " + status
                                + ", which would count a missing, refused or failing route as success; pass "
                                + "--unsafe-allow-expect-error-status if you really mean it");
                    }
                }
                out.put(kind, Set.copyOf(statuses));
            });
        }
        return Collections.unmodifiableMap(out);
    }

    private static Map<EndpointKind, String> normalizeLocationPrefixes(Map<EndpointKind, String> given) {
        Map<EndpointKind, String> out = new java.util.HashMap<>();
        for (EndpointKind kind : EndpointKind.values()) {
            out.put(kind, kind.defaultLocationPrefix());
        }
        if (given != null) {
            given.forEach((kind, prefix) -> {
                Objects.requireNonNull(kind, "location prefix endpoint");
                if (prefix == null) {
                    out.put(kind, null); // no prefix: any same-host path
                    return;
                }
                if (!prefix.startsWith("/") || prefix.startsWith("//")
                        || prefix.chars().anyMatch(Character::isWhitespace)) {
                    throw new IllegalArgumentException("redirect prefix for " + kind.key()
                            + " must be a path starting with a single '/'");
                }
                if (ResponseClassifier.isSignInPath(prefix)) {
                    throw new IllegalArgumentException("redirect prefix for " + kind.key()
                            + " cannot be the sign-in page; a redirect to sign-in is always an error");
                }
                out.put(kind, prefix);
            });
        }
        return Collections.unmodifiableMap(out);
    }

    private static void requirePositive(Duration d, String name) {
        Objects.requireNonNull(d, name);
        if (d.isZero() || d.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
    }

    public static final class Builder {
        private URI baseUri;
        private final List<String> districtHostnames = new ArrayList<>();
        private int districtCount = DEFAULT_DISTRICT_COUNT;
        private int totalStudents = DEFAULT_TOTAL_STUDENTS;
        private int concurrency = DEFAULT_CONCURRENCY;
        private int warmupRequests = DEFAULT_WARMUP_REQUESTS;
        private int measuredRequests = DEFAULT_MEASURED_REQUESTS;
        private Duration maxDuration = Duration.ofMinutes(5);
        private Duration requestTimeout = Duration.ofSeconds(5);
        private int maxRequestsPerSecond;
        private long seed = DEFAULT_SEED;
        private HostRoutingMode hostRoutingMode = HostRoutingMode.HOST_HEADER;
        private final EnumMap<EndpointKind, Double> p95BudgetsMs = new EnumMap<>(EndpointKind.class);
        private final EnumMap<EndpointKind, Double> p99BudgetsMs = new EnumMap<>(EndpointKind.class);
        private final EnumMap<EndpointKind, String> pathTemplates = new EnumMap<>(EndpointKind.class);
        private final EnumMap<EndpointKind, Set<Integer>> expectedStatuses = new EnumMap<>(EndpointKind.class);
        private final EnumMap<EndpointKind, String> expectedLocationPrefixes = new EnumMap<>(EndpointKind.class);
        private double maxErrorRate;
        private Map<String, List<Long>> studentIdFixtures = Map.of();
        private boolean allowExpectErrorStatus;
        private int maxBodyBytes = DEFAULT_MAX_BODY_BYTES;
        private boolean requireOwnMarker;
        private boolean failFastOnLeak = true;
        private boolean offline;
        private CredentialProvider credentials = CredentialProvider.none();
        private Map<String, CredentialProvider> districtCredentials = Map.of();

        private Builder(URI baseUri) {
            this.baseUri = Objects.requireNonNull(baseUri, "baseUri");
        }

        public Builder baseUri(URI value) {
            this.baseUri = Objects.requireNonNull(value, "baseUri");
            return this;
        }

        public Builder districtHostnames(List<String> hostnames) {
            this.districtHostnames.clear();
            this.districtHostnames.addAll(hostnames);
            return this;
        }

        public Builder districtCount(int value) {
            this.districtCount = value;
            return this;
        }

        public Builder totalStudents(int value) {
            this.totalStudents = value;
            return this;
        }

        public Builder concurrency(int value) {
            this.concurrency = value;
            return this;
        }

        public Builder warmupRequests(int value) {
            this.warmupRequests = value;
            return this;
        }

        public Builder measuredRequests(int value) {
            this.measuredRequests = value;
            return this;
        }

        public Builder maxDuration(Duration value) {
            this.maxDuration = value;
            return this;
        }

        public Builder requestTimeout(Duration value) {
            this.requestTimeout = value;
            return this;
        }

        public Builder maxRequestsPerSecond(int value) {
            this.maxRequestsPerSecond = value;
            return this;
        }

        public Builder seed(long value) {
            this.seed = value;
            return this;
        }

        public Builder hostRoutingMode(HostRoutingMode value) {
            this.hostRoutingMode = Objects.requireNonNull(value, "hostRoutingMode");
            return this;
        }

        public Builder p95BudgetMs(EndpointKind kind, double budgetMs) {
            this.p95BudgetsMs.put(Objects.requireNonNull(kind, "kind"), budgetMs);
            return this;
        }

        public Builder p99BudgetMs(EndpointKind kind, double budgetMs) {
            this.p99BudgetsMs.put(Objects.requireNonNull(kind, "kind"), budgetMs);
            return this;
        }

        /** Sets the same p95 budget on every endpoint. */
        public Builder allP95BudgetsMs(double budgetMs) {
            for (EndpointKind kind : EndpointKind.values()) {
                p95BudgetsMs.put(kind, budgetMs);
            }
            return this;
        }

        /** Sets the same p99 budget on every endpoint. */
        public Builder allP99BudgetsMs(double budgetMs) {
            for (EndpointKind kind : EndpointKind.values()) {
                p99BudgetsMs.put(kind, budgetMs);
            }
            return this;
        }

        public Builder pathTemplate(EndpointKind kind, String template) {
            this.pathTemplates.put(Objects.requireNonNull(kind, "kind"), template);
            return this;
        }

        /** The statuses that count as success for {@code kind} (replaces the default set). */
        public Builder expectedStatuses(EndpointKind kind, Set<Integer> statuses) {
            this.expectedStatuses.put(Objects.requireNonNull(kind, "kind"), statuses);
            return this;
        }

        /** The path an expected redirect from {@code kind} must stay under. */
        public Builder expectedLocationPrefix(EndpointKind kind, String prefix) {
            this.expectedLocationPrefixes.put(Objects.requireNonNull(kind, "kind"), prefix);
            return this;
        }

        /**
         * Real student IDs per district hostname, used for student record requests, probes and their
         * positive controls instead of synthetic IDs. Every district needs at least one.
         */
        public Builder studentIdFixtures(Map<String, List<Long>> value) {
            this.studentIdFixtures = Objects.requireNonNull(value, "studentIdFixtures");
            return this;
        }

        /** Allows 401/403/404/405/5xx as expected statuses for normal endpoints (the verdict warns loudly). */
        public Builder allowExpectErrorStatus(boolean value) {
            this.allowExpectErrorStatus = value;
            return this;
        }

        /** The largest response body read; a larger one is a {@code BODY_TOO_LARGE} error. */
        public Builder maxBodyBytes(int value) {
            this.maxBodyBytes = value;
            return this;
        }

        public Builder maxErrorRate(double value) {
            this.maxErrorRate = value;
            return this;
        }

        public Builder requireOwnMarker(boolean value) {
            this.requireOwnMarker = value;
            return this;
        }

        public Builder failFastOnLeak(boolean value) {
            this.failFastOnLeak = value;
            return this;
        }

        /** Marks a run against the built-in offline stand-in rather than a live Hydrogen. */
        public Builder offline(boolean value) {
            this.offline = value;
            return this;
        }

        /** Each district's own credential, by hostname; Hydrogen sessions only exist on their own district. */
        public Builder districtCredentials(Map<String, CredentialProvider> value) {
            this.districtCredentials = Objects.requireNonNull(value, "districtCredentials");
            return this;
        }

        public Builder credentials(CredentialProvider value) {
            this.credentials = Objects.requireNonNull(value, "credentials");
            return this;
        }

        public LoadTestConfig build() {
            return new LoadTestConfig(baseUri, districtHostnames, districtCount, totalStudents, concurrency,
                    warmupRequests, measuredRequests, maxDuration, requestTimeout, maxRequestsPerSecond, seed,
                    hostRoutingMode, p95BudgetsMs, p99BudgetsMs, pathTemplates, expectedStatuses, expectedLocationPrefixes,
                maxErrorRate, studentIdFixtures, allowExpectErrorStatus, maxBodyBytes, requireOwnMarker,
                    failFastOnLeak, offline, credentials, districtCredentials);
        }
    }
}
