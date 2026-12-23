package org.hydrogen.web.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.web.servlet.resource.PathResourceResolver;
import org.springframework.web.servlet.resource.ResourceResolverChain;

/**
 * Pure unit tests verifying Phase 1 frontend foundation improvements:
 * <ul>
 *   <li>Build-time flattened &amp; compressed {@code b3c.css} bundle (eliminating the 15-file {@code @import} waterfall)</li>
 *   <li>SHA-256 content-hash {@link AssetManifest} and strict {@link StaticResourceCachingConfig.FingerprintedAssetResolver}</li>
 *   <li>{@code hydrogen:before-swap} + {@code HydrogenNav.onCleanup} teardown lifecycle across interactive scripts</li>
 *   <li>Mobile ({@code <= 599px}) Orbit Deck 1 header layout hygiene</li>
 * </ul>
 */
class AssetManifestAndBundlingTest {

    private static final Pattern FINGERPRINTED_URL = Pattern.compile("^/assets/([0-9a-f]{12})(/.*)$");
    private static final Pattern FONT_ASSET_URL = Pattern.compile("url\\(\"/assets/([0-9a-f]{12})(/css/fonts/[^\"]+)\"\\)");
    private static final Pattern HEX_COLOR = Pattern.compile("#[0-9a-fA-F]{3,8}\\b");

    @Test
    void manifestHashesCoreAssetsAndStripsLegacyQueryStrings() {
        assertThat(AssetManifest.entries()).isNotEmpty();

        for (String logical : List.of(
                "/css/b3c.css",
                "/css/skins/orbit.css",
                "/css/skins/hydrogen.css",
                "/css/portals.css",
                "/css/fonts/l24-icons.woff2",
                "/js/hydrogen_nav.js",
                "/js/hydrogen_shell.js",
                "/js/islands/visual_report_builder.js",
                "/js/islands/forms_builder.js",
                "/js/islands/master_grid.js",
                "/js/islands/seating_chart.js",
                "/js/islands/sped_iep_studio.js",
                "/js/islands/cafeteria_pos.js",
                "/js/islands/assets_kiosk.js",
                "/js/islands/gradebook_grid.js")) {
            String resolved = AssetManifest.url(logical);
            Matcher m = FINGERPRINTED_URL.matcher(resolved);
            assertThat(m.matches()).as("Fingerprinted URL for %s was %s", logical, resolved).isTrue();
            assertThat(m.group(2)).isEqualTo(logical);
            assertThat(AssetManifest.matchesFingerprint(m.group(1), logical)).isTrue();
            assertThat(AssetManifest.stripFingerprintPrefix(resolved)).isEqualTo(logical);
            // Calling url() on an already-fingerprinted URL is idempotent.
            assertThat(AssetManifest.url(resolved)).isEqualTo(resolved);
        }

        // Legacy manual cache-bust query parameters are cleanly upgraded to content-hashed URLs.
        assertThat(AssetManifest.url("/css/portals.css?v=12"))
                .isEqualTo(AssetManifest.url("/css/portals.css"))
                .doesNotContain("?v=12");

        // Unknown, relative, or external URLs pass through safely unchanged.
        assertThat(AssetManifest.url("/css/does-not-exist.css")).isEqualTo("/css/does-not-exist.css");
        assertThat(AssetManifest.url("//evil.example/a.css")).isEqualTo("//evil.example/a.css");
        assertThat(AssetManifest.matchesFingerprint("deadbeef0000", "/css/b3c.css")).isFalse();
        assertThat(AssetManifest.matchesFingerprint("not-hex!", "/css/b3c.css")).isFalse();
    }

