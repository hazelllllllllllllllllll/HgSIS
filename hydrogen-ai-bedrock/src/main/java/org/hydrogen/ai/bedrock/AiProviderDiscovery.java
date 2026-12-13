package org.hydrogen.ai.bedrock;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import org.hydrogen.spi.AiProvider;

/**
 * Discovers optional {@link AiProvider} implementations via {@link ServiceLoader}.
 *
 * <p>When a district physically omits {@code hydrogen-ai-bedrock.jar} from disk, discovery returns
 * {@link Optional#empty()} cleanly with zero classloading errors.
 */
public final class AiProviderDiscovery {

    private AiProviderDiscovery() {}

    public static Optional<AiProvider> discover() {
        return discover(AiProviderDiscovery.class.getClassLoader());
    }

    public static Optional<AiProvider> discover(ClassLoader classLoader) {
        Objects.requireNonNull(classLoader, "classLoader");
        ServiceLoader<AiProvider> loader = ServiceLoader.load(AiProvider.class, classLoader);
        return loader.findFirst();
    }

    public static List<AiProvider> discoverAll(ClassLoader classLoader) {
        Objects.requireNonNull(classLoader, "classLoader");
        List<AiProvider> providers = new ArrayList<>();
        ServiceLoader.load(AiProvider.class, classLoader).forEach(providers::add);
        return List.copyOf(providers);
    }
}
