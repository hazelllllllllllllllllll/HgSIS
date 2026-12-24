package org.hydrogen.domain.kiosk;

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
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.domain.kiosk.KioskStationModels.KioskStationView;
import org.hydrogen.domain.kiosk.KioskStationModels.PairedDeviceResult;
import org.hydrogen.domain.kiosk.KioskStationModels.PairingCodeIssued;
import org.hydrogen.domain.kiosk.KioskStationModels.ResolvedStation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

/**
 * Manages device-paired kiosk stations ({@code dbo.kiosk_stations}) so shared school devices run dedicated
 * single-mode kiosks without holding an authenticated staff user session.
 */
@Service
public class KioskStationService {

    /** 6-character unambiguous Crockford-style alphabet (omits 0, O, 1, I, L). */
    private static final String PAIRING_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";
    private static final int PAIRING_CODE_LEN = 6;
    private static final Duration PAIRING_CODE_TTL = Duration.ofMinutes(15);
    private static final Duration LAST_SEEN_TOUCH_INTERVAL = Duration.ofSeconds(60);

    private final SecureRandom random = new SecureRandom();
    private final Clock clock;

    @Autowired
    public KioskStationService() {
        this(Clock.systemUTC());
    }

    public KioskStationService(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public List<KioskStationView> listStations(DataSource ds, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient db = JdbcClient.create(ds);
        Instant now = clock.instant();
        String sql = """
                SELECT ks.id, ks.school_id, s.name AS school_name, ks.station_name, ks.kiosk_mode,
                       ks.room_label, ks.status,
                       CASE WHEN ks.exit_pin_hash IS NOT NULL THEN 1 ELSE 0 END AS has_exit_pin,
                       ks.pairing_code_hash, ks.pairing_code_expires_at,
                       ks.paired_at, ks.last_seen_at, ks.last_seen_ip,
                       ks.created_by_user_id, u.display_name AS created_by_name, ks.created_at
                FROM dbo.kiosk_stations ks
                JOIN dbo.schools s ON s.id = ks.school_id
                JOIN dbo.users u ON u.id = ks.created_by_user_id
                """ + (schoolIdFilter != null ? "WHERE ks.school_id = :schoolId " : "")
                + "ORDER BY CASE ks.status WHEN N'paired' THEN 0 WHEN N'locked' THEN 1 WHEN N'pending' THEN 2 ELSE 3 END, ks.id DESC";
        var spec = db.sql(sql);
        if (schoolIdFilter != null) {
            spec = spec.param("schoolId", schoolIdFilter);
        }
        return spec.query((rs, rowNum) -> mapView(rs, now)).list();
    }

    public Optional<KioskStationView> findStation(DataSource ds, long stationId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient db = JdbcClient.create(ds);
        Instant now = clock.instant();
        return db.sql("""
                SELECT ks.id, ks.school_id, s.name AS school_name, ks.station_name, ks.kiosk_mode,
                       ks.room_label, ks.status,
                       CASE WHEN ks.exit_pin_hash IS NOT NULL THEN 1 ELSE 0 END AS has_exit_pin,
                       ks.pairing_code_hash, ks.pairing_code_expires_at,
                       ks.paired_at, ks.last_seen_at, ks.last_seen_ip,
                       ks.created_by_user_id, u.display_name AS created_by_name, ks.created_at
                FROM dbo.kiosk_stations ks
                JOIN dbo.schools s ON s.id = ks.school_id
                JOIN dbo.users u ON u.id = ks.created_by_user_id
                WHERE ks.id = :id
                """)
                .param("id", stationId)
                .query((rs, rowNum) -> mapView(rs, now))
                .optional();
    }

    public PairingCodeIssued createStation(
            DataSource ds,
            long adminUserId,
            long schoolId,
            String rawStationName,
            KioskMode mode,
            String rawRoomLabel,
            String optionalExitPin) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(mode, "mode");
        String stationName = cleanRequired(rawStationName, "Station name", 120);
        String roomLabel = cleanOptional(rawRoomLabel, 40);
        String exitPin = cleanOptionalPin(optionalExitPin);

        String pinSalt = null;
        String pinHash = null;
        if (exitPin != null) {
            pinSalt = randomHex(16);
            pinHash = sha256Hex(pinSalt + ":" + exitPin);
        }

        String rawCode = generatePairingCode();
        String codeHash = sha256Hex(rawCode);
        Instant now = clock.instant();
        Instant expiresAt = now.plus(PAIRING_CODE_TTL);

        JdbcClient db = JdbcClient.create(ds);
        KeyHolder keys = new GeneratedKeyHolder();
        db.sql("""
                INSERT INTO dbo.kiosk_stations (
                    school_id, station_name, kiosk_mode, room_label,
                    pairing_code_hash, pairing_code_expires_at,
                    exit_pin_salt, exit_pin_hash,
                    status, created_by_user_id, created_at
                ) VALUES (
                    :schoolId, :stationName, :mode, :roomLabel,
                    :codeHash, :expiresAt,
                    :pinSalt, :pinHash,
                    N'pending', :createdBy, :createdAt
                )
                """)
                .param("schoolId", schoolId)
                .param("stationName", stationName)
                .param("mode", mode.key())
                .param("roomLabel", roomLabel)
                .param("codeHash", codeHash)
                .param("expiresAt", Timestamp.from(expiresAt))
                .param("pinSalt", pinSalt)
                .param("pinHash", pinHash)
                .param("createdBy", adminUserId)
                .param("createdAt", Timestamp.from(now))
                .update(keys, "id");

        long id = Objects.requireNonNull(keys.getKey(), "generated station id").longValue();
        KioskStationView view = findStation(ds, id).orElseThrow();
        return new PairingCodeIssued(view, formatPairingCode(rawCode), expiresAt);
    }

