package org.hydrogen.domain.sped.intake;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.function.Supplier;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.ai.AiAssistantService;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SupportPlanService;
import org.hydrogen.spi.AiProvider;
import org.hydrogen.spi.SpiVersion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration wiring the strictly human-reviewed Transfer IEP intake services ({@code T2-09}).
 *
 * <p>Preserves physical AI-JAR omission: {@link AiProvider} discovery runs exclusively via optional Spring
 * {@link ObjectProvider} injection and {@link ServiceLoader}. When no AI provider JAR is installed, the
 * application boots cleanly and uses deterministic local extraction.
 */
@Configuration(proxyBeanMethods = false)
public class TransferIepIntakeConfig {

    private static final Logger log = LoggerFactory.getLogger(TransferIepIntakeConfig.class);

    @Bean
    TransferIepTextExtractor transferIepTextExtractor() {
        return new TransferIepTextExtractor();
    }

    @Bean
    TransferIepParserService transferIepParserService(
            SpedAccessService accessService,
            SupportPlanService supportPlanService,
            TransferIepTextExtractor textExtractor,
            ObjectProvider<AiAssistantService> aiAssistantProvider,
            ObjectProvider<AiProvider> aiProviders,
            ObjectProvider<AppLockService> appLockProvider) {
        Supplier<List<AiProvider>> discovered = memoized(() -> discoverProviders(aiProviders));
        return new TransferIepParserService(
                accessService,
                supportPlanService,
                textExtractor,
                aiAssistantProvider.getIfAvailable(),
                discovered,
                appLockProvider.getIfAvailable());
    }

    private static Supplier<List<AiProvider>> memoized(Supplier<List<AiProvider>> supplier) {
        return new Supplier<>() {
            private volatile List<AiProvider> cached;

            @Override
            public List<AiProvider> get() {
                List<AiProvider> local = cached;
                if (local == null) {
                    synchronized (this) {
                        local = cached;
                        if (local == null) {
                            local = List.copyOf(supplier.get());
                            cached = local;
                        }
                    }
                }
                return local;
            }
        };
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
        if (!found.isEmpty()) {
            return List.copyOf(found);
        }
        Iterator<ServiceLoader.Provider<AiProvider>> it = ServiceLoader.load(
                AiProvider.class, TransferIepIntakeConfig.class.getClassLoader()).stream().iterator();
        while (true) {
            ServiceLoader.Provider<AiProvider> entry;
            try {
                if (!it.hasNext()) {
                    break;
                }
                entry = it.next();
            } catch (ServiceConfigurationError | LinkageError | RuntimeException e) {
                log.error("An AiProvider SPI entry could not be read for Transfer IEP intake; failing closed", e);
                break;
            }
            try {
                AiProvider provider = entry.get();
                if (provider != null && provider.spiVersion() == SpiVersion.CURRENT) {
                    found.add(provider);
                }
            } catch (ServiceConfigurationError | LinkageError | RuntimeException e) {
                log.error("AiProvider {} failed during instantiation; skipped", entry.type().getName(), e);
            }
        }
        return List.copyOf(found);
    }
}
