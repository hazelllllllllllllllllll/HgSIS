package org.hydrogen.dr.crypto;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Envelope encryption for one or more districts. Format version 2.
 *
 * <ul>
 *   <li>Each district purpose has its own random 256-bit DEK with a random 8-byte id, stored only as a
 *       {@link WrappedDek}: {@code [0x02][nonce 12][AES-256-GCM ciphertext+tag]} under a KEK, with AAD
 *       {@code [0x02] "hydrogen-dr/dek-wrap/v2:" slug ":" kekVersion ":" purpose ":" dekId}. Moving a wrapped
 *       DEK to another district, purpose, KEK version or DEK id makes the tag check fail.</li>
 *   <li>Data envelopes are {@code [0x02][dekId 8][nonce 12][ciphertext+tag]}, AES-256-GCM under the DEK, with
 *       AAD = the 9 header bytes (format byte and DEK id) followed by
 *       {@code "hydrogen-dr/data/v2:" slug ":" purpose ":" context}. Flipping the format byte or the DEK id
 *       fails authentication. The KEK version is <em>not</em> in the data AAD, so {@link #rewrapDek} (KEK
 *       rotation) never requires touching district data.</li>
 *   <li>{@code context} is <strong>required</strong>: it binds a ciphertext to its row, for example
 *       {@code "students:42"} (table and primary key). A ciphertext copied to another row fails to decrypt.
 *       Slug and purpose cannot contain ':', so the context is everything after the second ':' and the AAD
 *       is unambiguous.</li>
 *   <li><strong>2^32 limit.</strong> Every encryption draws a fresh 96-bit random nonce, and NIST SP 800-38D
 *       caps one key at 2^32 random-nonce encryptions. This class counts encryptions per DEK and refuses once
 *       a process reaches {@link #DEFAULT_ENCRYPTIONS_PER_DEK} (2^30) under one DEK. The counter is per
 *       process and resets on restart, so it is a tripwire, not a global guarantee: roll a DEK (generate a new
 *       one, re-encrypt, keep the old id readable) long before 2^32 encryptions across all nodes.</li>
 * </ul>
 *
 * <p>Thread-safe. The key ring can be swapped at runtime with {@link #installKeyRing} for zero-downtime
 * rotation. Version 1 envelopes and wraps are refused.
 */
public final class DistrictEnvelopeCipher {

    /** Per-process, per-DEK encryption cap; well under the 2^32 random-nonce bound for one key. */
    public static final long DEFAULT_ENCRYPTIONS_PER_DEK = 1L << 30;

    private static final byte FORMAT_V2 = 2;
    private static final int DEK_ID_BYTES = 8;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int DEK_BYTES = 32;
    private static final int DATA_HEADER = 1 + DEK_ID_BYTES;
    private static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");
    private static final Pattern PURPOSE = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");
    private static final Pattern DEK_ID = Pattern.compile("[0-9a-f]{16}");
    private static final HexFormat HEX = HexFormat.of();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final AtomicReference<KeyRing> keyRing;
    private final long encryptionsPerDek;
    private final Map<String, AtomicLong> encryptions = new ConcurrentHashMap<>();

    public DistrictEnvelopeCipher(KeyRing keyRing) {
        this(keyRing, DEFAULT_ENCRYPTIONS_PER_DEK);
    }

    /** Test seam for the per-DEK encryption cap. */
    DistrictEnvelopeCipher(KeyRing keyRing, long encryptionsPerDek) {
        this.keyRing = new AtomicReference<>(Objects.requireNonNull(keyRing, "keyRing"));
        if (encryptionsPerDek < 1 || encryptionsPerDek > (1L << 32)) {
            throw new IllegalArgumentException("encryptionsPerDek must be in 1..2^32");
        }
        this.encryptionsPerDek = encryptionsPerDek;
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
        byte[] id = new byte[DEK_ID_BYTES];
        try {
            RANDOM.nextBytes(dek);
            RANDOM.nextBytes(id);
            String dekId = HEX.formatHex(id);
            KeyEncryptionKey kek = keyRing.get().current();
            return new WrappedDek(districtSlug, kek.version(), purpose, dekId,
                    seal(kek.asSecretKey(), new byte[] {FORMAT_V2}, dek,
                            wrapAad(districtSlug, kek.version(), purpose, dekId)));
        } finally {
            KeyMaterialZeroizer.wipe(dek);
        }
    }

    /**
     * Encrypts {@code plaintext} under the district's DEK. {@code context} is required extra AAD naming the
     * row the value belongs to, e.g. {@code "students:42"}.
     */
    public byte[] encrypt(WrappedDek wrapped, byte[] plaintext, String context) {
        requireContext(context);
        byte[] dek = unwrap(wrapped);
        try {
            countEncryption(wrapped);
            byte[] header = dataHeader(wrapped.dekId());
            return seal(new SecretKeySpec(dek, "AES"), header, plaintext, dataAad(header, wrapped, context));
        } finally {
            KeyMaterialZeroizer.wipe(dek);
        }
    }

    public byte[] decrypt(WrappedDek wrapped, byte[] ciphertext, String context) {
        requireContext(context);
        if (ciphertext == null || ciphertext.length < DATA_HEADER + NONCE_BYTES + TAG_BITS / 8) {
            throw new EnvelopeCryptoException("Ciphertext is malformed");
        }
        requireFormat(ciphertext[0]);
        byte[] header = java.util.Arrays.copyOf(ciphertext, DATA_HEADER);
        byte[] dek = unwrap(wrapped);
        try {
            if (!HEX.formatHex(header, 1, DATA_HEADER).equals(wrapped.dekId())) {
                throw authFailed(); // written under a different DEK; same message as any other mismatch
            }
            return open(new SecretKeySpec(dek, "AES"), ciphertext, DATA_HEADER, dataAad(header, wrapped, context));
        } finally {
            KeyMaterialZeroizer.wipe(dek);
        }
    }

    /**
     * Re-wraps the DEK under {@code targetKekVersion}, which must be the ring's current version (a rewrap never
     * moves a DEK to an older KEK). The DEK and its id are unchanged, so data already encrypted with it stays
     * readable and nothing in the district's data needs rewriting.
     */
    public WrappedDek rewrapDek(WrappedDek wrapped, String targetKekVersion) {
        KeyEncryptionKey.validateVersion(targetKekVersion);
        KeyRing ring = keyRing.get();
        KeyEncryptionKey target = ring.get(targetKekVersion);
        if (target.ordinal() < ring.current().ordinal()) {
            throw new EnvelopeCryptoException("Refusing to rewrap to " + targetKekVersion + ", which is older than "
                    + "the current " + ring.currentVersion());
        }
        byte[] dek = unwrap(wrapped);
        try {
            return new WrappedDek(wrapped.districtSlug(), target.version(), wrapped.purpose(), wrapped.dekId(),
                    seal(target.asSecretKey(), new byte[] {FORMAT_V2}, dek,
                            wrapAad(wrapped.districtSlug(), target.version(), wrapped.purpose(), wrapped.dekId())));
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
        if (!DEK_ID.matcher(wrapped.dekId()).matches()) {
            throw new EnvelopeCryptoException("Wrapped DEK id is malformed");
        }
        byte[] blob = wrapped.blob();
        if (blob.length < 1 + NONCE_BYTES + TAG_BITS / 8) {
            throw new EnvelopeCryptoException("Wrapped DEK is malformed");
        }
        requireFormat(blob[0]);
        KeyEncryptionKey kek = keyRing.get().get(wrapped.kekVersion());
        byte[] dek = open(kek.asSecretKey(), blob, 1,
                wrapAad(wrapped.districtSlug(), wrapped.kekVersion(), wrapped.purpose(), wrapped.dekId()));
        if (dek.length != DEK_BYTES) {
            KeyMaterialZeroizer.wipe(dek);
            throw new EnvelopeCryptoException("Wrapped DEK is malformed");
        }
        return dek;
    }

    private void countEncryption(WrappedDek wrapped) {
        String key = wrapped.districtSlug() + ":" + wrapped.purpose() + ":" + wrapped.dekId();
        long n = encryptions.computeIfAbsent(key, k -> new AtomicLong()).incrementAndGet();
        if (n > encryptionsPerDek) {
            throw new EnvelopeCryptoException("DEK " + wrapped.dekId() + " reached its encryption limit in this "
                    + "process; roll the DEK (generate a new one and re-encrypt)");
        }
    }

    private static byte[] dataHeader(String dekId) {
        byte[] header = new byte[DATA_HEADER];
        header[0] = FORMAT_V2;
        System.arraycopy(HEX.parseHex(dekId), 0, header, 1, DEK_ID_BYTES);
        return header;
    }

    /** AAD for a DEK wrap: the format byte, then the binding string. */
    private static byte[] wrapAad(String slug, String kekVersion, String purpose, String dekId) {
        return concat(new byte[] {FORMAT_V2},
                ("hydrogen-dr/dek-wrap/v2:" + slug + ":" + kekVersion + ":" + purpose + ":" + dekId)
                        .getBytes(StandardCharsets.UTF_8));
    }

    /** AAD for data: the envelope's header bytes as stored, then the binding string. */
    private static byte[] dataAad(byte[] header, WrappedDek wrapped, String context) {
        return concat(header, ("hydrogen-dr/data/v2:" + wrapped.districtSlug() + ":" + wrapped.purpose() + ":" + context)
                .getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] seal(SecretKeySpec key, byte[] header, byte[] plaintext, byte[] aad) {
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(aad);
            byte[] sealed = cipher.doFinal(plaintext);
            byte[] out = new byte[header.length + NONCE_BYTES + sealed.length];
            System.arraycopy(header, 0, out, 0, header.length);
            System.arraycopy(nonce, 0, out, header.length, NONCE_BYTES);
            System.arraycopy(sealed, 0, out, header.length + NONCE_BYTES, sealed.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new EnvelopeCryptoException("Encryption failed", e);
        }
    }

    private static byte[] open(SecretKeySpec key, byte[] envelope, int headerLength, byte[] aad) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, envelope, headerLength, NONCE_BYTES));
            cipher.updateAAD(aad);
            int offset = headerLength + NONCE_BYTES;
            return cipher.doFinal(envelope, offset, envelope.length - offset);
        } catch (GeneralSecurityException e) {
            throw authFailed();
        }
    }

    private static EnvelopeCryptoException authFailed() {
        // Same message for wrong key, wrong district/purpose/context/DEK id and corruption: no oracle.
        return new EnvelopeCryptoException("Authentication failed: wrong key, wrong district binding, or corrupted data");
    }

    private static void requireFormat(byte format) {
        if (format == 1) {
            throw new EnvelopeCryptoException("Envelope format 1 is no longer supported (format 2 adds the DEK id "
                    + "and authenticates the header); re-encrypt with the current version");
        }
        if (format != FORMAT_V2) {
            throw new EnvelopeCryptoException("Ciphertext has an unknown format");
        }
    }

    private static void requireContext(String context) {
        if (context == null || context.isBlank()) {
            throw new EnvelopeCryptoException("A non-empty context (e.g. \"students:42\", table and primary key) "
                    + "is required to bind the ciphertext to its row");
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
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
