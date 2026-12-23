package org.hydrogen.cli;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import org.hydrogen.reporting.tsql.ErrorCode;
import org.hydrogen.reporting.tsql.TsqlAllowlistValidator;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.hydrogen.reporting.tsql.ValidationResult;
import org.hydrogen.spi.ComponentManifest;
import org.hydrogen.spi.LoadedPlugins;
import org.hydrogen.spi.PluginDescriptor;
import org.hydrogen.spi.PluginSecurityException;
import org.hydrogen.spi.PluginTrust;
import org.hydrogen.spi.SignedPluginLoader;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.attendance.CountDayInput;
import org.hydrogen.spi.attendance.CountDayReport;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.state.mi.StateCompliancePackRegistry;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Standalone offline CLI utility ({@code hydrogen-cli.jar}) for DBAs and RESA staff.
 *
 * <p>Operates 100% offline on local files/stdin with zero Spring, zero JDBC, and zero database connections.
 * Exit codes follow POSIX convention:
 * <ul>
 *   <li>{@code 0} — valid query / clean audit / simulation complete / plugins verified</li>
 *   <li>{@code 1} — validation rejection, Count Day audit finding, unknown compliance pack, or refused plugin JAR</li>
 *   <li>{@code 2} — CLI usage error, missing environment variable, unreadable file, or malformed JSON input</li>
 * </ul>
 */
public final class HydrogenOfflineCli {

    public static final int EXIT_OK = 0;
    public static final int EXIT_VALIDATION_FAILURE = 1;
    public static final int EXIT_USAGE_ERROR = 2;

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
            .build();

