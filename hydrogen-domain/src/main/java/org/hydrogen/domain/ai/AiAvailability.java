package org.hydrogen.domain.ai;

import java.util.Objects;

/**
 * Runtime posture of Ask AI for one district, combining SPI {@code AiProvider} discovery with
 * {@code dbo.ai_district_settings}. Fails closed whenever the provider JAR is omitted, disabled, or ZDR is
 * not verified on both the provider and the district record.
 */
public record AiAvailability(
        boolean available,
        boolean providerPresent,
        String detectedProviderId,
        boolean providerZdrVerified,
        boolean districtEnabled,
        boolean districtZdrVerified,
        String reason) {

    public AiAvailability {
        Objects.requireNonNull(reason, "reason");
    }
}
