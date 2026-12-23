package org.hydrogen.web.ui.shell;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.ServletContext;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.hydrogen.web.ui.StaticResourceCachingConfig;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.http.CacheControl;
import org.springframework.mock.web.MockServletContext;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.handler.AbstractHandlerMapping;
import org.springframework.web.servlet.handler.SimpleUrlHandlerMapping;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;

/**
 * Pure unit tests for server-side UI shell caching ({@link UiShellCache}) and browser static-asset
 * caching headers ({@link StaticResourceCachingConfig}).
 */
class ShellSpeedupTest {

    private static final Instant T0 = Instant.parse("2026-12-15T15:00:00Z");

    @Test
    void cacheHitSkipsLoaderWithinTtlAndReloadsAfterExpiration() {
        MutableClock clock = new MutableClock(T0);
        UiShellCache cache = new UiShellCache(clock, Duration.ofSeconds(30), Duration.ofSeconds(20));

        AtomicInteger settingsLoads = new AtomicInteger();
        var s1 = cache.getOrLoadDistrictSettings("district-a", () -> {
            int n = settingsLoads.incrementAndGet();
            return new UiShellRepository.DistrictUiSettings(n == 1 ? "orbit" : "hydrogen", true, 1L, null);
        });
        assertThat(s1.shellId()).isEqualTo("orbit");
        assertThat(settingsLoads.get()).isEqualTo(1);

        // Within 30s district TTL: hit skips loader.
        clock.advance(Duration.ofSeconds(29));
        var s2 = cache.getOrLoadDistrictSettings("district-a", () -> {
            settingsLoads.incrementAndGet();
            return new UiShellRepository.DistrictUiSettings("hydrogen", false, 1L, null);
        });
        assertThat(s2).isEqualTo(s1);
        assertThat(settingsLoads.get()).isEqualTo(1);

        // At 30s district TTL: expired, reloads fresh value.
        clock.advance(Duration.ofSeconds(1));
        var s3 = cache.getOrLoadDistrictSettings("district-a", () -> {
            settingsLoads.incrementAndGet();
            return new UiShellRepository.DistrictUiSettings("hydrogen", false, 2L, null);
        });
        assertThat(s3.shellId()).isEqualTo("hydrogen");
        assertThat(s3.allowUserOverride()).isFalse();
        assertThat(settingsLoads.get()).isEqualTo(2);

        // User-scoped entry expires at 20s user TTL.
        AtomicInteger navLoads = new AtomicInteger();
        var nav1 = cache.getOrLoadNavigation("district-a", 42L, () -> {
            navLoads.incrementAndGet();
            return new ShellNavigation.NavigationView(List.of(), List.of(), List.of(), true, false, true, false);
        });
        clock.advance(Duration.ofSeconds(19));
        var nav2 = cache.getOrLoadNavigation("district-a", 42L, () -> {
            navLoads.incrementAndGet();
            return new ShellNavigation.NavigationView(List.of(), List.of(), List.of(), false, false, false, false);
        });
        assertThat(nav2).isEqualTo(nav1);
        assertThat(navLoads.get()).isEqualTo(1);

        clock.advance(Duration.ofSeconds(1));
        var nav3 = cache.getOrLoadNavigation("district-a", 42L, () -> {
            navLoads.incrementAndGet();
            return new ShellNavigation.NavigationView(List.of(), List.of(), List.of(), false, true, false, false);
        });
        assertThat(nav3.canViewOutreach()).isTrue();
        assertThat(navLoads.get()).isEqualTo(2);
    }

