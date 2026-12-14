package org.hydrogen.spi.integrations;

import java.util.List;
import java.util.Map;

/**
 * Result returned by an {@link IntegrationHealthProbe} for one district's service connection.
 *
 * @param ok                {@code true} when the connection and compliance posture passed checks
 * @param status            operational status label (e.g. {@code "connected"}, {@code "attention"}, {@code "degraded"})
 * @param latencyMs         measured probe latency in milliseconds (non-negative)
 * @param summary           concise human-readable posture summary (never includes secrets or student PII)
 * @param postureFacts      ordered key/value runtime facts (TLS version, ZDR status, SPI signature, etc.)
 * @param attentionMessages zero or more actionable warning descriptions surfaced to district staff
 */
public record IntegrationHealthResult(
        boolean ok,
        String status,
        int latencyMs,
        String summary,
        Map<String, String> postureFacts,
        List<String> attentionMessages) {

    public IntegrationHealthResult {
        status = status == null || status.isBlank() ? (ok ? "connected" : "attention") : status;
        latencyMs = Math.max(0, latencyMs);
        summary = summary == null ? "" : summary;
        postureFacts = postureFacts == null ? Map.of() : Map.copyOf(postureFacts);
        attentionMessages = attentionMessages == null ? List.of() : List.copyOf(attentionMessages);
    }

    public static IntegrationHealthResult healthy(int latencyMs, String summary, Map<String, String> postureFacts) {
        return new IntegrationHealthResult(true, "connected", latencyMs, summary, postureFacts, List.of());
    }

    public static IntegrationHealthResult attention(
            int latencyMs, String summary, Map<String, String> postureFacts, List<String> attentionMessages) {
        return new IntegrationHealthResult(false, "attention", latencyMs, summary, postureFacts, attentionMessages);
    }
}
