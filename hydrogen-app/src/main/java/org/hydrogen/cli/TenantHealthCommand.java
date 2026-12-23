package org.hydrogen.cli;

import java.io.PrintStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import javax.sql.DataSource;
import org.hydrogen.cli.DbaConnectionFactory.ConnectionConfig;
import org.hydrogen.cli.DbaConnectionFactory.ConnectionSupplier;
import org.hydrogen.cli.DbaConnectionFactory.TargetConnectionOpener;

/**
 * Online DBA command {@code tenant-health}: checks {@code single} or {@code multi}
 * ({@code --control-url} / {@code hydrogen_control}) districts for SQL Server reachability, RCSI,
 * Flyway schema version, last backup &amp; rehearsal RPO status, and aggregate table/active-user counts.
 *
 * <p>Strictly read-only; emits zero student PII and zero credentials.
 */
public final class TenantHealthCommand {

    private final TargetConnectionOpener opener;
    private final Clock clock;

    public TenantHealthCommand() {
        this(DbaConnectionFactory.defaultOpener(), Clock.systemUTC());
    }

    public TenantHealthCommand(ConnectionSupplier supplier) {
        this(DbaConnectionFactory.fromSupplier(supplier), Clock.systemUTC());
    }

    public TenantHealthCommand(DataSource dataSource) {
        this(DbaConnectionFactory.fromDataSource(dataSource), Clock.systemUTC());
    }

