package org.hydrogen.web.integrations;

import java.util.Locale;
import java.util.Map;
import org.hydrogen.domain.integrations.IntegrationRegistryService;

/**
 * Resolves curated local zero-egress SVG asset slugs under {@code /img/integrations/} and
 * deterministic non-teal monogram fallback classes for custom OAuth apps and SPI plugins.
 */
public final class IntegrationLogoCatalog {

    private static final Map<String, String> BUILT_IN_SLUGS = Map.ofEntries(
            Map.entry("hydrogen", "hydrogen"),
            Map.entry("canvas", "canvas"),
            Map.entry("bedrock", "bedrock"),
            Map.entry("twilio", "twilio"),
            Map.entry("google", "google"),
            Map.entry("entra", "entra"),
            Map.entry("cepi", "cepi"),
            Map.entry("mcir", "mcir"),
            Map.entry("wayne", "wayne"),
            Map.entry("webhooks", "webhooks"),
            Map.entry("county_hub", "county_hub"),
            Map.entry("county-hub", "county_hub"),
            Map.entry("clever", "clever"),
            Map.entry("revtrak", "revtrak"),
            Map.entry("traversa", "traversa"));

    private static final Map<String, String> BRAND_CLASSES = Map.ofEntries(
            Map.entry("canvas", "int-brand--canvas"),
            Map.entry("bedrock", "int-brand--bedrock"),
            Map.entry("twilio", "int-brand--twilio"),
            Map.entry("google", "int-brand--google"),
            Map.entry("entra", "int-brand--entra"),
            Map.entry("cepi", "int-brand--cepi"),
            Map.entry("mcir", "int-brand--mcir"),
            Map.entry("wayne", "int-brand--wayne"),
            Map.entry("webhooks", "int-brand--webhooks"),
            Map.entry("county_hub", "int-brand--county-hub"),
            Map.entry("county-hub", "int-brand--county-hub"),
            Map.entry("clever", "int-brand--clever"),
            Map.entry("revtrak", "int-brand--revtrak"),
            Map.entry("traversa", "int-brand--traversa"));

    private IntegrationLogoCatalog() {}

    /**
     * Returns the local SVG file stem (without {@code .svg}) when {@code key} matches one of the 14
     * curated built-in partner assets, or {@code null} to render the deterministic monogram tile.
     */
    public static String resolveBuiltInSlug(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        return BUILT_IN_SLUGS.get(key.trim().toLowerCase(Locale.ROOT));
    }

    /** Returns the curated CSS brand class or deterministic non-teal monogram class for {@code serviceKey}. */
    public static String brandClassFor(String serviceKey) {
        if (serviceKey == null || serviceKey.isBlank()) {
            return monogramBrandClass("integration");
        }
        String normalized = serviceKey.trim().toLowerCase(Locale.ROOT);
        return BRAND_CLASSES.getOrDefault(normalized, monogramBrandClass(normalized));
    }

    /** Computes 2-letter uppercase initials for the monogram fallback tile. */
    public static String monogramInitials(String fallbackName) {
        return IntegrationRegistryService.monogramInitials(fallbackName);
    }

    /** Computes the deterministic non-teal CSS class ({@code int-brand--mono-0..7}) for {@code seed}. */
    public static String monogramBrandClass(String seed) {
        return IntegrationRegistryService.monogramBrandClass(seed);
    }
}