    @Test
    void strictTenantIsolationPreventsCrossDistrictContamination() {
        MutableClock clock = new MutableClock(T0);
        UiShellCache cache = new UiShellCache(clock, Duration.ofSeconds(30), Duration.ofSeconds(20));

        // District settings & branding
        var settingsA = cache.getOrLoadDistrictSettings("district-a",
                () -> new UiShellRepository.DistrictUiSettings("orbit", true, 1L, null));
        var settingsB = cache.getOrLoadDistrictSettings("district-b",
                () -> new UiShellRepository.DistrictUiSettings("hydrogen", false, 2L, null));
        assertThat(settingsA.shellId()).isEqualTo("orbit");
        assertThat(settingsB.shellId()).isEqualTo("hydrogen");

        var brandingA = cache.getOrLoadDistrictBranding("district-a",
                () -> new UiShellRepository.DistrictBranding("Oakridge Schools", "indigo"));
        var brandingB = cache.getOrLoadDistrictBranding("district-b",
                () -> new UiShellRepository.DistrictBranding("Riverdale Public", "emerald"));
        assertThat(brandingA.displayName()).isEqualTo("Oakridge Schools");
        assertThat(brandingB.displayName()).isEqualTo("Riverdale Public");

        // Same userId = 1L in both districts must stay isolated for navigation, favorites, and schools.
        var navA = cache.getOrLoadNavigation("district-a", 1L,
                () -> new ShellNavigation.NavigationView(List.of(), List.of(), List.of(), true, true, true, true));
        var navB = cache.getOrLoadNavigation("district-b", 1L,
                () -> new ShellNavigation.NavigationView(List.of(), List.of(), List.of(), false, false, false, false));
        assertThat(navA.canManageDistrictSettings()).isTrue();
        assertThat(navB.canManageDistrictSettings()).isFalse();

        var favA = cache.getOrLoadFavorites("district-a", 1L,
                () -> List.of(new UiShellRepository.UserFavorite(1L, 1L, "Students", "/students", "Enrollment", null)));
        var favB = cache.getOrLoadFavorites("district-b", 1L,
                () -> List.of(new UiShellRepository.UserFavorite(2L, 1L, "Attendance", "/attendance/clerk", "Daily", null)));
        assertThat(favA).extracting(UiShellRepository.UserFavorite::href).containsExactly("/students");
        assertThat(favB).extracting(UiShellRepository.UserFavorite::href).containsExactly("/attendance/clerk");

        var schoolsA = cache.getOrLoadAccessibleSchools("district-a", 1L,
                () -> List.of(new UiShellContext.ScopeSchool(10L, "Oakridge High")));
        var schoolsB = cache.getOrLoadAccessibleSchools("district-b", 1L,
                () -> List.of(new UiShellContext.ScopeSchool(20L, "Riverdale Elementary")));
        assertThat(schoolsA).extracting(UiShellContext.ScopeSchool::name).containsExactly("Oakridge High");
        assertThat(schoolsB).extracting(UiShellContext.ScopeSchool::name).containsExactly("Riverdale Elementary");
    }

