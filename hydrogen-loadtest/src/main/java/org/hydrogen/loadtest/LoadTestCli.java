package org.hydrogen.loadtest;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Command-line entry point. Runs the 8 a.m. rush against a live Hydrogen ({@code --base-url}) or
 * against a built-in multi-district stand-in ({@code --offline}), then prints a human-readable
 * SLO report and the same result as JSON.
 *
 * <p>Exit codes: {@code 0} every SLO passed with no leak; {@code 1} an SLO failed, a
 * cross-district leak was seen, or the run could not complete; {@code 2} bad command-line usage.
 * Secrets are only accepted through environment variables, never as arguments.
 */
public final class LoadTestCli {

    public static final int EXIT_OK = 0;
    public static final int EXIT_SLO_FAILURE = 1;
    public static final int EXIT_USAGE_ERROR = 2;

    private static final Set<String> VALUE_OPTIONS = Set.of(
            "base-url", "hosts", "districts", "students", "concurrency", "warmup", "requests", "duration",
            "timeout-ms", "rate-limit", "seed", "host-mode", "p95-ms", "p99-ms", "max-error-rate", "path",
            "bearer-token-env", "session-cookie-env", "session-cookie-name", "format", "out-json", "out-md",
            "offline-delay", "expect", "expect-location", "student-ids", "csrf-token-env", "csrf-header-name", "credentials", "max-body-bytes");
    private static final Set<String> FLAG_OPTIONS = Set.of(
            "offline", "offline-leak", "require-own-marker", "no-fail-fast", "unsafe-allow-expect-error-status",
            "unsafe-shared-credential", "allow-synthetic-ids");
    private static final Set<String> FORBIDDEN_SECRET_OPTIONS = Set.of(
            "token", "bearer-token", "bearer", "password", "secret", "api-key", "cookie", "session-cookie", "csrf-token",
            "csrf");

    private static final java.util.regex.Pattern ENV_VAR_NAME = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private LoadTestCli() {}

    public static void main(String[] args) {
        // Must happen before the JDK HTTP client initializes, so Host-header routing works.
        if (System.getProperty("jdk.httpclient.allowRestrictedHeaders") == null) {
            System.setProperty("jdk.httpclient.allowRestrictedHeaders", "host");
        }
        System.exit(run(args, System.out, System.err));
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        return run(args, out, err, System::getenv);
    }

    public static int run(String[] args, PrintStream out, PrintStream err, Function<String, String> env) {
        return run(args, out, err, env, config -> new EightAmRushWorkload().run(config));
    }