    public PairingCodeIssued reissuePairingCode(DataSource ds, long stationId, long adminUserId) {
        Objects.requireNonNull(ds, "ds");
        String rawCode = generatePairingCode();
        String codeHash = sha256Hex(rawCode);
        Instant now = clock.instant();
        Instant expiresAt = now.plus(PAIRING_CODE_TTL);

        JdbcClient db = JdbcClient.create(ds);
        int updated = db.sql("""
                UPDATE dbo.kiosk_stations
                SET device_token_hash = NULL,
                    pairing_code_hash = :codeHash,
                    pairing_code_expires_at = :expiresAt,
                    status = N'pending',
                    revoked_at = NULL,
                    revoked_by_user_id = NULL,
                    created_by_user_id = :adminUserId
                WHERE id = :id
                """)
                .param("codeHash", codeHash)
                .param("expiresAt", Timestamp.from(expiresAt))
                .param("adminUserId", adminUserId)
                .param("id", stationId)
                .update();
        if (updated == 0) {
            throw new IllegalArgumentException("We couldn't find that kiosk station.");
        }
        KioskStationView view = findStation(ds, stationId).orElseThrow();
        return new PairingCodeIssued(view, formatPairingCode(rawCode), expiresAt);
    }

    public Optional<PairedDeviceResult> pairDevice(DataSource ds, String rawPairingCode, String clientIp) {
        Objects.requireNonNull(ds, "ds");
        String normalized = normalizePairingCode(rawPairingCode);
        if (normalized.length() != PAIRING_CODE_LEN) {
            return Optional.empty();
        }
        String codeHash = sha256Hex(normalized);
        Instant now = clock.instant();
        JdbcClient db = JdbcClient.create(ds);

        Optional<Long> stationIdOpt = db.sql("""
                SELECT TOP (1) id
                FROM dbo.kiosk_stations
                WHERE pairing_code_hash = :codeHash
                  AND pairing_code_expires_at > :now
                  AND status = N'pending'
                ORDER BY id DESC
                """)
                .param("codeHash", codeHash)
                .param("now", Timestamp.from(now))
                .query(Long.class)
                .optional();

        if (stationIdOpt.isEmpty()) {
            return Optional.empty();
        }
        long stationId = stationIdOpt.get();
        String rawDeviceToken = generateDeviceToken();
        String tokenHash = sha256Hex(rawDeviceToken);

        int updated = db.sql("""
                UPDATE dbo.kiosk_stations
                SET device_token_hash = :tokenHash,
                    pairing_code_hash = NULL,
                    pairing_code_expires_at = NULL,
                    status = N'paired',
                    paired_at = :now,
                    last_seen_at = :now,
                    last_seen_ip = :ip
                WHERE id = :id
                  AND pairing_code_hash = :codeHash
                  AND status = N'pending'
                """)
                .param("tokenHash", tokenHash)
                .param("now", Timestamp.from(now))
                .param("ip", cleanOptional(clientIp, 64))
                .param("id", stationId)
                .param("codeHash", codeHash)
                .update();

        if (updated == 0) {
            return Optional.empty();
        }
        KioskStationView view = findStation(ds, stationId).orElseThrow();
        return Optional.of(new PairedDeviceResult(view, rawDeviceToken));
    }

