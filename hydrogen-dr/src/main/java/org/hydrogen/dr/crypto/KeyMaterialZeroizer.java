package org.hydrogen.dr.crypto;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Wipes temporary key buffers. Best effort: the JVM may have copied a buffer (GC, JIT) and the JCE
 * provider keeps its own key schedule, so this shortens the life of plaintext key bytes on the heap
 * rather than guaranteeing they are gone.
 */
public final class KeyMaterialZeroizer {

    private KeyMaterialZeroizer() {}

    /** Overwrites {@code buffer} with zeros. Null is ignored. */
    public static void wipe(byte[] buffer) {
        if (buffer != null) {
            Arrays.fill(buffer, (byte) 0);
        }
    }

    public static void wipeAll(byte[]... buffers) {
        if (buffers != null) {
            for (byte[] buffer : buffers) {
                wipe(buffer);
            }
        }
    }

    /** Opens a scope that wipes every buffer registered with it when closed, even on exceptions. */
    public static Scope scope() {
        return new Scope();
    }

    /** try-with-resources holder: {@code try (var z = KeyMaterialZeroizer.scope()) { byte[] k = z.track(...); }}. */
    public static final class Scope implements AutoCloseable {

        private final List<byte[]> tracked = new ArrayList<>();

        private Scope() {}

        public byte[] track(byte[] buffer) {
            tracked.add(buffer);
            return buffer;
        }

        @Override
        public void close() {
            tracked.forEach(KeyMaterialZeroizer::wipe);
            tracked.clear();
        }
    }
}
