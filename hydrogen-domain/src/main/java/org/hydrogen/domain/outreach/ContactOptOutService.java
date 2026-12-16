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
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.outreach.OutreachAccessService.SchoolScope;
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
            Set.of("STOP", "STOPALL", "UNSUBSCRIBE", "CANCEL", "END", "QUIT", "REVOKE", "OPTOUT");
    private static final List<String> NATURAL_STOP_PHRASES = List.of(
            "opt out", "stop texting", "please stop", "do not text", "dont text", "unsubscribe me", "remove me");
    private static final Set<String> START_KEYWORDS =
            Set.of("START", "YES", "UNSTOP");

    private final OutreachAccessService accessService;

    /**
     * A service with no access checks wired in: staff can record opt-outs but can never lift one (fail
     * closed). Production wiring uses {@link #ContactOptOutService(OutreachAccessService)}.
     */
    public ContactOptOutService() {
        this(null);
    }

    public ContactOptOutService(OutreachAccessService accessService) {
        this.accessService = accessService;
    }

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

    /**
     * Lifts an opt-out on behalf of staff. Needs {@code outreach.manage} or {@code outreach.district}; a bare
     * {@code outreach.use} clerk can record opt-outs but never lift one. A carrier {@code STOP}
     * ({@code source = 'inbound_stop'}) cannot be lifted by staff at all: only the subscriber replying
     * {@code START} does that, through {@link #processInboundSmsKeyword}. The {@code source} argument is
     * ignored for staff: whatever it says, the change is recorded as {@code staff_override}.
     *
     * @throws OutreachAccessDeniedException when the actor lacks the permission, or the row is a carrier STOP
     */
    public ServiceResult<ContactOptOutEntry> revokeOptOut(
            DataSource ds,
            Long actorUserId,
            OutreachChannel channel,
            String rawDestination,
            String source,
            String keyword) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId == null || actorUserId <= 0 || accessService == null) {
            throw new OutreachAccessDeniedException(
                    "Only a signed-in outreach manager can lift an opt-out.");
        }
        accessService.requireManageScope(ds, actorUserId);
        return revoke(ds, actorUserId, channel, rawDestination, SOURCE_STAFF_OVERRIDE, keyword, false);
    }

    private ServiceResult<ContactOptOutEntry> revoke(
            DataSource ds,
            Long actorUserId,
            OutreachChannel channel,
            String rawDestination,
            String dbSource,
            String keyword,
            boolean subscriberStart) {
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
        String cleanKeyword = sanitizeKeyword(keyword, channel == OutreachChannel.SMS ? "START" : "OPT_IN");

        ContactOptOutEntry saved = OutreachDb.audited(ds, actorUserId, () -> {
            JdbcClient jdbc = JdbcClient.create(ds);
            if (subscriberStart) {
                upsertOptOutRow(jdbc, storageKey, false, dbSource, cleanKeyword);
            } else {
                liftStaffOptOut(jdbc, storageKey, dbSource, cleanKeyword);
            }
            if (channel == OutreachChannel.SMS) {
                syncGuardianSmsOptOut(jdbc, normalized, false);
            } else if (channel == OutreachChannel.EMAIL && storageKey.startsWith(EMAIL_HASH_PREFIX)) {
                syncGuardianLinkEmailFlag(jdbc, normalized, false);
            }
            return findByStorageKey(jdbc, storageKey, normalized).orElseThrow();
        });
        return ServiceResult.ok(saved);
    }

    /** Convenience subscriber-initiated opt-out wrapper (e.g., voice DTMF 9 or inbound SMS revocation). */
    public ServiceResult<ContactOptOutEntry> optOut(
            DataSource ds, OutreachChannel channel, String rawDestination, String keyword) {
        return recordOptOut(ds, null, channel, rawDestination, SOURCE_INBOUND_STOP, keyword);
    }

    /**
     * Matches FCC 24-24 (47 CFR 64.1200(a)(10)) revocation keywords ({@code STOP}, {@code REVOKE},
     * {@code OPT OUT}, {@code OPTOUT}, {@code OPT-OUT}, etc.) and common natural-language revocation phrases.
     */
    public static Optional<String> matchStopKeyword(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            return Optional.empty();
        }
        String normalized = rawBody
                .replace("'", "")
                .replace("\u2019", "")
                .trim()
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9\\s]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (normalized.isEmpty()) {
            return Optional.empty();
        }
        int space = normalized.indexOf(' ');
        String firstWord = (space > 0 ? normalized.substring(0, space) : normalized).toUpperCase(Locale.ROOT);
        if (STOP_KEYWORDS.contains(firstWord)) {
            return Optional.of(firstWord);
        }
        if ("opt out".equals(normalized) || normalized.startsWith("opt out ")) {
            return Optional.of("OPT_OUT");
        }
        for (String phrase : NATURAL_STOP_PHRASES) {
            if (normalized.contains(phrase)) {
                return Optional.of("OPT_OUT");
            }
        }
        return Optional.empty();
    }

    /**
     * Handles an inbound SMS keyword or natural-language revocation phrase (CTIA + FCC 2025 47 CFR 64.1200(a)(10))
     * and updates the district's carrier opt-out table.
     */
    public boolean processInboundSmsKeyword(DataSource ds, String rawFromPhone, String rawBody) {
        Objects.requireNonNull(ds, "ds");
        if (rawBody == null || rawBody.isBlank()) {
            return false;
        }
        Optional<String> stopMatch = matchStopKeyword(rawBody);
        if (stopMatch.isPresent()) {
            return recordOptOut(ds, null, OutreachChannel.SMS, rawFromPhone, SOURCE_INBOUND_STOP, stopMatch.get()).ok();
        }
        String trimmed = rawBody.trim().toUpperCase(Locale.ROOT);
        int space = trimmed.indexOf(' ');
        String firstToken = (space > 0 ? trimmed.substring(0, space) : trimmed).replaceAll("[^A-Z]", "");
        if (START_KEYWORDS.contains(firstToken)) {
            return revoke(ds, null, OutreachChannel.SMS, rawFromPhone, SOURCE_INBOUND_START, firstToken, true).ok();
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

    /**
     * Lists opt-out ledger entries, most recently updated first, that the actor may see. A district-wide scope
     * sees the whole ledger. A school-scoped actor sees only entries for contacts of guardians linked to
     * students enrolled at their schools: the filter is applied in SQL before the row cap, so another school's
     * phone numbers and emails never leave the database. Only that school's guardians are read (never the whole
     * district), and only their contact details.
     */
    public List<ContactOptOutEntry> listOptOuts(DataSource ds, SchoolScope scope, boolean activeOnly, int limit) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(scope, "scope");
        if (scope.isNone()) {
            return List.of();
        }
        int capped = Math.max(1, Math.min(limit, 500));
        JdbcClient jdbc = JdbcClient.create(ds);

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("SELECT TOP (" + capped + ") id, phone_e164, opted_out, source, "
                + "last_keyword, updated_at FROM dbo.sms_opt_outs WHERE 1 = 1");
        Map<String, String> scopedEmailsByHash = Map.of();
        if (!scope.allowsDistrictWide()) {
            ScopedContacts contacts = loadScopedContacts(jdbc, scope.schoolIds());
            if (contacts.storageKeys().isEmpty()) {
                return List.of();
            }
            sql.append(" AND phone_e164 COLLATE Latin1_General_100_CI_AS IN "
                    + "(SELECT [value] COLLATE Latin1_General_100_CI_AS FROM OPENJSON(?))");
            params.add(OutreachDb.writeJson(new ArrayList<>(contacts.storageKeys())));
            scopedEmailsByHash = contacts.emailsByHashKey();
        }
        if (activeOnly) {
            sql.append(" AND opted_out = 1");
        }
        sql.append(" ORDER BY updated_at DESC, id DESC");

        List<RawLedgerRow> rows = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new RawLedgerRow(
                        rs.getLong("id"),
                        rs.getString("phone_e164"),
                        rs.getBoolean("opted_out"),
                        rs.getString("source"),
                        rs.getString("last_keyword"),
                        rs.getTimestamp("updated_at")))
                .list();

        // Long email addresses are stored as a hash. For a district-wide actor only the hashes on this page are
        // turned back into addresses, matched inside SQL Server, so no guardian email is ever loaded here.
        Map<String, String> emailsByHash = scopedEmailsByHash;
        if (scope.allowsDistrictWide()) {
            List<String> hashKeys = rows.stream()
                    .map(r -> r.key().toLowerCase(Locale.ROOT))
                    .filter(k -> k.startsWith(EMAIL_HASH_PREFIX))
                    .distinct()
                    .toList();
            emailsByHash = hashKeys.isEmpty() ? Map.of() : resolveHashedEmails(jdbc, hashKeys);
        }
        Map<String, String> resolver = emailsByHash;
        return rows.stream()
                .map(r -> decodeRow(r.id(), r.key(), r.optedOut(), r.source(), r.lastKeyword(), r.updatedAt(), resolver))
                .toList();
    }

    private record RawLedgerRow(long id, String key, boolean optedOut, String source, String lastKeyword,
            Timestamp updatedAt) {}

    private record ScopedContacts(Set<String> storageKeys, Map<String, String> emailsByHashKey) {}

    /** Ledger storage keys for every phone and email of guardians linked to students enrolled at {@code schoolIds}. */
    private static ScopedContacts loadScopedContacts(JdbcClient jdbc, Set<Long> schoolIds) {
        Set<String> keys = new LinkedHashSet<>();
        Map<String, String> emailsByHash = new LinkedHashMap<>();
        String placeholders = String.join(", ", schoolIds.stream().map(id -> "?").toList());
        jdbc.sql("""
                SELECT DISTINCT g.email, g.phone_mobile, g.phone_home, g.phone_work
                FROM dbo.student_guardians sg
                JOIN dbo.guardians g ON g.id = sg.guardian_id
                JOIN dbo.students s ON s.id = sg.student_id
                WHERE sg.ended_at IS NULL
                  AND s.status = N'active'
                  AND EXISTS (
                      SELECT 1
                      FROM dbo.enrollments e
                      WHERE e.student_id = s.id
                        AND e.end_date IS NULL
                        AND e.school_id IN (""" + placeholders + """
                      )
                  )
                """)
                .params(new ArrayList<Object>(schoolIds))
                .query((rs, n) -> {
                    for (String rawPhone : new String[] {
                        rs.getString("phone_mobile"), rs.getString("phone_home"), rs.getString("phone_work")
                    }) {
                        OutreachDestinationNormalizer.normalizePhone(rawPhone).ifPresent(e164 -> {
                            keys.add(storageKey(OutreachChannel.SMS, e164));
                            keys.add(storageKey(OutreachChannel.VOICE, e164));
                        });
                    }
                    OutreachDestinationNormalizer.normalizeEmail(rs.getString("email")).ifPresent(email -> {
                        String key = storageKey(OutreachChannel.EMAIL, email);
                        keys.add(key);
                        if (key.startsWith(EMAIL_HASH_PREFIX)) {
                            emailsByHash.put(key.toLowerCase(Locale.ROOT), email);
                        }
                    });
                    return null;
                })
                .list();
        return new ScopedContacts(keys, emailsByHash);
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
        // An active carrier STOP keeps its provenance when staff record the same number again, so the row
        // can never be re-labelled staff_override and then lifted by staff.
        int updated = jdbc.sql("""
                UPDATE dbo.sms_opt_outs
                SET opted_out = ?,
                    source = CASE WHEN ? = 1 AND opted_out = 1 AND source = N'inbound_stop'
                                  THEN source ELSE ? END,
                    last_keyword = ?, updated_at = SYSUTCDATETIME()
                WHERE phone_e164 = ?
                """)
                .params(optedOut, optedOut, source, OutreachDb.text(keyword), storageKey)
                .update();
        if (updated == 0) {
            OutreachDb.insertId(jdbc, """
                    INSERT INTO dbo.sms_opt_outs (phone_e164, opted_out, source, last_keyword, updated_at)
                    VALUES (?, ?, ?, ?, SYSUTCDATETIME())
                    """, storageKey, optedOut, source, OutreachDb.text(keyword));
        }
    }

    /**
     * Staff lift: the UPDATE itself refuses an active carrier STOP, so a STOP that lands between a check and
     * the write can never be overwritten.
     */
    private static void liftStaffOptOut(JdbcClient jdbc, String storageKey, String source, String keyword) {
        int updated = jdbc.sql("""
                UPDATE dbo.sms_opt_outs
                SET opted_out = 0, source = ?, last_keyword = ?, updated_at = SYSUTCDATETIME()
                WHERE phone_e164 = ?
                  AND NOT (opted_out = 1 AND source = N'inbound_stop')
                """)
                .params(source, OutreachDb.text(keyword), storageKey)
                .update();
        if (updated > 0) {
            return;
        }
        boolean exists = jdbc.sql("SELECT COUNT(*) FROM dbo.sms_opt_outs WHERE phone_e164 = ?")
                .param(storageKey)
                .query(Integer.class)
                .single() > 0;
        if (exists) {
            throw new OutreachAccessDeniedException(
                    "This number replied STOP to a carrier text. Staff cannot lift it: only the subscriber "
                            + "replying START can.");
        }
        OutreachDb.insertId(jdbc, """
                INSERT INTO dbo.sms_opt_outs (phone_e164, opted_out, source, last_keyword, updated_at)
                VALUES (?, 0, ?, ?, SYSUTCDATETIME())
                """, storageKey, source, OutreachDb.text(keyword));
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
                .filter(e -> e.getValue() != null && e.getValue().trim().startsWith("[")
                        && OutreachDb.parseStringListOrNull(e.getValue()) != null)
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

    /**
     * Finds the guardian email behind each hashed storage key ({@code email#<24 hex of SHA-256>}) by hashing in
     * SQL Server and returning only the matches. Only emails long enough to have been hashed are considered, and
     * only ASCII addresses can match (SHA-256 of the VARCHAR bytes equals SHA-256 of the UTF-8 bytes there); any
     * other key stays unresolved and is shown as stored.
     */
    private static Map<String, String> resolveHashedEmails(JdbcClient jdbc, List<String> hashKeys) {
        Map<String, String> byHash = new LinkedHashMap<>();
        jdbc.sql("""
                SELECT DISTINCT LOWER(LTRIM(RTRIM(g.email))) AS email,
                       N'email#' + LOWER(LEFT(CONVERT(VARCHAR(64),
                           HASHBYTES('SHA2_256', CAST(LOWER(LTRIM(RTRIM(g.email))) AS VARCHAR(320))), 2), 24)) AS hash_key
                FROM dbo.guardians g
                WHERE g.email IS NOT NULL
                  AND LEN(LTRIM(RTRIM(g.email))) > 24
                  AND N'email#' + LOWER(LEFT(CONVERT(VARCHAR(64),
                          HASHBYTES('SHA2_256', CAST(LOWER(LTRIM(RTRIM(g.email))) AS VARCHAR(320))), 2), 24))
                      IN (SELECT [value] FROM OPENJSON(?))
                """)
                .param(OutreachDb.writeJson(hashKeys))
                .query((rs, n) -> {
                    String hashKey = rs.getString("hash_key").toLowerCase(Locale.ROOT);
                    OutreachDestinationNormalizer.normalizeEmail(rs.getString("email"))
                            .ifPresent(email -> byHash.put(hashKey, email));
                    return null;
                })
                .list();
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
