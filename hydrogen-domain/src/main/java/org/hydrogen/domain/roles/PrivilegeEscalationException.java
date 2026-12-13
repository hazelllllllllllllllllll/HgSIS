package org.hydrogen.domain.roles;

import java.util.Set;
import java.util.TreeSet;

/**
 * Someone who is not a district admin tried to give away (or build) a role that holds more than they do:
 * permissions they lack, or a wider reach than theirs.
 */
public class PrivilegeEscalationException extends RoleException {

    private final Set<String> missingPermissions;
    private final boolean reachExceeded;

    public PrivilegeEscalationException(String message, Set<String> missingPermissions, boolean reachExceeded) {
        super(Kind.PRIVILEGE_ESCALATION, message);
        this.missingPermissions = Set.copyOf(new TreeSet<>(missingPermissions));
        this.reachExceeded = reachExceeded;
    }

    /** The permissions of the role that the person does not hold where the role would apply. */
    public Set<String> missingPermissions() {
        return missingPermissions;
    }

    /** True when the role reaches more students than the person's own reach covers. */
    public boolean reachExceeded() {
        return reachExceeded;
    }
}
