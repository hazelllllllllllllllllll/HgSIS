package org.hydrogen.web.federation;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.federation.LmsFederationModels.SsoLaunchRedirect;
import org.hydrogen.domain.federation.LmsFederationService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.security.TemplateSecurity;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * Browser-facing Single Sign-On launch endpoint ({@code GET /federation/lms-launch}) that mints a
 * short-lived (60s) HMAC-SHA256-signed token for the currently authenticated SIS user and redirects
 * directly to Hydrogen LMS ({@code /lms/sso/callback?token=...}).
 *
 * <p>All responses enforce {@code Cache-Control: no-store}, {@code Referrer-Policy: no-referrer},
 * and {@code X-Content-Type-Options: nosniff} so signed handoff tokens are never cached or leaked
 * via {@code Referer} headers.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("Federated SIS-to-LMS Single Sign-On launch handoff")
public class LmsSsoLaunchController {

    private final TenantPoolManager pools;
    private final LmsFederationService federationService;

    @Autowired
    public LmsSsoLaunchController(TenantPoolManager pools, LmsFederationService federationService) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.federationService = Objects.requireNonNull(federationService, "federationService");
    }

    @GetMapping("/federation/lms-launch")
    public ResponseEntity<Void> launch(
            @RequestParam(name = "next", required = false) String next,
            HttpServletRequest request) {
        String sanitizedNext = LmsFederationService.sanitizeLmsNextPath(next);

        Long actorUserId = resolveAuthenticatedUserId(request);
        if (actorUserId == null) {
            String returnTo = "/federation/lms-launch?next="
                    + URLEncoder.encode(sanitizedNext, StandardCharsets.UTF_8);
            String signInUrl = "/sign-in?next="
                    + URLEncoder.encode(returnTo, StandardCharsets.UTF_8);
            return redirect(HttpStatus.FOUND, signInUrl);
        }

        Optional<TenantDescriptor> tenantOpt = TenantContext.current();
        if (tenantOpt.isEmpty()) {
            return redirect(HttpStatus.SEE_OTHER, "/home");
        }
        TenantDescriptor tenant = tenantOpt.get();
        DataSource ds = pools.primaryFor(tenant);

        Optional<SsoLaunchRedirect> launchOpt =
                federationService.mintSsoLaunchRedirect(ds, tenant.slug(), actorUserId, sanitizedNext);
        if (launchOpt.isEmpty()) {
            return redirect(HttpStatus.SEE_OTHER, "/home");
        }

        return redirect(HttpStatus.FOUND, launchOpt.get().redirectUrl());
    }

    private static Long resolveAuthenticatedUserId(HttpServletRequest request) {
        AuthUser currentUser = TemplateSecurity.currentUser();
        if (currentUser != null && currentUser.userId() > 0) {
            return currentUser.userId();
        }
        if (request != null) {
            Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
            if (attr instanceof Long userId && userId > 0) {
                return userId;
            }
        }
        return null;
    }

    private static ResponseEntity<Void> redirect(HttpStatus status, String location) {
        return ResponseEntity.status(status)
                .header(HttpHeaders.LOCATION, location)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header("Referrer-Policy", "no-referrer")
                .header("X-Content-Type-Options", "nosniff")
                .build();
    }
}
