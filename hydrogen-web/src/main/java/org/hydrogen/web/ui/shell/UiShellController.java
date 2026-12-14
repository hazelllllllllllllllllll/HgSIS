package org.hydrogen.web.ui.shell;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

/**
 * Endpoints for the pluggable UI shell gallery, per-user shell preference cookie, district default shell policy, and
 * per-user pinned chrome favorites.
 *
 * <p>Every response carries {@code Cache-Control: private, no-store} and {@code Vary: Cookie}, every {@code POST} is
 * CSRF-protected by Spring Security, and every client-supplied {@code next} / {@code href} path is validated strictly
 * with {@link #localPathOrHome(String)}.
 */
@Controller
@ConditionalOnDataWorkspaceRole
@NonStudentEndpoint(reason = "UI shell and chrome preferences")
public class UiShellController {

    private static final String HOME = "/home";
    private static final int MAX_PATH_LENGTH = 2000;
    private static final Duration SHELL_COOKIE_TTL = Duration.ofDays(365);

    private final UiShellRegistry registry;
    private final UiShellRepository repository;
    private final ShellNavigation navigation;
    private final TenantPoolManager pools;

    public UiShellController(
            UiShellRegistry registry,
            UiShellRepository repository,
            ShellNavigation navigation,
            TenantPoolManager pools) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.repository = Objects.requireNonNull(repository, "repository");
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.pools = Objects.requireNonNull(pools, "pools");
    }

    @GetMapping("/ui/appearance")
    public String appearance(
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        long userId = requireSignedInUser(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        UiShellRepository.DistrictUiSettings settings = repository.loadDistrictSettings(ds);
        UiShell districtDefault = registry.resolveOrDefault(settings.shellId());
        UiShell activeShell = UiShellContext.activeShell();
        if (!settings.allowUserOverride()) {
            activeShell = districtDefault;
        }
        boolean canManageDistrict = navigation.canManageDistrictSettings(ds, userId);
        Notice notice = mapNotice(noticeCode);

        AppearancePage page = new AppearancePage(
                tenant.displayName(),
                PrivacyBlurFilter.isBlurred(request),
                activeShell,
                districtDefault,
                settings.allowUserOverride(),
                canManageDistrict,
                registry.all(),
                notice.text(),
                notice.tone());
        model.addAttribute("page", page);
        return "ui/appearance";
    }

    @PostMapping("/ui/skin")
    public ResponseEntity<Void> selectSkin(
            @RequestParam(name = "shell", defaultValue = "") String shell,
            @RequestParam(name = "next", defaultValue = HOME) String next,
            HttpServletRequest request) {
        TenantDescriptor tenant = TenantContext.current().orElse(null);
        DataSource ds = tenant != null ? pools.primaryFor(tenant) : null;
        UiShellRepository.DistrictUiSettings settings = ds != null
                ? repository.loadDistrictSettings(ds)
                : UiShellRepository.DistrictUiSettings.DEFAULT;

        String target = localPathOrHome(next);
        if (!settings.allowUserOverride()) {
            String lockedTarget = "/ui/appearance".equals(target) ? "/ui/appearance?notice=locked" : target;
            return seeOther(lockedTarget, null);
        }

        Optional<UiShell> resolved = registry.find(shell);
        if (resolved.isEmpty()) {
            String invalidTarget = "/ui/appearance".equals(target) ? "/ui/appearance?notice=invalid" : target;
            return seeOther(invalidTarget, null);
        }

        ResponseCookie cookie = ResponseCookie.from(UiShellFilter.COOKIE_NAME, resolved.get().id())
                .path("/")
                .sameSite("Lax")
                .httpOnly(true)
                .maxAge(SHELL_COOKIE_TTL)
                .build();
        String redirectTarget = "/ui/appearance".equals(target) ? "/ui/appearance?notice=shell_saved" : target;
        return seeOther(redirectTarget, cookie);
    }

    @PostMapping("/ui/appearance/district")
    public ResponseEntity<Void> saveDistrictPolicy(
            @RequestParam(name = "shellId", defaultValue = "") String shellId,
            @RequestParam(name = "allowUserOverride", defaultValue = "false") boolean allowUserOverride,
            HttpServletRequest request) {
        long userId = requireSignedInUser(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        if (!navigation.canManageDistrictSettings(ds, userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing district.settings or roles.edit permission.");
        }

        Optional<UiShell> resolved = registry.find(shellId);
        if (resolved.isEmpty()) {
            return seeOther("/ui/appearance?notice=invalid", null);
        }

        repository.saveDistrictSettings(ds, userId, resolved.get().id(), allowUserOverride);
        return seeOther("/ui/appearance?notice=district_saved", null);
    }

    @PostMapping("/ui/favorites/toggle")
    public ResponseEntity<Void> toggleFavorite(
            @RequestParam(name = "href", defaultValue = "") String href,
            @RequestParam(name = "label", defaultValue = "") String label,
            @RequestParam(name = "area", required = false) String area,
            @RequestParam(name = "next", defaultValue = HOME) String next,
            HttpServletRequest request) {
        long userId = requireSignedInUser(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        String target = localPathOrHome(next);
        if (!isValidLocalPath(href)) {
            return seeOther(target, null);
        }
        String cleanLabel = (label == null || label.isBlank()) ? href.trim() : label.trim();
        repository.toggleFavorite(ds, userId, cleanLabel, href.trim(), area);
        return seeOther(target, null);
    }

    /**
     * Strict local-path validator: must begin with a single {@code /}, never {@code //}, never contain backslashes or
     * ASCII control characters, and stay within 2000 chars. Anything else resolves safely to {@code /home}.
     */
    public static String localPathOrHome(String candidate) {
        return isValidLocalPath(candidate) ? candidate : HOME;
    }

    public static boolean isValidLocalPath(String candidate) {
        if (candidate == null || candidate.isEmpty() || candidate.length() > MAX_PATH_LENGTH) {
            return false;
        }
        if (!candidate.startsWith("/") || candidate.startsWith("//")) {
            return false;
        }
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            if (c == '\\' || c < 0x20 || c == 0x7f) {
                return false;
            }
        }
        return true;
    }

    private static long requireSignedInUser(HttpServletRequest request) {
        Long userId = UiShellContext.resolveSignedInUserId(request);
        if (userId == null || userId <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
        }
        return userId;
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static ResponseEntity<Void> seeOther(String location, ResponseCookie cookie) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(HttpStatus.SEE_OTHER)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.LOCATION, location);
        if (cookie != null) {
            builder.header(HttpHeaders.SET_COOKIE, cookie.toString());
        }
        return builder.build();
    }

    private record Notice(String text, String tone) {}

    private static Notice mapNotice(String code) {
        if (code == null || code.isBlank()) {
            return new Notice(null, "info");
        }
        return switch (code) {
            case "shell_saved" -> new Notice("Your interface shell preference has been updated.", "ok");
            case "district_saved" -> new Notice("District default shell and override policy saved.", "ok");
            case "locked" -> new Notice("Your district has locked the interface shell to the district default.", "warn");
            case "invalid" -> new Notice("Select a registered interface shell.", "danger");
            default -> new Notice(null, "info");
        };
    }
}