    @Test
    void bundledB3cCssFlattensAllImportsAndFingerprintsAllFontUrls() throws IOException {
        String bundledCss;
        try (InputStream in = getClass().getResourceAsStream("/static/bundles/css/b3c.css")) {
            assertThat(in).as("Generated static/bundles/css/b3c.css must exist on classpath").isNotNull();
            bundledCss = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        // Zero @import waterfall rules remain in the served bundle.
        assertThat(bundledCss).doesNotContain("@import");

        // Core rules from imported ui/*.css and b3c.css itself are all present in one payload.
        assertThat(bundledCss)
                .contains("--ui-blue: #0072C6")
                .contains("@font-face")
                .contains(".frame-bar")
                .contains(".hn-progress")
                .contains(".is-privacy-blurred");

        // Every @font-face font URL was rewritten to a matching fingerprinted /assets/<hash>/css/fonts/... path.
        Matcher fontMatcher = FONT_ASSET_URL.matcher(bundledCss);
        int fontCount = 0;
        while (fontMatcher.find()) {
            fontCount++;
            String hash = fontMatcher.group(1);
            String logicalFontPath = fontMatcher.group(2);
            assertThat(AssetManifest.matchesFingerprint(hash, logicalFontPath))
                    .as("Font URL %s must match manifest", fontMatcher.group(0))
                    .isTrue();
        }
        assertThat(fontCount).isGreaterThanOrEqualTo(8);
        assertThat(bundledCss).doesNotContain("url(\"../fonts/");

        // Flattened & compressed bundle is meaningfully smaller than the raw 16 source files combined.
        Path cssDir = Path.of("src/main/resources/static/css");
        long rawBytes = Files.size(cssDir.resolve("b3c.css"));
        try (var stream = Files.list(cssDir.resolve("ui"))) {
            for (Path p : stream.filter(f -> f.toString().endsWith(".css")).toList()) {
                rawBytes += Files.size(p);
            }
        }
        assertThat(bundledCss.getBytes(StandardCharsets.UTF_8).length).isLessThan((int) (rawBytes * 0.85));
    }

    @Test
    void fingerprintedResolverServesValidBundleAndRejectsMismatchedOrTraversalPaths() {
        var resolver = new StaticResourceCachingConfig.FingerprintedAssetResolver();
        List<Resource> locations = List.of(new ClassPathResource("/static/"));
        ResourceResolverChain chain = new TestResolverChain(new PathResourceResolver());

        String b3cUrl = AssetManifest.url("/css/b3c.css");
        String b3cRequestPath = b3cUrl.substring(AssetManifest.ASSET_PREFIX.length());
        Resource resolvedBundle = resolver.resolveResourceInternal(null, b3cRequestPath, locations, chain);
        assertThat(resolvedBundle).isNotNull();
        assertThat(resolvedBundle.exists()).isTrue();
        assertThat(resolvedBundle.getDescription()).contains("bundles/css/b3c.css");

        String navUrl = AssetManifest.url("/js/hydrogen_nav.js");
        String navRequestPath = navUrl.substring(AssetManifest.ASSET_PREFIX.length());
        Resource resolvedJs = resolver.resolveResourceInternal(null, navRequestPath, locations, chain);
        assertThat(resolvedJs).isNotNull();
        assertThat(resolvedJs.exists()).isTrue();

        // Wrong hash, malformed hash, and path traversal must all fail closed (null -> 404).
        assertThat(resolver.resolveResourceInternal(null, "000000000000/css/b3c.css", locations, chain)).isNull();
        assertThat(resolver.resolveResourceInternal(null, "notahash/css/b3c.css", locations, chain)).isNull();
        assertThat(resolver.resolveResourceInternal(null, "000000000000/../application.yml", locations, chain)).isNull();
        assertThat(resolver.resolveResourceInternal(null, "", locations, chain)).isNull();
    }

    @Test
    void softNavTeardownAndMobileOrbitHeaderHygieneAreWired() throws IOException {
        String navJs = Files.readString(Path.of("src/main/resources/static/js/hydrogen_nav.js"));
        assertThat(navJs)
                .contains("hydrogen:before-swap")
                .contains("onCleanup: onCleanup")
                .contains("logicalAssetPath(")
                .contains("findSkinStylesheetLink(")
                .doesNotContain(".style.");

        String hallpassJs = Files.readString(Path.of("src/main/resources/static/js/hallpass-timer.js"));
        assertThat(hallpassJs)
                .contains("hydrogen:before-swap")
                .contains("clearInterval(")
                .contains("hydrogen:load");

        String islandsRuntime = Files.readString(Path.of("frontend/src/runtime/islands.ts"));
        assertThat(islandsRuntime)
                .contains("hydrogen:before-swap")
                .contains("hydrogen:load")
                .contains("onCleanup");

        // All 8 compiled Preact/TypeScript islands exist on classpath and have zero XSS sinks.
        for (String island : List.of(
                "visual_report_builder.js",
                "forms_builder.js",
                "master_grid.js",
                "seating_chart.js",
                "sped_iep_studio.js",
                "cafeteria_pos.js",
                "assets_kiosk.js",
                "gradebook_grid.js")) {
            try (InputStream in = getClass().getResourceAsStream("/static/js/islands/" + island)) {
                assertThat(in).as("Compiled island /static/js/islands/%s must exist", island).isNotNull();
                String code = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                assertThat(code)
                        .as("Zero XSS sinks in compiled island %s", island)
                        .doesNotContain("innerHTML")
                        .doesNotContain("outerHTML")
                        .doesNotContain("insertAdjacentHTML")
                        .doesNotContain("eval(")
                        .doesNotContain("new Function");
            }
        }

        String orbitCss = Files.readString(Path.of("src/main/resources/static/css/skins/orbit.css"));
        assertThat(orbitCss)
                .contains("body.skin--orbit:not(.is-quick-open) .orbit-deck1 .b3c-quick")
                .contains("body.skin--orbit.is-quick-open .orbit-deck1 .b3c-quick");
        assertThat(HEX_COLOR.matcher(orbitCss).find())
                .as("orbit.css must contain zero hardcoded #hex color literals")
                .isFalse();
    }

    private static final class TestResolverChain implements ResourceResolverChain {
        private final PathResourceResolver delegate;

        TestResolverChain(PathResourceResolver delegate) {
            this.delegate = delegate;
        }

        @Override
        public Resource resolveResource(
                jakarta.servlet.http.HttpServletRequest request,
                String requestPath,
                List<? extends Resource> locations) {
            return delegate.resolveResource(request, requestPath, locations, this);
        }

        @Override
        public String resolveUrlPath(String resourcePath, List<? extends Resource> locations) {
            return delegate.resolveUrlPath(resourcePath, locations, this);
        }
    }
}
