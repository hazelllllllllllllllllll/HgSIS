package org.hydrogen.web.ui.shell;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Bounded, short-TTL, tenant-partitioned in-memory cache for read-mostly UI shell metadata:
 * district shell settings, district branding/terminology, per-user permission-filtered navigation,
 * per-user pinned favorites, and per-user accessible school scope.
 *
 * <p>Every cache key is strictly scoped by normalized district tenant slug so multi-tenant districts
 * never share entries. Student PII and rendered HTML are never stored here. When no tenant is active
 * (e.g. isolated unit tests without {@link TenantContext}) or caching is disabled, all reads bypass
 * the cache and invoke the loader directly.
 */
@Component
@ConditionalOnDataWorkspaceRole
public class UiShellCache {

    static final Duration DEFAULT_DISTRICT_TTL = Duration.ofSeconds(30);
    static final Duration DEFAULT_USER_TTL = Duration.ofSeconds(20);
    static final int DEFAULT_MAX_ENTRIES = 4_096;

    private enum Category {
        DISTRICT_SETTINGS,
        DISTRICT_BRANDING,
        NAVIGATION,
        FAVORITES,
        ACCESSIBLE_SCHOOLS
    }

    private record CacheKey(Category category, String tenantKey, long userId) {}

    private record CacheEntry<T>(T value, Instant expiresAt) {
        boolean isExpired(Instant now) {
            return !now.isBefore(expiresAt);
        }
    }

    private final Clock clock;
    private final Duration districtTtl;
    private final Duration userTtl;
    private final int maxEntries;
    private final boolean enabled;
    private final ConcurrentHashMap<CacheKey, CacheEntry<?>> entries = new ConcurrentHashMap<>();

    public UiShellCache() {
        this(true);
    }

    @Autowired
    public UiShellCache(@Value("${hydrogen.ui.shell-cache.enabled:true}") boolean enabled) {
        this(Clock.systemUTC(), DEFAULT_DISTRICT_TTL, DEFAULT_USER_TTL, DEFAULT_MAX_ENTRIES, enabled);
    }

    UiShellCache(Clock clock, Duration districtTtl, Duration userTtl) {
        this(clock, districtTtl, userTtl, DEFAULT_MAX_ENTRIES, true);
    }

    UiShellCache(Clock clock, Duration districtTtl, Duration userTtl, int maxEntries) {
        this(clock, districtTtl, userTtl, maxEntries, true);
    }

