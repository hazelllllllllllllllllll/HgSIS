package org.hydrogen.domain.substitute;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.domain.substitute.SubstituteModels.IssuedPass;
import org.hydrogen.domain.substitute.SubstituteModels.PassPreview;
import org.hydrogen.domain.substitute.SubstituteModels.PassState;
import org.hydrogen.domain.substitute.SubstituteModels.RedeemOutcome;
import org.hydrogen.domain.substitute.SubstituteModels.RedeemedPass;
import org.hydrogen.domain.substitute.SubstituteModels.Settings;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Tier-1 substitute Day Passes: issue, redeem, validate and revoke.
 *
 * <p>Secrets: an 8-character code from an unambiguous Base32 alphabet (printed {@code XXXX-XXXX}, 40 bits) and a
 * 256-bit URL-safe QR token. Both are stored ONLY as keyed HMAC-SHA256 hashes ({@link AuthSecrets#keyedHash} under
 * the purpose {@value SubstituteModels#PASS_HASH_PURPOSE}); the plaintext exists in the {@link IssuedPass} returned by
 * {@code issue} and nowhere else. The unhashed 4-character {@code code_prefix} is a display hint that also lets a
 * wrong guess be charged to the passes it could have been aimed at (a pass locks after
 * {@value SubstituteModels#MAX_FAILED_ATTEMPTS} wrong guesses).
 */
public class SubstituteDayPassService {

    private static final DateTimeFormatter DATE_LABEL = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US);
    private static final Duration MIN_PASS_LIFETIME = Duration.ofMinutes(30);

    private final Supplier<AuthSecrets> secrets;
    private final SubstituteAccessService access;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public SubstituteDayPassService(Supplier<AuthSecrets> secrets, SubstituteAccessService access, Clock clock) {
        this.secrets = Objects.requireNonNull(secrets, "secrets");
        this.access = Objects.requireNonNull(access, "access");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public SubstituteDayPassService(AuthSecrets secrets, SubstituteAccessService access) {
        this(() -> secrets, access, Clock.systemUTC());
    }

    // ---- Secrets ---------------------------------------------------------------------------------------------

    String newCode() {
        StringBuilder code = new StringBuilder(SubstituteModels.CODE_LENGTH);
        for (int i = 0; i < SubstituteModels.CODE_LENGTH; i++) {
            code.append(SubstituteModels.CODE_ALPHABET.charAt(random.nextInt(SubstituteModels.CODE_ALPHABET.length())));
        }
        return code.toString();
    }

    String newQrToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** Upper-cases, drops hyphens and spaces; null when the result is not 8 symbols of the alphabet. */
    public static String normalizeCode(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder out = new StringBuilder();
        for (char c : raw.toCharArray()) {
            if (c == '-' || Character.isWhitespace(c)) {
                continue;
            }
            out.append(Character.toUpperCase(c));
        }
        if (out.length() != SubstituteModels.CODE_LENGTH) {
            return null;
        }
        for (int i = 0; i < out.length(); i++) {
            if (SubstituteModels.CODE_ALPHABET.indexOf(out.charAt(i)) < 0) {
                return null;
            }
        }
        return out.toString();
    }

    byte[] hashCode(String normalizedCode) {
        return secrets.get().keyedHash(SubstituteModels.PASS_HASH_PURPOSE, "code|" + normalizedCode);
    }

    byte[] hashQrToken(String token) {
        return secrets.get().keyedHash(SubstituteModels.PASS_HASH_PURPOSE, "qr|" + token);
    }

    // ---- Issue -----------------------------------------------------------------------------------------------

    /**
     * Issues (or re-issues) the Day Pass of a {@code day_pass} assignment. A new pass atomically revokes every earlier
     * live pass of the assignment ({@code revoke_reason = 'reissued'}).
     *
     * @throws SecurityException if the actor lacks {@code substitutes.issue_pass} at the assignment's school
     */
    public IssuedPass issue(DataSource ds, long actorUserId, long assignmentId) {
        Objects.requireNonNull(ds, "ds");
        Long schoolId = JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.substitute_assignments WHERE id = ?")
                .param(assignmentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Coverage assignment not found."));
        if (!access.deskAccess(ds, actorUserId).can(SubstituteAccessService.PERM_ISSUE_PASS, schoolId)) {
            throw new SecurityException("Not authorized to issue substitute Day Passes at this school.");
        }
        return SubstituteDb.inTransaction(ds, actorUserId, jdbc -> issueInTransaction(ds, jdbc, actorUserId, assignmentId));
    }

    /** Issue inside an open transaction; the caller has already authorized the actor. */
    IssuedPass issueInTransaction(DataSource ds, JdbcClient jdbc, Long actorUserId, long assignmentId) {
        record Row(long schoolId, String tier, String status, LocalDate startsOn, LocalDate endsOn, String first,
                String last, String schoolName, String absentName) {}
        Row row = jdbc.sql("""
                        SELECT a.school_id, a.coverage_tier, a.status, a.starts_on, a.ends_on,
                               a.substitute_first_name, a.substitute_last_name, sc.name AS school_name,
                               absent.display_name AS absent_name
                        FROM dbo.substitute_assignments AS a
                        JOIN dbo.schools AS sc ON sc.id = a.school_id
                        JOIN dbo.users AS absent ON absent.id = a.absent_teacher_user_id
                        WHERE a.id = ?
                        """)
                .param(assignmentId)
                .query((rs, n) -> new Row(
                        rs.getLong("school_id"),
                        rs.getString("coverage_tier"),
                        rs.getString("status"),
                        rs.getObject("starts_on", LocalDate.class),
                        rs.getObject("ends_on", LocalDate.class),
                        rs.getString("substitute_first_name"),
                        rs.getString("substitute_last_name"),
                        rs.getString("school_name"),
                        rs.getString("absent_name")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Coverage assignment not found."));
        if (!SubstituteModels.TIER_DAY_PASS.equals(row.tier())) {
            throw new IllegalArgumentException("Only a walk-in or agency substitute uses a Day Pass.");
        }
        if (!"active".equals(row.status())) {
            throw new IllegalArgumentException("This coverage assignment is no longer active.");
        }

        jdbc.sql("""
                        UPDATE dbo.substitute_day_passes
                        SET revoked_at = SYSUTCDATETIME(), revoked_by_user_id = ?, revoke_reason = N'reissued'
                        WHERE assignment_id = ? AND revoked_at IS NULL
                        """)
                .params(SubstituteDb.bigint(actorUserId), assignmentId)
                .update();

        String code = newCode();
        String token = newQrToken();
        Instant expires = computeExpiry(jdbc, row.schoolId(), row.endsOn(), access.settings(ds, row.schoolId()));
        long passId = jdbc.sql("""
                        INSERT INTO dbo.substitute_day_passes
                            (assignment_id, school_id, code_prefix, code_hash, qr_token_hash, issued_by_user_id, expires_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(assignmentId, row.schoolId(), code.substring(0, 4), hashCode(code), hashQrToken(token),
                        SubstituteDb.bigint(actorUserId), LocalDateTime.ofInstant(expires, ZoneOffset.UTC))
                .query(Long.class)
                .single();
        String name = ((row.first() == null ? "" : row.first()) + " " + (row.last() == null ? "" : row.last())).trim();
        return new IssuedPass(passId, assignmentId, code, token, expires, name, row.schoolName(), row.absentName(),
                dateLabel(row.startsOn(), row.endsOn()));
    }

    /** Last bell plus the grace period on the final day, or the fallback end time; never under 30 minutes away. */
    private Instant computeExpiry(JdbcClient jdbc, long schoolId, LocalDate endsOn, Settings settings) {
        String lastBell = jdbc.sql("""
                        SELECT COALESCE(CONVERT(VARCHAR(8), MAX(bp.ends_at), 108), '')
                        FROM dbo.bell_periods AS bp
                        JOIN dbo.bell_schedules AS bs ON bs.id = bp.bell_schedule_id
                        WHERE bs.school_id = ? AND bs.is_default = 1 AND bs.active = 1
                        """)
                .param(schoolId)
                .query((rs, n) -> rs.getString(1))
                .single();
        LocalTime endLocal = lastBell == null || lastBell.isBlank()
                ? settings.passFallbackEndLocal()
                : LocalTime.parse(lastBell).plusMinutes(settings.passGraceMinutes());
        Instant computed = ZonedDateTime.of(endsOn, endLocal, SchedulingClock.districtZone()).toInstant();
        Instant floor = clock.instant().plus(MIN_PASS_LIFETIME);
        return computed.isAfter(floor) ? computed : floor;
    }

    private static String dateLabel(LocalDate from, LocalDate to) {
        return from.equals(to)
                ? DATE_LABEL.format(from)
                : DATE_LABEL.format(from) + " to " + DATE_LABEL.format(to);
    }

    // ---- Redeem ----------------------------------------------------------------------------------------------

    /** Redeems a typed code. A wrong guess is charged to the live passes sharing its 4-character prefix. */
    public RedeemOutcome redeemCode(DataSource ds, String rawCode) {
        String code = normalizeCode(rawCode);
        if (code == null) {
            return RedeemOutcome.refused("That code is not valid. Check it and try again.", false);
        }
        Optional<RedeemOutcome> found = redeemBy(ds, "p.code_hash", hashCode(code));
        if (found.isPresent()) {
            return found.get();
        }
        registerWrongGuess(ds, code.substring(0, 4));
        return RedeemOutcome.refused("That code is not valid. Check it and try again.", false);
    }

    /** Redeems a QR token (only ever from {@code POST}). */
    public RedeemOutcome redeemQrToken(DataSource ds, String token) {
        if (token == null || token.isBlank() || token.length() > 200) {
            return RedeemOutcome.refused("That pass link is not valid.", false);
        }
        return redeemBy(ds, "p.qr_token_hash", hashQrToken(token.trim()))
                .orElseGet(() -> RedeemOutcome.refused("That pass link is not valid.", false));
    }

    private Optional<RedeemOutcome> redeemBy(DataSource ds, String hashColumn, byte[] hash) {
        record Row(long id, long assignmentId, long schoolId, Instant expiresAt, boolean redeemed, boolean locked,
                boolean revoked, boolean expired, String status, LocalDate startsOn, LocalDate endsOn, String first,
                String last) {}
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<Row> found = jdbc.sql("""
                        SELECT p.id, p.assignment_id, p.school_id, p.expires_at, p.redeemed_at, p.locked_at, p.revoked_at,
                               CASE WHEN p.expires_at <= SYSUTCDATETIME() THEN 1 ELSE 0 END AS expired,
                               a.status, a.starts_on, a.ends_on, a.substitute_first_name, a.substitute_last_name
                        FROM dbo.substitute_day_passes AS p
                        JOIN dbo.substitute_assignments AS a ON a.id = p.assignment_id
                        WHERE %s = ?
                        """.formatted(hashColumn))
                .param(hash)
                .query((rs, n) -> new Row(
                        rs.getLong("id"),
                        rs.getLong("assignment_id"),
                        rs.getLong("school_id"),
                        rs.getObject("expires_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        rs.getObject("redeemed_at") != null,
                        rs.getObject("locked_at") != null,
                        rs.getObject("revoked_at") != null,
                        rs.getInt("expired") == 1,
                        rs.getString("status"),
                        rs.getObject("starts_on", LocalDate.class),
                        rs.getObject("ends_on", LocalDate.class),
                        rs.getString("substitute_first_name"),
                        rs.getString("substitute_last_name")))
                .optional();
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Row row = found.get();
        if (!access.moduleEnabled(ds)) {
            return Optional.of(RedeemOutcome.refused("Substitute passes are not available right now.", false));
        }
        if (row.locked()) {
            return Optional.of(RedeemOutcome.refused(
                    "This pass is locked after too many wrong attempts. Ask the Coverage Desk to re-issue it.", true));
        }
        LocalDate today = SchedulingClock.today();
        if (row.revoked() || row.expired() || !"active".equals(row.status())
                || today.isBefore(row.startsOn()) || today.isAfter(row.endsOn())) {
            return Optional.of(RedeemOutcome.refused(
                    "This pass is not active. Ask the Coverage Desk for a new one.", false));
        }
        Settings settings = access.settings(ds, row.schoolId());
        if (settings.singleUseRedemption() && row.redeemed()) {
            return Optional.of(RedeemOutcome.refused(
                    "This pass was already used on another device. Ask the Coverage Desk to re-issue it.", false));
        }
        jdbc.sql("""
                        UPDATE dbo.substitute_day_passes
                        SET redeemed_at = COALESCE(redeemed_at, SYSUTCDATETIME()),
                            last_used_at = SYSUTCDATETIME(),
                            failed_attempts = 0
                        WHERE id = ?
                        """)
                .param(row.id())
                .update();
        String name = ((row.first() == null ? "" : row.first()) + " " + (row.last() == null ? "" : row.last())).trim();
        return Optional.of(RedeemOutcome.success(new RedeemedPass(
                row.id(), row.assignmentId(), row.schoolId(), name, row.expiresAt(), settings.idleTimeoutMinutes())));
    }

    private void registerWrongGuess(DataSource ds, String prefix) {
        JdbcClient.create(ds).sql("""
                        UPDATE dbo.substitute_day_passes
                        SET failed_attempts = failed_attempts + 1,
                            locked_at = CASE WHEN failed_attempts + 1 >= ? THEN SYSUTCDATETIME() ELSE locked_at END
                        WHERE code_prefix = ?
                          AND revoked_at IS NULL
                          AND locked_at IS NULL
                          AND expires_at > SYSUTCDATETIME()
                        """)
                .params(SubstituteModels.MAX_FAILED_ATTEMPTS, prefix)
                .update();
    }

    /** Ties the pass to the HTTP session that redeemed it; an earlier device's session stops validating. */
    public void bindSession(DataSource ds, long passId, String sessionId) {
        JdbcClient.create(ds)
                .sql("UPDATE dbo.substitute_day_passes SET active_session_id = ? WHERE id = ?")
                .params(sessionId, passId)
                .update();
    }

    /** What the QR confirmation screen shows; empty for an unknown, revoked, locked or expired pass. */
    public Optional<PassPreview> preview(DataSource ds, String qrToken) {
        if (qrToken == null || qrToken.isBlank() || qrToken.length() > 200 || !access.moduleEnabled(ds)) {
            return Optional.empty();
        }
        return JdbcClient.create(ds).sql("""
                        SELECT sc.name AS school_name, absent.display_name AS absent_name, a.starts_on, a.ends_on
                        FROM dbo.substitute_day_passes AS p
                        JOIN dbo.substitute_assignments AS a ON a.id = p.assignment_id
                        JOIN dbo.schools AS sc ON sc.id = p.school_id
                        JOIN dbo.users AS absent ON absent.id = a.absent_teacher_user_id
                        WHERE p.qr_token_hash = ?
                          AND p.revoked_at IS NULL
                          AND p.locked_at IS NULL
                          AND p.expires_at > SYSUTCDATETIME()
                          AND a.status = N'active'
                        """)
                .param(hashQrToken(qrToken.trim()))
                .query((rs, n) -> new PassPreview(
                        rs.getString("school_name"),
                        rs.getString("absent_name"),
                        dateLabel(rs.getObject("starts_on", LocalDate.class), rs.getObject("ends_on", LocalDate.class))))
                .optional();
    }

    // ---- Live validation and revocation ----------------------------------------------------------------------

    /**
     * The per-request check of a Day Pass session: a primary-key lookup of the pass and its assignment plus the
     * module switch. Revocation, expiry, an inactive assignment, a session that is no longer the pass's active one,
     * or a disabled module end the session on the very next request.
     */
    public PassState validate(DataSource ds, long passId, String sessionId) {
        record Row(boolean revoked, boolean expired, String activeSession, String status) {}
        Optional<Row> row = JdbcClient.create(ds).sql("""
                        SELECT p.revoked_at, p.active_session_id, a.status,
                               CASE WHEN p.expires_at <= SYSUTCDATETIME() THEN 1 ELSE 0 END AS expired
                        FROM dbo.substitute_day_passes AS p
                        JOIN dbo.substitute_assignments AS a ON a.id = p.assignment_id
                        WHERE p.id = ?
                        """)
                .param(passId)
                .query((rs, n) -> new Row(
                        rs.getObject("revoked_at") != null,
                        rs.getInt("expired") == 1,
                        rs.getString("active_session_id"),
                        rs.getString("status")))
                .optional();
        if (row.isEmpty()) {
            return PassState.invalid("not_found");
        }
        Row r = row.get();
        if (!access.moduleEnabled(ds)) {
            return PassState.invalid("module_disabled");
        }
        if (r.revoked()) {
            return PassState.invalid("revoked");
        }
        if (r.expired()) {
            return PassState.invalid("expired");
        }
        if (!"active".equals(r.status())) {
            return PassState.invalid("assignment_inactive");
        }
        if (sessionId == null || !sessionId.equals(r.activeSession())) {
            return PassState.invalid("session_replaced");
        }
        return PassState.ok();
    }

    /**
     * Revokes a live pass (its session ends on the next request).
     *
     * @throws SecurityException if the actor lacks {@code substitutes.issue_pass} at the pass's school
     */
    public boolean revoke(DataSource ds, long actorUserId, long passId, String reason) {
        String why = SubstituteModels.REVOKE_REASONS.contains(reason) ? reason : "manual";
        Long schoolId = JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.substitute_day_passes WHERE id = ?")
                .param(passId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Day Pass not found."));
        if (!access.deskAccess(ds, actorUserId).can(SubstituteAccessService.PERM_ISSUE_PASS, schoolId)) {
            throw new SecurityException("Not authorized to revoke substitute Day Passes at this school.");
        }
        return SubstituteDb.inTransaction(ds, actorUserId, jdbc -> jdbc.sql("""
                                UPDATE dbo.substitute_day_passes
                                SET revoked_at = SYSUTCDATETIME(), revoked_by_user_id = ?, revoke_reason = ?
                                WHERE id = ? AND revoked_at IS NULL
                                """)
                        .params(actorUserId, why, passId)
                        .update()
                > 0);
    }

    /** Revokes every live pass of an assignment inside an open transaction (cancellation, visitor check-out). */
    void revokeForAssignment(JdbcClient jdbc, Long actorUserId, long assignmentId, String reason) {
        jdbc.sql("""
                        UPDATE dbo.substitute_day_passes
                        SET revoked_at = SYSUTCDATETIME(), revoked_by_user_id = ?, revoke_reason = ?
                        WHERE assignment_id = ? AND revoked_at IS NULL
                        """)
                .params(SubstituteDb.bigint(actorUserId), reason, assignmentId)
                .update();
    }
}
