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
        String nonce) {

    /** An identity provider link. */
    public record Provider(String name, String href) {}

    public boolean codeStep() {
        return "code".equals(step);
    }
}
