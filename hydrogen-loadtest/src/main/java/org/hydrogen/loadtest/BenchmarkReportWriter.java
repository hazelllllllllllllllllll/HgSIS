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
                .append(v.leakDetected() ? " (cross-district leak)" : "")
                .append(SloVerdict.OFFLINE_EVIDENCE.equals(v.evidence()) ? " (" + v.evidence() + ")" : "").append('\n');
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
        boolean timed = o.latencySamples() > 0L;
        sb.append(fmt("- **Latency (all, %d sample(s)):** min %s | p50 %s | p95 %s | p99 %s | max %s | mean %s%n",
                o.latencySamples(), ms(o.minMs(), timed), ms(o.p50Ms(), timed), ms(o.p95Ms(), timed),
                ms(o.p99Ms(), timed), ms(o.maxMs(), timed), ms(o.meanMs(), timed)));
        LatencyHistogram.ErrorLatency el = o.errorLatency();
        sb.append(fmt("- **Failed-request latency (all failures; only fast ones are kept out of the percentiles):** %d request(s) | p50 %.2f | p95 %.2f | max %.2f ms%n",
                el.count(), el.p50Ms(), el.p95Ms(), el.maxMs()));
        sb.append(fmt("- **Errors:** %d of %d (rate %.4f, budget %.4f) | **Cross-district leaks:** %d%n%n",
                o.errorCount(), o.totalRequests(), o.errorRate(), v.maxErrorRateBudget(), v.totalCrossTenantLeaks()));

        sb.append("| Endpoint | Requests | Errors | Leaks | p50 | p95 / budget | p99 / budget | Max | Status |\n");
        sb.append("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |\n");
        for (SloVerdict.EndpointSloResult row : v.endpointResults()) {
            boolean rowTimed = row.latencySamples() > 0L;
            sb.append(fmt("| %s | %d | %d | %d | %s | %s / %.0f ms | %s / %.0f ms | %s | %s |%n",
                    row.endpoint().displayName(), row.requests(), row.errors(), row.crossTenantLeaks(),
                    ms(row.p50Ms(), rowTimed), ms(row.p95Ms(), rowTimed), row.budgetP95Ms(), ms(row.p99Ms(), rowTimed),
                    row.budgetP99Ms(), ms(row.maxMs(), rowTimed), row.statusLabel()));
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

    /** A latency in ms, or {@code n/a} when nothing was timed (unknown is not zero). */
    private static String ms(double value, boolean hasSamples) {
        return hasSamples ? fmt("%.2f ms", value) : "n/a";
    }

    private static String fmt(String format, Object... args) {
        return String.format(Locale.ROOT, format, args);
    }
}
