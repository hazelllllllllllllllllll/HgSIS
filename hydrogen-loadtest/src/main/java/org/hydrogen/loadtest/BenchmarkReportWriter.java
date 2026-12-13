package org.hydrogen.loadtest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Renders a {@link LoadRunResult} as JSON (Jackson 3) for machines and as a Markdown SLO report
 * for people.
 */
public final class BenchmarkReportWriter {

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .build();

    private BenchmarkReportWriter() {}

    public static String toJson(LoadRunResult result) {
        Objects.requireNonNull(result, "result");
        return JSON.writeValueAsString(result);
    }

    public static void writeJson(Path outputPath, LoadRunResult result) throws IOException {
        write(outputPath, toJson(result) + "\n");
    }

    public static void writeMarkdown(Path outputPath, LoadRunResult result) throws IOException {
        write(outputPath, toMarkdown(result));
    }

    public static String toMarkdown(LoadRunResult result) {
        Objects.requireNonNull(result, "result");
        LoadRunResult.ConfigSummary c = result.config();
        LoadRunResult.RunCompletion done = result.completion();
        LatencyHistogram.Snapshot o = result.overall();
        SloVerdict v = result.verdict();

        StringBuilder sb = new StringBuilder(2048);
        sb.append("# Hydrogen 8 a.m. Rush Load Test\n\n");
        sb.append("- **SLO verdict:** ").append(v.passed() ? "PASS" : "FAIL")
                .append(v.leakDetected() ? " (cross-district leak)" : "").append('\n');
        sb.append("- **Target:** `").append(c.sanitizedBaseUrl()).append("` routed by ")
                .append(c.hostRoutingMode()).append(", credentials ").append(c.credentials()).append('\n');
        sb.append(fmt("- **Seed:** %d | **Request timeout:** %d ms | **Max duration:** %d ms | **Rate limit:** %s%n",
                c.seed(), c.requestTimeoutMillis(), c.maxDurationMillis(),
                c.maxRequestsPerSecond() == 0 ? "none" : c.maxRequestsPerSecond() + " req/s"));
        sb.append("- **Student IDs:** ").append(c.studentIds()).append(c.offline() ? " (offline stand-in)" : "")
                .append('\n');
        sb.append("- **Routes:** ").append(String.join("; ", c.pathTemplates().entrySet().stream()
                .map(e -> e.getKey() + " `" + e.getValue() + "`").toList())).append('\n');
        sb.append("- **Expected outcomes:** ");
        sb.append(String.join("; ", c.expectedStatuses().entrySet().stream()
                .map(e -> e.getKey() + " " + e.getValue()
                        + (c.expectedLocationPrefixes().containsKey(e.getKey())
                                ? " to " + c.expectedLocationPrefixes().get(e.getKey()) : ""))
                .toList())).append('\n');
        sb.append("- **Districts:** ").append(c.districtHostnames().size()).append(" (")
                .append(String.join(", ", c.districtHostnames())).append(")\n");
        sb.append(fmt("- **Students:** %,d | **Virtual users:** %d%n", c.totalStudents(), c.concurrency()));
        sb.append(fmt("- **Probe controls:** %d sent, %d failed (a failed control makes its probe inconclusive)%n",
                done.probeControls(), done.probeControlFailures()));
        sb.append(fmt("- **Requests:** warm-up %d/%d (%d failed, %d with 5xx), measured %d/%d%s%s%n",
                done.executedWarmup(), done.plannedWarmup(), done.warmupErrors(), done.warmup5xx(),
                done.executedMeasured(), done.plannedMeasured(),
                done.abortedOnLeak() ? " (stopped at first leak)" : "",
                done.deadlineReached() ? " (duration limit reached)" : ""));
        sb.append(fmt("- **Throughput:** %.2f req/s over %.2f ms%n", o.throughputRps(), o.elapsedWallNanos() / 1_000_000.0));
        sb.append(fmt("- **Latency (all):** min %.2f | p50 %.2f | p95 %.2f | p99 %.2f | max %.2f | mean %.2f ms%n",
                o.minMs(), o.p50Ms(), o.p95Ms(), o.p99Ms(), o.maxMs(), o.meanMs()));
        LatencyHistogram.ErrorLatency el = o.errorLatency();
        sb.append(fmt("- **Failed-request latency (all failures; only fast ones are kept out of the percentiles):** %d request(s) | p50 %.2f | p95 %.2f | max %.2f ms%n",
                el.count(), el.p50Ms(), el.p95Ms(), el.maxMs()));
        sb.append(fmt("- **Errors:** %d of %d (rate %.4f, budget %.4f) | **Cross-district leaks:** %d%n%n",
                o.errorCount(), o.totalRequests(), o.errorRate(), v.maxErrorRateBudget(), v.totalCrossTenantLeaks()));

        sb.append("| Endpoint | Requests | Errors | Leaks | p50 | p95 / budget | p99 / budget | Max | Status |\n");
        sb.append("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |\n");
        for (SloVerdict.EndpointSloResult row : v.endpointResults()) {
            sb.append(fmt("| %s | %d | %d | %d | %.2f ms | %.2f / %.0f ms | %.2f / %.0f ms | %.2f ms | %s |%n",
                    row.endpoint().displayName(), row.requests(), row.errors(), row.crossTenantLeaks(),
                    row.p50Ms(), row.p95Ms(), row.budgetP95Ms(), row.p99Ms(), row.budgetP99Ms(), row.maxMs(),
                    row.statusLabel()));
        }

        if (!o.statusCounts().isEmpty() || !o.errorBreakdown().isEmpty()) {
            sb.append("\n## Responses\n\n");
            for (Map.Entry<Integer, Long> e : o.statusCounts().entrySet()) {
                sb.append("- HTTP ").append(e.getKey()).append(": ").append(e.getValue()).append('\n');
            }
            for (Map.Entry<String, Long> e : o.errorBreakdown().entrySet()) {
                sb.append("- Error ").append(e.getKey()).append(": ").append(e.getValue()).append('\n');
            }
        }
        if (!v.warnings().isEmpty()) {
            sb.append("\n## Warnings\n\n");
            v.warnings().forEach(line -> sb.append("- ").append(line).append('\n'));
        }
        if (!v.violations().isEmpty()) {
            sb.append("\n## SLO violations\n\n");
            v.violations().forEach(line -> sb.append("- ").append(line).append('\n'));
        }
        if (!result.diagnostics().isEmpty()) {
            sb.append("\n## First problems seen\n\n");
            result.diagnostics().forEach(line -> sb.append("- ").append(line).append('\n'));
        }
        return sb.toString();
    }

    private static void write(Path outputPath, String content) throws IOException {
        Objects.requireNonNull(outputPath, "outputPath");
        Path parent = outputPath.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(outputPath, content, StandardCharsets.UTF_8);
    }

    private static String fmt(String format, Object... args) {
        return String.format(Locale.ROOT, format, args);
    }
}
