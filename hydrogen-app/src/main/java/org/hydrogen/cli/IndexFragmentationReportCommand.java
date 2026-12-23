package org.hydrogen.cli;

import java.io.PrintStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import javax.sql.DataSource;
import org.hydrogen.cli.DbaConnectionFactory.ConnectionConfig;
import org.hydrogen.cli.DbaConnectionFactory.ConnectionSupplier;
import org.hydrogen.cli.DbaConnectionFactory.TargetConnectionOpener;

/**
 * Online DBA command {@code index-fragmentation-report}: read-only DMV inspection via
 * {@code sys.dm_db_index_physical_stats(DB_ID(), NULL, NULL, NULL, 'LIMITED')} with configurable
 * {@code --min-frag} (default {@code 30}) and {@code --min-pages} (default {@code 1000}).
 *
 * <p>Emits {@code ALTER INDEX ... REORGANIZE} (30–50% fragmentation) vs.
 * {@code ALTER INDEX ... REBUILD WITH (ONLINE = ON)} (&gt;50% fragmentation) advisories without ever
 * executing DDL.
 */
public final class IndexFragmentationReportCommand {

    public static final int DEFAULT_MIN_FRAG_PERCENT = 30;
    public static final int DEFAULT_MIN_PAGES = 1000;
    private static final double REBUILD_THRESHOLD_PERCENT = 50.0;
    private static final double REORGANIZE_THRESHOLD_PERCENT = 30.0;

    private final TargetConnectionOpener opener;

    public IndexFragmentationReportCommand() {
        this(DbaConnectionFactory.defaultOpener());
    }

    public IndexFragmentationReportCommand(ConnectionSupplier supplier) {
        this(DbaConnectionFactory.fromSupplier(supplier));
    }

    public IndexFragmentationReportCommand(DataSource dataSource) {
        this(DbaConnectionFactory.fromDataSource(dataSource));
    }

    public IndexFragmentationReportCommand(TargetConnectionOpener opener) {
        this.opener = Objects.requireNonNull(opener, "opener");
    }

    public record IndexAdvisory(
            String schemaName,
            String tableName,
            String indexName,
            String indexType,
            BigDecimal fragmentationPercent,
            long pageCount,
            String recommendation,
            String advisorySql) {}

    public record FragmentationReport(
            String command,
            String status,
            String database,
            int minFragmentationPercent,
            int minPages,
            boolean ddlExecuted,
            int advisoryCount,
            List<IndexAdvisory> advisories,
            String checkedAt) {

        public boolean clean() {
            return advisories.isEmpty();
        }
    }

    public int run(String[] args, PrintStream out, PrintStream err, Function<String, String> env) {
        try {
            DbaCliArgs parsed = DbaCliArgs.parse(
                    args,
                    1,
                    Set.of("json"),
                    Set.of("url", "user", "password-env", "min-frag", "min-pages"),
                    Set.of());
            if (parsed.help()) {
                printUsage(out);
                return DbaCliArgs.EXIT_OK;
            }

            int minFrag = parsed.optionalInt("min-frag", DEFAULT_MIN_FRAG_PERCENT, 0, 100);
            int minPages = parsed.optionalInt("min-pages", DEFAULT_MIN_PAGES, 1, 100_000_000);
            ConnectionConfig config = DbaConnectionFactory.resolvePrimary(parsed, env);

            FragmentationReport report;
            try (Connection connection = opener.open(config, null)) {
                report = inspect(connection, minFrag, minPages);
            } catch (SQLException ex) {
                err.println("Connection or DMV error: " + DbaCliArgs.safeErrorMessage(ex));
                return DbaCliArgs.EXIT_USAGE_OR_CONNECTION;
            }

            if (parsed.hasFlag("json")) {
                DbaCliArgs.writeJson(out, report);
            } else {
                renderText(report, out);
            }
            return report.clean() ? DbaCliArgs.EXIT_OK : DbaCliArgs.EXIT_FINDING;
        } catch (DbaCliArgs.UsageException usage) {
            err.println("Usage error: " + usage.getMessage());
            return DbaCliArgs.EXIT_USAGE_OR_CONNECTION;
        }
    }

