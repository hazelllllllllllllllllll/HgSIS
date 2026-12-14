package org.hydrogen.web.ui;

import jakarta.servlet.http.HttpServletRequest;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.role.HydrogenRoleProperties;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.security.TemplateSecurity;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * {@code GET /}: sends signed-in users to their landing page and anonymous visitors to the sign-in page.
 *
 * <p>The landing page is Smart Home ({@code /home}) on a node that runs the {@code web} role. A node that runs
 * only {@code reporting} has no Smart Home, so it lands people in the Data Workspace ({@code /data}).
 */
@Controller
@ConditionalOnDataWorkspaceRole
@NonStudentEndpoint("Root redirect")
public class RootController {

    private final String landingPath;

    public RootController(Environment environment) {
        this.landingPath = landingPathFor(HydrogenRoleProperties.from(environment));
    }

    /** {@code /home} when the node serves the web role, else {@code /data}. */
    public static String landingPathFor(HydrogenRoleProperties roles) {
        return roles.isEnabled(HydrogenRole.WEB) ? "/home" : "/data";
    }

    @GetMapping("/")
    public String root(HttpServletRequest request) {
        boolean signedIn = TemplateSecurity.currentUser() != null
                || request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number;
        return signedIn ? "redirect:" + landingPath : "redirect:/sign-in";
    }
}
