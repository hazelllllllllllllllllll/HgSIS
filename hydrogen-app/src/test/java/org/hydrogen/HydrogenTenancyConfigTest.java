package org.hydrogen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.MultiTenantRegistry;
import org.hydrogen.db.tenancy.SingleTenantRegistry;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.web.security.HydrogenSecurityConfig;
import org.hydrogen.web.security.HydrogenSessionConfig;
import org.hydrogen.web.smoke.SmokeStudentController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.stereotype.Controller;

/**
 * Production tenancy wiring. No SQL Server is needed: pools are created without connecting.
 */
class HydrogenTenancyConfigTest {

    private static final String[] SINGLE = {
        "hydrogen.tenancy.mode=single",
        "hydrogen.tenancy.single.slug=lincoln",
        "hydrogen.tenancy.single.display-name=Lincoln Public Schools",
        "hydrogen.tenancy.single.hostnames=sis.lincoln.example,SIS2.lincoln.example",
        "hydrogen.tenancy.single.jdbc-url=jdbc:sqlserver://db.internal:1433;databaseName=lincoln;encrypt=true",
        "hydrogen.tenancy.single.username=hydrogen_runtime",
        "hydrogen.tenancy.single.password=secret",
    };

    private static final String[] MULTI = {
        "hydrogen.tenancy.mode=multi",
        "hydrogen.tenancy.multi.control.jdbc-url=jdbc:sqlserver://db.internal:1433;databaseName=hydrogen_control;encrypt=true",
        "hydrogen.tenancy.multi.control.username=control_user",
        "hydrogen.tenancy.multi.control.password=control-secret",
        "hydrogen.tenancy.multi.ops.jdbc-url=jdbc:sqlserver://db.internal:1433;databaseName=hydrogen_ops;encrypt=true",
        "hydrogen.tenancy.multi.ops.username=ops_user",
        "hydrogen.tenancy.multi.ops.password=ops-secret",
        "hydrogen.tenancy.multi.registry-cache-ttl=45s",
    };

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PoolsConfig.class, HydrogenTenancyConfig.class);

    @Configuration(proxyBeanMethods = false)
    static class PoolsConfig {
        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            return new TenantPoolManager(8, 4);
        }
    }

    @Test
    void singleModeBootsASingleTenantRegistryAndTheDistrictsOwnOpsPool() {
        runner.withPropertyValues(SINGLE).run(context -> {
            assertThat(context).hasNotFailed();
            TenantRegistry registry = context.getBean(TenantRegistry.class);
            assertThat(registry).isInstanceOf(SingleTenantRegistry.class);
            assertThat(registry.findByHost("sis.lincoln.example")).isPresent();
            assertThat(registry.findByHost("sis2.lincoln.example")).isPresent();
            assertThat(registry.findByHost("evil.example")).isEmpty();
            assertThat(registry.findBySlug("lincoln")).hasValueSatisfying(t -> {
                assertThat(t.displayName()).isEqualTo("Lincoln Public Schools");
                assertThat(t.username()).isEqualTo("hydrogen_runtime");
                assertThat(t.hasReplica()).isFalse();
            });
            // The ops pool is the district's own pool from TenantPoolManager.
            TenantPoolManager pools = context.getBean(TenantPoolManager.class);
            OpsDataSourceProvider ops = context.getBean(OpsDataSourceProvider.class);
            assertThat(ops.opsDataSource())
                    .isSameAs(pools.primaryFor(registry.findBySlug("lincoln").orElseThrow()));
        });
    }

    @Test
    void singleModeCanBeToldToAcceptAnyHostAndCanHaveAReplica() {
        runner.withPropertyValues(SINGLE)
                .withPropertyValues(
                        "hydrogen.tenancy.single.hostnames=",
                        "hydrogen.tenancy.single.allow-any-host=true",
                        "hydrogen.tenancy.single.replica-jdbc-url=jdbc:sqlserver://replica:1433;databaseName=lincoln")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    TenantRegistry registry = context.getBean(TenantRegistry.class);
                    assertThat(registry.findByHost("anything.example")).isPresent();
                    assertThat(registry.findBySlug("lincoln").orElseThrow().hasReplica()).isTrue();
                });
    }

    @Test
    void singleModeWithoutHostnamesAndWithoutAllowAnyHostFailsFast() {
        runner.withPropertyValues(SINGLE).withPropertyValues("hydrogen.tenancy.single.hostnames=").run(context -> {
            assertThat(context).hasFailed();
            assertThat(rootMessages(context.getStartupFailure()))
                    .contains("hydrogen.tenancy.single.hostnames")
                    .contains("allow-any-host");
        });
    }

    @Test
    void singleModeMissingARequiredPropertyNamesIt() {
        runner.withPropertyValues(SINGLE).withPropertyValues("hydrogen.tenancy.single.jdbc-url=").run(context -> {
            assertThat(context).hasFailed();
            assertThat(rootMessages(context.getStartupFailure())).contains("hydrogen.tenancy.single.jdbc-url");
        });
    }

    @Test
    void singleModeWithIntegratedSecurityAllowsBlankUsernameAndPassword() {
        runner.withPropertyValues(
                        "hydrogen.tenancy.mode=single",
                        "hydrogen.tenancy.single.slug=lincoln",
                        "hydrogen.tenancy.single.hostnames=sis.lincoln.example",
                        "hydrogen.tenancy.single.jdbc-url=jdbc:sqlserver://db.internal:1433;databaseName=lincoln;encrypt=true;integratedSecurity=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    TenantRegistry registry = context.getBean(TenantRegistry.class);
                    assertThat(registry.findBySlug("lincoln")).hasValueSatisfying(t -> {
                        assertThat(t.username()).isNull();
                        assertThat(t.password()).isNull();
                    });
                });
    }

    @Test
    void multiModeBootsAMultiTenantRegistryAndADedicatedOpsPool() {
        runner.withPropertyValues(MULTI).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(TenantRegistry.class)).isInstanceOf(MultiTenantRegistry.class);
            OpsDataSourceProvider ops = context.getBean(OpsDataSourceProvider.class);
            assertThat(ops.opsDataSource()).isInstanceOf(HikariDataSource.class);
            HikariDataSource opsPool = (HikariDataSource) ops.opsDataSource();
            assertThat(opsPool.getJdbcUrl()).contains("hydrogen_ops");
            assertThat(opsPool.getUsername()).isEqualTo("ops_user");
            assertThat(opsPool.isClosed()).isFalse();
        });
    }

    @Test
    void multiModeClosesItsControlAndOpsPoolsOnShutdown() {
        HikariDataSource[] opened = new HikariDataSource[2];
        runner.withPropertyValues(MULTI).run(context -> {
            opened[0] = (HikariDataSource) context.getBean(OpsDataSourceProvider.class).opsDataSource();
            opened[1] = context.getBean(HydrogenTenancyConfig.TenancyWiring.class).controlPool();
            assertThat(opened[0].isClosed()).isFalse();
            assertThat(opened[1].isClosed()).isFalse();
            assertThat(opened[1].getJdbcUrl()).contains("hydrogen_control");
        });
        assertThat(opened[0].isClosed()).as("ops pool closed with the context").isTrue();
        assertThat(opened[1].isClosed()).as("control pool closed with the context").isTrue();
    }

    @Test
    void multiModeMissingTheOpsDatabaseNamesTheProperty() {
        runner.withPropertyValues(MULTI).withPropertyValues("hydrogen.tenancy.multi.ops.jdbc-url=").run(context -> {
            assertThat(context).hasFailed();
            assertThat(rootMessages(context.getStartupFailure())).contains("hydrogen.tenancy.multi.ops.jdbc-url");
        });
    }

    @Test
    void anAbsentModeFailsFastAndSaysWhatToSet() {
        runner.run(context -> {
            assertThat(context).hasFailed();
            assertThat(rootMessages(context.getStartupFailure()))
                    .contains("hydrogen.tenancy.mode")
                    .contains("single")
                    .contains("multi")
                    .contains("hydrogen.tenancy.single.jdbc-url")
                    .contains("hydrogen.tenancy.multi.control.jdbc-url");
        });
    }

    @Test
    void firstRunSetupWithoutAModeBootsWithNoDistrictsAndNoDatabase(@TempDir Path tempDir) {
        // A fresh .msi install: the bootstrap application.yml turns /setup on and names no database yet.
        Path tokenFile = tempDir.resolve("setup-token.txt");
        runner.withPropertyValues("hydrogen.setup.enabled=true", "hydrogen.setup.token-file=" + tokenFile).run(context -> {
            assertThat(context).hasNotFailed();
            TenantRegistry registry = context.getBean(TenantRegistry.class);
            assertThat(registry.listActive()).isEmpty();
            assertThat(registry.findByHost("sis.lincoln.example")).isEmpty();
            assertThat(registry.findBySlug("lincoln")).isEmpty();
            OpsDataSourceProvider ops = context.getBean(OpsDataSourceProvider.class);
            assertThatThrownBy(() -> ops.opsDataSource().getConnection())
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("first-run setup")
                    .hasMessageContaining("hydrogen.tenancy.mode");
        });
    }

    @Test
    void lockedSetupWithBlankModeFailsFast(@TempDir Path tempDir) throws Exception {
        // Once setup.lock exists, a node with hydrogen.setup.enabled=true left in application.yml
        // MUST fail fast if hydrogen.tenancy.mode goes missing — never silently boot with 0 districts.
        Path tokenFile = tempDir.resolve("setup-token.txt");
        Files.createFile(tempDir.resolve("setup.lock"));
        runner.withPropertyValues("hydrogen.setup.enabled=true", "hydrogen.setup.token-file=" + tokenFile).run(context -> {
            assertThat(context).hasFailed();
            assertThat(rootMessages(context.getStartupFailure()))
                    .contains("setup.lock")
                    .contains("hydrogen.tenancy.mode");
        });
    }

    @Test
    void firstRunSetupDoesNotHideAnUnknownMode() {
        runner.withPropertyValues("hydrogen.setup.enabled=true", "hydrogen.tenancy.mode=cluster").run(context -> {
            assertThat(context).hasFailed();
            assertThat(rootMessages(context.getStartupFailure())).contains("cluster");
        });
    }

    @Test
    void firstRunSetupWithAModeStillUsesThatMode() {
        runner.withPropertyValues(SINGLE).withPropertyValues("hydrogen.setup.enabled=true").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(TenantRegistry.class)).isInstanceOf(SingleTenantRegistry.class);
        });
    }

    @Test
    void anUnknownModeFailsFastAndSaysWhatToSet() {
        runner.withPropertyValues("hydrogen.tenancy.mode=cluster").run(context -> {
            assertThat(context).hasFailed();
            assertThat(rootMessages(context.getStartupFailure())).contains("cluster").contains("single").contains("multi");
        });
    }

    @Test
    void theConformanceProfileLeavesTenancyToConformanceConfig() {
        runner.withPropertyValues("spring.profiles.active=conformance").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(TenantRegistry.class);
            assertThat(context).doesNotHaveBean(OpsDataSourceProvider.class);
        });
    }

    @Test
    void theProductionTenancyConfigIsRestrictedToNonConformanceProfiles() {
        Profile profile = HydrogenTenancyConfig.class.getAnnotation(Profile.class);
        assertThat(profile).isNotNull();
        assertThat(profile.value()).containsExactly("!conformance");
    }

    @Test
    void workerOnlyRoleStartsWithoutWebSecurityOrAuthSecretKey() {
        new ApplicationContextRunner()
                .withUserConfiguration(PoolsConfig.class, HydrogenTenancyConfig.class,
                        HydrogenSecurityConfig.class, HydrogenSessionConfig.class)
                .withPropertyValues(SINGLE)
                .withPropertyValues("hydrogen.roles=worker")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(HydrogenSecurityConfig.class);
                    assertThat(context).doesNotHaveBean(HydrogenSessionConfig.class);
                });
    }

    @Test
    void theSmokeStudentControllerIsAbsentOutsideTheConformanceProfile() {
        assertThat(scanControllers("production")).doesNotContain(SmokeStudentController.class.getName());
        assertThat(scanControllers("conformance")).contains(SmokeStudentController.class.getName());
        Profile profile = SmokeStudentController.class.getAnnotation(Profile.class);
        assertThat(profile).isNotNull();
        assertThat(profile.value()).containsExactly("conformance");
    }

    private static List<String> scanControllers(String activeProfile) {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        StandardEnvironment environment = new StandardEnvironment();
        environment.setActiveProfiles(activeProfile);
        scanner.setEnvironment(environment);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Controller.class));
        return scanner.findCandidateComponents("org.hydrogen").stream()
                .map(bd -> bd.getBeanClassName())
                .toList();
    }

    private static String rootMessages(Throwable failure) {
        StringBuilder all = new StringBuilder();
        for (Throwable t = failure; t != null; t = t.getCause()) {
            all.append(t.getMessage()).append('\n');
        }
        return all.toString();
    }
}
