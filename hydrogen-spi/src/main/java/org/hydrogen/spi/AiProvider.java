package org.hydrogen.spi;

import java.util.Objects;

/**
 * A model backend shipped as its own {@code hydrogen-ai-*} JAR (Bedrock, Azure OpenAI, ...). A district that wants
 * a physically AI-free install simply omits the JAR from disk.
 */
public interface AiProvider extends SpiComponent {

    String providerId();

    /** Whether this deployment of the provider is verified to run under a Zero Data Retention agreement. */
    ZdrStatus zdrStatus();

    /** Student data may only be sent to a provider whose ZDR status is {@link ZdrStatus#VERIFIED}. */
    default boolean mayReceiveStudentData() {
        return zdrStatus() == ZdrStatus.VERIFIED;
    }

    AiResponse complete(AiRequest request);

    enum ZdrStatus { VERIFIED, NOT_VERIFIED, UNKNOWN }

    /** {@code containsStudentData} lets the host enforce the ZDR gate before the call is made. */
    record AiRequest(String systemPrompt, String userPrompt, boolean containsStudentData) {
        public AiRequest {
            Objects.requireNonNull(userPrompt, "userPrompt");
            systemPrompt = systemPrompt == null ? "" : systemPrompt;
        }
    }

    record AiResponse(String text, int inputTokens, int outputTokens) {
        public AiResponse {
            Objects.requireNonNull(text, "text");
        }
    }
}
