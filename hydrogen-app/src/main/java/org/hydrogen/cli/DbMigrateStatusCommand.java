package org.hydrogen.cli;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import javax.sql.DataSource;
import org.hydrogen.cli.DbaConnectionFactory.ConnectionConfig;
import org.hydrogen.cli.DbaConnectionFactory.ConnectionSupplier;
import org.hydrogen.cli.DbaConnectionFactory.TargetConnectionOpener;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/**
 * Online DBA command {@code db-migrate-status}: inspects {@code dbo.flyway_schema_history} (and
 * optionally {@code dbo.flyway_ops_schema_history}) against {@code HydrogenMigrator}'s classpath
 * migration script locations ({@code db/migration/district}, {@code db/migration/ops},
 * {@code db/migration/control}).
 *
 * <p>Reports current version, pending migrations, failed entries, and Flyway-compatible CRC32 checksum
 * mismatches. Exits {@code 1} when any pending migration, failed entry, missing history table, or
 * checksum mismatch is detected — suitable as a CI/CD rolling-upgrade gate. Strictly read-only.
 */
public final class DbMigrateStatusCommand {

    static final String DISTRICT_LOCATION = "classpath:db/migration/district";
    static final String OPS_LOCATION = "classpath:db/migration/ops";
    static final String CONTROL_LOCATION = "classpath:db/migration/control";

    static final String DEFAULT_HISTORY_TABLE = "flyway_schema_history";
    static final String OPS_HISTORY_TABLE = "flyway_ops_schema_history";

    private static final Pattern VERSIONED_SCRIPT = Pattern.compile("^V([0-9]+(?:[._][0-9]+)*)__(.+)\\.sql$");

    private final TargetConnectionOpener opener;
    private final ScriptCatalog scriptCatalog;

    /** Seam for loading local classpath migration scripts (injectable in unit tests). */
    @FunctionalInterface
    public interface ScriptCatalog {
        List<LocalMigrationScript> load(String target) throws IOException;
    }

    public record LocalMigrationScript(String version, String description, String scriptName, int checksum) {}

    public record PendingMigration(String version, String description, String script) {}

    public record FailedMigration(
            int installedRank, String version, String description, String script, String installedOn) {}

    public record ChecksumMismatch(
            String version, String script, Integer installedChecksum, Integer localChecksum, String reason) {}

    public record TargetStatus(
            String target,
            String location,
            String historyTable,
            boolean historyTableExists,
            boolean upToDate,
            String currentVersion,
            int appliedCount,
            List<PendingMigration> pendingMigrations,
            List<FailedMigration> failedMigrations,
            List<ChecksumMismatch> checksumMismatches) {}

    public record MigrateStatusReport(
            String command,
            String status,
            String database,
            String checkedAt,
            boolean upToDate,
            List<TargetStatus> targets) {}

    public DbMigrateStatusCommand() {
        this(DbaConnectionFactory.defaultOpener(), DbMigrateStatusCommand::loadClasspathScripts);
    }

    public DbMigrateStatusCommand(ConnectionSupplier supplier) {
        this(DbaConnectionFactory.fromSupplier(supplier), DbMigrateStatusCommand::loadClasspathScripts);
    }

    public DbMigrateStatusCommand(DataSource dataSource) {
        this(DbaConnectionFactory.fromDataSource(dataSource), DbMigrateStatusCommand::loadClasspathScripts);
    }

    public DbMigrateStatusCommand(TargetConnectionOpener opener, ScriptCatalog scriptCatalog) {
        this.opener = Objects.requireNonNull(opener, "opener");
        this.scriptCatalog = Objects.requireNonNull(scriptCatalog, "scriptCatalog");
    }

