package org.hydrogen.db.tenancy;

import java.util.List;
import java.util.Optional;
import org.hydrogen.core.tenant.TenantDescriptor;

/**
 * Looks up districts. Only active districts are ever returned: a suspended district is
 * indistinguishable from one that does not exist.
 */
public interface TenantRegistry {

    /** @param normalizedHost the request host, lowercased and without a port */
    Optional<TenantDescriptor> findByHost(String normalizedHost);

    Optional<TenantDescriptor> findBySlug(String slug);

    /** Active districts, ordered by slug. */
    List<TenantDescriptor> listActive();
}
