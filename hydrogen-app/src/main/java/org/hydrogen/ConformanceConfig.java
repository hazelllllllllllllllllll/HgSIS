package org.hydrogen;

import java.time.Duration;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.MultiTenantRegistry;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/**
 * Wiring for {@code --spring.profiles.active=conformance}: a SQL Server that {@link DevSeedRunner} fills
 * with two districts, so the Playwright suite can exercise the real application from outside.
 *
 * <p>The server comes from the environment: {@code HYDROGEN_SQL_URL} (a JDBC URL naming no database;
 * defaults to {@code localhost:1433}), {@code HYDROGEN_SQL_USER} (default {@code sa}) and
 * {@code HYDROGEN_SQL_PASSWORD} (required).
 *
 * <p>The control and ops pools stay inside {@link DevSeedRunner} rather than becoming {@code DataSource}
 * beans: with one lying around, Spring Boot's JDBC auto-configuration would start choosing a "default"
 * database for the application.
 */
@Configuration(proxyBeanMethods = false)
@Profile("conformance")
class ConformanceConfig {

    private static final String DEFAULT_URL = "jdbc:sqlserver://localhost:1433;encrypt=true;trustServerCertificate=true";

    @Bean(destroyMethod = "close")
    DevSeedRunner devSeedRunner(Environment environment) {
        String configuredTenancyMode = environment.getProperty("hydrogen.tenancy.mode");
        if (configuredTenancyMode != null && !configuredTenancyMode.isBlank()) {
            throw new IllegalStateException(
                    "Refusing to boot: the conformance profile must never be combined with production "
                            + "hydrogen.tenancy.mode=" + configuredTenancyMode);
        }
        String password = environment.getProperty("HYDROGEN_SQL_PASSWORD");
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("The conformance profile needs HYDROGEN_SQL_PASSWORD (and usually "
                    + "HYDROGEN_SQL_URL and HYDROGEN_SQL_USER) to reach a SQL Server");
        }
        String seedCountRaw = environment.getProperty("hydrogen.conformance.seed-count",
                environment.getProperty("HYDROGEN_CONFORMANCE_SEED_COUNT", "0"));
        int seedCount = Integer.parseInt(seedCountRaw.trim());
        String dbPrefix = environment.getProperty("hydrogen.conformance.db-prefix",
                environment.getProperty("HYDROGEN_CONFORMANCE_DB_PREFIX", ""));
        boolean richShowcase = Boolean.parseBoolean(environment.getProperty("hydrogen.conformance.rich-showcase",
                environment.getProperty("HYDROGEN_CONFORMANCE_RICH_SHOWCASE", "false")).trim());
        DevSeedRunner runner = new DevSeedRunner(
                environment.getProperty("HYDROGEN_SQL_URL", DEFAULT_URL),
                environment.getProperty("HYDROGEN_SQL_USER", "sa"),
                password,
                seedCount,
                dbPrefix,
                richShowcase);
        runner.seed();
        return runner;
    }

    @Bean
    ConformanceOtpStore conformanceOtpStore() {
        return new ConformanceOtpStore();
    }

    @Bean
    TenantRegistry tenantRegistry(DevSeedRunner seeded) {
        return new MultiTenantRegistry(seeded.controlPool(), Duration.ofSeconds(30));
    }

    @Bean
    OpsDataSourceProvider opsDataSourceProvider(DevSeedRunner seeded) {
        return OpsDataSourceProvider.multi(seeded.opsPool());
    }
}
