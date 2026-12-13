package org.hydrogen.dr.crypto;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * An immutable set of {@link KeyEncryptionKey}s with one designated current version. Rotation is
 * "add the new KEK as current, keep the old one until every wrapped DEK is rewrapped, then retire it",
 * each step producing a new ring that is swapped into {@link DistrictEnvelopeCipher} atomically.
 */
public final class KeyRing {

    private final Map<String, KeyEncryptionKey> keys;
    private final String currentVersion;

    private KeyRing(Map<String, KeyEncryptionKey> keys, String currentVersion) {
        this.keys = Map.copyOf(keys);
        this.currentVersion = currentVersion;
    }

    public static KeyRing of(KeyEncryptionKey current, KeyEncryptionKey... others) {
        Map<String, KeyEncryptionKey> map = new TreeMap<>();
        map.put(current.version(), current);
        for (KeyEncryptionKey other : others) {
            if (map.putIfAbsent(other.version(), other) != null) {
                throw new EnvelopeCryptoException("Duplicate KEK version " + other.version());
            }
        }
        return new KeyRing(map, current.version());
    }

    public String currentVersion() {
        return currentVersion;
    }

    public KeyEncryptionKey current() {
        return keys.get(currentVersion);
    }

    public KeyEncryptionKey get(String version) {
        KeyEncryptionKey key = keys.get(version);
        if (key == null) {
            throw new EnvelopeCryptoException("KEK version " + version + " is not in the key ring");
        }
        return key;
    }

    public boolean contains(String version) {
        return keys.containsKey(version);
    }

    /** Versions held, oldest first. */
    public List<String> versions() {
        return keys.values().stream()
                .sorted(Comparator.comparingInt(KeyEncryptionKey::ordinal))
                .map(KeyEncryptionKey::version)
                .toList();
    }

    public Collection<KeyEncryptionKey> keys() {
        return keys.values();
    }

    /**
     * A ring that also holds {@code next} and makes it current. The new version must be strictly newer
     * than every version held, and must not reuse key bytes of an existing KEK.
     */
    public KeyRing rotateTo(KeyEncryptionKey next) {
        for (KeyEncryptionKey existing : keys.values()) {
            if (existing.version().equals(next.version())) {
                throw new EnvelopeCryptoException("KEK version " + next.version() + " already exists");
            }
            if (existing.ordinal() > next.ordinal()) {
                throw new EnvelopeCryptoException("A new KEK must be newer than every version in the ring");
            }
            if (existing.sameKeyMaterial(next)) {
                throw new EnvelopeCryptoException("A rotated KEK must not reuse an existing key");
            }
        }
        Map<String, KeyEncryptionKey> map = new TreeMap<>(keys);
        map.put(next.version(), next);
        return new KeyRing(map, next.version());
    }

    /**
     * A ring without {@code version}. The current version cannot be retired. Keys are shared with the
     * ring this was derived from, so the caller {@link KeyEncryptionKey#destroy() destroys} a retired KEK
     * explicitly once nothing else holds it.
     */
    public KeyRing retire(String version) {
        if (version.equals(currentVersion)) {
            throw new EnvelopeCryptoException("The current KEK cannot be retired; rotate first");
        }
        if (!keys.containsKey(version)) {
            throw new EnvelopeCryptoException("KEK version " + version + " is not in the key ring");
        }
        Map<String, KeyEncryptionKey> map = new TreeMap<>(keys);
        map.remove(version);
        return new KeyRing(map, currentVersion);
    }

    @Override
    public String toString() {
        return "KeyRing[current=" + currentVersion + ", versions=" + versions() + ", keys=<redacted>]";
    }
}
