package org.hydrogen.domain.dataworkspace;

import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the Data Workspace domain services (access checks, schema catalog, saved queries, validated
 * {@code sis_query} execution, and formula-safe CSV export).
 */
@Configuration(proxyBeanMethods = false)
public class DataWorkspaceDomainConfig {

    @Bean
    public DataWorkspaceAccessService dataWorkspaceAccessService() {
        return new DataWorkspaceAccessService();
    }

    @Bean
    public SchemaCatalogService schemaCatalogService() {
        return new SchemaCatalogService();
    }

    @Bean
    public SavedQueryService savedQueryService() {
        return new SavedQueryService();
    }

    @Bean
    public DataWorkspaceCsvExporter dataWorkspaceCsvExporter() {
        return new DataWorkspaceCsvExporter();
    }

    @Bean
    public DataWorkspaceService dataWorkspaceService(
            @Value("${hydrogen.data-workspace.query-timeout:10s}") Duration queryTimeout,
            @Value("${hydrogen.data-workspace.preview-row-cap:500}") int previewRowCap,
            @Value("${hydrogen.data-workspace.export-row-cap:5000}") int exportRowCap,
            @Value("${hydrogen.data-workspace.rate-limit.max-queries:60}") int rateLimitMaxQueries,
            @Value("${hydrogen.data-workspace.rate-limit.window:15m}") Duration rateLimitWindow) {
        DataWorkspaceSettings settings = new DataWorkspaceSettings(
                queryTimeout, previewRowCap, exportRowCap, rateLimitMaxQueries, rateLimitWindow);
        return new DataWorkspaceService(settings, Clock.systemUTC());
    }
}
