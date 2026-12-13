package org.hydrogen;

import java.time.Duration;
import java.util.Set;
import java.util.regex.Pattern;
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
            @DefaultValue("false") boolean allowAnyHost) {

        /** Everything but the password, and with any password inside a JDBC URL hidden too. */
        @Override
        public String toString() {
            return "Single[slug=" + slug + ", displayName=" + displayName + ", hostnames=" + hostnames
                    + ", jdbcUrl=" + redactUrl(jdbcUrl) + ", replicaJdbcUrl=" + redactUrl(replicaJdbcUrl)
                    + ", username=" + username + ", password=" + REDACTED + ", allowAnyHost=" + allowAnyHost + "]";
        }
    }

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
    public record Database(String jdbcUrl, String username, String password, Integer maxPoolSize) {

        /** Everything but the password, and with any password inside the JDBC URL hidden too. */
        @Override
        public String toString() {
            return "Database[jdbcUrl=" + redactUrl(jdbcUrl) + ", username=" + username + ", password=" + REDACTED
                    + ", maxPoolSize=" + maxPoolSize + "]";
        }
    }

    private static final String REDACTED = "****";
    private static final Pattern URL_SECRET = Pattern.compile("(?i)(password|pwd)\\s*=\\s*[^;]*");

    /** A JDBC URL that may carry {@code password=...} as a property; the value is replaced, the rest is kept. */
    private static String redactUrl(String jdbcUrl) {
        return jdbcUrl == null ? null : URL_SECRET.matcher(jdbcUrl).replaceAll("$1=" + REDACTED);
    }
}
