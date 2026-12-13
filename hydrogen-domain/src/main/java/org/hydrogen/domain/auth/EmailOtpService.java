package org.hydrogen.domain.auth;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Passwordless sign-in by email: a six-digit code from a CSPRNG, kept only as an HMAC-SHA-256 hash in
 * {@code dbo.otp_challenges}, good for ten minutes, for one use, and for at most five guesses.
 *
 * <p><b>Requests</b> are limited per address and per client IP over a sliding window, counted from the table itself
 * with the database clock, so the limit holds across every web node. The check and the insert are one statement
 * holding range locks, so two simultaneous requests cannot both slip under the limit. An address that is not an
 * active user gets a challenge row too (with no user), so it counts towards the limits and the caller can answer
 * exactly as it does for a real user; no code is delivered for it and none can ever succeed.
 *
 * <p><b>Verification</b> only looks at the newest challenge for the address. One atomic update spends a guess and
 * returns the stored hash; a second marks the challenge consumed only if nobody consumed it first.
 */
public final class EmailOtpService {

    /** Limits and lifetimes; {@link #defaults()} are the documented ones. */
    public record Settings(Duration ttl, Duration window, int maxPerEmail, int maxPerIp, int maxAttempts) {

        public Settings {
            Objects.requireNonNull(ttl, "ttl");
            Objects.requireNonNull(window, "window");
            if (ttl.isNegative() || ttl.isZero() || window.isNegative() || window.isZero()
                    || maxPerEmail < 1 || maxPerIp < 1 || maxAttempts < 1) {
                throw new IllegalArgumentException("Email code settings must all be positive");
            }
        }

        public static Settings defaults() {
            return new Settings(Duration.ofMinutes(10), Duration.ofMinutes(15), 5, 20, 5);
        }
    }

    /** What happened to a code request. Callers show the same page for {@code SENT} whether or not a user exists. */
    public enum IssueOutcome {
        /** A challenge was recorded (and a code sent, if the address is an active user). */
        SENT,
        /** Too many recent requests for this address or from this client. Nothing was recorded or sent. */
        RATE_LIMITED,
        /** Not an email address. Nothing was recorded or sent. */
        INVALID
    }

    private static final Pattern EMAIL = Pattern.compile("[^@\\s]{1,64}@[^@\\s]{1,255}");
    private static final Pattern CODE = Pattern.compile("\\d{6}");

    private final AuthSecrets secrets;
    private final AuthIdentityRepository identities;
    private final OtpDelivery delivery;
    private final Settings settings;
    private final SecureRandom random = new SecureRandom();

