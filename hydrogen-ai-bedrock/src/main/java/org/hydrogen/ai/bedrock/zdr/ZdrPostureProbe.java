package org.hydrogen.ai.bedrock.zdr;

/**
 * Probes AWS Bedrock's account data-retention / invocation-logging posture and returns the raw mode
 * string (e.g. {@code "none"}, {@code "s3"}, {@code "cloudwatch"}, {@code "both"}).
 */
@FunctionalInterface
public interface ZdrPostureProbe {

    String inspectRetentionMode();
}