    @Test
    void targetedEvictionClearsOnlyTargetedTenantAndCategory() {
        MutableClock clock = new MutableClock(T0);
        UiShellCache cache = new UiShellCache(clock, Duration.ofSeconds(30), Duration.ofSeconds(20));

        AtomicInteger settingsA = new AtomicInteger();
        AtomicInteger settingsB = new AtomicInteger();
        AtomicInteger brandingA = new AtomicInteger();
        AtomicInteger brandingB = new AtomicInteger();
        AtomicInteger navA = new AtomicInteger();
        AtomicInteger navB = new AtomicInteger();
        AtomicInteger schoolsA = new AtomicInteger();
        AtomicInteger schoolsB = new AtomicInteger();
        AtomicInteger favA1 = new AtomicInteger();
        AtomicInteger favA2 = new AtomicInteger();
        AtomicInteger favB1 = new AtomicInteger();

        // Warm both tenants
        cache.getOrLoadDistrictSettings("district-a", () -> {
            settingsA.incrementAndGet();
            return UiShellRepository.DistrictUiSettings.DEFAULT;
        });
        cache.getOrLoadDistrictSettings("district-b", () -> {
            settingsB.incrementAndGet();
            return UiShellRepository.DistrictUiSettings.DEFAULT;
        });
        cache.getOrLoadDistrictBranding("district-a", () -> {
            brandingA.incrementAndGet();
            return UiShellRepository.DistrictBranding.DEFAULT;
        });
        cache.getOrLoadDistrictBranding("district-b", () -> {
            brandingB.incrementAndGet();
            return UiShellRepository.DistrictBranding.DEFAULT;
        });
        cache.getOrLoadNavigation("district-a", 1L, () -> {
            navA.incrementAndGet();
            return ShellNavigation.baseline();
        });
        cache.getOrLoadNavigation("district-b", 1L, () -> {
            navB.incrementAndGet();
            return ShellNavigation.baseline();
        });
        cache.getOrLoadAccessibleSchools("district-a", 1L, () -> {
            schoolsA.incrementAndGet();
            return List.of(new UiShellContext.ScopeSchool(1L, "School A"));
        });
        cache.getOrLoadAccessibleSchools("district-b", 1L, () -> {
            schoolsB.incrementAndGet();
            return List.of(new UiShellContext.ScopeSchool(2L, "School B"));
        });
        cache.getOrLoadFavorites("district-a", 1L, () -> {
            favA1.incrementAndGet();
            return List.of();
        });
        cache.getOrLoadFavorites("district-a", 2L, () -> {
            favA2.incrementAndGet();
            return List.of();
        });
        cache.getOrLoadFavorites("district-b", 1L, () -> {
            favB1.incrementAndGet();
            return List.of();
        });

        // 1. evictUserFavorites clears only (district-a, user 1)
        cache.evictUserFavorites("district-a", 1L);
        cache.getOrLoadFavorites("district-a", 1L, () -> {
            favA1.incrementAndGet();
            return List.of();
        });
        cache.getOrLoadFavorites("district-a", 2L, () -> {
            favA2.incrementAndGet();
            return List.of();
        });
        cache.getOrLoadFavorites("district-b", 1L, () -> {
            favB1.incrementAndGet();
            return List.of();
        });
        assertThat(favA1.get()).isEqualTo(2);
        assertThat(favA2.get()).isEqualTo(1);
        assertThat(favB1.get()).isEqualTo(1);

        // 2. evictDistrictNavigation clears only district-a nav & accessibleSchools (not settings, branding, or district-b)
        cache.evictDistrictNavigation("district-a");
        cache.getOrLoadNavigation("district-a", 1L, () -> {
            navA.incrementAndGet();
            return ShellNavigation.baseline();
        });
        cache.getOrLoadAccessibleSchools("district-a", 1L, () -> {
            schoolsA.incrementAndGet();
            return List.of(new UiShellContext.ScopeSchool(1L, "School A"));
        });
        cache.getOrLoadDistrictSettings("district-a", () -> {
            settingsA.incrementAndGet();
            return UiShellRepository.DistrictUiSettings.DEFAULT;
        });
        cache.getOrLoadDistrictBranding("district-a", () -> {
            brandingA.incrementAndGet();
            return UiShellRepository.DistrictBranding.DEFAULT;
        });
        cache.getOrLoadNavigation("district-b", 1L, () -> {
            navB.incrementAndGet();
            return ShellNavigation.baseline();
        });
        cache.getOrLoadAccessibleSchools("district-b", 1L, () -> {
            schoolsB.incrementAndGet();
            return List.of(new UiShellContext.ScopeSchool(2L, "School B"));
        });
        assertThat(navA.get()).isEqualTo(2);
        assertThat(schoolsA.get()).isEqualTo(2);
        assertThat(settingsA.get()).isEqualTo(1);
        assertThat(brandingA.get()).isEqualTo(1);
        assertThat(navB.get()).isEqualTo(1);
        assertThat(schoolsB.get()).isEqualTo(1);

        // 3. evictDistrict clears district-a settings, branding, nav, and schools without affecting district-b
        cache.evictDistrict("district-a");
        cache.getOrLoadDistrictSettings("district-a", () -> {
            settingsA.incrementAndGet();
            return UiShellRepository.DistrictUiSettings.DEFAULT;
        });
        cache.getOrLoadDistrictBranding("district-a", () -> {
            brandingA.incrementAndGet();
            return UiShellRepository.DistrictBranding.DEFAULT;
        });
        cache.getOrLoadNavigation("district-a", 1L, () -> {
            navA.incrementAndGet();
            return ShellNavigation.baseline();
        });
        cache.getOrLoadAccessibleSchools("district-a", 1L, () -> {
            schoolsA.incrementAndGet();
            return List.of(new UiShellContext.ScopeSchool(1L, "School A"));
        });
        cache.getOrLoadDistrictSettings("district-b", () -> {
            settingsB.incrementAndGet();
            return UiShellRepository.DistrictUiSettings.DEFAULT;
        });
        cache.getOrLoadDistrictBranding("district-b", () -> {
            brandingB.incrementAndGet();
            return UiShellRepository.DistrictBranding.DEFAULT;
        });
        assertThat(settingsA.get()).isEqualTo(2);
        assertThat(brandingA.get()).isEqualTo(2);
        assertThat(navA.get()).isEqualTo(3);
        assertThat(schoolsA.get()).isEqualTo(3);
        assertThat(settingsB.get()).isEqualTo(1);
        assertThat(brandingB.get()).isEqualTo(1);

        // 4. clearAll empties everything
        cache.clearAll();
        assertThat(cache.size()).isZero();
    }

