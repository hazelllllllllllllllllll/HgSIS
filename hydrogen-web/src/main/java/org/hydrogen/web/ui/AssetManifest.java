package org.hydrogen.web.ui;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Immutable content-hash manifest for same-origin static assets generated at build time by
 * {@code :hydrogen-web:bundleFrontendAssets}.
 *
 * <p>Resolves logical paths such as {@code /css/b3c.css} or {@code /js/hydrogen_nav.js} to
 * fingerprinted URLs ({@code /assets/<12-hex-sha256>/css/b3c.css}) that are served with
 * {@code Cache-Control: public, max-age=31536000, immutable}. When a path is not present in the
 * manifest (for example in a bare test without generated resources), {@link #url(String)} degrades
 * gracefully to the original origin-relative path.
 */
public final class AssetManifest {

    public static final String ASSET_PREFIX = "/assets/";
    private static final String MANIFEST_RESOURCE = "/static/asset-manifest.properties";
    private static final Pattern HEX_HASH = Pattern.compile("^[0-9a-f]{12}$");
    private static final Logger log = LoggerFactory.getLogger(AssetManifest.class);

    private static final Map<String, String> HASH_BY_PATH = loadManifest();

    private AssetManifest() {}

    /**
     * Returns the fingerprinted {@code /assets/<hash><path>} URL for a known static asset, or the
     * original path unchanged if unknown or not origin-relative.
     */
    public static String url(String path) {
        if (path == null || path.isBlank()) {
            return path;
        }
        String trimmed = path.trim();
        if (!trimmed.startsWith("/") || trimmed.startsWith("//") || trimmed.startsWith(ASSET_PREFIX)) {
            return trimmed;
        }
        int qIdx = trimmed.indexOf('?');
        String cleanPath = qIdx >= 0 ? trimmed.substring(0, qIdx) : trimmed;
        String hash = HASH_BY_PATH.get(cleanPath);
        if (hash == null) {
            return trimmed;
        }
        return ASSET_PREFIX + hash + cleanPath;
    }

    /**
     * Returns {@code true} if {@code hash} is a valid 12-hex-character SHA-256 prefix matching the
     * current build manifest entry for {@code logicalPath}.
     */
    public static boolean matchesFingerprint(String hash, String logicalPath) {
        if (hash == null || logicalPath == null || !HEX_HASH.matcher(hash).matches()) {
            return false;
        }
        String expected = HASH_BY_PATH.get(logicalPath);
        return hash.equals(expected);
    }

    /**
     * Returns the logical path (e.g. {@code /css/b3c.css}) for a fingerprinted URL, or the input
     * path if it does not carry a fingerprint prefix.
     */
    public static String stripFingerprintPrefix(String path) {
        if (path == null || !path.startsWith(ASSET_PREFIX)) {
            return path;
        }
        int nextSlash = path.indexOf('/', ASSET_PREFIX.length());
        if (nextSlash <= ASSET_PREFIX.length()) {
            return path;
        }
        String candidateHash = path.substring(ASSET_PREFIX.length(), nextSlash);
        if (!HEX_HASH.matcher(candidateHash).matches()) {
            return path;
        }
        return path.substring(nextSlash);
    }

    /** Exposes an unmodifiable view of the loaded manifest (for diagnostics and tests). */
    public static Map<String, String> entries() {
        return HASH_BY_PATH;
    }

    private static Map<String, String> loadManifest() {
        try (InputStream in = AssetManifest.class.getResourceAsStream(MANIFEST_RESOURCE)) {
            if (in == null) {
                log.debug("Static asset manifest {} not present; serving unhashed asset URLs", MANIFEST_RESOURCE);
                return Map.of();
            }
            Map<String, String> map = new HashMap<>();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                        continue;
                    }
                    int eq = trimmed.indexOf('=');
                    if (eq <= 0 || eq == trimmed.length() - 1) {
                        continue;
                    }
                    String logicalPath = trimmed.substring(0, eq).trim();
                    String hash = trimmed.substring(eq + 1).trim();
                    if (logicalPath.startsWith("/") && HEX_HASH.matcher(hash).matches()) {
                        map.put(logicalPath, hash);
                    }
                }
            }
            return Collections.unmodifiableMap(map);
        } catch (IOException ex) {
            log.warn("Failed to read static asset manifest {}; falling back to unhashed URLs", MANIFEST_RESOURCE, ex);
            return Map.of();
        }
    }
}
