package org.hydrogen.hub.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.hydrogen.hub.config.CountyHubConfiguration;
import org.hydrogen.hub.model.CountyAlert;
import org.hydrogen.hub.model.CountyDistrict;
import org.hydrogen.hub.model.CountyMetricPoint;
import org.hydrogen.hub.model.CountySnapshot;
import org.hydrogen.hub.repository.CountyMetricsRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Pure-JVM Spring MVC tests for the PII-free county dashboard ({@code GET /county}) and JSON
 * summary API ({@code GET /county/api/summary}) backed by an in-memory {@link
 * CountyMetricsRepository}.
 */
@SpringBootTest(
        classes = CountyHubControllerTest.TestApp.class,
        properties = {
            "hydrogen.roles=hub",
            "spring.flyway.enabled=false",
            "spring.main.banner-mode=off"
        })
@AutoConfigureMockMvc
class CountyHubControllerTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void countyDashboardRendersB3cShellWithDefenseInDepthSuppression() throws Exception {
        MvcResult result = mockMvc.perform(get("/county"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'"))
                .andReturn();

        String html = result.getResponse().getContentAsString();
        assertThat(html).startsWith("<!DOCTYPE html>");
        assertThat(html).contains("data-b3c-shell").contains("data-b3c-tabstrip");
        assertThat(html).contains("data-b3c-tree").contains("data-b3c-actions");
        assertThat(html).contains("<header").contains("<main").contains("<aside").contains("<h1");
        assertThat(html).containsPattern("<nav[^>]*aria-label=\"[^\"]+\"");
        assertThat(html).contains("/css/county_hub.css");

        // Large district metrics appear normally
        assertThat(html).contains("Plymouth-Canton Community Schools");
        assertThat(html).contains("16,420");
        assertThat(html).contains("93.4%");
        assertThat(html).contains("95.2%");

        // Small academy stored unsuppressed (7 students, 4 chronic absent) MUST be suppressed on read!
        assertThat(html).contains("Cedar Creek Academy");
        assertThat(html).contains("&lt;10");
        // Raw small counts must never leak into rendered district cells
        assertThat(html).doesNotContain(">7<");
        assertThat(html).doesNotContain(">4<");

        // Active alert rendered with explicit text severity label (no color-dot-only signal)
        assertThat(html).contains("Attendance dipped below 88.0%");
        assertThat(html).contains("Warning");
    }

    @Test
    void countyDashboardSupportsScorecardAndAlertsTabsAndSanitizesUnknownTab() throws Exception {
        String scorecard = mockMvc.perform(get("/county").param("tab", "scorecard"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(scorecard).contains("aria-current=\"page\">Scorecard");

        String alerts = mockMvc.perform(get("/county").param("tab", "alerts"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(alerts).contains("aria-current=\"page\">Alerts");

        String fallback = mockMvc.perform(get("/county").param("tab", "<script>alert(1)</script>"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(fallback).doesNotContain("<script>alert(1)</script>");
        assertThat(fallback).contains("aria-current=\"page\">Briefing");
    }

    @Test
    void countyApiSummaryReturnsSuppressedJsonAndPrivateNoStoreCacheControl() throws Exception {
        mockMvc.perform(get("/county/api/summary").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.suppressionThreshold").value(10))
                .andExpect(jsonPath("$.activeDistrictCount").value(3))
                .andExpect(jsonPath("$.reportingDistrictCount").value(3))
                .andExpect(jsonPath("$.suppressedDistrictCount").value(2))
                // County enrollment total sums only unsuppressed districts (16420 + 100 = 16520; excludes 7!)
                .andExpect(jsonPath("$.countyTotalEnrollment.suppressed").value(false))
                .andExpect(jsonPath("$.countyTotalEnrollment.count").value(16520))
                // Districts sorted alphabetically: Cedar Creek Academy, Oakwood Public Schools, Plymouth-Canton
                .andExpect(jsonPath("$.districts[0].slug").value("cedar-creek-academy"))
                .andExpect(jsonPath("$.districts[0].enrollment.suppressed").value(true))
                .andExpect(jsonPath("$.districts[0].enrollment.count").doesNotExist())
                .andExpect(jsonPath("$.districts[0].enrollment.displayLabel").value("<10"))
                .andExpect(jsonPath("$.districts[0].attendanceRate.suppressed").value(true))
                .andExpect(jsonPath("$.districts[0].attendanceRate.rateBps").doesNotExist())
                .andExpect(jsonPath("$.districts[0].attendanceRate.displayLabel").value("<10"))
                .andExpect(jsonPath("$.districts[0].chronicAbsent.suppressed").value(true))
                .andExpect(jsonPath("$.districts[0].chronicAbsent.count").doesNotExist())
                .andExpect(jsonPath("$.districts[0].chronicAbsent.displayLabel").value("<10"))
                // Oakwood has 100 students and 96% graduation rate (complement = 4 < 10) -> graduation MUST suppress!
                .andExpect(jsonPath("$.districts[1].slug").value("oakwood-public"))
                .andExpect(jsonPath("$.districts[1].enrollment.suppressed").value(false))
                .andExpect(jsonPath("$.districts[1].enrollment.count").value(100))
                .andExpect(jsonPath("$.districts[1].chronicAbsent.suppressed").value(true))
                .andExpect(jsonPath("$.districts[1].chronicAbsent.displayLabel").value("<10"))
                .andExpect(jsonPath("$.districts[1].graduationRate.suppressed").value(true))
                .andExpect(jsonPath("$.districts[1].graduationRate.displayLabel").value("<10"))
                // Plymouth-Canton is large and unsuppressed
                .andExpect(jsonPath("$.districts[2].slug").value("plymouth-canton"))
                .andExpect(jsonPath("$.districts[2].enrollment.suppressed").value(false))
                .andExpect(jsonPath("$.districts[2].enrollment.count").value(16420))
                .andExpect(jsonPath("$.districts[2].attendanceRate.suppressed").value(false))
                .andExpect(jsonPath("$.districts[2].attendanceRate.rateBps").value(9340))
                .andExpect(jsonPath("$.districts[2].chronicAbsent.suppressed").value(false))
                .andExpect(jsonPath("$.districts[2].chronicAbsent.count").value(1820))
                .andExpect(jsonPath("$.districts[2].graduationRate.suppressed").value(false))
                .andExpect(jsonPath("$.districts[2].graduationRate.rateBps").value(9520))
                // Active alerts included
                .andExpect(jsonPath("$.alerts[0].severity").value("warning"))
                .andExpect(jsonPath("$.alerts[0].districtSlug").value("oakwood-public"));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(
            excludeName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({CountyHubConfiguration.class, CountyHubController.class})
    static class TestApp {

        @Bean
        CountyMetricsRepository countyMetricsRepository() {
            Instant now = Instant.parse("2026-12-13T10:40:00Z");
            LocalDate snapshotDate = LocalDate.of(2026, 12, 12);

            List<CountyDistrict> districts = List.of(
                    new CountyDistrict("plymouth-canton", "Plymouth-Canton Community Schools", "82100", true, now),
                    new CountyDistrict("oakwood-public", "Oakwood Public Schools", "82240", true, now),
                    new CountyDistrict("cedar-creek-academy", "Cedar Creek Academy", "82991", true, now));

            // Intentionally store unsuppressed small cells (7 enrollment, 4 chronic absent, 6 chronic absent,
            // 9600 bps graduation on 100 students) to prove read-path defense-in-depth suppression.
            List<CountySnapshot> snapshots = List.of(
                    new CountySnapshot(
                            1L, "plymouth-canton", "2026-27", snapshotDate, 16420, 9340, 1820, false, 1250, 9520, now),
                    new CountySnapshot(
                            2L, "oakwood-public", "2026-27", snapshotDate, 100, 8750, 6, false, 100, 9600, now),
                    new CountySnapshot(
                            3L, "cedar-creek-academy", "2026-27", snapshotDate, 7, 9100, 4, false, 7, 8500, now));

            List<CountyAlert> alerts = List.of(new CountyAlert(
                    10L,
                    "oakwood-public",
                    "warning",
                    "attendance",
                    "Attendance dipped below 88.0% on the latest instructional day.",
                    now,
                    null));

            return new CountyMetricsRepository() {
                @Override
                public List<CountyDistrict> findActiveDistricts() {
                    return districts;
                }

                @Override
                public List<CountySnapshot> findLatestSnapshots() {
                    return snapshots;
                }

                @Override
                public List<CountyMetricPoint> findMetricSeries(String districtSlug, String metricKey) {
                    return List.of();
                }

                @Override
                public List<CountyAlert> findActiveAlerts() {
                    return alerts;
                }
            };
        }
    }
}
