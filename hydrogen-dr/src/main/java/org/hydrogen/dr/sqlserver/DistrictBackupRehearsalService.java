package org.hydrogen.dr.sqlserver;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.hydrogen.dr.sqlserver.DrRehearsalReport.BackupFile;
import org.hydrogen.dr.sqlserver.DrRehearsalReport.BackupInfo;
import org.hydrogen.dr.sqlserver.DrRehearsalReport.Check;
import org.hydrogen.dr.sqlserver.DrRehearsalReport.Outcome;
import org.hydrogen.dr.sqlserver.DrRehearsalReport.Status;

/**
 * Proves a single district can leave (or be recovered) as a SQL Server {@code .bak}: takes a
 * {@code COPY_ONLY} + {@code CHECKSUM} full backup of the district database, verifies it, restores it
 * under a new throwaway name, checks the restored database is the same district database, and always
 * drops the throwaway.
 *
 * <p>Safety rules, each enforced here and exercised by tests:
 * <ul>
 *   <li>Database names must match {@code ^[a-z0-9_]{1,64}$} before they are bracket-quoted into SQL;
 *       file paths and logical file names are always bound as parameters. System databases are refused.</li>
 *   <li>{@code COPY_ONLY} means the production differential and log backup chain is never reset. The
 *       service checks msdb and the source's {@code differential_base_lsn} to prove it.</li>
 *   <li>The restore never uses {@code REPLACE}, never targets the source name, and refuses a rehearsal
 *       name that already exists. The database is dropped only after this run's restore completed, or if
 *       it is stuck in RESTORING from this run's failed restore; an ONLINE database this run did not
 *       restore is left alone (random 32-bit name suffix makes a name collision very unlikely).</li>
 *   <li>The service does not delete the {@code .bak}; it lives on the SQL Server host, so the caller
 *       (script or test) disposes of {@link DrRehearsalReport#backupPath()} per its retention policy.</li>
 * </ul>
 */
public final class DistrictBackupRehearsalService {

    private static final Pattern DB_NAME = Pattern.compile("^[a-z0-9_]{1,64}$");
    private static final Pattern SAFE_PATH = Pattern.compile("^[A-Za-z0-9_:\\\\/. -]{1,240}$");
    private static final Set<String> SYSTEM_DBS = Set.of("master", "model", "msdb", "tempdb", "distribution");
    private static final List<String> COMPARED_TABLES = List.of("students", "record_changes", "schools");
    private static final int PERMISSION_DENIED = 229;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private final ConnectionFactory connections;
    private final RehearsalOptions options;

    public DistrictBackupRehearsalService(ConnectionFactory connections, RehearsalOptions options) {
        this.connections = Objects.requireNonNull(connections, "connections");
        this.options = Objects.requireNonNull(options, "options");
        if (options.backupDirectory() != null) {
            requireSafePath(options.backupDirectory());
        }
    }

    /** @return true when {@code name} is an acceptable district / rehearsal database name */
    public static boolean isAllowedDatabaseName(String name) {
        return name != null && DB_NAME.matcher(name).matches() && !SYSTEM_DBS.contains(name);
    }

    /** Rehearses with a generated throwaway name. */
    public DrRehearsalReport rehearse(String districtDatabase) {
        requireAllowedName(districtDatabase, "districtDatabase");
        String name = "rh_" + HexFormat.of().formatHex(randomBytes(4)) + "_" + districtDatabase;
        return rehearse(districtDatabase, name.length() > 64 ? name.substring(0, 64) : name);
    }

