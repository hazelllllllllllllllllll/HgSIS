package org.hydrogen.domain.auth;

/**
 * Thrown when an impersonation request is refused due to missing permission, privilege escalation,
 * sealed Tier-3B compartment protection, inactive target, or self-impersonation.
 */
public final class ImpersonationDeniedException extends RuntimeException {

    public ImpersonationDeniedException(String message) {
        super(message);
    }
}
