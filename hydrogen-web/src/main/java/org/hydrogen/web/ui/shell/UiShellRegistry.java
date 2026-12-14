package org.hydrogen.web.ui.shell;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Registry of built-in and Spring-contributed {@link UiShell} descriptors.
 *
 * <p>Built-in shells are always present in deterministic order:
 * <ol>
 *   <li>{@code orbit} (default) — Administrative Suite: double-deck accent bar, 3-column permission-filtered
 *       mega-menu, favorites &amp; workspace popovers, tab strip, high-density framing, and Compress/Dock controls.</li>
 *   <li>{@code hydrogen} — Hydrogen Classic: permanent left words-only quick-launch rail, single accent top bar,
 *       and editorial spacing.</li>
 * </ol>
 *
 * <p>Future shells (Shell #3+) plug in automatically by declaring a {@link UiShell} Spring bean.
 */
@Component
@ConditionalOnDataWorkspaceRole
public class UiShellRegistry {

    public static final String ORBIT_ID = "orbit";
    public static final String HYDROGEN_ID = "hydrogen";

    public static final UiShell ORBIT = new UiShell(
            ORBIT_ID,
            "Administrative Suite",
            "Two-deck accent header with quick-access Menu, Favorites, and Workspaces icons, 3-column permission-filtered mega-menu, compact density, and dockable left rail.",
            "/css/skins/orbit.css",
            "/js/skins/orbit.js",
            "skin--orbit");

    public static final UiShell HYDROGEN = new UiShell(
            HYDROGEN_ID,
            "Hydrogen Classic",
            "Permanent left side-rail quick launch, single accent top bar, and calm editorial spacing.",
            "/css/skins/hydrogen.css",
            null,
            "skin--hydrogen");

    public static final UiShell DEFAULT_SHELL = ORBIT;
    public static final List<UiShell> BUILTIN_SHELLS = List.of(ORBIT, HYDROGEN);

    private final Map<String, UiShell> shellsById;
    private final List<UiShell> orderedShells;

    public UiShellRegistry() {
        this(List.of());
    }

    @Autowired
    public UiShellRegistry(ObjectProvider<List<UiShell>> contributedProvider) {
        this(contributedProvider != null ? contributedProvider.getIfAvailable(List::of) : List.of());
    }

    public UiShellRegistry(Collection<UiShell> contributed) {
        Map<String, UiShell> map = new LinkedHashMap<>();
        for (UiShell builtin : BUILTIN_SHELLS) {
            map.put(builtin.id(), builtin);
        }
        if (contributed != null) {
            for (UiShell shell : contributed) {
                if (shell != null) {
                    map.putIfAbsent(shell.id(), shell);
                }
            }
        }
        this.shellsById = Map.copyOf(map);
        this.orderedShells = List.copyOf(map.values());
    }

    public List<UiShell> all() {
        return orderedShells;
    }

    public UiShell defaultShell() {
        return DEFAULT_SHELL;
    }

    public Optional<UiShell> find(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(shellsById.get(id.trim().toLowerCase(Locale.ROOT)));
    }

    public UiShell resolveOrDefault(String id) {
        return find(id).orElse(DEFAULT_SHELL);
    }

    public boolean isRegistered(String id) {
        return find(id).isPresent();
    }

    /** Fallback lookup for minimal test contexts where Spring does not register {@link UiShellRegistry}. */
    static Optional<UiShell> findBuiltIn(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        String normalized = id.trim().toLowerCase(Locale.ROOT);
        for (UiShell shell : BUILTIN_SHELLS) {
            if (shell.id().equals(normalized)) {
                return Optional.of(shell);
            }
        }
        return Optional.empty();
    }
}
