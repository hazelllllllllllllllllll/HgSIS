package org.hydrogen.web.security;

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
import org.hydrogen.domain.auth.K12SsoModels;
import org.hydrogen.domain.auth.K12SsoModels.ConnectionTestResult;
import org.hydrogen.domain.auth.K12SsoModels.ProviderAdminView;
import org.hydrogen.domain.auth.K12SsoModels.ProviderPreset;
import org.hydrogen.domain.auth.K12SsoModels.SaveProviderRequest;
import org.hydrogen.domain.auth.K12SsoProviderService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.UiShellCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import tools.jackson.databind.json.JsonMapper;

/**
 * District administration screen for Identity Providers &amp; K-12 SSO ({@code V077}):
 * RapidIdentity, ClassLink LaunchPad, Clever Instant Login, Google Workspace, Microsoft Entra ID, and Generic OIDC.
 *
 * <p>Strictly guarded by {@link K12SsoProviderService#hasManagePermission(DataSource, long)} (HTTP 403 otherwise).
 * Flash attributes across {@code 303 See Other} redirects are stored as compact JSON / plain {@link String}
 * session attributes so they remain strictly compatible with {@code JsonSessionAttributeCodec}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("District Identity Providers and K-12 SSO administration")
public class DistrictSsoController {

    private static final String PAGE_PATH = "/district/security/sso";
    private static final String EXTRA_CSS = "/css/district_settings.css";

    private static final String FLASH_TEST_RESULT = "sso.providers.testResult";
    private static final String FLASH_TEST_PROVIDER_ID = "sso.providers.testProviderId";
    private static final String FLASH_NOTICE = "sso.providers.notice";
    private static final String FLASH_ERROR = "sso.providers.error";

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);

    private static final Logger log = LoggerFactory.getLogger(DistrictSsoController.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final TenantPoolManager pools;
    private final K12SsoProviderService k12SsoService;
    private final UiShellCache shellCache;

    @Autowired
    public DistrictSsoController(
            TenantPoolManager pools,
            K12SsoProviderService k12SsoService,
            ObjectProvider<UiShellCache> shellCacheProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.k12SsoService = Objects.requireNonNull(k12SsoService, "k12SsoService");
        this.shellCache = shellCacheProvider != null ? shellCacheProvider.getIfAvailable() : null;
    }

    public DistrictSsoController(TenantPoolManager pools, K12SsoProviderService k12SsoService) {
        this(pools, k12SsoService, null);
    }

    @GetMapping("/district/security/sso")
    public String index(
            @RequestParam(name = "editId", required = false) Long editId,
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        List<ProviderAdminView> providers = k12SsoService.listProviders(ctx.ds());
        List<ProviderPreset> presets = k12SsoService.presets();

        ProviderAdminView editProvider = null;
        if (editId != null && editId > 0) {
            for (ProviderAdminView p : providers) {
                if (p.id() == editId.longValue()) {
                    editProvider = p;
                    break;
                }
            }
        }

        ConnectionTestResult testResult = takeSessionJson(request, FLASH_TEST_RESULT, ConnectionTestResult.class);
        Long testProviderId = parseOptionalLong(takeSessionString(request, FLASH_TEST_PROVIDER_ID));
        String flashedNotice = takeSessionString(request, FLASH_NOTICE);
        String notice = flashedNotice != null ? flashedNotice : mapNotice(noticeCode);
        String errorMessage = takeSessionString(request, FLASH_ERROR);

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", PAGE_PATH);
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("providers", providers);
        model.addAttribute("presets", presets);
        model.addAttribute("baseUrl", K12PortalSsoController.requestBaseUrl(request));
        model.addAttribute("testResult", testResult);
        model.addAttribute("testProviderId", testProviderId);
        model.addAttribute("notice", notice);
        model.addAttribute("errorMessage", errorMessage);
        model.addAttribute("editProvider", editProvider);
        return "security/sso_providers";
    }

    @PostMapping("/district/security/sso")
    public View saveProvider(
            @RequestParam(name = "id", required = false) Long id,
            @RequestParam(name = "provider", defaultValue = "") String provider,
            @RequestParam(name = "displayName", defaultValue = "") String displayName,
            @RequestParam(name = "issuerUri", defaultValue = "") String issuerUri,
            @RequestParam(name = "clientId", defaultValue = "") String clientId,
            @RequestParam(name = "clientSecret", defaultValue = "") String clientSecret,
            @RequestParam(name = "clearSecret", defaultValue = "false") boolean clearSecret,
            @RequestParam(name = "scopes", defaultValue = "") String scopes,
            @RequestParam(name = "requireMfaAmr", defaultValue = "false") boolean requireMfaAmr,
            @RequestParam(name = "allowedEmailDomains", defaultValue = "") String allowedEmailDomains,
            @RequestParam(name = "externalDistrictId", defaultValue = "") String externalDistrictId,
            @RequestParam(name = "authorizationUri", defaultValue = "") String authorizationUri,
            @RequestParam(name = "tokenUri", defaultValue = "") String tokenUri,
            @RequestParam(name = "userinfoUri", defaultValue = "") String userinfoUri,
            @RequestParam(name = "sisIdClaim", defaultValue = "") String sisIdClaim,
            @RequestParam(name = "allowStudentPortalSso", defaultValue = "false") boolean allowStudentPortalSso,
            @RequestParam(name = "enabled", defaultValue = "false") boolean enabled,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        SaveProviderRequest req = new SaveProviderRequest(
                id,
                provider,
                displayName,
                issuerUri,
                clientId,
                clientSecret,
                clearSecret,
                scopes,
                requireMfaAmr,
                allowedEmailDomains,
                externalDistrictId,
                authorizationUri,
                tokenUri,
                userinfoUri,
                sisIdClaim,
                allowStudentPortalSso,
                enabled);
        try {
            k12SsoService.saveProvider(ctx.ds(), ctx.tenant().slug(), ctx.userId(), req);
            evictShellCache(ctx.tenant());
            return seeOther(PAGE_PATH + "?notice=saved");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            flashString(request, FLASH_ERROR, cleanMessage(ex, "Unable to save identity provider."));
            String target = (id != null && id > 0) ? PAGE_PATH + "?editId=" + id : PAGE_PATH;
            return seeOther(target);
        }
    }

    @PostMapping("/district/security/sso/{id}/toggle")
    public View toggleProvider(
            @PathVariable("id") long id,
            @RequestParam(name = "enabled", defaultValue = "false") boolean enabled,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        try {
            k12SsoService.toggleProvider(ctx.ds(), ctx.userId(), id, enabled);
            evictShellCache(ctx.tenant());
            return seeOther(PAGE_PATH + "?notice=toggled");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            flashString(request, FLASH_ERROR, cleanMessage(ex, "Unable to update identity provider status."));
            return seeOther(PAGE_PATH);
        }
    }

    @PostMapping("/district/security/sso/{id}/test")
    public View testProvider(
            @PathVariable("id") long id,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        try {
            ConnectionTestResult result = k12SsoService.testProvider(ctx.ds(), id);
            flashJson(request, FLASH_TEST_RESULT, result);
            flashString(request, FLASH_TEST_PROVIDER_ID, String.valueOf(id));
            if (result.ok()) {
                flashString(request, FLASH_NOTICE, result.summary());
            } else {
                flashString(request, FLASH_ERROR, result.summary());
            }
        } catch (IllegalArgumentException | IllegalStateException ex) {
            flashString(request, FLASH_ERROR, cleanMessage(ex, "Identity provider test failed."));
        }
        return seeOther(PAGE_PATH);
    }

    @PostMapping("/district/security/sso/{id}/delete")
    public View deleteProvider(
            @PathVariable("id") long id,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        try {
            k12SsoService.deleteProvider(ctx.ds(), ctx.userId(), id);
            evictShellCache(ctx.tenant());
            return seeOther(PAGE_PATH + "?notice=deleted");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            flashString(request, FLASH_ERROR, cleanMessage(ex, "Unable to delete identity provider."));
            return seeOther(PAGE_PATH);
        }
    }

    /** Formats a UTC timestamp in district time for the SSO provider administration table. */
    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "\u2014";
        }
        return TS_FMT.format(instant.atZone(ZoneId.of("America/Detroit")));
    }

    // ---- Authorization & Session-Safe Flash Helpers ----------------------------------------------------

    private Context authorize(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Number num) || num.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to manage identity providers.");
        }
        long userId = num.longValue();
        DataSource ds = pools.primaryFor(tenant);
        if (!k12SsoService.hasManagePermission(ds, userId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Missing permission: " + K12SsoModels.PERM_SSO_PROVIDERS_MANAGE);
        }
        return new Context(tenant, ds, userId);
    }

    private void evictShellCache(TenantDescriptor tenant) {
        if (shellCache != null && tenant != null && tenant.slug() != null) {
            shellCache.evictDistrict(tenant.slug());
        }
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
            case "saved" -> "Identity provider saved. Changes take effect immediately on the district sign-in page.";
            case "toggled" -> "Identity provider status updated.";
            case "deleted" -> "Identity provider removed.";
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

    private static void flashJson(HttpServletRequest request, String key, Object value) {
        if (value == null) {
            return;
        }
        try {
            request.getSession(true).setAttribute(key, JSON.writeValueAsString(value));
        } catch (RuntimeException ex) {
            log.warn("Unable to serialize SSO flash attribute {}: {}", key, ex.getMessage());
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

    private static <T> T takeSessionJson(HttpServletRequest request, String key, Class<T> type) {
        String raw = takeSessionString(request, key);
        if (raw == null) {
            return null;
        }
        try {
            return JSON.readValue(raw, type);
        } catch (RuntimeException ex) {
            log.warn("Unable to deserialize SSO flash attribute {}: {}", key, ex.getMessage());
            return null;
        }
    }

    private static Long parseOptionalLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(raw.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long userId) {}
}
