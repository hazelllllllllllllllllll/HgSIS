package org.hydrogen.web.integrations;

/**
 * View model for the reusable Full-Color Service Brand Banner ({@code @template.integrations.brand_banner}).
 */
public record ServiceBannerModel(
        String serviceKey,
        String displayName,
        String vendorName,
        String categoryLabel,
        String brandClass,
        String logoKey,
        String statusLabel,
        String directionLabel,
        String transportModeLabel,
        String lastActivityLabel,
        boolean configured,
        boolean paused,
        String domainConsoleHref,
        String domainConsoleLabel) {

    public boolean isConfigured() {
        return configured;
    }

    public boolean isPaused() {
        return paused;
    }
}
