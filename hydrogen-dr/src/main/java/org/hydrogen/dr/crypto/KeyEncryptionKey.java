package org.hydrogen.dr.crypto;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.regex.Pattern;
import javax.crypto.spec.SecretKeySpec;

/**
 * A versioned AES-256 key-encryption key ({@code kek-v1}, {@code kek-v2}, ...). The raw bytes never
 * leave this class except through {@link #asSecretKey()} for a cipher call, and {@link #toString()},
 * {@link #equals(Object)} and exceptions never expose them.
 */
public final class KeyEncryptionKey {

    public static final int KEY_BYTES = 32;
    private static final Pattern VERSION = Pattern.compile("kek-v[1-9][0-9]{0,5}");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String version;
    private final byte[] key;
    private volatile boolean destroyed;

    /** Copies {@code keyBytes}; the caller keeps (and should wipe) its own buffer. */
    public KeyEncryptionKey(String version, byte[] keyBytes) {
        validateVersion(version);
        if (keyBytes == null || keyBytes.length != KEY_BYTES) {
            // Length only: never echo the bytes.
            throw new EnvelopeCryptoException(
                    "A key-encryption key must be exactly " + KEY_BYTES + " bytes (AES-256)");
        }
        this.version = version;
        this.key = keyBytes.clone();
    }

    public static KeyEncryptionKey generate(String version) {
        byte[] bytes = new byte[KEY_BYTES];
        try {
            RANDOM.nextBytes(bytes);
            return new KeyEncryptionKey(version, bytes);
        } finally {
            KeyMaterialZeroizer.wipe(bytes);
        }
    }

    public static void validateVersion(String version) {
        if (version == null || !VERSION.matcher(version).matches()) {
            throw new EnvelopeCryptoException("A KEK version must look like kek-v1, kek-v2, ...");
        }
    }

    public String version() {
        return version;
    }

    /** Numeric part of the version, for ordering ({@code kek-v10} is newer than {@code kek-v2}). */
    public int ordinal() {
        return Integer.parseInt(version.substring("kek-v".length()));
    }

    SecretKeySpec asSecretKey() {
        requireUsable();
        return new SecretKeySpec(key, "AES");
    }

    /** True when both keys hold the same bytes; constant-time in the key content. */
    public boolean sameKeyMaterial(KeyEncryptionKey other) {
        if (other == null) {
            return false;
        }
        requireUsable();
        other.requireUsable();
        return MessageDigest.isEqual(key, other.key);
    }

    /** Wipes the raw bytes. The key is unusable afterwards. */
    public void destroy() {
        destroyed = true;
        KeyMaterialZeroizer.wipe(key);
    }

    public boolean isDestroyed() {
        return destroyed;
    }

    private void requireUsable() {
        if (destroyed) {
            throw new EnvelopeCryptoException("KEK " + version + " has been destroyed");
        }
    }

    @Override
    public String toString() {
        return "KeyEncryptionKey[version=" + version + (destroyed ? ", destroyed" : "") + ", key=<redacted>]";
    }

    /** Identity-by-version only; key bytes are never part of equality or hashing. */
    @Override
    public boolean equals(Object o) {
        return o instanceof KeyEncryptionKey k && k.version.equals(version);
    }

    @Override
    public int hashCode() {
        return version.hashCode();
    }
}
