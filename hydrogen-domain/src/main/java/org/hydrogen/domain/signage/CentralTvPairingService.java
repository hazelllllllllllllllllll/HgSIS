package org.hydrogen.domain.signage;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.domain.kiosk.KioskMode;
import org.hydrogen.domain.signage.TvSignageModels.ClaimedTvResult;
import org.hydrogen.domain.signage.TvSignageModels.StartedTvPairing;
import org.hydrogen.domain.signage.TvSignageModels.TvPairingPollResult;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

/**
 * Central multi-district / multi-school TV signage pairing service backed by the shared {@code ops} database
 * ({@code dbo.tv_pairing_sessions}, ops migration {@code V002}).
 *
 * <p>Allows any fleet TV app or TV browser to display a single 6-character code without typing a district URL
 * on a remote control. Once an authorized admin in any district claims the code, the TV's next poll retrieves
 * the one-time handoff payload ({@code districtBaseUrl} + revocable district {@code deviceToken}) and immediately
 * erases the token from {@code ops}.
 */
@Service
public class CentralTvPairingService {

    /** 6-character unambiguous Crockford-style alphabet (omits 0, O, 1, I, L). */
    private static final String CODE_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";
    private static final int CODE_LENGTH = 6;
    private static final Duration PAIRING_TTL = Duration.ofMinutes(15);

    private final Supplier<DataSource> opsDataSourceSupplier;
    private final SecureRandom random = new SecureRandom();
    private final Clock clock;

    @Autowired
    public CentralTvPairingService(ObjectProvider<OpsDataSourceProvider> opsProvider) {
        this(() -> {
            OpsDataSourceProvider p = opsProvider != null ? opsProvider.getIfAvailable() : null;
            return p != null ? p.opsDataSource() : null;
        }, Clock.systemUTC());
    }

    public CentralTvPairingService(DataSource opsDataSource, Clock clock) {
        this(() -> opsDataSource, clock);
    }

