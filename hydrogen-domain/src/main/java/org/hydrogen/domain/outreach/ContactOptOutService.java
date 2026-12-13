package org.hydrogen.domain.outreach;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Manages TCPA / CTIA {@code STOP} and manual staff opt-outs per {@code (channel, normalizedDestination)}
 * in {@code dbo.sms_opt_outs} (audited via {@code trg_sms_opt_outs_record_changes} under
 * {@link org.hydrogen.db.audit.ActorContextConnection}) and keeps {@code dbo.guardians.sms_opted_out_at}
 * synchronized for SMS numbers.
 */
public class ContactOptOutService {

    public static final String SOURCE_INBOUND_STOP = "inbound_stop";
    public static final String SOURCE_INBOUND_START = "inbound_start";
    public static final String SOURCE_STAFF_OVERRIDE = "staff_override";

    private static final String VOICE_PREFIX = "voice:";
    private static final String EMAIL_PREFIX = "email:";
    private static final String EMAIL_HASH_PREFIX = "email#";
    private static final int MAX_KEY_LENGTH = 30;

    private static final Set<String> STOP_KEYWORDS =
            Set.of("STOP", "STOPALL", "UNSUBSCRIBE", "CANCEL", "END", "QUIT");
    private static final Set<String> START_KEYWORDS =
            Set.of("START", "YES", "UNSTOP");

    /** Records an opt-out for {@code (channel, rawDestination)}. */
    public ServiceResult<ContactOptOutEntry> recordOptOut(
            DataSource ds,
            Long actorUserId,
            OutreachChannel channel,
            String rawDestination,
            String source,
            String keyword) {
        Objects.requireNonNull(ds, "ds");
        if (channel == null) {
            return ServiceResult.failed("channel", "Select a channel.");
        }
        Optional<String> normalizedOpt = OutreachDestinationNormalizer.normalize(channel, rawDestination);
        if (normalizedOpt.isEmpty()) {
            return ServiceResult.failed("destination",
                    channel == OutreachChannel.EMAIL
                            ? "Enter a valid email address."
                            : "Enter a valid phone number.");
        }
        String normalized = normalizedOpt.get();
        String storageKey = storageKey(channel, normalized);
        String dbSource = normalizeOptOutSource(source, true);
        String cleanKeyword = sanitizeKeyword(keyword, channel == OutreachChannel.SMS ? "STOP" : "OPT_OUT");

        ContactOptOutEntry saved = OutreachDb.audited(ds, actorUserId, () -> {
            JdbcClient jdbc = JdbcClient.create(ds);
            upsertOptOutRow(jdbc, storageKey, true, dbSource, cleanKeyword);
            if (channel == OutreachChannel.SMS) {
                syncGuardianSmsOptOut(jdbc, normalized, true);
            } else if (channel == OutreachChannel.EMAIL && storageKey.startsWith(EMAIL_HASH_PREFIX)) {
                syncGuardianLinkEmailFlag(jdbc, normalized, true);
            }
            return findByStorageKey(jdbc, storageKey, normalized).orElseThrow();
        });
        return ServiceResult.ok(saved);
    }

    /** Revokes an opt-out (re-subscribes) for {@code (channel, rawDestination)}. */
    public ServiceResult<ContactOptOutEntry> revokeOptOut(
            DataSource ds,
            Long actorUserId,
            OutreachChannel channel,
            String rawDestination,
            String source,
            String keyword) {
        Objects.requireNonNull(ds, "ds");
        if (channel == null) {
            return ServiceResult.failed("channel", "Select a channel.");
        }
        Optional<String> normalizedOpt = OutreachDestinationNormalizer.normalize(channel, rawDestination);
        if (normalizedOpt.isEmpty()) {
            return ServiceResult.failed("destination",
                    channel == OutreachChannel.EMAIL
                            ? "Enter a valid email address."
                            : "Enter a valid phone number.");
        }
        String normalized = normalizedOpt.get();
        String storageKey = storageKey(channel, normalized);
        String dbSource = normalizeOptOutSource(source, false);
        String cleanKeyword = sanitizeKeyword(keyword, channel == OutreachChannel.SMS ? "START" : "OPT_IN");

        ContactOptOutEntry saved = OutreachDb.audited(ds, actorUserId, () -> {
            JdbcClient jdbc = JdbcClient.create(ds);
            upsertOptOutRow(jdbc, storageKey, false, dbSource, cleanKeyword);
            if (channel == OutreachChannel.SMS) {
                syncGuardianSmsOptOut(jdbc, normalized, false);
            } else if (channel == OutreachChannel.EMAIL && storageKey.startsWith(EMAIL_HASH_PREFIX)) {
                syncGuardianLinkEmailFlag(jdbc, normalized, false);
            }
            return findByStorageKey(jdbc, storageKey, normalized).orElseThrow();
        });
        return ServiceResult.ok(saved);
    }