    public int run(String[] args, PrintStream out, PrintStream err, Function<String, String> env) {
        try {
            DbaCliArgs parsed = DbaCliArgs.parse(
                    args,
                    1,
                    Set.of("json", "include-ops"),
                    Set.of("url", "user", "password-env", "target"),
                    Set.of());
            if (parsed.help()) {
                printUsage(out);
                return DbaCliArgs.EXIT_OK;
            }

            String target = parsed.optionalOrDefault("target", "district").toLowerCase(Locale.ROOT);
            if (!Set.of("district", "ops", "control").contains(target)) {
                throw new DbaCliArgs.UsageException(
                        "Invalid --target '" + target + "'. Expected one of: district, ops, control.");
            }
            boolean includeOps = parsed.hasFlag("include-ops");

            ConnectionConfig config = DbaConnectionFactory.resolvePrimary(parsed, env);

            MigrateStatusReport report;
            try (Connection connection = opener.open(config, null)) {
                report = inspect(connection, target, includeOps);
            } catch (SQLException ex) {
                err.println("Connection error: " + DbaCliArgs.safeErrorMessage(ex));
                return DbaCliArgs.EXIT_USAGE_OR_CONNECTION;
            } catch (IOException ioEx) {
                err.println("Migration script scan error: " + DbaCliArgs.safeErrorMessage(ioEx));
                return DbaCliArgs.EXIT_USAGE_OR_CONNECTION;
            }

            if (parsed.hasFlag("json")) {
                DbaCliArgs.writeJson(out, report);
            } else {
                renderText(report, out);
            }
            return report.upToDate() ? DbaCliArgs.EXIT_OK : DbaCliArgs.EXIT_FINDING;
        } catch (DbaCliArgs.UsageException usage) {
            err.println("Usage error: " + usage.getMessage());
            return DbaCliArgs.EXIT_USAGE_OR_CONNECTION;
        }
    }

    public MigrateStatusReport inspect(Connection conn, String primaryTarget, boolean includeOps)
            throws SQLException, IOException {
        Objects.requireNonNull(conn, "conn");
        String database = queryDatabaseName(conn);
        List<TargetStatus> statuses = new ArrayList<>();
        statuses.add(inspectTarget(conn, primaryTarget));
        if (includeOps && !"ops".equals(primaryTarget)) {
            statuses.add(inspectTarget(conn, "ops"));
        }
        boolean allUpToDate = statuses.stream().allMatch(TargetStatus::upToDate);
        return new MigrateStatusReport(
                HydrogenCliRunner.DB_MIGRATE_STATUS,
                allUpToDate ? "UP_TO_DATE" : "DRIFT_OR_PENDING",
                database,
                Instant.now().toString(),
                allUpToDate,
                List.copyOf(statuses));
    }

    private TargetStatus inspectTarget(Connection conn, String target) throws SQLException, IOException {
        String location = locationFor(target);
        String historyTable = historyTableFor(target);
        List<LocalMigrationScript> localScripts = scriptCatalog.load(target);

        boolean tableExists = historyTableExists(conn, historyTable);
        if (!tableExists) {
            List<PendingMigration> allPending = localScripts.stream()
                    .map(s -> new PendingMigration(s.version(), s.description(), s.scriptName()))
                    .toList();
            return new TargetStatus(
                    target,
                    location,
                    "dbo." + historyTable,
                    false,
                    false,
                    null,
                    0,
                    allPending,
                    List.of(),
                    List.of());
        }

        List<HistoryRow> rows = readHistoryRows(conn, historyTable);
        Map<String, LocalMigrationScript> localByNormVersion = new LinkedHashMap<>();
        for (LocalMigrationScript script : localScripts) {
            localByNormVersion.put(normalizeVersion(script.version()), script);
        }

        Map<String, HistoryRow> appliedByNormVersion = new LinkedHashMap<>();
        List<FailedMigration> failed = new ArrayList<>();
        List<ChecksumMismatch> mismatches = new ArrayList<>();
        String currentVersion = null;
        int appliedCount = 0;

        for (HistoryRow row : rows) {
            if (!row.success()) {
                failed.add(new FailedMigration(
                        row.installedRank(),
                        row.version(),
                        row.description(),
                        row.script(),
                        row.installedOn()));
                continue;
            }
            if (isBaselineOrSchemaRow(row)) {
                continue;
            }
            appliedCount++;
            if (row.version() != null && !row.version().isBlank()) {
                String norm = normalizeVersion(row.version());
                appliedByNormVersion.put(norm, row);
                if (currentVersion == null || compareVersions(row.version(), currentVersion) > 0) {
                    currentVersion = row.version();
                }

                LocalMigrationScript local = localByNormVersion.get(norm);
                if (local == null) {
                    mismatches.add(new ChecksumMismatch(
                            row.version(),
                            row.script(),
                            row.checksum(),
                            null,
                            "Applied migration script not found on classpath"));
                } else if (row.checksum() != null && row.checksum().intValue() != local.checksum()) {
                    mismatches.add(new ChecksumMismatch(
                            row.version(),
                            row.script(),
                            row.checksum(),
                            local.checksum(),
                            "Checksum mismatch between database history and classpath script"));
                }
            }
        }

        List<PendingMigration> pending = new ArrayList<>();
        for (LocalMigrationScript local : localScripts) {
            String norm = normalizeVersion(local.version());
            if (!appliedByNormVersion.containsKey(norm)) {
                pending.add(new PendingMigration(local.version(), local.description(), local.scriptName()));
            }
        }

        boolean upToDate = pending.isEmpty() && failed.isEmpty() && mismatches.isEmpty();
        return new TargetStatus(
                target,
                location,
                "dbo." + historyTable,
                true,
                upToDate,
                currentVersion,
                appliedCount,
                List.copyOf(pending),
                List.copyOf(failed),
                List.copyOf(mismatches));
    }

