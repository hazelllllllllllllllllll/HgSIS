package org.hydrogen.dr.crypto;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * One custodian's share of a district recovery key. Hand it to the custodian as {@link #encode()} (a
 * printable single line) and keep nothing else. The share bytes are a uniformly random 32-byte value
 * that reveals nothing about the recovery key without every other share.
 *
 * <p>The integrity tag (SHA-256 over the header and the share) lets a custodian check, offline and
 * without any other share, that their copy was not mistyped or corrupted. It is not authentication:
 * someone who can rewrite a share can recompute the tag, and is caught instead by the recovery-key
 * commitment at {@link SplitCustodyEscrow#recover}.
 */
public final class EscrowShare {

    static final String MAGIC = "HYD-ESCROW-1";
    private static final Pattern LABEL = Pattern.compile("[a-z0-9][a-z0-9-]{0,31}");
    private static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");
    private static final Pattern ESCROW_ID = Pattern.compile("[0-9a-f]{16}");
    private static final int PART_BYTES = 32;
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    private final String districtSlug;
    private final String escrowId;
    private final int index;
    private final int total;
    private final String custodian;
    private final byte[] share;
    private final byte[] commitment;
    private final byte[] tag;

    EscrowShare(String districtSlug, String escrowId, int index, int total, String custodian,
            byte[] share, byte[] commitment, byte[] tag) {
        if (districtSlug == null || !SLUG.matcher(districtSlug).matches()
                || escrowId == null || !ESCROW_ID.matcher(escrowId).matches()) {
            throw new EnvelopeCryptoException("Malformed escrow share");
        }
        if (share == null || share.length != PART_BYTES
                || commitment == null || commitment.length != PART_BYTES
                || tag == null || tag.length != PART_BYTES) {
            // A share that lost characters in transit must fail cleanly here, never later inside XOR.
            throw new EnvelopeCryptoException("Malformed escrow share: wrong length");
        }
        if (custodian == null || !LABEL.matcher(custodian).matches()) {
            throw new EnvelopeCryptoException("Custodian label must be lowercase letters, digits and hyphens");
        }
        if (total < 2 || index < 1 || index > total) {
            throw new EnvelopeCryptoException("Share index/total out of range");
        }
        this.districtSlug = districtSlug;
        this.escrowId = escrowId;
        this.index = index;
        this.total = total;
        this.custodian = custodian;
        this.share = share.clone();
        this.commitment = commitment.clone();
        this.tag = tag.clone();
    }

    static EscrowShare create(String districtSlug, String escrowId, int index, int total, String custodian,
            byte[] share, byte[] commitment) {
        byte[] tag = computeTag(districtSlug, escrowId, index, total, custodian, share, commitment);
        return new EscrowShare(districtSlug, escrowId, index, total, custodian, share, commitment, tag);
    }

    public String districtSlug() {
        return districtSlug;
    }

    public String escrowId() {
        return escrowId;
    }

    public int index() {
        return index;
    }

    public int total() {
        return total;
    }

    public String custodian() {
        return custodian;
    }

    byte[] shareBytes() {
        return share.clone();
    }

    byte[] commitment() {
        return commitment.clone();
    }

    /** Offline integrity check of this one share (detects corruption, constant-time tag compare). */
    public boolean integrityHolds() {
        byte[] expected = computeTag(districtSlug, escrowId, index, total, custodian, share, commitment);
        return MessageDigest.isEqual(expected, tag);
    }

    /** Printable form, e.g. for a sealed envelope. Contains the secret share: treat it as secret. */
    public String encode() {
        return header(districtSlug, escrowId, index, total, custodian, commitment)
                + ":" + B64.encodeToString(share) + ":" + B64.encodeToString(tag);
    }

    public static EscrowShare parse(String encoded) {
        String[] p = encoded.trim().split(":", -1);
        if (p.length != 8 || !MAGIC.equals(p[0])) {
            throw new EnvelopeCryptoException("Malformed escrow share");
        }
        try {
            String[] idx = p[4].split("/", -1);
            Base64.Decoder dec = Base64.getUrlDecoder();
            return new EscrowShare(p[1], p[2], Integer.parseInt(idx[0]), Integer.parseInt(idx[1]), p[3],
                    dec.decode(p[6]), dec.decode(p[5]), dec.decode(p[7]));
        } catch (RuntimeException e) {
            throw new EnvelopeCryptoException("Malformed escrow share");
        }
    }

    /** Test hook: a copy with the share bytes replaced and the tag recomputed, as an attacker would. */
    EscrowShare withShareBytesAndFreshTag(byte[] otherShare) {
        return create(districtSlug, escrowId, index, total, custodian, otherShare, commitment);
    }

    /** Test hook: a copy with one share bit flipped and the old tag left stale. */
    EscrowShare withShareBytesAndStaleTag(byte[] otherShare) {
        return new EscrowShare(districtSlug, escrowId, index, total, custodian, otherShare, commitment, tag);
    }

    private static String header(String slug, String escrowId, int index, int total, String custodian,
            byte[] commitment) {
        return MAGIC + ":" + slug + ":" + escrowId + ":" + custodian + ":" + index + "/" + total
                + ":" + B64.encodeToString(commitment);
    }

    private static byte[] computeTag(String slug, String escrowId, int index, int total, String custodian,
            byte[] share, byte[] commitment) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(header(slug, escrowId, index, total, custodian, commitment).getBytes(StandardCharsets.UTF_8));
            sha.update((byte) 0);
            sha.update(share);
            return sha.digest();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new EnvelopeCryptoException("SHA-256 unavailable", e);
        }
    }

    @Override
    public String toString() {
        return "EscrowShare[district=" + districtSlug + ", escrow=" + escrowId + ", custodian=" + custodian
                + ", " + index + "/" + total + ", share=<redacted>]";
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof EscrowShare s
                && escrowId.equals(s.escrowId)
                && index == s.index
                && MessageDigest.isEqual(share, s.share);
    }

    @Override
    public int hashCode() {
        return escrowId.hashCode() * 31 + index;
    }
}
