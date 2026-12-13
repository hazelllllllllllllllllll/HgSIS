package org.hydrogen.domain.roles;

import java.time.LocalDateTime;
import java.util.Set;

/** A role with its permissions. {@code rowVersion} is the optimistic-locking token the edit screen carries. */
public record Role(
        long id,
        String key,
        String name,
        String description,
        boolean builtIn,
        RoleReach reach,
        ScopeRule scopeRule,
        AssignableBy assignableBy,
        LocalDateTime editedAt,
        byte[] rowVersion,
        Set<String> permissions) {

    public Role {
        permissions = Set.copyOf(permissions);
    }

    /** The row version as hex text, to carry in a form. */
    public String rowVersionHex() {
        return RowVersions.toHex(rowVersion);
    }

    /** True for a built-in role a district has changed. */
    public boolean edited() {
        return builtIn && editedAt != null;
    }
}