    private record HistoryRow(
            int installedRank,
            String version,
            String description,
            String type,
            String script,
            Integer checksum,
            String installedOn,
            boolean success) {}

    private static boolean historyTableExists(Connection conn, String historyTable) throws SQLException {
        String sql = "SELECT OBJECT_ID(N'dbo." + historyTable + "', N'U')";
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() && rs.getObject(1) != null;
        }
    }

    private static List<HistoryRow> readHistoryRows(Connection conn, String historyTable) throws SQLException {
        // historyTable is strictly chosen from DEFAULT_HISTORY_TABLE or OPS_HISTORY_TABLE constants.
        String sql = "SELECT installed_rank, version, description, type, script, checksum, installed_on, success "
                + "FROM dbo.[" + historyTable + "] ORDER BY installed_rank ASC";
        List<HistoryRow> rows = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                int rank = rs.getInt("installed_rank");
                String version = rs.getString("version");
                String description = rs.getString("description");
                String type = rs.getString("type");
                String script = rs.getString("script");
                Object rawChecksum = rs.getObject("checksum");
                Integer checksum = rawChecksum == null ? null : ((Number) rawChecksum).intValue();
                Timestamp ts = rs.getTimestamp("installed_on");
                String installedOn = ts == null ? null : ts.toInstant().toString();
                boolean success = rs.getBoolean("success");
                rows.add(new HistoryRow(rank, version, description, type, script, checksum, installedOn, success));
            }
        }
        return rows;
    }

    private static boolean isBaselineOrSchemaRow(HistoryRow row) {
        if (row.type() != null && ("BASELINE".equalsIgnoreCase(row.type()) || "SCHEMA".equalsIgnoreCase(row.type()))) {
            return true;
        }
        return row.version() == null || "0".equals(row.version().strip());
    }

    private static String queryDatabaseName(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT DB_NAME()")) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    static String locationFor(String target) {
        return switch (target) {
            case "district" -> DISTRICT_LOCATION;
            case "ops" -> OPS_LOCATION;
            case "control" -> CONTROL_LOCATION;
            default -> throw new IllegalArgumentException("Unknown target: " + target);
        };
    }

    static String historyTableFor(String target) {
        return "ops".equals(target) ? OPS_HISTORY_TABLE : DEFAULT_HISTORY_TABLE;
    }

    /** Scans classpath {@code db/migration/<target>/V*.sql} and computes Flyway-compatible CRC32 checksums. */
    static List<LocalMigrationScript> loadClasspathScripts(String target) throws IOException {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        String pattern = "classpath*:db/migration/" + target + "/V*.sql";
        Resource[] resources = resolver.getResources(pattern);
        Map<String, LocalMigrationScript> byScriptName = new LinkedHashMap<>();
        for (Resource resource : resources) {
            String filename = resource.getFilename();
            if (filename == null || byScriptName.containsKey(filename)) {
                continue;
            }
            Matcher m = VERSIONED_SCRIPT.matcher(filename);
            if (!m.matches()) {
                continue;
            }
            String version = m.group(1).replace('_', '.');
            String description = m.group(2).replace('_', ' ');
            int checksum = computeFlywayChecksum(resource);
            byScriptName.put(filename, new LocalMigrationScript(version, description, filename, checksum));
        }
        List<LocalMigrationScript> list = new ArrayList<>(byScriptName.values());
        list.sort(Comparator.comparing(LocalMigrationScript::version, DbMigrateStatusCommand::compareVersions));
        return List.copyOf(list);
    }

    /**
     * Computes Flyway's line-ending-independent CRC32 checksum (UTF-8 lines via {@code BufferedReader.readLine()},
     * UTF-8 BOM stripped on line 1, no CR/LF bytes fed into CRC32).
     */
    static int computeFlywayChecksum(Resource resource) throws IOException {
        CRC32 crc32 = new CRC32();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            boolean firstLine = true;
            while ((line = reader.readLine()) != null) {
                if (firstLine) {
                    if (line.startsWith("\uFEFF")) {
                        line = line.substring(1);
                    }
                    firstLine = false;
                }
                crc32.update(line.getBytes(StandardCharsets.UTF_8));
            }
        }
        return (int) crc32.getValue();
    }

    static String normalizeVersion(String version) {
        String[] parts = version.strip().replace('_', '.').split("\\.");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                sb.append('.');
            }
            try {
                sb.append(Integer.parseInt(parts[i]));
            } catch (NumberFormatException ignored) {
                sb.append(parts[i]);
            }
        }
        return sb.toString();
    }

    static int compareVersions(String a, String b) {
        String[] pa = normalizeVersion(a).split("\\.");
        String[] pb = normalizeVersion(b).split("\\.");
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            int va = i < pa.length ? parseIntOrZero(pa[i]) : 0;
            int vb = i < pb.length ? parseIntOrZero(pb[i]) : 0;
            if (va != vb) {
                return Integer.compare(va, vb);
            }
        }
        return a.compareTo(b);
    }

    private static int parseIntOrZero(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static void renderText(MigrateStatusReport report, PrintStream out) {
        out.println("Migration Status [" + report.status() + "] — database=" + report.database());
        for (TargetStatus t : report.targets()) {
            out.println("  Target '" + t.target() + "' (" + t.historyTable() + " vs " + t.location() + "): "
                    + (t.upToDate() ? "UP_TO_DATE" : "ACTION_REQUIRED"));
            out.println("    Current version: " + (t.currentVersion() != null ? "V" + t.currentVersion() : "(none)")
                    + " | Applied: " + t.appliedCount()
                    + " | Pending: " + t.pendingMigrations().size()
                    + " | Failed: " + t.failedMigrations().size()
                    + " | Checksum mismatches: " + t.checksumMismatches().size());
            for (PendingMigration p : t.pendingMigrations()) {
                out.println("    [PENDING] V" + p.version() + " — " + p.script());
            }
            for (FailedMigration f : t.failedMigrations()) {
                out.println("    [FAILED]  rank=" + f.installedRank() + " V" + f.version() + " — " + f.script());
            }
            for (ChecksumMismatch m : t.checksumMismatches()) {
                out.println("    [DRIFT]   V" + m.version() + " (" + m.script() + "): " + m.reason()
                        + " (db=" + m.installedChecksum() + ", local=" + m.localChecksum() + ")");
            }
        }
    }

    static void printUsage(PrintStream out) {
        out.println("""
                Usage: hydrogen-app db-migrate-status [--url <jdbc-url>] [--user <login>] [--password-env <ENV_VAR>]
                                                      [--target <district|ops|control>] [--include-ops] [--json]

                Inspects dbo.flyway_schema_history (and optional dbo.flyway_ops_schema_history) against
                HydrogenMigrator classpath script locations without modifying the database.

                Exit Codes:
                  0  Schema is up to date with zero pending, failed, or drifted migrations
                  1  Pending migrations, failed entries, missing history table, or checksum mismatch found
                  2  CLI usage, credential policy, or connection error""");
    }
}