    private CentralTvPairingService(Supplier<DataSource> opsDataSourceSupplier, Clock clock) {
        this.opsDataSourceSupplier = Objects.requireNonNull(opsDataSourceSupplier, "opsDataSourceSupplier");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public boolean isAvailable() {
        return opsDataSourceSupplier.get() != null;
    }

    /**
     * Initiates a central pairing session for an unconfigured TV device (no district Host header required).
     */
    public StartedTvPairing startPairing(String deviceLabel, String devicePlatform, String clientIp) {
        DataSource ops = requireOps();
        JdbcClient db = JdbcClient.create(ops);
        Instant now = clock.instant();
        Instant expiresAt = now.plus(PAIRING_TTL);

        // Opportunistic cleanup of expired unclaimed codes older than 1 hour.
        try {
            db.sql("""
                    UPDATE dbo.tv_pairing_sessions
                    SET status = N'expired', handoff_device_token = NULL
                    WHERE status = N'pending' AND expires_at < :now
                    """)
                    .param("now", Timestamp.from(now))
                    .update();
        } catch (RuntimeException ignored) {
            // Non-fatal cleanup
        }

        String rawCode = generateCode();
        String codeHash = sha256Hex(rawCode);
        String pollSecret = generateOpaqueToken();
        String pollHash = sha256Hex(pollSecret);

        db.sql("""
                INSERT INTO dbo.tv_pairing_sessions (
                    pairing_code_hash, poll_secret_hash, device_label, device_platform,
                    status, expires_at, client_ip, created_at
                )
                VALUES (
                    :codeHash, :pollHash, :label, :platform,
                    N'pending', :expiresAt, :ip, :now
                )
                """)
                .param("codeHash", codeHash)
                .param("pollHash", pollHash)
                .param("label", cleanOptional(deviceLabel, 120))
                .param("platform", cleanOptional(devicePlatform, 40))
                .param("expiresAt", Timestamp.from(expiresAt))
                .param("ip", cleanOptional(clientIp, 64))
                .param("now", Timestamp.from(now))
                .update();

        return new StartedTvPairing(formatCode(rawCode), pollSecret, expiresAt);
    }

    /**
     * Claims a pending central TV pairing code from an authenticated district admin session:
     * creates a paired {@code tv_signage} row in the district's {@code dbo.kiosk_stations}, and writes
     * the one-time handoff payload into {@code ops.dbo.tv_pairing_sessions}.
     */
    public ClaimedTvResult claimPairing(
            DataSource districtDs,
            String districtSlug,
            String districtName,
            String districtBaseUrl,
            long adminUserId,
            long schoolId,
            Long deckId,
            String rawPairingCode,
            String rawStationName,
            String rawRoomLabel) {
        Objects.requireNonNull(districtDs, "districtDs");
        DataSource ops = requireOps();

        String normalizedCode = normalizeCode(rawPairingCode);
        if (normalizedCode.length() != CODE_LENGTH) {
            throw new IllegalArgumentException("Enter the 6-character pairing code shown on the TV screen.");
        }
        String codeHash = sha256Hex(normalizedCode);
        Instant now = clock.instant();

        JdbcClient opsDb = JdbcClient.create(ops);
        record PendingRow(long id, String status, Instant expiresAt, String deviceLabel) {}
        Optional<PendingRow> pendingOpt = opsDb.sql("""
                SELECT id, status, expires_at, device_label
                FROM dbo.tv_pairing_sessions
                WHERE pairing_code_hash = :codeHash
                """)
                .param("codeHash", codeHash)
                .query((rs, n) -> new PendingRow(
                        rs.getLong("id"),
                        rs.getString("status"),
                        rs.getTimestamp("expires_at").toInstant(),
                        rs.getString("device_label")))
                .optional();

        if (pendingOpt.isEmpty()) {
            throw new IllegalArgumentException("Pairing code was not found. Check the TV screen and try again.");
        }
        PendingRow pending = pendingOpt.get();
        if (!"pending".equals(pending.status()) || !pending.expiresAt().isAfter(now)) {
            throw new IllegalArgumentException("That pairing code has expired or was already claimed. Refresh the TV screen for a new code.");
        }

        JdbcClient distDb = JdbcClient.create(districtDs);
        String schoolName = distDb.sql("SELECT TOP (1) name FROM dbo.schools WHERE id = :schoolId")
                .param("schoolId", schoolId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Selected school was not found."));

        Long resolvedDeckId = (deckId != null && deckId > 0) ? deckId : null;
        if (resolvedDeckId != null) {
            Integer deckExists = distDb.sql("SELECT COUNT(*) FROM dbo.signage_decks WHERE id = :deckId")
                    .param("deckId", resolvedDeckId)
                    .query(Integer.class)
                    .single();
            if (deckExists == null || deckExists == 0) {
                throw new IllegalArgumentException("Selected slide deck was not found. Choose another deck or School default.");
            }
        }

        String stationName = cleanOptional(rawStationName, 120);
        if (stationName == null) {
            stationName = cleanOptional(pending.deviceLabel(), 120);
        }
        if (stationName == null) {
            stationName = schoolName + " TV Display";
        }
        String roomLabel = cleanOptional(rawRoomLabel, 40);

        String rawDeviceToken = generateOpaqueToken();
        String deviceTokenHash = sha256Hex(rawDeviceToken);

        KeyHolder kh = new GeneratedKeyHolder();
        distDb.sql("""
                INSERT INTO dbo.kiosk_stations (
                    school_id, station_name, kiosk_mode, room_label,
                    device_token_hash, status, paired_at, last_seen_at,
                    created_by_user_id, created_at, signage_deck_id
                )
                VALUES (
                    :schoolId, :stationName, :mode, :roomLabel,
                    :tokenHash, N'paired', :now, :now,
                    :adminId, :now, :deckId
                )
                """)
                .param("schoolId", schoolId)
                .param("stationName", stationName)
                .param("mode", KioskMode.TV_SIGNAGE.key())
                .param("roomLabel", roomLabel)
                .param("tokenHash", deviceTokenHash)
                .param("now", Timestamp.from(now))
                .param("adminId", adminUserId)
                .param("deckId", deckId)
                .update(kh);
        Number key = kh.getKey();
        if (key == null) {
            throw new IllegalStateException("Failed to create paired TV signage station.");
        }
        long stationId = key.longValue();

        int updated = opsDb.sql("""
                UPDATE dbo.tv_pairing_sessions
                SET status = N'claimed',
                    claimed_district_slug = :slug,
                    claimed_district_name = :distName,
                    claimed_district_base_url = :baseUrl,
                    claimed_school_id = :schoolId,
                    claimed_school_name = :schoolName,
                    claimed_station_id = :stationId,
                    claimed_by_user_id = :adminId,
                    handoff_device_token = :token,
                    claimed_at = :now
                WHERE id = :id AND status = N'pending' AND expires_at > :now
                """)
                .param("slug", cleanOptional(districtSlug, 63))
                .param("distName", cleanOptional(districtName, 160))
                .param("baseUrl", cleanOptional(districtBaseUrl, 300))
                .param("schoolId", schoolId)
                .param("schoolName", cleanOptional(schoolName, 160))
                .param("stationId", stationId)
                .param("adminId", adminUserId)
                .param("token", rawDeviceToken)
                .param("now", Timestamp.from(now))
                .param("id", pending.id())
                .update();

        if (updated == 0) {
            throw new IllegalArgumentException("That pairing code was already claimed or expired.");
        }

        return new ClaimedTvResult(stationId, schoolId, schoolName, stationName, deckId);
    }

    /**
     * Polled every 3 seconds by the unconfigured TV device. On first poll after admin claim, returns the
     * district base URL + raw device token and immediately wipes {@code handoff_device_token} from {@code ops}.
     */
    public TvPairingPollResult pollPairing(String rawPollSecret) {
        if (rawPollSecret == null || rawPollSecret.isBlank()) {
            return TvPairingPollResult.expired();
        }
        DataSource ops = requireOps();
        JdbcClient opsDb = JdbcClient.create(ops);
        String pollHash = sha256Hex(rawPollSecret.trim());
        Instant now = clock.instant();

        record PollRow(
                long id,
                String status,
                Instant expiresAt,
                String districtSlug,
                String districtName,
                String districtBaseUrl,
                Long schoolId,
                String schoolName,
                Long stationId,
                String handoffToken) {}

        Optional<PollRow> rowOpt = opsDb.sql("""
                SELECT id, status, expires_at,
                       claimed_district_slug, claimed_district_name, claimed_district_base_url,
                       claimed_school_id, claimed_school_name, claimed_station_id, handoff_device_token
                FROM dbo.tv_pairing_sessions
                WHERE poll_secret_hash = :pollHash
                """)
                .param("pollHash", pollHash)
                .query((rs, n) -> {
                    long sId = rs.getLong("claimed_school_id");
                    Long schoolId = rs.wasNull() ? null : sId;
                    long stId = rs.getLong("claimed_station_id");
                    Long stationId = rs.wasNull() ? null : stId;
                    return new PollRow(
                            rs.getLong("id"),
                            rs.getString("status"),
                            rs.getTimestamp("expires_at").toInstant(),
                            rs.getString("claimed_district_slug"),
                            rs.getString("claimed_district_name"),
                            rs.getString("claimed_district_base_url"),
                            schoolId,
                            rs.getString("claimed_school_name"),
                            stationId,
                            rs.getString("handoff_device_token"));
                })
                .optional();

        if (rowOpt.isEmpty()) {
            return TvPairingPollResult.expired();
        }
        PollRow row = rowOpt.get();
        if ("pending".equals(row.status())) {
            if (!row.expiresAt().isAfter(now)) {
                opsDb.sql("UPDATE dbo.tv_pairing_sessions SET status = N'expired' WHERE id = :id AND status = N'pending'")
                        .param("id", row.id())
                        .update();
                return TvPairingPollResult.expired();
            }
            return TvPairingPollResult.pending();
        }
        if ("claimed".equals(row.status()) && row.handoffToken() != null && !row.handoffToken().isBlank()) {
            // One-time atomic handoff: transition to delivered and erase token from ops immediately!
            int delivered = opsDb.sql("""
                    UPDATE dbo.tv_pairing_sessions
                    SET status = N'delivered',
                        handoff_device_token = NULL,
                        delivered_at = :now
                    WHERE id = :id AND status = N'claimed'
                    """)
                    .param("now", Timestamp.from(now))
                    .param("id", row.id())
                    .update();
            if (delivered > 0) {
                return new TvPairingPollResult(
                        "claimed",
                        row.districtSlug(),
                        row.districtName(),
                        row.districtBaseUrl(),
                        row.schoolId(),
                        row.schoolName(),
                        row.stationId(),
                        row.handoffToken());
            }
        }
        return TvPairingPollResult.expired();
    }

    /**
     * Zero-touch MDM Managed App Config enrollment: redeems a building enrollment token to auto-pair
     * a fleet TV station in that school without touching a remote control.
     */
    public Optional<TvPairingPollResult> redeemMdmEnrollmentToken(
            DataSource districtDs,
            String districtSlug,
            String districtName,
            String districtBaseUrl,
            String rawMdmToken,
            String deviceLabel,
            String clientIp) {
        Objects.requireNonNull(districtDs, "districtDs");
        if (rawMdmToken == null || rawMdmToken.isBlank()) {
            return Optional.empty();
        }
        JdbcClient db = JdbcClient.create(districtDs);
        String tokenHash = sha256Hex(rawMdmToken.trim());
        Instant now = clock.instant();

        record MdmRow(long id, long schoolId, String schoolName, Long deckId, String label, Long createdBy) {}
        Optional<MdmRow> mdmOpt = db.sql("""
                SELECT t.id, t.school_id, s.name AS school_name, t.deck_id, t.label, t.created_by_user_id
                FROM dbo.signage_mdm_tokens t
                JOIN dbo.schools s ON s.id = t.school_id
                WHERE t.token_hash = :hash AND t.active = 1
                """)
                .param("hash", tokenHash)
                .query((rs, n) -> {
                    long dId = rs.getLong("deck_id");
                    Long deckId = rs.wasNull() ? null : dId;
                    long cb = rs.getLong("created_by_user_id");
                    Long createdBy = rs.wasNull() ? null : cb;
                    return new MdmRow(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            deckId,
                            rs.getString("label"),
                            createdBy);
                })
                .optional();

        if (mdmOpt.isEmpty()) {
            return Optional.empty();
        }
        MdmRow mdm = mdmOpt.get();
        long authorUserId = mdm.createdBy() != null
                ? mdm.createdBy()
                : db.sql("SELECT TOP (1) id FROM dbo.users ORDER BY id ASC").query(Long.class).single();

        String stationName = cleanOptional(deviceLabel, 120);
        if (stationName == null) {
            stationName = mdm.label() + " TV";
        }
        String rawDeviceToken = generateOpaqueToken();
        String deviceTokenHash = sha256Hex(rawDeviceToken);

        KeyHolder kh = new GeneratedKeyHolder();
        db.sql("""
                INSERT INTO dbo.kiosk_stations (
                    school_id, station_name, kiosk_mode, room_label,
                    device_token_hash, status, paired_at, last_seen_at, last_seen_ip,
                    created_by_user_id, created_at, signage_deck_id
                )
                VALUES (
                    :schoolId, :stationName, :mode, :roomLabel,
                    :tokenHash, N'paired', :now, :now, :ip,
                    :authorId, :now, :deckId
                )
                """)
                .param("schoolId", mdm.schoolId())
                .param("stationName", stationName)
                .param("mode", KioskMode.TV_SIGNAGE.key())
                .param("roomLabel", cleanOptional(mdm.label(), 40))
                .param("tokenHash", deviceTokenHash)
                .param("now", Timestamp.from(now))
                .param("ip", cleanOptional(clientIp, 64))
                .param("authorId", authorUserId)
                .param("deckId", mdm.deckId())
                .update(kh);

        long stationId = Objects.requireNonNull(kh.getKey()).longValue();
        db.sql("UPDATE dbo.signage_mdm_tokens SET last_used_at = :now WHERE id = :id")
                .param("now", Timestamp.from(now))
                .param("id", mdm.id())
                .update();

        return Optional.of(new TvPairingPollResult(
                "claimed",
                districtSlug,
                districtName,
                districtBaseUrl,
                mdm.schoolId(),
                mdm.schoolName(),
                stationId,
                rawDeviceToken));
    }

    private DataSource requireOps() {
        DataSource ops = opsDataSourceSupplier.get();
        if (ops == null) {
            throw new IllegalStateException("Central ops datasource is not configured for TV pairing.");
        }
        return ops;
    }

    private String generateCode() {
        StringBuilder sb = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            sb.append(CODE_ALPHABET.charAt(random.nextInt(CODE_ALPHABET.length())));
        }
        return sb.toString();
    }

    private String generateOpaqueToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String formatCode(String raw) {
        if (raw == null || raw.length() != CODE_LENGTH) {
            return raw == null ? "" : raw;
        }
        return raw.substring(0, 3) + "-" + raw.substring(3);
    }

    public static String normalizeCode(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT);
    }

    public static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String cleanOptional(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }
}
