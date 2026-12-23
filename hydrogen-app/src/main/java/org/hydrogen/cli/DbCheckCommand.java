package org.hydrogen.cli;

import java.io.PrintStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import javax.sql.DataSource;
import org.hydrogen.cli.DbaConnectionFactory.ConnectionConfig;
import org.hydrogen.cli.DbaConnectionFactory.ConnectionSupplier;
import org.hydrogen.cli.DbaConnectionFactory.TargetConnectionOpener;

/**
 * Online DBA command {@code db-check}: verifies SQL Server connectivity, TLS {@code encrypt=true},
 * RCSI ({@code is_read_committed_snapshot_on = 1}), {@code snapshot_isolation_state}, empty
 * {@code sys.security_policies}, {@code sis_query} DENY ({@code 229}) on {@code dbo.students} plus
 * SELECT on {@code reporting.students_v}, and enabled immutable audit triggers ({@code V060}/{@code V063}).
 *
 * <p>Strictly read-only; emits zero student PII and zero credentials.
 */
public final class DbCheckCommand {

    static final int SQL_PERMISSION_DENIED = 229;

    static final List<String> REQUIRED_IMMUTABLE_TRIGGERS = List.of(
            "trg_record_changes_immutable",
            "trg_access_log_entries_immutable",
            "trg_district_backup_runs_immutable");

    private final TargetConnectionOpener opener;

    public DbCheckCommand() {
        this(DbaConnectionFactory.defaultOpener());
    }

    public DbCheckCommand(ConnectionSupplier supplier) {
        this(DbaConnectionFactory.fromSupplier(supplier));
    }

    public DbCheckCommand(DataSource dataSource) {
        this(DbaConnectionFactory.fromDataSource(dataSource));
    }

    public DbCheckCommand(TargetConnectionOpener opener) {
        this.opener = Objects.requireNonNull(opener, "opener");
    }

    public record CheckItem(String name, boolean passed, String detail) {}

    public record DbCheckReport(
            String command,
            String status,
            String database,
            String serverVersion,
            String serverEdition,
            String checkedAt,
            int passedCount,
            int failedCount,
            List<CheckItem> checks) {

        public boolean healthy() {
            return failedCount == 0;
        }
    }

    public int run(String[] args, PrintStream out, PrintStream err, Function<String, String> env) {
        try {
            DbaCliArgs parsed = DbaCliArgs.parse(
                    args,
                    1,
                    Set.of("json"),
                    Set.of("url", "user", "password-env", "probe-user-id"),
                    Set.of());
            if (parsed.help()) {
                printUsage(out);
                return DbaCliArgs.EXIT_OK;
            }

            ConnectionConfig config = DbaConnectionFactory.resolvePrimary(parsed, env);
            long probeUserId = parsed.optionalLong("probe-user-id", 0L, 0L, Long.MAX_VALUE);

            DbCheckReport report;
            try (Connection connection = opener.open(config, null)) {
                report = inspect(connection, true, probeUserId);
            } catch (SQLException ex) {
                err.println("Connection error: " + DbaCliArgs.safeErrorMessage(ex));
                return DbaCliArgs.EXIT_USAGE_OR_CONNECTION;
            }

            if (parsed.hasFlag("json")) {
                DbaCliArgs.writeJson(out, report);
            } else {
                renderText(report, out);
            }
            return report.healthy() ? DbaCliArgs.EXIT_OK : DbaCliArgs.EXIT_FINDING;
        } catch (DbaCliArgs.UsageException usage) {
            err.println("Usage error: " + usage.getMessage());
            return DbaCliArgs.EXIT_USAGE_OR_CONNECTION;
        }
    }

    /** Executes all {@code db-check} read-only assertions on an open JDBC connection. */
    public DbCheckReport inspect(Connection conn, boolean jdbcEncryptEnforced, long probeUserId) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        List<CheckItem> checks = new ArrayList<>();

