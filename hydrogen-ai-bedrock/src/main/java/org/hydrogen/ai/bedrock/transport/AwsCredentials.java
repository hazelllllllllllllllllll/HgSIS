package org.hydrogen.ai.bedrock.transport;

import java.util.Objects;

/**
 * AWS IAM credentials used by {@link AwsSigV4Signer}.
 */
public record AwsCredentials(String accessKeyId, String secretAccessKey, String sessionToken) {

    public AwsCredentials {
        accessKeyId = Objects.requireNonNull(accessKeyId, "accessKeyId").trim();
        secretAccessKey = Objects.requireNonNull(secretAccessKey, "secretAccessKey").trim();
        sessionToken = sessionToken == null || sessionToken.isBlank() ? null : sessionToken.trim();
        if (accessKeyId.isEmpty() || secretAccessKey.isEmpty()) {
            throw new IllegalArgumentException("AWS accessKeyId and secretAccessKey must not be blank");
        }
    }

    @Override
    public String toString() {
        return "AwsCredentials[accessKeyId=" + accessKeyId
                + ", secretAccessKey=***, sessionToken=" + (sessionToken == null ? "null" : "***") + "]";
    }
}
