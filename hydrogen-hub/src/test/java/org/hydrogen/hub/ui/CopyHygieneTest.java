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
    void stylesheetEnforcesB3cTypographyMobileCollapseAndZeroExternalUrls() throws IOException {
        String css = Files.readString(Path.of("src/main/resources/static/css/county_hub.css"));

        assertThat(css).contains("font-family: Tahoma, Geneva, Verdana, sans-serif;");
        assertThat(css).contains("font-variant-numeric: tabular-nums");
        assertThat(css).contains("background: var(--b3c-brand-top);");
        assertThat(css).contains("border-radius: 0;");
        assertThat(css).contains(":focus-visible");
        assertThat(css).contains("@media (max-width: 767px)");
        assertThat(css).contains("min-height: 44px");
        assertThat(css).contains("min-width: 0").contains("minmax(0, 1fr)");
        assertThat(css).doesNotContain("http://").doesNotContain("https://").doesNotContain("@import");
    }

    @Test
    void everyTextColourPairInCountyStylesheetMeetsWcagAa() throws IOException {
        String css = Files.readString(Path.of("src/main/resources/static/css/county_hub.css"));
        Map<String, String> palette = new HashMap<>();
        Matcher token = Pattern.compile("--(b3c-[a-z0-9-]+):\\s*(#[0-9a-fA-F]{6})\\s*;").matcher(css);
        while (token.find()) {
            palette.put(token.group(1), token.group(2));
        }

        List<String[]> pairs = List.of(
                new String[] {"b3c-on-brand", "b3c-brand-top"},
                new String[] {"b3c-on-brand", "b3c-brand-bottom"},
                new String[] {"b3c-on-brand", "b3c-brand-deep"},
                new String[] {"b3c-on-brand-soft", "b3c-brand-deep"},
                new String[] {"b3c-on-brand-soft", "b3c-brand-bottom"},
                new String[] {"b3c-ink", "b3c-surface"},
                new String[] {"b3c-ink", "b3c-surface-cool"},
                new String[] {"b3c-ink", "b3c-surface-head"},
                new String[] {"b3c-ink", "b3c-surface-zebra"},
                new String[] {"b3c-ink-muted", "b3c-surface"},
                new String[] {"b3c-ink-muted", "b3c-surface-cool"},
                new String[] {"b3c-ink-muted", "b3c-surface-head"},
                new String[] {"b3c-ink-muted", "b3c-surface-table-head"},
                new String[] {"b3c-brand-ink", "b3c-brand-tint"},
                new String[] {"b3c-brand-ink", "b3c-surface"},
                new String[] {"b3c-link", "b3c-surface-cool"},
                new String[] {"b3c-link", "b3c-surface"},
                new String[] {"b3c-flag-ink", "b3c-flag-bg"},
                new String[] {"b3c-alert-ink", "b3c-alert-bg"},
                new String[] {"b3c-warn-ink", "b3c-warn-bg"},
                new String[] {"b3c-info-ink", "b3c-info-bg"});

        for (String[] pair : pairs) {
            assertThat(palette).as("palette defines %s and %s", pair[0], pair[1]).containsKeys(pair[0], pair[1]);
            assertThat(contrast(palette.get(pair[0]), palette.get(pair[1])))
                    .as("%s %s on %s %s", pair[0], palette.get(pair[0]), pair[1], palette.get(pair[1]))
                    .isGreaterThanOrEqualTo(4.5);
        }

        assertThat(palette)
                .containsEntry("b3c-brand-top", "#0067b8")
                .containsEntry("b3c-brand-bottom", "#005091")
                .containsEntry("b3c-ink", "#111827")
                .containsEntry("b3c-brand-ink", "#004c8c");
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
