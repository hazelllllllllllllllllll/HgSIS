package org.hydrogen.dr.crypto;

import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

/**
 * A district data-encryption key wrapped under one KEK version. Safe to store next to the district's data:
 * it is ciphertext, bound by AEAD to its {@code districtSlug:kekVersion:purpose:dekId}.
 *
 * <p>{@code dekId} is 16 lowercase hex characters (8 random bytes) chosen when the DEK is generated and kept
 * across rewraps. Every data envelope written under the DEK carries it in its header, so a reader can find
 * the right DEK once a purpose has rolled to a new one.
 */
public final class WrappedDek {

    static final String FORMAT = "wdek2";

    private final String districtSlug;
    private final String kekVersion;
    private final String purpose;
    private final String dekId;
    private final byte[] blob;

    public WrappedDek(String districtSlug, String kekVersion, String purpose, String dekId, byte[] blob) {
        this.districtSlug = Objects.requireNonNull(districtSlug, "districtSlug");
        this.kekVersion = Objects.requireNonNull(kekVersion, "kekVersion");
        this.purpose = Objects.requireNonNull(purpose, "purpose");
        this.dekId = Objects.requireNonNull(dekId, "dekId");
        this.blob = Objects.requireNonNull(blob, "blob").clone();
    }

    public String districtSlug() {
        return districtSlug;
    }

    public String kekVersion() {
        return kekVersion;
    }

    public String purpose() {
        return purpose;
    }

    public String dekId() {
        return dekId;
    }

    public byte[] blob() {
        return blob.clone();
    }

    /** Copy of this wrapped DEK claiming a different district; used to prove transplants are rejected. */
    public WrappedDek withDistrictSlug(String other) {
        return new WrappedDek(other, kekVersion, purpose, dekId, blob);
    }

    public WrappedDek withKekVersion(String other) {
        return new WrappedDek(districtSlug, other, purpose, dekId, blob);
    }

    public WrappedDek withPurpose(String other) {
        return new WrappedDek(districtSlug, kekVersion, other, dekId, blob);
    }

    public WrappedDek withDekId(String other) {
        return new WrappedDek(districtSlug, kekVersion, purpose, other, blob);
    }

    /** Storable single-line form: {@code wdek2:district:kek:purpose:dekId:base64url(blob)}. */
    public String encode() {
        return FORMAT + ":" + districtSlug + ":" + kekVersion + ":" + purpose + ":" + dekId + ":"
                + Base64.getUrlEncoder().withoutPadding().encodeToString(blob);
    }

    public static WrappedDek decode(String encoded) {
        String[] parts = Objects.requireNonNullElse(encoded, "").split(":", -1);
        if (parts.length != 6 || !FORMAT.equals(parts[0])) {
            throw new EnvelopeCryptoException("Malformed wrapped DEK or unsupported format (expected " + FORMAT
                    + "; DEKs from the unversioned format must be re-generated)");
        }
        try {
            return new WrappedDek(parts[1], parts[2], parts[3], parts[4], Base64.getUrlDecoder().decode(parts[5]));
        } catch (IllegalArgumentException e) {
            throw new EnvelopeCryptoException("Malformed wrapped DEK");
        }
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof WrappedDek w
                && districtSlug.equals(w.districtSlug)
                && kekVersion.equals(w.kekVersion)
                && purpose.equals(w.purpose)
                && dekId.equals(w.dekId)
                && Arrays.equals(blob, w.blob);
    }

    @Override
    public int hashCode() {
        return Objects.hash(districtSlug, kekVersion, purpose, dekId) * 31 + Arrays.hashCode(blob);
    }

    @Override
    public String toString() {
        return "WrappedDek[district=" + districtSlug + ", kek=" + kekVersion + ", purpose=" + purpose
                + ", dek=" + dekId + ", blob=<" + blob.length + " bytes>]";
    }
}
