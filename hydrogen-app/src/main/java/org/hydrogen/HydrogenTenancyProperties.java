package org.hydrogen;

import java.time.Duration;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Where a production install finds its district database(s): {@code hydrogen.tenancy.*}.
 *
 * <p>{@code mode} is {@code single} (one district, no control database; {@link #single()} says where it
 * is) or {@code multi} (a control database listing the districts plus a separate ops database;
 * {@link #multi()} says where they are). Nothing is defaulted that could point a production process at the
 * wrong database, so an install that sets neither does not start.
 *
 * <p>Every part is nullable: a part the operator did not set arrives as {@code null} or blank, and
 * {@link HydrogenTenancyConfig} turns that into a message naming the property to set.
 *
 * @param mode {@code single} or {@code multi}
 */
@ConfigurationProperties("hydrogen.tenancy")
public record HydrogenTenancyProperties(String mode, Single single, Multi multi) {

    /**
     * The one district of a {@code single} install.
     *
     * @param slug lowercase DNS-label name of the district
     * @param displayName shown to people; the slug is used when blank
     * @param hostnames the host names the district answers to
     * @param jdbcUrl the district's primary database
     * @param replicaJdbcUrl an optional read replica
     * @param username the runtime login; it needs {@code db_datareader}, {@code db_datawriter} and
     *     {@code IMPERSONATE} on {@code sis_query}, not {@code db_owner}
     * @param allowAnyHost accept any Host header; off unless the operator turns it on, so that forgetting
     *     {@code hostnames} never disables the unknown-host 404
     */
    public record Single(
            String slug,
            String displayName,
            Set<String> hostnames,
            String jdbcUrl,
            String replicaJdbcUrl,
            String username,
            String password,
            @DefaultValue("false") boolean allowAnyHost) {}

    /**
     * The control and ops databases of a {@code multi} install.
     *
     * @param registryCacheTtl how long a loaded district list is trusted before it is reloaded
     */
    public record Multi(Database control, Database ops, @DefaultValue("30s") Duration registryCacheTtl) {}

    /**
     * One database and the login that opens it.
     *
     * @param maxPoolSize the most connections the pool may open
     */
    public record Database(String jdbcUrl, String username, String password, Integer maxPoolSize) {}
}
