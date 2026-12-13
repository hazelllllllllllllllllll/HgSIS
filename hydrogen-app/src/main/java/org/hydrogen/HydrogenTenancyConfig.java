package org.hydrogen;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.role.HydrogenRoleProperties;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.MultiTenantRegistry;
import org.hydrogen.db.tenancy.SingleTenantRegistry;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.web.setup.SetupTokenService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * The district registry and the ops database of a production process, chosen by
 * {@code hydrogen.tenancy.mode}. {@link ConformanceConfig} does the same job for the conformance profile,
 * so this configuration steps aside there.
 *
 * <p>A process with no mode, or one this does not know, refuses to start and says which properties to
 * set: starting anyway would mean answering requests with no idea which district they belong to. The one
 * exception is first-run setup ({@code hydrogen.setup.enabled=true} and no mode at all), which starts
 * with no districts and no database so that the {@code /setup} wizard can be reached.
 *
 * <p>The multi-mode control and ops pools are not exposed as {@code DataSource} beans. With one in the
 * context, Spring Boot's JDBC auto-configuration would start treating it as the application's default
 * database. They are owned by {@link TenancyWiring}, which closes them when the context does.
 */
@Configuration(proxyBeanMethods = false)
@Profile("!conformance")
@EnableConfigurationProperties(HydrogenTenancyProperties.class)
class HydrogenTenancyConfig {

    private static final Logger log = LoggerFactory.getLogger(HydrogenTenancyConfig.class);
    private static final Pattern INTEGRATED_SECURITY =
            Pattern.compile("(?i)(?:^|;)\\s*integratedSecurity\\s*=\\s*true\\s*(?:;|$)");
    private static final int DEFAULT_CONTROL_POOL_SIZE = 2;
    private static final int DEFAULT_OPS_POOL_SIZE = 10;

    @Bean(destroyMethod = "close")
    TenancyWiring tenancyWiring(
            HydrogenTenancyProperties properties,
            TenantPoolManager pools,
            ObjectProvider<HydrogenRoleProperties> roleProperties,
            @Value("${hydrogen.setup.enabled:false}") boolean setupEnabled,
            @Value("${hydrogen.setup.token-file:}") String setupTokenFile) {
        String mode = properties.mode() == null ? "" : properties.mode().trim();
        return switch (mode) {
            case "single" -> single(properties.single(), pools);
            case "multi" -> multi(properties.multi());
            case "" -> {
                if (!setupEnabled) {
                    throw new IllegalStateException(notConfigured(mode));
                }
                if (SetupTokenService.isLocked(setupTokenFile)) {
                    throw new IllegalStateException(
                            "First-run setup is already completed and locked (setup.lock exists beside "
                                    + SetupTokenService.resolveTokenFile(setupTokenFile)
                                    + "), so Hydrogen will not start without a tenancy mode. "
                                    + notConfigured(mode));
                }
                HydrogenRoleProperties roles = roleProperties.getIfAvailable();
                if (roles != null && !roles.isEnabled(HydrogenRole.WEB)) {
                    log.warn("Starting in first-run setup mode without the WEB role enabled; /setup will not be served on this node.");
                }
                yield firstRunSetup();
            }
            default -> throw new IllegalStateException(notConfigured(mode));
        };
    }

    @Bean
    TenantRegistry tenantRegistry(TenancyWiring wiring) {
        return wiring.registry();
    }

    @Bean
    OpsDataSourceProvider opsDataSourceProvider(TenancyWiring wiring) {
        return wiring.ops();
    }

    /** The registry and ops provider chosen for this process, and the pools that must be closed with it. */
    static final class TenancyWiring implements AutoCloseable {

        private final TenantRegistry registry;
        private final OpsDataSourceProvider ops;
        private final HikariDataSource controlPool;
        private final HikariDataSource opsPool;

        TenancyWiring(
                TenantRegistry registry,
                OpsDataSourceProvider ops,
                HikariDataSource controlPool,
                HikariDataSource opsPool) {
            this.registry = registry;
            this.ops = ops;
            this.controlPool = controlPool;
            this.opsPool = opsPool;
        }

        TenantRegistry registry() {
            return registry;
        }

        OpsDataSourceProvider ops() {
            return ops;
        }

        /** The multi-mode control database pool, or null in single mode. */
        HikariDataSource controlPool() {
            return controlPool;
        }

        @Override
        public void close() {
            for (HikariDataSource pool : new HikariDataSource[] {controlPool, opsPool}) {
                if (pool != null) {
                    pool.close();
                }
            }
        }
    }

