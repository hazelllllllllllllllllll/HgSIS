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
 * {@code COPY_ONLY} + {@code CHECKSUM} full backup of the district database into a new file, verifies it,
 * restores it under a throwaway rehearsal name, checks the restored database is the same district database,
 * then drops the rehearsal database and deletes the {@code .bak}.
 *
 * <p>Safety rules, each enforced here and exercised by tests:
 * <ul>
 *   <li>District database names must match {@code ^[a-z0-9_]{1,64}\z}; system databases are refused. A
 *       rehearsal database name, generated or passed in, must match {@code ^rh_[0-9a-f]{8}_[a-z0-9_]{1,52}\z},
 *       so no tenant database can ever be named as the restore (or drop) target. Names are re-checked
 *       wherever they are bracket-quoted into SQL; paths and logical file names are always bound parameters.</li>
 *   <li>{@code COPY_ONLY} means the production differential and log backup chain is never reset. The service
 *       checks msdb and the source's {@code differential_base_lsn}. A non-COPY_ONLY full backup by another job
 *       (e.g. the nightly) landing mid-rehearsal also moves the base; msdb shows it, and the report says
 *       "base moved by another backup" (WARN) instead of a bare FAIL.</li>
 *   <li>The backup goes to a new file with a random name and {@code NOINIT, NOSKIP, MEDIANAME = <per-run>}: SQL
 *       Server itself refuses to write to any file that already exists, and msdb must show the set at
 *       {@code position = 1}. Only then is the file treated as this run's to delete.</li>
 *   <li>The restore never uses {@code REPLACE} and refuses a rehearsal name that already exists. Its data and log
 *       files are named with a per-run random nonce. The rehearsal database is dropped only when it is provably
 *       this run's: every one of its files carries the nonce, it is RESTORING (failed restore) or this run's
 *       restore completed, and after a completed restore its {@code database_id} and {@code create_date} still
 *       match what was recorded straight after the restore. The check, {@code SET SINGLE_USER} and {@code DROP}
 *       run as one batch. Anything else is left in place and reported
 *       ({@link DrRehearsalReport#rehearsalDatabaseLeftInPlace()}).</li>
 *   <li>The {@code .bak} holds the district's data in plaintext unless a server certificate is configured
 *       ({@link RehearsalOptions#backupEncryptionCertificate()}). The service deletes it with
 *       {@code sys.xp_delete_files} when it is done, pass or fail, and confirms with {@code sys.dm_os_file_exists}.
 *       If it cannot, the report FAILs and names the file in {@link DrRehearsalReport#backupFileLeftAt()}.</li>
 * </ul>
 */
public final class DistrictBackupRehearsalService {

    private static final Pattern DB_NAME = Pattern.compile("[a-z0-9_]{1,64}");
    private static final Pattern REHEARSAL_NAME = Pattern.compile("rh_[0-9a-f]{8}_[a-z0-9_]{1,52}");
    private static final int REHEARSAL_SOURCE_CHARS = 52;
    private static final Pattern SAFE_PATH_CHARS = Pattern.compile("[A-Za-z0-9_:\\\\/. -]{1,240}");
    private static final Pattern WINDOWS_DIR = Pattern.compile("[a-z]:\\\\+windows(\\\\.*)?");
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

    /** @return true when {@code name} is an acceptable district database name */
    public static boolean isAllowedDatabaseName(String name) {
        return name != null && DB_NAME.matcher(name).matches() && !SYSTEM_DBS.contains(name);
    }

    /** @return true when {@code name} has the rehearsal shape {@code rh_<8 hex>_<1..52 of [a-z0-9_]>} */
    public static boolean isAllowedRehearsalName(String name) {
        return name != null && REHEARSAL_NAME.matcher(name).matches();
    }

    /** A fresh rehearsal name for {@code districtDatabase}: {@code rh_<8 random hex>_<first 52 chars>}. */
    static String rehearsalNameFor(String districtDatabase) {
        requireAllowedName(districtDatabase, "districtDatabase");
        String tail = districtDatabase.length() > REHEARSAL_SOURCE_CHARS
                ? districtDatabase.substring(0, REHEARSAL_SOURCE_CHARS) : districtDatabase;
        return "rh_" + hex(4) + "_" + tail;
    }

    /** Rehearses with a generated throwaway name. */
    public DrRehearsalReport rehearse(String districtDatabase) {
        return rehearse(districtDatabase, rehearsalNameFor(districtDatabase));
    }

    /**
     * @throws IllegalArgumentException for a district name that fails the allowlist or is a system database, a
     *         rehearsal name without the {@code rh_<8 hex>_} shape, or identical names; nothing touches the
     *         server in that case. Operational failures (missing database, SQL errors) come back as a
     *         {@code FAILED} report.
     */
    public DrRehearsalReport rehearse(String districtDatabase, String rehearsalDatabase) {
        requireAllowedName(districtDatabase, "districtDatabase");
        requireRehearsalName(rehearsalDatabase);
        if (districtDatabase.equals(rehearsalDatabase)) {
            throw new IllegalArgumentException("The rehearsal database must differ from the district database");
        }

        Instant started = Instant.now();
        String nonce = hex(8); // in every restored file name: the proof a database is this run's
        List<Check> checks = new ArrayList<>();
        List<BackupFile> files = new ArrayList<>();
        BackupInfo backupInfo = null;
        String backupPath = null;
        // A BACKUP that returned success wrote a new file (NOINIT + per-run MEDIANAME refuse any existing one), so
        // the file is this run's to delete unless msdb then shows otherwise (position != 1).
        boolean backupWritten = false;
        boolean backupNotSolelyOurs = false;
        boolean restoreAttempted = false;
        boolean restoreCompleted = false;
        Ownership ownership = null;
        DropOutcome drop = null;
        boolean backupDeleted = false;
        String backupLeftAt = null;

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
                long lastBackupSetBefore = scalarLong(server, "SELECT ISNULL(MAX(backup_set_id), 0) FROM msdb.dbo.backupset");

                try {
                    execute(server, "BACKUP DATABASE " + quote(districtDatabase) + " TO DISK = ? WITH COPY_ONLY, CHECKSUM, "
                            + (options.compression() ? "COMPRESSION, " : "NO_COMPRESSION, ")
                            + encryptionClause()
                            + "NOFORMAT, NOINIT, NOSKIP, MEDIANAME = N'hydrogen-dr-" + nonce + "', "
                            + "NAME = N'hydrogen-dr-rehearsal'", backupPath);
                    backupWritten = true;
                } catch (SQLException e) {
                    // NOINIT + MEDIANAME: SQL Server refuses an existing file (error 4037) without touching it.
                    // Any other failure may have left a partial file: report it, never delete blind.
                    if (e.getErrorCode() != 4037) {
                        try {
                            if (fileExists(server, backupPath)) {
                                backupLeftAt = backupPath;
                            }
                        } catch (SQLException probe) {
                            backupLeftAt = backupPath; // cannot tell whether a partial file is there: say so
                        }
                    }
                    throw e;
                }

                String lsnAfter = differentialBaseLsn(server, districtDatabase);
                backupInfo = readBackupInfo(server, districtDatabase, backupPath);
                backupNotSolelyOurs = backupInfo.position() != 1;
                checks.add(new Check("backup-own-file", backupNotSolelyOurs ? Outcome.FAIL : Outcome.PASS,
                        "msdb position=" + backupInfo.position()
                                + (backupNotSolelyOurs ? "; the file held other backup sets, so it is not this run's to delete" : "")));
                if (backupNotSolelyOurs) {
                    backupLeftAt = backupPath;
                }
                checks.add(new Check("backup-copy-only", backupInfo.copyOnly() ? Outcome.PASS : Outcome.FAIL,
                        "msdb is_copy_only=" + backupInfo.copyOnly()));
                checks.add(new Check("backup-has-checksums", backupInfo.hasChecksums() ? Outcome.PASS : Outcome.FAIL,
                        "msdb has_backup_checksums=" + backupInfo.hasChecksums()));
                checks.add(chainCheck(server, districtDatabase, lsnBefore, lsnAfter, lastBackupSetBefore));
                if (options.backupEncryptionCertificate() != null) {
                    checks.add(encryptionCheck(server, districtDatabase, backupPath));
                }

                execute(server, "RESTORE VERIFYONLY FROM DISK = ? WITH CHECKSUM", backupPath);
                backupInfo = new BackupInfo(backupInfo.copyOnly(), backupInfo.hasChecksums(), backupInfo.compressed(),
                        backupInfo.backupSizeBytes(), backupInfo.compressedSizeBytes(), true, backupInfo.position(),
                        backupInfo.encrypted());
                checks.add(new Check("restore-verifyonly", Outcome.PASS, "RESTORE VERIFYONLY ... WITH CHECKSUM succeeded"));

                List<String[]> fileList = fileList(server, backupPath);
                for (String[] f : fileList) {
                    files.add(new BackupFile(f[0], f[1]));
                }

                restoreAttempted = true; // from here the finally block owns the drop decision
                restore(server, rehearsalDatabase, nonce, backupPath, fileList, paths);
                restoreCompleted = true;
                ownership = recordOwnership(server, rehearsalDatabase, nonce);
                checks.add(new Check("restore-isolated", Outcome.PASS,
                        "restored as " + rehearsalDatabase + " with MOVE and RECOVERY, no REPLACE"));

                verifyRestored(server, districtDatabase, rehearsalDatabase, before, checks);
            } catch (SQLException | RuntimeException e) {
                checks.add(new Check("rehearsal-aborted", Outcome.FAIL, describe(e)));
            } finally {
                // Cleanup must survive a killed main session (a DBA's ROLLBACK IMMEDIATE, a network blip).
                Connection cleanup = server;
                Connection reopened = null;
                boolean backupOurs = backupWritten && !backupNotSolelyOurs;
                if ((restoreAttempted || backupOurs) && !usable(server)) {
                    try {
                        reopened = connections.open(null);
                        reopened.setAutoCommit(true);
                        cleanup = reopened;
                    } catch (SQLException e) {
                        checks.add(new Check("cleanup-connection", Outcome.FAIL, "could not reconnect for cleanup: " + describe(e)));
                    }
                }
                try {
                    if (restoreAttempted) {
                        drop = dropIfOurs(cleanup, rehearsalDatabase, nonce, restoreCompleted, ownership);
                    }
                    if (backupOurs && !options.keepBackupFile()) {
                        String error = deleteBackupFile(cleanup, backupPath);
                        backupDeleted = error == null;
                        if (!backupDeleted) {
                            backupLeftAt = backupPath;
                            checks.add(new Check("backup-file-deleted", Outcome.FAIL, backupPath + " was NOT deleted ("
                                    + error + "). It holds the district's data (PII)"
                                    + (options.backupEncryptionCertificate() == null ? " unencrypted" : "")
                                    + "; delete it manually or secure it now"));
                        } else {
                            checks.add(new Check("backup-file-deleted", Outcome.PASS, backupPath + " deleted"));
                        }
                    } else if (backupOurs) {
                        backupLeftAt = backupPath;
                        checks.add(new Check("backup-file-kept", Outcome.WARN, backupPath + " kept by option; it holds the "
                                + "district's data (PII); delete or secure it per policy"));
                    } else if (backupLeftAt != null) {
                        checks.add(new Check("backup-file-deleted", Outcome.FAIL, backupLeftAt + " may still be on the "
                                + "server (a failed or partial backup, or a file not solely this run's); it can hold the "
                                + "district's data (PII): inspect it and delete it by hand"));
                    }
                } finally {
                    closeQuietly(reopened);
                }
            }
        } catch (SQLException e) {
            checks.add(new Check("server-connection", Outcome.FAIL, describe(e)));
        }

        boolean dropped = drop != null && drop.outcome() == DropOutcome.Kind.DROPPED;
        boolean leftInPlace = drop != null
                && (drop.outcome() == DropOutcome.Kind.NOT_OURS || drop.outcome() == DropOutcome.Kind.FAILED);
        String leftReason = leftInPlace ? drop.reason() : null;
        if (drop != null) {
            String detail = switch (drop.outcome()) {
                case DROPPED -> rehearsalDatabase + " dropped";
                case NOTHING_THERE -> "no database named " + rehearsalDatabase + " exists; nothing to drop";
                case NOT_OURS, FAILED -> rehearsalDatabase + " left in place: " + drop.reason();
            };
            boolean ok = drop.outcome() == DropOutcome.Kind.DROPPED || drop.outcome() == DropOutcome.Kind.NOTHING_THERE;
            checks.add(new Check("rehearsal-dropped", ok ? Outcome.PASS : Outcome.FAIL, detail));
        }

        Instant finished = Instant.now();
        boolean anyFail = checks.stream().anyMatch(c -> c.outcome() == Outcome.FAIL);
        boolean anyWarn = checks.stream().anyMatch(c -> c.outcome() == Outcome.WARN);
        Status status = anyFail ? Status.FAILED : anyWarn ? Status.PASSED_WITH_WARNINGS : Status.PASSED;
        return new DrRehearsalReport(districtDatabase, rehearsalDatabase, backupPath, backupDeleted, backupLeftAt,
                status, dropped, leftInPlace, leftReason, started, finished,
                finished.toEpochMilli() - started.toEpochMilli(), backupInfo, List.copyOf(files), List.copyOf(checks));
    }

    private static boolean usable(Connection c) {
        try {
            return !c.isClosed() && c.isValid(5);
        } catch (SQLException e) {
            return false;
        }
    }

    private static void closeQuietly(Connection c) {
        if (c != null) {
            try {
                c.close();
            } catch (SQLException ignored) {
                // nothing useful to do; the report already says what cleanup achieved
            }
        }
    }

    private String encryptionClause() {
        String cert = options.backupEncryptionCertificate();
        return cert == null ? "" : "ENCRYPTION (ALGORITHM = AES_256, SERVER CERTIFICATE = [" + cert + "]), ";
    }

    /** COPY_ONLY must leave the differential base alone; if it moved, say whether another backup moved it. */
    private Check chainCheck(Connection server, String db, String lsnBefore, String lsnAfter, long lastSetBefore)
            throws SQLException {
        if (Objects.equals(lsnBefore, lsnAfter)) {
            return new Check("backup-chain-untouched", Outcome.PASS, "differential_base_lsn " + lsnBefore + " -> " + lsnAfter);
        }
        try (PreparedStatement ps = server.prepareStatement(
                "SELECT TOP (1) backup_set_id, CONVERT(NVARCHAR(30), backup_finish_date, 126) FROM msdb.dbo.backupset "
                        + "WHERE database_name = ? AND type = 'D' AND is_copy_only = 0 AND backup_set_id > ? "
                        + "ORDER BY backup_set_id DESC")) {
            ps.setString(1, db);
            ps.setLong(2, lastSetBefore);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new Check("backup-chain-untouched", Outcome.WARN, "differential_base_lsn " + lsnBefore + " -> "
                            + lsnAfter + ": base moved by another backup (non-COPY_ONLY full backup set " + rs.getLong(1)
                            + " finished " + rs.getString(2) + " during the rehearsal), not by this COPY_ONLY backup");
                }
            }
        }
        return new Check("backup-chain-untouched", Outcome.FAIL, "differential_base_lsn " + lsnBefore + " -> " + lsnAfter
                + " and msdb shows no other full backup that would explain it");
    }

    private Check encryptionCheck(Connection server, String db, String backupPath) throws SQLException {
        try (PreparedStatement ps = server.prepareStatement(
                "SELECT TOP (1) bs.key_algorithm, bs.encryptor_type FROM msdb.dbo.backupset bs "
                        + "JOIN msdb.dbo.backupmediafamily mf ON mf.media_set_id = bs.media_set_id "
                        + "WHERE bs.database_name = ? AND mf.physical_device_name = ? ORDER BY bs.backup_set_id DESC")) {
            ps.setString(1, db);
            ps.setString(2, backupPath);
            try (ResultSet rs = ps.executeQuery()) {
                String algorithm = rs.next() ? rs.getString(1) : null;
                String encryptor = algorithm == null ? null : rs.getString(2);
                boolean ok = "aes_256".equalsIgnoreCase(algorithm) && "CERTIFICATE".equalsIgnoreCase(encryptor);
                return new Check("backup-encrypted", ok ? Outcome.PASS : Outcome.FAIL, "msdb key_algorithm=" + algorithm
                        + " encryptor_type=" + encryptor + " certificate=" + options.backupEncryptionCertificate());
            }
        }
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

    private void restore(Connection server, String rehearsal, String nonce, String backupPath, List<String[]> fileList,
            ServerPaths paths) throws SQLException {
        requireRehearsalName(rehearsal);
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
            String target = join(dir, rehearsal + "_" + nonce + "_" + (ordinal++) + ext);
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
                "SELECT TOP (1) bs.is_copy_only, bs.has_backup_checksums, bs.backup_size, bs.compressed_backup_size, "
                        + "bs.position, bs.key_algorithm "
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
                        size, compressed, false, rs.getInt(5), rs.getString(6) != null);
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
        String file = db + "_rehearsal_" + STAMP.format(Instant.now()) + "_" + hex(8) + ".bak";
        String path = join(paths.backupDir(), file);
        requireSafePath(path);
        return path;
    }

    private record Ownership(int databaseId, String createDate) {}

    private record DropOutcome(Kind outcome, String reason) {
        enum Kind { DROPPED, NOTHING_THERE, NOT_OURS, FAILED }
    }

    /**
     * Straight after a successful restore: the restored database's id and create date, read only if every
     * one of its files carries this run's nonce. Throws if the database is not provably the one just restored.
     */
    private Ownership recordOwnership(Connection server, String db, String nonce) throws SQLException {
        try (PreparedStatement ps = server.prepareStatement("/* hydrogen-dr:ownership */ "
                + "SELECT d.database_id, CONVERT(NVARCHAR(30), d.create_date, 126) FROM sys.databases d "
                + "WHERE d.name = ? AND EXISTS (SELECT 1 FROM sys.master_files f WHERE f.database_id = d.database_id) "
                + "AND NOT EXISTS (SELECT 1 FROM sys.master_files f WHERE f.database_id = d.database_id "
                + "AND f.physical_name NOT LIKE ?)")) {
            ps.setString(1, db);
            ps.setString(2, "%" + nonce + "%");
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("The restored " + db + " is not the database this run restored");
                }
                return new Ownership(rs.getInt(1), rs.getString(2));
            }
        }
    }

    /**
     * Never throws: a failed drop is reported, not allowed to mask the real result. Drops {@code db} only if,
     * at the moment of the drop (one batch: check, SINGLE_USER, DROP), every file of it carries this run's
     * nonce, it is RESTORING or this run's restore completed, and a recorded ownership still matches.
     */
    private DropOutcome dropIfOurs(Connection server, String db, String nonce, boolean restoreCompleted,
            Ownership ownership) {
        try {
            requireRehearsalName(db);
            String q = quote(db);
            String batch = "DECLARE @name SYSNAME = ?, @files NVARCHAR(100) = ?, @completed BIT = ?, "
                    + "@expectedId INT = ?, @expectedCreated NVARCHAR(30) = ?; "
                    + "DECLARE @id INT = DB_ID(@name), @state NVARCHAR(60), @created NVARCHAR(30); "
                    + "SELECT @state = state_desc, @created = CONVERT(NVARCHAR(30), create_date, 126) "
                    + "FROM sys.databases WHERE database_id = @id; "
                    + "IF @id IS NULL SELECT N'NOTHING_THERE', N'' "
                    + "ELSE IF @expectedId IS NOT NULL AND (@id <> @expectedId OR @created <> @expectedCreated) "
                    + "  SELECT N'NOT_OURS', N'not created by this run: database_id/create_date differ from those recorded after the restore' "
                    + "ELSE IF NOT EXISTS (SELECT 1 FROM sys.master_files WHERE database_id = @id) "
                    + "  OR EXISTS (SELECT 1 FROM sys.master_files WHERE database_id = @id AND physical_name NOT LIKE @files) "
                    + "  SELECT N'NOT_OURS', N'not created by this run: its files do not carry this run''s nonce' "
                    + "ELSE IF @completed = 0 AND @state <> N'RESTORING' "
                    + "  SELECT N'NOT_OURS', N'not created by this run: the restore failed yet the database is ' + @state "
                    + "ELSE BEGIN "
                    + "  IF @state = N'ONLINE' ALTER DATABASE " + q + " SET SINGLE_USER WITH ROLLBACK IMMEDIATE; "
                    + "  DROP DATABASE " + q + "; "
                    + "  SELECT N'DROPPED', N''; "
                    + "END";
            String kind;
            String reason;
            try (PreparedStatement ps = server.prepareStatement(batch)) {
                ps.setQueryTimeout(options.commandTimeoutSeconds());
                ps.setString(1, db);
                ps.setString(2, "%" + nonce + "%");
                ps.setBoolean(3, restoreCompleted);
                if (ownership == null) {
                    ps.setNull(4, java.sql.Types.INTEGER);
                    ps.setNull(5, java.sql.Types.NVARCHAR);
                } else {
                    ps.setInt(4, ownership.databaseId());
                    ps.setString(5, ownership.createDate());
                }
                try (ResultSet rs = firstResultSet(ps)) {
                    rs.next();
                    kind = rs.getString(1);
                    reason = rs.getString(2);
                }
            }
            DropOutcome.Kind outcome = DropOutcome.Kind.valueOf(kind);
            if (outcome == DropOutcome.Kind.DROPPED && databaseExists(server, db)) {
                return new DropOutcome(DropOutcome.Kind.FAILED, "DROP DATABASE ran but the database still exists; drop it manually");
            }
            return new DropOutcome(outcome, reason == null || reason.isEmpty() ? null : reason);
        } catch (SQLException | RuntimeException e) {
            return new DropOutcome(DropOutcome.Kind.FAILED, "the drop failed (" + describe(e) + "); drop it manually");
        }
    }

    /** Deletes this run's .bak on the server and confirms it is gone. @return null on success, else why not. */
    private String deleteBackupFile(Connection server, String path) {
        try {
            execute(server, "EXEC master.sys.xp_delete_files ?", path);
        } catch (SQLException e) {
            return "sys.xp_delete_files is unavailable or not permitted: " + describe(e);
        }
        try {
            return fileExists(server, path) ? "sys.xp_delete_files ran but the file is still there" : null;
        } catch (SQLException e) {
            return "could not confirm the deletion: " + describe(e);
        }
    }

    private boolean fileExists(Connection server, String path) throws SQLException {
        try (PreparedStatement ps = server.prepareStatement("SELECT file_exists FROM sys.dm_os_file_exists(?)")) {
            ps.setString(1, path);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    /** Skips update counts (ALTER/DROP inside a batch) to the first result set. */
    private static ResultSet firstResultSet(PreparedStatement ps) throws SQLException {
        boolean isResultSet = ps.execute();
        while (!isResultSet) {
            if (ps.getUpdateCount() == -1) {
                throw new SQLException("The statement returned no result set");
            }
            isResultSet = ps.getMoreResults();
        }
        return ps.getResultSet();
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
            throw new IllegalArgumentException(label + " must match ^[a-z0-9_]{1,64}\\z and not be a system database");
        }
    }

    private static void requireRehearsalName(String name) {
        if (!isAllowedRehearsalName(name)) {
            throw new IllegalArgumentException("rehearsalDatabase must match ^rh_[0-9a-f]{8}_[a-z0-9_]{1,52}\\z; "
                    + "a tenant database name is never a valid rehearsal target");
        }
    }

    private void requireSafePath(String path) {
        checkServerPath(path, options.allowUncPaths());
    }

    /**
     * Allow-list for directories and files on the SQL Server host: absolute ({@code X:\\} or {@code /}), letters,
     * digits, {@code _ : \\ / . -} and space only; {@code :} only as a drive letter's; no {@code .} or {@code ..}
     * segment and no segment ending in a dot or space (Windows silently strips those); nothing under
     * {@code <drive>:\\Windows}; no UNC ({@code \\\\host\\share}) unless explicitly allowed.
     */
    static void checkServerPath(String path, boolean allowUnc) {
        if (path == null || !SAFE_PATH_CHARS.matcher(path).matches()) {
            throw unsafe(path, "only letters, digits, _ : \\ / . - and space, at most 240 characters");
        }
        boolean unc = path.startsWith("\\\\") || path.startsWith("//");
        if (unc && !allowUnc) {
            throw unsafe(path, "UNC paths are refused unless allowUncPaths is set");
        }
        int colon = path.indexOf(':');
        boolean drive = path.length() >= 3 && Character.isLetter(path.charAt(0)) && path.charAt(0) < 128
                && path.charAt(1) == ':' && (path.charAt(2) == '\\' || path.charAt(2) == '/');
        if (colon >= 0 && (!drive || path.indexOf(':', 2) >= 0)) {
            throw unsafe(path, "':' is allowed only after a drive letter, as in D:\\");
        }
        if (!drive && !unc && !path.startsWith("/")) {
            throw unsafe(path, "the path must be absolute");
        }
        for (String segment : path.substring(drive ? 3 : 0).split("[\\\\/]")) {
            if (segment.isEmpty()) {
                continue;
            }
            if (segment.chars().allMatch(ch -> ch == '.') || segment.endsWith(".") || segment.endsWith(" ")) {
                throw unsafe(path, "no '.' or '..' segments and no segment ending in '.' or space");
            }
        }
        String normalized = path.replace('/', '\\').toLowerCase(java.util.Locale.ROOT);
        if (drive && WINDOWS_DIR.matcher(normalized).matches()) {
            throw unsafe(path, "nothing under the Windows directory");
        }
    }

    private static IllegalArgumentException unsafe(String path, String rule) {
        String shown = path == null ? "null" : path.replaceAll("[^\\x20-\\x7e]", "?");
        return new IllegalArgumentException("Unsafe server path " + shown + ": " + rule);
    }

    private static String join(String dir, String file) {
        boolean windows = dir.indexOf('\\') >= 0 || (dir.length() > 1 && dir.charAt(1) == ':');
        char sep = windows ? '\\' : '/';
        return dir.endsWith("/") || dir.endsWith("\\") ? dir + file : dir + sep + file;
    }

    private static String hex(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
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