    /** As {@link #run(String[], PrintStream, PrintStream, Function)}, with the live-run step injectable for tests. */
    static int run(String[] args, PrintStream out, PrintStream err, Function<String, String> env,
            Function<LoadTestConfig, LoadRunResult> liveRun) {
        Objects.requireNonNull(out, "out");
        Objects.requireNonNull(err, "err");
        Objects.requireNonNull(env, "env");
        Options options;
        LoadTestConfig config;
        try {
            options = parse(args == null ? new String[0] : args);
            if (options.help) {
                printUsage(out);
                return EXIT_OK;
            }
            config = buildConfig(options, env);
        } catch (UsageException usage) {
            err.println("Usage error: " + usage.getMessage());
            err.println("Run with --help for options.");
            return EXIT_USAGE_ERROR;
        }

        String format = options.values.getOrDefault("format", "both");
        LoadRunResult result;
        try {
            if (options.flags.contains("offline")) {
                SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(config);
                try (OfflineDistrictServer server = new OfflineDistrictServer(plan)) {
                    server.injectCrossTenantLeak(options.flags.contains("offline-leak"));
                    if (config.hostRoutingMode() == HostRoutingMode.X_FORWARDED_HOST) {
                        // the harness is the stand-in's only proxy; Hydrogen needs the same trust configured
                        server.trustForwardedHostFrom("127.0.0.1");
                    }
                    parseOfflineDelays(options.values.get("offline-delay")).forEach(server::delay);
                    LoadTestConfig live = config.withBaseUri(server.baseUri());
                    result = new EightAmRushWorkload().run(live, SyntheticDistrictPlan.generate(live));
                }
            } else {
                result = liveRun.apply(config);
            }
        } catch (UsageException usage) {
            err.println("Usage error: " + usage.getMessage());
            return EXIT_USAGE_ERROR;
        } catch (RuntimeException failure) {
            // includes IllegalStateException: a runtime failure, not bad usage, so exit 1
            err.println("Run failed: " + SecretRedactor.redact(String.valueOf(failure), config.allSecrets()));
            return EXIT_SLO_FAILURE;
        }

        result.verdict().warnings().forEach(w -> err.println("Warning: " + w));
        String json = BenchmarkReportWriter.toJson(result);
        String markdown = BenchmarkReportWriter.toMarkdown(result);
        switch (format) {
            case "json" -> out.println(json);
            case "text" -> out.print(markdown);
            default -> {
                out.print(markdown);
                out.println();
                out.println("## JSON");
                out.println();
                out.println(json);
            }
        }
        try {
            String outJson = options.values.get("out-json");
            if (outJson != null) {
                BenchmarkReportWriter.writeJson(Path.of(outJson), result);
            }
            String outMd = options.values.get("out-md");
            if (outMd != null) {
                BenchmarkReportWriter.writeMarkdown(Path.of(outMd), result);
            }
        } catch (IOException | RuntimeException io) {
            err.println("Could not write report file: " + io.getMessage());
            return EXIT_SLO_FAILURE;
        }
        return result.verdict().passed() ? EXIT_OK : EXIT_SLO_FAILURE;
    }

