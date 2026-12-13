package org.hydrogen.spi;

import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;

/**
 * The verified plugin JARs of one load. Closing it closes every plugin class loader (required on Windows before
 * a plugin file can be replaced or a temp directory removed) and deletes the private verified copies.
 */
public final class LoadedPlugins implements AutoCloseable {

    /** A verified JAR: its descriptor, its dedicated class loader and the private copy that loader reads. */
    record Loaded(PluginDescriptor descriptor, URLClassLoader loader, Path privateCopy) {}

    private final List<Loaded> loaded;
    private boolean closed;

    LoadedPlugins(List<Loaded> loaded) {
        this.loaded = List.copyOf(loaded);
    }

    /** Descriptors of every loaded JAR, in load order. */
    public List<PluginDescriptor> plugins() {
        return loaded.stream().map(Loaded::descriptor).toList();
    }

    /**
     * Instantiates every provider of {@code type} that comes from a loaded plugin JAR. Providers visible through the
     * parent class loader (built-ins) are NOT returned, so a plugin can never be impersonated by, or confused with,
     * a host class.
     */
    public <S> List<S> services(Class<S> type) {
        if (closed) {
            throw new IllegalStateException("plugins are closed");
        }
        List<S> result = new ArrayList<>();
        for (Loaded plugin : loaded) {
            ServiceLoader.load(type, plugin.loader()).stream()
                    .filter(provider -> provider.type().getClassLoader() == plugin.loader())
                    .map(ServiceLoader.Provider::get)
                    .forEach(result::add);
        }
        return List.copyOf(result);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        for (Loaded plugin : loaded) {
            try {
                plugin.loader().close();
            } catch (IOException ignored) {
                // best effort: the copy below is removed on exit if it is still locked
            }
            deleteCopy(plugin.privateCopy());
        }
    }

    static void deleteCopy(Path copy) {
        try {
            Files.deleteIfExists(copy);
            Files.deleteIfExists(copy.getParent());
        } catch (IOException e) {
            copy.toFile().deleteOnExit();
            copy.getParent().toFile().deleteOnExit();
        }
    }
}
