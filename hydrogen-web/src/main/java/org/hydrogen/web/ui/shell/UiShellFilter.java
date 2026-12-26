package org.hydrogen.web.ui.shell;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Resolves the active {@link UiShell} and district override policy on the server before the first byte of HTML renders,
 * right after {@code DistrictRoutingFilter} (+10) and {@code PrivacyBlurFilter} (+20).
 *
 * <p>Static assets, API endpoints, {@code /healthz}, and {@code /favicon.ico} are skipped completely so they incur zero
 * database or session work.
 */
@Component
@ConditionalOnDataWorkspaceRole
@Order(Ordered.HIGHEST_PRECEDENCE + 25)
public class UiShellFilter extends OncePerRequestFilter {

    public static final String COOKIE_NAME = "hydrogen_ui_shell";

    private final UiShellRegistry registry;
    private final UiShellRepository repository;
    private final ShellNavigation navigation;
    private final TenantPoolManager pools;
    private final UiShellCache cache;

    @Autowired
    public UiShellFilter(
            UiShellRegistry registry,
            UiShellRepository repository,
            ShellNavigation navigation,
            ObjectProvider<TenantPoolManager> poolsProvider,
            ObjectProvider<UiShellCache> cacheProvider) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.repository = Objects.requireNonNull(repository, "repository");
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.pools = poolsProvider != null ? poolsProvider.getIfAvailable() : null;
        this.cache = cacheProvider != null ? cacheProvider.getIfAvailable() : null;
    }

    public UiShellFilter(
            UiShellRegistry registry,
            UiShellRepository repository,
            ShellNavigation navigation,
            ObjectProvider<TenantPoolManager> poolsProvider) {
        this(registry, repository, navigation, poolsProvider, null);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (path != null && contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        if (path == null) {
            return false;
        }
        return path.startsWith("/css/")
                || path.startsWith("/js/")
                || path.startsWith("/img/")
                || path.startsWith("/branding/")
                || path.startsWith("/api/")
                || "/healthz".equals(path)
                || "/favicon.ico".equals(path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Optional<TenantDescriptor> tenantOpt = TenantContext.current();
        TenantDescriptor tenant = tenantOpt.orElse(null);
        DataSource ds = (tenant != null && pools != null) ? pools.primaryFor(tenant) : null;

        UiShellRepository.DistrictUiSettings settings = ds != null
                ? repository.loadDistrictSettings(ds)
                : UiShellRepository.DistrictUiSettings.DEFAULT;
        UiShellRepository.DistrictBranding branding = ds != null
                ? repository.loadDistrictBranding(ds)
                : UiShellRepository.DistrictBranding.DEFAULT;

        UiShell districtDefault = registry.resolveOrDefault(settings.shellId());
        UiShell activeShell = districtDefault;
        if (settings.allowUserOverride()) {
            String cookieValue = UiShellContext.readShellCookie(request);
            if (cookieValue != null) {
                activeShell = registry.find(cookieValue).orElse(districtDefault);
            }
        }

        UiShellContext.RequestState state = new UiShellContext.RequestState(
                activeShell,
                districtDefault,
                settings.allowUserOverride(),
                branding,
                registry.all(),
                navigation,
                repository,
                pools,
                tenant,
                request,
                cache);
        request.setAttribute(UiShellContext.STATE_ATTRIBUTE, state);
        chain.doFilter(request, response);
    }
}
