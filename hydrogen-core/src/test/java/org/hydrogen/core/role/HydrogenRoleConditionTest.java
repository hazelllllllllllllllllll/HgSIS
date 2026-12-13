package org.hydrogen.core.role;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

class HydrogenRoleConditionTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(SampleRoleBeans.class);

    @Test
    void allRolesActivatesWebAndWorker() {
        runner.withPropertyValues("hydrogen.roles=all").run(ctx -> {
            assertThat(ctx).hasBean("webBean").hasBean("workerBean");
        });
    }

    @Test
    void workerOnlySkipsWebBean() {
        runner.withPropertyValues("hydrogen.roles=worker").run(ctx -> {
            assertThat(ctx).doesNotHaveBean("webBean").hasBean("workerBean");
        });
    }

    @Test
    void invalidRoleNameFailsFast() {
        runner.withPropertyValues("hydrogen.roles=web,bogus").run(ctx ->
            assertThat(ctx).hasFailed()
        );
    }

    @Test
    void unsetPropertyDefaultsToAll() {
        runner.run(ctx -> {
            assertThat(ctx).hasBean("webBean").hasBean("workerBean");
        });
    }

    @Test
    void roleListIsCaseInsensitiveAndTolerantOfWhitespace() {
        runner.withPropertyValues("hydrogen.roles= WEB , Worker ").run(ctx -> {
            assertThat(ctx).hasBean("webBean").hasBean("workerBean");
        });
    }

    @Test
    void roleNotListedIsNotActivated() {
        runner.withPropertyValues("hydrogen.roles=web").run(ctx -> {
            assertThat(ctx).hasBean("webBean").doesNotHaveBean("workerBean");
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class SampleRoleBeans {

        @Bean
        @ConditionalOnHydrogenRole(HydrogenRole.WEB)
        String webBean() {
            return "web";
        }

        @Bean
        @ConditionalOnHydrogenRole(HydrogenRole.WORKER)
        String workerBean() {
            return "worker";
        }
    }
}