    /**
     * Handles an inbound SMS keyword ({@code STOP}, {@code START}, etc.) and updates the district's
     * carrier opt-out table if the keyword is a recognized CTIA opt-out/opt-in command.
     */
    public boolean processInboundSmsKeyword(DataSource ds, String rawFromPhone, String rawBody) {
        Objects.requireNonNull(ds, "ds");
        if (rawBody == null) {
            return false;
        }
        String keyword = rawBody.trim().toUpperCase(Locale.ROOT);
        if (STOP_KEYWORDS.contains(keyword)) {
            return recordOptOut(ds, null, OutreachChannel.SMS, rawFromPhone, SOURCE_INBOUND_STOP, keyword).ok();
        }
        if (START_KEYWORDS.contains(keyword)) {
            return revokeOptOut(ds, null, OutreachChannel.SMS, rawFromPhone, SOURCE_INBOUND_START, keyword).ok();
        }
        return false;
    }

    /**
     * Returns {@code true} when {@code rawOrNormalizedDestination} is currently opted out on {@code channel}.
     */
    public boolean isOptedOut(DataSource ds, OutreachChannel channel, String rawOrNormalizedDestination) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(channel, "channel");
        Optional<String> normalizedOpt = OutreachDestinationNormalizer.normalize(channel, rawOrNormalizedDestination);
        if (normalizedOpt.isEmpty()) {
            return false;
        }
        String normalized = normalizedOpt.get();
        JdbcClient jdbc = JdbcClient.create(ds);
        String key = storageKey(channel, normalized);
        Optional<Boolean> ledgerState = jdbc.sql("SELECT opted_out FROM dbo.sms_opt_outs WHERE phone_e164 = ?")
                .param(key)
                .query(Boolean.class)
                .optional();
        if (ledgerState.isPresent()) {
            return ledgerState.get();
        }
        if (channel == OutreachChannel.SMS) {
            return hasGuardianSmsOptOutTimestamp(jdbc, normalized);
        }
        return false;
    }

    /**
     * Loads all active opt-out storage keys in one query for fast batch evaluation across a broadcast,
     * supplemented by any guardians with {@code sms_opted_out_at IS NOT NULL}.
     */
    public Set<String> loadActiveOptOutKeys(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        Map<String, Boolean> ledger = new LinkedHashMap<>();
        jdbc.sql("SELECT phone_e164, opted_out FROM dbo.sms_opt_outs")
                .query((rs, n) -> {
                    ledger.put(rs.getString("phone_e164").toLowerCase(Locale.ROOT), rs.getBoolean("opted_out"));
                    return null;
                })
                .list();

        Set<String> active = new LinkedHashSet<>();
        ledger.forEach((k, optedOut) -> {
            if (Boolean.TRUE.equals(optedOut)) {
                active.add(k);
            }
        });

        // Include guardians who have sms_opted_out_at set unless explicitly re-opted-in in sms_opt_outs.
        jdbc.sql("""
                SELECT phone_mobile, phone_home, phone_work
                FROM dbo.guardians
                WHERE sms_opted_out_at IS NOT NULL
                """)
                .query((rs, n) -> {
                    for (String raw : new String[] {
                        rs.getString("phone_mobile"),
                        rs.getString("phone_home"),
                        rs.getString("phone_work")
                    }) {
                        OutreachDestinationNormalizer.normalizePhone(raw).ifPresent(e164 -> {
                            String lowerKey = e164.toLowerCase(Locale.ROOT);
                            if (!ledger.containsKey(lowerKey)) {
                                active.add(lowerKey);
                            }
                        });
                    }
                    return null;
                })
                .list();
        return Set.copyOf(active);
    }

    public boolean isOptedOutInSnapshot(Set<String> activeOptOutKeys, OutreachChannel channel, String normalizedDest) {
        Objects.requireNonNull(activeOptOutKeys, "activeOptOutKeys");
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(normalizedDest, "normalizedDest");
        return activeOptOutKeys.contains(storageKey(channel, normalizedDest).toLowerCase(Locale.ROOT));
    }

    /** Lists opt-out ledger entries ordered by most recently updated first. */
    public List<ContactOptOutEntry> listOptOuts(DataSource ds, boolean activeOnly, int limit) {
        Objects.requireNonNull(ds, "ds");
        int capped = Math.max(1, Math.min(limit, 500));
        JdbcClient jdbc = JdbcClient.create(ds);

        Map<String, String> guardianEmailsByHash = loadGuardianEmailsByHashKey(jdbc);
        String sql = "SELECT TOP (" + capped + ") id, phone_e164, opted_out, source, last_keyword, updated_at "
                + "FROM dbo.sms_opt_outs"
                + (activeOnly ? " WHERE opted_out = 1" : "")
                + " ORDER BY updated_at DESC, id DESC";
        return jdbc.sql(sql)
                .query((rs, n) -> decodeRow(
                        rs.getLong("id"),
                        rs.getString("phone_e164"),
                        rs.getBoolean("opted_out"),
                        rs.getString("source"),
                        rs.getString("last_keyword"),
                        rs.getTimestamp("updated_at"),
                        guardianEmailsByHash))
                .list();
    }

    /**
     * Updates custody restriction and notification eligibility flags on {@code dbo.student_guardians.flags_json}
     * under {@link org.hydrogen.db.audit.ActorContextConnection} and records the change in {@code dbo.record_changes}.
     */
    public ServiceResult<Void> updateGuardianLinkContactPolicy(
            DataSource ds,
            long actorUserId,
            long studentGuardianId,
            boolean custodyRestricted,
            boolean receiveNotifications) {
        Objects.requireNonNull(ds, "ds");
        return OutreachDb.audited(ds, actorUserId, () -> {
            JdbcClient jdbc = JdbcClient.create(ds);
            Optional<String> existingFlags = jdbc.sql("SELECT flags_json FROM dbo.student_guardians WHERE id = ?")
                    .param(studentGuardianId)
                    .query(String.class)
                    .optional();
            if (existingFlags.isEmpty()) {
                return ServiceResult.failed(List.of(Problem.of("studentGuardianId", "Guardian link was not found.")));
            }
            String oldFlags = existingFlags.get();
            List<String> updated = new ArrayList<>();
            if (oldFlags != null && oldFlags.trim().startsWith("[")) {
                for (String flag : OutreachDb.parseStringList(oldFlags)) {
                    if (flag != null && !OutreachComplianceGuard.isCustodyOrNotificationFlag(flag)) {
                        updated.add(flag);
                    }
                }
            }
            if (custodyRestricted) {
                updated.add("custody_restricted");
            }
            if (!receiveNotifications) {
                updated.add("receive_notifications:0");
            }
            String newFlags = OutreachDb.writeJson(updated);
            jdbc.sql("UPDATE dbo.student_guardians SET flags_json = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")
                    .params(newFlags, studentGuardianId)
                    .update();
            if (!Objects.equals(oldFlags, newFlags)) {
                jdbc.sql("""
                        INSERT INTO dbo.record_changes
                            (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
                        VALUES (N'student_guardians', ?, 'UPDATE', N'flags_json', ?, ?, ?)
                        """)
                        .params(studentGuardianId, OutreachDb.text(oldFlags), newFlags, actorUserId)
                        .update();
            }
            return ServiceResult.ok(null);
        });
    }

    static String storageKey(OutreachChannel channel, String normalizedDestination) {
        return switch (channel) {
            case SMS -> normalizedDestination;
            case VOICE -> VOICE_PREFIX + normalizedDestination;
            case EMAIL -> {
                String direct = EMAIL_PREFIX + normalizedDestination;
                yield direct.length() <= MAX_KEY_LENGTH
                        ? direct
                        : EMAIL_HASH_PREFIX + OutreachDb.sha256HexPrefix(normalizedDestination, 24);
            }
        };
    }

    private static void upsertOptOutRow(
            JdbcClient jdbc, String storageKey, boolean optedOut, String source, String keyword) {
        int updated = jdbc.sql("""
                UPDATE dbo.sms_opt_outs
                SET opted_out = ?, source = ?, last_keyword = ?, updated_at = SYSUTCDATETIME()
                WHERE phone_e164 = ?
                """)
                .params(optedOut, source, OutreachDb.text(keyword), storageKey)
                .update();
        if (updated == 0) {
            OutreachDb.insertId(jdbc, """
                    INSERT INTO dbo.sms_opt_outs (phone_e164, opted_out, source, last_keyword, updated_at)
                    VALUES (?, ?, ?, ?, SYSUTCDATETIME())
                    """, storageKey, optedOut, source, OutreachDb.text(keyword));
        }
    }

    private static void syncGuardianSmsOptOut(JdbcClient jdbc, String e164Phone, boolean optedOut) {
        List<Long> matchingGuardianIds = new ArrayList<>();
        jdbc.sql("SELECT id, phone_mobile, phone_home, phone_work FROM dbo.guardians")
                .query((rs, n) -> {
                    long id = rs.getLong("id");
                    for (String raw : new String[] {
                        rs.getString("phone_mobile"),
                        rs.getString("phone_home"),
                        rs.getString("phone_work")
                    }) {
                        if (OutreachDestinationNormalizer.normalizePhone(raw)
                                .filter(e164Phone::equals)
                                .isPresent()) {
                            matchingGuardianIds.add(id);
                            break;
                        }
                    }
                    return null;
                })
                .list();
        for (Long id : matchingGuardianIds) {
            if (optedOut) {
                jdbc.sql("""
                        UPDATE dbo.guardians
                        SET sms_opted_out_at = COALESCE(sms_opted_out_at, SYSUTCDATETIME()),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """).param(id).update();
            } else {
                jdbc.sql("""
                        UPDATE dbo.guardians
                        SET sms_opted_out_at = NULL,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND sms_opted_out_at IS NOT NULL
                        """).param(id).update();
            }
        }
    }

    private static void syncGuardianLinkEmailFlag(JdbcClient jdbc, String normalizedEmail, boolean optedOut) {
        List<Long> linkIds = jdbc.sql("""
                SELECT sg.id, sg.flags_json
                FROM dbo.student_guardians sg
                JOIN dbo.guardians g ON g.id = sg.guardian_id
                WHERE LOWER(LTRIM(RTRIM(g.email))) = ?
                """)
                .param(normalizedEmail)
                .query((rs, n) -> Map.entry(rs.getLong("id"), rs.getString("flags_json")))
                .list()
                .stream()
                .filter(e -> e.getValue() != null && e.getValue().trim().startsWith("["))
                .map(e -> {
                    List<String> flags = new ArrayList<>(OutreachDb.parseStringList(e.getValue()));
                    flags.removeIf(f -> "opt_out_email".equalsIgnoreCase(f));
                    if (optedOut) {
                        flags.add("opt_out_email");
                    }
                    jdbc.sql("UPDATE dbo.student_guardians SET flags_json = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")
                            .params(OutreachDb.writeJson(flags), e.getKey())
                            .update();
                    return e.getKey();
                })
                .toList();
        Objects.requireNonNull(linkIds);
    }

    private static boolean hasGuardianSmsOptOutTimestamp(JdbcClient jdbc, String e164Phone) {
        List<Boolean> hits = jdbc.sql("""
                SELECT phone_mobile, phone_home, phone_work
                FROM dbo.guardians
                WHERE sms_opted_out_at IS NOT NULL
                """)
                .query((rs, n) -> {
                    for (String raw : new String[] {
                        rs.getString("phone_mobile"),
                        rs.getString("phone_home"),
                        rs.getString("phone_work")
                    }) {
                        if (OutreachDestinationNormalizer.normalizePhone(raw)
                                .filter(e164Phone::equals)
                                .isPresent()) {
                            return true;
                        }
                    }
                    return false;
                })
                .list();
        return hits.contains(true);
    }

    private static Optional<ContactOptOutEntry> findByStorageKey(
            JdbcClient jdbc, String storageKey, String resolvedDestination) {
        return jdbc.sql("""
                SELECT id, phone_e164, opted_out, source, last_keyword, updated_at
                FROM dbo.sms_opt_outs
                WHERE phone_e164 = ?
                """)
                .param(storageKey)
                .query((rs, n) -> {
                    ContactOptOutEntry decoded = decodeRow(
                            rs.getLong("id"),
                            rs.getString("phone_e164"),
                            rs.getBoolean("opted_out"),
                            rs.getString("source"),
                            rs.getString("last_keyword"),
                            rs.getTimestamp("updated_at"),
                            Map.of());
                    return new ContactOptOutEntry(
                            decoded.id(),
                            decoded.channel(),
                            resolvedDestination,
                            decoded.optedOut(),
                            decoded.source(),
                            decoded.lastKeyword(),
                            decoded.updatedAt());
                })
                .optional();
    }

    private static Map<String, String> loadGuardianEmailsByHashKey(JdbcClient jdbc) {
        Map<String, String> byHash = new LinkedHashMap<>();
        jdbc.sql("SELECT DISTINCT email FROM dbo.guardians WHERE email IS NOT NULL")
                .query(String.class)
                .list()
                .forEach(raw -> OutreachDestinationNormalizer.normalizeEmail(raw).ifPresent(email -> {
                    String key = storageKey(OutreachChannel.EMAIL, email);
                    if (key.startsWith(EMAIL_HASH_PREFIX)) {
                        byHash.put(key.toLowerCase(Locale.ROOT), email);
                    }
                }));
        return byHash;
    }

    private static ContactOptOutEntry decodeRow(
            long id,
            String rawKey,
            boolean optedOut,
            String source,
            String lastKeyword,
            Timestamp updatedTs,
            Map<String, String> guardianEmailsByHash) {
        Instant updatedAt = updatedTs == null ? Instant.EPOCH : updatedTs.toInstant();
        String lower = rawKey.toLowerCase(Locale.ROOT);
        if (lower.startsWith(VOICE_PREFIX)) {
            return new ContactOptOutEntry(
                    id, OutreachChannel.VOICE, rawKey.substring(VOICE_PREFIX.length()),
                    optedOut, source, lastKeyword, updatedAt);
        }
        if (lower.startsWith(EMAIL_PREFIX)) {
            return new ContactOptOutEntry(
                    id, OutreachChannel.EMAIL, rawKey.substring(EMAIL_PREFIX.length()).toLowerCase(Locale.ROOT),
                    optedOut, source, lastKeyword, updatedAt);
        }
        if (lower.startsWith(EMAIL_HASH_PREFIX)) {
            String resolved = guardianEmailsByHash.getOrDefault(lower, rawKey);
            return new ContactOptOutEntry(
                    id, OutreachChannel.EMAIL, resolved, optedOut, source, lastKeyword, updatedAt);
        }
        return new ContactOptOutEntry(id, OutreachChannel.SMS, rawKey, optedOut, source, lastKeyword, updatedAt);
    }

    private static String normalizeOptOutSource(String raw, boolean optingOut) {
        if (raw == null || raw.isBlank()) {
            return SOURCE_STAFF_OVERRIDE;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case SOURCE_INBOUND_STOP -> SOURCE_INBOUND_STOP;
            case SOURCE_INBOUND_START -> SOURCE_INBOUND_START;
            case SOURCE_STAFF_OVERRIDE -> SOURCE_STAFF_OVERRIDE;
            default -> optingOut && "carrier".equalsIgnoreCase(raw.trim())
                    ? SOURCE_INBOUND_STOP
                    : SOURCE_STAFF_OVERRIDE;
        };
    }

    private static String sanitizeKeyword(String keyword, String fallback) {
        String clean = OutreachDb.clean(keyword);
        if (clean == null) {
            return fallback;
        }
        return clean.length() <= 30 ? clean : clean.substring(0, 30);
    }
}
