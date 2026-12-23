package org.hydrogen.web.ui;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.List;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.AbstractResourceResolver;
import org.springframework.web.servlet.resource.ResourceResolverChain;

/**
 * Enables browser caching and conditional revalidation ({@code Last-Modified} / {@code 304}) for
 * static stylesheets, scripts, fonts, and icons under {@code /assets/**}, {@code /css/**},
 * {@code /js/**}, and {@code /img/**}.
 *
 * <p>Fingerprinted assets under {@code /assets/<hash>/**} are validated against {@link AssetManifest}
 * and served with {@code Cache-Control: public, max-age=31536000, immutable}. Bundled/compressed CSS
 * files (including the flattened {@code b3c.css} bundle with zero {@code @import} waterfalls) are
 * served from {@code classpath:/static/bundles/} while unhashed {@code /css/**} and {@code /js/**}
 * routes remain available for backwards compatibility.
 *
 * <p>HTML pages and JSON APIs remain strictly {@code private, no-store} (never cached) to preserve FERPA
 * isolation on shared workstations. Spring Security's {@code CacheControlHeadersWriter} automatically respects
 * an explicit {@code Cache-Control} header set here while continuing to emit {@code no-store} for all other
 * responses and {@code Content-Security-Policy} on every response.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnDataWorkspaceRole
public class StaticResourceCachingConfig implements WebMvcConfigurer {

    private static final CacheControl FINGERPRINTED_IMMUTABLE_CACHE = CacheControl.maxAge(Duration.ofDays(365))
            .cachePublic()
            .immutable();

    private static final CacheControl IMMUTABLE_ASSET_CACHE = CacheControl.maxAge(Duration.ofDays(7))
            .cachePublic()
            .staleWhileRevalidate(Duration.ofDays(30));

    /**
     * Stylesheets and scripts are cached in the browser for 10 minutes with 24-hour stale-while-revalidate and
     * {@code Last-Modified} support so active sessions serve assets directly from cache with zero round-trips.
     */
    private static final CacheControl REVALIDATE_CACHE = CacheControl.maxAge(Duration.ofMinutes(10))
            .cachePublic()
            .staleWhileRevalidate(Duration.ofHours(24));

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/assets/**")
                .addResourceLocations("classpath:/static/")
                .setCacheControl(FINGERPRINTED_IMMUTABLE_CACHE)
                .setUseLastModified(true)
                .resourceChain(true)
                .addResolver(new FingerprintedAssetResolver());
        registry.addResourceHandler("/css/fonts/**")
                .addResourceLocations("classpath:/static/css/fonts/")
                .setCacheControl(IMMUTABLE_ASSET_CACHE)
                .setUseLastModified(true);
        registry.addResourceHandler("/img/**")
                .addResourceLocations("classpath:/static/img/")
                .setCacheControl(IMMUTABLE_ASSET_CACHE)
                .setUseLastModified(true);
        registry.addResourceHandler("/css/**")
                .addResourceLocations("classpath:/static/css/")
                .setCacheControl(REVALIDATE_CACHE)
                .setUseLastModified(true);
        registry.addResourceHandler("/js/**")
                .addResourceLocations("classpath:/static/js/")
                .setCacheControl(REVALIDATE_CACHE)
                .setUseLastModified(true);
    }

    /**
     * Resolves {@code /assets/<hash>/<logicalPath>} strictly when {@code <hash>} matches the active
     * build manifest, preferring pre-bundled/compressed CSS under {@code bundles/}.
     */
    static final class FingerprintedAssetResolver extends AbstractResourceResolver {

        @Override
        protected Resource resolveResourceInternal(
                HttpServletRequest request,
                String requestPath,
                List<? extends Resource> locations,
                ResourceResolverChain chain) {
            if (requestPath == null || requestPath.isEmpty()) {
                return null;
            }
            int slash = requestPath.indexOf('/');
            if (slash <= 0 || slash == requestPath.length() - 1) {
                return null;
            }
            String hash = requestPath.substring(0, slash);
            String relPath = requestPath.substring(slash + 1);
            if (relPath.startsWith("/") || relPath.contains("..") || relPath.indexOf('\\') >= 0) {
                return null;
            }
            if (!AssetManifest.matchesFingerprint(hash, "/" + relPath)) {
                return null;
            }
            if (relPath.startsWith("css/") && relPath.endsWith(".css")) {
                Resource bundled = chain.resolveResource(request, "bundles/" + relPath, locations);
                if (bundled != null) {
                    return bundled;
                }
            }
            return chain.resolveResource(request, relPath, locations);
        }

        @Override
        protected String resolveUrlPathInternal(
                String resourceUrlPath,
                List<? extends Resource> locations,
                ResourceResolverChain chain) {
            return chain.resolveUrlPath(resourceUrlPath, locations);
        }
    }
}
