package org.hydrogen.domain.reports;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.hydrogen.domain.ai.AiAssistantService;
import org.hydrogen.domain.dataworkspace.SchemaCatalogService;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.spi.AiProvider;
import org.hydrogen.spi.SpiVersion;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration wiring {@link VisualReportBuilderService} with optional {@link AiProvider}
 * SPI discovery so the application boots cleanly when the AI provider JAR is physically omitted.
 */
@Configuration(proxyBeanMethods = false)
public class VisualReportBuilderConfig {

    @Bean
    public VisualReportBuilderService visualReportBuilderService(
            BlockReportService blockReports,
            ObjectProvider<SchemaCatalogService> schemaCatalogProvider,
            RoleService roles,
            ObjectProvider<AiAssistantService> aiAssistantProvider,
            ObjectProvider<AiProvider> springAiProviders) {
        SchemaCatalogService schemaCatalog = schemaCatalogProvider.getIfAvailable(SchemaCatalogService::new);
        AiAssistantService aiAssistant = aiAssistantProvider.getIfAvailable();
        Supplier<List<AiProvider>> providerSupplier = memoized(() -> discoverProviders(springAiProviders));
        return new VisualReportBuilderService(
                blockReports, schemaCatalog, roles, aiAssistant, providerSupplier);
    }

    private static List<AiProvider> discoverProviders(ObjectProvider<AiProvider> springProviders) {
        List<AiProvider> found = new ArrayList<>();
        if (springProviders != null) {
            for (AiProvider bean : springProviders.orderedStream().toList()) {
                if (bean != null && bean.spiVersion() == SpiVersion.CURRENT) {
                    found.add(bean);
                }
            }
        }
        if (found.isEmpty()) {
            found.addAll(VisualReportBuilderService.discoverFromServiceLoader(
                    VisualReportBuilderConfig.class.getClassLoader()));
        }
        return List.copyOf(found);
    }

    private static Supplier<List<AiProvider>> memoized(Supplier<List<AiProvider>> discovery) {
        return new Supplier<>() {
            private volatile List<AiProvider> cached;

            @Override
            public List<AiProvider> get() {
                List<AiProvider> local = cached;
                if (local == null) {
                    synchronized (this) {
                        local = cached;
                        if (local == null) {
                            local = List.copyOf(discovery.get());
                            cached = local;
                        }
                    }
                }
                return local;
            }
        };
    }
}
