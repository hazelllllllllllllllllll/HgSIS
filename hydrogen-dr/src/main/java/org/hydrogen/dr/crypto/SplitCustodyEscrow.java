package org.hydrogen.dr.crypto;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/**
 * k-of-n threshold escrow of a district's 32-byte master recovery key {@code R}, by Shamir secret sharing
 * over GF(256) ({@link Shamir}). The default is 2-of-n; the recommended set-up is 2-of-3 (for example the
 * superintendent, the ISD/RESA and the board treasurer), so one lost or unavailable custodian does not lose
 * the district's keys and no single custodian can recover them alone. Any 2 &lt;= k &lt;= n &lt;= 8 is allowed.
 *
 * <p>Every share carries a <em>commitment</em> {@code HKDF-SHA256(R, info = "...commit/v2:" slug escrowId k n)}
 * and the escrow's {@link EscrowAnchor} (escrow id + commitment) is returned at issuance, to be stored by the
 * application and printed on every envelope. {@link #recover} and {@link #verify} take that anchor and refuse a
 * share set that does not reconstruct exactly the anchored key, so a tampered share, a mixed set, or a freshly
 * fabricated escrow for the same district is rejected.
 *
 * <p>The recovery key becomes a working KEK with {@link #deriveKek} (HKDF-SHA256, domain separated by district
 * and KEK version). {@link #deriveNextKek} additionally proves the recovered key derives the KEK the district
 * runs on today before it will derive a new one, so rotation cannot be driven from the wrong escrow.
 *
 * <p>A compromised custodian (share exposed, or custodian no longer trusted) means issuing a <em>new escrow</em>
 * with a new recovery key and re-wrapping onto KEKs derived from it, not just a KEK rotation: the old shares
 * still reconstruct the old recovery key, which derives every old-escrow KEK version.
 */
public final class SplitCustodyEscrow {

    public static final int RECOVERY_KEY_BYTES = 32;
    public static final int DEFAULT_THRESHOLD = 2;
    private static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");
    private static final byte[] SALT = "hydrogen-dr-escrow-salt".getBytes(StandardCharsets.UTF_8);
    private static final SecureRandom RANDOM = new SecureRandom();

    private SplitCustodyEscrow() {}

    /**
     * A freshly issued escrow. The recovery key is exposed once, for the caller to derive a KEK, and is wiped
     * on {@link #close()}. The {@link #anchor()} is not secret: store it and print it on each envelope.
     */
    public static final class Issued implements AutoCloseable {

        private final List<EscrowShare> shares;
        private final EscrowAnchor anchor;
        private final byte[] recoveryKey;
        private boolean closed;

        private Issued(List<EscrowShare> shares, byte[] recoveryKey) {
            this.shares = List.copyOf(shares);
            EscrowShare first = shares.get(0);
            this.anchor = new EscrowAnchor(first.escrowId(), first.commitment());
            this.recoveryKey = recoveryKey;
        }

        public List<EscrowShare> shares() {
            return shares;
        }

        public EscrowAnchor anchor() {
            return anchor;
        }

        /** Copy of the recovery key; the caller wipes the copy. */
        public synchronized byte[] recoveryKey() {
            if (closed) {
                throw new EnvelopeCryptoException("Escrow recovery key has been closed and wiped");
            }
            return recoveryKey.clone();
        }

        @Override
        public synchronized void close() {
            closed = true;
            KeyMaterialZeroizer.wipe(recoveryKey);
        }

        @Override
        public String toString() {
            return "SplitCustodyEscrow.Issued[" + anchor.escrowId() + ", shares=" + shares.size()
                    + ", recoveryKey=<redacted>]";
        }
    }

    /** Random recovery key, split {@value #DEFAULT_THRESHOLD}-of-n across the named custodians. */
    public static Issued issue(String districtSlug, List<String> custodians) {
        return issue(districtSlug, custodians, DEFAULT_THRESHOLD);
    }