    @Test
    void nullOrBlankTenantKeyAndDisabledCacheBypassCleanly() {
        MutableClock clock = new MutableClock(T0);
        UiShellCache cache = new UiShellCache(clock, Duration.ofSeconds(30), Duration.ofSeconds(20));

        AtomicInteger calls = new AtomicInteger();
        for (String key : new String[] {null, "", "   "}) {
            cache.getOrLoadDistrictSettings(key, () -> {
                calls.incrementAndGet();
                return UiShellRepository.DistrictUiSettings.DEFAULT;
            });
            cache.getOrLoadNavigation(key, 1L, () -> {
                calls.incrementAndGet();
                return ShellNavigation.baseline();
            });
            cache.getOrLoadFavorites(key, 1L, () -> {
                calls.incrementAndGet();
                return List.of();
            });
            cache.getOrLoadAccessibleSchools(key, 1L, () -> {
                calls.incrementAndGet();
                return List.of();
            });
        }
        assertThat(calls.get()).isEqualTo(12);
        assertThat(cache.size()).isZero();

        UiShellCache disabled = new UiShellCache(clock, Duration.ofSeconds(30), Duration.ofSeconds(20), 64, false);
        AtomicInteger disabledCalls = new AtomicInteger();
        disabled.getOrLoadDistrictBranding("district-a", () -> {
            disabledCalls.incrementAndGet();
            return UiShellRepository.DistrictBranding.DEFAULT;
        });
        disabled.getOrLoadDistrictBranding("district-a", () -> {
            disabledCalls.incrementAndGet();
            return UiShellRepository.DistrictBranding.DEFAULT;
        });
        assertThat(disabledCalls.get()).isEqualTo(2);
        assertThat(disabled.size()).isZero();
    }

    @Test
    void boundedCapacityPreventsUnboundedGrowth() {
        MutableClock clock = new MutableClock(T0);
        int maxEntries = 8;
        UiShellCache cache = new UiShellCache(clock, Duration.ofSeconds(30), Duration.ofSeconds(20), maxEntries);

        for (long userId = 1; userId <= 40; userId++) {
            final long id = userId;
            cache.getOrLoadFavorites("district-a", id, () -> List.of(
                    new UiShellRepository.UserFavorite(id, id, "Home", "/home", "Daily", null)));
            assertThat(cache.size()).isLessThanOrEqualTo(maxEntries);
        }
        assertThat(cache.size()).isGreaterThan(0).isLessThanOrEqualTo(maxEntries);
    }

