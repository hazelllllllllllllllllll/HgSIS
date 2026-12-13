package org.hydrogen.domain.roles;

import java.util.HexFormat;

/** Hex text for a {@code ROWVERSION} value. */
public final class RowVersions {

    private RowVersions() {}

    public static String toHex(byte[] version) {
        return version == null ? "" : HexFormat.of().formatHex(version);
    }

    /** Parses hex text; returns null for null or empty, and throws {@link IllegalArgumentException} for junk. */
    public static byte[] fromHex(String hex) {
        if (hex == null || hex.isBlank()) {
            return null;
        }
        return HexFormat.of().parseHex(hex.trim());
    }
}