    /** Random recovery key, split {@code threshold}-of-n across the named custodians (n = custodians.size()). */
    public static Issued issue(String districtSlug, List<String> custodians, int threshold) {
        byte[] key = new byte[RECOVERY_KEY_BYTES];
        RANDOM.nextBytes(key);
        try {
            return new Issued(split(districtSlug, key, custodians, threshold), key.clone());
        } finally {
            KeyMaterialZeroizer.wipe(key);
        }
    }

    /** Splits an existing recovery key. The caller keeps ownership of (and wipes) {@code recoveryKey}. */
    public static List<EscrowShare> split(String districtSlug, byte[] recoveryKey, List<String> custodians,
            int threshold) {
        return split(districtSlug, recoveryKey, custodians, threshold, RANDOM);
    }

    static List<EscrowShare> split(String districtSlug, byte[] recoveryKey, List<String> custodians, int threshold,
            SecureRandom random) {
        requireSlug(districtSlug);
        requireRecoveryKey(recoveryKey);
        int n = custodians == null ? 0 : custodians.size();
        if (threshold < Shamir.MIN_THRESHOLD || n > Shamir.MAX_SHARES || threshold > n) {
            throw new EnvelopeCryptoException("Escrow needs 2 <= k <= n <= " + Shamir.MAX_SHARES
                    + " (k = threshold, n = custodians)");
        }
        if (custodians.stream().distinct().count() != n) {
            throw new EnvelopeCryptoException("Custodian labels must be distinct");
        }
        byte[] idBytes = new byte[8];
        random.nextBytes(idBytes);
        String escrowId = HexFormat.of().formatHex(idBytes);
        byte[] commitment = commitment(recoveryKey, districtSlug, escrowId, threshold, n);
        byte[][] raw = Shamir.split(recoveryKey, threshold, n, random);
        try {
            EscrowShare[] shares = new EscrowShare[n];
            for (int i = 0; i < n; i++) {
                shares[i] = EscrowShare.create(districtSlug, escrowId, i + 1, threshold, n, custodians.get(i),
                        raw[i], commitment);
            }
            return List.of(shares);
        } finally {
            for (byte[] r : raw) {
                KeyMaterialZeroizer.wipe(r);
            }
        }
    }

    /**
     * Recombines at least {@code k} shares of the escrow named by {@code expected} and returns the recovery
     * key (the caller wipes it). Rejects: fewer than k shares (by the header), duplicate x, shares from
     * different escrows or districts, a failed integrity tag, a share set for any escrow other than the
     * anchored one, and any combination whose commitment does not match.
     */
    public static byte[] recover(List<EscrowShare> shares, EscrowAnchor expected) {
        if (expected == null) {
            throw new EnvelopeCryptoException("Recovery needs the stored escrow anchor");
        }
        if (shares == null || shares.isEmpty()) {
            throw new EnvelopeCryptoException("No escrow shares supplied");
        }
        for (EscrowShare share : shares) {
            if (share == null) {
                throw new EnvelopeCryptoException("Escrow shares must not contain null entries");
            }
        }
        EscrowShare first = shares.get(0);
        int k = first.threshold();
        if (shares.size() < k) {
            throw new EnvelopeCryptoException("Escrow is " + k + "-of-" + first.total() + ": " + k + " of "
                    + first.total() + " shares are required, " + shares.size() + " supplied");
        }
        byte[] firstCommitment = first.commitment();
        boolean ok = true;
        int[] xs = new int[shares.size()];
        byte[][] ys = new byte[shares.size()][];
        try {
            for (int i = 0; i < shares.size(); i++) {
                EscrowShare s = shares.get(i);
                ok &= s.threshold() == k;
                ok &= s.total() == first.total();
                ok &= s.escrowId().equals(first.escrowId());
                ok &= s.districtSlug().equals(first.districtSlug());
                ok &= MessageDigest.isEqual(s.commitment(), firstCommitment);
                ok &= s.integrityHolds();
                for (int j = 0; j < i; j++) {
                    ok &= xs[j] != s.index();
                }
                xs[i] = s.index();
                ys[i] = s.shareBytes();
            }
            if (!ok) {
                throw new EnvelopeCryptoException("Escrow shares do not belong together, repeat a share, "
                        + "or failed integrity checks");
            }
            if (!expected.matches(first.escrowId(), firstCommitment)) {
                throw new EnvelopeCryptoException("These shares are not from the escrow named by the stored anchor "
                        + expected.escrowId() + "; refusing them");
            }
            byte[] key = Shamir.combine(xs, ys);
            try {
                byte[] actual = commitment(key, first.districtSlug(), first.escrowId(), k, first.total());
                if (!expected.matches(first.escrowId(), actual)) {
                    throw new EnvelopeCryptoException(
                            "Escrow recovery failed the commitment check: a share is wrong or tampered");
                }
                return key.clone();
            } finally {
                KeyMaterialZeroizer.wipe(key);
            }
        } finally {
            for (byte[] y : ys) {
                KeyMaterialZeroizer.wipe(y);
            }
        }
    }