    @Test
    void staticResourceCachingConfigRegistersPublicMaxAgeHeadersForAssetsOnly() {
        GenericWebApplicationContext context = new GenericWebApplicationContext();
        context.refresh();
        try {
            MockServletContext servletContext = new MockServletContext();
            InspectableResourceHandlerRegistry registry =
                    new InspectableResourceHandlerRegistry(context, servletContext);

            new StaticResourceCachingConfig().addResourceHandlers(registry);

            assertThat(registry.hasMappingForPattern("/assets/**")).isTrue();
            assertThat(registry.hasMappingForPattern("/css/**")).isTrue();
            assertThat(registry.hasMappingForPattern("/js/**")).isTrue();
            assertThat(registry.hasMappingForPattern("/css/fonts/**")).isTrue();
            assertThat(registry.hasMappingForPattern("/img/**")).isTrue();
            assertThat(registry.hasMappingForPattern("/students/**")).isFalse();
            assertThat(registry.hasMappingForPattern("/api/**")).isFalse();

            AbstractHandlerMapping mapping = registry.exposedHandlerMapping();
            assertThat(mapping).isInstanceOf(SimpleUrlHandlerMapping.class);
            Map<String, ?> urlMap = ((SimpleUrlHandlerMapping) mapping).getUrlMap();

            ResourceHttpRequestHandler assetsHandler = (ResourceHttpRequestHandler) urlMap.get("/assets/**");
            assertThat(assetsHandler).isNotNull();
            assertThat(assetsHandler.isUseLastModified()).isTrue();
            CacheControl immutableCc = assetsHandler.getCacheControl();
            assertThat(immutableCc).isNotNull();
            assertThat(immutableCc.getHeaderValue())
                    .contains("max-age=31536000")
                    .contains("public")
                    .contains("immutable")
                    .doesNotContain("no-cache")
                    .doesNotContain("no-store");

            for (String pattern : List.of("/css/**", "/js/**")) {
                ResourceHttpRequestHandler handler = (ResourceHttpRequestHandler) urlMap.get(pattern);
                assertThat(handler).as("handler for %s", pattern).isNotNull();
                assertThat(handler.isUseLastModified()).isTrue();
                CacheControl cc = handler.getCacheControl();
                assertThat(cc).isNotNull();
                assertThat(cc.getHeaderValue())
                        .contains("max-age=600")
                        .contains("public")
                        .contains("stale-while-revalidate=86400")
                        .doesNotContain("no-cache")
                        .doesNotContain("no-store");
            }

            for (String pattern : List.of("/css/fonts/**", "/img/**")) {
                ResourceHttpRequestHandler handler = (ResourceHttpRequestHandler) urlMap.get(pattern);
                assertThat(handler).as("handler for %s", pattern).isNotNull();
                assertThat(handler.isUseLastModified()).isTrue();
                CacheControl cc = handler.getCacheControl();
                assertThat(cc).isNotNull();
                assertThat(cc.getHeaderValue())
                        .contains("max-age=604800")
                        .contains("public")
                        .contains("stale-while-revalidate=2592000")
                        .doesNotContain("no-cache")
                        .doesNotContain("no-store");
            }
        } finally {
            context.close();
        }
    }

    private static final class InspectableResourceHandlerRegistry extends ResourceHandlerRegistry {
        InspectableResourceHandlerRegistry(ApplicationContext context, ServletContext servletContext) {
            super(context, servletContext);
        }

        AbstractHandlerMapping exposedHandlerMapping() {
            return super.getHandlerMapping();
        }
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant start) {
            this.current = start;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
