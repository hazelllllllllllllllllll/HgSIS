package org.hydrogen.web.account;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.webauthn.PasskeyService;
import org.hydrogen.domain.auth.webauthn.WebAuthnException;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.security.ClientAddress;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;

/**
 * District passkey oversight &amp; policy administration ({@code security.passkeys_manage}, default
 * {@code district_admin}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("District passkey administration")
public class DistrictPasskeysController {

    private final TenantPoolManager pools;
    private final PasskeyService passkeys;
    private final TrustedProxyMatcher trustedProxies;

    public DistrictPasskeysController(
            TenantPoolManager pools,
            PasskeyService passkeys,
            TrustedProxyMatcher trustedProxies) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.passkeys = Objects.requireNonNull(passkeys, "passkeys");
        this.trustedProxies = Objects.requireNonNull(trustedProxies, "trustedProxies");
    }

    @GetMapping("/district/security/passkeys")
    public String index(
            @RequestParam(name = "q", defaultValue = "") String query,
            @RequestParam(name = "status", defaultValue = "active") String status,
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = requireAdminContext(request, response);
        String cleanStatus = normalizeStatus(status);
        String cleanQuery = query == null ? "" : query.trim();

        PasskeyService.DistrictPasskeyPolicy policy = passkeys.loadPolicy(ctx.ds());
        PasskeyService.DistrictPasskeySummary summary = passkeys.districtSummary(ctx.ds());
        List<DistrictPasskeysPage.DistrictCredentialItem> rows = passkeys
                .searchDistrictPasskeys(ctx.ds(), cleanQuery, cleanStatus).stream()
                .map(DistrictPasskeysController::toItem)
                .toList();

        Notice notice = mapNotice(noticeCode);
        String rowVersionB64 = policy.rowVersion() == null ? "" : Base64.getEncoder().encodeToString(policy.rowVersion());
        String rolesDisplay = policy.privilegedRoleKeys() == null ? ""
                : policy.privilegedRoleKeys().replace(",", ", ");

        DistrictPasskeysPage page = new DistrictPasskeysPage(
                ctx.tenant().displayName(),
                PrivacyBlurFilter.isBlurred(request),
                notice.text(),
                notice.tone(),
                summary.activePasskeys(),
                summary.hardwareBoundPasskeys(),
                summary.usersProtected(),
                summary.cloneAlertsLast30Days(),
                policy.enabled(),
                policy.requireUvForPrivileged(),
                policy.requireUvForAllStaff(),
                policy.hardwareOnlyForDistrictAdmin(),
                policy.allowPortalPasskeys(),
                policy.maxPasskeysPerUser(),
                rolesDisplay,
                rowVersionB64,
                cleanQuery,
                cleanStatus,
                rows);
        model.addAttribute("page", page);
        return "account/district_passkeys";
    }

    @PostMapping("/district/security/passkeys/policy")
    @NonStudentEndpoint("District passkey policy update")
    public String savePolicy(
            @RequestParam(name = "enabled", defaultValue = "false") boolean enabled,
            @RequestParam(name = "requireUvForPrivileged", defaultValue = "false") boolean requireUvForPrivileged,
            @RequestParam(name = "requireUvForAllStaff", defaultValue = "false") boolean requireUvForAllStaff,
            @RequestParam(name = "hardwareOnlyForDistrictAdmin", defaultValue = "false") boolean hardwareOnlyForDistrictAdmin,
            @RequestParam(name = "allowPortalPasskeys", defaultValue = "false") boolean allowPortalPasskeys,
            @RequestParam(name = "maxPasskeysPerUser", defaultValue = "10") int maxPasskeysPerUser,
            @RequestParam(name = "rowVersion", required = false) String rowVersion,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = requireAdminContext(request, response);
        try {
            passkeys.updatePolicy(
                    ctx.ds(),
                    ctx.userId(),
                    new PasskeyService.PolicyUpdate(
                            enabled,
                            requireUvForPrivileged,
                            requireUvForAllStaff,
                            hardwareOnlyForDistrictAdmin,
                            allowPortalPasskeys,
                            maxPasskeysPerUser,
                            AccountSecurityController.decodeOptionalVersion(rowVersion)),
                    ClientAddress.of(request, trustedProxies));
            return redirect(request, "/district/security/passkeys?notice=policy_saved");
        } catch (WebAuthnException e) {
            String code = e.reason() == WebAuthnException.Reason.STALE_VERSION ? "stale" : "invalid";
            return redirect(request, "/district/security/passkeys?notice=" + code);
        }
    }

    @PostMapping("/district/security/passkeys/{id}/revoke")
    @NonStudentEndpoint("District admin passkey revoke")
    public String adminRevoke(
            @PathVariable("id") long id,
            @RequestParam(name = "reason", required = false) String reason,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = requireAdminContext(request, response);
        try {
            passkeys.adminRevokePasskey(
                    ctx.ds(), ctx.userId(), id, reason, ClientAddress.of(request, trustedProxies));
            return redirect(request, "/district/security/passkeys?notice=revoked");
        } catch (WebAuthnException e) {
            if (e.reason() == WebAuthnException.Reason.NOT_FOUND) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Passkey not found.");
            }
            if (e.reason() == WebAuthnException.Reason.FORBIDDEN) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
            return redirect(request, "/district/security/passkeys?notice=invalid");
        }
    }

    private record Context(long userId, TenantDescriptor tenant, DataSource ds) {}

    private Context requireAdminContext(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        if (!(request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id) || id.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        if (!passkeys.canManageDistrictPasskeys(ds, id.longValue())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing security.passkeys_manage permission.");
        }
        return new Context(id.longValue(), tenant, ds);
    }

    private static DistrictPasskeysPage.DistrictCredentialItem toItem(PasskeyService.DistrictPasskeyRow r) {
        String typeSummary = r.backupEligible()
                ? (r.backupState() ? "Synced passkey" : "Platform passkey")
                : "Hardware security key";
        String revokedBy = "";
        if (!r.active()) {
            if (r.cloneSuspected()) {
                revokedBy = "Auto-revoked";
            } else if (r.revokedByDisplayName() != null && !r.revokedByDisplayName().isBlank()) {
                revokedBy = "Revoked by " + r.revokedByDisplayName();
            } else {
                revokedBy = "Revoked";
            }
        }
        return new DistrictPasskeysPage.DistrictCredentialItem(
                r.id(),
                r.userDisplayName(),
                r.userEmail(),
                r.label(),
                typeSummary,
                r.userVerifiedCapable(),
                AccountSecurityController.formatInstant(r.lastUsedAt(), "Never"),
                r.cloneSuspected(),
                !r.active(),
                revokedBy);
    }

    private static String normalizeStatus(String raw) {
        if (raw == null) {
            return "active";
        }
        return switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "clone", "revoked", "all" -> raw.trim().toLowerCase(java.util.Locale.ROOT);
            default -> "active";
        };
    }

    private record Notice(String text, String tone) {}

    private static Notice mapNotice(String code) {
        if (code == null || code.isBlank()) {
            return new Notice(null, "info");
        }
        return switch (code) {
            case "policy_saved" -> new Notice("District passkey policy updated.", "ok");
            case "revoked" -> new Notice("User passkey revoked and recorded in the security audit log.", "ok");
            case "stale" -> new Notice("Policy changed in another session. Reload and try again.", "warn");
            case "invalid" -> new Notice("Enter a valid passkey policy setting (1 to 25 keys per user).", "danger");
            default -> new Notice(null, "info");
        };
    }

    private static String redirect(HttpServletRequest request, String path) {
        request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
        return "redirect:" + path;
    }
}
