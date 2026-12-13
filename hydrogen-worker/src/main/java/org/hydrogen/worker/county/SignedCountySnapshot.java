package org.hydrogen.worker.county;

import java.time.LocalDate;
import java.util.Objects;

/**
 * Signed outbound JSON payload ready for delivery to the County Hub ingestion endpoint.
 *
 * <p>Signature headers follow {@link org.hydrogen.webhooks.delivery.WebhookSigner}:
 * {@code X-Hydrogen-Timestamp} (epoch seconds) and {@code X-Hydrogen-Signature-256}
 * ({@code sha256=<hex HMAC-SHA256(secret, timestamp + "." + payloadJson)>}).
 */
public record SignedCountySnapshot(
        String districtSlug,
        LocalDate snapshotDate,
        CountySnapshotPayload payload,
        String payloadJson,
        String timestampHeader,
        String signatureHeader) {

    public SignedCountySnapshot {
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(snapshotDate, "snapshotDate");
        Objects.requireNonNull(payload, "payload");
        Objects.requireNonNull(payloadJson, "payloadJson");
        Objects.requireNonNull(timestampHeader, "timestampHeader");
        Objects.requireNonNull(signatureHeader, "signatureHeader");
    }
}
