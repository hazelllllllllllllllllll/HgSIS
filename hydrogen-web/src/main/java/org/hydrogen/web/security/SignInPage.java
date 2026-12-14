package org.hydrogen.web.security;

import java.util.List;

/**
 * What {@code auth/sign_in.jte} shows.
 *
 * @param step {@code start} (choose a way to sign in) or {@code code} (enter the emailed code)
 */
public record SignInPage(
        String districtName,
        List<Provider> providers,
        String step,
        String email,
        String error,
        TemplateSecurity.Csrf csrf,
        String nonce,
        String devSignInPath,
        List<DevOption> devOptions,
        boolean passkeysEnabled) {

    public SignInPage {
        providers = providers == null ? List.of() : List.copyOf(providers);
        devOptions = devOptions == null ? List.of() : List.copyOf(devOptions);
    }

    public SignInPage(
            String districtName,
            List<Provider> providers,
            String step,
            String email,
            String error,
            TemplateSecurity.Csrf csrf,
            String nonce,
            String devSignInPath,
            List<DevOption> devOptions) {
        this(districtName, providers, step, email, error, csrf, nonce, devSignInPath, devOptions, false);
    }

    public SignInPage(
            String districtName,
            List<Provider> providers,
            String step,
            String email,
            String error,
            TemplateSecurity.Csrf csrf,
            String nonce) {
        this(districtName, providers, step, email, error, csrf, nonce, null, List.of(), false);
    }

    /** An identity provider link. */
    public record Provider(String name, String href) {}

    /** A conformance/development-only quick sign-in button. */
    public record DevOption(String roleLabel, String displayName, String email) {}

    public boolean codeStep() {
        return "code".equals(step);
    }

    public boolean hasDevSignIn() {
        return devSignInPath != null && !devSignInPath.isBlank() && !devOptions.isEmpty();
    }
}
