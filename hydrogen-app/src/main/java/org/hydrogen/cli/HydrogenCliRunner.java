package org.hydrogen.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * The command-line side of {@code hydrogen-app.jar}: commands that do a job and exit instead of starting the server.
 *
 * <p>{@code HydrogenApplication.main} asks {@link #isCliCommand} first and, for a command, never starts Spring
 * or Tomcat. Supports the offline {@code generate-iis-config} generator plus six online DBA &amp; operations
 * subcommands:
 * <ul>
 *   <li>{@code db-check}</li>
 *   <li>{@code db-migrate-status}</li>
 *   <li>{@code backup-verify}</li>
 *   <li>{@code kek-rotate-plan}</li>
 *   <li>{@code tenant-health}</li>
 *   <li>{@code index-fragmentation-report}</li>
 * </ul>
 */
public final class HydrogenCliRunner {

    static final String GENERATE_IIS_CONFIG = "generate-iis-config";
    static final String DB_CHECK = "db-check";
    static final String DB_MIGRATE_STATUS = "db-migrate-status";
    static final String BACKUP_VERIFY = "backup-verify";
    static final String KEK_ROTATE_PLAN = "kek-rotate-plan";
    static final String TENANT_HEALTH = "tenant-health";
    static final String INDEX_FRAGMENTATION_REPORT = "index-fragmentation-report";

    static final String DEFAULT_OUT = "web.config";
    static final String DEFAULT_APP_POOL = "HydrogenSIS";

    private static final int USAGE_ERROR = DbaCliArgs.EXIT_USAGE_OR_CONNECTION;
    private static final int IO_ERROR = DbaCliArgs.EXIT_FINDING;

    private static final Set<String> IIS_OPTIONS =
            Set.of("backend-port", "backend-host", "out", "script-out", "app-pool");

    static final Set<String> ONLINE_DBA_COMMANDS = Set.of(
            DB_CHECK,
            DB_MIGRATE_STATUS,
            BACKUP_VERIFY,
            KEK_ROTATE_PLAN,
            TENANT_HEALTH,
            INDEX_FRAGMENTATION_REPORT);

    private static final Set<String> ALL_CLI_COMMANDS = Set.of(
            GENERATE_IIS_CONFIG,
            DB_CHECK,
            DB_MIGRATE_STATUS,
            BACKUP_VERIFY,
            KEK_ROTATE_PLAN,
            TENANT_HEALTH,
            INDEX_FRAGMENTATION_REPORT,
            "help",
            "--help",
            "-h");

    private HydrogenCliRunner() {}

    /** True only when the first argument is exactly a known CLI command name; Spring's {@code --options} never are. */
    public static boolean isCliCommand(String[] args) {
        return args != null && args.length > 0 && args[0] != null && ALL_CLI_COMMANDS.contains(args[0]);
    }

    /** Runs the command in {@code args[0]} and returns the POSIX process exit code (0 ok, 1 finding/error, 2 usage). */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        return run(args, out, err, System::getenv);
    }

    /** Runs the command in {@code args[0]} with an injectable environment lookup (for tests). */
    public static int run(String[] args, PrintStream out, PrintStream err, Function<String, String> env) {
        Objects.requireNonNull(out, "out");
        Objects.requireNonNull(err, "err");
        Objects.requireNonNull(env, "env");
        if (!isCliCommand(args)) {
            err.println("Unknown command. Available: " + GENERATE_IIS_CONFIG + ", "
                    + String.join(", ",
                            DB_CHECK,
                            DB_MIGRATE_STATUS,
                            BACKUP_VERIFY,
                            KEK_ROTATE_PLAN,
                            TENANT_HEALTH,
                            INDEX_FRAGMENTATION_REPORT));
            return USAGE_ERROR;
        }
        return switch (args[0]) {
            case GENERATE_IIS_CONFIG -> generateIisConfig(args, out, err);
            case DB_CHECK -> new DbCheckCommand().run(args, out, err, env);
            case DB_MIGRATE_STATUS -> new DbMigrateStatusCommand().run(args, out, err, env);
            case BACKUP_VERIFY -> new BackupVerifyCommand().run(args, out, err, env);
            case KEK_ROTATE_PLAN -> new KekRotatePlanCommand().run(args, out, err, env);
            case TENANT_HEALTH -> new TenantHealthCommand().run(args, out, err, env);
            case INDEX_FRAGMENTATION_REPORT -> new IndexFragmentationReportCommand().run(args, out, err, env);
            case "help", "--help", "-h" -> {
                printUsage(out);
                yield DbaCliArgs.EXIT_OK;
            }
            default -> {
                err.println("Unknown command: " + args[0]);
                yield USAGE_ERROR;
            }
        };
    }

    private static void printUsage(PrintStream out) {
        out.println("""
                Usage: java -jar hydrogen-app.jar <command> [options]

                Offline Setup Command:
                  generate-iis-config --backend-port=<port> [--backend-host=<host>] [--out=<file>]
                                      [--script-out=<file> [--app-pool=<name>]]

                Online DBA & Operations Commands (pass --help after any command for options):
                  db-check                    Verify SQL Server TLS, RCSI, snapshot isolation, sis_query DENY 229, and V060/V063 triggers
                  db-migrate-status           Inspect Flyway schema history vs. HydrogenMigrator scripts (CI/CD rolling-upgrade gate)
                  backup-verify               Audit V059/V063 backup policy/runs, verify --manifest SHA-256, optional --rehearse
                  kek-rotate-plan             Read-only dry-run KEK rotation planner and HYD-ANCHOR-2 anchor validator
                  tenant-health               Check single or multi (hydrogen_control) district reachability, RCSI, Flyway, and RPO
                  index-fragmentation-report  Read-only DMV index fragmentation report (REORGANIZE vs. ONLINE REBUILD advisories)

                Security:
                  Raw password flags (--password, --pass, --secret, --pwd, -p) are refused.
                  Use --password-env <ENV_VAR>, HYDROGEN_SQL_PASSWORD, or integratedSecurity=true with encrypt=true.

                Exit Codes:
                  0  Healthy / clean / up to date
                  1  Finding / drift / unhealthy / IO error
                  2  Usage, credential policy, or connection error""");
    }

    private static int generateIisConfig(String[] args, PrintStream out, PrintStream err) {
        Map<String, String> options = new LinkedHashMap<>();
        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            int equals = arg.indexOf('=');
            if (!arg.startsWith("--") || equals < 3) {
                err.println("Unexpected argument '" + arg + "'. Write options as --name=value.");
                return USAGE_ERROR;
            }
            String name = arg.substring(2, equals);
            if (!IIS_OPTIONS.contains(name)) {
                err.println("Unknown option --" + name + ". Known: --backend-port, --backend-host, --out, --script-out, --app-pool.");
                return USAGE_ERROR;
            }
            options.put(name, arg.substring(equals + 1));
        }
        if (options.containsKey("app-pool") && !options.containsKey("script-out")) {
            err.println("--app-pool only applies together with --script-out.");
            return USAGE_ERROR;
        }

        String portText = options.get("backend-port");
        if (portText == null) {
            err.println("--backend-port is required: the port Hydrogen listens on, for example --backend-port=8080.");
            return USAGE_ERROR;
        }
        String webConfig;
        String script = null;
        try {
            int port = Integer.parseInt(portText.strip());
            webConfig = IisConfigGenerator.generateWebConfig(port, options.get("backend-host"));
            if (options.containsKey("script-out")) {
                script = IisConfigGenerator.generateServerSettingsScript() + System.lineSeparator()
                        + IisConfigGenerator.generateAppPoolScript(options.getOrDefault("app-pool", DEFAULT_APP_POOL));
            }
        } catch (NumberFormatException e) {
            err.println("The backend port must be a number from 1 to 65535, but was '" + portText + "'.");
            return USAGE_ERROR;
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            return USAGE_ERROR;
        }

        try {
            Path webConfigPath = write(options.getOrDefault("out", DEFAULT_OUT), webConfig);
            out.println("Wrote " + webConfigPath);
            if (script != null) {
                out.println("Wrote " + write(options.get("script-out"), script));
                out.println("Run that script once in an elevated PowerShell before starting the site.");
            }
            return 0;
        } catch (IOException e) {
            err.println("Could not write the file: " + e.getMessage());
            return IO_ERROR;
        }
    }

    private static Path write(String file, String content) throws IOException {
        Path path = Path.of(file).toAbsolutePath();
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Files.writeString(path, content, StandardCharsets.UTF_8);
        return path;
    }
}
