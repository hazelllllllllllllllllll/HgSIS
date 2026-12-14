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
    public static final String ORBITAL_ID = "orbital";
    public static final String BROADSHEET_ID = "broadsheet";
    public static final String ATLAS_ID = "atlas";

    public static final UiShell ORBIT = new UiShell(
            ORBIT_ID,
            "Administrative Suite",
            "Double-deck accent header, 3-column permission-filtered mega-menu, favorites, workspace tabs, and dense full-width framing.",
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

    public static final UiShell ORBITAL = new UiShell(
            ORBITAL_ID,
            "Orbital Dock",
            "Full-width spatial canvas with a floating top telemetry capsule, Command Lens search, and centered bottom domain dock with fan-out module tray.",
            "/css/skins/orbital.css",
            "/js/skins/orbital.js",
            "skin--orbital");

    public static final UiShell BROADSHEET = new UiShell(
            BROADSHEET_ID,
            "Broadsheet",
            "Architectural editorial ledger with crisp square geometry, drafting-dot canvas, solid school-color masthead, and numbered dual-track top navigation.",
            "/css/skins/broadsheet.css",
            "/js/skins/broadsheet.js",
            "skin--broadsheet");

    public static final UiShell ATLAS = new UiShell(
            ATLAS_ID,
            "Atlas",
            "School-color iconic vertical spine with 1-click Privacy Shield, collapsible domain shelf, and gently sculpted inset workspace sheet.",
            "/css/skins/atlas.css",
            "/js/skins/atlas.js",
            "skin--atlas");

    public static final UiShell DEFAULT_SHELL = ORBIT;
    public static final List<UiShell> BUILTIN_SHELLS = List.of(ORBIT, HYDROGEN, ORBITAL, BROADSHEET, ATLAS);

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
