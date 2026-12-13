package org.hydrogen.core.tenant;

import java.util.Objects;
import java.util.Set;

/**
 * Everything needed to reach one district's SQL Server database. Immutable.
 *
 * <p>{@code replicaJdbcUrl} is null when the district has no read replica. {@code sisQueryUsername} and
 * {@code sisQueryPassword} are the district's restricted reporting login and may be null until that
 * login is provisioned. {@link #toString()} leaves both passwords out, so a descriptor is safe to log.
 */
public record TenantDescriptor(
        String slug,
        String displayName,
        Set<String> hostnames,
        String jdbcUrl,
        String replicaJdbcUrl,
        String username,
        String password,
        String sisQueryUsername,
        String sisQueryPassword,
        String status) {

    public static final String STATUS_ACTIVE = "active";
    public static final String STATUS_SUSPENDED = "suspended";

    public TenantDescriptor {
        if (slug == null || slug.isBlank()) {
            throw new IllegalArgumentException("A tenant needs a non-blank slug");
        }
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalArgumentException("Tenant '" + slug + "' needs a non-blank jdbcUrl");
        }
        Objects.requireNonNull(status, "status");
        hostnames = hostnames == null ? Set.of() : Set.copyOf(hostnames);
    }

    public boolean isActive() {
        return STATUS_ACTIVE.equals(status);
    }

    public boolean hasReplica() {
        return replicaJdbcUrl != null && !replicaJdbcUrl.isBlank();
    }

    @Override
    public String toString() {
        return "TenantDescriptor[slug=" + slug + ", displayName=" + displayName + ", hostnames=" + hostnames
                + ", status=" + status + ", replica=" + hasReplica() + "]";
    }
}