    /**
     * @throws IllegalArgumentException for a name that fails the allowlist, a system database, or
     *         identical source and rehearsal names; nothing touches the server in that case.
     *         Operational failures (missing database, SQL errors) come back as a {@code FAILED} report.
     */
    public DrRehearsalReport rehearse(String districtDatabase, String rehearsalDatabase) {
        requireAllowedName(districtDatabase, "districtDatabase");
        requireAllowedName(rehearsalDatabase, "rehearsalDatabase");
        if (districtDatabase.equals(rehearsalDatabase)) {
            throw new IllegalArgumentException("The rehearsal database must differ from the district database");
        }

        Instant started = Instant.now();
        List<Check> checks = new ArrayList<>();
        List<BackupFile> files = new ArrayList<>();
        BackupInfo backupInfo = null;
        String backupPath = null;
        boolean createdRehearsal = false;
        boolean restoreCompleted = false;
        boolean dropped = false;
        boolean dropRefused = false;

        try (Connection server = connections.open(null)) {
            server.setAutoCommit(true); // BACKUP and RESTORE are refused inside a transaction.
            try {
                requireOnline(server, districtDatabase);
                if (databaseExists(server, rehearsalDatabase)) {
                    throw new IllegalStateException(
                            "A database named " + rehearsalDatabase + " already exists; refusing to overwrite it");
                }
                ServerPaths paths = serverPaths(server);
                backupPath = backupPathFor(paths, districtDatabase);

                TableState before = tableState(server, districtDatabase);
                String lsnBefore = differentialBaseLsn(server, districtDatabase);

                execute(server, "BACKUP DATABASE " + quote(districtDatabase) + " TO DISK = ? WITH COPY_ONLY, CHECKSUM, "
                        + (options.compression() ? "COMPRESSION, " : "NO_COMPRESSION, ")
                        + "FORMAT, INIT, NAME = N'hydrogen-dr-rehearsal'", backupPath);

                String lsnAfter = differentialBaseLsn(server, districtDatabase);
                backupInfo = readBackupInfo(server, districtDatabase, backupPath);
                checks.add(new Check("backup-copy-only", backupInfo.copyOnly() ? Outcome.PASS : Outcome.FAIL,
                        "msdb is_copy_only=" + backupInfo.copyOnly()));
                checks.add(new Check("backup-has-checksums", backupInfo.hasChecksums() ? Outcome.PASS : Outcome.FAIL,
                        "msdb has_backup_checksums=" + backupInfo.hasChecksums()));
                checks.add(new Check("backup-chain-untouched", Objects.equals(lsnBefore, lsnAfter) ? Outcome.PASS : Outcome.FAIL,
                        "differential_base_lsn " + lsnBefore + " -> " + lsnAfter));

                execute(server, "RESTORE VERIFYONLY FROM DISK = ? WITH CHECKSUM", backupPath);
                backupInfo = new BackupInfo(backupInfo.copyOnly(), backupInfo.hasChecksums(), backupInfo.compressed(),
                        backupInfo.backupSizeBytes(), backupInfo.compressedSizeBytes(), true);
                checks.add(new Check("restore-verifyonly", Outcome.PASS, "RESTORE VERIFYONLY ... WITH CHECKSUM succeeded"));

                List<String[]> fileList = fileList(server, backupPath);
                for (String[] f : fileList) {
                    files.add(new BackupFile(f[0], f[1]));
                }

                createdRehearsal = true; // from here the finally block owns dropping it
                restore(server, rehearsalDatabase, backupPath, fileList, paths);
                restoreCompleted = true;
                checks.add(new Check("restore-isolated", Outcome.PASS,
                        "restored as " + rehearsalDatabase + " with MOVE and RECOVERY, no REPLACE"));

                verifyRestored(server, districtDatabase, rehearsalDatabase, before, checks);
            } catch (SQLException | RuntimeException e) {
                checks.add(new Check("rehearsal-aborted", Outcome.FAIL, describe(e)));
            } finally {
                if (createdRehearsal) {
                    // A failed restore leaves either nothing or a database in RESTORING. If it is ONLINE
                    // anyway, something else created that name after our existence check: leave it alone.
                    DropOutcome outcome = dropQuietly(server, rehearsalDatabase, restoreCompleted);
                    dropped = outcome == DropOutcome.DROPPED;
                    dropRefused = outcome == DropOutcome.NOT_OURS;
                }
            }
        } catch (SQLException e) {
            checks.add(new Check("server-connection", Outcome.FAIL, describe(e)));
        }

        if (createdRehearsal) {
            String detail = dropped ? rehearsalDatabase + " dropped"
                    : dropRefused ? rehearsalDatabase + " is online but this run's restore did not create it; left untouched"
                    : rehearsalDatabase + " could not be dropped; drop it manually";
            checks.add(new Check("rehearsal-dropped", dropped ? Outcome.PASS : Outcome.FAIL, detail));
        }

        Instant finished = Instant.now();
        boolean anyFail = checks.stream().anyMatch(c -> c.outcome() == Outcome.FAIL);
        boolean anyWarn = checks.stream().anyMatch(c -> c.outcome() == Outcome.WARN);
        Status status = anyFail ? Status.FAILED : anyWarn ? Status.PASSED_WITH_WARNINGS : Status.PASSED;
        return new DrRehearsalReport(districtDatabase, rehearsalDatabase, backupPath, status,
                !createdRehearsal || dropped || dropRefused, started, finished,
                finished.toEpochMilli() - started.toEpochMilli(), backupInfo, List.copyOf(files), List.copyOf(checks));
    }

