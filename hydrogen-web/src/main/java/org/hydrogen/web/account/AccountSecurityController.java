package org.hydrogen.web.account;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.auth.TotpService;
import org.hydrogen.domain.auth.webauthn.CosePublicKey;
import org.hydrogen.domain.auth.webauthn.PasskeyService;
import org.hydrogen.domain.auth.webauthn.WebAuthnException;
import org.hydrogen.domain.auth.webauthn.WebAuthnVerifier;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.portals.PortalChromeLoader;
import org.hydrogen.web.portals.PortalChromeModel;
import org.hydrogen.web.security.ClientAddress;
import org.hydrogen.web.security.SignInRateLimiter;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.security.WebAuthnOriginResolver;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;

/**
 * Self-service account security &amp; passkey management for every signed-in {@code ROLE_USER}
 * (staff, parents, and students). Substitute Day Passes ({@code ROLE_SUB_PASS}) are blocked with {@code 403}
 * by {@link org.hydrogen.web.security.HydrogenSecurityConfig}.
 */
@Controller
@ConditionalOnDataWorkspaceRole
@NonStudentEndpoint("User account security settings")
public class AccountSecurityController {

    private static final SignInRateLimiter.Limit REGISTER_LIMIT =
            new SignInRateLimiter.Limit(10, Duration.ofMinutes(15));
    private static final DateTimeFormatter UTC_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private final TenantPoolManager pools;
    private final PasskeyService passkeys;
    private final TotpService totp;
    private final SignInRateLimiter limiter;
    private final TrustedProxyMatcher trustedProxies;
    private final WebAuthnOriginResolver originResolver;
    private final PortalAccessService portalAccess;
    private final PortalChromeLoader portalChromeLoader;

    public AccountSecurityController(
            TenantPoolManager pools,
            PasskeyService passkeys,
            TotpService totp,
            SignInRateLimiter limiter,
            TrustedProxyMatcher trustedProxies,
            WebAuthnOriginResolver originResolver,
            ObjectProvider<PortalAccessService> portalAccess) {
        this(pools, passkeys, totp, limiter, trustedProxies, originResolver, portalAccess, null);
    }

