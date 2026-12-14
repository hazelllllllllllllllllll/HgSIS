package org.hydrogen.hub.ingest;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for the authenticated County Hub snapshot ingestion endpoint ({@code POST
 * /api/ingest/snapshots}).
 *
 * <p>Per-district HMAC-SHA256 signing secrets are configured under {@code
 * hydrogen.hub.ingest.secrets.<districtSlug>}. Any district without a non-blank configured secret
 * fails closed with HTTP {@code 401}.
 */
@ConfigurationProperties(prefix = "hydrogen.hub.ingest")
public class CountyIngestProperties {

    public static final Duration DEFAULT_MAX_CLOCK_SKEW = Duration.ofMinutes(5);
    public static final int DEFAULT_MAX_BODY_BYTES = 256 * 1024;

    private Map<String, String> secrets = new LinkedHashMap<>();
    private Duration maxClockSkew = DEFAULT_MAX_CLOCK_SKEW;
    private int maxBodyBytes = DEFAULT_MAX_BODY_BYTES;

    public Map<String, String> getSecrets() {
        return Collections.unmodifiableMap(secrets);
    }

    public void setSecrets(Map<String, String> secrets) {
        this.secrets = new LinkedHashMap<>();
        if (secrets != null) {
            for (Map.Entry<String, String> entry : secrets.entrySet()) {
                if (entry.getKey() != null && !entry.getKey().isBlank()) {
                    this.secrets.put(entry.getKey().trim().toLowerCase(Locale.ROOT), entry.getValue());
                }
            }
        }
    }

    public Duration getMaxClockSkew() {
        return maxClockSkew;
    }

    public void setMaxClockSkew(Duration maxClockSkew) {
        if (maxClockSkew == null || maxClockSkew.isNegative()) {
            throw new IllegalArgumentException("maxClockSkew must be a non-negative duration");
        }
        this.maxClockSkew = maxClockSkew;
    }

    public int getMaxBodyBytes() {
        return maxBodyBytes;
    }

    public void setMaxBodyBytes(int maxBodyBytes) {
        if (maxBodyBytes <= 0) {
            throw new IllegalArgumentException("maxBodyBytes must be positive, got " + maxBodyBytes);
        }
        this.maxBodyBytes = maxBodyBytes;
    }

    @Override
    public String toString() {
        return "CountyIngestProperties[configuredDistricts="
                + secrets.size()
                + ", maxClockSkew="
                + maxClockSkew
                + ", maxBodyBytes="
                + maxBodyBytes
                + "]";
    }
}