    public TenantHealthCommand(TargetConnectionOpener opener, Clock clock) {
        this.opener = Objects.requireNonNull(opener, "opener");
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public record DistrictHealth(
            String slug,
            String displayName,
            String database,
            boolean reachable,
            boolean healthy,
            boolean rcsiEnabled,
            String flywayVersion,
            int failedMigrations,
            String rpoStatus,
            String rehearsalStatus,
            long userTableCount,
            long activeUserCount,
            long schoolCount,
            long studentCount,
            List<String> issues) {}

    public record TenantHealthReport(
            String command,
            String mode,
            String status,
            String checkedAt,
            int totalDistricts,
            int healthyDistricts,
            int unhealthyDistricts,
            List<DistrictHealth> districts) {

        public boolean allHealthy() {
            return totalDistricts > 0 && unhealthyDistricts == 0;
        }
    }

    private record DistrictTarget(
            String slug, String displayName, String jdbcUrl, String username, String password) {}

    public int run(String[] args, PrintStream out, PrintStream err, Function<String, String> env) {
        try {
            DbaCliArgs parsed = DbaCliArgs.parse(
                    args,
                    1,
                    Set.of("json"),
                    Set.of("mode", "url", "user", "password-env", "slug",
                            "control-url", "control-user", "control-password-env",
                            "district", "min-flyway-version"),
                    Set.of());
            if (parsed.help()) {
                printUsage(out);
                return DbaCliArgs.EXIT_OK;
            }

            String explicitMode = parsed.optional("mode");
            boolean hasControlHint = parsed.optional("control-url") != null
                    || env.apply(DbaConnectionFactory.ENV_CONTROL_SQL_URL) != null;
            String mode = explicitMode != null && !explicitMode.isBlank()
                    ? explicitMode.strip().toLowerCase(Locale.ROOT)
                    : (hasControlHint && parsed.optional("url") == null ? "multi" : "single");

            if (!"single".equals(mode) && !"multi".equals(mode)) {
                throw new DbaCliArgs.UsageException("Invalid --mode '" + mode + "'. Expected 'single' or 'multi'.");
            }

            int minFlywayVersion = parsed.optionalInt("min-flyway-version", 1, 0, 100_000);
            String filterSlug = parsed.optional("district");

            List<DistrictHealth> results = new ArrayList<>();
            if ("single".equals(mode)) {
                ConnectionConfig config = DbaConnectionFactory.resolvePrimary(parsed, env);
                String slug = parsed.optionalOrDefault(
                        "slug",
                        Objects.requireNonNullElse(DbaConnectionFactory.extractDatabaseName(config.jdbcUrl()), "single"));
                results.add(inspectSingleDistrict(slug, slug, config, minFlywayVersion));
            } else {
                ConnectionConfig controlConfig = DbaConnectionFactory.resolveControl(parsed, env);
                List<DistrictTarget> targets;
                try (Connection controlConn = opener.open(controlConfig, null)) {
                    targets = loadControlDistricts(controlConn, filterSlug);
                } catch (SQLException ex) {
                    err.println("Control database connection error: " + DbaCliArgs.safeErrorMessage(ex));
                    return DbaCliArgs.EXIT_USAGE_OR_CONNECTION;
                }
                for (DistrictTarget target : targets) {
                    results.add(inspectControlTarget(target, minFlywayVersion));
                }
            }

            int healthyCount = (int) results.stream().filter(DistrictHealth::healthy).count();
            int unhealthyCount = results.size() - healthyCount;
            String status = results.isEmpty()
                    ? "NO_DISTRICTS"
                    : (unhealthyCount == 0 ? "HEALTHY" : "DEGRADED");

            TenantHealthReport report = new TenantHealthReport(
                    HydrogenCliRunner.TENANT_HEALTH,
                    mode,
                    status,
                    clock.instant().toString(),
                    results.size(),
                    healthyCount,
                    unhealthyCount,
                    List.copyOf(results));

            if (parsed.hasFlag("json")) {
                DbaCliArgs.writeJson(out, report);
            } else {
                renderText(report, out);
            }
            return report.allHealthy() ? DbaCliArgs.EXIT_OK : DbaCliArgs.EXIT_FINDING;
        } catch (DbaCliArgs.UsageException usage) {
            err.println("Usage error: " + usage.getMessage());
            return DbaCliArgs.EXIT_USAGE_OR_CONNECTION;
        }
    }

    private List<DistrictTarget> loadControlDistricts(Connection controlConn, String filterSlug) throws SQLException {
        List<DistrictTarget> targets = new ArrayList<>();
        String sql = filterSlug != null && !filterSlug.isBlank()
                ? "SELECT slug, display_name, jdbc_url, username, password FROM dbo.districts "
                        + "WHERE status = N'active' AND slug = ? ORDER BY slug"
                : "SELECT slug, display_name, jdbc_url, username, password FROM dbo.districts "
                        + "WHERE status = N'active' ORDER BY slug";
        try (PreparedStatement ps = controlConn.prepareStatement(sql)) {
            if (filterSlug != null && !filterSlug.isBlank()) {
                ps.setString(1, filterSlug.strip());
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    targets.add(new DistrictTarget(
                            rs.getString("slug"),
                            rs.getString("display_name"),
                            rs.getString("jdbc_url"),
                            rs.getString("username"),
                            rs.getString("password")));
                }
            }
        }
        return targets;
    }

    private DistrictHealth inspectControlTarget(DistrictTarget target, int minFlywayVersion) {
        try {
            boolean integrated = DbaConnectionFactory.isIntegratedSecurity(target.jdbcUrl());
            ConnectionConfig cfg = new ConnectionConfig(
                    target.jdbcUrl(), target.username(), target.password(), integrated);
            return inspectSingleDistrict(target.slug(), target.displayName(), cfg, minFlywayVersion);
        } catch (DbaCliArgs.UsageException policyViolation) {
            return new DistrictHealth(
                    target.slug(),
                    target.displayName(),
                    null,
                    false,
                    false,
                    false,
                    null,
                    0,
                    "UNKNOWN",
                    "UNKNOWN",
                    0,
                    0,
                    0,
                    0,
                    List.of("Connection policy violation: " + policyViolation.getMessage()));
        }
    }

    private DistrictHealth inspectSingleDistrict(
            String slug,
            String displayName,
            ConnectionConfig config,
            int minFlywayVersion) {
        try (Connection conn = opener.open(config, null)) {
            return inspectDistrictConnection(slug, displayName, conn, minFlywayVersion);
        } catch (SQLException ex) {
            return new DistrictHealth(
                    slug,
                    displayName,
                    DbaConnectionFactory.extractDatabaseName(config.jdbcUrl()),
                    false,
                    false,
                    false,
                    null,
                    0,
                    "UNREACHABLE",
                    "UNREACHABLE",
                    0,
                    0,
                    0,
                    0,
                    List.of("Database unreachable: " + DbaCliArgs.safeErrorMessage(ex)));
        }
    }

