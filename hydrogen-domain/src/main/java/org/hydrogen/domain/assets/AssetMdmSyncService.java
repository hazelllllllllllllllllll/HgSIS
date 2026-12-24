package org.hydrogen.domain.assets;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.assets.AssetAccessService.DeskAccess;
import org.hydrogen.domain.assets.AssetPhase2Models.*;
import static org.hydrogen.domain.assets.AssetPhase2Models.*;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.dataworkspace.DataWorkspaceCsvExporter;
import org.hydrogen.spi.assets.AssetDirectorySyncProvider;
import org.hydrogen.spi.assets.AssetDirectorySyncProvider.MdmConnectionCheck;
import org.hydrogen.spi.assets.AssetDirectorySyncProvider.MdmDeviceRecord;
import org.hydrogen.spi.assets.AssetDirectorySyncProvider.MdmSyncPage;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * MDM &amp; Directory Sync Console service for 1:1 Devices, Chromebooks &amp; Asset Tracking Phase 2
 * ({@code dbo.asset_sync_profiles}, {@code dbo.asset_sync_batches}, {@code dbo.asset_sync_batch_rows}).
 *
 * <p>Security &amp; operational invariants:
 * <ul>
 *   <li>MDM credentials are encrypted in JVM memory via {@link AuthSecrets} AES-256-GCM with AAD bound to
 *       {@code asset_sync_profiles|<districtSlug>|<profileKey>|<sha256Hex>}; plaintext is never written to SQL
 *       Server, never returned to callers after save, and audited via SHA-256 only in {@code dbo.record_changes}.</li>
 *   <li>Every CSV upload or SPI pull executes a non-mutating dry-run diff preview ({@code status = 'preview'})
 *       classifying matched updates, creates, unchanged, {@code manual_lock = 1} skips, theft/custody
 *       discrepancies, unmatched rows, and parse errors before explicit idempotent commit.</li>
 *   <li>All exported CSVs (including Google Admin / GAM annotation updates and managed device sheets) pass
 *       through {@link DataWorkspaceCsvExporter} to neutralize spreadsheet formula injection.</li>
 * </ul>
 */
public class AssetMdmSyncService {

    private static final String CIPHERTEXT_PREFIX = "aes256gcm:v1:sha256=";
    private static final int SHA256_HEX_LEN = 64;
    private static final int LOCK_SECONDS = 10;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, String>> STRING_MAP_TYPE = new TypeReference<>() {};

    private static final Set<String> ACTIVE_MDM_STATUSES = Set.of(
            "active", "provisioned", "compliant", "managed", "true", "yes", "enrolled");

    private static final List<DateTimeFormatter> EXTRA_TIMESTAMP_FORMATS = List.of(
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"),
            DateTimeFormatter.ofPattern("MM/dd/yyyy HH:mm:ss"),
            DateTimeFormatter.ofPattern("M/d/yyyy H:mm:ss"),
            DateTimeFormatter.ofPattern("M/d/yyyy h:mm:ss a", Locale.US),
            DateTimeFormatter.ofPattern("MM/dd/yyyy"));

    private final AssetAccessService access;
    private final AppLockService locks;
    private final AuthSecrets secrets;
    private final DataWorkspaceCsvExporter csvExporter;
    private final List<AssetDirectorySyncProvider> spiProviders;
    private final Clock clock;
    private final ZoneId districtZone;

    public AssetMdmSyncService(
            AssetAccessService access,
            AppLockService locks,
            AuthSecrets secrets,
            DataWorkspaceCsvExporter csvExporter,
            List<AssetDirectorySyncProvider> spiProviders,
            Clock clock,
            ZoneId districtZone) {
        this.access = Objects.requireNonNull(access, "access");
        this.locks = locks != null ? locks : new AppLockService();
        this.secrets = Objects.requireNonNull(secrets, "secrets");
        this.csvExporter = csvExporter != null ? csvExporter : new DataWorkspaceCsvExporter();
        this.spiProviders = spiProviders == null ? List.of() : List.copyOf(spiProviders);
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.districtZone = districtZone != null ? districtZone : ZoneId.of("America/Detroit");
    }

    /** Decrypted in-memory credentials handle; {@code toString()} is strictly redacted. */
    public record UnlockedMdmCredentials(String rawCredentials, String sha256Hex) {
        @Override
        public String toString() {
            return "UnlockedMdmCredentials[<redacted>, sha256=" + sha256Hex + "]";
        }
    }

    public record CsvExportResult(String filename, byte[] csvBytes, long batchId, int rowCount) {}

    // ---- 1. Sync Profiles & Write-Only AuthSecrets Credential Sealing -----------------------------------

    public List<AssetDirectorySyncProvider> availableSpiProviders() {
        return spiProviders;
    }

    public List<SyncProfileView> listProfiles(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        access.requireMdmSync(ds, actorUserId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT p.id, p.profile_key, p.display_name, p.mdm_platform, p.transport_provider_id,
                               p.credentials_ciphertext, p.column_mapping_json, p.options_json,
                               p.schedule_cron, p.auto_create_missing_assets, p.enable_disable_on_lost_stolen,
                               p.active,
                               (SELECT MAX(b.committed_at) FROM dbo.asset_sync_batches b
                                WHERE b.sync_profile_id = p.id AND b.status = N'committed') AS last_synced_at
                        FROM dbo.asset_sync_profiles AS p
                        ORDER BY p.active DESC, p.id ASC
                        """)
                .query((rs, n) -> mapProfileView(rs))
                .list();
    }

    public Optional<SyncProfileView> loadProfile(DataSource ds, long actorUserId, long profileId) {
        Objects.requireNonNull(ds, "ds");
        access.requireMdmSync(ds, actorUserId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT p.id, p.profile_key, p.display_name, p.mdm_platform, p.transport_provider_id,
                               p.credentials_ciphertext, p.column_mapping_json, p.options_json,
                               p.schedule_cron, p.auto_create_missing_assets, p.enable_disable_on_lost_stolen,
                               p.active,
                               (SELECT MAX(b.committed_at) FROM dbo.asset_sync_batches b
                                WHERE b.sync_profile_id = p.id AND b.status = N'committed') AS last_synced_at
                        FROM dbo.asset_sync_profiles AS p
                        WHERE p.id = ?
                        """)
                .param(profileId)
                .query((rs, n) -> mapProfileView(rs))
                .optional();
    }

