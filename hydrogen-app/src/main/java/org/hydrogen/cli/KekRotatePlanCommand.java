package org.hydrogen.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.cli.DbaConnectionFactory.ConnectionConfig;
import org.hydrogen.cli.DbaConnectionFactory.ConnectionSupplier;
import org.hydrogen.cli.DbaConnectionFactory.TargetConnectionOpener;

/**
 * Online DBA command {@code kek-rotate-plan}: read-only dry-run planner for KEK rotation
 * ({@code kek-vN -> kek-v(N+1)}).
 *
 * <p>Validates {@code HYD-ANCHOR-2} split-custody escrow anchor format, inspects wrapped DEK /
 * envelope-encrypted record counts by {@code kek_version} when connected to SQL Server, verifies
 * multi-node retirement ordering, and emits a deterministic step-by-step rotation runbook without
 * mutating any keys or database rows. Zero key bytes or student PII are ever emitted.
 */
public final class KekRotatePlanCommand {

    static final String ANCHOR_MAGIC = "HYD-ANCHOR-2";
    private static final Pattern KEK_VERSION = Pattern.compile("^kek-v([1-9][0-9]{0,5})$");
    private static final Pattern ESCROW_ID = Pattern.compile("^[0-9a-f]{16}$");
    private static final Pattern SAFE_TABLE_NAME = Pattern.compile("^[A-Za-z0-9_]{1,128}$");
    private static final int COMMITMENT_BYTES = 32;

    private final TargetConnectionOpener opener;

    public KekRotatePlanCommand() {
        this(DbaConnectionFactory.defaultOpener());
    }

    public KekRotatePlanCommand(ConnectionSupplier supplier) {
        this(DbaConnectionFactory.fromSupplier(supplier));
    }

    public KekRotatePlanCommand(DataSource dataSource) {
        this(DbaConnectionFactory.fromDataSource(dataSource));
    }

    public KekRotatePlanCommand(TargetConnectionOpener opener) {
        this.opener = Objects.requireNonNull(opener, "opener");
    }

    public record AnchorStatus(boolean supplied, boolean valid, String escrowId, String detail) {}

    public record TableKekInventory(
            String tableName,
            long totalRecords,
            long needingRewrap,
            Map<String, Long> countsByKekVersion) {}

    public record RunbookStep(int step, String phase, String title, String instruction) {}

    public record KekRotatePlanReport(
            String command,
            String status,
            boolean dryRun,
            String database,
            String currentKekVersion,
            String targetKekVersion,
            int nodeCount,
            AnchorStatus anchor,
            long totalWrappedRecords,
            long recordsNeedingRewrap,
            List<String> versionsToRetire,
            List<TableKekInventory> tableInventory,
            List<String> findings,
            List<RunbookStep> runbook,
            String generatedAt) {

        public boolean ready() {
            return findings.isEmpty();
        }
    }

