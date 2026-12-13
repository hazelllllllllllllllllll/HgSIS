package org.hydrogen.ai.bedrock.budget;

/**
 * Thrown when a staff user exceeds the per-user sliding-window AI rate limit.
 */
public final class RateLimitExceededException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public RateLimitExceededException(String message) {
        super(message);
    }
}
