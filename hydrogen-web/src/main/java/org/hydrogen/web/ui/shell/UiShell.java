package org.hydrogen.web.ui.shell;

import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable descriptor for a registered UI shell (outer chrome, navigation paradigm, and content-canvas framing).
 *
 * <p>Every shell plugs into the exact same 12-slot contract in {@code layout/b3c_shell.jte} plus the signed-in user's
 * permission-filtered module list. Adding a new shell requires registering a {@link UiShell} bean, adding its
 * origin-relative stylesheet (and optional script), and wiring its chrome partial into {@code b3c_shell.jte}.
 *
 * @param id stable lowercase slug stored in {@code dbo.district_ui_settings} and the {@code hydrogen_ui_shell} cookie
 * @param displayName plain label shown in Appearance and the account shell switcher
 * @param tagline short description of the shell's navigation and density paradigm
 * @param stylesheetPath origin-relative stylesheet path loaded after {@code /css/b3c.css}
 * @param scriptPath optional origin-relative script path loaded with {@code defer} and the request CSP nonce
 * @param bodyClass CSS class applied to {@code <body>} and {@code [data-b3c-shell]}
 */
public record UiShell(
        String id,
        String displayName,
        String tagline,
        String stylesheetPath,
        String scriptPath,
        String bodyClass) {

    private static final Pattern SLUG = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,39}$");

    public UiShell {
        Objects.requireNonNull(id, "id");
        id = id.trim().toLowerCase(Locale.ROOT);
        if (!SLUG.matcher(id).matches()) {
            throw new IllegalArgumentException("Shell id must be a lowercase slug (1-40 chars): " + id);
        }
        Objects.requireNonNull(displayName, "displayName");
        displayName = displayName.trim();
        if (displayName.isEmpty()) {
            throw new IllegalArgumentException("Shell displayName must not be blank");
        }
        Objects.requireNonNull(tagline, "tagline");
        tagline = tagline.trim();
        if (tagline.isEmpty()) {
            throw new IllegalArgumentException("Shell tagline must not be blank");
        }
        Objects.requireNonNull(stylesheetPath, "stylesheetPath");
        stylesheetPath = stylesheetPath.trim();
        if (!isOriginRelativePath(stylesheetPath)) {
            throw new IllegalArgumentException("Shell stylesheetPath must be origin-relative: " + stylesheetPath);
        }
        if (scriptPath != null) {
            scriptPath = scriptPath.trim();
            if (scriptPath.isEmpty()) {
                scriptPath = null;
            } else if (!isOriginRelativePath(scriptPath)) {
                throw new IllegalArgumentException("Shell scriptPath must be origin-relative: " + scriptPath);
            }
        }
        Objects.requireNonNull(bodyClass, "bodyClass");
        bodyClass = bodyClass.trim();
        if (bodyClass.isEmpty()) {
            throw new IllegalArgumentException("Shell bodyClass must not be blank");
        }
    }

    private static boolean isOriginRelativePath(String path) {
        return path.startsWith("/") && !path.startsWith("//") && path.indexOf('\\') < 0;
    }
}