    private DistrictHealth inspectDistrictConnection(
            String slug,
            String displayName,
            Connection conn,
            int minFlywayVersion) throws SQLException {
        List<String> issues = new ArrayList<>();

        String dbName = queryScalarString(conn, "SELECT DB_NAME()");
        boolean rcsiEnabled = false;
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(
                        "SELECT is_read_committed_snapshot_on FROM sys.databases WHERE database_id = DB_ID()")) {
            if (rs.next()) {
                rcsiEnabled = rs.getBoolean(1);
            }
        }
        if (!rcsiEnabled) {
            issues.add("READ_COMMITTED_SNAPSHOT is OFF");
        }

        String flywayVersion = null;
        int failedMigrations = 0;
        if (tableExists(conn, "flyway_schema_history")) {
            flywayVersion = queryScalarString(
                    conn,
                    "SELECT TOP (1) version FROM dbo.flyway_schema_history "
                            + "WHERE success = 1 AND version IS NOT NULL ORDER BY installed_rank DESC");
            failedMigrations = (int) queryScalarLong(
                    conn, "SELECT COUNT(*) FROM dbo.flyway_schema_history WHERE success = 0");
        } else {
            issues.add("dbo.flyway_schema_history table missing");
        }
        if (failedMigrations > 0) {
            issues.add(failedMigrations + " failed Flyway migration(s)");
        }
        int majorVersion = parseMajorVersion(flywayVersion);
        if (majorVersion < minFlywayVersion) {
            issues.add("Flyway version V" + (flywayVersion != null ? flywayVersion : "0")
                    + " is below minimum V" + minFlywayVersion);
        }

        String rpoStatus = "NO_POLICY";
        String rehearsalStatus = "NO_POLICY";
        if (tableExists(conn, "district_backup_policies")) {
            try (Statement st = conn.createStatement();
                    ResultSet rs = st.executeQuery(
                            "SELECT enabled, last_backup_at, last_backup_status, last_rehearsal_at, "
                                    + "last_rehearsal_status, rpo_target_minutes, rehearsal_cadence_days "
                                    + "FROM dbo.district_backup_policies WHERE id = 1")) {
                if (rs.next()) {
                    boolean enabled = rs.getBoolean("enabled");
                    Timestamp lastBackupTs = rs.getTimestamp("last_backup_at");
                    String lastBackupSt = rs.getString("last_backup_status");
                    Timestamp lastRehearsalTs = rs.getTimestamp("last_rehearsal_at");
                    String lastRehearsalSt = rs.getString("last_rehearsal_status");
                    int rpoMinutes = rs.getInt("rpo_target_minutes");
                    int cadenceDays = rs.getInt("rehearsal_cadence_days");
                    Instant now = clock.instant();

                    if (!enabled) {
                        rpoStatus = "DISABLED";
                        issues.add("Backup policy is disabled");
                    } else if (lastBackupTs == null || !"succeeded".equalsIgnoreCase(lastBackupSt)) {
                        rpoStatus = lastBackupSt == null ? "NO_BACKUP" : lastBackupSt.toUpperCase(Locale.ROOT);
                        issues.add("Backup RPO not met (last_backup_status=" + lastBackupSt + ")");
                    } else {
                        long ageMinutes = Math.max(0L, Duration.between(lastBackupTs.toInstant(), now).toMinutes());
                        if (ageMinutes <= rpoMinutes) {
                            rpoStatus = "OK";
                        } else {
                            rpoStatus = "STALE";
                            issues.add("Last backup " + ageMinutes + "m ago exceeds RPO target " + rpoMinutes + "m");
                        }
                    }

                    if (lastRehearsalTs == null || !"passed".equalsIgnoreCase(lastRehearsalSt)) {
                        rehearsalStatus = lastRehearsalSt == null
                                ? "NEVER_REHEARSED"
                                : lastRehearsalSt.toUpperCase(Locale.ROOT);
                        issues.add("DR rehearsal not passed (last_rehearsal_status=" + lastRehearsalSt + ")");
                    } else {
                        long ageDays = Math.max(0L, Duration.between(lastRehearsalTs.toInstant(), now).toDays());
                        if (ageDays <= cadenceDays) {
                            rehearsalStatus = "OK";
                        } else {
                            rehearsalStatus = "OVERDUE";
                            issues.add("Last DR rehearsal " + ageDays + "d ago exceeds cadence " + cadenceDays + "d");
                        }
                    }
                }
            }
        } else {
            issues.add("dbo.district_backup_policies table missing");
        }

