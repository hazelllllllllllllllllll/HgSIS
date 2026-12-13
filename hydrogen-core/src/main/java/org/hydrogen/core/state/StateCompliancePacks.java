package org.hydrogen.core.state;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.ServiceLoader;

/** Finds {@link StateCompliancePack}s on the classpath through {@link ServiceLoader}. */
public final class StateCompliancePacks {

    private StateCompliancePacks() {}

    /** Every pack on the classpath, loaded fresh. */
    public static List<StateCompliancePack> all() {
        return ServiceLoader.load(StateCompliancePack.class, StateCompliancePacks.class.getClassLoader())
                .stream()
                .map(ServiceLoader.Provider::get)
                .toList();
    }

    /** The pack for a two-letter state code, ignoring case; empty when none is installed or the code is null. */
    public static Optional<StateCompliancePack> find(String stateCode) {
        if (stateCode == null || stateCode.isBlank()) {
            return Optional.empty();
        }
        String wanted = stateCode.trim().toUpperCase(Locale.ROOT);
        return all().stream().filter(pack -> wanted.equals(pack.stateCode())).findFirst();
    }
}
