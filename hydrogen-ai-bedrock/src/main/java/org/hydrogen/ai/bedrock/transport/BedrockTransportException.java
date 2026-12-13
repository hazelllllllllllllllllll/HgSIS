package org.hydrogen.ai.bedrock.transport;

/**
 * Raised when a Bedrock Converse transport call fails (HTTP non-2xx, network error, or invalid payload).
 */
public final class BedrockTransportException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final int statusCode;

    public BedrockTransportException(String message) {
        super(message);
        this.statusCode = -1;
    }

    public BedrockTransportException(int statusCode, String message) {
        super(message);
        this.statusCode = statusCode;
    }

    public BedrockTransportException(String message, Throwable cause) {
        super(message, cause);
        this.statusCode = -1;
    }

    public int statusCode() {
        return statusCode;
    }
}
