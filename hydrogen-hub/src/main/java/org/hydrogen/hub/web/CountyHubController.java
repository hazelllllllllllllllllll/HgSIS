package org.hydrogen.hub.web;

import jakarta.servlet.http.HttpServletResponse;
import java.util.Locale;
import java.util.Objects;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.hub.service.CountySummaryService;
import org.hydrogen.hub.service.CountySummaryView;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * County Superintendent DMZ dashboard and aggregate JSON API, active strictly under {@link
 * HydrogenRole#HUB}. Serves aggregate-only data with defense-in-depth small-cell suppression.
 */
@Controller
@RequestMapping("/county")
@ConditionalOnHydrogenRole(HydrogenRole.HUB)
public class CountyHubController {

    private static final String CSP_HEADER = "default-src 'self'; frame-ancestors 'none'";

    private final CountySummaryService summaryService;

    public CountyHubController(CountySummaryService summaryService) {
        this.summaryService = Objects.requireNonNull(summaryService, "summaryService");
    }

    @GetMapping(produces = MediaType.TEXT_HTML_VALUE)
    public String dashboard(
            @RequestParam(name = "tab", defaultValue = "briefing") String tab,
            HttpServletResponse response,
            Model model) {
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Content-Security-Policy", CSP_HEADER);
        CountySummaryView summary = summaryService.buildSummary();
        model.addAttribute("summary", summary);
        model.addAttribute("activeTab", normalizeTab(tab));
        return "county/dashboard";
    }

    @GetMapping(path = "/api/summary", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public ResponseEntity<CountySummaryView> summaryApi() {
        CountySummaryView summary = summaryService.buildSummary();
        return ResponseEntity.ok()
                .header("Cache-Control", "private, no-store")
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", CSP_HEADER)
                .body(summary);
    }

    private static String normalizeTab(String raw) {
        if (raw == null) {
            return "briefing";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "scorecard" -> "scorecard";
            case "alerts" -> "alerts";
            default -> "briefing";
        };
    }
}