    public int run(String[] args, PrintStream out, PrintStream err, Function<String, String> env) {
        try {
            DbaCliArgs parsed = DbaCliArgs.parse(
                    args,
                    1,
                    Set.of("json"),
                    Set.of("target-kek-version", "current-kek-version", "anchor-file", "anchor",
                            "nodes", "url", "user", "password-env"),
                    Set.of());
            if (parsed.help()) {
                printUsage(out);
                return DbaCliArgs.EXIT_OK;
            }

            String targetVersion = parsed.require("target-kek-version");
            if (!isValidKekVersion(targetVersion)) {
                throw new DbaCliArgs.UsageException(
                        "Invalid --target-kek-version '" + targetVersion + "'; expected format kek-v1, kek-v2, ...");
            }

            String explicitCurrent = parsed.optional("current-kek-version");
            if (explicitCurrent != null && !explicitCurrent.isBlank() && !isValidKekVersion(explicitCurrent.strip())) {
                throw new DbaCliArgs.UsageException(
                        "Invalid --current-kek-version '" + explicitCurrent + "'; expected format kek-v1, kek-v2, ...");
            }

            int nodeCount = parsed.optionalInt("nodes", 2, 1, 64);

            String anchorFile = parsed.optional("anchor-file");
            String inlineAnchor = parsed.optional("anchor");
            if (anchorFile != null && inlineAnchor != null) {
                throw new DbaCliArgs.UsageException("Specify at most one of --anchor-file or --anchor.");
            }

            AnchorStatus anchorStatus;
            if (anchorFile != null) {
                Path path = Path.of(anchorFile);
                if (!Files.isRegularFile(path)) {
                    throw new DbaCliArgs.UsageException("Anchor file does not exist: " + path);
                }
                try {
                    String content = Files.readString(path, StandardCharsets.UTF_8);
                    anchorStatus = validateAnchor(content);
                } catch (IOException ex) {
                    throw new DbaCliArgs.UsageException("Cannot read anchor file '" + path + "': " + ex.getMessage());
                }
            } else if (inlineAnchor != null) {
                anchorStatus = validateAnchor(inlineAnchor);
            } else {
                anchorStatus = new AnchorStatus(
                        false, true, null, "No anchor supplied (supply --anchor-file to verify HYD-ANCHOR-2 format)");
            }

            ConnectionConfig config = DbaConnectionFactory.resolveOptionalPrimary(parsed, env);
            String database = null;
            List<TableKekInventory> inventory = List.of();
            if (config != null) {
                try (Connection conn = opener.open(config, null)) {
                    database = queryDatabaseName(conn);
                    inventory = scanKekInventory(conn, targetVersion);
                } catch (SQLException ex) {
                    err.println("Connection error: " + DbaCliArgs.safeErrorMessage(ex));
                    return DbaCliArgs.EXIT_USAGE_OR_CONNECTION;
                }
            }

            KekRotatePlanReport report = buildPlan(
                    database,
                    explicitCurrent == null || explicitCurrent.isBlank() ? null : explicitCurrent.strip(),
                    targetVersion,
                    nodeCount,
                    anchorStatus,
                    inventory);

            if (parsed.hasFlag("json")) {
                DbaCliArgs.writeJson(out, report);
            } else {
                renderText(report, out);
            }
            return report.ready() ? DbaCliArgs.EXIT_OK : DbaCliArgs.EXIT_FINDING;
        } catch (DbaCliArgs.UsageException usage) {
            err.println("Usage error: " + usage.getMessage());
            return DbaCliArgs.EXIT_USAGE_OR_CONNECTION;
        }
    }