    private HydrogenOfflineCli() {}

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        return run(args, System.in, out, err, System::getenv);
    }

    public static int run(
            String[] args,
            InputStream in,
            PrintStream out,
            PrintStream err,
            Function<String, String> env) {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(out, "out");
        Objects.requireNonNull(err, "err");
        Objects.requireNonNull(env, "env");

        if (args == null || args.length == 0) {
            err.println("Missing subcommand.");
            printUsage(err);
            return EXIT_USAGE_ERROR;
        }

        String command = args[0];
        if ("-h".equals(command) || "--help".equals(command)) {
            printUsage(out);
            return EXIT_OK;
        }

        try {
            return switch (command) {
                case "lint-sql" -> runLintSql(args, in, out);
                case "audit-count-day" -> runAuditCountDay(args, in, out, err);
                case "simulate-gpa-mmc" -> runSimulateGpaMmc(args, in, out, err);
                case "verify-plugins" -> runVerifyPlugins(args, out, err, env);
                case "preflight-historical" -> CutoverPreflightCommand.run(args, in, out, err);
                default -> {
                    err.println("Unknown subcommand: " + command);
                    printUsage(err);
                    yield EXIT_USAGE_ERROR;
                }
            };
        } catch (CliArgs.UsageException usage) {
            err.println("Usage error: " + usage.getMessage());
            return EXIT_USAGE_ERROR;
        } catch (RuntimeException unexpected) {
            err.println("Input error: " + (unexpected.getMessage() != null ? unexpected.getMessage() : unexpected.getClass().getSimpleName()));
            return EXIT_USAGE_ERROR;
        }
    }

    // ---------------------------------------------------------------- 1. lint-sql

    private record LintSqlOutput(
            boolean valid,
            String normalizedSql,
            List<String> referencedViews,
            Integer projectedColumnCount,
            ErrorCode errorCode,
            String reason) {}

    private static int runLintSql(String[] args, InputStream in, PrintStream out) {
        CliArgs parsed = CliArgs.parse(
                args,
                1,
                Set.of("allow-restricted", "json"),
                Set.of("file", "sql"),
                Set.of());
        if (parsed.help()) {
            printUsage(out);
            return EXIT_OK;
        }

        String fileOpt = parsed.optional("file");
        String sqlOpt = parsed.optional("sql");
        if ((fileOpt == null) == (sqlOpt == null)) {
            throw new CliArgs.UsageException("Specify exactly one of --file <path> or --sql <query>.");
        }

        String rawSql = sqlOpt != null ? sqlOpt : readTextInput(fileOpt, in);
        ValidationPolicy policy = parsed.hasFlag("allow-restricted")
                ? ValidationPolicy.allowingRestricted()
                : ValidationPolicy.DEFAULT;

        ValidationResult result = new TsqlAllowlistValidator().validate(rawSql, policy);

        if (parsed.hasFlag("json")) {
            Integer colCount = result.projectedColumnCount().isPresent()
                    ? result.projectedColumnCount().getAsInt()
                    : null;
            writeJson(out, new LintSqlOutput(
                    result.valid(),
                    result.sql(),
                    result.referencedViews(),
                    colCount,
                    result.errorCode(),
                    result.reason()));
        } else if (result.valid()) {
            out.println("VALID");
            out.println("Normalized SQL: " + result.sql());
            out.println("Referenced views: "
                    + (result.referencedViews().isEmpty() ? "(none)" : String.join(", ", result.referencedViews())));
        } else {
            out.println("REJECTED [" + result.errorCode() + "]: " + result.reason());
        }
        return result.valid() ? EXIT_OK : EXIT_VALIDATION_FAILURE;
    }

    // ---------------------------------------------------------------- 2. audit-count-day

    private static int runAuditCountDay(String[] args, InputStream in, PrintStream out, PrintStream err) {
        CliArgs parsed = CliArgs.parse(
                args,
                1,
                Set.of("json"),
                Set.of("state", "year", "input"),
                Set.of());
        if (parsed.help()) {
            printUsage(out);
            return EXIT_OK;
        }

        String state = parsed.require("state");
        int year = parseYear(parsed.require("year"));
        String inputSource = parsed.require("input");
        String rawJson = readTextInput(inputSource, in);

        CountDayInput input;
        try {
            input = JSON.readValue(rawJson, CountDayInput.class);
        } catch (JacksonException | IllegalArgumentException badJson) {
            throw new CliArgs.UsageException("Invalid Count Day input JSON: " + badJson.getMessage());
        }
        if (input == null) {
            throw new CliArgs.UsageException("Count Day input JSON must be an object, not null.");
        }

        StateCompliancePack pack;
        try {
            pack = resolveCompliancePack(state, year);
        } catch (NoSuchElementException missingPack) {
            err.println(missingPack.getMessage());
            return EXIT_VALIDATION_FAILURE;
        }

        CountDayReport report = pack.countDayAuditor().audit(input);
        if (parsed.hasFlag("json")) {
            writeJson(out, report);
        } else {
            CountDayReport.Summary s = report.summary();
            out.println("Count Day Audit (" + pack.key() + ") — " + report.countDay());
            out.println("Students: " + s.totalStudents()
                    + " (counted_full=" + s.countedFull()
                    + ", in_window=" + s.inWindow()
                    + ", needs_prior_attendance=" + s.needsPriorAttendance()
                    + ", unmarked=" + s.unmarked()
                    + ", partial_fte=" + s.partialFte()
                    + ", not_counted=" + s.notCounted() + ")");
            out.println("FTE: countable " + s.countableFte() + " / enrolled " + s.enrolledFte());
            for (CountDayReport.Row row : report.rows()) {
                out.println("  student=" + row.studentId()
                        + " enrollment=" + row.enrollmentId()
                        + " status=" + row.status()
                        + " fte=" + row.countableFte() + "/" + row.enrolledFte()
                        + " classes=" + row.countedClasses() + "/" + row.totalClasses());
            }
        }

        boolean allCountedFull = report.summary().countedFull() == report.summary().totalStudents();
        return allCountedFull ? EXIT_OK : EXIT_VALIDATION_FAILURE;
    }

    // ---------------------------------------------------------------- 3. simulate-gpa-mmc

    private static int runSimulateGpaMmc(String[] args, InputStream in, PrintStream out, PrintStream err) {
        CliArgs parsed = CliArgs.parse(
                args,
                1,
                Set.of("json"),
                Set.of("state", "year", "input"),
                Set.of());
        if (parsed.help()) {
            printUsage(out);
            return EXIT_OK;
        }

        String state = parsed.require("state");
        int year = parseYear(parsed.require("year"));
        String inputSource = parsed.require("input");
        String rawJson = readTextInput(inputSource, in);

        TranscriptSimulator.TranscriptFileInput fileInput;
        try {
            fileInput = JSON.readValue(rawJson, TranscriptSimulator.TranscriptFileInput.class);
        } catch (JacksonException | IllegalArgumentException badJson) {
            throw new CliArgs.UsageException("Invalid transcript input JSON: " + badJson.getMessage());
        }

        StateCompliancePack pack;
        try {
            pack = resolveCompliancePack(state, year);
        } catch (NoSuchElementException missingPack) {
            err.println(missingPack.getMessage());
            return EXIT_VALIDATION_FAILURE;
        }

        TranscriptSimulator.SimulationReport report = TranscriptSimulator.simulate(pack, fileInput);
        if (parsed.hasFlag("json")) {
            writeJson(out, report);
        } else {
            out.println("GPA & MMC Simulation (" + pack.key() + ")");
            out.println("Unweighted GPA: "
                    + (report.gpa().unweightedGpa() != null ? report.gpa().unweightedGpa() : "N/A")
                    + " | Weighted GPA: "
                    + (report.gpa().weightedGpa() != null ? report.gpa().weightedGpa() : "N/A"));
            out.println("Credits Earned: " + report.gpa().creditsEarned()
                    + " (attempted " + report.gpa().creditsAttempted()
                    + ", MMC required " + report.graduationAudit().totalRequired() + ")");
            out.println("MMC Status: " + report.graduationAudit().status());
            if (report.areaDeficits().isEmpty()) {
                out.println("MMC Area Deficits: none");
            } else {
                out.println("MMC Area Deficits:");
                for (TranscriptSimulator.AreaDeficit deficit : report.areaDeficits()) {
                    out.println("  - " + deficit.area() + " (" + deficit.label() + "): earned "
                            + deficit.earned() + " / required " + deficit.required()
                            + " (deficit " + deficit.remaining() + ")");
                }
            }
            for (GraduationAudit.FailedCourse failed : report.graduationAudit().failedCourses()) {
                out.println("Unrecovered Failure: "
                        + (failed.courseCode() != null ? failed.courseCode() : "(no-code)")
                        + " " + failed.courseTitle() + " [" + failed.mark() + "]");
            }
        }
        return EXIT_OK;
    }

    // ---------------------------------------------------------------- 4. verify-plugins

    private record VerifiedPluginSummary(
            String fileName,
            String title,
            String version,
            List<String> signerCommonNames,
            String sha256,
            String trustedBy) {}

    private record VerifyPluginsOutput(
            boolean valid,
            List<VerifiedPluginSummary> plugins,
            String errorReason,
            String errorMessage) {}

    private static int runVerifyPlugins(
            String[] args,
            PrintStream out,
            PrintStream err,
            Function<String, String> env) {
        CliArgs parsed = CliArgs.parse(
                args,
                1,
                Set.of("json"),
                Set.of("dir", "truststore", "storepass-env"),
                Set.of("sha256"));
        if (parsed.help()) {
            printUsage(out);
            return EXIT_OK;
        }

        Path pluginsDir = Path.of(parsed.require("dir"));
        if (!Files.isDirectory(pluginsDir)) {
            throw new CliArgs.UsageException("Plugin directory does not exist or is not a directory: " + pluginsDir);
        }

        List<String> sha256List = parsed.all("sha256");
        String truststoreOpt = parsed.optional("truststore");
        String storepassEnvOpt = parsed.optional("storepass-env");

        if (truststoreOpt != null && (storepassEnvOpt == null || storepassEnvOpt.isBlank())) {
            throw new CliArgs.UsageException("--storepass-env <ENV_VAR> is required when --truststore is used.");
        }
        if (truststoreOpt == null && storepassEnvOpt != null) {
            throw new CliArgs.UsageException("--storepass-env requires --truststore <path>.");
        }
        if (sha256List.isEmpty() && truststoreOpt == null) {
            throw new CliArgs.UsageException(
                    "Specify --sha256 <hex> and/or --truststore <path> --storepass-env <ENV_VAR>.");
        }

        PluginTrust.Builder trustBuilder = PluginTrust.builder();
        for (String hex : sha256List) {
            try {
                trustBuilder.allowSha256(hex);
            } catch (IllegalArgumentException badHex) {
                throw new CliArgs.UsageException(badHex.getMessage());
            }
        }

        if (truststoreOpt != null) {
            String password = env.apply(storepassEnvOpt);
            if (password == null || password.isEmpty()) {
                throw new CliArgs.UsageException(
                        "Truststore password environment variable '" + storepassEnvOpt + "' is not set or empty.");
            }
            Path truststorePath = Path.of(truststoreOpt);
            if (!Files.isRegularFile(truststorePath)) {
                throw new CliArgs.UsageException("Truststore file does not exist: " + truststorePath);
            }
            try {
                KeyStore ks = KeyStore.getInstance(truststorePath.toFile(), password.toCharArray());
                trustBuilder.trustStore(ks);
            } catch (IOException | GeneralSecurityException | IllegalArgumentException ksErr) {
                throw new CliArgs.UsageException("Cannot open truststore '" + truststorePath + "': " + ksErr.getMessage());
            }
        }

        SignedPluginLoader loader = new SignedPluginLoader(trustBuilder.build());
        try (LoadedPlugins loaded = loader.loadAll(pluginsDir)) {
            List<VerifiedPluginSummary> summaries = loaded.plugins().stream()
                    .map(HydrogenOfflineCli::toPluginSummary)
                    .toList();
            if (parsed.hasFlag("json")) {
                writeJson(out, new VerifyPluginsOutput(true, summaries, null, null));
            } else {
                out.println("Verified " + summaries.size() + " plugin JAR(s) in " + pluginsDir + ":");
                for (VerifiedPluginSummary p : summaries) {
                    out.println("  - " + p.fileName()
                            + " | title=" + (p.title() != null ? p.title() : "(none)")
                            + " | version=" + (p.version() != null ? p.version() : "(none)")
                            + " | signer=" + String.join(", ", p.signerCommonNames())
                            + " | sha256=" + p.sha256());
                }
            }
            return EXIT_OK;
        } catch (PluginSecurityException refused) {
            if (parsed.hasFlag("json")) {
                writeJson(out, new VerifyPluginsOutput(
                        false, List.of(), refused.reason().name(), refused.getMessage()));
            } else {
                err.println(refused.getMessage());
            }
            return EXIT_VALIDATION_FAILURE;
        }
    }

    private static VerifiedPluginSummary toPluginSummary(PluginDescriptor d) {
        ComponentManifest m = d.manifest();
        return new VerifiedPluginSummary(
                d.fileName(),
                m.implementationTitle(),
                m.implementationVersion(),
                d.signerCommonNames(),
                d.sha256(),
                d.trustedBy().name());
    }

    // ---------------------------------------------------------------- Shared Helpers

    private static StateCompliancePack resolveCompliancePack(String state, int year) {
        try {
            return StateCompliancePackRegistry.fromServiceLoader().require(state, year);
        } catch (IllegalArgumentException badKey) {
            throw new CliArgs.UsageException(badKey.getMessage());
        }
    }

    private static int parseYear(String rawYear) {
        try {
            return Integer.parseInt(rawYear.strip());
        } catch (NumberFormatException e) {
            throw new CliArgs.UsageException("Invalid --year '" + rawYear + "'; expected a 4-digit year such as 2026.");
        }
    }

    private static String readTextInput(String pathOrDash, InputStream stdin) {
        try {
            if ("-".equals(pathOrDash)) {
                return new String(stdin.readAllBytes(), StandardCharsets.UTF_8);
            }
            Path path = Path.of(pathOrDash);
            if (!Files.isRegularFile(path)) {
                throw new CliArgs.UsageException("Input file does not exist: " + path);
            }
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException io) {
            throw new CliArgs.UsageException("Cannot read input '" + pathOrDash + "': " + io.getMessage());
        }
    }

    private static void writeJson(PrintStream out, Object payload) {
        out.println(JSON.writeValueAsString(payload));
    }

    private static void printUsage(PrintStream target) {
        target.println("""
                Usage: hydrogen-cli <command> [options]

                Offline Commands:
                  lint-sql [--allow-restricted] [--json] (--file <path> | --sql <query>)
                      Validate a T-SQL query against the Hydrogen reporting view allowlist.

                  audit-count-day --state <MI> --year <2026> --input <json-file> [--json]
                      Run offline Count Day FTE & eligibility audit via ServiceLoader compliance pack.

                  simulate-gpa-mmc --state <MI> --year <2026> --input <json-file> [--json]
                      Simulate exact BigDecimal GPA, earned credits, and MMC graduation area deficits.

                  verify-plugins --dir <plugins-dir> [--json] (--sha256 <hex> | --truststore <jks-path> --storepass-env <ENV_VAR>)
                      Verify external plugin JAR signatures fail-closed before classloading.

                  preflight-historical --domain <domain_code> --input <csv_file> [--json]
                      Validate a historical SIS CSV export offline and print PII-free reconciliation digests.

                Online DBA commands (run via java -jar hydrogen-app.jar): db-check, db-migrate-status, backup-verify, kek-rotate-plan, tenant-health, index-fragmentation-report

                Exit Codes:
                  0  Valid / audit clean / verified / ready
                  1  Validation, audit, preflight, or plugin signature failure
                  2  CLI usage or input error""");
    }
}
