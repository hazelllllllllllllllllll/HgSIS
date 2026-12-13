package org.hydrogen.dr.crypto;

import java.security.MessageDigest;
import java.util.Base64;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * The non-secret identity of one issued escrow: its id and its recovery-key commitment. Store it with the
 * application (config or database) and print it on every custodian envelope. {@link SplitCustodyEscrow#recover}
 * refuses any share set whose escrow id or commitment differs, so a fabricated but self-consistent escrow
 * for the same district cannot be passed off as the real one.
 *
 * <p>Printable as {@code HYD-ANCHOR-2:<escrowId>:<base64url commitment>}.
 */
public final class EscrowAnchor {

    static final String MAGIC = "HYD-ANCHOR-2";
    private static final Pattern ESCROW_ID = Pattern.compile("[0-9a-f]{16}");
    private static final int COMMITMENT_BYTES = 32;

    private final String escrowId;
    private final byte[] commitment;

    public EscrowAnchor(String escrowId, byte[] commitment) {
        if (escrowId == null || !ESCROW_ID.matcher(escrowId).matches()
                || commitment == null || commitment.length != COMMITMENT_BYTES) {
            throw new EnvelopeCryptoException("Malformed escrow anchor");
        }
        this.escrowId = escrowId;
        this.commitment = commitment.clone();
    }

    public String escrowId() {
        return escrowId;
    }

    public byte[] commitment() {
        return commitment.clone();
    }

    /** True when this anchor names exactly {@code escrowId} with {@code commitment}. */
    boolean matches(String otherEscrowId, byte[] otherCommitment) {
        return escrowId.equals(otherEscrowId) & MessageDigest.isEqual(commitment, otherCommitment);
    }

    public String encode() {
        return MAGIC + ":" + escrowId + ":" + Base64.getUrlEncoder().withoutPadding().encodeToString(commitment);
    }

    public static EscrowAnchor parse(String encoded) {
        String[] p = Objects.requireNonNullElse(encoded, "").strip().split(":", -1);
        if (p.length != 3 || !MAGIC.equals(p[0])) {
            throw new EnvelopeCryptoException("Malformed escrow anchor");
        }
        try {
            return new EscrowAnchor(p[1], Base64.getUrlDecoder().decode(p[2]));
        } catch (IllegalArgumentException e) {
            throw new EnvelopeCryptoException("Malformed escrow anchor");
        }
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof EscrowAnchor a && matches(a.escrowId, a.commitment);
    }

    @Override
    public int hashCode() {
        return escrowId.hashCode();
    }

    @Override
    public String toString() {
        return encode(); // not secret: meant to be printed and stored
    }
}
