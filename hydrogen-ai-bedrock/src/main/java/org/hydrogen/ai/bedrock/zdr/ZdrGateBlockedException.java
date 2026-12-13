package org.hydrogen.ai.bedrock.zdr;

import java.util.Objects;
import org.hydrogen.spi.AiProvider.ZdrStatus;

/**
 * Thrown fail-closed whenever a Bedrock request containing student data is blocked by the
 * Zero-Data-Retention ({@code mode = none}) gate.
 */
public final class ZdrGateBlockedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final ZdrStatus status;

    public ZdrGateBlockedException(ZdrStatus status, String message) {
        super(Objects.requireNonNull(message, "message"));
        this.status = Objects.requireNonNull(status, "status");
    }

    public ZdrStatus status() {
        return status;
    }
}