    UiShellCache(Clock clock, Duration districtTtl, Duration userTtl, int maxEntries, boolean enabled) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtTtl = Objects.requireNonNull(districtTtl, "districtTtl");
        this.userTtl = Objects.requireNonNull(userTtl, "userTtl");
        this.maxEntries = Math.max(0, maxEntries);
        this.enabled = enabled;
    }

    /** Returns the normalized active tenant slug from {@link TenantContext}, or {@code null} when unbound. */
    public static String currentTenantKey() {
        return TenantContext.current()
                .map(TenantDescriptor::slug)
                .map(UiShellCache::normalizeTenant)
                .orElse(null);
    }

    public UiShellRepository.DistrictUiSettings getOrLoadDistrictSettings(
            String tenantKey, Supplier<UiShellRepository.DistrictUiSettings> loader) {
        return getOrLoad(Category.DISTRICT_SETTINGS, tenantKey, 0L, districtTtl, loader);
    }

    public UiShellRepository.DistrictBranding getOrLoadDistrictBranding(
            String tenantKey, Supplier<UiShellRepository.DistrictBranding> loader) {
        return getOrLoad(Category.DISTRICT_BRANDING, tenantKey, 0L, districtTtl, loader);
    }

    public ShellNavigation.NavigationView getOrLoadNavigation(
            String tenantKey, long userId, Supplier<ShellNavigation.NavigationView> loader) {
        if (userId <= 0) {
            return loader.get();
        }
        return getOrLoad(Category.NAVIGATION, tenantKey, userId, userTtl, loader);
    }

    public List<UiShellRepository.UserFavorite> getOrLoadFavorites(
            String tenantKey, long userId, Supplier<List<UiShellRepository.UserFavorite>> loader) {
        if (userId <= 0) {
            return loader.get();
        }
        return getOrLoad(Category.FAVORITES, tenantKey, userId, userTtl, () -> {
            List<UiShellRepository.UserFavorite> loaded = loader.get();
            return loaded == null ? null : List.copyOf(loaded);
        });
    }

    public List<UiShellContext.ScopeSchool> getOrLoadAccessibleSchools(
            String tenantKey, long userId, Supplier<List<UiShellContext.ScopeSchool>> loader) {
        if (userId <= 0) {
            return loader.get();
        }
        return getOrLoad(Category.ACCESSIBLE_SCHOOLS, tenantKey, userId, userTtl, () -> {
            List<UiShellContext.ScopeSchool> loaded = loader.get();
            return loaded == null ? null : List.copyOf(loaded);
        });
    }

    /**
     * Evicts district settings, branding, and all navigation and accessible-school entries for {@code tenantKey}
     * so branding, terminology, school, shell policy, or module changes take effect immediately.
     */
    public void evictDistrict(String tenantKey) {
        String normalized = normalizeTenant(tenantKey);
        if (normalized == null) {
            return;
        }
        entries.keySet().removeIf(k -> k.tenantKey().equals(normalized) && k.category() != Category.FAVORITES);
    }

    /** Evicts cached pinned favorites for one user within {@code tenantKey}. */
    public void evictUserFavorites(String tenantKey, long userId) {
        String normalized = normalizeTenant(tenantKey);
        if (normalized == null || userId <= 0) {
            return;
        }
        entries.remove(new CacheKey(Category.FAVORITES, normalized, userId));
    }

    /**
     * Evicts all per-user navigation and accessible-school entries for {@code tenantKey}
     * when roles, permissions, or role assignments change.
     */
    public void evictDistrictNavigation(String tenantKey) {
        String normalized = normalizeTenant(tenantKey);
        if (normalized == null) {
            return;
        }
        entries.keySet().removeIf(k -> k.tenantKey().equals(normalized)
                && (k.category() == Category.NAVIGATION || k.category() == Category.ACCESSIBLE_SCHOOLS));
    }

    /** Removes every cached entry across all tenants (intended for tests). */
    public void clearAll() {
        entries.clear();
    }

    int size() {
        return entries.size();
    }

    @SuppressWarnings("unchecked")
    private <T> T getOrLoad(Category category, String tenantKey, long userId, Duration ttl, Supplier<T> loader) {
        Objects.requireNonNull(loader, "loader");
        String normalized = normalizeTenant(tenantKey);
        if (!enabled || normalized == null || maxEntries <= 0 || ttl.isZero() || ttl.isNegative()) {
            return loader.get();
        }

        CacheKey key = new CacheKey(category, normalized, userId);
        Instant now = clock.instant();
        CacheEntry<T> existing = (CacheEntry<T>) entries.get(key);
        if (existing != null) {
            if (!existing.isExpired(now)) {
                return existing.value();
            }
            entries.remove(key, existing);
        }

        T loaded = loader.get();
        if (loaded != null) {
            Instant writeTime = clock.instant();
            enforceCapacity(writeTime);
            entries.put(key, new CacheEntry<>(loaded, writeTime.plus(ttl)));
        }
        return loaded;
    }

    private void enforceCapacity(Instant now) {
        if (entries.size() < maxEntries) {
            return;
        }
        entries.entrySet().removeIf(e -> e.getValue().isExpired(now));
        if (entries.size() < maxEntries) {
            return;
        }
        int targetSize = Math.max(0, maxEntries - Math.max(1, maxEntries / 8));
        var it = entries.entrySet().iterator();
        while (entries.size() > targetSize && it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    private static String normalizeTenant(String tenantKey) {
        if (tenantKey == null || tenantKey.isBlank()) {
            return null;
        }
        return tenantKey.trim().toLowerCase(Locale.ROOT);
    }
}
