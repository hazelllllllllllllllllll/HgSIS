package org.hydrogen.db.tenancy;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import org.hydrogen.core.tenant.TenantDescriptor;

/**
 * Registry for {@code single} mode: one district taken from configuration, and no control database.
 *
 * <p>If the district lists hostnames, only those hosts resolve to it. If it lists none, every host
 * does, which suits an install reached by whatever name the school gave the server.
 */
public final class SingleTenantRegistry implements TenantRegistry {

    private final TenantDescriptor tenant;

    public SingleTenantRegistry(TenantDescriptor tenant) {
        this.tenant = Objects.requireNonNull(tenant, "tenant");
    }

    @Override
    public Optional<TenantDescriptor> findByHost(String normalizedHost) {
        if (normalizedHost == null || !tenant.isActive()) {
            return Optional.empty();
        }
        boolean matches = tenant.hostnames().isEmpty()
                || tenant.hostnames().contains(normalizedHost.toLowerCase(Locale.ROOT));
        return matches ? Optional.of(tenant) : Optional.empty();
    }

    @Override
    public Optional<TenantDescriptor> findBySlug(String slug) {
        return tenant.isActive() && tenant.slug().equals(slug) ? Optional.of(tenant) : Optional.empty();
    }

    @Override
    public List<TenantDescriptor> listActive() {
        return tenant.isActive() ? List.of(tenant) : List.of();
    }
}
