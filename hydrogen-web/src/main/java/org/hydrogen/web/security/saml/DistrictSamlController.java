package org.hydrogen.web.security.saml;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.saml.SamlIdpConfigService;
import org.hydrogen.domain.auth.saml.SamlIdpModels;
import org.hydrogen.domain.auth.saml.SamlIdpModels.SamlIdpView;
import org.hydrogen.domain.auth.saml.SamlIdpModels.SaveSamlIdpRequest;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.UiShellCache;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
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
import org.springframework.web.servlet.view.RedirectView;

/**
 * District administration screen for Multi-Tenant SAML 2.0 Service Provider Identity Providers ({@code V084}).
 *
 * <p>Strictly guarded by {@link SamlIdpConfigService#canManageSaml(DataSource, long)} (HTTP 403 otherwise).
 * Flash messages across {@code 303 See Other} redirects are stored as plain {@link String} session attributes
 * so they remain strictly compatible with {@code JsonSessionAttributeCodec}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint(reason = "District SAML 2.0 Service Provider identity provider administration")
public class DistrictSamlController {

    private static final String PAGE_PATH = "/district/security/saml";
    private static final String EXTRA_CSS = "/css/district_settings.css";

    private static final String FLASH_NOTICE = "saml.providers.notice";
    private static final String FLASH_ERROR = "saml.providers.error";

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);

    private final TenantPoolManager pools;
    private final SamlIdpConfigService samlService;
    private final TenantRelyingPartyRegistrationRepository samlRegistrations;
    private final UiShellCache shellCache;

    @Autowired
    public DistrictSamlController(
            TenantPoolManager pools,
            SamlIdpConfigService samlService,
            ObjectProvider<TenantRelyingPartyRegistrationRepository> samlRegistrationsProvider,
            ObjectProvider<UiShellCache> shellCacheProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.samlService = Objects.requireNonNull(samlService, "samlService");
        this.samlRegistrations = samlRegistrationsProvider != null
                ? samlRegistrationsProvider.getIfAvailable()
                : null;
        this.shellCache = shellCacheProvider != null ? shellCacheProvider.getIfAvailable() : null;
    }

    public DistrictSamlController(TenantPoolManager pools, SamlIdpConfigService samlService) {
        this(pools, samlService, null, null);
    }

    @GetMapping("/district/security/saml")
    @NonStudentEndpoint(reason = "Render district SAML 2.0 identity provider administration screen")
    public String index(
            @RequestParam(name = "editId", required = false) Long editId,
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        List<SamlIdpView> providers = samlService.listProviders(ctx.ds());

        SamlIdpView editProvider = null;
        if (editId != null && editId > 0) {
            for (SamlIdpView p : providers) {
                if (p.id() == editId.longValue()) {
                    editProvider = p;
                    break;
                }
            }
        }

        String flashedNotice = takeSessionString(request, FLASH_NOTICE);
        String notice = flashedNotice != null ? flashedNotice : mapNotice(noticeCode);
        String errorMessage = takeSessionString(request, FLASH_ERROR);

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", PAGE_PATH);
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("providers", providers);
        model.addAttribute("baseUrl", displayBaseUrl(request));
        model.addAttribute("notice", notice);
        model.addAttribute("errorMessage", errorMessage);
        model.addAttribute("editProvider", editProvider);
        return "security/saml_providers";
    }

    @PostMapping("/district/security/saml")
    @NonStudentEndpoint(reason = "Create or update district SAML 2.0 identity provider configuration")
    public View saveProvider(
            @RequestParam(name = "id", required = false) Long id,
            @RequestParam(name = "registrationSlug", defaultValue = "") String registrationSlug,
            @RequestParam(name = "displayName", defaultValue = "") String displayName,
            @RequestParam(name = "idpEntityId", defaultValue = "") String idpEntityId,
            @RequestParam(name = "idpSsoUrl", defaultValue = "") String idpSsoUrl,
            @RequestParam(name = "idpMetadataXml", defaultValue = "") String idpMetadataXml,
            @RequestParam(name = "idpX509CertPem", defaultValue = "") String idpX509CertPem,
            @RequestParam(name = "nameIdFormat", defaultValue = "") String nameIdFormat,
            @RequestParam(name = "emailAttributeName", defaultValue = "") String emailAttributeName,
            @RequestParam(name = "sisIdAttributeName", defaultValue = "") String sisIdAttributeName,
            @RequestParam(name = "wantAssertionsSigned", defaultValue = "false") boolean wantAssertionsSigned,
            @RequestParam(name = "requireSignedResponses", defaultValue = "false") boolean requireSignedResponses,
            @RequestParam(name = "allowStudentPortalSso", defaultValue = "false") boolean allowStudentPortalSso,
            @RequestParam(name = "allowedEmailDomains", defaultValue = "") String allowedEmailDomains,
            @RequestParam(name = "enabled", defaultValue = "false") boolean enabled,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        SaveSamlIdpRequest req = new SaveSamlIdpRequest(
                id,
                registrationSlug,
                displayName,
                idpEntityId,
                idpSsoUrl,
                idpMetadataXml,
                idpX509CertPem,
                nameIdFormat,
                emailAttributeName,
                sisIdAttributeName,
                wantAssertionsSigned,
                requireSignedResponses,
                allowStudentPortalSso,
                allowedEmailDomains,
                enabled);
        try {
            samlService.saveProvider(
                    ctx.ds(),
                    ctx.tenant().slug(),
                    ctx.userId(),
                    req,
                    resolvePublicBaseUrl(request));
            evictCaches(ctx.tenant());
            return seeOther(PAGE_PATH + "?notice=saved");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            flashString(request, FLASH_ERROR, cleanMessage(ex, "Unable to save SAML 2.0 identity provider."));
            String target = (id != null && id > 0) ? PAGE_PATH + "?editId=" + id : PAGE_PATH;
            return seeOther(target);
        }
    }

    @PostMapping("/district/security/saml/{id}/rotate-cert")
    @NonStudentEndpoint(reason = "Rotate SAML 2.0 Service Provider RSA-2048 signing certificate")
    public View rotateCertificate(
            @PathVariable("id") long id,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        try {
            samlService.rotateSpKeypair(
                    ctx.ds(),
                    ctx.tenant().slug(),
                    ctx.userId(),
                    id,
                    resolvePublicBaseUrl(request));
            evictCaches(ctx.tenant());
            return seeOther(PAGE_PATH + "?notice=rotated");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            flashString(request, FLASH_ERROR, cleanMessage(ex, "Unable to rotate SAML Service Provider certificate."));
            return seeOther(PAGE_PATH);
        }
    }

    @PostMapping("/district/security/saml/{id}/toggle")
    @NonStudentEndpoint(reason = "Enable or disable a district SAML 2.0 identity provider")
    public View toggleProvider(
            @PathVariable("id") long id,
            @RequestParam(name = "enabled", defaultValue = "false") boolean enabled,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        try {
            samlService.setEnabled(ctx.ds(), ctx.userId(), id, enabled);
            evictCaches(ctx.tenant());
            return seeOther(PAGE_PATH + "?notice=toggled");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            flashString(request, FLASH_ERROR, cleanMessage(ex, "Unable to update SAML identity provider status."));
            return seeOther(PAGE_PATH);
        }
    }

    /** Formats a UTC timestamp in district time for the SAML administration list. */
    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "\u2014";
        }
        return TS_FMT.format(instant.atZone(ZoneId.of("America/Detroit")));
    }

    /** Renders a compact colon-delimited SHA-256 fingerprint preview for UI tables. */
    public static String shortFingerprint(String sha256Hex) {
        if (sha256Hex == null || sha256Hex.isBlank()) {
            return "\u2014";
        }
        String clean = sha256Hex.trim().toUpperCase(Locale.ROOT);
        if (clean.length() <= 16) {
            return clean;
        }
        return clean.substring(0, 8) + "\u2026" + clean.substring(clean.length() - 8);
    }

    // ---- Authorization & Session-Safe Helpers ----------------------------------------------------------

    private Context authorize(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Number num) || num.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to manage SAML 2.0 providers.");
        }
        long userId = num.longValue();
        DataSource ds = pools.primaryFor(tenant);
        if (!samlService.canManageSaml(ds, userId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Missing permission: " + SamlIdpModels.PERM_SAML_MANAGE);
        }
        return new Context(tenant, ds, userId);
    }

    private void evictCaches(TenantDescriptor tenant) {
        if (tenant == null || tenant.slug() == null) {
            return;
        }
        if (samlRegistrations != null) {
            samlRegistrations.evictDistrict(tenant.slug());
        }
        if (shellCache != null) {
            shellCache.evictDistrict(tenant.slug());
        }
    }

    private static String resolvePublicBaseUrl(HttpServletRequest request) {
        String safe = TenantRelyingPartyRegistrationRepository.safePublicBaseUrl(request);
        if (safe != null) {
            return safe;
        }
        String host = request.getServerName();
        if (host == null || host.isBlank()) {
            return null;
        }
        int port = request.getServerPort();
        StringBuilder sb = new StringBuilder("https://").append(host);
        if (port > 0 && port != 80 && port != 443) {
            sb.append(':').append(port);
        }
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && !"/".equals(ctx)) {
            sb.append(ctx);
        }
        return sb.toString();
    }

    private static String displayBaseUrl(HttpServletRequest request) {
        String scheme = request.getScheme();
        String host = request.getServerName();
        int port = request.getServerPort();
        boolean isDefault = ("https".equalsIgnoreCase(scheme) && port == 443)
                || ("http".equalsIgnoreCase(scheme) && port == 80);
        StringBuilder sb = new StringBuilder(scheme).append("://").append(host);
        if (!isDefault && port > 0) {
            sb.append(':').append(port);
        }
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && !"/".equals(ctx)) {
            sb.append(ctx);
        }
        return sb.toString();
    }

    private static View seeOther(String target) {
        RedirectView view = new RedirectView(target, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static String mapNotice(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code) {
            case "saved" -> "SAML 2.0 identity provider saved. SP metadata and sign-in availability are updated immediately.";
            case "rotated" -> "Service Provider signing certificate rotated. Re-upload or refresh SP metadata in your identity provider.";
            case "toggled" -> "SAML 2.0 identity provider status updated.";
            default -> null;
        };
    }

    private static String cleanMessage(Exception ex, String fallback) {
        String msg = ex != null ? ex.getMessage() : null;
        return (msg != null && !msg.isBlank()) ? msg : fallback;
    }

    private static void flashString(HttpServletRequest request, String key, String value) {
        if (value != null && !value.isBlank()) {
            request.getSession(true).setAttribute(key, value);
        }
    }

    private static String takeSessionString(HttpServletRequest request, String key) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object val = session.getAttribute(key);
        if (val != null) {
            session.removeAttribute(key);
        }
        return val instanceof String s && !s.isBlank() ? s : null;
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long userId) {}
}
