package org.hydrogen.ai.bedrock.zdr;

import java.time.Instant;
import java.util.Objects;
import org.hydrogen.spi.AiProvider.ZdrStatus;

/**
 * Immutable snapshot of one {@link BedrockZdrGate} verification pass.
 */
public record ZdrVerificationResult(
        ZdrStatus status,
        String region,
        String retentionMode,
        String reason,
        Instant checkedAt) {

    public ZdrVerificationResult {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(checkedAt, "checkedAt");
    }

    public boolean verified() {
        return status == ZdrStatus.VERIFIED;
    }
}