    @Autowired
    public AccountSecurityController(
            TenantPoolManager pools,
            PasskeyService passkeys,
            TotpService totp,
            SignInRateLimiter limiter,
            TrustedProxyMatcher trustedProxies,
            WebAuthnOriginResolver originResolver,
            ObjectProvider<PortalAccessService> portalAccess,
            ObjectProvider<PortalChromeLoader> portalChromeLoader) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.passkeys = Objects.requireNonNull(passkeys, "passkeys");
        this.totp = Objects.requireNonNull(totp, "totp");
        this.limiter = Objects.requireNonNull(limiter, "limiter");
        this.trustedProxies = Objects.requireNonNull(trustedProxies, "trustedProxies");
        this.originResolver = Objects.requireNonNull(originResolver, "originResolver");
        this.portalAccess = portalAccess == null ? null : portalAccess.getIfAvailable();
        this.portalChromeLoader = portalChromeLoader == null ? null : portalChromeLoader.getIfAvailable();
    }

    public record RegistrationResponsePayload(
            String clientDataJSON,
            String attestationObject,
            List<String> transports) {}

    public record RegistrationCompleteRequest(
            String label,
            String id,
            String rawId,
            String type,
            RegistrationResponsePayload response) {}

    @GetMapping("/account/settings")
    @NonStudentEndpoint("User account settings")
    public String settings(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        requireUserId(request);
        return "redirect:/account/security";
    }

    @GetMapping("/account/security")
    public String index(
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        long userId = requireUserId(request);
        AuthUser current = TemplateSecurity.currentUser();
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        PasskeyService.DistrictPasskeyPolicy policy = passkeys.loadPolicy(ds);
        List<PasskeyService.PasskeyRow> rows = passkeys.listForUser(ds, userId);
        int activeCount = (int) rows.stream().filter(PasskeyService.PasskeyRow::active).count();
        boolean hasUvPasskey = rows.stream().anyMatch(r -> r.active() && r.userVerifiedCapable());
        boolean secondFactor = current != null && current.secondFactor();
        boolean phishingResistant = hasUvPasskey
                || (current != null && current.method() == AuthMethod.PASSKEY && current.secondFactor());

        boolean totpConfirmed = totp.hasConfirmed(ds, userId);
        int unusedRecovery = passkeys.unusedRecoveryCodeCount(ds, userId);
        boolean canManageDistrict = passkeys.canManageDistrictPasskeys(ds, userId);
        boolean hwRequired = passkeys.isHardwareKeyRequiredForUser(ds, userId);
        boolean allowed = passkeys.isPasskeyEnrollmentAllowedForUser(ds, userId);

        PortalScope portalScope = resolvePortalScope(ds, userId);
        String scopeLabel = portalScope.label();
        String email = current != null ? current.email() : "";
        String methodLabel = authMethodLabel(current == null ? null : current.method());
        String rpId = originResolver.displayRpId(request, tenant);

        List<AccountSecurityPage.PasskeyItem> items = rows.stream()
                .map(AccountSecurityController::toPasskeyItem)
                .toList();
        List<AccountSecurityPage.SecurityEventItem> events = passkeys.recentEventsForUser(ds, userId, 10).stream()
                .map(AccountSecurityController::toEventItem)
                .toList();

        NoticeMessage notice = mapNotice(noticeCode);
        AccountSecurityPage page = new AccountSecurityPage(
                tenant.displayName(),
                scopeLabel,
                PrivacyBlurFilter.isBlurred(request),
                email,
                methodLabel,
                secondFactor,
                phishingResistant,
                totpConfirmed,
                unusedRecovery,
                rpId,
                activeCount,
                policy.maxPasskeysPerUser(),
                allowed,
                hwRequired,
                canManageDistrict,
                notice.text(),
                notice.tone(),
                TemplateSecurity.csrf(),
                items,
                events,
                portalScope.portalOnly(),
                portalScope.studentViewer(),
                portalScope.portalChrome());
        model.addAttribute("page", page);
        return "account/security";
    }

    @PostMapping(value = "/account/security/passkeys/options", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    @NonStudentEndpoint("User passkey registration options")
    public ResponseEntity<Map<String, Object>> registrationOptions(
            HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        long userId = requireUserId(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        if (!limiter.tryAcquire("passkey-register-user", tenant.slug() + ":" + userId, REGISTER_LIMIT)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("error", "Too many registration attempts. Wait a few minutes and try again."));
        }
        WebAuthnOriginResolver.ResolvedOrigin origin;
        try {
            origin = originResolver.resolve(request, tenant);
        } catch (ResponseStatusException e) {
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("error", e.getReason() != null ? e.getReason() : "Invalid request origin."));
        }
        try {
            PasskeyService.RegistrationOptions opts = passkeys.beginRegistration(
                    pools.primaryFor(tenant), tenant.slug(), tenant.displayName(), userId,
                    origin.rpId(), origin.expectedOrigin(), client(request));
            return ResponseEntity.ok(toRegistrationOptionsMap(opts));
        } catch (WebAuthnException e) {
            return ResponseEntity.status(statusOf(e)).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping(
            value = "/account/security/passkeys/register",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    @NonStudentEndpoint("User passkey registration")
    public ResponseEntity<Map<String, Object>> completeRegistration(
            @RequestBody(required = false) RegistrationCompleteRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long userId = requireUserId(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        if (!limiter.tryAcquire("passkey-register-user", tenant.slug() + ":" + userId, REGISTER_LIMIT)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("error", "Too many registration attempts. Wait a few minutes and try again."));
        }
        WebAuthnOriginResolver.ResolvedOrigin origin;
        try {
            origin = originResolver.resolve(request, tenant);
        } catch (ResponseStatusException e) {
            return ResponseEntity.status(e.getStatusCode())
                    .body(Map.of("error", e.getReason() != null ? e.getReason() : "Invalid request origin."));
        }
        if (body == null || body.response() == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "Missing registration response payload."));
        }
        try {
            String rawIdStr = body.rawId() != null && !body.rawId().isBlank() ? body.rawId() : body.id();
            byte[] claimedId = rawIdStr == null || rawIdStr.isBlank()
                    ? null
                    : WebAuthnVerifier.decodeBase64Url(rawIdStr, "id");
            byte[] clientDataJson = WebAuthnVerifier.decodeBase64Url(body.response().clientDataJSON(), "clientDataJSON");
            byte[] attestationObject = WebAuthnVerifier.decodeBase64Url(body.response().attestationObject(), "attestationObject");

            PasskeyService.PasskeyRow created = passkeys.completeRegistration(
                    pools.primaryFor(tenant), tenant.slug(), userId, body.label(),
                    clientDataJson, attestationObject, claimedId, body.response().transports(),
                    origin.rpId(), origin.expectedOrigin(), client(request));

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", created.id());
            result.put("label", created.label());
            result.put("redirectUrl", "/account/security?notice=added");
            return ResponseEntity.status(HttpStatus.CREATED).body(result);
        } catch (WebAuthnException e) {
            return ResponseEntity.status(statusOf(e)).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/account/security/passkeys/{id}/rename")
    @NonStudentEndpoint("User passkey rename")
    public String renameByPath(
            @PathVariable("id") long id,
            @RequestParam(name = "label", defaultValue = "") String label,
            @RequestParam(name = "rowVersion", required = false) String rowVersion,
            HttpServletRequest request,
            HttpServletResponse response) {
        return handleRename(id, label, rowVersion, request, response);
    }

    @PostMapping("/account/security/passkeys/rename")
    @NonStudentEndpoint("User passkey rename")
    public String renameByForm(
            @RequestParam(name = "passkeyId") long passkeyId,
            @RequestParam(name = "label", defaultValue = "") String label,
            @RequestParam(name = "rowVersion", required = false) String rowVersion,
            HttpServletRequest request,
            HttpServletResponse response) {
        return handleRename(passkeyId, label, rowVersion, request, response);
    }

    @PostMapping("/account/security/passkeys/{id}/revoke")
    @NonStudentEndpoint("User passkey revoke")
    public String revokeOwn(
            @PathVariable("id") long id,
            @RequestParam(name = "rowVersion", required = false) String rowVersion,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long userId = requireUserId(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        try {
            passkeys.revokeOwnPasskey(
                    pools.primaryFor(tenant), userId, id, decodeOptionalVersion(rowVersion), client(request));
            return redirect(request, "/account/security?notice=revoked");
        } catch (WebAuthnException e) {
            return redirect(request, "/account/security?notice=" + errorNoticeCode(e));
        }
    }

    private String handleRename(
            long id, String label, String rowVersion, HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        long userId = requireUserId(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        try {
            passkeys.renameOwnPasskey(
                    pools.primaryFor(tenant), userId, id, label, decodeOptionalVersion(rowVersion), client(request));
            return redirect(request, "/account/security?notice=renamed");
        } catch (WebAuthnException e) {
            return redirect(request, "/account/security?notice=" + errorNoticeCode(e));
        }
    }

    private record PortalScope(
            String label, boolean portalOnly, boolean studentViewer, PortalChromeModel portalChrome) {}

    private PortalScope resolvePortalScope(DataSource ds, long userId) {
        if (portalAccess != null && passkeys.activeRoleKeys(ds, userId).isEmpty()) {
            PortalAccessService.PortalHomeView home = portalAccess.resolvePortalHome(ds, userId);
            if (home.hasAccess()) {
                boolean studentViewer = home.primaryRole() == PortalAccessService.ViewerRole.STUDENT;
                String label = studentViewer ? "Student Portal" : "Family Portal";
                PortalChromeModel chrome = portalChromeLoader != null
                        ? portalChromeLoader.fromHome(home, null, PortalChromeModel.TAB_HOME, true, true, true, true, 0)
                        : new PortalChromeModel(
                                label,
                                studentViewer,
                                home.linkedStudents(),
                                null,
                                PortalChromeModel.TAB_HOME,
                                true,
                                true,
                                true,
                                true,
                                0);
                return new PortalScope(label, true, studentViewer, chrome);
            }
        }
        return new PortalScope("District account", false, false, null);
    }

    private static Map<String, Object> toRegistrationOptionsMap(PasskeyService.RegistrationOptions opts) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("challenge", opts.challenge());
        out.put("rp", Map.of("id", opts.rpId(), "name", opts.rpName()));
        out.put("user", Map.of(
                "id", opts.userHandle(),
                "name", opts.userName(),
                "displayName", opts.userDisplayName()));
        out.put("pubKeyCredParams", List.of(
                Map.of("type", "public-key", "alg", CosePublicKey.ALG_ES256),
                Map.of("type", "public-key", "alg", CosePublicKey.ALG_EDDSA),
                Map.of("type", "public-key", "alg", CosePublicKey.ALG_RS256)));
        out.put("timeout", opts.timeoutMs());
        out.put("attestation", "none");
        out.put("excludeCredentials", opts.excludeCredentials().stream()
                .map(c -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("type", "public-key");
                    m.put("id", c.id());
                    if (!c.transports().isEmpty()) {
                        m.put("transports", c.transports());
                    }
                    return m;
                })
                .toList());
        Map<String, Object> selection = new LinkedHashMap<>();
        selection.put("residentKey", "preferred");
        selection.put("requireResidentKey", false);
        selection.put("userVerification", opts.userVerification());
        if (opts.authenticatorAttachment() != null) {
            selection.put("authenticatorAttachment", opts.authenticatorAttachment());
        }
        out.put("authenticatorSelection", selection);
        return out;
    }

    private static AccountSecurityPage.PasskeyItem toPasskeyItem(PasskeyService.PasskeyRow r) {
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
        String rowVersionB64 = r.rowVersion() == null ? "" : Base64.getEncoder().encodeToString(r.rowVersion());
        return new AccountSecurityPage.PasskeyItem(
                r.id(),
                r.label(),
                typeSummary,
                r.userVerifiedCapable(),
                formatInstant(r.createdAt(), "Unknown"),
                formatInstant(r.lastUsedAt(), "Never"),
                r.cloneSuspected(),
                !r.active(),
                revokedBy,
                rowVersionB64);
    }

    private static AccountSecurityPage.SecurityEventItem toEventItem(PasskeyService.AuthEventRow e) {
        String label = switch (e.eventType()) {
            case "passkey_registered" -> "Passkey added";
            case "passkey_sign_in_succeeded" -> "Passkey sign-in";
            case "passkey_sign_in_failed" -> "Passkey sign-in failed";
            case "passkey_step_up_required" -> "Second step requested";
            case "passkey_second_factor_succeeded" -> "Security key second step";
            case "passkey_second_factor_failed" -> "Security key second step failed";
            case "passkey_clone_detected" -> "Clone alert triggered";
            case "passkey_renamed" -> "Passkey renamed";
            case "passkey_revoked" -> "Passkey revoked";
            case "passkey_admin_revoked" -> "Passkey revoked by administrator";
            case "passkey_policy_updated" -> "District passkey policy updated";
            default -> e.eventType();
        };
        String chipClass = switch (e.outcome()) {
            case "succeeded" -> "b3c-chip--ok";
            case "blocked" -> "b3c-chip--alert";
            case "failed", "step_up" -> "b3c-chip--warn";
            default -> "";
        };
        String outcomeLabel = switch (e.outcome()) {
            case "succeeded" -> "Succeeded";
            case "blocked" -> "Blocked";
            case "failed" -> "Failed";
            case "step_up" -> "Step-up";
            case "changed" -> "Changed";
            default -> e.outcome();
        };
        String detail = e.detailSummary() == null || e.detailSummary().isBlank() ? "—" : e.detailSummary();
        return new AccountSecurityPage.SecurityEventItem(
                formatInstant(e.createdAt(), "Unknown"), label, outcomeLabel, chipClass, detail);
    }

    private record NoticeMessage(String text, String tone) {}

    private static NoticeMessage mapNotice(String code) {
        if (code == null || code.isBlank()) {
            return new NoticeMessage(null, "info");
        }
        return switch (code) {
            case "added" -> new NoticeMessage("Passkey added to your account.", "ok");
            case "renamed" -> new NoticeMessage("Passkey label saved.", "ok");
            case "revoked" -> new NoticeMessage("Passkey revoked and can no longer sign in.", "ok");
            case "stale" -> new NoticeMessage("That passkey changed in another tab. Reload and try again.", "warn");
            case "invalid" -> new NoticeMessage("Enter a valid passkey label (1 to 100 characters).", "danger");
            default -> new NoticeMessage(null, "info");
        };
    }

    private static String errorNoticeCode(WebAuthnException e) {
        return switch (e.reason()) {
            case STALE_VERSION -> "stale";
            case INVALID_FORMAT -> "invalid";
            default -> "stale";
        };
    }

    private static HttpStatus statusOf(WebAuthnException e) {
        return switch (e.reason()) {
            case DUPLICATE_CREDENTIAL, STALE_VERSION -> HttpStatus.CONFLICT;
            case FORBIDDEN -> HttpStatus.FORBIDDEN;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            default -> HttpStatus.BAD_REQUEST;
        };
    }

    private static String authMethodLabel(AuthMethod method) {
        if (method == null) {
            return "Active session";
        }
        return switch (method) {
            case PASSKEY -> "Passkey or security key";
            case OIDC -> "District single sign-on (OIDC)";
            case SAML -> "District single sign-on (SAML 2.0)";
            case EMAIL_OTP -> "Email sign-in code";
            case BREAK_GLASS -> "Emergency administrator password";
        };
    }

    static String formatInstant(Instant instant, String fallback) {
        return instant == null ? fallback : UTC_FMT.format(instant);
    }

    static byte[] decodeOptionalVersion(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            return null;
        }
        try {
            return Base64.getDecoder().decode(encoded.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static long requireUserId(HttpServletRequest request) {
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static String redirect(HttpServletRequest request, String path) {
        request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
        return "redirect:" + path;
    }

    private String client(HttpServletRequest request) {
        return ClientAddress.of(request, trustedProxies);
    }
}
