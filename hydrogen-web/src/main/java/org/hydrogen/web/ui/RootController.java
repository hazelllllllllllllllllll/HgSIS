package org.hydrogen.web.ui;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.role.HydrogenRoleProperties;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.federation.LmsFederationService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.security.SignInController;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.security.TrackSelectionController;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * {@code GET /}: sends signed-in users to their landing page and anonymous visitors to the sign-in page.
 *
 * <p>On a node that runs the {@code web} role:
 * <ul>
 *   <li>When Unified Suite / Hydrogen LMS federation is enabled and configured for the district (and the
 *       caller did not pass {@code ?stay=sis}), signed-in users are launched directly into the Hydrogen LMS
 *       portal via {@code /federation/lms-launch?next=/lms/}.</li>
 *   <li>Otherwise they land on SIS Smart Home ({@code /home}).</li>
 * </ul>
 * A node that runs only {@code reporting} has no Smart Home, so it lands people in the Data Workspace
 * ({@code /data}).
 */
@Controller
@ConditionalOnDataWorkspaceRole
@NonStudentEndpoint("Root redirect")
public class RootController {

    public static final String LMS_PORTAL_LAUNCH_PATH = "/federation/lms-launch?next=/lms/";

    private final String landingPath;
    private final TenantPoolManager pools;
    private final LmsFederationService federationService;

    public RootController(Environment environment) {
        this(environment, null, null);
    }

    @Autowired
    public RootController(
            Environment environment,
            ObjectProvider<TenantPoolManager> poolsProvider,
            ObjectProvider<LmsFederationService> federationServiceProvider) {
        this.landingPath = landingPathFor(HydrogenRoleProperties.from(environment));
        this.pools = poolsProvider == null ? null : poolsProvider.getIfAvailable();
        this.federationService = federationServiceProvider == null ? null : federationServiceProvider.getIfAvailable();
    }

    /** {@code /home} when the node serves the web role, else {@code /data}. */
    public static String landingPathFor(HydrogenRoleProperties roles) {
        return roles.isEnabled(HydrogenRole.WEB) ? "/home" : "/data";
    }

    @GetMapping("/")
    public String root(
            HttpServletRequest request,
            @RequestParam(name = "stay", required = false) String stay) {
        boolean signedIn = TemplateSecurity.currentUser() != null
                || request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number;
        if (!signedIn) {
            return "redirect:/sign-in";
        }
        var session = request.getSession(false);
        if (session != null) {
            Object nextAttr = session.getAttribute(SignInController.SIGN_IN_NEXT_ATTR);
            if (nextAttr instanceof String rawNext) {
                session.removeAttribute(SignInController.SIGN_IN_NEXT_ATTR);
                String safeNext = SignInController.sanitizeNextPath(rawNext);
                if (safeNext != null) {
                    return "redirect:" + safeNext;
                }
            }
        }
        if ("/home".equals(landingPath)
                && pools != null
                && federationService != null) {
            Optional<TenantDescriptor> tenant = TenantContext.current();
            if (tenant.isPresent()) {
                String unifiedLanding = TrackSelectionController.resolveUnifiedLanding(
                        request, pools.primaryFor(tenant.get()), federationService, stay);
                if (unifiedLanding != null) {
                    return "redirect:" + unifiedLanding;
                }
            }
        }
        return "redirect:" + landingPath;
    }
}
