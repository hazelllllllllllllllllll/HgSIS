package org.hydrogen.domain.integrations;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.spi.integrations.IntegrationDescriptor;

/**
 * Domain value objects for the Central Integration Hub ({@code V034}/{@code V035}).
 *
 * <p>No view or exception record ever stores plaintext secrets or raw AES-GCM ciphertext.
 */
public final class IntegrationModels {

    private IntegrationModels() {}

    /** One directional sync or data-exchange flow displayed inside the Service Overview schematic. */
    public record DataFlowSpec(String sourceLabel, String directionAndCadence, String targetLabel) {}

    /** Identifier and term mapping summary displayed on the {@code mapping & scope} pivot. */
    public record MappingRuleSpec(String primaryJoinKey, String schoolYearPolicy, String conflictRule) {}

    /** Resolved catalog entry combining the SPI descriptor with WCAG-verified banner color and JAR status. */
    public record ServiceCatalogEntry(
            IntegrationDescriptor descriptor,
            String effectiveBannerColorHex,
            String brandCssClass,
            boolean pluginJarInstalled,
            boolean pluginSignatureVerified,
            String pluginJarFileName,
            List<DataFlowSpec> dataFlows,
            MappingRuleSpec mappingRule) {

        public ServiceCatalogEntry {
            Objects.requireNonNull(descriptor, "descriptor");
            dataFlows = dataFlows == null ? List.of() : List.copyOf(dataFlows);
        }

        public String serviceKey() {
            return descriptor.serviceKey();
        }
    }

    /** Persisted connection metadata from {@code dbo.integration_connections} (strictly write-only secrets). */
    public record IntegrationConnection(
            long id,
            String serviceKey,
            String status,
            String transportMode,
            String endpointUrl,
            Map<String, Object> config,
            boolean hasSecret,
            String secretSha256,
            boolean hasPreviousSecret,
            Instant rotationGraceUntil,
            Instant secretExpiresAt,
            Instant lastSyncAt,
            Instant lastHealthCheckAt,
            Boolean lastHealthOk,
            Integer lastHealthLatencyMs,
            String lastHealthSummary,
            Long updatedByUserId,
            Instant updatedAt) {

        public IntegrationConnection {
            config = config == null ? Map.of() : Map.copyOf(config);
        }

        public boolean isConfigured() {
            return !"disabled".equals(status);
        }

        public boolean isPaused() {
            return "paused".equals(status);
        }

        public boolean inRotationGrace(Instant now) {
            return hasPreviousSecret && rotationGraceUntil != null && rotationGraceUntil.isAfter(now);
        }

        @Override
        public String toString() {
            return "IntegrationConnection[id=" + id + ", serviceKey=" + serviceKey
                    + ", status=" + status + ", transportMode=" + transportMode
                    + ", hasSecret=" + hasSecret + ", secretSha256=" + secretSha256 + "]";
        }
    }

    /** Request payload for connecting or updating an external service configuration. */
    public record ConnectionConfigRequest(
            String endpointUrl,
            String transportMode,
            Map<String, Object> config,
            String secretValue,
            Instant secretExpiresAt,
            boolean allowLocalSimulatorEndpoint) {

        public ConnectionConfigRequest {
            config = config == null ? Map.of() : Map.copyOf(config);
        }

        @Override
        public String toString() {
            return "ConnectionConfigRequest[transportMode=" + transportMode
                    + ", hasSecretValue=" + (secretValue != null && !secretValue.isBlank()) + "]";
        }
    }

    /** Per-building enablement row combining {@code dbo.schools} and {@code dbo.integration_school_scopes}. */
    public record SchoolScopeRow(
            long schoolId,
            String schoolName,
            boolean enabled,
            String externalSchoolCode,
            int linkedRecordCount,
            Instant lastActivityAt) {}

    /** One immutable audit ledger row from {@code dbo.integration_activity_logs}. */
    public record ActivityLogEntry(
            long id,
            long connectionId,
            String serviceKey,
            String correlationId,
            String operationType,
            String operationLabel,
            String status,
            int recordCount,
            Integer durationMs,
            String detailSummary,
            boolean containsMaskedPii,
            boolean retryable,
            Long retriedByLogId,
            Long retriedFromLogId,
            Long actorUserId,
            Instant createdAt) {

        public boolean isAlreadyRetried() {
            return retriedByLogId != null;
        }
    }

    /** One open or resolved actionable issue from {@code dbo.integration_attention_items}. */
    public record AttentionItem(
            long id,
            long connectionId,
            String serviceKey,
            String serviceName,
            String logoKey,
            String issueKey,
            String severity,
            String title,
            String detail,
            int itemCount,
            String actionHref,
            Instant resolvedAt,
            Instant createdAt) {

        public boolean isCritical() {
            return "critical".equalsIgnoreCase(severity);
        }

        public String severityLabel() {
            return isCritical() ? "Critical" : "Needs attention";
        }
    }

    /** Result of running a live or simulator connection check. */
    public record HealthCheckOutcome(
            String serviceKey,
            boolean ok,
            int latencyMs,
            String summary,
            Map<String, String> postureFacts,
            Instant checkedAt) {

        public HealthCheckOutcome {
            postureFacts = postureFacts == null ? Map.of() : Map.copyOf(postureFacts);
        }
    }

    /** Result of triggering a manual sync or retrying a failed batch. */
    public record SyncRunOutcome(
            long logId,
            String correlationId,
            String status,
            int recordCount,
            int durationMs,
            String summary) {}

    /** Summary row for registered district OAuth 2.0 applications shown on the Webhooks &amp; Feeds pivot. */
    public record OAuthClientSummary(
            long id,
            String clientId,
            String name,
            String logoKey,
            String publisherName,
            String redirectHost,
            List<String> scopes,
            boolean active) {

        public OAuthClientSummary {
            scopes = scopes == null ? List.of() : List.copyOf(scopes);
        }
    }

    /** Summary row for outbound webhooks shown on the Webhooks &amp; Feeds pivot (secret never exposed). */
    public record WebhookEndpointSummary(
            long id,
            String name,
            String targetHost,
            List<String> events,
            boolean active,
            int consecutiveFailures) {

        public WebhookEndpointSummary {
            events = events == null ? List.of() : List.copyOf(events);
        }
    }
}
