package org.hydrogen.domain.integrations;

/**
 * Named built-in or plugin {@link IntegrationSyncService.SyncProvider} wired automatically by
 * {@link IntegrationDomainConfig} into {@link IntegrationSyncService} under its normalized
 * {@link #serviceKey()}.
 */
public interface NamedIntegrationSyncProvider extends IntegrationSyncService.SyncProvider {

    /** Stable lowercase service slug matching {@code IntegrationDescriptor.serviceKey()}. */
    String serviceKey();
}