    /** Validates an {@code HYD-ANCHOR-2:<16-hex>:<base64url-32-bytes>} escrow anchor without exposing commitment bytes. */
    public static AnchorStatus validateAnchor(String rawAnchor) {
        String trimmed = rawAnchor == null ? "" : rawAnchor.strip();
        String[] parts = trimmed.split(":", -1);
        if (parts.length != 3 || !ANCHOR_MAGIC.equals(parts[0])) {
            return new AnchorStatus(
                    true,
                    false,
                    null,
                    "Malformed escrow anchor: expected " + ANCHOR_MAGIC + ":<16-hex-escrow-id>:<base64url-commitment>");
        }
        String escrowId = parts[1];
        if (!ESCROW_ID.matcher(escrowId).matches()) {
            return new AnchorStatus(
                    true,
                    false,
                    null,
                    "Malformed escrow id: expected 16 lowercase hexadecimal characters");
        }
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(parts[2]);
            if (decoded.length != COMMITMENT_BYTES) {
                return new AnchorStatus(
                        true,
                        false,
                        escrowId,
                        "Malformed commitment length: expected " + COMMITMENT_BYTES + " bytes, got " + decoded.length);
            }
            return new AnchorStatus(
                    true,
                    true,
                    escrowId,
                    "Valid " + ANCHOR_MAGIC + " escrow anchor (escrowId=" + escrowId + ")");
        } catch (IllegalArgumentException badBase64) {
            return new AnchorStatus(
                    true,
                    false,
                    escrowId,
                    "Malformed base64url commitment in " + ANCHOR_MAGIC + " anchor");
        }
    }

    public static boolean isValidKekVersion(String version) {
        return version != null && KEK_VERSION.matcher(version).matches();
    }

    static int kekOrdinal(String version) {
        return Integer.parseInt(version.substring("kek-v".length()));
    }

    private static List<TableKekInventory> scanKekInventory(Connection conn, String targetVersion) throws SQLException {
        List<String> tables = new ArrayList<>();
        String catalogSql = """
                SELECT t.name
                FROM sys.tables AS t
                JOIN sys.schemas AS s ON s.schema_id = t.schema_id
                JOIN sys.columns AS c ON c.object_id = t.object_id
                WHERE s.name = N'dbo'
                  AND c.name = N'kek_version'
                ORDER BY t.name
                """;
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(catalogSql)) {
            while (rs.next()) {
                String tableName = rs.getString(1);
                if (tableName != null && SAFE_TABLE_NAME.matcher(tableName).matches()) {
                    tables.add(tableName);
                }
            }
        }

        List<TableKekInventory> inventory = new ArrayList<>();
        for (String table : tables) {
            Map<String, Long> counts = new TreeMap<>();
            long total = 0;
            long needingRewrap = 0;
            String aggSql = "SELECT kek_version, COUNT_BIG(*) AS cnt FROM dbo.[" + table
                    + "] WHERE kek_version IS NOT NULL GROUP BY kek_version ORDER BY kek_version";
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(aggSql)) {
                while (rs.next()) {
                    String ver = rs.getString(1);
                    long cnt = rs.getLong(2);
                    if (ver != null && cnt > 0) {
                        counts.put(ver, cnt);
                        total += cnt;
                        if (!targetVersion.equals(ver)) {
                            needingRewrap += cnt;
                        }
                    }
                }
            }
            inventory.add(new TableKekInventory(table, total, needingRewrap, Map.copyOf(counts)));
        }
        return List.copyOf(inventory);
    }

    private static KekRotatePlanReport buildPlan(
            String database,
            String explicitCurrent,
            String targetVersion,
            int nodeCount,
            AnchorStatus anchor,
            List<TableKekInventory> inventory) {
        List<String> findings = new ArrayList<>();
        if (anchor.supplied() && !anchor.valid()) {
            findings.add("Escrow anchor validation failed: " + anchor.detail());
        }

        long totalWrapped = 0;
        long needingRewrap = 0;
        Set<String> observedVersions = new LinkedHashSet<>();
        for (TableKekInventory item : inventory) {
            totalWrapped += item.totalRecords();
            needingRewrap += item.needingRewrap();
            observedVersions.addAll(item.countsByKekVersion().keySet());
        }

        String highestObservedValid = observedVersions.stream()
                .filter(KekRotatePlanCommand::isValidKekVersion)
                .max(Comparator.comparingInt(KekRotatePlanCommand::kekOrdinal))
                .orElse(null);

        String effectiveCurrent = explicitCurrent != null
                ? explicitCurrent
                : (highestObservedValid != null ? highestObservedValid : "kek-v1");

        int targetOrd = kekOrdinal(targetVersion);
        int currentOrd = kekOrdinal(effectiveCurrent);
        if (targetOrd <= currentOrd) {
            findings.add("Target KEK version " + targetVersion + " must be strictly newer than current KEK version "
                    + effectiveCurrent + ".");
        }

        for (String ver : observedVersions) {
            if (isValidKekVersion(ver) && kekOrdinal(ver) >= targetOrd) {
                findings.add("Database already contains records wrapped under " + ver
                        + " (>= target " + targetVersion + "); choose a strictly newer target KEK version.");
            }
        }

        Set<String> toRetireSet = new LinkedHashSet<>();
        if (!effectiveCurrent.equals(targetVersion) && kekOrdinal(effectiveCurrent) < targetOrd) {
            toRetireSet.add(effectiveCurrent);
        }
        for (String ver : observedVersions) {
            if (!ver.equals(targetVersion)) {
                toRetireSet.add(ver);
            }
        }
        List<String> versionsToRetire = toRetireSet.stream()
                .sorted(Comparator.comparingInt(v -> isValidKekVersion(v) ? kekOrdinal(v) : Integer.MAX_VALUE))
                .toList();

        List<RunbookStep> runbook = buildRunbook(
                effectiveCurrent, targetVersion, nodeCount, anchor, needingRewrap, versionsToRetire);

        return new KekRotatePlanReport(
                HydrogenCliRunner.KEK_ROTATE_PLAN,
                findings.isEmpty() ? "PLAN_READY" : "PLAN_BLOCKED",
                true,
                database,
                effectiveCurrent,
                targetVersion,
                nodeCount,
                anchor,
                totalWrapped,
                needingRewrap,
                versionsToRetire,
                inventory,
                List.copyOf(findings),
                runbook,
                Instant.now().toString());
    }

    private static List<RunbookStep> buildRunbook(
            String currentVersion,
            String targetVersion,
            int nodeCount,
            AnchorStatus anchor,
            long needingRewrap,
            List<String> versionsToRetire) {
        String retireList = versionsToRetire.isEmpty() ? currentVersion : String.join(", ", versionsToRetire);
        String anchorNote = anchor.supplied() && anchor.valid()
                ? "verified anchor " + anchor.escrowId()
                : "stored HYD-ANCHOR-2 anchor";

        return List.of(
                new RunbookStep(
                        1,
                        "ESCROW_DERIVE",
                        "Verify quorum and derive " + targetVersion,
                        "Gather threshold custodian shares against " + anchorNote
                                + "; prove the recovered master key derives " + currentVersion
                                + " via SplitCustodyEscrow.deriveNextKek(..., " + targetVersion + ") and wipe recovery key bytes immediately."),
                new RunbookStep(
                        2,
                        "DUAL_RING_DEPLOY",
                        "Stage dual-KEK KeyRing across all " + nodeCount + " node(s)",
                        "Deploy KeyRing containing [" + retireList + ", " + targetVersion + "] with " + currentVersion
                                + " still readable across all " + nodeCount
                                + " application node(s); verify every node passes GET /healthz before proceeding."),
                new RunbookStep(
                        3,
                        "PROMOTE_CURRENT",
                        "Promote " + targetVersion + " as current write KEK",
                        "Confirm all " + nodeCount + " node(s) atomically install KeyRing.rotateTo(" + targetVersion
                                + ") so every newly wrapped DEK uses " + targetVersion + "."),
                new RunbookStep(
                        4,
                        "REWRAP_DEKS",
                        "Rewrap existing wrapped DEKs (" + needingRewrap + " record(s) identified)",
                        "Run online DEK rewrap with DistrictEnvelopeCipher.rewrapDek(wrapped, \"" + targetVersion
                                + "\") across all legacy records; underlying encrypted row ciphertexts require zero re-encryption."),
                new RunbookStep(
                        5,
                        "VERIFY_ZERO_LEGACY",
                        "Confirm zero remaining legacy KEK references",
                        "Re-run 'java -jar hydrogen-app.jar kek-rotate-plan --target-kek-version " + targetVersion
                                + "' and verify recordsNeedingRewrap == 0 before retiring legacy KEKs."),
                new RunbookStep(
                        6,
                        "MULTI_NODE_RETIRE",
                        "Retire [" + retireList + "] in strict multi-node order",
                        "Only after every one of the " + nodeCount + " node(s) confirms zero unwraps on [" + retireList
                                + "], roll KeyRing.retire(...) across nodes one batch at a time and invoke KeyEncryptionKey.destroy() last."));
    }

    private static String queryDatabaseName(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT DB_NAME()")) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static void renderText(KekRotatePlanReport report, PrintStream out) {
        out.println("KEK Rotate Plan [" + report.status() + "] (dry-run, zero mutations)");
        out.println("  Rotation: " + report.currentKekVersion() + " -> " + report.targetKekVersion()
                + " | Nodes: " + report.nodeCount()
                + (report.database() != null ? " | Database: " + report.database() : " | Mode: offline-plan"));
        out.println("  Anchor: " + report.anchor().detail());
        out.println("  Wrapped records: " + report.totalWrappedRecords()
                + " | Needing rewrap: " + report.recordsNeedingRewrap()
                + " | Retire after rewrap: "
                + (report.versionsToRetire().isEmpty() ? "(none)" : String.join(", ", report.versionsToRetire())));
        for (String finding : report.findings()) {
            out.println("  [FINDING] " + finding);
        }
        out.println("  Runbook:");
        for (RunbookStep step : report.runbook()) {
            out.println("    " + step.step() + ". [" + step.phase() + "] " + step.title() + " — " + step.instruction());
        }
    }

    static void printUsage(PrintStream out) {
        out.println("""
                Usage: hydrogen-app kek-rotate-plan --target-kek-version <kek-vN>
                                                    [--current-kek-version <kek-vM>]
                                                    [--anchor-file <path> | --anchor <HYD-ANCHOR-2:...>]
                                                    [--nodes <count>] [--url <jdbc-url>] [--user <login>]
                                                    [--password-env <ENV_VAR>] [--json]

                Read-only dry-run KEK rotation planner: validates HYD-ANCHOR-2 escrow anchor format,
                counts wrapped DEK / encrypted records needing rewrap, checks multi-node retirement order,
                and prints a deterministic runbook without mutating any keys or database rows.

                Exit Codes:
                  0  Rotation plan is valid and ready
                  1  Validation finding (invalid anchor or non-monotonic target KEK version)
                  2  CLI usage, credential policy, unreadable file, or connection error""");
    }
}
