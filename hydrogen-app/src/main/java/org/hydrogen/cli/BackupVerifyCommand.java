package org.hydrogen.cli;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.cli.DbaConnectionFactory.ConnectionConfig;
import org.hydrogen.cli.DbaConnectionFactory.ConnectionSupplier;
import org.hydrogen.cli.DbaConnectionFactory.TargetConnectionOpener;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Online DBA command {@code backup-verify}: audits {@code V059}/{@code V063}
 * {@code dbo.district_backup_policies} and {@code dbo.district_backup_runs} (AES-256 encryption,
 * RPO/RTO compliance, rehearsal age, offsite SHA-256), supports {@code --manifest <file>} SHA-256
 * verification, and optionally delegates live isolated {@code .bak} restore rehearsals to
 * {@code org.hydrogen.dr.sqlserver.DistrictBackupRehearsalService} via {@code --rehearse}.
 *
 * <p>Emits zero student PII and zero credentials.
 */
public final class BackupVerifyCommand {

    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-fA-F]{64}$");
    private static final Pattern SHA256SUM_LINE = Pattern.compile("^([0-9a-fA-F]{64})\\s+\\*?(.+)$");
    private static final HexFormat HEX = HexFormat.of();

    private final TargetConnectionOpener opener;
    private final RehearsalRunner rehearsalRunner;
    private final Clock clock;

    /** Injectable seam for live isolated {@code .bak} restore rehearsal execution. */
    @FunctionalInterface
    public interface RehearsalRunner {
        RehearsalSummary run(
                ConnectionConfig config,
                String databaseName,
                String backupDirectory,
                String encryptionCertificate) throws Exception;
    }

    public record CheckItem(String name, boolean passed, String detail) {}

    public record ManifestEntryResult(
            String file,
            String expectedSha256,
            String actualSha256,
            boolean matched,
            String detail) {}

    public record RehearsalSummary(
            String districtDatabase,
            String rehearsalDatabase,
            String status,
            boolean passed,
            long durationMillis,
            boolean backupFileDeleted,
            boolean rehearsalDatabaseDropped,
            List<String> failedChecks) {}

    public record BackupVerifyReport(
            String command,
            String status,
            String database,
            String checkedAt,
            int passedCount,
            int failedCount,
            List<CheckItem> checks,
            List<ManifestEntryResult> manifestEntries,
            RehearsalSummary rehearsal) {

        public boolean healthy() {
            return failedCount == 0;
        }
    }

    public BackupVerifyCommand() {
        this(DbaConnectionFactory.defaultOpener(), null, Clock.systemUTC());
    }

    public BackupVerifyCommand(ConnectionSupplier supplier) {
        this(DbaConnectionFactory.fromSupplier(supplier), null, Clock.systemUTC());
    }

    public BackupVerifyCommand(DataSource dataSource) {
        this(DbaConnectionFactory.fromDataSource(dataSource), null, Clock.systemUTC());
    }

    public BackupVerifyCommand(TargetConnectionOpener opener, RehearsalRunner rehearsalRunner, Clock clock) {
        this.opener = Objects.requireNonNull(opener, "opener");
        this.rehearsalRunner = rehearsalRunner != null ? rehearsalRunner : this::runDistrictBackupRehearsal;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public int run(String[] args, PrintStream out, PrintStream err, Function<String, String> env) {
        try {
            DbaCliArgs parsed = DbaCliArgs.parse(
                    args,
                    1,
                    Set.of("json", "rehearse"),
                    Set.of("url", "user", "password-env", "manifest", "rehearsal-cert", "rehearsal-dir"),
                    Set.of());
            if (parsed.help()) {
                printUsage(out);
                return DbaCliArgs.EXIT_OK;
            }

            String manifestOpt = parsed.optional("manifest");
            boolean rehearse = parsed.hasFlag("rehearse");
            String rehearsalCert = parsed.optional("rehearsal-cert");
            String rehearsalDir = parsed.optional("rehearsal-dir");

            ConnectionConfig config = DbaConnectionFactory.resolveOptionalPrimary(parsed, env);
            if (config == null && manifestOpt == null) {
                throw new DbaCliArgs.UsageException(
                        "Specify --url <jdbc-url> (or HYDROGEN_SQL_URL) and/or --manifest <path>.");
            }
            if (rehearse && config == null) {
                throw new DbaCliArgs.UsageException(
                        "--rehearse requires a SQL Server connection via --url or HYDROGEN_SQL_URL.");
            }

            List<CheckItem> checks = new ArrayList<>();
            List<ManifestEntryResult> manifestEntries = new ArrayList<>();
            RehearsalSummary rehearsalSummary = null;
            String databaseName = null;

            if (config != null) {
                try (Connection connection = opener.open(config, null)) {
                    databaseName = auditDatabase(connection, checks);
                } catch (SQLException ex) {
                    err.println("Connection error: " + DbaCliArgs.safeErrorMessage(ex));
                    return DbaCliArgs.EXIT_USAGE_OR_CONNECTION;
                }
            }

            if (manifestOpt != null) {
                verifyManifest(Path.of(manifestOpt), manifestEntries, checks);
            }

            if (rehearse) {
                if (databaseName == null || databaseName.isBlank()) {
                    databaseName = DbaConnectionFactory.extractDatabaseName(config.jdbcUrl());
                }
                if (databaseName == null || databaseName.isBlank()) {
                    throw new DbaCliArgs.UsageException(
                            "Could not determine target district database name for --rehearse.");
                }
                try {
                    rehearsalSummary = rehearsalRunner.run(config, databaseName, rehearsalDir, rehearsalCert);
                    checks.add(new CheckItem(
                            "live_dr_rehearsal",
                            rehearsalSummary.passed(),
                            rehearsalSummary.passed()
                                    ? "Isolated .bak restore rehearsal " + rehearsalSummary.status()
                                            + " for " + rehearsalSummary.districtDatabase()
                                            + " (" + rehearsalSummary.rehearsalDatabase()
                                            + ") in " + rehearsalSummary.durationMillis() + " ms"
                                    : "Isolated .bak restore rehearsal FAILED: "
                                            + String.join("; ", rehearsalSummary.failedChecks())));
                } catch (Exception ex) {
                    checks.add(new CheckItem(
                            "live_dr_rehearsal",
                            false,
                            "Rehearsal execution error: " + DbaCliArgs.safeErrorMessage(ex)));
                }
            }

            int passed = (int) checks.stream().filter(CheckItem::passed).count();
            int failed = checks.size() - passed;
            BackupVerifyReport report = new BackupVerifyReport(
                    HydrogenCliRunner.BACKUP_VERIFY,
                    failed == 0 ? "COMPLIANT" : "NON_COMPLIANT",
                    databaseName,
                    clock.instant().toString(),
                    passed,
                    failed,
                    List.copyOf(checks),
                    List.copyOf(manifestEntries),
                    rehearsalSummary);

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

    private String auditDatabase(Connection conn, List<CheckItem> checks) throws SQLException {
        String dbName = null;
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT DB_NAME()")) {
            if (rs.next()) {
                dbName = rs.getString(1);
            }
        }

        if (!tableExists(conn, "district_backup_policies") || !tableExists(conn, "district_backup_runs")) {
            checks.add(new CheckItem(
                    "backup_schema_present",
                    false,
                    "Missing V059/V063 tables dbo.district_backup_policies or dbo.district_backup_runs"));
            return dbName;
        }

        PolicyRow policy = readPolicy(conn);
        if (policy == null) {
            checks.add(new CheckItem(
                    "backup_policy_present",
                    false,
                    "Singleton row id=1 missing from dbo.district_backup_policies"));
            return dbName;
        }

        checks.add(new CheckItem(
                "backup_policy_enabled",
                policy.enabled(),
                policy.enabled()
                        ? "Backup policy enabled (rpo=" + policy.rpoTargetMinutes()
                                + "m, rto=" + policy.rtoTargetMinutes()
                                + "m, rehearsal_cadence=" + policy.rehearsalCadenceDays() + "d)"
                        : "Backup policy is disabled in dbo.district_backup_policies"));

        RunRow latestBackup = readLatestSucceededBackup(conn);
        RunRow latestRehearsal = readLatestRehearsal(conn);
        Instant now = clock.instant();

        // 1. AES-256 encryption compliance
        boolean certConfigured = policy.encryptionCertificate() != null && !policy.encryptionCertificate().isBlank();
        boolean latestBackupEncrypted = latestBackup != null && latestBackup.encrypted();
        boolean encryptionOk = policy.requireEncryption() && certConfigured && latestBackupEncrypted;
        checks.add(new CheckItem(
                "aes256_encryption",
                encryptionOk,
                encryptionOk
                        ? "AES-256 encryption enforced (certificate=" + policy.encryptionCertificate()
                                + ", latest backup run id=" + latestBackup.id() + " encrypted=true)"
                        : "Encryption non-compliant (require_encryption=" + policy.requireEncryption()
                                + ", certificate_configured=" + certConfigured
                                + ", latest_succeeded_backup_encrypted=" + latestBackupEncrypted + ")"));

        // 2. RPO compliance
        Instant effectiveBackupTime = policy.lastBackupAt() != null
                ? policy.lastBackupAt()
                : (latestBackup != null ? latestBackup.finishedAt() : null);
        Long minutesSinceBackup = effectiveBackupTime == null
                ? null
                : Math.max(0L, Duration.between(effectiveBackupTime, now).toMinutes());
        boolean statusSucceeded = "succeeded".equalsIgnoreCase(policy.lastBackupStatus());
        boolean runRpoNotFalse = latestBackup == null || !Boolean.FALSE.equals(latestBackup.rpoCompliant());
        boolean rpoOk = statusSucceeded
                && minutesSinceBackup != null
                && minutesSinceBackup <= policy.rpoTargetMinutes()
                && runRpoNotFalse;
        checks.add(new CheckItem(
                "rpo_compliance",
                rpoOk,
                rpoOk
                        ? "Last succeeded backup " + minutesSinceBackup + "m ago (target <= "
                                + policy.rpoTargetMinutes() + "m)"
                        : "RPO violation (last_backup_status=" + policy.lastBackupStatus()
                                + ", minutes_since_backup=" + minutesSinceBackup
                                + ", target=" + policy.rpoTargetMinutes() + "m)"));

        // 3. Rehearsal age & RTO compliance
        Instant effectiveRehearsalTime = policy.lastRehearsalAt() != null
                ? policy.lastRehearsalAt()
                : (latestRehearsal != null ? latestRehearsal.finishedAt() : null);
        Long daysSinceRehearsal = effectiveRehearsalTime == null
                ? null
                : Math.max(0L, Duration.between(effectiveRehearsalTime, now).toDays());
        boolean rehearsalPassed = "passed".equalsIgnoreCase(policy.lastRehearsalStatus());
        long rtoLimitMs = (long) policy.rtoTargetMinutes() * 60_000L;
        boolean rtoOk = latestRehearsal == null
                || (!Boolean.FALSE.equals(latestRehearsal.rtoCompliant())
                        && (latestRehearsal.durationMs() == null || latestRehearsal.durationMs() <= rtoLimitMs));
        boolean rehearsalOk = rehearsalPassed
                && daysSinceRehearsal != null
                && daysSinceRehearsal <= policy.rehearsalCadenceDays()
                && rtoOk;
        checks.add(new CheckItem(
                "rto_and_rehearsal_compliance",
                rehearsalOk,
                rehearsalOk
                        ? "Last DR rehearsal passed " + daysSinceRehearsal + "d ago (cadence <= "
                                + policy.rehearsalCadenceDays() + "d, RTO <= " + policy.rtoTargetMinutes() + "m)"
                        : "Rehearsal/RTO non-compliant (last_rehearsal_status=" + policy.lastRehearsalStatus()
                                + ", days_since_rehearsal=" + daysSinceRehearsal
                                + ", cadence=" + policy.rehearsalCadenceDays()
                                + "d, rto_ok=" + rtoOk + ")"));

        // 4. Offsite SHA-256 verification
        boolean offsiteConfigured = policy.offsiteTargetUri() != null && !policy.offsiteTargetUri().isBlank();
        if (offsiteConfigured) {
            boolean hasValidOffsiteSha = latestBackup != null
                    && latestBackup.offsiteManifestSha256() != null
                    && SHA256_HEX.matcher(latestBackup.offsiteManifestSha256()).matches()
                    && latestBackup.offsiteSyncedAt() != null;
            checks.add(new CheckItem(
                    "offsite_sha256",
                    hasValidOffsiteSha,
                    hasValidOffsiteSha
                            ? "Offsite manifest SHA-256 recorded (" + latestBackup.offsiteManifestSha256().substring(0, 12)
                                    + "..., immutable_lock=" + policy.offsiteImmutableLock() + ")"
                            : "Offsite target configured but latest succeeded backup lacks offsite_manifest_sha256 or offsite_synced_at"));
        } else {
            boolean hasLocalSha = latestBackup != null
                    && latestBackup.sha256Hex() != null
                    && SHA256_HEX.matcher(latestBackup.sha256Hex()).matches();
            checks.add(new CheckItem(
                    "offsite_sha256",
                    hasLocalSha,
                    hasLocalSha
                            ? "No offsite URI configured; local backup SHA-256 recorded ("
                                    + latestBackup.sha256Hex().substring(0, 12) + "...)"
                            : "No offsite target configured and latest backup lacks a valid 64-hex SHA-256 digest"));
        }

        return dbName;
    }

    private void verifyManifest(
            Path manifestPath,
            List<ManifestEntryResult> results,
            List<CheckItem> checks) {
        if (!Files.isRegularFile(manifestPath)) {
            throw new DbaCliArgs.UsageException("Manifest file does not exist: " + manifestPath);
        }
        String raw;
        try {
            raw = Files.readString(manifestPath, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new DbaCliArgs.UsageException("Cannot read manifest file '" + manifestPath + "': " + ex.getMessage());
        }

        List<ManifestSpec> specs = parseManifest(raw, manifestPath);
        if (specs.isEmpty()) {
            throw new DbaCliArgs.UsageException("Manifest file '" + manifestPath + "' contains no verifiable entries.");
        }

        Path baseDir = manifestPath.toAbsolutePath().getParent();
        int matchedCount = 0;
        for (ManifestSpec spec : specs) {
            Path targetPath = Path.of(spec.file());
            if (!targetPath.isAbsolute() && baseDir != null) {
                targetPath = baseDir.resolve(targetPath).normalize();
            }
            if (!Files.isRegularFile(targetPath)) {
                results.add(new ManifestEntryResult(
                        spec.file(), spec.expectedSha256(), null, false, "Backup artifact not found: " + targetPath));
                continue;
            }
            try {
                String actual = sha256File(targetPath);
                boolean matched = MessageDigest.isEqual(
                        actual.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII),
                        spec.expectedSha256().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
                if (matched) {
                    matchedCount++;
                }
                results.add(new ManifestEntryResult(
                        spec.file(),
                        spec.expectedSha256().toLowerCase(Locale.ROOT),
                        actual,
                        matched,
                        matched ? "SHA-256 verified" : "SHA-256 mismatch"));
            } catch (IOException ex) {
                results.add(new ManifestEntryResult(
                        spec.file(), spec.expectedSha256(), null, false, "Read error: " + ex.getMessage()));
            }
        }

        boolean allMatched = matchedCount == specs.size();
        checks.add(new CheckItem(
                "manifest_sha256",
                allMatched,
                allMatched
                        ? "Verified " + matchedCount + "/" + specs.size() + " backup artifact SHA-256 digest(s)"
                        : "Manifest SHA-256 verification failed (" + matchedCount + "/" + specs.size() + " matched)"));
    }

    private record ManifestSpec(String file, String expectedSha256) {}

    private static List<ManifestSpec> parseManifest(String raw, Path manifestPath) {
        String trimmed = raw.strip();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return parseJsonManifest(trimmed, manifestPath);
        }
        List<ManifestSpec> specs = new ArrayList<>();
        for (String line : raw.lines().toList()) {
            String stripped = line.strip();
            if (stripped.isEmpty() || stripped.startsWith("#")) {
                continue;
            }
            Matcher m = SHA256SUM_LINE.matcher(stripped);
            if (!m.matches()) {
                throw new DbaCliArgs.UsageException(
                        "Malformed sha256sum line in manifest '" + manifestPath + "': " + stripped);
            }
            specs.add(new ManifestSpec(m.group(2).strip(), m.group(1).toLowerCase(Locale.ROOT)));
        }
        return specs;
    }

    private static List<ManifestSpec> parseJsonManifest(String rawJson, Path manifestPath) {
        try {
            JsonNode root = DbaCliArgs.JSON.readTree(rawJson);
            List<ManifestSpec> specs = new ArrayList<>();
            if (root.isArray()) {
                for (JsonNode entry : root) {
                    specs.add(extractJsonManifestEntry(entry, manifestPath));
                }
            } else if (root.has("entries") && root.get("entries").isArray()) {
                for (JsonNode entry : root.get("entries")) {
                    specs.add(extractJsonManifestEntry(entry, manifestPath));
                }
            } else if (root.isObject()) {
                specs.add(extractJsonManifestEntry(root, manifestPath));
            } else {
                throw new DbaCliArgs.UsageException("Unsupported JSON manifest structure in '" + manifestPath + "'.");
            }
            return specs;
        } catch (JacksonException ex) {
            throw new DbaCliArgs.UsageException("Invalid JSON manifest '" + manifestPath + "': " + ex.getMessage());
        }
    }

    private static ManifestSpec extractJsonManifestEntry(JsonNode node, Path manifestPath) {
        String file = firstText(node, "file", "backupFile", "backupPath", "path");
        String sha = firstText(node, "sha256", "sha256Hex", "expectedSha256", "digest");
        if (file == null || file.isBlank() || sha == null || !SHA256_HEX.matcher(sha.strip()).matches()) {
            throw new DbaCliArgs.UsageException(
                    "Manifest entry in '" + manifestPath + "' requires a file path and 64-hex SHA-256 digest.");
        }
        return new ManifestSpec(file.strip(), sha.strip().toLowerCase(Locale.ROOT));
    }

    private static String firstText(JsonNode node, String... fieldNames) {
        for (String name : fieldNames) {
            if (node.hasNonNull(name)) {
                JsonNode child = node.get(name);
                if (child.isString()) {
                    return child.asString();
                }
            }
        }
        return null;
    }

    private static String sha256File(Path path) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            try (InputStream in = Files.newInputStream(path)) {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    md.update(buffer, 0, read);
                }
            }
            return HEX.formatHex(md.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    /**
     * Bridges at runtime to {@code org.hydrogen.dr.sqlserver.DistrictBackupRehearsalService} on the
     * {@code hydrogen-app} runtime classpath without adding a compile-time build dependency.
     */
    private RehearsalSummary runDistrictBackupRehearsal(
            ConnectionConfig config,
            String databaseName,
            String backupDirectory,
            String encryptionCertificate) throws Exception {
        ClassLoader cl = BackupVerifyCommand.class.getClassLoader();
        Class<?> cfInterface = Class.forName("org.hydrogen.dr.sqlserver.ConnectionFactory", true, cl);
        Class<?> optionsClass = Class.forName("org.hydrogen.dr.sqlserver.RehearsalOptions", true, cl);
        Class<?> serviceClass = Class.forName("org.hydrogen.dr.sqlserver.DistrictBackupRehearsalService", true, cl);

        Object cfProxy = Proxy.newProxyInstance(
                cl,
                new Class<?>[] {cfInterface},
                (proxy, method, methodArgs) -> {
                    if ("open".equals(method.getName()) && methodArgs != null && methodArgs.length == 1) {
                        String db = (String) methodArgs[0];
                        return opener.open(config, db == null ? "" : db);
                    }
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (method.getName()) {
                            case "toString" -> "DbaRehearsalConnectionFactory";
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == methodArgs[0];
                            default -> null;
                        };
                    }
                    throw new UnsupportedOperationException("Unexpected ConnectionFactory method: " + method.getName());
                });

        Object options = optionsClass.getMethod("defaults").invoke(null);
        if (backupDirectory != null && !backupDirectory.isBlank()) {
            options = optionsClass.getMethod("withBackupDirectory", String.class).invoke(options, backupDirectory);
        }
        if (encryptionCertificate != null && !encryptionCertificate.isBlank()) {
            options = optionsClass.getMethod("withBackupEncryptionCertificate", String.class)
                    .invoke(options, encryptionCertificate);
        }

        Object service = serviceClass.getConstructor(cfInterface, optionsClass).newInstance(cfProxy, options);
        Object report;
        try {
            report = serviceClass.getMethod("rehearse", String.class).invoke(service, databaseName);
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            throw new IllegalStateException("Rehearsal invocation failed", cause);
        }

        Class<?> reportClass = report.getClass();
        String districtDb = (String) reportClass.getMethod("districtDatabase").invoke(report);
        String rehearsalDb = (String) reportClass.getMethod("rehearsalDatabase").invoke(report);
        String status = reportClass.getMethod("status").invoke(report).toString();
        boolean passed = (Boolean) reportClass.getMethod("passed").invoke(report);
        long durationMs = (Long) reportClass.getMethod("durationMillis").invoke(report);
        boolean backupDeleted = (Boolean) reportClass.getMethod("backupFileDeleted").invoke(report);
        boolean dropped = (Boolean) reportClass.getMethod("rehearsalDatabaseDropped").invoke(report);

        List<String> failedChecks = new ArrayList<>();
        List<?> rawChecks = (List<?>) reportClass.getMethod("checks").invoke(report);
        for (Object check : rawChecks) {
            Method outcomeMethod = check.getClass().getMethod("outcome");
            if ("FAIL".equals(outcomeMethod.invoke(check).toString())) {
                String name = check.getClass().getMethod("name").invoke(check).toString();
                String detail = check.getClass().getMethod("detail").invoke(check).toString();
                failedChecks.add(name + ": " + detail);
            }
        }
        return new RehearsalSummary(
                districtDb, rehearsalDb, status, passed, durationMs, backupDeleted, dropped, List.copyOf(failedChecks));
    }

    private record PolicyRow(
            boolean enabled,
            int retentionDays,
            int rehearsalCadenceDays,
            Instant lastBackupAt,
            String lastBackupStatus,
            Instant lastRehearsalAt,
            String lastRehearsalStatus,
            String encryptionCertificate,
            boolean requireEncryption,
            String offsiteTargetUri,
            boolean offsiteImmutableLock,
            int rpoTargetMinutes,
            int rtoTargetMinutes) {}

    private record RunRow(
            long id,
            String runKind,
            String status,
            String sha256Hex,
            Long durationMs,
            Instant finishedAt,
            boolean encrypted,
            String offsiteManifestSha256,
            Instant offsiteSyncedAt,
            Boolean rpoCompliant,
            Boolean rtoCompliant) {}

    private static boolean tableExists(Connection conn, String tableName) throws SQLException {
        String sql = "SELECT OBJECT_ID(N'dbo." + tableName + "', N'U')";
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() && rs.getObject(1) != null;
        }
    }

    private static PolicyRow readPolicy(Connection conn) throws SQLException {
        String sql = """
                SELECT enabled, retention_days, rehearsal_cadence_days,
                       last_backup_at, last_backup_status, last_rehearsal_at, last_rehearsal_status,
                       encryption_certificate, require_encryption, offsite_target_uri,
                       offsite_immutable_lock, rpo_target_minutes, rto_target_minutes
                FROM dbo.district_backup_policies
                WHERE id = 1
                """;
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            if (!rs.next()) {
                return null;
            }
            return new PolicyRow(
                    rs.getBoolean("enabled"),
                    rs.getInt("retention_days"),
                    rs.getInt("rehearsal_cadence_days"),
                    toInstant(rs.getTimestamp("last_backup_at")),
                    rs.getString("last_backup_status"),
                    toInstant(rs.getTimestamp("last_rehearsal_at")),
                    rs.getString("last_rehearsal_status"),
                    rs.getString("encryption_certificate"),
                    rs.getBoolean("require_encryption"),
                    rs.getString("offsite_target_uri"),
                    rs.getBoolean("offsite_immutable_lock"),
                    rs.getInt("rpo_target_minutes"),
                    rs.getInt("rto_target_minutes"));
        }
    }

    private static RunRow readLatestSucceededBackup(Connection conn) throws SQLException {
        String sql = """
                SELECT TOP (1) id, run_kind, status, sha256_hex, duration_ms, finished_at,
                       encrypted, offsite_manifest_sha256, offsite_synced_at, rpo_compliant, rto_compliant
                FROM dbo.district_backup_runs
                WHERE run_kind IN (N'full_backup', N'diff_backup', N'log_backup')
                  AND status = N'succeeded'
                ORDER BY COALESCE(finished_at, started_at) DESC, id DESC
                """;
        return readSingleRun(conn, sql);
    }

    private static RunRow readLatestRehearsal(Connection conn) throws SQLException {
        String sql = """
                SELECT TOP (1) id, run_kind, status, sha256_hex, duration_ms, finished_at,
                       encrypted, offsite_manifest_sha256, offsite_synced_at, rpo_compliant, rto_compliant
                FROM dbo.district_backup_runs
                WHERE run_kind = N'dr_rehearsal'
                ORDER BY COALESCE(finished_at, started_at) DESC, id DESC
                """;
        return readSingleRun(conn, sql);
    }

    private static RunRow readSingleRun(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            if (!rs.next()) {
                return null;
            }
            Object rawDuration = rs.getObject("duration_ms");
            Long durationMs = rawDuration == null ? null : ((Number) rawDuration).longValue();
            return new RunRow(
                    rs.getLong("id"),
                    rs.getString("run_kind"),
                    rs.getString("status"),
                    rs.getString("sha256_hex"),
                    durationMs,
                    toInstant(rs.getTimestamp("finished_at")),
                    rs.getBoolean("encrypted"),
                    rs.getString("offsite_manifest_sha256"),
                    toInstant(rs.getTimestamp("offsite_synced_at")),
                    toNullableBoolean(rs.getObject("rpo_compliant")),
                    toNullableBoolean(rs.getObject("rto_compliant")));
        }
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static Boolean toNullableBoolean(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.intValue() != 0;
        }
        return Boolean.parseBoolean(value.toString());
    }

    private static void renderText(BackupVerifyReport report, PrintStream out) {
        out.println("Backup Verify [" + report.status() + "]"
                + (report.database() != null ? " — database=" + report.database() : "")
                + " (passed " + report.passedCount() + "/" + report.checks().size() + ")");
        for (CheckItem check : report.checks()) {
            out.println("  [" + (check.passed() ? "PASS" : "FAIL") + "] " + check.name() + ": " + check.detail());
        }
        for (ManifestEntryResult entry : report.manifestEntries()) {
            out.println("  [MANIFEST " + (entry.matched() ? "OK" : "FAIL") + "] " + entry.file() + ": " + entry.detail());
        }
    }

    static void printUsage(PrintStream out) {
        out.println("""
                Usage: hydrogen-app backup-verify [--url <jdbc-url>] [--user <login>] [--password-env <ENV_VAR>]
                                                  [--manifest <file>] [--rehearse]
                                                  [--rehearsal-cert <cert>] [--rehearsal-dir <dir>] [--json]

                Audits V059/V063 dbo.district_backup_policies and dbo.district_backup_runs (AES-256 encryption,
                RPO/RTO compliance, rehearsal age, offsite SHA-256), verifies --manifest SHA-256 digests, and
                optionally runs a live isolated .bak restore rehearsal via DistrictBackupRehearsalService.

                Exit Codes:
                  0  Backup posture, manifest digests, and optional rehearsal are compliant
                  1  Compliance finding, RPO/RTO violation, SHA-256 mismatch, or failed rehearsal
                  2  CLI usage, credential policy, unreadable manifest, or connection error""");
    }
}