    private static LoadTestConfig buildConfig(Options o, Function<String, String> env) {
        Map<String, String> v = o.values;
        boolean offline = o.flags.contains("offline");
        if (!offline && !v.containsKey("base-url")) {
            throw new UsageException("--base-url <http://host:port> is required (or use --offline).");
        }
        if (offline && v.containsKey("base-url")) {
            throw new UsageException("--offline and --base-url cannot be combined.");
        }
        if (!offline && (o.flags.contains("offline-leak") || v.containsKey("offline-delay"))) {
            throw new UsageException("--offline-leak and --offline-delay only apply with --offline.");
        }
        URI baseUri = LoadTestConfig.DEFAULT_BASE_URI;
        if (v.containsKey("base-url")) {
            try {
                baseUri = URI.create(v.get("base-url").strip());
            } catch (IllegalArgumentException bad) {
                throw new UsageException("--base-url is not a valid URI.");
            }
        }

        LoadTestConfig.Builder b = LoadTestConfig.builder(baseUri);
        if (v.containsKey("hosts")) {
            if (v.containsKey("districts")) {
                throw new UsageException("--hosts and --districts cannot be combined; --hosts sets the district count.");
            }
            List<String> hosts = Arrays.stream(v.get("hosts").split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
            if (hosts.isEmpty()) {
                throw new UsageException("--hosts needs at least one hostname.");
            }
            if (hosts.size() > LoadTestConfig.MAX_DISTRICTS) {
                throw new UsageException("--hosts accepts at most " + LoadTestConfig.MAX_DISTRICTS
                        + " districts, got " + hosts.size() + ".");
            }
            b.districtHostnames(hosts);
        }
        if (v.containsKey("districts")) {
            int n = intOption(v, "districts", 1);
            if (n > LoadTestConfig.MAX_DISTRICTS) {
                throw new UsageException("--districts must be at most " + LoadTestConfig.MAX_DISTRICTS + ", got " + n + ".");
            }
            b.districtCount(n);
        }
        if (v.containsKey("students")) {
            b.totalStudents(intOption(v, "students", 1));
        }
        if (v.containsKey("concurrency")) {
            b.concurrency(intOption(v, "concurrency", 1));
        }
        if (v.containsKey("warmup")) {
            b.warmupRequests(intOption(v, "warmup", 0));
        }
        if (v.containsKey("requests")) {
            b.measuredRequests(intOption(v, "requests", 1));
        }
        if (v.containsKey("duration")) {
            b.maxDuration(Duration.ofSeconds(intOption(v, "duration", 1)));
        }
        if (v.containsKey("timeout-ms")) {
            b.requestTimeout(Duration.ofMillis(intOption(v, "timeout-ms", 1)));
        }
        if (v.containsKey("rate-limit")) {
            b.maxRequestsPerSecond(intOption(v, "rate-limit", 0));
        }
        if (v.containsKey("seed")) {
            try {
                b.seed(Long.parseLong(v.get("seed").strip()));
            } catch (NumberFormatException e) {
                throw new UsageException("--seed must be a whole number.");
            }
        }
        if (v.containsKey("host-mode")) {
            b.hostRoutingMode(switch (v.get("host-mode").strip().toLowerCase(Locale.ROOT)) {
                case "host", "host-header" -> HostRoutingMode.HOST_HEADER;
                case "x-forwarded-host" -> HostRoutingMode.X_FORWARDED_HOST;
                case "subdomain" -> HostRoutingMode.SUBDOMAIN_URI;
                default -> throw new UsageException("--host-mode must be host-header, x-forwarded-host or subdomain.");
            });
        }
        if (v.containsKey("p95-ms")) {
            budgets("p95-ms", v.get("p95-ms")).forEach(b::p95BudgetMs);
        }
        if (v.containsKey("p99-ms")) {
            budgets("p99-ms", v.get("p99-ms")).forEach(b::p99BudgetMs);
        }
        if (v.containsKey("max-error-rate")) {
            try {
                b.maxErrorRate(Double.parseDouble(v.get("max-error-rate").strip()));
            } catch (NumberFormatException e) {
                throw new UsageException("--max-error-rate must be a number between 0 and 1.");
            }
        }
        if (v.containsKey("path")) {
            for (Map.Entry<EndpointKind, String> e : keyed("path", v.get("path")).entrySet()) {
                b.pathTemplate(e.getKey(), e.getValue());
            }
        }
        if (v.containsKey("expect")) {
            keyed("expect", v.get("expect")).forEach((kind, raw) -> b.expectedStatuses(kind, statuses(kind, raw)));
        }
        if (v.containsKey("expect-location")) {
            keyed("expect-location", v.get("expect-location")).forEach(b::expectedLocationPrefix);
        }
        if (v.containsKey("student-ids")) {
            b.studentIdFixtures(readStudentIds(v.get("student-ids").strip()));
        }
        if (v.containsKey("max-body-bytes")) {
            b.maxBodyBytes(intOption(v, "max-body-bytes", 1));
        }
        b.allowExpectErrorStatus(o.flags.contains("unsafe-allow-expect-error-status"));
        b.offline(offline);
        b.requireOwnMarker(o.flags.contains("require-own-marker"));
        b.failFastOnLeak(!o.flags.contains("no-fail-fast"));

        if (v.containsKey("bearer-token-env") && v.containsKey("session-cookie-env")) {
            throw new UsageException("Use either --bearer-token-env or --session-cookie-env, not both.");
        }
        if (v.containsKey("session-cookie-name") && !v.containsKey("session-cookie-env") && !v.containsKey("credentials")) {
            throw new UsageException("--session-cookie-name needs --session-cookie-env.");
        }
        CredentialProvider credentials = CredentialProvider.none();
        if (v.containsKey("bearer-token-env")) {
            credentials = CredentialProvider.bearer(secretFromEnv(env, v.get("bearer-token-env")));
        }
        if (v.containsKey("session-cookie-env")) {
            String value = secretFromEnv(env, v.get("session-cookie-env"));
            try {
                credentials = CredentialProvider.sessionCookie(v.getOrDefault("session-cookie-name", "HYDROGEN_SESSION"), value);
            } catch (IllegalArgumentException bad) {
                throw new UsageException(bad.getMessage() + ".");
            }
        }
        if (v.containsKey("csrf-header-name") && !v.containsKey("csrf-token-env") && !v.containsKey("credentials")) {
            throw new UsageException("--csrf-header-name needs --csrf-token-env.");
        }
        if (v.containsKey("csrf-token-env")) {
            String token = secretFromEnv(env, v.get("csrf-token-env"));
            try {
                credentials = credentials.withCsrfToken(
                        v.getOrDefault("csrf-header-name", CredentialProvider.DEFAULT_CSRF_HEADER).strip(), () -> token);
            } catch (IllegalArgumentException bad) {
                throw new UsageException(bad.getMessage() + ".");
            }
        }
        b.credentials(credentials);
        if (v.containsKey("credentials")) {
            if (v.containsKey("bearer-token-env") || v.containsKey("session-cookie-env") || v.containsKey("csrf-token-env")) {
                throw new UsageException("--credentials gives every district its own cookie and CSRF token; do not "
                        + "combine it with --bearer-token-env, --session-cookie-env or --csrf-token-env.");
            }
            b.districtCredentials(readCredentials(v.get("credentials").strip(), env,
                    v.getOrDefault("session-cookie-name", "HYDROGEN_SESSION"),
                    v.getOrDefault("csrf-header-name", CredentialProvider.DEFAULT_CSRF_HEADER).strip()));
        }
        String format = v.getOrDefault("format", "both");
        if (!Set.of("both", "json", "text").contains(format)) {
            throw new UsageException("--format must be both, json or text.");
        }
        LoadTestConfig config;
        try {
            config = b.build();
        } catch (IllegalArgumentException invalid) {
            throw new UsageException(invalid.getMessage() + ".");
        }
        boolean liveMulti = !offline && config.districtCount() > 1;
        if (liveMulti && config.credentials().kind() != CredentialProvider.Kind.NONE
                && !o.flags.contains("unsafe-shared-credential")) {
            throw new UsageException("a Hydrogen session only exists on its own district's hosts, so one shared credential "
                    + "is anonymous in every other district. Give each district its own with --credentials <file>, or "
                    + "pass --unsafe-shared-credential if your deployment really shares sessions.");
        }
        if (liveMulti && config.studentIdFixtures().isEmpty() && !o.flags.contains("allow-synthetic-ids")) {
            throw new UsageException("a live run across districts needs real student IDs (--student-ids <file>); with "
                    + "synthetic IDs every probe's positive control fails, so the run is guaranteed to FAIL. Pass "
                    + "--allow-synthetic-ids to run it anyway.");
        }
        return config;
    }

    /**
     * Reads per-district credentials: one {@code <district hostname>,<cookie env var>,<csrf env var>} per line
     * (the CSRF column may be empty). The file names environment variables only; secrets never live in it.
     */
    private static Map<String, CredentialProvider> readCredentials(String file, Function<String, String> env,
            String cookieName, String csrfHeader) {
        List<String> lines;
        try {
            lines = java.nio.file.Files.readAllLines(Path.of(file), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException unreadable) {
            throw new UsageException("--credentials: cannot read " + file + ".");
        }
        Map<String, CredentialProvider> out = new LinkedHashMap<>();
        int lineNo = 0;
        for (String line : lines) {
            lineNo++;
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("#")) {
                continue;
            }
            String[] parts = t.split(",", -1);
            if (parts.length < 2 || parts.length > 3 || parts[0].isBlank() || parts[1].isBlank()) {
                throw new UsageException("--credentials line " + lineNo
                        + " must be <district hostname>,<cookie env var>,<csrf env var (optional)>.");
            }
            String host = parts[0].strip().toLowerCase(Locale.ROOT);
            for (int col = 1; col < parts.length; col++) {
                String name = parts[col].strip();
                if (!(col == 2 && name.isEmpty()) && !ENV_VAR_NAME.matcher(name).matches()) {
                    // never echo it: someone may have pasted the secret itself here
                    throw new UsageException("--credentials line " + lineNo + ": not a valid environment variable name.");
                }
            }
            CredentialProvider provider;
            try {
                provider = CredentialProvider.sessionCookie(cookieName, secretFromEnv(env, parts[1]));
                if (parts.length == 3 && !parts[2].isBlank()) {
                    String csrf = secretFromEnv(env, parts[2]);
                    provider = provider.withCsrfToken(csrfHeader, () -> csrf);
                }
            } catch (IllegalArgumentException bad) {
                throw new UsageException("--credentials line " + lineNo + ": " + bad.getMessage() + ".");
            }
            if (out.put(host, provider) != null) {
                throw new UsageException("--credentials lists " + host + " more than once.");
            }
        }
        if (out.isEmpty()) {
            throw new UsageException("--credentials: " + file + " lists no districts.");
        }
        return out;
    }

    private static String secretFromEnv(Function<String, String> env, String variable) {
        String name = variable.strip();
        if (name.isEmpty()) {
            throw new UsageException("an environment variable name is required.");
        }
        String value = env.apply(name);
        if (value == null || value.isBlank()) {
            throw new UsageException("environment variable " + name + " is not set or is empty.");
        }
        if (value.chars().anyMatch(c -> c == '\r' || c == '\n')) {
            throw new UsageException("environment variable " + name + " must be a single line.");
        }
        return value.strip();
    }

    /** {@code 250} sets every endpoint; {@code attendance_submit=100,smart_home=150} sets some. */
    private static Map<EndpointKind, Double> budgets(String option, String raw) {
        Map<EndpointKind, Double> out = new EnumMap<>(EndpointKind.class);
        if (!raw.contains("=")) {
            double all = positiveDouble(option, raw);
            for (EndpointKind kind : EndpointKind.values()) {
                out.put(kind, all);
            }
            return out;
        }
        keyed(option, raw).forEach((kind, value) -> out.put(kind, positiveDouble(option, value)));
        return out;
    }

    private static Map<EndpointKind, String> keyed(String option, String raw) {
        Map<EndpointKind, String> out = new EnumMap<>(EndpointKind.class);
        for (String part : raw.split(",")) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                throw new UsageException("--" + option + " entries must look like <endpoint>=<value>.");
            }
            EndpointKind kind = EndpointKind.fromKey(part.substring(0, eq));
            if (kind == null) {
                throw new UsageException("--" + option + ": unknown endpoint '" + part.substring(0, eq).strip()
                        + "'; expected one of " + Arrays.stream(EndpointKind.values()).map(EndpointKind::key).toList() + ".");
            }
            out.put(kind, part.substring(eq + 1).strip());
        }
        return out;
    }

    /**
     * Reads a student ID fixture: one {@code <district hostname>,<student id>} per line; blank lines and
     * lines starting with {@code #} are skipped.
     */
    private static Map<String, List<Long>> readStudentIds(String file) {
        List<String> lines;
        try {
            lines = java.nio.file.Files.readAllLines(Path.of(file), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException unreadable) {
            throw new UsageException("--student-ids: cannot read " + file + ".");
        }
        Map<String, List<Long>> out = new LinkedHashMap<>();
        int lineNo = 0;
        for (String line : lines) {
            lineNo++;
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("#")) {
                continue;
            }
            String[] parts = t.split(",");
            if (parts.length != 2) {
                throw new UsageException("--student-ids line " + lineNo + " must be <district hostname>,<student id>.");
            }
            try {
                out.computeIfAbsent(parts[0].strip().toLowerCase(Locale.ROOT), k -> new java.util.ArrayList<>())
                        .add(Long.parseLong(parts[1].strip()));
            } catch (NumberFormatException e) {
                throw new UsageException("--student-ids line " + lineNo + ": the student id must be a whole number.");
            }
        }
        if (out.isEmpty()) {
            throw new UsageException("--student-ids: " + file + " has no student IDs.");
        }
        return out;
    }

    /**
     * {@code 303} or {@code 200/304}: the statuses that count as success for one endpoint. {@code /} needs
     * no shell quoting; {@code |} is also accepted when quoted.
     */
    private static java.util.Set<Integer> statuses(EndpointKind kind, String raw) {
        java.util.Set<Integer> out = new java.util.LinkedHashSet<>();
        for (String part : raw.split("[/|]")) {
            try {
                out.add(Integer.parseInt(part.strip()));
            } catch (NumberFormatException e) {
                throw new UsageException("--expect " + kind.key() + " needs HTTP statuses such as 303 or 200/304.");
            }
        }
        return out;
    }

    private static Map<EndpointKind, Long> parseOfflineDelays(String raw) {
        Map<EndpointKind, Long> out = new EnumMap<>(EndpointKind.class);
        if (raw == null) {
            return out;
        }
        keyed("offline-delay", raw).forEach((kind, value) -> {
            try {
                long ms = Long.parseLong(value);
                if (ms < 0) {
                    throw new NumberFormatException();
                }
                out.put(kind, ms);
            } catch (NumberFormatException e) {
                throw new UsageException("--offline-delay values must be whole milliseconds >= 0.");
            }
        });
        return out;
    }

    private static double positiveDouble(String option, String raw) {
        try {
            double d = Double.parseDouble(raw.strip());
            if (!(d > 0.0) || Double.isInfinite(d)) {
                throw new NumberFormatException();
            }
            return d;
        } catch (NumberFormatException e) {
            throw new UsageException("--" + option + " values must be positive milliseconds.");
        }
    }

    private static int intOption(Map<String, String> v, String option, int min) {
        try {
            int n = Integer.parseInt(v.get(option).strip());
            if (n < min) {
                throw new UsageException("--" + option + " must be >= " + min + ", got " + n + ".");
            }
            return n;
        } catch (NumberFormatException e) {
            throw new UsageException("--" + option + " must be a whole number.");
        }
    }

    private record Options(boolean help, Map<String, String> values, Set<String> flags) {}

    private static Options parse(String[] args) {
        if (args.length == 0) {
            throw new UsageException("--base-url <http://host:port> or --offline is required.");
        }
        Map<String, String> values = new LinkedHashMap<>();
        java.util.LinkedHashSet<String> flags = new java.util.LinkedHashSet<>();
        for (int i = 0; i < args.length; i++) {
            String token = args[i];
            if ("-h".equals(token) || "--help".equals(token)) {
                return new Options(true, Map.of(), Set.of());
            }
            if (!token.startsWith("--") || token.length() <= 2) {
                throw new UsageException("unexpected argument; options start with --.");
            }
            int eq = token.indexOf('=');
            String name = eq >= 0 ? token.substring(2, eq) : token.substring(2);
            if (FORBIDDEN_SECRET_OPTIONS.contains(name)) {
                throw new UsageException("--" + name + " is not accepted; pass secrets with --bearer-token-env or "
                        + "--session-cookie-env <ENV_VAR>.");
            }
            if (FLAG_OPTIONS.contains(name)) {
                if (eq >= 0) {
                    throw new UsageException("--" + name + " takes no value.");
                }
                if (!flags.add(name)) {
                    throw new UsageException("--" + name + " given more than once.");
                }
                continue;
            }
            if (!VALUE_OPTIONS.contains(name)) {
                throw new UsageException("unknown option --" + name + ".");
            }
            if (values.containsKey(name)) {
                throw new UsageException("--" + name + " given more than once.");
            }
            String value;
            if (eq >= 0) {
                value = token.substring(eq + 1);
            } else if (i + 1 < args.length) {
                value = args[++i];
            } else {
                throw new UsageException("--" + name + " needs a value.");
            }
            if (value.isBlank()) {
                throw new UsageException("--" + name + " needs a non-empty value.");
            }
            values.put(name, value);
        }
        return new Options(false, values, flags);
    }

    private static void printUsage(PrintStream target) {
        target.println("""
                Usage: hydrogen-loadtest (--base-url <http://host:port> | --offline) [options]

                Target and districts
                  --base-url <uri>              Hydrogen to test (connects here; districts picked by Host header)
                  --offline                     Run against a built-in multi-district stand-in instead
                  --hosts <h1,h2,...>           District hostnames, at most 20 (default: synthetic district-NN.localtest.me)
                  --districts <n>               Number of synthetic districts, 1-20 (default 20)
                  --host-mode <mode>            host-header (default), x-forwarded-host or subdomain
                  --student-ids <file>          Real student IDs, one "<district hostname>,<id>" per line, for
                                                student records, probes and their positive controls
                                                (without it, a live run's probes are inconclusive)
                  --path <endpoint>=<template>  Override routes, e.g. attendance_submit=/att/{sectionId}
                                                or smart_home=/home (default /students, see README)
                  --expect <endpoint>=<s/s>,... Statuses that count as success, e.g. smart_home=200/304
                                                (defaults: quick_jump_search 303, smart_home 200,
                                                student_record 200, attendance_submit 200/201/204,
                                                cross_tenant_probe 403/404)
                  --unsafe-allow-expect-error-status  Let --expect accept 401/403/404/405/5xx for normal
                                                endpoints (a missing route could pass; warned loudly)
                  --expect-location <endpoint>=<path>,...  An expected redirect must stay on the
                                                district host under this path (quick_jump_search: /students).
                                                A redirect to /sign-in is always an error.

                Load shape
                  --students <n>                Students across all districts (default 50000)
                  --concurrency <n>             Virtual-thread users (default 200)
                  --warmup <n>                  Untimed warm-up requests, still leak-checked (default 40)
                  --requests <n>                Measured requests (default 1000)
                  --duration <seconds>          Stop after this long; unfinished requests fail the run (default 300)
                  --timeout-ms <ms>             Per-request timeout (default 5000)
                  --max-body-bytes <n>          Largest response body read (default 2097152, 1024-67108864);
                                                a larger body is a BODY_TOO_LARGE error
                  --rate-limit <n>              Max requests per second, 0 = unlimited (default 0)
                  --seed <n>                    Seed for the deterministic schedule

                SLOs
                  --p95-ms <ms | endpoint=ms,...>  p95 budgets (defaults 100-200 ms per endpoint)
                  --p99-ms <ms | endpoint=ms,...>  p99 budgets (defaults 250-400 ms per endpoint)
                  --max-error-rate <0..0.99>    Allowed error rate, below 1 (default 0: one error fails);
                                                a run where every request failed always fails
                  --require-own-marker          Every 2xx body must name its own district
                  --no-fail-fast                Keep going after the first cross-district leak

                Credentials (read from the environment, never from arguments)
                  --bearer-token-env <VAR>      Send "Authorization: Bearer $VAR"
                  --session-cookie-env <VAR>    Send "Cookie: <name>=$VAR"
                  --session-cookie-name <name>  Cookie name (default HYDROGEN_SESSION, as hydrogen-web names it)
                  --csrf-token-env <VAR>        Send "<header>: $VAR" on POSTs (attendance submit needs it)
                  --csrf-header-name <name>     CSRF header (default X-CSRF-TOKEN)
                  --credentials <file>          Per-district credentials, one line each:
                                                <district hostname>,<cookie env var>,<csrf env var or empty>
                                                (env var names only; required for live multi-district runs)
                  --unsafe-shared-credential    Allow one shared credential on a live multi-district run
                  --allow-synthetic-ids         Allow a live multi-district run without --student-ids

                Output
                  --format <both|json|text>     stdout format (default both)
                  --out-json <path>             Also write the JSON result here
                  --out-md <path>               Also write the Markdown report here
                  --offline-leak                (--offline) make the stand-in leak across districts
                  --offline-delay <endpoint=ms,...>  (--offline) slow endpoints down

                Endpoints: attendance_submit, quick_jump_search, student_record, smart_home, cross_tenant_probe

                Exit codes
                  0  every SLO passed and no cross-district leak
                  1  an SLO failed, a cross-district leak was seen, or the run could not complete
                     (including a runtime failure)
                  2  bad command-line usage""");
    }

    private static final class UsageException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }
}