    // ---- verification of the restored database -----------------------------------------------

    private void verifyRestored(Connection server, String source, String restored, TableState before,
            List<Check> checks) throws SQLException {
        // Compare with the source's state after the backup too: a live district may change in between.
        TableState after = tableState(server, source);
        TableState actual = tableState(server, restored);
        for (String table : COMPARED_TABLES) {
            TableState.Stats expectedBefore = before.get(table);
            TableState.Stats expectedAfter = after.get(table);
            TableState.Stats got = actual.get(table);
            String detail = "dbo." + table + " rows=" + got.rows() + " checksum=" + got.checksum();
            if (expectedBefore.equals(expectedAfter)) {
                checks.add(new Check("table-" + table, got.equals(expectedBefore) ? Outcome.PASS : Outcome.FAIL,
                        detail + " (source rows=" + expectedBefore.rows() + " checksum=" + expectedBefore.checksum() + ")"));
            } else {
                checks.add(new Check("table-" + table, Outcome.WARN,
                        detail + "; source changed during the rehearsal, so exact comparison is inconclusive"));
            }
        }

        try (PreparedStatement ps = server.prepareStatement(
                "SELECT is_read_committed_snapshot_on FROM sys.databases WHERE name = ?")) {
            ps.setString(1, restored);
            try (ResultSet rs = ps.executeQuery()) {
                boolean rcsi = rs.next() && rs.getBoolean(1);
                checks.add(new Check("read-committed-snapshot-on", rcsi ? Outcome.PASS : Outcome.FAIL,
                        "is_read_committed_snapshot_on=" + (rcsi ? 1 : 0)));
            }
        }

        long policies = scalarLong(server, "SELECT COUNT(*) FROM " + quote(restored) + ".sys.security_policies");
        checks.add(new Check("no-security-policies", policies == 0 ? Outcome.PASS : Outcome.FAIL,
                "sys.security_policies rows=" + policies));

        long principals = scalarLong(server,
                "SELECT COUNT(*) FROM " + quote(restored) + ".sys.database_principals WHERE name = N'sis_query'");
        checks.add(new Check("sis-query-user-present", principals == 1 ? Outcome.PASS : Outcome.FAIL,
                "sis_query database user count=" + principals));

        checks.add(checkSisQueryIsolation(restored));
    }

    /** Becomes sis_query in the restored database: base table denied (229), reporting view readable. */
    private Check checkSisQueryIsolation(String restored) throws SQLException {
        try (Connection c = connections.open(restored)) {
            c.setAutoCommit(true);
            try (Statement s = c.createStatement()) {
                long probeUser = options.reportingProbeUserId() == null ? 0L : options.reportingProbeUserId();
                s.execute("EXEC sp_set_session_context N'sis_user_id', " + probeUser + ", @read_only = 1");
                s.execute("EXECUTE AS USER = N'sis_query'");
                try {
                    boolean denied = false;
                    int errorCode = 0;
                    try (ResultSet ignored = s.executeQuery("SELECT TOP (1) id FROM dbo.students")) {
                        // Reaching here means the base table was readable: isolation is broken.
                    } catch (SQLException e) {
                        errorCode = e.getErrorCode();
                        denied = errorCode == PERMISSION_DENIED;
                    }
                    long viewRows;
                    try (ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM reporting.students_v")) {
                        rs.next();
                        viewRows = rs.getLong(1);
                    } catch (SQLException e) {
                        return new Check("sis-query-isolation", Outcome.FAIL,
                                "reporting.students_v was not readable as sis_query: " + describe(e));
                    }
                    boolean ok = denied && (options.reportingProbeUserId() == null || viewRows > 0);
                    return new Check("sis-query-isolation", ok ? Outcome.PASS : Outcome.FAIL,
                            "dbo.students " + (denied ? "denied (error 229)" : "NOT denied, error=" + errorCode)
                                    + "; reporting.students_v readable, visible rows=" + viewRows);
                } finally {
                    s.execute("REVERT");
                }
            }
        }
    }

    // ---- backup / restore plumbing --------------------------------------------------------------

