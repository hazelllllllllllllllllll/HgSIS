package org.hydrogen.ai.bedrock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URL;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Optional;
import org.hydrogen.ai.bedrock.zdr.ZdrGateBlockedException;
import org.hydrogen.spi.AiProvider;
import org.hydrogen.spi.AiProvider.AiRequest;
import org.hydrogen.spi.AiProvider.ZdrStatus;
import org.junit.jupiter.api.Test;

class AiProviderDiscoveryTest {

    @Test
    void discoversBedrockAiProviderWhenModuleIsOnClasspath() {
        Optional<AiProvider> discovered = AiProviderDiscovery.discover();

        assertThat(discovered).isPresent();
        AiProvider provider = discovered.get();
        assertThat(provider).isInstanceOf(BedrockAiProvider.class);
        assertThat(provider.providerId()).isEqualTo("bedrock");
        // Default ServiceLoader instance fails closed until ZDR is explicitly verified
        assertThat(provider.zdrStatus()).isEqualTo(ZdrStatus.UNKNOWN);
        assertThat(provider.mayReceiveStudentData()).isFalse();
        assertThatThrownBy(() -> provider.complete(new AiRequest("sys", "Student data", true)))
                .isInstanceOf(ZdrGateBlockedException.class);
    }

    @Test
    void returnsEmptyCleanlyWhenBedrockJarIsPhysicallyOmittedFromClassLoader() {
        ClassLoader aiFreeClassLoader = new BedrockExcludingClassLoader(AiProvider.class.getClassLoader());

        Optional<AiProvider> discovered = AiProviderDiscovery.discover(aiFreeClassLoader);

        assertThat(discovered).isEmpty();
        assertThat(AiProviderDiscovery.discoverAll(aiFreeClassLoader)).isEmpty();
        assertThatThrownBy(() -> aiFreeClassLoader.loadClass("org.hydrogen.ai.bedrock.BedrockAiProvider"))
                .isInstanceOf(ClassNotFoundException.class);
    }

    /**
     * Isolated {@link ClassLoader} simulating a zero-AI district install where {@code hydrogen-ai-bedrock.jar}
     * is physically absent from disk: hides both {@code org.hydrogen.ai.bedrock.*} classes and the
     * {@code META-INF/services/org.hydrogen.spi.AiProvider} service descriptor.
     */
    private static final class BedrockExcludingClassLoader extends ClassLoader {

        private static final String AI_PROVIDER_SERVICE = "META-INF/services/" + AiProvider.class.getName();

        private BedrockExcludingClassLoader(ClassLoader parent) {
            super(parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("org.hydrogen.ai.bedrock.")) {
                throw new ClassNotFoundException("Physically omitted from AI-free install: " + name);
            }
            return super.loadClass(name, resolve);
        }

        @Override
        public URL getResource(String name) {
            if (AI_PROVIDER_SERVICE.equals(name)) {
                return null;
            }
            return super.getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            if (AI_PROVIDER_SERVICE.equals(name)) {
                return Collections.emptyEnumeration();
            }
            return super.getResources(name);
        }
    }
}
