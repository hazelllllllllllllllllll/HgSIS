package org.hydrogen.dr.crypto;

import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

/**
 * A district data-encryption key wrapped under one KEK version. Safe to store next to the district's
 * data: it is ciphertext, bound by AEAD to its {@code districtSlug:kekVersion:purpose}.
 */
public final class WrappedDek {

    private final String districtSlug;
    private final String kekVersion;
    private final String purpose;
    private final byte[] blob;

    public WrappedDek(String districtSlug, String kekVersion, String purpose, byte[] blob) {
        this.districtSlug = Objects.requireNonNull(districtSlug, "districtSlug");
        this.kekVersion = Objects.requireNonNull(kekVersion, "kekVersion");
        this.purpose = Objects.requireNonNull(purpose, "purpose");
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

    public byte[] blob() {
        return blob.clone();
    }

    /** Copy of this wrapped DEK claiming a different district; used to prove transplants are rejected. */
    public WrappedDek withDistrictSlug(String other) {
        return new WrappedDek(other, kekVersion, purpose, blob);
    }

    public WrappedDek withKekVersion(String other) {
        return new WrappedDek(districtSlug, other, purpose, blob);
    }

    public WrappedDek withPurpose(String other) {
        return new WrappedDek(districtSlug, kekVersion, other, blob);
    }

    /** Storable single-line form: {@code district:kek:purpose:base64url(blob)}. */
    public String encode() {
        return districtSlug + ":" + kekVersion + ":" + purpose + ":"
                + Base64.getUrlEncoder().withoutPadding().encodeToString(blob);
    }

    public static WrappedDek decode(String encoded) {
        String[] parts = encoded.split(":", -1);
        if (parts.length != 4) {
            throw new EnvelopeCryptoException("Malformed wrapped DEK");
        }
        try {
            return new WrappedDek(parts[0], parts[1], parts[2], Base64.getUrlDecoder().decode(parts[3]));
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
                && Arrays.equals(blob, w.blob);
    }

    @Override
    public int hashCode() {
        return Objects.hash(districtSlug, kekVersion, purpose) * 31 + Arrays.hashCode(blob);
    }

    @Override
    public String toString() {
        return "WrappedDek[district=" + districtSlug + ", kek=" + kekVersion + ", purpose=" + purpose
                + ", blob=<" + blob.length + " bytes>]";
    }
}
