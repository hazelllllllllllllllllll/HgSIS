package org.hydrogen.ai.bedrock.transport;

/**
 * Injectable transport abstraction for AWS Bedrock Converse API ({@code POST /model/{modelId}/converse}).
 */
@FunctionalInterface
public interface BedrockTransport {

    ConverseResponse converse(ConverseRequest request);
}
