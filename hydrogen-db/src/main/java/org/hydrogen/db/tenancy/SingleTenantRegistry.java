package org.hydrogen.db.tenancy;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.hydrogen.core.tenant.TenantDescriptor;

/**
 * Registry for {@code single} mode: one district taken from configuration, and no control database.
 *
 * <p>Requires at least one configured hostname by default so a missing host configuration never
 * silently disables the unknown-host 404 guard. Pass {@code allowAnyHost = true} explicitly if a
 * single-district install intentionally accepts any Host header.
 */
public final class SingleTenantRegistry implements TenantRegistry {

    private final TenantDescriptor tenant;
    private final Set<String> normalizedHostnames;
    private final boolean allowAnyHost;

    public SingleTenantRegistry(TenantDescriptor tenant) {
        this(tenant, false);
    }

    public SingleTenantRegistry(TenantDescriptor tenant, boolean allowAnyHost) {
        this.tenant = Objects.requireNonNull(tenant, "tenant");
        this.allowAnyHost = allowAnyHost;
        this.normalizedHostnames = tenant.hostnames().stream()
                .map(h -> h.trim().toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
        if (!allowAnyHost && normalizedHostnames.isEmpty()) {
            throw new IllegalArgumentException(
                    "Single-district mode requires at least one configured hostname (or explicit allowAnyHost=true)");
        }
    }

    @Override
    public Optional<TenantDescriptor> findByHost(String normalizedHost) {
        if (normalizedHost == null || !tenant.isActive()) {
            return Optional.empty();
        }
        boolean matches = allowAnyHost
                || normalizedHostnames.contains(normalizedHost.trim().toLowerCase(Locale.ROOT));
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