    /** True when the shares reconstruct the anchored key. Nothing plaintext is kept. */
    public static boolean verify(List<EscrowShare> shares, EscrowAnchor expected) {
        try {
            KeyMaterialZeroizer.wipe(recover(shares, expected));
            return true;
        } catch (EnvelopeCryptoException e) {
            return false;
        }
    }

    /** Derives the KEK for {@code version} from the recovery key (HKDF-SHA256, domain-separated). */
    public static KeyEncryptionKey deriveKek(byte[] recoveryKey, String districtSlug, String version) {
        requireRecoveryKey(recoveryKey);
        requireSlug(districtSlug);
        KeyEncryptionKey.validateVersion(version);
        byte[] info = ("hydrogen-dr/kek/v1:" + districtSlug + ":" + version).getBytes(StandardCharsets.UTF_8);
        byte[] derived = Hkdf.derive(recoveryKey, SALT, info, KeyEncryptionKey.KEY_BYTES);
        try {
            return new KeyEncryptionKey(version, derived);
        } finally {
            KeyMaterialZeroizer.wipe(derived);
        }
    }

    /**
     * Derives the next KEK for a rotation, but only after proving {@code recoveryKey} derives
     * {@code currentKek} (the KEK the district runs on now). A key from a wrong or fabricated escrow is refused
     * here even if its anchor was substituted too.
     */
    public static KeyEncryptionKey deriveNextKek(byte[] recoveryKey, String districtSlug, KeyEncryptionKey currentKek,
            String nextVersion) {
        if (currentKek == null) {
            throw new EnvelopeCryptoException("The current KEK is required to prove the escrow before rotating");
        }
        KeyEncryptionKey.validateVersion(nextVersion);
        KeyEncryptionKey check = deriveKek(recoveryKey, districtSlug, currentKek.version());
        try {
            if (!check.sameKeyMaterial(currentKek)) {
                throw new EnvelopeCryptoException("The recovered key does not derive the current KEK "
                        + currentKek.version() + " for " + districtSlug + "; refusing to rotate from it");
            }
        } finally {
            check.destroy();
        }
        KeyEncryptionKey next = deriveKek(recoveryKey, districtSlug, nextVersion);
        if (next.ordinal() <= currentKek.ordinal()) {
            next.destroy();
            throw new EnvelopeCryptoException("The next KEK version must be newer than " + currentKek.version());
        }
        return next;
    }

    private static byte[] commitment(byte[] recoveryKey, String slug, String escrowId, int k, int n) {
        byte[] info = ("hydrogen-dr/escrow-commit/v2:" + slug + ":" + escrowId + ":" + k + ":" + n)
                .getBytes(StandardCharsets.UTF_8);
        return Hkdf.derive(recoveryKey, SALT, info, 32);
    }

    private static void requireSlug(String districtSlug) {
        if (districtSlug == null || !SLUG.matcher(districtSlug).matches()) {
            throw new EnvelopeCryptoException("District slug must be lowercase letters, digits and hyphens");
        }
    }

    private static void requireRecoveryKey(byte[] recoveryKey) {
        if (recoveryKey == null || recoveryKey.length != RECOVERY_KEY_BYTES) {
            throw new EnvelopeCryptoException("Recovery key must be exactly " + RECOVERY_KEY_BYTES + " bytes");
        }
    }
}