    /**
     * A fresh install with {@code hydrogen.setup.enabled=true} and no mode yet: no districts, so every
     * request but the {@code /setup} wizard answers 404, and no database, so anything that reaches for one
     * is told to finish setup. The wizard prints the {@code hydrogen.tenancy.*} lines to add.
     */
    private static TenancyWiring firstRunSetup() {
        TenantRegistry none = new TenantRegistry() {
            @Override
            public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                return Optional.empty();
            }

            @Override
            public Optional<TenantDescriptor> findBySlug(String slug) {
                return Optional.empty();
            }

            @Override
            public List<TenantDescriptor> listActive() {
                return List.of();
            }
        };
        return new TenancyWiring(
                none,
                OpsDataSourceProvider.unavailable("Hydrogen is in first-run setup: no database is configured yet. "
                        + "Finish /setup, put the hydrogen.tenancy.mode lines it prints into application.yml, "
                        + "and restart the service."),
                null,
                null);
    }

    private static TenancyWiring single(HydrogenTenancyProperties.Single single, TenantPoolManager pools) {
        List<String> missing = new ArrayList<>();
        if (single == null) {
            single = new HydrogenTenancyProperties.Single(null, null, null, null, null, null, null, false);
        }
        require(missing, "hydrogen.tenancy.single.slug", single.slug());
        require(missing, "hydrogen.tenancy.single.jdbc-url", single.jdbcUrl());
        boolean integratedAuth = usesIntegratedSecurity(single.jdbcUrl());
        if (!integratedAuth) {
            require(missing, "hydrogen.tenancy.single.username", single.username());
            require(missing, "hydrogen.tenancy.single.password", single.password());
        }
        boolean noHosts = single.hostnames() == null || single.hostnames().stream().allMatch(HydrogenTenancyConfig::blank);
        if (noHosts && !single.allowAnyHost()) {
            missing.add("hydrogen.tenancy.single.hostnames (the host names this district answers to), or "
                    + "hydrogen.tenancy.single.allow-any-host=true to accept any Host header");
        }
        failIfAny("single", missing);

        Set<String> hostnames = single.hostnames() == null ? Set.of() : single.hostnames();
        TenantDescriptor tenant = new TenantDescriptor(
                single.slug().trim(),
                blank(single.displayName()) ? single.slug().trim() : single.displayName().trim(),
                hostnames,
                single.jdbcUrl().trim(),
                blank(single.replicaJdbcUrl()) ? null : single.replicaJdbcUrl().trim(),
                blank(single.username()) ? null : single.username(),
                blank(single.password()) ? null : single.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        return new TenancyWiring(
                new SingleTenantRegistry(tenant, single.allowAnyHost()),
                OpsDataSourceProvider.single(pools, tenant),
                null,
                null);
    }

    private static TenancyWiring multi(HydrogenTenancyProperties.Multi multi) {
        List<String> missing = new ArrayList<>();
        HydrogenTenancyProperties.Database control = multi == null ? null : multi.control();
        HydrogenTenancyProperties.Database ops = multi == null ? null : multi.ops();
        requireDatabase(missing, "hydrogen.tenancy.multi.control", control);
        requireDatabase(missing, "hydrogen.tenancy.multi.ops", ops);
        failIfAny("multi", missing);

        HikariDataSource controlPool = lazyPool("hydrogen-control", control, DEFAULT_CONTROL_POOL_SIZE);
        HikariDataSource opsPool = null;
        try {
            opsPool = lazyPool("hydrogen-ops", ops, DEFAULT_OPS_POOL_SIZE);
            return new TenancyWiring(
                    new MultiTenantRegistry(controlPool, multi.registryCacheTtl()),
                    OpsDataSourceProvider.multi(opsPool),
                    controlPool,
                    opsPool);
        } catch (RuntimeException e) {
            controlPool.close();
            if (opsPool != null) {
                opsPool.close();
            }
            throw e;
        }
    }

    /** A pool that does not connect until first use, so a database that is down cannot stop the process booting. */
    private static HikariDataSource lazyPool(String name, HydrogenTenancyProperties.Database database, int defaultSize) {
        HikariConfig config = new HikariConfig();
        config.setPoolName(name);
        config.setJdbcUrl(database.jdbcUrl().trim());
        if (!blank(database.username())) {
            config.setUsername(database.username());
        }
        if (!blank(database.password())) {
            config.setPassword(database.password());
        }
        config.setMaximumPoolSize(database.maxPoolSize() == null ? defaultSize : database.maxPoolSize());
        config.setMinimumIdle(0);
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }

    private static void requireDatabase(List<String> missing, String prefix, HydrogenTenancyProperties.Database database) {
        String jdbcUrl = database == null ? null : database.jdbcUrl();
        require(missing, prefix + ".jdbc-url", jdbcUrl);
        if (!usesIntegratedSecurity(jdbcUrl)) {
            require(missing, prefix + ".username", database == null ? null : database.username());
            require(missing, prefix + ".password", database == null ? null : database.password());
        }
    }

    private static boolean usesIntegratedSecurity(String jdbcUrl) {
        return jdbcUrl != null && INTEGRATED_SECURITY.matcher(jdbcUrl).find();
    }

    private static void require(List<String> missing, String property, String value) {
        if (blank(value)) {
            missing.add(property);
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static void failIfAny(String mode, List<String> missing) {
        if (!missing.isEmpty()) {
            throw new IllegalStateException("hydrogen.tenancy.mode=" + mode + " needs these properties, which are "
                    + "missing or blank: " + String.join(", ", missing) + ".");
        }
    }

    private static String notConfigured(String mode) {
        String found = mode.isEmpty() ? "is not set" : "is '" + mode + "', which is not a mode";
        return "hydrogen.tenancy.mode " + found + ". Set it to 'single' (one district) and also set "
                + "hydrogen.tenancy.single.slug, hydrogen.tenancy.single.hostnames, hydrogen.tenancy.single.jdbc-url, "
                + "hydrogen.tenancy.single.username and hydrogen.tenancy.single.password; or to 'multi' (many "
                + "districts) and also set hydrogen.tenancy.multi.control.jdbc-url, "
                + "hydrogen.tenancy.multi.control.username, hydrogen.tenancy.multi.control.password, "
                + "hydrogen.tenancy.multi.ops.jdbc-url, hydrogen.tenancy.multi.ops.username and "
                + "hydrogen.tenancy.multi.ops.password. Environment variables work too, for example "
                + "HYDROGEN_TENANCY_MODE=single. Only the conformance profile, and first-run setup "
                + "(hydrogen.setup.enabled=true), start without a mode.";
    }
}