        // Aggregate counts only — strictly zero student PII or user identities.
        long userTableCount = queryScalarLong(conn, "SELECT COUNT(*) FROM sys.tables WHERE is_ms_shipped = 0");
        long activeUserCount = tableExists(conn, "users")
                ? queryScalarLong(conn, "SELECT COUNT(*) FROM dbo.users WHERE status = N'active'")
                : 0L;
        long schoolCount = tableExists(conn, "schools")
                ? queryScalarLong(conn, "SELECT COUNT(*) FROM dbo.schools")
                : 0L;
        long studentCount = tableExists(conn, "students")
                ? queryScalarLong(conn, "SELECT COUNT(*) FROM dbo.students")
                : 0L;

        return new DistrictHealth(
                slug,
                displayName,
                dbName,
                true,
                issues.isEmpty(),
                rcsiEnabled,
                flywayVersion,
                failedMigrations,
                rpoStatus,
                rehearsalStatus,
                userTableCount,
                activeUserCount,
                schoolCount,
                studentCount,
                List.copyOf(issues));
    }

    private static boolean tableExists(Connection conn, String tableName) throws SQLException {
        String sql = "SELECT OBJECT_ID(N'dbo." + tableName + "', N'U')";
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() && rs.getObject(1) != null;
        }
    }

    private static String queryScalarString(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static long queryScalarLong(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    private static int parseMajorVersion(String version) {
        if (version == null || version.isBlank()) {
            return 0;
        }
        String head = version.strip().split("[._]")[0];
        try {
            return Integer.parseInt(head);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static void renderText(TenantHealthReport report, PrintStream out) {
        out.println("Tenant Health [" + report.status() + "] — mode=" + report.mode()
                + " (healthy " + report.healthyDistricts() + "/" + report.totalDistricts() + ")");
        for (DistrictHealth d : report.districts()) {
            out.println("  [" + (d.healthy() ? "OK" : "UNHEALTHY") + "] " + d.slug()
                    + " (db=" + d.database()
                    + ", rcsi=" + d.rcsiEnabled()
                    + ", flyway=V" + (d.flywayVersion() != null ? d.flywayVersion() : "0")
                    + ", rpo=" + d.rpoStatus()
                    + ", rehearsal=" + d.rehearsalStatus()
                    + ", tables=" + d.userTableCount()
                    + ", activeUsers=" + d.activeUserCount() + ")");
            for (String issue : d.issues()) {
                out.println("    - " + issue);
            }
        }
    }

    static void printUsage(PrintStream out) {
        out.println("""
                Usage: hydrogen-app tenant-health [--mode <single|multi>]
                                                  [--url <jdbc-url>] [--user <login>] [--password-env <ENV_VAR>]
                                                  [--control-url <jdbc-url>] [--control-user <login>]
                                                  [--control-password-env <ENV_VAR>] [--district <slug>]
                                                  [--min-flyway-version <N>] [--json]

                Checks single or multi-tenant (hydrogen_control) districts for reachability, RCSI,
                Flyway schema version, backup/rehearsal RPO status, and aggregate table/user counts
                (strictly zero student PII).

                Exit Codes:
                  0  All inspected districts are healthy
                  1  One or more districts are degraded, unreachable, or no active districts found
                  2  CLI usage, credential policy, or control database connection error""");
    }
}