    public SyncProfileView updateProfile(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            long profileId,
            SaveSyncProfileRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(req, "req");
        access.requireMdmSync(ds, actorUserId);

        String displayName = clean(req.displayName());
        if (displayName == null) {
            throw new IllegalArgumentException("Profile display name is required.");
        }
        String platform = cleanLower(req.mdmPlatform());
        if (platform == null || !VALID_MDM_PLATFORMS.contains(platform)) {
            throw new IllegalArgumentException("Unsupported MDM platform.");
        }
        String optionsJson = validateJsonObject(req.optionsJson(), "{}");
        String colMapJson = req.columnMappingJson() == null || req.columnMappingJson().isBlank()
                ? null : validateJsonObject(req.columnMappingJson(), null);

        record ExistingProfile(long id, String profileKey, String existingCiphertext) {}
        ExistingProfile existing = JdbcClient.create(ds)
                .sql("SELECT id, profile_key, credentials_ciphertext FROM dbo.asset_sync_profiles WHERE id = ?")
                .param(profileId)
                .query((rs, n) -> new ExistingProfile(
                        rs.getLong("id"), rs.getString("profile_key"), rs.getString("credentials_ciphertext")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Sync profile not found."));

        String nextCiphertext;
        if (req.clearCredentials()) {
            nextCiphertext = null;
        } else if (req.credentialsPlaintext() != null && !req.credentialsPlaintext().isBlank()) {
            nextCiphertext = sealCredentials(districtSlug, existing.profileKey(), req.credentialsPlaintext().trim());
        } else {
            nextCiphertext = existing.existingCiphertext();
        }

        final String finalCiphertext = nextCiphertext;
        runAudited(ds, actorUserId, () -> JdbcClient.create(ds)
                .sql("""
                        UPDATE dbo.asset_sync_profiles
                        SET display_name = ?,
                            mdm_platform = ?,
                            transport_provider_id = ?,
                            credentials_ciphertext = ?,
                            column_mapping_json = ?,
                            options_json = ?,
                            schedule_cron = ?,
                            auto_create_missing_assets = ?,
                            enable_disable_on_lost_stolen = ?,
                            active = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                .params(
                        truncate(displayName, 120),
                        platform,
                        nullableText(clean(req.transportProviderId())),
                        nullableText(finalCiphertext),
                        nullableText(colMapJson),
                        optionsJson,
                        nullableText(clean(req.scheduleCron())),
                        req.autoCreateMissingAssets(),
                        req.enableDisableOnLostStolen(),
                        req.active(),
                        profileId)
                .update());

        return loadProfile(ds, actorUserId, profileId).orElseThrow();
    }

    /** Encrypts raw MDM credentials under district + profile + SHA-256 GCM AAD. */
    public String sealCredentials(String districtSlug, String profileKey, String rawCredentials) {
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(profileKey, "profileKey");
        if (rawCredentials == null || rawCredentials.isBlank()) {
            throw new IllegalArgumentException("Credentials cannot be blank.");
        }
        String sha256 = sha256Hex(rawCredentials);
        byte[] encrypted = secrets.encrypt(
                rawCredentials.getBytes(StandardCharsets.UTF_8),
                aadContext(districtSlug, profileKey, sha256));
        return CIPHERTEXT_PREFIX + sha256 + ":" + Base64.getUrlEncoder().withoutPadding().encodeToString(encrypted);
    }

    /**
     * Decrypts and integrity-checks stored {@code credentials_ciphertext} in JVM memory.
     * Transplanting ciphertext across districts or profiles fails GCM AAD tag verification.
     */
    public UnlockedMdmCredentials unlockCredentials(String districtSlug, String profileKey, String ciphertext) {
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(profileKey, "profileKey");
        String expectedSha256 = extractDigest(ciphertext);
        int sep = CIPHERTEXT_PREFIX.length() + SHA256_HEX_LEN;
        if (ciphertext.length() <= sep + 1 || ciphertext.charAt(sep) != ':') {
            throw new IllegalArgumentException("Malformed MDM credentials ciphertext envelope.");
        }
        byte[] rawBytes = Base64.getUrlDecoder().decode(ciphertext.substring(sep + 1));
        byte[] plainBytes = secrets.decrypt(rawBytes, aadContext(districtSlug, profileKey, expectedSha256));
        String plain = new String(plainBytes, StandardCharsets.UTF_8);
        String actualSha256 = sha256Hex(plain);
        if (!MessageDigest.isEqual(
                expectedSha256.getBytes(StandardCharsets.US_ASCII),
                actualSha256.getBytes(StandardCharsets.US_ASCII))) {
            throw new IllegalArgumentException("MDM credentials digest mismatch.");
        }
        return new UnlockedMdmCredentials(plain, actualSha256);
    }

    public MdmConnectionCheck testSpiConnection(
            DataSource ds, String districtSlug, long actorUserId, long profileId) {
        Objects.requireNonNull(ds, "ds");
        access.requireMdmSync(ds, actorUserId);

        record ProfileCreds(String key, String providerId, String ciphertext, String optionsJson) {}
        ProfileCreds p = JdbcClient.create(ds)
                .sql("SELECT profile_key, transport_provider_id, credentials_ciphertext, options_json FROM dbo.asset_sync_profiles WHERE id = ?")
                .param(profileId)
                .query((rs, n) -> new ProfileCreds(
                        rs.getString("profile_key"), rs.getString("transport_provider_id"),
                        rs.getString("credentials_ciphertext"), rs.getString("options_json")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Sync profile not found."));

        AssetDirectorySyncProvider provider = findSpiProvider(p.providerId())
                .orElseThrow(() -> new IllegalArgumentException("No SPI provider installed for this profile."));
        Map<String, String> creds = parseDecryptedCredentialsMap(districtSlug, p.key(), p.ciphertext());
        Map<String, String> opts = parseStringMap(p.optionsJson());
        return provider.testConnection(creds, opts);
    }

    // ---- 2. Console KPIs & Batch History ----------------------------------------------------------------

    public SyncConsoleKpis loadConsoleKpis(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        access.requireMdmSync(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);
        Instant since30d = clock.instant().minus(30, ChronoUnit.DAYS);
        LocalDateTime since30Utc = LocalDateTime.ofInstant(since30d, ZoneOffset.UTC);

        long activeProfiles = jdbc.sql("SELECT COUNT(*) FROM dbo.asset_sync_profiles WHERE active = 1")
                .query(Long.class).optional().orElse(0L);
        long synced30d = jdbc.sql("""
                        SELECT COALESCE(SUM(created_count + updated_count), 0)
                        FROM dbo.asset_sync_batches
                        WHERE status = N'committed' AND committed_at >= ?
                        """)
                .param(since30Utc).query(Long.class).optional().orElse(0L);
        long openDiscrep = jdbc.sql("""
                        SELECT COALESCE(SUM(discrepancy_count), 0)
                        FROM dbo.asset_sync_batches
                        WHERE status IN (N'preview', N'committed') AND created_at >= ?
                        """)
                .param(since30Utc).query(Long.class).optional().orElse(0L);
        long failedBatches = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.asset_sync_batches
                        WHERE status = N'failed' AND created_at >= ?
                        """)
                .param(since30Utc).query(Long.class).optional().orElse(0L);
        long lostActive = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.assets
                        WHERE lifecycle_state IN (N'lost', N'stolen')
                          AND LOWER(COALESCE(mdm_status, N'')) IN (N'active', N'provisioned', N'compliant', N'managed')
                        """)
                .query(Long.class).optional().orElse(0L);

        return new SyncConsoleKpis(activeProfiles, synced30d, openDiscrep, failedBatches, lostActive > 0);
    }

    public List<SyncBatchHistoryRow> listBatchHistory(DataSource ds, long actorUserId, int limit) {
        Objects.requireNonNull(ds, "ds");
        access.requireMdmSync(ds, actorUserId);
        int capped = Math.max(1, Math.min(limit, 100));
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (?)
                            b.id, b.sync_profile_id, p.display_name, p.mdm_platform,
                            b.direction, b.status, b.file_name, b.sha256_hex,
                            b.row_count, b.matched_count, b.created_count, b.updated_count,
                            b.skipped_locked_count, b.discrepancy_count, b.unmatched_count,
                            u.display_name AS initiated_by_name, b.created_at, b.committed_at
                        FROM dbo.asset_sync_batches AS b
                        JOIN dbo.asset_sync_profiles AS p ON p.id = b.sync_profile_id
                        LEFT JOIN dbo.users AS u ON u.id = b.initiated_by_user_id
                        ORDER BY b.created_at DESC, b.id DESC
                        """)
                .param(capped)
                .query((rs, n) -> {
                    Timestamp createdTs = rs.getTimestamp("created_at");
                    Timestamp committedTs = rs.getTimestamp("committed_at");
                    return new SyncBatchHistoryRow(
                            rs.getLong("id"),
                            rs.getLong("sync_profile_id"),
                            rs.getString("display_name"),
                            rs.getString("mdm_platform"),
                            rs.getString("direction"),
                            rs.getString("status"),
                            rs.getString("file_name"),
                            rs.getString("sha256_hex"),
                            rs.getInt("row_count"),
                            rs.getInt("matched_count"),
                            rs.getInt("created_count"),
                            rs.getInt("updated_count"),
                            rs.getInt("skipped_locked_count"),
                            rs.getInt("discrepancy_count"),
                            rs.getInt("unmatched_count"),
                            rs.getString("initiated_by_name"),
                            createdTs == null ? null : createdTs.toInstant(),
                            committedTs == null ? null : committedTs.toInstant());
                })
                .list();
    }

    // ---- 3. Mandatory Dry-Run Diff Preview (CSV & SPI) --------------------------------------------------

    /**
     * Parses an uploaded MDM CSV file for {@code profileId} and persists a non-mutating dry-run diff preview
     * ({@code status = 'preview'}) in {@code dbo.asset_sync_batches} and {@code dbo.asset_sync_batch_rows}.
     * Zero mutations are made to {@code dbo.assets} until {@link #commitSyncBatch(DataSource, long, long)}.
     */
    public MdmSyncPreview previewCsvSync(
            DataSource ds,
            long actorUserId,
            long profileId,
            Long defaultSchoolId,
            String fileName,
            byte[] csvBytes) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireMdmSync(ds, actorUserId);
        if (csvBytes == null || csvBytes.length == 0) {
            throw new IllegalArgumentException("Upload a non-empty CSV file.");
        }
        if (defaultSchoolId != null && !desk.allowsSchool(defaultSchoolId)) {
            throw new SecurityException("Not authorized for the selected default school.");
        }

        ProfileMeta profile = loadProfileMeta(JdbcClient.create(ds), profileId)
                .orElseThrow(() -> new IllegalArgumentException("Sync profile not found."));
        List<ParsedDeviceInput> parsed = parseCsvForPlatform(
                profile.mdmPlatform(), profile.columnMappingJson(), csvBytes);
        String sha256 = sha256BytesHex(csvBytes);

        return createPreviewBatch(ds, desk, actorUserId, profile, "import",
                clean(fileName) != null ? truncate(clean(fileName), 260) : "mdm-upload.csv",
                sha256, defaultSchoolId, parsed);
    }

    /** Pulls device telemetry via an installed {@link AssetDirectorySyncProvider} SPI plugin into a dry-run preview batch. */
    public MdmSyncPreview previewSpiPull(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            long profileId,
            Long defaultSchoolId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireMdmSync(ds, actorUserId);
        if (defaultSchoolId != null && !desk.allowsSchool(defaultSchoolId)) {
            throw new SecurityException("Not authorized for the selected default school.");
        }
        ProfileMeta profile = loadProfileMeta(JdbcClient.create(ds), profileId)
                .orElseThrow(() -> new IllegalArgumentException("Sync profile not found."));
        AssetDirectorySyncProvider provider = findSpiProvider(profile.transportProviderId())
                .orElseThrow(() -> new IllegalArgumentException("No SPI provider installed for profile " + profile.displayName()));

        Map<String, String> creds = parseDecryptedCredentialsMap(districtSlug, profile.profileKey(), profile.credentialsCiphertext());
        Map<String, String> opts = parseStringMap(profile.optionsJson());

        List<ParsedDeviceInput> inputs = new ArrayList<>();
        Optional<String> pageToken = Optional.empty();
        int rowNum = 1;
        for (int page = 0; page < 50; page++) {
            MdmSyncPage syncPage = provider.pullDevices(creds, opts, pageToken, Optional.empty());
            for (MdmDeviceRecord rec : syncPage.devices()) {
                inputs.add(new ParsedDeviceInput(
                        rowNum++,
                        clean(rec.externalDeviceId()),
                        normalizeSerial(rec.serialNumber(), profile.mdmPlatform()),
                        clean(rec.assetTag()),
                        clean(rec.modelName()),
                        clean(rec.osVersion()),
                        clean(rec.orgUnitPath()),
                        clean(rec.mdmStatus()),
                        rec.lastSeenAt(),
                        clean(rec.annotatedUserEmail()),
                        clean(rec.annotatedLocation())));
            }
            if (syncPage.nextPageToken().isEmpty()) {
                break;
            }
            pageToken = syncPage.nextPageToken();
        }
        String sha256 = sha256Hex("spi-pull|" + profile.profileKey() + "|" + clock.instant() + "|" + inputs.size());
        return createPreviewBatch(ds, desk, actorUserId, profile, "api_pull",
                provider.providerId() + "-pull", sha256, defaultSchoolId, inputs);
    }

    public Optional<MdmSyncPreview> loadBatchPreview(DataSource ds, long actorUserId, long batchId, String actionFilter) {
        Objects.requireNonNull(ds, "ds");
        access.requireMdmSync(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);

        record BatchHeader(
                long id, long profileId, String profileName, String platform, String direction, String status,
                String fileName, String sha256, int rowCount, int matched, int created, int updated,
                int locked, int discrep, int unmatched, String summaryJson, Instant createdAt, Instant committedAt) {}

        Optional<BatchHeader> hdrOpt = jdbc.sql("""
                SELECT b.id, b.sync_profile_id, p.display_name, p.mdm_platform, b.direction, b.status,
                       b.file_name, b.sha256_hex, b.row_count, b.matched_count, b.created_count,
                       b.updated_count, b.skipped_locked_count, b.discrepancy_count, b.unmatched_count,
                       b.summary_json, b.created_at, b.committed_at
                FROM dbo.asset_sync_batches AS b
                JOIN dbo.asset_sync_profiles AS p ON p.id = b.sync_profile_id
                WHERE b.id = ?
                """)
                .param(batchId)
                .query((rs, n) -> {
                    Timestamp cTs = rs.getTimestamp("created_at");
                    Timestamp comTs = rs.getTimestamp("committed_at");
                    return new BatchHeader(
                            rs.getLong("id"), rs.getLong("sync_profile_id"), rs.getString("display_name"),
                            rs.getString("mdm_platform"), rs.getString("direction"), rs.getString("status"),
                            rs.getString("file_name"), rs.getString("sha256_hex"),
                            rs.getInt("row_count"), rs.getInt("matched_count"), rs.getInt("created_count"),
                            rs.getInt("updated_count"), rs.getInt("skipped_locked_count"),
                            rs.getInt("discrepancy_count"), rs.getInt("unmatched_count"),
                            rs.getString("summary_json"),
                            cTs == null ? null : cTs.toInstant(),
                            comTs == null ? null : comTs.toInstant());
                })
                .optional();
        if (hdrOpt.isEmpty()) {
            return Optional.empty();
        }
        BatchHeader h = hdrOpt.get();

        StringBuilder rowSql = new StringBuilder("""
                SELECT TOP (500) id, row_number, asset_id, serial_number, asset_tag, action, diff_json, error_message
                FROM dbo.asset_sync_batch_rows
                WHERE batch_id = :batchId
                """);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("batchId", batchId);
        String af = cleanLower(actionFilter);
        if (af != null && !"all".equals(af)) {
            rowSql.append(" AND action = :action");
            params.put("action", af);
        }
        rowSql.append(" ORDER BY row_number ASC, id ASC");

        List<MdmSyncPreviewRow> rows = bindParams(jdbc, rowSql.toString(), params)
                .query((rs, n) -> {
                    long assetIdVal = rs.getLong("asset_id");
                    boolean assetNull = rs.wasNull();
                    String diffJson = rs.getString("diff_json");
                    Map<String, Object> diffMap = parseObjectMap(diffJson);
                    String diffSummary = diffMap.get("summary") instanceof String s ? s : "";
                    return new MdmSyncPreviewRow(
                            rs.getLong("id"),
                            rs.getInt("row_number"),
                            assetNull ? null : assetIdVal,
                            rs.getString("serial_number"),
                            rs.getString("asset_tag"),
                            rs.getString("action"),
                            diffSummary,
                            diffMap,
                            rs.getString("error_message"));
                })
                .list();

        Map<String, Object> summaryMap = parseObjectMap(h.summaryJson());
        int unchanged = summaryMap.get("unchangedCount") instanceof Number n ? n.intValue() : 0;
        int errors = summaryMap.get("errorCount") instanceof Number n ? n.intValue() : 0;

        return Optional.of(new MdmSyncPreview(
                h.id(), h.profileId(), h.profileName(), h.platform(), h.direction(), h.status(),
                h.fileName(), h.sha256(), h.rowCount(), h.matched(), h.created(), h.updated(),
                unchanged, h.locked(), h.discrep(), h.unmatched(), errors,
                h.createdAt(), h.committedAt(), rows));
    }

    // ---- 4. Idempotent Commit & Cancel Preview ----------------------------------------------------------

    /**
     * Idempotently applies a {@code preview} batch's persisted {@code create}, {@code update}, and
     * {@code discrepancy} telemetry mutations to {@code dbo.assets} inside one locked SQL Server transaction.
     * Calling commit a second time on an already-committed batch is a safe idempotent no-op.
     */
    public MdmSyncCommitResult commitSyncBatch(DataSource ds, long actorUserId, long batchId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireMdmSync(ds, actorUserId);

        return locks.withTransactionLock(ds, "assets:mdm-batch:" + batchId, LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    record BatchRow(long id, long profileId, String platform, String status,
                                    int created, int updated, int locked, int discrep, Instant committedAt) {}
                    BatchRow batch = jdbc.sql("""
                            SELECT b.id, b.sync_profile_id, p.mdm_platform, b.status,
                                   b.created_count, b.updated_count, b.skipped_locked_count,
                                   b.discrepancy_count, b.committed_at
                            FROM dbo.asset_sync_batches AS b
                            JOIN dbo.asset_sync_profiles AS p ON p.id = b.sync_profile_id
                            WHERE b.id = ?
                            """)
                            .param(batchId)
                            .query((rs, n) -> {
                                Timestamp ts = rs.getTimestamp("committed_at");
                                return new BatchRow(
                                        rs.getLong("id"), rs.getLong("sync_profile_id"), rs.getString("mdm_platform"),
                                        rs.getString("status"), rs.getInt("created_count"), rs.getInt("updated_count"),
                                        rs.getInt("skipped_locked_count"), rs.getInt("discrepancy_count"),
                                        ts == null ? null : ts.toInstant());
                            })
                            .optional()
                            .orElseThrow(() -> new IllegalArgumentException("Sync batch not found."));

                    if ("committed".equals(batch.status())) {
                        return new MdmSyncCommitResult(
                                batch.id(), "committed", true,
                                batch.created(), batch.updated(), batch.locked(), batch.discrep(), batch.committedAt());
                    }
                    if (!"preview".equals(batch.status())) {
                        throw new IllegalArgumentException("Sync batch #" + batchId + " cannot be committed (status: " + batch.status() + ").");
                    }

                    record RowSpec(long id, Long assetId, String serial, String tag, String action, String diffJson) {}
                    List<RowSpec> rows = jdbc.sql("""
                            SELECT id, asset_id, serial_number, asset_tag, action, diff_json
                            FROM dbo.asset_sync_batch_rows
                            WHERE batch_id = ?
                            ORDER BY row_number ASC, id ASC
                            """)
                            .param(batchId)
                            .query((rs, n) -> {
                                long aId = rs.getLong("asset_id");
                                boolean aNull = rs.wasNull();
                                return new RowSpec(
                                        rs.getLong("id"), aNull ? null : aId,
                                        rs.getString("serial_number"), rs.getString("asset_tag"),
                                        rs.getString("action"), rs.getString("diff_json"));
                            })
                            .list();

                    int appliedCreated = 0;
                    int appliedUpdated = 0;
                    int skippedLocked = 0;
                    int discrepancyCount = 0;

                    for (RowSpec row : rows) {
                        Map<String, Object> diff = parseObjectMap(row.diffJson());
                        if ("skipped_locked".equals(row.action())) {
                            skippedLocked++;
                            continue;
                        }
                        if ("update".equals(row.action()) || "discrepancy".equals(row.action())) {
                            if ("discrepancy".equals(row.action())) {
                                discrepancyCount++;
                            }
                            if (row.assetId() == null) {
                                continue;
                            }
                            record LockCheck(long schoolId, boolean manualLock) {}
                            Optional<LockCheck> assetMeta = jdbc.sql("""
                                    SELECT current_school_id, manual_lock FROM dbo.assets WHERE id = ?
                                    """)
                                    .param(row.assetId())
                                    .query((rs, n) -> new LockCheck(rs.getLong(1), rs.getBoolean(2)))
                                    .optional();
                            if (assetMeta.isEmpty()) {
                                continue;
                            }
                            if (!desk.allowsSchool(assetMeta.get().schoolId())) {
                                throw new SecurityException("Sync batch references an asset outside your school scope.");
                            }
                            if (assetMeta.get().manualLock()) {
                                skippedLocked++;
                                continue;
                            }
                            Instant lastSeen = parseIsoInstant(strField(diff, "mdmLastSeenAt"));
                            jdbc.sql("""
                                    UPDATE dbo.assets
                                    SET mdm_platform = ?,
                                        mdm_device_id = COALESCE(?, mdm_device_id),
                                        mdm_os_version = COALESCE(?, mdm_os_version),
                                        mdm_org_unit = COALESCE(?, mdm_org_unit),
                                        mdm_status = COALESCE(?, mdm_status),
                                        mdm_last_seen_at = COALESCE(?, mdm_last_seen_at),
                                        mdm_last_synced_at = SYSUTCDATETIME(),
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .params(
                                            batch.platform(),
                                            nullableText(strField(diff, "mdmDeviceId")),
                                            nullableText(strField(diff, "mdmOsVersion")),
                                            nullableText(strField(diff, "mdmOrgUnit")),
                                            nullableText(strField(diff, "mdmStatus")),
                                            nullableUtcTimestamp(lastSeen),
                                            row.assetId())
                                    .update();
                            appliedUpdated++;
                        } else if ("create".equals(row.action())) {
                            String tag = clean(row.tag());
                            String serial = clean(row.serial());
                            if (tag == null && serial != null) {
                                tag = serial;
                            }
                            if (tag == null) {
                                continue;
                            }
                            // Idempotency guard: if already created, skip duplicate insert.
                            Integer exists = jdbc.sql("""
                                    SELECT COUNT(*) FROM dbo.assets
                                    WHERE asset_tag = ? OR (? IS NOT NULL AND serial_number = ?)
                                    """)
                                    .params(tag, nullableText(serial), nullableText(serial))
                                    .query(Integer.class)
                                    .optional()
                                    .orElse(0);
                            if (exists > 0) {
                                continue;
                            }
                            long schoolId = numLong(diff, "schoolId");
                            if (schoolId <= 0 || !desk.allowsSchool(schoolId)) {
                                continue;
                            }
                            String category = defaultCategoryForPlatform(batch.platform());
                            String modelName = Optional.ofNullable(strField(diff, "modelName"))
                                    .filter(s -> !s.isBlank())
                                    .orElseGet(() -> defaultModelNameForPlatform(batch.platform()));
                            long modelId = findOrCreateSyncModel(jdbc, category, modelName);
                            Instant lastSeen = parseIsoInstant(strField(diff, "mdmLastSeenAt"));

                            long newAssetId = jdbc.sql("""
                                    SET NOCOUNT ON;
                                    INSERT INTO dbo.assets (
                                        asset_tag, serial_number, model_id, category,
                                        home_school_id, current_school_id, lifecycle_state,
                                        is_loaner_pool, condition_grade,
                                        mdm_platform, mdm_device_id, mdm_os_version,
                                        mdm_org_unit, mdm_status, mdm_last_seen_at, mdm_last_synced_at
                                    ) VALUES (
                                        ?, ?, ?, ?,
                                        ?, ?, N'in_stock',
                                        0, N'good',
                                        ?, ?, ?,
                                        ?, ?, ?, SYSUTCDATETIME()
                                    );
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                    """)
                                    .params(
                                            tag,
                                            nullableText(serial),
                                            modelId,
                                            category,
                                            schoolId,
                                            schoolId,
                                            batch.platform(),
                                            nullableText(strField(diff, "mdmDeviceId")),
                                            nullableText(strField(diff, "mdmOsVersion")),
                                            nullableText(strField(diff, "mdmOrgUnit")),
                                            nullableText(strField(diff, "mdmStatus")),
                                            nullableUtcTimestamp(lastSeen))
                                    .query(Long.class)
                                    .single();

                            jdbc.sql("""
                                    INSERT INTO dbo.asset_custody_events (
                                        asset_id, school_id, event_type, from_state, to_state, condition_grade,
                                        kiosk_mode, actor_user_id, summary
                                    ) VALUES (?, ?, N'created', NULL, N'in_stock', N'good', 0, ?, ?)
                                    """)
                                    .params(newAssetId, schoolId, actorUserId,
                                            truncate("Created from MDM sync batch #" + batchId, 400))
                                    .update();
                            jdbc.sql("UPDATE dbo.asset_sync_batch_rows SET asset_id = ? WHERE id = ?")
                                    .params(newAssetId, row.id())
                                    .update();
                            appliedCreated++;
                        }
                    }

                    Instant committedAt = clock.instant().truncatedTo(ChronoUnit.MILLIS);
                    jdbc.sql("""
                            UPDATE dbo.asset_sync_batches
                            SET status = N'committed',
                                created_count = ?,
                                updated_count = ?,
                                skipped_locked_count = ?,
                                discrepancy_count = ?,
                                committed_at = ?
                            WHERE id = ?
                            """)
                            .params(appliedCreated, appliedUpdated, skippedLocked, discrepancyCount,
                                    LocalDateTime.ofInstant(committedAt, ZoneOffset.UTC), batchId)
                            .update();

                    return new MdmSyncCommitResult(
                            batchId, "committed", false,
                            appliedCreated, appliedUpdated, skippedLocked, discrepancyCount, committedAt);
                }));
    }

    public void cancelSyncBatch(DataSource ds, long actorUserId, long batchId) {
        Objects.requireNonNull(ds, "ds");
        access.requireMdmSync(ds, actorUserId);
        int updated = runAudited(ds, actorUserId, () -> JdbcClient.create(ds)
                .sql("UPDATE dbo.asset_sync_batches SET status = N'cancelled' WHERE id = ? AND status = N'preview'")
                .param(batchId)
                .update());
        if (updated == 0) {
            throw new IllegalArgumentException("Only preview sync batches can be cancelled.");
        }
    }

    // ---- 5. Formula-Safe GAM / Intune / MDM Custody CSV Export ------------------------------------------

    /**
     * Generates a formula-safe RFC-4180 CSV export (via {@link DataWorkspaceCsvExporter}) ready for
     * Google Admin / GAM annotation updates or Microsoft Intune / Apple inventory reconciliation.
     */
    public CsvExportResult exportCustodyCsv(DataSource ds, long actorUserId, Long profileId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireMdmSync(ds, actorUserId);
        if (schoolId != null && !desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized to export assets for another school.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        ProfileMeta profile;
        if (profileId != null && profileId > 0) {
            profile = loadProfileMeta(jdbc, profileId)
                    .orElseThrow(() -> new IllegalArgumentException("Sync profile not found."));
        } else {
            profile = jdbc.sql("""
                    SELECT TOP (1) id, profile_key, display_name, mdm_platform, transport_provider_id,
                           credentials_ciphertext, column_mapping_json, options_json, auto_create_missing_assets
                    FROM dbo.asset_sync_profiles
                    ORDER BY CASE WHEN mdm_platform = N'google_admin' THEN 0 ELSE 1 END, id ASC
                    """)
                    .query((rs, n) -> mapProfileMeta(rs))
                    .optional()
                    .orElseThrow(() -> new IllegalStateException("No MDM sync profile configured."));
        }

        StringBuilder sql = new StringBuilder("""
                SELECT a.id, a.asset_tag, a.serial_number, a.mdm_device_id, a.mdm_status,
                       a.lifecycle_state, a.storage_location, sc.name AS school_name,
                       st.sis_id,
                       CASE WHEN st.id IS NULL THEN NULL
                            ELSE (st.first_name COLLATE DATABASE_DEFAULT + N' ' + st.last_name COLLATE DATABASE_DEFAULT)
                       END AS student_name
                FROM dbo.assets AS a
                JOIN dbo.schools AS sc ON sc.id = a.current_school_id
                LEFT JOIN dbo.asset_assignments AS aa ON aa.asset_id = a.id AND aa.returned_at IS NULL
                LEFT JOIN dbo.students AS st ON st.id = aa.student_id
                WHERE a.lifecycle_state <> N'retired'
                """);
        Map<String, Object> params = new LinkedHashMap<>();
        if (schoolId != null) {
            sql.append(" AND a.current_school_id = :schoolId");
            params.put("schoolId", schoolId);
        } else if (!desk.districtWide()) {
            sql.append(" AND a.current_school_id IN (:scopeSchools)");
            params.put("scopeSchools", desk.schoolIds().isEmpty() ? List.of(-1L) : List.copyOf(desk.schoolIds()));
        }
        sql.append(" ORDER BY a.asset_tag ASC");

        boolean isGoogle = "google_admin".equals(profile.mdmPlatform());
        List<String> columns = isGoogle
                ? List.of("deviceId", "annotatedAssetId", "annotatedUser", "annotatedLocation", "serialNumber", "lifecycleState")
                : List.of("Device ID", "Asset Tag", "Serial Number", "Assigned Student ID", "Location", "Lifecycle State", "MDM Status");

        List<Map<String, Object>> exportRows = bindParams(jdbc, sql.toString(), params)
                .query((rs, n) -> {
                    String deviceId = Objects.requireNonNullElse(rs.getString("mdm_device_id"), "");
                    String assetTag = Objects.requireNonNullElse(rs.getString("asset_tag"), "");
                    String serial = Objects.requireNonNullElse(rs.getString("serial_number"), "");
                    String sisId = Objects.requireNonNullElse(rs.getString("sis_id"), "");
                    String schoolName = Objects.requireNonNullElse(rs.getString("school_name"), "");
                    String loc = rs.getString("storage_location");
                    String annotatedLoc = (loc != null && !loc.isBlank()) ? schoolName + " - " + loc : schoolName;
                    String state = Objects.requireNonNullElse(rs.getString("lifecycle_state"), "");
                    String mdmStatus = Objects.requireNonNullElse(rs.getString("mdm_status"), "");

                    Map<String, Object> row = new LinkedHashMap<>();
                    if (isGoogle) {
                        row.put("deviceId", deviceId);
                        row.put("annotatedAssetId", assetTag);
                        row.put("annotatedUser", sisId);
                        row.put("annotatedLocation", annotatedLoc);
                        row.put("serialNumber", serial);
                        row.put("lifecycleState", state);
                    } else {
                        row.put("Device ID", deviceId);
                        row.put("Asset Tag", assetTag);
                        row.put("Serial Number", serial);
                        row.put("Assigned Student ID", sisId);
                        row.put("Location", annotatedLoc);
                        row.put("Lifecycle State", state);
                        row.put("MDM Status", mdmStatus);
                    }
                    return row;
                })
                .list();

        String csvText = csvExporter.export(columns, exportRows);
        byte[] csvBytes = ("\uFEFF" + csvText).getBytes(StandardCharsets.UTF_8);
        String sha256 = sha256BytesHex(csvBytes);
        String fileName = "assets-" + profile.mdmPlatform().replace('_', '-') + "-export.csv";

        long batchId = runAudited(ds, actorUserId, () -> jdbc.sql("""
                SET NOCOUNT ON;
                INSERT INTO dbo.asset_sync_batches (
                    sync_profile_id, direction, status, file_name, sha256_hex,
                    row_count, matched_count, summary_json, initiated_by_user_id, committed_at
                ) VALUES (?, N'export', N'committed', ?, ?, ?, ?, ?, ?, SYSUTCDATETIME());
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """)
                .params(
                        profile.id(),
                        fileName,
                        sha256,
                        exportRows.size(),
                        exportRows.size(),
                        JSON.writeValueAsString(Map.of("exportedRows", exportRows.size(), "platform", profile.mdmPlatform())),
                        actorUserId)
                .query(Long.class)
                .single());

        return new CsvExportResult(fileName, csvBytes, batchId, exportRows.size());
    }

    // ---- Internal Preview Builder & CSV Parsers ---------------------------------------------------------

    private record ProfileMeta(
            long id, String profileKey, String displayName, String mdmPlatform,
            String transportProviderId, String credentialsCiphertext,
            String columnMappingJson, String optionsJson, boolean autoCreateMissingAssets) {}

    private record ParsedDeviceInput(
            int rowNumber,
            String mdmDeviceId,
            String serialNumber,
            String assetTag,
            String modelName,
            String osVersion,
            String orgUnit,
            String mdmStatus,
            Instant lastSeenAt,
            String annotatedUser,
            String annotatedLocation) {}

    private record MatchedAsset(
            long id, String assetTag, String serialNumber, long currentSchoolId,
            String lifecycleState, boolean manualLock,
            String mdmPlatform, String mdmDeviceId, String mdmOsVersion,
            String mdmOrgUnit, String mdmStatus, Instant mdmLastSeenAt) {}

    private MdmSyncPreview createPreviewBatch(
            DataSource ds,
            DeskAccess desk,
            long actorUserId,
            ProfileMeta profile,
            String direction,
            String fileName,
            String sha256Hex,
            Long defaultSchoolId,
            List<ParsedDeviceInput> inputs) {
        JdbcClient jdbc = JdbcClient.create(ds);
        Long fallbackSchool = defaultSchoolId;
        if (fallbackSchool == null) {
            if (!desk.districtWide() && !desk.schoolIds().isEmpty()) {
                fallbackSchool = desk.schoolIds().iterator().next();
            } else {
                fallbackSchool = jdbc.sql("SELECT TOP (1) id FROM dbo.schools ORDER BY id ASC")
                        .query(Long.class).optional().orElse(null);
            }
        }
        final Long resolvedDefaultSchool = fallbackSchool;
        Instant now = clock.instant();

        record ComputedRow(int rowNumber, Long assetId, String serial, String tag, String action,
                           String diffJson, String errorMessage) {}

        List<ComputedRow> computed = new ArrayList<>();
        int matched = 0, created = 0, updated = 0, unchanged = 0, locked = 0, discrepancies = 0, unmatched = 0, errors = 0;

        for (ParsedDeviceInput in : inputs) {
            if (in.mdmDeviceId() == null && in.serialNumber() == null && in.assetTag() == null) {
                errors++;
                computed.add(new ComputedRow(in.rowNumber(), null, null, null, "error", null,
                        "Row has no device ID, serial number, or asset tag."));
                continue;
            }

            Optional<MatchedAsset> matchOpt = findExistingAsset(jdbc, profile.mdmPlatform(),
                    in.mdmDeviceId(), in.serialNumber(), in.assetTag());

            if (matchOpt.isPresent()) {
                MatchedAsset asset = matchOpt.get();
                if (!desk.allowsSchool(asset.currentSchoolId())) {
                    errors++;
                    computed.add(new ComputedRow(in.rowNumber(), null, in.serialNumber(), in.assetTag(), "error", null,
                            "Matched asset belongs to a school outside your scope."));
                    continue;
                }
                matched++;
                if (asset.manualLock()) {
                    locked++;
                    Map<String, Object> diff = buildTelemetryDiffMap(in, null, "Skipped: manual lock enabled on asset");
                    computed.add(new ComputedRow(in.rowNumber(), asset.id(),
                            firstNonNull(in.serialNumber(), asset.serialNumber()),
                            firstNonNull(in.assetTag(), asset.assetTag()),
                            "skipped_locked", JSON.writeValueAsString(diff), null));
                    continue;
                }

                boolean mdmActive = in.mdmStatus() != null
                        && ACTIVE_MDM_STATUSES.contains(in.mdmStatus().trim().toLowerCase(Locale.ROOT));
                boolean isLostStolenOrRetired = "lost".equals(asset.lifecycleState())
                        || "stolen".equals(asset.lifecycleState())
                        || "retired".equals(asset.lifecycleState());

                List<String> changes = describeTelemetryChanges(profile.mdmPlatform(), asset, in);

                if (isLostStolenOrRetired && mdmActive) {
                    discrepancies++;
                    String reason = "MDM reports " + in.mdmStatus() + " while local asset state is " + asset.lifecycleState();
                    Map<String, Object> diff = buildTelemetryDiffMap(in, asset.currentSchoolId(), reason);
                    computed.add(new ComputedRow(in.rowNumber(), asset.id(),
                            firstNonNull(in.serialNumber(), asset.serialNumber()),
                            firstNonNull(in.assetTag(), asset.assetTag()),
                            "discrepancy", JSON.writeValueAsString(diff), null));
                } else if (!changes.isEmpty()) {
                    updated++;
                    Map<String, Object> diff = buildTelemetryDiffMap(in, asset.currentSchoolId(), String.join("; ", changes));
                    computed.add(new ComputedRow(in.rowNumber(), asset.id(),
                            firstNonNull(in.serialNumber(), asset.serialNumber()),
                            firstNonNull(in.assetTag(), asset.assetTag()),
                            "update", JSON.writeValueAsString(diff), null));
                } else {
                    unchanged++;
                    Map<String, Object> diff = buildTelemetryDiffMap(in, asset.currentSchoolId(), "No telemetry changes");
                    computed.add(new ComputedRow(in.rowNumber(), asset.id(),
                            firstNonNull(in.serialNumber(), asset.serialNumber()),
                            firstNonNull(in.assetTag(), asset.assetTag()),
                            "unchanged", JSON.writeValueAsString(diff), null));
                }
            } else {
                String proposedTag = firstNonNull(in.assetTag(), in.serialNumber());
                if (profile.autoCreateMissingAssets() && proposedTag != null && resolvedDefaultSchool != null) {
                    created++;
                    String summary = "Create new " + defaultCategoryForPlatform(profile.mdmPlatform())
                            + " (" + Objects.requireNonNullElse(in.modelName(), defaultModelNameForPlatform(profile.mdmPlatform())) + ")";
                    Map<String, Object> diff = buildTelemetryDiffMap(in, resolvedDefaultSchool, summary);
                    computed.add(new ComputedRow(in.rowNumber(), null, in.serialNumber(), proposedTag,
                            "create", JSON.writeValueAsString(diff), null));
                } else {
                    unmatched++;
                    Map<String, Object> diff = buildTelemetryDiffMap(in, resolvedDefaultSchool,
                            "No matching asset (enable Auto-create on profile to add new devices)");
                    computed.add(new ComputedRow(in.rowNumber(), null, in.serialNumber(), proposedTag,
                            "unmatched", JSON.writeValueAsString(diff), null));
                }
            }
        }

        Map<String, Object> summaryMap = new LinkedHashMap<>();
        summaryMap.put("unchangedCount", unchanged);
        summaryMap.put("errorCount", errors);
        summaryMap.put("platform", profile.mdmPlatform());
        String summaryJson = JSON.writeValueAsString(summaryMap);

        final int fMatched = matched, fCreated = created, fUpdated = updated;
        final int fLocked = locked, fDiscrep = discrepancies, fUnmatched = unmatched;

        long batchId = runAudited(ds, actorUserId, () -> {
            long id = jdbc.sql("""
                    SET NOCOUNT ON;
                    INSERT INTO dbo.asset_sync_batches (
                        sync_profile_id, direction, status, file_name, sha256_hex,
                        row_count, matched_count, created_count, updated_count,
                        skipped_locked_count, discrepancy_count, unmatched_count,
                        summary_json, initiated_by_user_id
                    ) VALUES (?, ?, N'preview', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)
                    .params(profile.id(), direction, fileName, sha256Hex,
                            inputs.size(), fMatched, fCreated, fUpdated, fLocked, fDiscrep, fUnmatched,
                            summaryJson, actorUserId)
                    .query(Long.class)
                    .single();

            for (ComputedRow cr : computed) {
                jdbc.sql("""
                        INSERT INTO dbo.asset_sync_batch_rows (
                            batch_id, row_number, asset_id, serial_number, asset_tag,
                            action, diff_json, error_message
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                        .params(
                                id, cr.rowNumber(), nullableLong(cr.assetId()),
                                nullableText(truncate(cr.serial(), 100)),
                                nullableText(truncate(cr.tag(), 64)),
                                cr.action(), nullableText(cr.diffJson()),
                                nullableText(truncate(cr.errorMessage(), 400)))
                        .update();
            }
            return id;
        });

        return loadBatchPreview(ds, actorUserId, batchId, "all").orElseThrow();
    }

    private Optional<MatchedAsset> findExistingAsset(
            JdbcClient jdbc, String platform, String mdmDeviceId, String serialNumber, String assetTag) {
        if (mdmDeviceId != null) {
            Optional<MatchedAsset> byMdm = jdbc.sql("""
                    SELECT TOP (1) id, asset_tag, serial_number, current_school_id, lifecycle_state, manual_lock,
                           mdm_platform, mdm_device_id, mdm_os_version, mdm_org_unit, mdm_status, mdm_last_seen_at
                    FROM dbo.assets
                    WHERE mdm_device_id = ? AND (mdm_platform = ? OR mdm_platform IS NULL)
                    """)
                    .params(mdmDeviceId, platform)
                    .query((rs, n) -> mapMatchedAsset(rs))
                    .optional();
            if (byMdm.isPresent()) {
                return byMdm;
            }
        }
        if (serialNumber != null) {
            Optional<MatchedAsset> bySerial = jdbc.sql("""
                    SELECT TOP (1) id, asset_tag, serial_number, current_school_id, lifecycle_state, manual_lock,
                           mdm_platform, mdm_device_id, mdm_os_version, mdm_org_unit, mdm_status, mdm_last_seen_at
                    FROM dbo.assets
                    WHERE serial_number = ?
                    """)
                    .param(serialNumber)
                    .query((rs, n) -> mapMatchedAsset(rs))
                    .optional();
            if (bySerial.isPresent()) {
                return bySerial;
            }
        }
        if (assetTag != null) {
            return jdbc.sql("""
                    SELECT TOP (1) id, asset_tag, serial_number, current_school_id, lifecycle_state, manual_lock,
                           mdm_platform, mdm_device_id, mdm_os_version, mdm_org_unit, mdm_status, mdm_last_seen_at
                    FROM dbo.assets
                    WHERE asset_tag = ?
                    """)
                    .param(assetTag)
                    .query((rs, n) -> mapMatchedAsset(rs))
                    .optional();
        }
        return Optional.empty();
    }

    private static MatchedAsset mapMatchedAsset(java.sql.ResultSet rs) throws SQLException {
        Timestamp seenTs = rs.getTimestamp("mdm_last_seen_at");
        return new MatchedAsset(
                rs.getLong("id"), rs.getString("asset_tag"), rs.getString("serial_number"),
                rs.getLong("current_school_id"), rs.getString("lifecycle_state"), rs.getBoolean("manual_lock"),
                rs.getString("mdm_platform"), rs.getString("mdm_device_id"), rs.getString("mdm_os_version"),
                rs.getString("mdm_org_unit"), rs.getString("mdm_status"),
                seenTs == null ? null : seenTs.toInstant());
    }

    private static List<String> describeTelemetryChanges(String platform, MatchedAsset cur, ParsedDeviceInput in) {
        List<String> changes = new ArrayList<>();
        if (!Objects.equals(cur.mdmPlatform(), platform)) {
            changes.add("platform -> " + platform);
        }
        if (in.mdmDeviceId() != null && !Objects.equals(cur.mdmDeviceId(), in.mdmDeviceId())) {
            changes.add("deviceId -> " + in.mdmDeviceId());
        }
        if (in.osVersion() != null && !Objects.equals(cur.mdmOsVersion(), in.osVersion())) {
            changes.add("OS " + Objects.requireNonNullElse(cur.mdmOsVersion(), "-") + " -> " + in.osVersion());
        }
        if (in.orgUnit() != null && !Objects.equals(cur.mdmOrgUnit(), in.orgUnit())) {
            changes.add("OU -> " + in.orgUnit());
        }
        if (in.mdmStatus() != null && !Objects.equals(cur.mdmStatus(), in.mdmStatus())) {
            changes.add("status " + Objects.requireNonNullElse(cur.mdmStatus(), "-") + " -> " + in.mdmStatus());
        }
        if (in.lastSeenAt() != null && !Objects.equals(cur.mdmLastSeenAt(), in.lastSeenAt())) {
            changes.add("lastSeen updated");
        }
        return changes;
    }

    private static Map<String, Object> buildTelemetryDiffMap(ParsedDeviceInput in, Long schoolId, String summary) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("summary", summary);
        if (schoolId != null) m.put("schoolId", schoolId);
        if (in.mdmDeviceId() != null) m.put("mdmDeviceId", truncate(in.mdmDeviceId(), 128));
        if (in.modelName() != null) m.put("modelName", truncate(in.modelName(), 160));
        if (in.osVersion() != null) m.put("mdmOsVersion", truncate(in.osVersion(), 64));
        if (in.orgUnit() != null) m.put("mdmOrgUnit", truncate(in.orgUnit(), 256));
        if (in.mdmStatus() != null) m.put("mdmStatus", truncate(in.mdmStatus(), 40));
        if (in.lastSeenAt() != null) m.put("mdmLastSeenAt", in.lastSeenAt().toString());
        return m;
    }

    private List<ParsedDeviceInput> parseCsvForPlatform(String platform, String colMapJson, byte[] csvBytes) {
        List<String[]> lines = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new ByteArrayInputStream(csvBytes), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (!line.isBlank()) {
                    lines.add(splitCsvLine(line));
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("Unable to read uploaded CSV file.", e);
        }
        if (lines.size() < 2) {
            throw new IllegalArgumentException("CSV must contain a header row and at least one device row.");
        }

        Map<String, Integer> headers = new LinkedHashMap<>();
        String[] hdr = lines.getFirst();
        for (int i = 0; i < hdr.length; i++) {
            String key = hdr[i].replace("\uFEFF", "").trim().toLowerCase(Locale.ROOT);
            headers.put(key, i);
        }
        Map<String, String> customMap = parseStringMap(colMapJson);

        List<ParsedDeviceInput> out = new ArrayList<>(lines.size() - 1);
        for (int r = 1; r < lines.size(); r++) {
            String[] cols = lines.get(r);
            String deviceId = pickCol(cols, headers, customMap, "mdm_device_id",
                    "deviceid", "device id", "udid", "mdm_device_id");
            String serial = normalizeSerial(pickCol(cols, headers, customMap, "serial_number",
                    "serialnumber", "serial number", "serial_number", "serial"), platform);
            String tag = pickCol(cols, headers, customMap, "asset_tag",
                    "annotatedassetid", "asset tag", "asset_tag", "device name", "assettag");
            String model = pickCol(cols, headers, customMap, "model_name",
                    "model", "model_name", "model name");
            String osVer = pickCol(cols, headers, customMap, "os_version",
                    "osversion", "os version", "os_version");
            String orgUnit = pickCol(cols, headers, customMap, "org_unit",
                    "orgunitpath", "site", "department", "org_unit", "org unit");
            String status = pickCol(cols, headers, customMap, "mdm_status",
                    "status", "compliance", "managed", "mdm_status");
            String lastSeenRaw = pickCol(cols, headers, customMap, "last_seen_at",
                    "lastsync", "last inventory update", "last check-in", "last checkin", "last_seen_at");
            String user = pickCol(cols, headers, customMap, "annotated_user",
                    "annotateduser", "primary user upn", "user");
            String loc = pickCol(cols, headers, customMap, "annotated_location",
                    "annotatedlocation", "location");

            out.add(new ParsedDeviceInput(
                    r + 1, deviceId, serial, tag, model, osVer, orgUnit, status,
                    parseFlexibleTimestamp(lastSeenRaw), user, loc));
        }
        return out;
    }

    private static String pickCol(
            String[] cols, Map<String, Integer> headers, Map<String, String> customMap,
            String customKey, String... aliases) {
        String mapped = customMap.get(customKey);
        if (mapped != null && !mapped.isBlank()) {
            Integer idx = headers.get(mapped.trim().toLowerCase(Locale.ROOT));
            if (idx != null && idx < cols.length) {
                return clean(cols[idx]);
            }
        }
        for (String alias : aliases) {
            Integer idx = headers.get(alias);
            if (idx != null && idx < cols.length) {
                String val = clean(cols[idx]);
                if (val != null) {
                    return val;
                }
            }
        }
        return null;
    }

    private static String normalizeSerial(String serial, String platform) {
        String s = clean(serial);
        if (s == null) return null;
        if ("apple_school_manager".equals(platform) || "jamf_pro".equals(platform)) {
            return s.toUpperCase(Locale.ROOT);
        }
        return s;
    }

    private Instant parseFlexibleTimestamp(String raw) {
        String s = clean(raw);
        if (s == null) return null;
        try {
            return Instant.parse(s).truncatedTo(ChronoUnit.MILLIS);
        } catch (DateTimeParseException ignored) { /* try next */ }
        try {
            return OffsetDateTime.parse(s).toInstant().truncatedTo(ChronoUnit.MILLIS);
        } catch (DateTimeParseException ignored) { /* try next */ }
        try {
            return LocalDate.parse(s).atStartOfDay(districtZone).toInstant();
        } catch (DateTimeParseException ignored) { /* try next */ }
        for (DateTimeFormatter fmt : EXTRA_TIMESTAMP_FORMATS) {
            try {
                return LocalDateTime.parse(s, fmt).atZone(ZoneOffset.UTC).toInstant();
            } catch (DateTimeParseException ignored) { /* try next */ }
            try {
                return LocalDate.parse(s, fmt).atStartOfDay(districtZone).toInstant();
            } catch (DateTimeParseException ignored) { /* try next */ }
        }
        return null;
    }

    private static Instant parseIsoInstant(String raw) {
        String s = clean(raw);
        if (s == null) return null;
        try {
            return Instant.parse(s).truncatedTo(ChronoUnit.MILLIS);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static long findOrCreateSyncModel(JdbcClient jdbc, String category, String modelName) {
        Optional<Long> existing = jdbc.sql("""
                SELECT TOP (1) id FROM dbo.asset_models
                WHERE category = ? AND model_name = ? AND active = 1
                ORDER BY id ASC
                """)
                .params(category, modelName)
                .query(Long.class)
                .optional();
        if (existing.isPresent()) {
            return existing.get();
        }
        return jdbc.sql("""
                SET NOCOUNT ON;
                INSERT INTO dbo.asset_models (
                    category, model_name, is_serialized,
                    default_replacement_cost_cents, default_charger_cost_cents, active
                ) VALUES (?, ?, 1, 28500, 3500, 1);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """)
                .params(category, truncate(modelName, 160))
                .query(Long.class)
                .single();
    }

    private static String defaultCategoryForPlatform(String platform) {
        return switch (platform) {
            case "google_admin" -> "chromebook";
            case "apple_school_manager", "jamf_pro" -> "ipad";
            case "microsoft_intune" -> "laptop";
            default -> "chromebook";
        };
    }

    private static String defaultModelNameForPlatform(String platform) {
        return switch (platform) {
            case "google_admin" -> "Managed Chromebook";
            case "apple_school_manager", "jamf_pro" -> "Managed iPad";
            case "microsoft_intune" -> "Managed PC Laptop";
            default -> "Managed Device";
        };
    }

    private Optional<ProfileMeta> loadProfileMeta(JdbcClient jdbc, long profileId) {
        return jdbc.sql("""
                SELECT id, profile_key, display_name, mdm_platform, transport_provider_id,
                       credentials_ciphertext, column_mapping_json, options_json, auto_create_missing_assets
                FROM dbo.asset_sync_profiles
                WHERE id = ?
                """)
                .param(profileId)
                .query((rs, n) -> mapProfileMeta(rs))
                .optional();
    }

    private static ProfileMeta mapProfileMeta(java.sql.ResultSet rs) throws SQLException {
        return new ProfileMeta(
                rs.getLong("id"), rs.getString("profile_key"), rs.getString("display_name"),
                rs.getString("mdm_platform"), rs.getString("transport_provider_id"),
                rs.getString("credentials_ciphertext"), rs.getString("column_mapping_json"),
                rs.getString("options_json"), rs.getBoolean("auto_create_missing_assets"));
    }

    private static SyncProfileView mapProfileView(java.sql.ResultSet rs) throws SQLException {
        String ct = rs.getString("credentials_ciphertext");
        boolean hasCreds = ct != null && !ct.isBlank();
        String sha = null;
        if (hasCreds && ct.startsWith(CIPHERTEXT_PREFIX)
                && ct.length() > CIPHERTEXT_PREFIX.length() + SHA256_HEX_LEN) {
            sha = ct.substring(CIPHERTEXT_PREFIX.length(), CIPHERTEXT_PREFIX.length() + SHA256_HEX_LEN);
        }
        Timestamp lastSynced = rs.getTimestamp("last_synced_at");
        return new SyncProfileView(
                rs.getLong("id"),
                rs.getString("profile_key"),
                rs.getString("display_name"),
                rs.getString("mdm_platform"),
                rs.getString("transport_provider_id"),
                hasCreds,
                sha,
                rs.getString("column_mapping_json"),
                rs.getString("options_json"),
                rs.getString("schedule_cron"),
                rs.getBoolean("auto_create_missing_assets"),
                rs.getBoolean("enable_disable_on_lost_stolen"),
                rs.getBoolean("active"),
                lastSynced == null ? null : lastSynced.toInstant());
    }

    private Optional<AssetDirectorySyncProvider> findSpiProvider(String providerId) {
        if (providerId == null || providerId.isBlank()) {
            return Optional.empty();
        }
        return spiProviders.stream()
                .filter(p -> providerId.equals(p.providerId()))
                .findFirst();
    }

    private Map<String, String> parseDecryptedCredentialsMap(String districtSlug, String profileKey, String ciphertext) {
        if (ciphertext == null || ciphertext.isBlank()) {
            return Map.of();
        }
        UnlockedMdmCredentials unlocked = unlockCredentials(districtSlug, profileKey, ciphertext);
        String raw = unlocked.rawCredentials();
        if (raw.startsWith("{")) {
            return parseStringMap(raw);
        }
        return Map.of("token", raw);
    }

    private static String aadContext(String districtSlug, String profileKey, String sha256Hex) {
        return "asset_sync_profiles|" + districtSlug + "|" + profileKey + "|" + sha256Hex;
    }

    private static String extractDigest(String ciphertext) {
        if (ciphertext == null || !ciphertext.startsWith(CIPHERTEXT_PREFIX)
                || ciphertext.length() <= CIPHERTEXT_PREFIX.length() + SHA256_HEX_LEN) {
            throw new IllegalArgumentException("Malformed MDM credentials ciphertext envelope.");
        }
        String hex = ciphertext.substring(CIPHERTEXT_PREFIX.length(), CIPHERTEXT_PREFIX.length() + SHA256_HEX_LEN);
        for (int i = 0; i < hex.length(); i++) {
            char c = hex.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                throw new IllegalArgumentException("Malformed MDM credentials SHA-256 digest.");
            }
        }
        return hex;
    }

    private static String validateJsonObject(String raw, String defaultJson) {
        if (raw == null || raw.isBlank()) {
            return defaultJson;
        }
        try {
            var node = JSON.readTree(raw.trim());
            if (!node.isObject()) {
                throw new IllegalArgumentException("JSON configuration must be a JSON object.");
            }
            return JSON.writeValueAsString(node);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid JSON configuration.", e);
        }
    }

    private static Map<String, Object> parseObjectMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return JSON.readValue(json, MAP_TYPE);
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static Map<String, String> parseStringMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return JSON.readValue(json, STRING_MAP_TYPE);
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static String[] splitCsvLine(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    cur.append(c);
                }
            } else {
                if (c == '"') {
                    inQuotes = true;
                } else if (c == ',') {
                    fields.add(cur.toString());
                    cur.setLength(0);
                } else {
                    cur.append(c);
                }
            }
        }
        fields.add(cur.toString());
        return fields.toArray(String[]::new);
    }

    public static String sha256Hex(String value) {
        return sha256BytesHex(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256BytesHex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String strField(Map<String, Object> map, String key) {
        Object v = map.get(key);
        return v instanceof String s && !s.isBlank() ? s : null;
    }

    private static long numLong(Map<String, Object> map, String key) {
        Object v = map.get(key);
        return v instanceof Number n ? n.longValue() : -1L;
    }

    private static String firstNonNull(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }

    private static JdbcClient.StatementSpec bindParams(JdbcClient jdbc, String sql, Map<String, Object> params) {
        JdbcClient.StatementSpec spec = jdbc.sql(sql);
        for (Map.Entry<String, Object> e : params.entrySet()) {
            spec = spec.param(e.getKey(), e.getValue());
        }
        return spec;
    }

    private static <T> T runAudited(DataSource ds, long actorUserId, java.util.function.Supplier<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new IllegalStateException("Audited MDM sync transaction failed.", e);
        }
    }

    private static Object nullableLong(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    private static Object nullableText(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    private static Object nullableUtcTimestamp(Instant value) {
        return value == null
                ? new SqlParameterValue(Types.TIMESTAMP, null)
                : LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    private static String clean(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String cleanLower(String value) {
        String c = clean(value);
        return c == null ? null : c.toLowerCase(Locale.ROOT);
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
