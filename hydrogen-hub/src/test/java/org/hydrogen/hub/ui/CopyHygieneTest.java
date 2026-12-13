package org.hydrogen.hub.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.hydrogen.hub.config.CountyHubConfiguration;
import org.hydrogen.hub.model.CountyAlert;
import org.hydrogen.hub.model.CountyDistrict;
import org.hydrogen.hub.model.CountyMetricPoint;
import org.hydrogen.hub.model.CountySnapshot;
import org.hydrogen.hub.repository.CountyMetricsRepository;
import org.hydrogen.hub.web.CountyHubController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Verifies zero competitor/Microsoft trademarks across all {@code hydrogen-hub} templates, static
 * assets, and rendered HTML, plus B3-C typography, responsive mobile layout, and WCAG 2.1 AA
 * contrast ratios.
 */
@SpringBootTest(
        classes = CopyHygieneTest.TestApp.class,
        properties = {
            "hydrogen.roles=hub",
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off"
        })
@AutoConfigureMockMvc
class CopyHygieneTest {

    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool",
            "MISTAR",
            "Skyward",
            "Infinite Campus",
            "Synergy",
            "Aeries",
            "Metro",
            "SharePoint",
            "Office",
            "Windows");

    @Autowired
    MockMvc mockMvc;

    @Test
    void noHubTemplateAssetOrRenderedPageContainsCompetitorOrMicrosoftTrademarks() throws Exception {
        List<Path> templates = filesUnder(Path.of("src/main/jte"), ".jte");
        assertThat(templates)
                .extracting(p -> Path.of("src/main/jte").relativize(p).toString().replace(java.io.File.separatorChar, '/'))
                .contains("county/dashboard.jte");

        List<Path> assets = new ArrayList<>(templates);
        assets.addAll(filesUnder(Path.of("src/main/resources/static"), ".css"));
        assets.addAll(filesUnder(Path.of("src/main/resources/static"), ".js"));
        assertThat(assets.size()).isGreaterThanOrEqualTo(2);

        List<String> hits = new ArrayList<>();
        for (Path asset : assets) {
            hits.addAll(bannedWordsIn(asset.toString(), Files.readString(asset)));
        }

        for (String url : List.of("/county", "/county?tab=scorecard", "/county?tab=alerts")) {
            String html = mockMvc.perform(get(url))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            hits.addAll(bannedWordsIn("GET " + url, html));
        }

        assertThat(hits).as("banned product names in hydrogen-hub UI").isEmpty();
    }

    @Test
    void copyHygieneScannerCatchesBannedWordsInAnyCase() {
        assertThat(bannedWordsIn("sample", "Imported from powerSCHOOL via Windows Office")).hasSize(3);
        assertThat(bannedWordsIn("sample", "Hydrogen SIS County Superintendent Hub")).isEmpty();
    }

    @Test
    void stylesheetCarriesTheDesignTypeMobileLayoutAndNoExternalUrls() throws IOException {
        String css = Files.readString(Path.of("src/main/resources/static/css/county_hub.css"));

        // The Rails SIS's type, served from this origin with its licence.
        assertThat(css).contains("--type-family: \"Selawik\", \"Segoe UI\", sans-serif;");
        for (String weight : List.of("300", "400", "600")) {
            assertThat(css).contains("url(\"fonts/selawik-" + weight + ".woff2\")");
            assertThat(Path.of("src/main/resources/static/css/fonts/selawik-" + weight + ".woff2")).isRegularFile();
        }
        assertThat(Files.readString(Path.of("src/main/resources/static/css/fonts/Selawik-LICENSE.txt")))
                .contains("SIL Open Font License, Version 1.1");
        assertThat(css).contains("font-variant-numeric: tabular-nums");
        assertThat(css).contains("background: var(--school-color);");
        assertThat(css).contains("border-radius: 0;").doesNotContain("border-radius: 2").doesNotContain("border-radius: 4");
        assertThat(css).contains(":focus-visible");
        assertThat(css).contains("@media (max-width: 599px)");
        assertThat(css).contains("min-height: 44px");
        assertThat(css).contains("min-width: 0").contains("minmax(0, 1fr)");
        assertThat(css).doesNotContain("http://").doesNotContain("https://").doesNotContain("@import").doesNotContain("url(\"/");
    }

    @Test
    void everyTextColourPairInCountyStylesheetMeetsWcagAa() throws IOException {
        Map<String, String> palette = tokens(Files.readString(Path.of("src/main/resources/static/css/county_hub.css")));
        // A rename that leaves the regex matching nothing must fail here, not pass with nothing checked.
        assertThat(palette).as("--ui-* tokens in county_hub.css").hasSizeGreaterThanOrEqualTo(20);

        List<String[]> pairs = List.of(
                new String[] {"ui-on-color", "ui-blue"}, // the bar, the county total tiles, the main button
                new String[] {"ui-on-color", "ui-blue-dark"},
                new String[] {"ui-text", "ui-page"},
                new String[] {"ui-strong", "ui-page"},
                new String[] {"ui-quiet", "ui-page"},
                new String[] {"ui-text", "ui-page-alt"}, // quick launch
                new String[] {"ui-quiet", "ui-page-alt"},
                new String[] {"ui-strong", "ui-page-alt"},
                new String[] {"ui-blue", "ui-page"}, // links
                new String[] {"ui-blue", "ui-page-alt"},
                new String[] {"ui-blue-dark", "ui-page"}, // info chips
                new String[] {"ui-blue-dark", "ui-blue-tint"},
                new String[] {"ui-red-dark", "ui-red-tint"}, // critical chips
                new String[] {"ui-orange-dark", "ui-orange-tint"}, // warning chips
                new String[] {"ui-green-dark", "ui-green-tint"},
                new String[] {"ui-text", "ui-box"},
                new String[] {"ui-quiet", "ui-box"},
                new String[] {"ui-on-color", "ui-red"},
                new String[] {"ui-on-color", "ui-green"},
                new String[] {"ui-strong", "ui-box"},
                new String[] {"ui-text", "ui-control-face"});

        for (String[] pair : pairs) {
            assertThat(palette).as("palette defines %s and %s", pair[0], pair[1]).containsKeys(pair[0], pair[1]);
            assertThat(contrast(palette.get(pair[0]), palette.get(pair[1])))
                    .as("%s %s on %s %s", pair[0], palette.get(pair[0]), pair[1], palette.get(pair[1]))
                    .isGreaterThanOrEqualTo(4.5);
        }

        assertThat(palette)
                .containsEntry("ui-blue", "#0072c6")
                .containsEntry("ui-text", "#444444")
                .containsEntry("ui-strong", "#262626")
                .containsEntry("ui-quiet", "#666666");
    }

    @Test
    void theHubsTokensMatchHydrogenWebsDesignTokens() throws IOException {
        // The hub carries its own copy so the stripped build needs nothing from hydrogen-web; it must not drift.
        Map<String, String> hub = tokens(Files.readString(Path.of("src/main/resources/static/css/county_hub.css")));
        Map<String, String> web = tokens(Files.readString(Path.of("../hydrogen-web/src/main/resources/static/css/ui/tokens.css")));
        assertThat(hub).isNotEmpty();
        for (Map.Entry<String, String> entry : hub.entrySet()) {
            assertThat(web).as("hydrogen-web defines %s", entry.getKey()).containsKey(entry.getKey());
            assertThat(entry.getValue()).as(entry.getKey()).isEqualTo(web.get(entry.getKey()));
        }
    }

    /** The light value of every 6-digit --ui-* token: the first definition wins, dark mode comes later. */
    private static Map<String, String> tokens(String css) {
        Map<String, String> palette = new HashMap<>();
        Matcher token = Pattern.compile("--(ui-[a-z0-9-]+):\\s*(#[0-9a-fA-F]{6})\\s*;").matcher(css);
        while (token.find()) {
            palette.putIfAbsent(token.group(1), token.group(2).toLowerCase(Locale.ROOT));
        }
        return palette;
    }

    private static List<String> bannedWordsIn(String where, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return BANNED_WORDS.stream()
                .filter(word -> lower.contains(word.toLowerCase(Locale.ROOT)))
                .map(word -> where + " contains \"" + word + "\"")
                .toList();
    }

    private static List<Path> filesUnder(Path root, String suffix) throws IOException {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(suffix))
                    .sorted()
                    .toList();
        }
    }

    private static double contrast(String foreground, String background) {
        double a = luminance(foreground);
        double b = luminance(background);
        return (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05);
    }

    private static double luminance(String hex) {
        double[] c = new double[3];
        for (int i = 0; i < 3; i++) {
            double v = Integer.parseInt(hex.substring(1 + 2 * i, 3 + 2 * i), 16) / 255.0;
            c[i] = v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
        }
        return 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2];
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(
            excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({CountyHubConfiguration.class, CountyHubController.class})
    static class TestApp {

        @Bean
        CountyMetricsRepository countyMetricsRepository() {
            Instant now = Instant.parse("2026-12-13T10:40:00Z");
            return new CountyMetricsRepository() {
                @Override
                public List<CountyDistrict> findActiveDistricts() {
                    return List.of(new CountyDistrict("dearborn", "Dearborn Public Schools", "82030", true, now));
                }

                @Override
                public List<CountySnapshot> findLatestSnapshots() {
                    return List.of(new CountySnapshot(
                            1L, "dearborn", "2026-27", LocalDate.of(2026, 12, 12), 19850, 9240, 2110, false, 1520, 9180, now));
                }

                @Override
                public List<CountyMetricPoint> findMetricSeries(String districtSlug, String metricKey) {
                    return List.of();
                }

                @Override
                public List<CountyAlert> findActiveAlerts() {
                    return List.of(new CountyAlert(
                            1L, "dearborn", "info", "reporting", "Morning snapshot verified.", now, null));
                }
            };
        }
    }
}