    private void restore(Connection server, String rehearsal, String backupPath, List<String[]> fileList,
            ServerPaths paths) throws SQLException {
        StringBuilder sql = new StringBuilder("RESTORE DATABASE ").append(quote(rehearsal)).append(" FROM DISK = ? WITH ");
        List<String> args = new ArrayList<>();
        args.add(backupPath);
        int ordinal = 0;
        for (String[] f : fileList) {
            String type = f[1];
            if (!type.equals("D") && !type.equals("L")) {
                throw new IllegalStateException("Backup contains a file of type " + type
                        + " (FILESTREAM / full-text / memory-optimized); the rehearsal supports data and log files only");
            }
            boolean log = type.equals("L");
            String dir = log ? paths.logDir() : paths.dataDir();
            String ext = log ? ".ldf" : ordinal == 0 ? ".mdf" : ".ndf";
            String target = join(dir, rehearsal + "_" + (ordinal++) + ext);
            requireSafePath(target);
            sql.append("MOVE ? TO ?, ");
            args.add(f[0]);
            args.add(target);
        }
        sql.append("CHECKSUM, RECOVERY");
        execute(server, sql.toString(), args.toArray(new String[0]));
    }

    private List<String[]> fileList(Connection server, String backupPath) throws SQLException {
        List<String[]> out = new ArrayList<>();
        try (PreparedStatement ps = server.prepareStatement("RESTORE FILELISTONLY FROM DISK = ?")) {
            ps.setQueryTimeout(options.commandTimeoutSeconds());
            ps.setString(1, backupPath);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new String[] {rs.getString("LogicalName"), rs.getString("Type")});
                }
            }
        }
        if (out.isEmpty()) {
            throw new IllegalStateException("RESTORE FILELISTONLY returned no files");
        }
        return out;
    }

    private BackupInfo readBackupInfo(Connection server, String db, String backupPath) throws SQLException {
        try (PreparedStatement ps = server.prepareStatement(
                "SELECT TOP (1) bs.is_copy_only, bs.has_backup_checksums, bs.backup_size, bs.compressed_backup_size "
                        + "FROM msdb.dbo.backupset bs JOIN msdb.dbo.backupmediafamily mf ON mf.media_set_id = bs.media_set_id "
                        + "WHERE bs.database_name = ? AND bs.type = 'D' AND mf.physical_device_name = ? "
                        + "ORDER BY bs.backup_set_id DESC")) {
            ps.setString(1, db);
            ps.setString(2, backupPath);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("msdb has no record of the backup just taken");
                }
                long size = rs.getLong(3);
                long compressed = rs.getLong(4);
                return new BackupInfo(rs.getBoolean(1), rs.getBoolean(2), compressed > 0 && compressed < size,
                        size, compressed, false);
            }
        }
    }

    private String differentialBaseLsn(Connection server, String db) throws SQLException {
        try (PreparedStatement ps = server.prepareStatement(
                "SELECT CAST(MAX(differential_base_lsn) AS NVARCHAR(40)) FROM sys.master_files WHERE database_id = DB_ID(?) AND type = 0")) {
            ps.setString(1, db);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private TableState tableState(Connection server, String db) throws SQLException {
        TableState state = new TableState();
        for (String table : COMPARED_TABLES) {
            String sql = "SELECT COUNT_BIG(*), COALESCE(CHECKSUM_AGG(BINARY_CHECKSUM(*)), 0) FROM "
                    + quote(db) + ".dbo." + table;
            try (Statement s = server.createStatement(); ResultSet rs = s.executeQuery(sql)) {
                rs.next();
                state.put(table, new TableState.Stats(rs.getLong(1), rs.getLong(2)));
            }
        }
        return state;
    }

    private void requireOnline(Connection server, String db) throws SQLException {
        try (PreparedStatement ps = server.prepareStatement("SELECT state_desc FROM sys.databases WHERE name = ?")) {
            ps.setString(1, db);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("District database " + db + " does not exist");
                }
                if (!"ONLINE".equals(rs.getString(1))) {
                    throw new IllegalStateException("District database " + db + " is " + rs.getString(1) + ", not ONLINE");
                }
            }
        }
    }

    private boolean databaseExists(Connection server, String db) throws SQLException {
        try (PreparedStatement ps = server.prepareStatement("SELECT 1 FROM sys.databases WHERE name = ?")) {
            ps.setString(1, db);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private ServerPaths serverPaths(Connection server) throws SQLException {
        try (Statement s = server.createStatement();
                ResultSet rs = s.executeQuery("SELECT CAST(SERVERPROPERTY('InstanceDefaultBackupPath') AS NVARCHAR(400)), "
                        + "CAST(SERVERPROPERTY('InstanceDefaultDataPath') AS NVARCHAR(400)), "
                        + "CAST(SERVERPROPERTY('InstanceDefaultLogPath') AS NVARCHAR(400))")) {
            rs.next();
            String backupDir = options.backupDirectory() != null ? options.backupDirectory() : rs.getString(1);
            String dataDir = rs.getString(2);
            String logDir = rs.getString(3);
            if (backupDir == null || dataDir == null || logDir == null) {
                throw new IllegalStateException("Could not determine the server's default backup/data/log directories");
            }
            requireSafePath(backupDir);
            requireSafePath(dataDir);
            requireSafePath(logDir);
            return new ServerPaths(backupDir, dataDir, logDir);
        }
    }

    private String backupPathFor(ServerPaths paths, String db) {
        String file = db + "_rehearsal_" + STAMP.format(Instant.now()) + "_"
                + HexFormat.of().formatHex(randomBytes(4)) + ".bak";
        String path = join(paths.backupDir(), file);
        requireSafePath(path);
        return path;
    }

    private enum DropOutcome { DROPPED, NOT_OURS, FAILED }

    /**
     * Never throws: a failed drop is reported, not allowed to mask the real result. After a failed
     * restore only a database stuck in RESTORING (our partial restore) is dropped.
     */
    private DropOutcome dropQuietly(Connection server, String db, boolean restoreCompleted) {
        try {
            requireAllowedName(db, "rehearsalDatabase");
            String state = databaseState(server, db);
            if (state == null) {
                return DropOutcome.DROPPED;
            }
            if (!restoreCompleted && !"RESTORING".equals(state)) {
                return DropOutcome.NOT_OURS;
            }
            try (Statement s = server.createStatement()) {
                try {
                    s.execute("ALTER DATABASE " + quote(db) + " SET SINGLE_USER WITH ROLLBACK IMMEDIATE");
                } catch (SQLException ignored) {
                    // A database stuck in RESTORING cannot be altered but can still be dropped.
                }
                s.execute("DROP DATABASE " + quote(db));
            }
            return databaseExists(server, db) ? DropOutcome.FAILED : DropOutcome.DROPPED;
        } catch (SQLException | RuntimeException e) {
            return DropOutcome.FAILED;
        }
    }

    private String databaseState(Connection server, String db) throws SQLException {
        try (PreparedStatement ps = server.prepareStatement("SELECT state_desc FROM sys.databases WHERE name = ?")) {
            ps.setString(1, db);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /** Runs one statement with bound parameters and drains every result so a late error is not missed. */
    private void execute(Connection c, String sql, String... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setQueryTimeout(options.commandTimeoutSeconds());
            for (int i = 0; i < params.length; i++) {
                ps.setString(i + 1, params[i]);
            }
            boolean isResultSet = ps.execute();
            while (true) {
                if (isResultSet) {
                    try (ResultSet drained = ps.getResultSet()) {
                        while (drained.next()) {
                            // discard
                        }
                    }
                } else if (ps.getUpdateCount() == -1) {
                    break;
                }
                isResultSet = ps.getMoreResults();
            }
        }
    }

    private long scalarLong(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    // ---- small helpers ------------------------------------------------------------------------

    private static String quote(String allowedName) {
        requireAllowedName(allowedName, "database name"); // re-checked at the only place SQL is built
        return "[" + allowedName + "]";
    }

    private static void requireAllowedName(String name, String label) {
        if (!isAllowedDatabaseName(name)) {
            throw new IllegalArgumentException(label + " must match ^[a-z0-9_]{1,64}$ and not be a system database");
        }
    }

    private static void requireSafePath(String path) {
        if (path == null || !SAFE_PATH.matcher(path).matches() || path.contains("..")) {
            throw new IllegalArgumentException("Unsafe server path (allowed: letters, digits, _ : \\ / . - space; no ..)");
        }
    }

    private static String join(String dir, String file) {
        boolean windows = dir.indexOf('\\') >= 0 || (dir.length() > 1 && dir.charAt(1) == ':');
        char sep = windows ? '\\' : '/';
        return dir.endsWith("/") || dir.endsWith("\\") ? dir + file : dir + sep + file;
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    private static String describe(Exception e) {
        if (e instanceof SQLException sql) {
            String msg = sql.getMessage() == null ? "" : sql.getMessage().lines().findFirst().orElse("");
            return "SQL error " + sql.getErrorCode() + ": " + msg;
        }
        return e.getClass().getSimpleName() + ": " + e.getMessage();
    }

    private record ServerPaths(String backupDir, String dataDir, String logDir) {}

    private static final class TableState {

        record Stats(long rows, long checksum) {}

        private final Map<String, Stats> byTable = new HashMap<>();

        void put(String table, Stats stats) {
            byTable.put(table, stats);
        }

        Stats get(String table) {
            return byTable.get(table);
        }
    }
}
