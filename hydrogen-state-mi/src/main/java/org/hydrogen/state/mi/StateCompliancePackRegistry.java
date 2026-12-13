package org.hydrogen.state.mi;

import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.stream.Collectors;
import org.hydrogen.spi.PackKey;
import org.hydrogen.spi.SpiVersion;
import org.hydrogen.spi.StateCompliancePack;

/**
 * Resolves state compliance packs by {@code (stateCode, schoolYearStart)} so several school years of the same state
 * (and several states) are loaded side by side in one JVM. Refuses duplicates and packs built for another SPI version.
 */
public final class StateCompliancePackRegistry {

    private final Map<PackKey, StateCompliancePack> packs = new LinkedHashMap<>();

    public StateCompliancePackRegistry(Collection<? extends StateCompliancePack> candidates) {
        for (StateCompliancePack pack : candidates) {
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
