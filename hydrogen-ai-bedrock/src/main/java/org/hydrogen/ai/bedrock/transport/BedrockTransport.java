package org.hydrogen.ai.bedrock.transport;

import java.util.Optional;

/**
 * Injectable transport abstraction for AWS Bedrock Converse API ({@code POST /model/{modelId}/converse}).
 */
@FunctionalInterface
public interface BedrockTransport {

    ConverseResponse converse(ConverseRequest request);

    /**
     * AWS region targeted by this transport, when bound to a real regional endpoint.
     * Used by {@code BedrockAiProvider} to verify the transport region matches {@code BedrockZdrGate}.
     */
    default Optional<String> region() {
        return Optional.empty();
    }
}
