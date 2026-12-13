package org.hydrogen.core.role;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import org.springframework.core.env.PropertyResolver;

/**
 * The set of roles enabled for this process, parsed from {@code hydrogen.roles}.
 *
 * <p>The value is {@code all} (the default when the property is absent) or a comma-separated list of
 * role names. Matching is case-insensitive and ignores surrounding whitespace. Any unknown or empty
 * token is rejected with an {@link IllegalArgumentException}, so a typo fails startup rather than
 * silently disabling a role.
 *
 * <p>This is deliberately parsed straight from the environment rather than bound through
 * {@code @ConfigurationProperties}: role conditions run while bean definitions are still being
 * registered, before property binding is available.
 */
public final class HydrogenRoleProperties {

    public static final String PROPERTY = "hydrogen.roles";
    public static final String ALL = "all";

    private final Set<HydrogenRole> enabled;

    private HydrogenRoleProperties(Set<HydrogenRole> enabled) {
        this.enabled = enabled;
    }

    public static HydrogenRoleProperties from(PropertyResolver environment) {
        return parse(environment.getProperty(PROPERTY, ALL));
    }

    public static HydrogenRoleProperties parse(String value) {
        Set<HydrogenRole> roles = EnumSet.noneOf(HydrogenRole.class);
        boolean all = false;
        for (String raw : value.split(",", -1)) {
            String token = raw.trim().toLowerCase(Locale.ROOT);
            if (token.equals(ALL)) {
                all = true;
            } else {
                roles.add(parseRole(token, value));
            }
        }
        return new HydrogenRoleProperties(all ? EnumSet.allOf(HydrogenRole.class) : roles);
    }

    private static HydrogenRole parseRole(String token, String original) {
        return Arrays.stream(HydrogenRole.values())
                .filter(role -> role.name().toLowerCase(Locale.ROOT).equals(token))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Invalid " + PROPERTY + " value '" + original + "': unknown role '" + token
                                + "'. Use '" + ALL + "' or a comma-separated list of "
                                + Arrays.stream(HydrogenRole.values())
                                        .map(r -> r.name().toLowerCase(Locale.ROOT))
                                        .toList()));
    }

    public boolean isEnabled(HydrogenRole role) {
        return enabled.contains(role);
    }
}
