package org.hydrogen.dr.crypto;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/**
 * N-of-N split-custody escrow of a district's master recovery key (for example 2-of-2: the
 * superintendent and the ISD/RESA).
 *
 * <p>The 32-byte recovery key {@code R} is split as {@code S1..S(N-1)} uniformly random and
 * {@code SN = R xor S1 xor ... xor S(N-1)}: any N-1 shares are statistically independent of {@code R}.
 * Each share carries a <em>commitment</em> {@code HKDF-SHA256(R, info = "...commit:" slug escrowId)} so
 * a recovery that combined a tampered, wrong or mixed set of shares is rejected, and so the custodians
 * can verify an escrow ({@link #verify}) with no plaintext key stored anywhere. Each share also has a
 * SHA-256 integrity tag for offline transcription checks ({@link EscrowShare#integrityHolds}).
 *
 * <p>The recovery key is turned into a working KEK with {@link #deriveKek} (HKDF-SHA256, domain
 * separated by KEK version), so a lost KEK vault is rebuilt from the custodians alone.
 *
 * <p>Not authentication: this does not stop an attacker who controls <em>all</em> custodian material
 * from fabricating a self-consistent escrow. Custodians must compare the escrow id and commitment out of band.
 */
public final class SplitCustodyEscrow {

    public static final int RECOVERY_KEY_BYTES = 32;
    private static final int MAX_CUSTODIANS = 8;
    private static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");
    private static final SecureRandom RANDOM = new SecureRandom();

    private SplitCustodyEscrow() {}

    /**
     * A freshly issued escrow. The recovery key is exposed once, for the caller to derive a KEK or seal
     * a backup, and is wiped on {@link #close()}.
     */
    public static final class Issued implements AutoCloseable {

        private final List<EscrowShare> shares;
        private final byte[] recoveryKey;

        private Issued(List<EscrowShare> shares, byte[] recoveryKey) {
            this.shares = List.copyOf(shares);
            this.recoveryKey = recoveryKey;
        }

        public List<EscrowShare> shares() {
            return shares;
        }

        /** Copy of the recovery key; the caller wipes the copy. */
        public byte[] recoveryKey() {
            return recoveryKey.clone();
        }

        @Override
        public void close() {
            KeyMaterialZeroizer.wipe(recoveryKey);
        }

        @Override
        public String toString() {
            return "SplitCustodyEscrow.Issued[shares=" + shares.size() + ", recoveryKey=<redacted>]";
        }
    }

    /** Generates a random recovery key and splits it across the named custodians (2..8). */
    public static Issued issue(String districtSlug, List<String> custodians) {
        byte[] key = new byte[RECOVERY_KEY_BYTES];
        RANDOM.nextBytes(key);
        try {
            return new Issued(split(districtSlug, key, custodians), key.clone());
        } finally {
            KeyMaterialZeroizer.wipe(key);
        }
    }

