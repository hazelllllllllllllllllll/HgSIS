package org.hydrogen.cli;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.hydrogen.migrate.historical.AttendanceTranscriptSpecs;
import org.hydrogen.migrate.historical.DisciplineHealthAssessmentSpecs;
import org.hydrogen.migrate.historical.HistoricalCsvValidator;
import org.hydrogen.migrate.historical.HistoricalDomain;
import org.hydrogen.migrate.historical.HistoricalRowSpec;
import org.hydrogen.migrate.historical.HistoricalValidationReport;
import org.hydrogen.migrate.historical.SpedHistoricalSpec;

/**
 * Pure-JVM offline {@code preflight-historical} CLI subcommand for validating legacy SIS historical CSV
 * exports prior to staging or cutover ({@code V094}).
 *
 * <p>Exit codes:
 * <ul>
 *   <li>{@code 0} — CSV is ready for staging and commit (zero validation errors);</li>
 *   <li>{@code 1} — CSV is blocked by structural, clinical-note refusal, or row-level validation errors;</li>
 *   <li>{@code 2} — CLI usage error, unknown domain, unreadable file, or I/O error.</li>
 * </ul>
 *
 * <p>Outputs are strictly PII-free (reporting line numbers, finding codes, canonical fields, row counts,
 * raw source SHA-256, and order-independent canonical digest SHA-256).
 */
public final class CutoverPreflightCommand {

    private CutoverPreflightCommand() {}

    /** Executes {@code preflight-historical} using all historical domain specifications on the classpath. */
    public static int run(String[] args, InputStream in, PrintStream out, PrintStream err) {
        return run(args, in, out, err, buildDefaultValidator());
    }

    /** Executes {@code preflight-historical} using an explicit {@link HistoricalCsvValidator} (for tests). */
    static int run(
            String[] args,
            InputStream in,
            PrintStream out,
            PrintStream err,
            HistoricalCsvValidator validator) {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(out, "out");
        Objects.requireNonNull(err, "err");
        Objects.requireNonNull(validator, "validator");

        CliArgs parsed = CliArgs.parse(
                args,
                1,
                Set.of("json"),
                Set.of("domain", "input"),
                Set.of());
        if (parsed.help()) {
            printSubcommandUsage(out, validator);
            return HydrogenOfflineCli.EXIT_OK;
        }

        String rawDomain = parsed.require("domain");
        String inputPath = parsed.require("input");

        HistoricalDomain domain = HistoricalDomain.findByCode(rawDomain)
                .orElseThrow(() -> new CliArgs.UsageException(
                        "Unknown --domain '" + rawDomain + "'. Supported domains: "
                                + formatSupportedDomains(validator) + "."));

        HistoricalRowSpec spec = validator.specFor(domain)
                .orElseThrow(() -> new CliArgs.UsageException(
                        "Domain '" + domain.code() + "' is not registered in this CLI build. Supported domains: "
                                + formatSupportedDomains(validator) + "."));

        String sourceFileName;
        byte[] csvBytes;
        try {
            if ("-".equals(inputPath)) {
                sourceFileName = "stdin.csv";
                csvBytes = readBounded(in, HistoricalCsvValidator.DEFAULT_MAX_INPUT_BYTES);
            } else {
                Path path = Path.of(inputPath);
                if (!Files.isRegularFile(path)) {
                    throw new CliArgs.UsageException("Input CSV file does not exist: " + path);
                }
                long size = Files.size(path);
                if (size > HistoricalCsvValidator.DEFAULT_MAX_INPUT_BYTES) {
                    throw new CliArgs.UsageException(
                            "Input CSV file exceeds maximum allowed size of "
                                    + HistoricalCsvValidator.DEFAULT_MAX_INPUT_BYTES + " bytes: " + path);
                }
                sourceFileName = path.getFileName().toString();
                csvBytes = Files.readAllBytes(path);
            }
        } catch (IOException io) {
            throw new CliArgs.UsageException("Cannot read input CSV '" + inputPath + "': " + io.getMessage());
        }

        HistoricalValidationReport report = validator.validate(spec, sourceFileName, csvBytes);
        if (parsed.hasFlag("json")) {
            out.println(report.toSummaryJson());
        } else {
            out.print(report.toSummaryText());
        }

        return report.isReady()
                ? HydrogenOfflineCli.EXIT_OK
                : HydrogenOfflineCli.EXIT_VALIDATION_FAILURE;
    }

    /** Builds the default validator wired with all ten {@link HistoricalDomain} specifications. */
    public static HistoricalCsvValidator buildDefaultValidator() {
        List<HistoricalRowSpec> specs = new ArrayList<>();
        specs.addAll(AttendanceTranscriptSpecs.allSpecs());
        specs.addAll(DisciplineHealthAssessmentSpecs.allSpecs());
        specs.addAll(SpedHistoricalSpec.allSpecs());
        return new HistoricalCsvValidator(specs);
    }

    private static String formatSupportedDomains(HistoricalCsvValidator validator) {
        return validator.registeredDomains().stream()
                .sorted(Comparator.comparingInt(Enum::ordinal))
                .map(HistoricalDomain::code)
                .collect(Collectors.joining(", "));
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new CliArgs.UsageException(
                        "CSV input exceeds maximum allowed size of " + maxBytes + " bytes.");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    static void printSubcommandUsage(PrintStream target, HistoricalCsvValidator validator) {
        target.println("""
                Usage: hydrogen-cli preflight-historical --domain <domain_code> --input <csv_file|-> [--json]

                Validate a historical SIS CSV export offline, verify Tier-3 clinical-note refusals,
                and print a PII-free reconciliation summary with SHA-256 source and canonical digests.

                Registered Domains:
                  """ + formatSupportedDomains(validator) + """

                Exit Codes:
                  0  Ready for cutover staging (zero validation errors)
                  1  Blocked by header, clinical-note refusal, or row validation errors
                  2  CLI usage, unknown domain, or file I/O error""");
    }
}