    public EmailOtpService(AuthSecrets secrets, AuthIdentityRepository identities, OtpDelivery delivery, Settings settings) {
        this.secrets = Objects.requireNonNull(secrets, "secrets");
        this.identities = Objects.requireNonNull(identities, "identities");
        this.delivery = Objects.requireNonNull(delivery, "delivery");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    public Settings settings() {
        return settings;
    }

    /** Lowercased and trimmed, the form challenges are stored and looked up in. */
    public static String normalize(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Records a challenge for {@code email} and sends its code if the address belongs to an active user.
     *
     * @param clientIp the requesting client's address, or null when unknown (then only the per-address limit applies)
     */
    public IssueOutcome issue(DataSource ds, String districtSlug, String email, String clientIp) {
        String address = normalize(email);
        if (address.length() > 320 || !EMAIL.matcher(address).matches()) {
            return IssueOutcome.INVALID;
        }
        String ip = clientIp == null || clientIp.isBlank() ? null : clientIp.length() > 45 ? clientIp.substring(0, 45) : clientIp;
        Long userId = identities.findActiveUserByEmail(ds, address)
                .map(DirectoryUser::id)
                .filter(id -> !identities.isEmailOtpForbidden(ds, id, address))
                .orElse(null);
        String code = "%06d".formatted(random.nextInt(1_000_000));
        long windowSeconds = settings.window().toSeconds();

        String ipCondition = ip == null ? "" : """
                  AND (SELECT COUNT(*) FROM dbo.otp_challenges WITH (UPDLOCK, HOLDLOCK)
                        WHERE requested_ip = ? AND created_at > DATEADD(SECOND, -?, SYSUTCDATETIME())) < ?
                """;
        String sql = """
                INSERT INTO dbo.otp_challenges (email, user_id, purpose, code_hash, expires_at, max_attempts, requested_ip)
                OUTPUT INSERTED.id
                SELECT ?, ?, N'sign_in', ?, DATEADD(SECOND, ?, SYSUTCDATETIME()), ?, ?
                 WHERE (SELECT COUNT(*) FROM dbo.otp_challenges WITH (UPDLOCK, HOLDLOCK)
                         WHERE email = ? AND created_at > DATEADD(SECOND, -?, SYSUTCDATETIME())) < ?
                """ + ipCondition;
        JdbcClient.StatementSpec statement = JdbcClient.create(ds).sql(sql)
                .param(1, address)
                .param(2, userId, java.sql.Types.BIGINT)
                .param(3, hash(districtSlug, address, code))
                .param(4, settings.ttl().toSeconds())
                .param(5, settings.maxAttempts())
                .param(6, ip, java.sql.Types.NVARCHAR)
                .param(7, address)
                .param(8, windowSeconds)
                .param(9, settings.maxPerEmail());
        if (ip != null) {
            statement = statement.param(10, ip).param(11, windowSeconds).param(12, settings.maxPerIp());
        }
        Optional<Long> inserted = statement.query(Long.class).optional();
        if (inserted.isEmpty()) {
            return IssueOutcome.RATE_LIMITED;
        }
        if (userId != null) {
            delivery.send(districtSlug, address, code);
        }
        return IssueOutcome.SENT;
    }

    /**
     * Checks a code against the newest challenge for the address, spending one guess whatever the answer.
     *
     * @return the active user the code signs in, or empty when the code is wrong, expired, spent, out of guesses, or
     *     was issued to an address with no user
     */
    public Optional<DirectoryUser> verify(DataSource ds, String districtSlug, String email, String code) {
        String address = normalize(email);
        if (code == null || !CODE.matcher(code.trim()).matches() || !EMAIL.matcher(address).matches()) {
            return Optional.empty();
        }
        JdbcClient db = JdbcClient.create(ds);
        record Guess(long id, byte[] hash, Long userId) {}
        Optional<Guess> guess = db.sql("""
                        UPDATE c SET attempts = c.attempts + 1
                        OUTPUT INSERTED.id, INSERTED.code_hash, INSERTED.user_id
                          FROM dbo.otp_challenges c
                         WHERE c.id = (SELECT TOP (1) id FROM dbo.otp_challenges
                                        WHERE email = ? AND purpose = N'sign_in' ORDER BY id DESC)
                           AND c.consumed_at IS NULL
                           AND c.expires_at > SYSUTCDATETIME()
                           AND c.attempts < c.max_attempts
                        """)
                .param(address)
                .query((row, n) -> new Guess(row.getLong(1), row.getBytes(2), (Long) row.getObject(3, Long.class)))
                .optional();
        if (guess.isEmpty() || guess.get().userId() == null
                || !MessageDigest.isEqual(guess.get().hash(), hash(districtSlug, address, code.trim()))) {
            return Optional.empty();
        }
        int consumed = db.sql("UPDATE dbo.otp_challenges SET consumed_at = SYSUTCDATETIME() WHERE id = ? AND consumed_at IS NULL")
                .param(guess.get().id())
                .update();
        if (consumed != 1 || identities.isEmailOtpForbidden(ds, guess.get().userId(), address)) {
            return Optional.empty();
        }
        return identities.findActiveUserById(ds, guess.get().userId());
    }

    private byte[] hash(String districtSlug, String address, String code) {
        return secrets.keyedHash("otp_challenges|" + districtSlug + "|" + address, code);
    }
}
