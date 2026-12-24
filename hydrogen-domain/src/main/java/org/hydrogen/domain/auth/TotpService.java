package org.hydrogen.domain.auth;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Hydrogen's own second factor: RFC 6238 authenticator codes ({@code dbo.totp_credentials}) and single-use
 * recovery codes ({@code dbo.recovery_codes}).
 *
 * <ul>
 *   <li>The 160-bit seed is stored AES-256-GCM encrypted under the user's own context, never in the clear.
 *   <li>A code is accepted for the current 30-second step or one step either side, to allow for clock drift.
 *   <li>Each step can be used once: accepting a code moves {@code last_used_step} forward in one conditional update,
 *       so the same code, or an older one, is refused afterwards, even by a request racing this one.
 *   <li>A user has at most one live credential. Setting up a new one replaces an unconfirmed one; a confirmed one
 *       must be disabled first.
 *   <li>Recovery codes are 60 random bits shown once as {@code xxxx-xxxx-xxxx}, stored as keyed hashes, and spent by
 *       one conditional update.
 * </ul>
 */
public final class TotpService {

    /** A new authenticator for the user to add: the seed and the {@code otpauth://} URI apps read. */
    public record Enrolment(String secretBase32, String otpauthUri) {}

    public static final int RECOVERY_CODE_COUNT = 10;
    private static final int SECRET_BYTES = 20;
    private static final int DRIFT_STEPS = 1;
    private static final String ISSUER = "District Portal";
    private static final String RECOVERY_ALPHABET = "abcdefghijklmnopqrstuvwxyz234567";
    private static final Pattern RECOVERY_CODE = Pattern.compile("[a-z2-7]{12}");
    private static final Pattern TOTP_CODE = Pattern.compile("\\d{6}");