    /** Splits an existing recovery key. The caller keeps ownership of (and wipes) {@code recoveryKey}. */
    public static List<EscrowShare> split(String districtSlug, byte[] recoveryKey, List<String> custodians) {
        if (districtSlug == null || !SLUG.matcher(districtSlug).matches()) {
            throw new EnvelopeCryptoException("District slug must be lowercase letters, digits and hyphens");
        }
        if (recoveryKey == null || recoveryKey.length != RECOVERY_KEY_BYTES) {
            throw new EnvelopeCryptoException("Recovery key must be exactly " + RECOVERY_KEY_BYTES + " bytes");
        }
        int n = custodians.size();
        if (n < 2 || n > MAX_CUSTODIANS) {
            throw new EnvelopeCryptoException("Escrow needs between 2 and " + MAX_CUSTODIANS + " custodians");
        }
        if (custodians.stream().distinct().count() != n) {
            throw new EnvelopeCryptoException("Custodian labels must be distinct");
        }
        byte[] idBytes = new byte[8];
        RANDOM.nextBytes(idBytes);
        String escrowId = HexFormat.of().formatHex(idBytes);
        byte[] commitment = commitment(recoveryKey, districtSlug, escrowId);
        byte[] last = recoveryKey.clone();
        List<byte[]> raw = new ArrayList<>();
        try {
            for (int i = 0; i < n - 1; i++) {
                byte[] s = new byte[RECOVERY_KEY_BYTES];
                RANDOM.nextBytes(s);
                raw.add(s);
                xorInto(last, s);
            }
            raw.add(last);
            List<EscrowShare> shares = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                shares.add(EscrowShare.create(districtSlug, escrowId, i + 1, n, custodians.get(i), raw.get(i), commitment));
            }
            return shares;
        } finally {
            raw.forEach(KeyMaterialZeroizer::wipe);
        }
    }

    /**
     * Recombines every share and returns the recovery key (the caller wipes it). Rejects: a missing or
     * duplicate share, shares from different escrows or districts, any failed integrity tag, and any
     * combination whose commitment does not match, which is what catches a re-tagged tampered share.
     */
    public static byte[] recover(List<EscrowShare> shares) {
        if (shares == null || shares.isEmpty()) {
            throw new EnvelopeCryptoException("No escrow shares supplied");
        }
        EscrowShare first = shares.get(0);
        int n = first.total();
        if (shares.size() != n) {
            throw new EnvelopeCryptoException("Escrow is " + n + "-of-" + n + ": every custodian's share is required");
        }
        List<EscrowShare> ordered = shares.stream().sorted(Comparator.comparingInt(EscrowShare::index)).toList();
        byte[] key = new byte[RECOVERY_KEY_BYTES];
        boolean ok = true;
        try {
            for (int i = 0; i < n; i++) {
                EscrowShare s = ordered.get(i);
                ok &= s.index() == i + 1;
                ok &= s.total() == n;
                ok &= s.escrowId().equals(first.escrowId());
                ok &= s.districtSlug().equals(first.districtSlug());
                ok &= MessageDigest.isEqual(s.commitment(), first.commitment());
                ok &= s.integrityHolds();
                byte[] bytes = s.shareBytes();
                xorInto(key, bytes);
                KeyMaterialZeroizer.wipe(bytes);
            }
            if (!ok) {
                throw new EnvelopeCryptoException("Escrow shares do not belong together or failed integrity checks");
            }
            byte[] expected = commitment(key, first.districtSlug(), first.escrowId());
            if (!MessageDigest.isEqual(expected, first.commitment())) {
                throw new EnvelopeCryptoException("Escrow recovery failed commitment check: a share is wrong or tampered");
            }
            return key.clone();
        } finally {
            KeyMaterialZeroizer.wipe(key);
        }
    }

    /** Verifies the shares reconstruct the committed key, then wipes it. Nothing plaintext is kept. */
    public static boolean verify(List<EscrowShare> shares) {
        try {
            KeyMaterialZeroizer.wipe(recover(shares));
            return true;
        } catch (EnvelopeCryptoException e) {
            return false;
        }
    }

    /** Derives the KEK for {@code version} from the recovery key (HKDF-SHA256, domain-separated). */
    public static KeyEncryptionKey deriveKek(byte[] recoveryKey, String districtSlug, String version) {
        KeyEncryptionKey.validateVersion(version);
        byte[] info = ("hydrogen-dr/kek/v1:" + districtSlug + ":" + version).getBytes(StandardCharsets.UTF_8);
        byte[] derived = Hkdf.derive(recoveryKey, "hydrogen-dr-escrow-salt".getBytes(StandardCharsets.UTF_8), info,
                KeyEncryptionKey.KEY_BYTES);
        try {
            return new KeyEncryptionKey(version, derived);
        } finally {
            KeyMaterialZeroizer.wipe(derived);
        }
    }

    private static byte[] commitment(byte[] recoveryKey, String slug, String escrowId) {
        byte[] info = ("hydrogen-dr/escrow-commit/v1:" + slug + ":" + escrowId).getBytes(StandardCharsets.UTF_8);
        return Hkdf.derive(recoveryKey, "hydrogen-dr-escrow-salt".getBytes(StandardCharsets.UTF_8), info, 32);
    }

    private static void xorInto(byte[] target, byte[] other) {
        for (int i = 0; i < target.length; i++) {
            target[i] ^= other[i];
        }
    }
}
