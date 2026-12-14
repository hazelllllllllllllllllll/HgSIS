package org.hydrogen.spi;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Shared registry that resolves {@link StateCompliancePack} implementations by {@code (stateCode, schoolYearStart)}
 * so multiple states (e.g. Michigan and Ohio) and multiple school years run side by side in one JVM.
 *
 * <p>Refuses duplicate {@link PackKey} registrations and packs compiled against another {@link SpiVersion}.
 */
public final class StateCompliancePackRegistry {

    private final Map<PackKey, StateCompliancePack> packs = new LinkedHashMap<>();

    public StateCompliancePackRegistry(Collection<? extends StateCompliancePack> candidates) {
        Objects.requireNonNull(candidates, "candidates");
        for (StateCompliancePack pack : candidates) {
            Objects.requireNonNull(pack, "pack");
            if (pack.spiVersion() != SpiVersion.CURRENT) {
                throw new IllegalStateException("Pack " + pack.getClass().getName() + " was built for SPI version "
                        + pack.spiVersion() + " but this host implements version " + SpiVersion.CURRENT);
            }
            StateCompliancePack previous = packs.putIfAbsent(pack.key(), pack);
            if (previous != null) {
                throw new IllegalStateException("Two packs claim " + pack.key() + ": "
                        + previous.getClass().getName() + " and " + pack.getClass().getName());
            }
        }
    }

    /** Every pack registered through {@code META-INF/services/org.hydrogen.spi.StateCompliancePack}. */
    public static StateCompliancePackRegistry fromServiceLoader() {
        return fromServiceLoader(StateCompliancePackRegistry.class.getClassLoader());
    }

    public static StateCompliancePackRegistry fromServiceLoader(ClassLoader loader) {
        return new StateCompliancePackRegistry(
                ServiceLoader.load(StateCompliancePack.class, loader).stream().map(ServiceLoader.Provider::get).toList());
    }

    /** Combines classpath built-in packs with verified plugin packs loaded through {@link LoadedPlugins}. */
    public static StateCompliancePackRegistry fromLoadedPlugins(LoadedPlugins plugins) {
        return fromLoadedPlugins(plugins, StateCompliancePackRegistry.class.getClassLoader());
    }

    public static StateCompliancePackRegistry fromLoadedPlugins(LoadedPlugins plugins, ClassLoader builtinLoader) {
        Objects.requireNonNull(plugins, "plugins");
        List<StateCompliancePack> combined = new ArrayList<>();
        ServiceLoader.load(StateCompliancePack.class, builtinLoader).stream()
                .map(ServiceLoader.Provider::get)
                .forEach(combined::add);
        combined.addAll(plugins.services(StateCompliancePack.class));
        return new StateCompliancePackRegistry(combined);
    }

    public Set<PackKey> keys() {
        return Set.copyOf(packs.keySet());
    }

    public Optional<StateCompliancePack> find(String stateCode, int schoolYearStart) {
        return Optional.ofNullable(packs.get(new PackKey(stateCode, schoolYearStart)));
    }

    public StateCompliancePack require(String stateCode, int schoolYearStart) {
        PackKey key = new PackKey(stateCode, schoolYearStart);
        StateCompliancePack pack = packs.get(key);
        if (pack == null) {
            throw new NoSuchElementException("No compliance pack for " + key + "; available: "
                    + packs.keySet().stream().sorted(Comparator.comparing(PackKey::toString))
                            .map(PackKey::toString).collect(Collectors.joining(", ")));
        }
        return pack;
    }
}