    public Optional<ResolvedStation> resolveByDeviceToken(DataSource ds, String rawToken, String clientIp) {
        Objects.requireNonNull(ds, "ds");
        if (rawToken == null || rawToken.isBlank() || rawToken.length() > 128) {
            return Optional.empty();
        }
        String tokenHash = sha256Hex(rawToken.trim());
        JdbcClient db = JdbcClient.create(ds);
        Instant now = clock.instant();

        record Row(ResolvedStation station, Instant lastSeenAt) {}

        Optional<Row> found = db.sql("""
                SELECT ks.id, ks.school_id, s.name AS school_name, d.name AS district_name,
                       ks.station_name, ks.kiosk_mode, ks.room_label, ks.status,
                       CASE WHEN ks.exit_pin_hash IS NOT NULL THEN 1 ELSE 0 END AS has_exit_pin,
                       ks.created_by_user_id, ks.last_seen_at
                FROM dbo.kiosk_stations ks
                JOIN dbo.schools s ON s.id = ks.school_id
                JOIN dbo.districts d ON d.id = s.district_id
                WHERE ks.device_token_hash = :tokenHash
                  AND ks.status IN (N'paired', N'locked')
                """)
                .param("tokenHash", tokenHash)
                .query((rs, rowNum) -> {
                    KioskMode mode = KioskMode.fromKey(rs.getString("kiosk_mode")).orElse(KioskMode.VISITORS);
                    Timestamp lastSeen = rs.getTimestamp("last_seen_at");
                    return new Row(
                            new ResolvedStation(
                                    rs.getLong("id"),
                                    rs.getLong("school_id"),
                                    rs.getString("school_name"),
                                    rs.getString("district_name"),
                                    rs.getString("station_name"),
                                    mode,
                                    rs.getString("room_label"),
                                    rs.getString("status"),
                                    rs.getInt("has_exit_pin") == 1,
                                    rs.getLong("created_by_user_id")),
                            lastSeen != null ? lastSeen.toInstant() : null);
                })
                .optional();

        if (found.isEmpty()) {
            return Optional.empty();
        }
        Row row = found.get();
        if (row.lastSeenAt() == null || Duration.between(row.lastSeenAt(), now).compareTo(LAST_SEEN_TOUCH_INTERVAL) >= 0) {
            db.sql("UPDATE dbo.kiosk_stations SET last_seen_at = :now, last_seen_ip = :ip WHERE id = :id")
                    .param("now", Timestamp.from(now))
                    .param("ip", cleanOptional(clientIp, 64))
                    .param("id", row.station().id())
                    .update();
        }
        return Optional.of(row.station());
    }

    public void setLocked(DataSource ds, long stationId, boolean locked) {
        Objects.requireNonNull(ds, "ds");
        String target = locked ? KioskStationModels.STATUS_LOCKED : KioskStationModels.STATUS_PAIRED;
        JdbcClient.create(ds).sql("""
                UPDATE dbo.kiosk_stations
                SET status = :status
                WHERE id = :id
                  AND status IN (N'paired', N'locked')
                """)
                .param("status", target)
                .param("id", stationId)
                .update();
    }

    public void revokeStation(DataSource ds, long stationId, long adminUserId) {
        Objects.requireNonNull(ds, "ds");
        Instant now = clock.instant();
        JdbcClient.create(ds).sql("""
                UPDATE dbo.kiosk_stations
                SET status = N'revoked',
                    device_token_hash = NULL,
                    pairing_code_hash = NULL,
                    pairing_code_expires_at = NULL,
                    revoked_at = :now,
                    revoked_by_user_id = :adminUserId
                WHERE id = :id
                """)
                .param("now", Timestamp.from(now))
                .param("adminUserId", adminUserId)
                .param("id", stationId)
                .update();
    }

