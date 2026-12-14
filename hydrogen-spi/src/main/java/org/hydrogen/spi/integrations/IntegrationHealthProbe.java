package org.hydrogen.spi.integrations;

import org.hydrogen.spi.SpiComponent;

/**
 * Optional SPI contract implemented by built-in adapters or signed external connector JARs to supply
 * live health, TLS/ZDR posture, and service metadata to the Central Integration Hub.
 */
public interface IntegrationHealthProbe extends SpiComponent {

    /** Stable slug matching {@link IntegrationDescriptor#serviceKey()}. */
    String serviceKey();

    /** Optional descriptor supplied by a signed external plugin JAR; built-ins may return {@code null}. */
    default IntegrationDescriptor descriptor() {
        return null;
    }

    /** Executes a bounded, non-destructive reachability and posture check for {@code districtId}. */
    IntegrationHealthResult checkHealth(long districtId);
}
