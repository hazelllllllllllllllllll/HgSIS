package org.hydrogen.web.ui;

import java.time.Duration;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Enables browser caching and conditional revalidation ({@code Last-Modified} / {@code 304}) for immutable
 * static stylesheets, scripts, fonts, and icons under {@code /css/**}, {@code /js/**}, and {@code /img/**}.
 *
 * <p>HTML pages and JSON APIs remain strictly {@code private, no-store} (never cached) to preserve FERPA
 * isolation on shared workstations. Spring Security's {@code CacheControlHeadersWriter} automatically respects
 * an explicit {@code Cache-Control} header set here while continuing to emit {@code no-store} for all other
 * responses and {@code Content-Security-Policy} on every response.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnDataWorkspaceRole
public class StaticResourceCachingConfig implements WebMvcConfigurer {

    private static final CacheControl IMMUTABLE_ASSET_CACHE = CacheControl.maxAge(Duration.ofHours(24))
            .cachePublic()
            .staleWhileRevalidate(Duration.ofDays(7));

    /**
     * Stylesheets and scripts always revalidate via {@code Last-Modified} / {@code 304 Not Modified} so
     * browsers and reverse proxies never serve stale CSS/JS after an upgrade while keeping repeat loads instant.
     */
    private static final CacheControl REVALIDATE_CACHE = CacheControl.noCache()
            .cachePublic()
            .mustRevalidate();

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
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
}
