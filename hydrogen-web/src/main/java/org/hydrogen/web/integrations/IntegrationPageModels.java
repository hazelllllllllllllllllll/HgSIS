package org.hydrogen.web.integrations;

import java.util.List;
import java.util.Map;
import org.hydrogen.domain.integrations.IntegrationModels.AttentionItem;
import org.hydrogen.domain.integrations.IntegrationModels.DataFlowSpec;
import org.hydrogen.domain.integrations.IntegrationModels.MappingRuleSpec;
import org.hydrogen.domain.integrations.IntegrationModels.OAuthClientSummary;
import org.hydrogen.domain.integrations.IntegrationModels.WebhookEndpointSummary;

/**
 * Strongly typed view models for the Central Integration Hub ({@code hub.jte}), standardized
 * 5-pivot Service Integration pages ({@code service.jte}), and Unconfigured Service Onboarding
 * ({@code setup.jte}). Never contains plaintext secrets or raw ciphertext.
 */
public final class IntegrationPageModels {

    private IntegrationPageModels() {}

    public record MetricPair(String label, String value) {}

    public record ServiceCardView(
            String serviceKey,
            String displayName,
            String vendorName,
            String categoryCode,
            String categoryLabel,
            String directionLabel,
            String summary,
            String spiModuleName,
            String logoKey,
            String brandClass,
            String statusCode,
            String statusLabel,
            String statusChipClass,
            boolean configured,
            boolean needsAttention,
            boolean available,
            String searchIndex,
            List<MetricPair> metrics) {

        public boolean isAvailable() {
            return available;
        }
    }

    public record HubPageModel(
            String districtName,
            boolean privacyBlurred,
            String currentPath,
            String activeTab,
            String query,
            String categoryFilter,
            String statusFilter,
            boolean hasActiveFilters,
            boolean canManage,
            boolean canSyncRun,
            boolean canWebhooks,
            boolean canOAuthApps,
            int totalCount,
            int connectedCount,
            int attentionCount,
            int availableCount,
            String syncedLast24hLabel,
            String notice,
            String noticeLevel,
            List<AttentionItem> attentionItems,
            List<ServiceCardView> connectedCards,
            List<ServiceCardView> availableCards,
            List<ServiceCardView> filteredCards,
            List<WebhookEndpointSummary> webhookEndpoints,
            List<OAuthClientSummary> oauthClients) {}

    public record KpiFigureView(String label, String value, String modifierClass, String href) {}

    public record HealthCheckView(
            boolean ok,
            int latencyMs,
            String summary,
            Map<String, String> postureFacts,
            String checkedAtLabel) {}

    public record ConfigFormView(
            String endpointUrl,
            String transportMode,
            String syncCadence,
            boolean hasSecret,
            boolean inRotationGrace,
            String rotationGraceUntilLabel,
            boolean secretExpiringSoon,
            long daysUntilExpiry,
            boolean requiresPluginJar,
            boolean pluginJarInstalled,
            String pluginJarFileName,
            String awsRegion,
            String dailyTokenCap,
            String monthlyBudgetCents,
            String perUserHourlyCap,
            boolean haikuWhyEnabled) {}

    public record SchoolScopeView(
            long schoolId,
            String schoolName,
            String externalCode,
            boolean enabled,
            int linkedRecordCount,
            String lastActivityLabel) {}

    public record ActivityLogView(
            long id,
            String timeLabel,
            String correlationId,
            String operationType,
            String operationLabel,
            String statusCode,
            String statusLabel,
            String statusChipClass,
            int recordCount,
            String durationLabel,
            String detailSummary,
            boolean containsMaskedPii,
            boolean retryable,
            boolean alreadyRetried) {}

    public record ServicePageModel(
            String districtName,
            boolean privacyBlurred,
            String currentPath,
            String activePivot,
            ServiceBannerModel banner,
            boolean canManage,
            boolean canCredentials,
            boolean canSyncRun,
            String notice,
            String noticeLevel,
            String error,
            HealthCheckView healthCheck,
            List<KpiFigureView> kpis,
            List<DataFlowSpec> dataFlows,
            MappingRuleSpec mappingRule,
            Map<String, String> postureFacts,
            List<AttentionItem> attentionItems,
            int pendingRetryableCount,
            List<ActivityLogView> recentLogs,
            ConfigFormView config,
            List<SchoolScopeView> schools,
            int enabledSchoolCount,
            List<ActivityLogView> logs,
            String logStatusFilter,
            String logOperationFilter,
            String logFromDate,
            String logToDate,
            List<String> sharedData,
            List<String> withheldData,
            List<String> grantedScopes,
            boolean requiresPluginJar,
            boolean pluginJarInstalled,
            String pluginJarFileName,
            boolean showBedrockMeter,
            long bedrockSpentCents,
            long bedrockBudgetCents,
            String bedrockMeterLabel) {}

    public record SetupPageModel(
            String districtName,
            boolean privacyBlurred,
            String currentPath,
            ServiceBannerModel banner,
            boolean canManage,
            boolean canCredentials,
            boolean requiresPluginJar,
            boolean pluginJarInstalled,
            String pluginJarFileName,
            String spiModuleName,
            List<SchoolScopeView> schools,
            List<String> sharedData,
            List<String> withheldData,
            String error) {}
}