    public boolean unpairDevice(DataSource ds, String rawToken, String optionalPin) {
        Objects.requireNonNull(ds, "ds");
        if (rawToken == null || rawToken.isBlank()) {
            return false;
        }
        String tokenHash = sha256Hex(rawToken.trim());
        JdbcClient db = JdbcClient.create(ds);

        record PinRow(long id, String salt, String hash) {}
        Optional<PinRow> rowOpt = db.sql("""
                SELECT id, exit_pin_salt, exit_pin_hash
                FROM dbo.kiosk_stations
                WHERE device_token_hash = :tokenHash
                  AND status IN (N'paired', N'locked')
                """)
                .param("tokenHash", tokenHash)
                .query((rs, rowNum) -> new PinRow(
                        rs.getLong("id"),
                        rs.getString("exit_pin_salt"),
                        rs.getString("exit_pin_hash")))
                .optional();

        if (rowOpt.isEmpty()) {
            return false;
        }
        PinRow row = rowOpt.get();
        if (row.hash() != null && !row.hash().isBlank()) {
            String candidate = optionalPin == null ? "" : optionalPin.trim();
            if (candidate.isEmpty()) {
                return false;
            }
            String actualHash = sha256Hex(row.salt() + ":" + candidate);
            if (!MessageDigest.isEqual(
                    actualHash.getBytes(StandardCharsets.UTF_8),
                    row.hash().getBytes(StandardCharsets.UTF_8))) {
                return false;
            }
        }

        db.sql("""
                UPDATE dbo.kiosk_stations
                SET status = N'pending',
                    device_token_hash = NULL
                WHERE id = :id
                """)
                .param("id", row.id())
                .update();
        return true;
    }

    private KioskStationView mapView(java.sql.ResultSet rs, Instant now) throws java.sql.SQLException {
        KioskMode mode = KioskMode.fromKey(rs.getString("kiosk_mode")).orElse(KioskMode.VISITORS);
        Timestamp expiresTs = rs.getTimestamp("pairing_code_expires_at");
        Instant expiresAt = expiresTs != null ? expiresTs.toInstant() : null;
        String codeHash = rs.getString("pairing_code_hash");
        boolean hasActiveCode = codeHash != null && expiresAt != null && expiresAt.isAfter(now);
        Timestamp pairedTs = rs.getTimestamp("paired_at");
        Timestamp lastSeenTs = rs.getTimestamp("last_seen_at");
        Timestamp createdTs = rs.getTimestamp("created_at");
        return new KioskStationView(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getString("station_name"),
                mode,
                rs.getString("room_label"),
                rs.getString("status"),
                rs.getInt("has_exit_pin") == 1,
                hasActiveCode,
                expiresAt,
                pairedTs != null ? pairedTs.toInstant() : null,
                lastSeenTs != null ? lastSeenTs.toInstant() : null,
                rs.getString("last_seen_ip"),
                rs.getLong("created_by_user_id"),
                rs.getString("created_by_name"),
                createdTs != null ? createdTs.toInstant() : now);
    }

    private String generatePairingCode() {
        StringBuilder sb = new StringBuilder(PAIRING_CODE_LEN);
        for (int i = 0; i < PAIRING_CODE_LEN; i++) {
            sb.append(PAIRING_ALPHABET.charAt(random.nextInt(PAIRING_ALPHABET.length())));
        }
        return sb.toString();
    }

    private String generateDeviceToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String randomHex(int byteCount) {
        byte[] bytes = new byte[byteCount];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    public static String normalizePairingCode(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = Character.toUpperCase(raw.charAt(i));
            if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    public static String formatPairingCode(String normalized6) {
        if (normalized6 == null || normalized6.length() != 6) {
            return normalized6 == null ? "" : normalized6;
        }
        return normalized6.substring(0, 3) + "-" + normalized6.substring(3);
    }

    private static String cleanRequired(String raw, String field, int maxLen) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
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

    private static String cleanOptionalPin(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (!trimmed.matches("\\d{4,8}")) {
            throw new IllegalArgumentException("Exit PIN must be 4 to 8 digits.");
        }
        return trimmed;
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
