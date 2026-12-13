package org.hydrogen.dr.crypto;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Envelope encryption for one or more districts.
 *
 * <ul>
 *   <li>Each district purpose has its own random 256-bit DEK, stored only as a {@link WrappedDek}:
 *       AES-256-GCM under a KEK, with AAD {@code districtSlug:kekVersion:purpose}. Moving a wrapped DEK
 *       to another district, purpose or KEK version makes the tag check fail.</li>
 *   <li>Data is AES-256-GCM under the DEK, with AAD {@code districtSlug:purpose[:context]}. The KEK
 *       version is <em>not</em> in the data AAD, so {@link #rewrapDek} (KEK rotation) never requires
 *       touching district data.</li>
 *   <li>Every operation draws a fresh 96-bit random nonce. NIST SP 800-38D limits one key to 2^32
 *       random-nonce invocations; rotate the DEK (re-encrypt) well before that.</li>
 * </ul>
 *
 * <p>Thread-safe. The key ring can be swapped at runtime with {@link #installKeyRing} for
 * zero-downtime rotation.
 */
public final class DistrictEnvelopeCipher {

    private static final int FORMAT_V1 = 1;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int DEK_BYTES = 32;
    private static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");
    private static final Pattern PURPOSE = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final AtomicReference<KeyRing> keyRing;

    public DistrictEnvelopeCipher(KeyRing keyRing) {
        this.keyRing = new AtomicReference<>(Objects.requireNonNull(keyRing, "keyRing"));
    }

    /** Atomically replaces the key ring (rotation / retirement) without interrupting in-flight calls. */
    public void installKeyRing(KeyRing next) {
        keyRing.set(Objects.requireNonNull(next, "next"));
    }

    public KeyRing keyRing() {
        return keyRing.get();
    }

    /** New random DEK for {@code districtSlug}/{@code purpose}, wrapped under the current KEK. */
    public WrappedDek generateDek(String districtSlug, String purpose) {
        validate(districtSlug, purpose);
        byte[] dek = new byte[DEK_BYTES];
        try {
            RANDOM.nextBytes(dek);
            KeyEncryptionKey kek = keyRing.get().current();
            return new WrappedDek(districtSlug, kek.version(), purpose,
                    seal(kek.asSecretKey(), dek, dekAad(districtSlug, kek.version(), purpose)));
        } finally {
            KeyMaterialZeroizer.wipe(dek);
        }
    }

    /** Encrypts {@code plaintext} under the district's DEK. {@code context} (nullable) is extra AAD, e.g. a row id. */
    public byte[] encrypt(WrappedDek wrapped, byte[] plaintext, String context) {
        byte[] dek = unwrap(wrapped);
        try {
            return seal(new SecretKeySpec(dek, "AES"), plaintext, dataAad(wrapped, context));
        } finally {
            KeyMaterialZeroizer.wipe(dek);
        }
    }

    public byte[] decrypt(WrappedDek wrapped, byte[] ciphertext, String context) {
        byte[] dek = unwrap(wrapped);
        try {
            return open(new SecretKeySpec(dek, "AES"), ciphertext, dataAad(wrapped, context));
        } finally {
            KeyMaterialZeroizer.wipe(dek);
        }
    }

    /**
     * Re-wraps the DEK under {@code targetKekVersion}. The DEK itself is unchanged, so data already
     * encrypted with it stays readable and nothing in the district's data needs rewriting.
     */
    public WrappedDek rewrapDek(WrappedDek wrapped, String targetKekVersion) {
        KeyEncryptionKey.validateVersion(targetKekVersion);
        KeyEncryptionKey target = keyRing.get().get(targetKekVersion);
        byte[] dek = unwrap(wrapped);
        try {
            return new WrappedDek(wrapped.districtSlug(), target.version(), wrapped.purpose(),
                    seal(target.asSecretKey(), dek,
                            dekAad(wrapped.districtSlug(), target.version(), wrapped.purpose())));
        } finally {
            KeyMaterialZeroizer.wipe(dek);
        }
    }

    /** True while the wrapped DEK is under a KEK other than the ring's current one. */
    public boolean needsRewrap(WrappedDek wrapped) {
        return !wrapped.kekVersion().equals(keyRing.get().currentVersion());
    }

    private byte[] unwrap(WrappedDek wrapped) {
        validate(wrapped.districtSlug(), wrapped.purpose());
        KeyEncryptionKey.validateVersion(wrapped.kekVersion());
        KeyEncryptionKey kek = keyRing.get().get(wrapped.kekVersion());
        byte[] dek = open(kek.asSecretKey(), wrapped.blob(),
                dekAad(wrapped.districtSlug(), wrapped.kekVersion(), wrapped.purpose()));
        if (dek.length != DEK_BYTES) {
            KeyMaterialZeroizer.wipe(dek);
            throw new EnvelopeCryptoException("Wrapped DEK is malformed");
        }
        return dek;
    }

    private static byte[] dekAad(String slug, String kekVersion, String purpose) {
        return (slug + ":" + kekVersion + ":" + purpose).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] dataAad(WrappedDek wrapped, String context) {
        String aad = wrapped.districtSlug() + ":" + wrapped.purpose();
        if (context != null) {
            aad += ":" + context;
        }
        return aad.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] seal(SecretKeySpec key, byte[] plaintext, byte[] aad) {
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(aad);
            byte[] sealed = cipher.doFinal(plaintext);
            byte[] out = new byte[1 + NONCE_BYTES + sealed.length];
            out[0] = FORMAT_V1;
            System.arraycopy(nonce, 0, out, 1, NONCE_BYTES);
            System.arraycopy(sealed, 0, out, 1 + NONCE_BYTES, sealed.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new EnvelopeCryptoException("Encryption failed", e);
        }
    }

    private static byte[] open(SecretKeySpec key, byte[] envelope, byte[] aad) {
        if (envelope == null || envelope.length < 1 + NONCE_BYTES + TAG_BITS / 8 || envelope[0] != FORMAT_V1) {
            throw new EnvelopeCryptoException("Ciphertext is malformed or has an unknown format");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, envelope, 1, NONCE_BYTES));
            cipher.updateAAD(aad);
            int offset = 1 + NONCE_BYTES;
            return cipher.doFinal(envelope, offset, envelope.length - offset);
        } catch (GeneralSecurityException e) {
            // Same message for wrong key, wrong district/purpose/context and corruption: no oracle.
            throw new EnvelopeCryptoException("Authentication failed: wrong key, wrong district binding, or corrupted data");
        }
    }

    private static void validate(String districtSlug, String purpose) {
        if (districtSlug == null || !SLUG.matcher(districtSlug).matches()) {
            throw new EnvelopeCryptoException("District slug must be lowercase letters, digits and hyphens");
        }
        if (purpose == null || !PURPOSE.matcher(purpose).matches()) {
            throw new EnvelopeCryptoException("Purpose must be lowercase letters, digits, '.', '_' or '-'");
        }
    }
}