    /** Executes the read-only {@code LIMITED} DMV scan and builds DDL advisories without executing DDL. */
    public FragmentationReport inspect(Connection conn, int minFragPercent, int minPages) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        String database = null;
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT DB_NAME()")) {
            if (rs.next()) {
                database = rs.getString(1);
            }
        }

        String sql = """
                SELECT
                    s.name AS schema_name,
                    t.name AS table_name,
                    i.name AS index_name,
                    i.type_desc AS index_type,
                    ips.avg_fragmentation_in_percent,
                    ips.page_count
                FROM sys.dm_db_index_physical_stats(DB_ID(), NULL, NULL, NULL, 'LIMITED') AS ips
                JOIN sys.indexes AS i
                    ON i.object_id = ips.object_id AND i.index_id = ips.index_id
                JOIN sys.tables AS t
                    ON t.object_id = ips.object_id
                JOIN sys.schemas AS s
                    ON s.schema_id = t.schema_id
                WHERE ips.index_id > 0
                  AND i.name IS NOT NULL
                  AND t.is_ms_shipped = 0
                  AND ips.page_count >= ?
                  AND ips.avg_fragmentation_in_percent >= ?
                ORDER BY ips.avg_fragmentation_in_percent DESC, ips.page_count DESC
                """;

        List<IndexAdvisory> advisories = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, minPages);
            ps.setDouble(2, minFragPercent);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String schemaName = rs.getString("schema_name");
                    String tableName = rs.getString("table_name");
                    String indexName = rs.getString("index_name");
                    String indexType = rs.getString("index_type");
                    double frag = rs.getDouble("avg_fragmentation_in_percent");
                    long pageCount = rs.getLong("page_count");
                    advisories.add(buildAdvisory(schemaName, tableName, indexName, indexType, frag, pageCount));
                }
            }
        }

        return new FragmentationReport(
                HydrogenCliRunner.INDEX_FRAGMENTATION_REPORT,
                advisories.isEmpty() ? "CLEAN" : "ADVISORIES_FOUND",
                database,
                minFragPercent,
                minPages,
                false,
                advisories.size(),
                List.copyOf(advisories),
                Instant.now().toString());
    }

    static IndexAdvisory buildAdvisory(
            String schemaName,
            String tableName,
            String indexName,
            String indexType,
            double fragmentationPercent,
            long pageCount) {
        BigDecimal rounded = BigDecimal.valueOf(fragmentationPercent).setScale(2, RoundingMode.HALF_UP);
        String quotedTarget = quoteIdent(schemaName) + "." + quoteIdent(tableName);
        String quotedIndex = quoteIdent(indexName);

        String recommendation;
        String advisorySql;
        if (fragmentationPercent > REBUILD_THRESHOLD_PERCENT) {
            recommendation = "REBUILD";
            advisorySql = "ALTER INDEX " + quotedIndex + " ON " + quotedTarget + " REBUILD WITH (ONLINE = ON);";
        } else if (fragmentationPercent >= REORGANIZE_THRESHOLD_PERCENT) {
            recommendation = "REORGANIZE";
            advisorySql = "ALTER INDEX " + quotedIndex + " ON " + quotedTarget + " REORGANIZE;";
        } else {
            recommendation = "MONITOR";
            advisorySql = "-- Monitor only (<30% fragmentation): " + quotedIndex + " ON " + quotedTarget;
        }
        return new IndexAdvisory(
                schemaName, tableName, indexName, indexType, rounded, pageCount, recommendation, advisorySql);
    }

    private static String quoteIdent(String identifier) {
        String safe = identifier == null ? "" : identifier.replace("]", "]]");
        return "[" + safe + "]";
    }

    private static void renderText(FragmentationReport report, PrintStream out) {
        out.println("Index Fragmentation Report [" + report.status() + "] — database=" + report.database()
                + " (min-frag=" + report.minFragmentationPercent() + "%, min-pages=" + report.minPages()
                + ", ddlExecuted=false)");
        if (report.advisories().isEmpty()) {
            out.println("  No user indexes exceeded fragmentation thresholds.");
            return;
        }
        for (IndexAdvisory a : report.advisories()) {
            out.println("  [" + a.recommendation() + "] " + a.schemaName() + "." + a.tableName()
                    + "." + a.indexName() + " (" + a.fragmentationPercent() + "%, " + a.pageCount() + " pages)");
            out.println("    " + a.advisorySql());
        }
    }

    static void printUsage(PrintStream out) {
        out.println("""
                Usage: hydrogen-app index-fragmentation-report [--url <jdbc-url>] [--user <login>]
                                                               [--password-env <ENV_VAR>]
                                                               [--min-frag <30>] [--min-pages <1000>] [--json]

                Queries sys.dm_db_index_physical_stats(DB_ID(), NULL, NULL, NULL, 'LIMITED') read-only
                and emits ALTER INDEX ... REORGANIZE (30-50%) or REBUILD WITH (ONLINE = ON) (>50%)
                advisories without executing DDL.

                Exit Codes:
                  0  No user indexes exceeded thresholds
                  1  One or more fragmented indexes require REORGANIZE or REBUILD
                  2  CLI usage, credential policy, or connection/DMV error""");
    }
}