    private final AuthSecrets secrets;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public TotpService(AuthSecrets secrets, Clock clock) {
        this.secrets = Objects.requireNonNull(secrets, "secrets");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Whether the user has a confirmed, live authenticator. */
    public boolean hasConfirmed(DataSource ds, long userId) {
        return JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.totp_credentials WHERE user_id = ? AND disabled_at IS NULL AND confirmed_at IS NOT NULL")
                .param(userId)
                .query(Integer.class)
                .single() > 0;
    }

    /**
     * Starts setting up an authenticator, replacing an unconfirmed one.
     *
     * @param accountName shown in the app next to the issuer, usually the email address
     * @throws IllegalStateException if the user already has a confirmed authenticator
     */
    public Enrolment enrol(DataSource ds, String districtSlug, long userId, String accountName) {
        if (hasConfirmed(ds, userId)) {
            throw new IllegalStateException("User " + userId + " already has an authenticator; disable it first");
        }
        byte[] secret = new byte[SECRET_BYTES];
        random.nextBytes(secret);
        byte[] sealed = secrets.encrypt(secret, AuthSecrets.totpSecretContext(districtSlug, userId));
        JdbcClient.create(ds)
                .sql("""
                        UPDATE dbo.totp_credentials SET disabled_at = SYSUTCDATETIME()
                         WHERE user_id = ? AND disabled_at IS NULL AND confirmed_at IS NULL;
                        INSERT INTO dbo.totp_credentials (user_id, secret_ciphertext, label) VALUES (?, ?, ?);
                        """)
                .params(userId, userId, sealed, truncate(accountName, 100))
                .update();
        return enrolment(secret, accountName);
    }

    /** The unconfirmed authenticator being set up, so a reloaded page shows the same seed. */
    public Optional<Enrolment> pendingEnrolment(DataSource ds, String districtSlug, long userId, String accountName) {
        return JdbcClient.create(ds)
                .sql("SELECT secret_ciphertext FROM dbo.totp_credentials WHERE user_id = ? AND disabled_at IS NULL AND confirmed_at IS NULL")
                .param(userId)
                .query(byte[].class)
                .optional()
                .map(sealed -> enrolment(secrets.decrypt(sealed, AuthSecrets.totpSecretContext(districtSlug, userId)), accountName));
    }

    /** Finishes setting up: the first good code confirms the authenticator (and counts as used). */
    public boolean confirm(DataSource ds, String districtSlug, long userId, String code) {
        return check(ds, districtSlug, userId, code, false);
    }

    /** Checks a code from the user's confirmed authenticator. */
    public boolean verify(DataSource ds, String districtSlug, long userId, String code) {
        return check(ds, districtSlug, userId, code, true);
    }

    /** Replaces the user's unused recovery codes with {@value #RECOVERY_CODE_COUNT} new ones, returned once. */
    public List<String> regenerateRecoveryCodes(DataSource ds, long userId) {
        List<String> codes = new ArrayList<>(RECOVERY_CODE_COUNT);
        JdbcClient db = JdbcClient.create(ds);
        db.sql("DELETE FROM dbo.recovery_codes WHERE user_id = ? AND used_at IS NULL").param(userId).update();
        while (codes.size() < RECOVERY_CODE_COUNT) {
            StringBuilder raw = new StringBuilder(12);
            for (int i = 0; i < 12; i++) {
                raw.append(RECOVERY_ALPHABET.charAt(random.nextInt(RECOVERY_ALPHABET.length())));
            }
            String canonical = raw.toString();
            if (codes.contains(display(canonical))) {
                continue;
            }
            db.sql("INSERT INTO dbo.recovery_codes (user_id, code_hash) VALUES (?, ?)")
                    .params(userId, recoveryHash(userId, canonical))
                    .update();
            codes.add(display(canonical));
        }
        return List.copyOf(codes);
    }

    /** Spends a recovery code; spaces, hyphens and case are ignored. */
    public boolean useRecoveryCode(DataSource ds, long userId, String code) {
        if (code == null) {
            return false;
        }
        String canonical = code.toLowerCase(Locale.ROOT).replaceAll("[\\s-]", "");
        if (!RECOVERY_CODE.matcher(canonical).matches()) {
            return false;
        }
        return JdbcClient.create(ds)
                .sql("UPDATE dbo.recovery_codes SET used_at = SYSUTCDATETIME() WHERE user_id = ? AND code_hash = ? AND used_at IS NULL")
                .params(userId, recoveryHash(userId, canonical))
                .update() == 1;
    }

    private boolean check(DataSource ds, String districtSlug, long userId, String code, boolean confirmed) {
        if (code == null || !TOTP_CODE.matcher(code.trim()).matches()) {
            return false;
        }
        record Credential(long id, byte[] sealed) {}
        Optional<Credential> credential = JdbcClient.create(ds)
                .sql("SELECT id, secret_ciphertext FROM dbo.totp_credentials WHERE user_id = ? AND disabled_at IS NULL AND "
                        + (confirmed ? "confirmed_at IS NOT NULL" : "confirmed_at IS NULL"))
                .param(userId)
                .query((row, n) -> new Credential(row.getLong(1), row.getBytes(2)))
                .optional();
        if (credential.isEmpty()) {
            return false;
        }
        byte[] secret = secrets.decrypt(credential.get().sealed(), AuthSecrets.totpSecretContext(districtSlug, userId));
        byte[] offered = code.trim().getBytes(StandardCharsets.US_ASCII);
        long now = TotpCodes.stepOf(Instant.now(clock));
        Long matched = null;
        for (long step = now - DRIFT_STEPS; step <= now + DRIFT_STEPS; step++) {
            if (MessageDigest.isEqual(offered, TotpCodes.forStep(secret, step, TotpCodes.DIGITS).getBytes(StandardCharsets.US_ASCII))) {
                matched = step;
            }
        }
        if (matched == null) {
            return false;
        }
        return JdbcClient.create(ds)
                .sql("UPDATE dbo.totp_credentials SET last_used_step = ?, confirmed_at = COALESCE(confirmed_at, SYSUTCDATETIME()) "
                        + "WHERE id = ? AND disabled_at IS NULL AND (last_used_step IS NULL OR last_used_step < ?)")
                .params(matched, credential.get().id(), matched)
                .update() == 1;
    }

    private static Enrolment enrolment(byte[] secret, String accountName) {
        String base32 = Base32.encode(secret);
        String label = encode(ISSUER) + ":" + encode(accountName == null ? "" : accountName);
        String uri = "otpauth://totp/" + label + "?secret=" + base32 + "&issuer=" + encode(ISSUER)
                + "&algorithm=SHA1&digits=" + TotpCodes.DIGITS + "&period=" + TotpCodes.STEP_SECONDS;
        return new Enrolment(base32, uri);
    }

    private byte[] recoveryHash(long userId, String canonical) {
        return secrets.keyedHash("recovery_codes|" + userId, canonical);
    }

    private static String display(String canonical) {
        return canonical.substring(0, 4) + "-" + canonical.substring(4, 8) + "-" + canonical.substring(8, 12);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
