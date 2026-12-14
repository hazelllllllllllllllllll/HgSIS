package org.hydrogen.hub.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;
import org.hydrogen.hub.ingest.CountyIngestSignatureVerifier;
import org.hydrogen.hub.ingest.CountySnapshotIngestService;
import org.hydrogen.hub.model.CountyAlert;
import org.hydrogen.hub.model.CountyDistrict;
import org.hydrogen.hub.model.CountyMetricPoint;
import org.hydrogen.hub.model.CountySnapshot;
import org.hydrogen.hub.repository.CountyIngestRepository;
import org.hydrogen.hub.repository.CountyMetricsRepository;
import org.hydrogen.hub.service.CountySummaryService;
import org.hydrogen.hub.suppression.SmallCellSuppressor;
import org.hydrogen.hub.web.CountyHubController;
import org.hydrogen.hub.web.CountySnapshotIngestController;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

class CountyHubRoleConditionTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(
                    StubRepositoryConfig.class,
                    CountyHubConfiguration.class,
                    CountyHubController.class,
                    CountySnapshotIngestService.class,
                    CountySnapshotIngestController.class);

    @Test
    void hubBeansLoadWhenHubRoleIsEnabled() {
        runner.withPropertyValues("hydrogen.roles=hub").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(SmallCellSuppressor.class);
            assertThat(context).hasSingleBean(CountySummaryService.class);
            assertThat(context).hasSingleBean(CountyHubController.class);
            assertThat(context).hasSingleBean(CountyIngestSignatureVerifier.class);
            assertThat(context).hasSingleBean(CountySnapshotIngestService.class);
            assertThat(context).hasSingleBean(CountySnapshotIngestController.class);
        });
    }

    @Test
    void hubBeansLoadWhenAllRolesAreEnabled() {
        runner.withPropertyValues("hydrogen.roles=all").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(CountyHubController.class);
            assertThat(context).hasSingleBean(CountySnapshotIngestController.class);
        });
    }

    @Test
    void hubBeansStayAbsentWhenRunningWebOrWorkerRolesOnly() {
        runner.withPropertyValues("hydrogen.roles=web,worker").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(SmallCellSuppressor.class);
            assertThat(context).doesNotHaveBean(CountySummaryService.class);
            assertThat(context).doesNotHaveBean(CountyHubController.class);
            assertThat(context).doesNotHaveBean(CountyIngestSignatureVerifier.class);
            assertThat(context).doesNotHaveBean(CountySnapshotIngestService.class);
            assertThat(context).doesNotHaveBean(CountySnapshotIngestController.class);
        });
    }

    @Test
    void hubRefusesToBootWithSuppressionThresholdBelowTen() {
        runner.withPropertyValues("hydrogen.roles=hub", "hydrogen.hub.suppression-threshold=5")
                .run(context -> assertThat(context).hasFailed());
    }

    @Configuration(proxyBeanMethods = false)
    static class StubRepositoryConfig {
        @Bean
        CountyMetricsRepository countyMetricsRepository() {
            return new CountyMetricsRepository() {
                @Override
                public List<CountyDistrict> findActiveDistricts() {
                    return List.of();
                }

                @Override
                public List<CountySnapshot> findLatestSnapshots() {
                    return List.of();
                }

                @Override
                public List<CountyMetricPoint> findMetricSeries(String districtSlug, String metricKey) {
                    return List.of();
                }

                @Override
                public List<CountyAlert> findActiveAlerts() {
                    return List.of();
                }
            };
        }

        @Bean
        CountyIngestRepository countyIngestRepository() {
            return new CountyIngestRepository() {
                @Override
                public Optional<CountyDistrict> findDistrictBySlug(String districtSlug) {
                    return Optional.empty();
                }

                @Override
                public PersistResult persistSnapshot(PersistCommand command) {
                    return new PersistResult(1L, 0, 0);
                }
            };
        }
    }
}
