package org.hydrogen.core.tenant;

/** Thrown when code already bound to one district tries to bind a different one. */
public class TenantSwitchProhibitedException extends IllegalStateException {

    public TenantSwitchProhibitedException(String boundSlug, String requestedSlug) {
        super("Already bound to district '" + boundSlug + "'; switching to '" + requestedSlug
                + "' inside the same request or job is prohibited");
    }
}
