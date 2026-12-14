package org.hydrogen.state.mi;

import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.spi.LoadedPlugins;
import org.hydrogen.spi.PackKey;
import org.hydrogen.spi.StateCompliancePack;

/**
 * Backwards-compatible delegate to {@link org.hydrogen.spi.StateCompliancePackRegistry}.
 *
 * <p>New callers should use {@link org.hydrogen.spi.StateCompliancePackRegistry} directly so state-agnostic hosts
 * do not depend on {@code hydrogen-state-mi}.
 */
public final class StateCompliancePackRegistry {

    private final org.hydrogen.spi.StateCompliancePackRegistry delegate;

    public StateCompliancePackRegistry(Collection<? extends StateCompliancePack> candidates) {
        this.delegate = new org.hydrogen.spi.StateCompliancePackRegistry(candidates);
    }

    private StateCompliancePackRegistry(org.hydrogen.spi.StateCompliancePackRegistry delegate) {
        this.delegate = delegate;
    }

    /** Every pack registered through {@code META-INF/services/org.hydrogen.spi.StateCompliancePack}. */
    public static StateCompliancePackRegistry fromServiceLoader() {
        return fromServiceLoader(StateCompliancePackRegistry.class.getClassLoader());
    }

    public static StateCompliancePackRegistry fromServiceLoader(ClassLoader loader) {
        return new StateCompliancePackRegistry(org.hydrogen.spi.StateCompliancePackRegistry.fromServiceLoader(loader));
    }

    public static StateCompliancePackRegistry fromLoadedPlugins(LoadedPlugins plugins) {
        return new StateCompliancePackRegistry(
                org.hydrogen.spi.StateCompliancePackRegistry.fromLoadedPlugins(
                        plugins, StateCompliancePackRegistry.class.getClassLoader()));
    }

    public Set<PackKey> keys() {
        return delegate.keys();
    }

    public Optional<StateCompliancePack> find(String stateCode, int schoolYearStart) {
        return delegate.find(stateCode, schoolYearStart);
    }

    public StateCompliancePack require(String stateCode, int schoolYearStart) {
        return delegate.require(stateCode, schoolYearStart);
    }
}