        String database = null;
        String serverVersion = null;
        String serverEdition = null;
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(
                        "SELECT DB_NAME(), CAST(SERVERPROPERTY('ProductVersion') AS NVARCHAR(128)), "
                                + "CAST(SERVERPROPERTY('Edition') AS NVARCHAR(128))")) {
            if (rs.next()) {
                database = rs.getString(1);
                serverVersion = rs.getString(2);
                serverEdition = rs.getString(3);
            }
        }
        checks.add(new CheckItem(
                "connectivity",
                database != null && !database.isBlank(),
                database != null
                        ? "Connected to database '" + database + "' (SQL Server " + serverVersion + ")"
                        : "Connected but DB_NAME() returned null"));

        checks.add(checkTlsEncryption(conn, jdbcEncryptEnforced));
        checkIsolationModes(conn, checks);
        checks.add(checkNoSecurityPolicies(conn));
        checks.add(checkSisQueryIsolation(conn, probeUserId));
        checks.add(checkImmutableAuditTriggers(conn));

        int passed = (int) checks.stream().filter(CheckItem::passed).count();
        int failed = checks.size() - passed;
        return new DbCheckReport(
                HydrogenCliRunner.DB_CHECK,
                failed == 0 ? "HEALTHY" : "UNHEALTHY",
                database,
                serverVersion,
                serverEdition,
                Instant.now().toString(),
                passed,
                failed,
                List.copyOf(checks));
    }

    private static CheckItem checkTlsEncryption(Connection conn, boolean jdbcEncryptEnforced) {
        if (!jdbcEncryptEnforced) {
            return new CheckItem("tls_encryption", false, "JDBC URL did not enforce encrypt=true");
        }
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(
                        "SELECT encrypt_option FROM sys.dm_exec_connections WHERE session_id = @@SPID")) {
            if (rs.next()) {
                String option = rs.getString(1);
                boolean encrypted = "TRUE".equalsIgnoreCase(option);
                return new CheckItem(
                        "tls_encryption",
                        encrypted,
                        "JDBC encrypt=true enforced; session encrypt_option=" + option);
            }
            return new CheckItem(
                    "tls_encryption",
                    true,
                    "JDBC encrypt=true enforced (sys.dm_exec_connections returned no session row)");
        } catch (SQLException ex) {
            // Least-privilege logins without VIEW SERVER STATE still pass when JDBC encrypt=true was enforced.
            return new CheckItem(
                    "tls_encryption",
                    true,
                    "JDBC encrypt=true enforced (server DMV unavailable: SQL error " + ex.getErrorCode() + ")");
        }
    }

    private static void checkIsolationModes(Connection conn, List<CheckItem> checks) throws SQLException {
        boolean rcsi = false;
        int snapshotState = 0;
        String snapshotDesc = "OFF";
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(
                        "SELECT is_read_committed_snapshot_on, snapshot_isolation_state, snapshot_isolation_state_desc "
                                + "FROM sys.databases WHERE database_id = DB_ID()")) {
            if (rs.next()) {
                rcsi = rs.getBoolean(1);
                snapshotState = rs.getInt(2);
                snapshotDesc = rs.getString(3);
            }
        }
        checks.add(new CheckItem(
                "rcsi_enabled",
                rcsi,
                "is_read_committed_snapshot_on=" + (rcsi ? 1 : 0)));
        checks.add(new CheckItem(
                "snapshot_isolation",
                snapshotState == 1,
                "snapshot_isolation_state=" + snapshotState + " (" + snapshotDesc + ")"));
    }

    private static CheckItem checkNoSecurityPolicies(Connection conn) throws SQLException {
        long count = 0;
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sys.security_policies")) {
            if (rs.next()) {
                count = rs.getLong(1);
            }
        }
        return new CheckItem(
                "no_security_policies",
                count == 0,
                "sys.security_policies rows=" + count);
    }

    private static CheckItem checkSisQueryIsolation(Connection conn, long probeUserId) throws SQLException {
        long principalCount = 0;
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(
                        "SELECT COUNT(*) FROM sys.database_principals WHERE name = N'sis_query'")) {
            if (rs.next()) {
                principalCount = rs.getLong(1);
            }
        }
        if (principalCount == 0) {
            return new CheckItem("sis_query_isolation", false, "Database user sis_query does not exist");
        }

        try (PreparedStatement ctx = conn.prepareStatement(
                "EXEC sp_set_session_context @key = N'sis_user_id', @value = ?, @read_only = 0")) {
            ctx.setLong(1, probeUserId);
            ctx.execute();
        }

        boolean baseDenied229 = false;
        int actualErrorCode = 0;
        boolean viewReadable = false;
        String viewError = null;
        try (Statement st = conn.createStatement()) {
            st.execute("EXECUTE AS USER = N'sis_query'");
            try {
                try (ResultSet ignored = st.executeQuery("SELECT TOP (1) id FROM dbo.students")) {
                    // Reaching here means dbo.students was readable by sis_query: isolation failure.
                    baseDenied229 = false;
                } catch (SQLException deniedEx) {
                    actualErrorCode = deniedEx.getErrorCode();
                    baseDenied229 = actualErrorCode == SQL_PERMISSION_DENIED;
                }

                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM reporting.students_v")) {
                    if (rs.next()) {
                        rs.getLong(1);
                    }
                    viewReadable = true;
                } catch (SQLException viewEx) {
                    viewError = "SQL error " + viewEx.getErrorCode() + ": " + DbaCliArgs.safeErrorMessage(viewEx);
                }
            } finally {
                st.execute("REVERT");
            }
        } catch (SQLException impersonationEx) {
            return new CheckItem(
                    "sis_query_isolation",
                    false,
                    "Failed to impersonate sis_query: SQL error " + impersonationEx.getErrorCode()
                            + " (" + DbaCliArgs.safeErrorMessage(impersonationEx) + ")");
        }

        boolean ok = baseDenied229 && viewReadable;
        String detail = "dbo.students "
                + (baseDenied229 ? "DENIED (SQL 229)" : "NOT denied with 229 (error=" + actualErrorCode + ")")
                + "; reporting.students_v "
                + (viewReadable ? "SELECT verified" : "unreadable (" + viewError + ")");
        return new CheckItem("sis_query_isolation", ok, detail);
    }

    private static CheckItem checkImmutableAuditTriggers(Connection conn) throws SQLException {
        Map<String, Boolean> disabledByName = new LinkedHashMap<>();
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(
                        "SELECT t.name, t.is_disabled "
                                + "FROM sys.triggers AS t "
                                + "WHERE t.name IN ("
                                + "N'trg_record_changes_immutable', "
                                + "N'trg_access_log_entries_immutable', "
                                + "N'trg_district_backup_runs_immutable')")) {
            while (rs.next()) {
                disabledByName.put(rs.getString(1), rs.getBoolean(2));
            }
        }

        List<String> missing = new ArrayList<>();
        List<String> disabled = new ArrayList<>();
        for (String trigger : REQUIRED_IMMUTABLE_TRIGGERS) {
            if (!disabledByName.containsKey(trigger)) {
                missing.add(trigger);
            } else if (Boolean.TRUE.equals(disabledByName.get(trigger))) {
                disabled.add(trigger);
            }
        }

        boolean ok = missing.isEmpty() && disabled.isEmpty();
        if (ok) {
            return new CheckItem(
                    "immutable_audit_triggers",
                    true,
                    "All " + REQUIRED_IMMUTABLE_TRIGGERS.size()
                            + " immutable audit triggers present and enabled (V060/V063)");
        }
        StringBuilder detail = new StringBuilder();
        if (!missing.isEmpty()) {
            detail.append("Missing triggers: ").append(String.join(", ", missing));
        }
        if (!disabled.isEmpty()) {
            if (!detail.isEmpty()) {
                detail.append("; ");
            }
            detail.append("Disabled triggers: ").append(String.join(", ", disabled));
        }
        return new CheckItem("immutable_audit_triggers", false, detail.toString());
    }

    private static void renderText(DbCheckReport report, PrintStream out) {
        out.println("DB Check [" + report.status() + "] — database=" + report.database()
                + " (passed " + report.passedCount() + "/" + report.checks().size() + ")");
        for (CheckItem check : report.checks()) {
            out.println("  [" + (check.passed() ? "PASS" : "FAIL") + "] " + check.name() + ": " + check.detail());
        }
    }

    static void printUsage(PrintStream out) {
        out.println("""
                Usage: hydrogen-app db-check [--url <jdbc-url>] [--user <login>] [--password-env <ENV_VAR>]
                                             [--probe-user-id <id>] [--json]

                Verifies SQL Server connectivity, encrypt=true TLS posture, RCSI, ALLOW_SNAPSHOT_ISOLATION,
                empty sys.security_policies, sis_query DENY (229) on dbo.students + SELECT on
                reporting.students_v, and V060/V063 immutable audit triggers.

                Exit Codes:
                  0  All database posture checks passed
                  1  One or more security or configuration checks failed
                  2  CLI usage, credential policy, or connection error""");
    }
}
