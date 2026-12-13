package org.hydrogen.web.security;

import java.util.List;
import org.hydrogen.core.tenant.TenantDescriptor;

/**
 * Supplies one-click development sign-in choices for the active district on {@code /sign-in}.
 *
 * <p>No bean implements this interface in production; it is registered strictly under the
 * {@code conformance} profile so production builds never render or expose development sign-in.
 */
public interface DevSignInOptionsProvider {

    /** The CSRF-protected POST endpoint that accepts an {@code email} parameter for quick dev sign-in. */
    String postPath();

    /** Active district users ordered by role for one-click sign-in buttons. */
    List<SignInPage.DevOption> optionsFor(TenantDescriptor tenant);
}
