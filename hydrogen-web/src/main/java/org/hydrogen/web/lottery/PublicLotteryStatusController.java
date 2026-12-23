package org.hydrogen.web.lottery;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.lottery.LotteryModels.PublicLotteryStatus;
import org.hydrogen.domain.lottery.LotteryService;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.security.ClientAddress;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

/**
 * Unauthenticated, strictly anonymized public lottery waitlist status lookup ({@code GET/POST /lottery/status}).
 *
 * <p>Permitted unauthenticated via {@code HydrogenSecurityConfig}'s {@code @Order(7)} chain with CSRF protection
 * active on POSTs, fresh CSP nonces on every response, {@code Cache-Control: private, no-store}, {@code Vary: Cookie},
 * and per-IP sliding-window throttling via {@link LotteryPublicRateLimiter}. Never exposes student names, guardian
 * names, birth dates, emails, phone numbers, or household addresses.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint(reason = "Public anonymized lottery waitlist lookup by opaque code; exposes zero student or guardian PII.")
public class PublicLotteryStatusController {

    /** Non-PII cycle metadata for public cycle code autocomplete. */
    public record PublicCycleOption(String cycleCode, String title, String gradeLevel, String schoolName) {}

    private final TenantPoolManager pools;
    private final LotteryService lotteryService;
    private final LotteryPublicRateLimiter rateLimiter;
    private final TrustedProxyMatcher trustedProxies;

    @Autowired
    public PublicLotteryStatusController(
            TenantPoolManager pools,
            ObjectProvider<LotteryService> lotteryServiceProvider,
            ObjectProvider<LotteryPublicRateLimiter> rateLimiterProvider,
            ObjectProvider<TrustedProxyMatcher> trustedProxiesProvider) {
        this(
                pools,
                lotteryServiceProvider != null ? lotteryServiceProvider.getIfAvailable(LotteryService::new) : new LotteryService(),
                rateLimiterProvider != null ? rateLimiterProvider.getIfAvailable(LotteryPublicRateLimiter::new) : new LotteryPublicRateLimiter(),
                trustedProxiesProvider != null
                        ? trustedProxiesProvider.getIfAvailable(() -> new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128")))
                        : new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128")));
    }

    public PublicLotteryStatusController(
            TenantPoolManager pools,
            LotteryService lotteryService,
            LotteryPublicRateLimiter rateLimiter,
            TrustedProxyMatcher trustedProxies) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.lotteryService = Objects.requireNonNull(lotteryService, "lotteryService");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter");
        this.trustedProxies = Objects.requireNonNull(trustedProxies, "trustedProxies");
    }

    @GetMapping("/lottery/status")
    @NonStudentEndpoint(reason = "Public anonymized lottery waitlist lookup form; exposes zero student or guardian PII.")
    public String showLookupForm(
            @RequestParam(name = "cycleCode", required = false) String cycleCode,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        String cleanCycle = sanitizeCode(cycleCode, 40);
        populateModel(model, tenant, loadPublicCycles(ds), cleanCycle, "", null, false, false, null);
        return "lottery/public_status";
    }

    @PostMapping("/lottery/status")
    @NonStudentEndpoint(reason = "Public anonymized lottery waitlist lookup by opaque code; exposes zero student or guardian PII.")
    public String lookupStatus(
            @RequestParam(name = "cycleCode", required = false) String cycleCode,
            @RequestParam(name = "publicLookupCode", required = false) String publicLookupCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        String cleanCycle = sanitizeCode(cycleCode, 40);
        String cleanLookup = sanitizeCode(publicLookupCode, 24);
        List<PublicCycleOption> publicCycles = loadPublicCycles(ds);

        String clientIp = ClientAddress.of(request, trustedProxies);
        if (!rateLimiter.tryAcquire(clientIp)) {
            long retryAfter = rateLimiter.retryAfterSeconds();
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter));
            populateModel(
                    model,
                    tenant,
                    publicCycles,
                    cleanCycle,
                    cleanLookup,
                    null,
                    false,
                    true,
                    "Too many status lookup requests from this connection. Please wait "
                            + retryAfter + " seconds and try again.");
            return "lottery/public_status";
        }

        if (cleanLookup.isEmpty()) {
            response.setStatus(HttpStatus.BAD_REQUEST.value());
            populateModel(
                    model,
                    tenant,
                    publicCycles,
                    cleanCycle,
                    cleanLookup,
                    null,
                    false,
                    false,
                    "Enter your public lottery lookup code (for example, LOT-XXXX-XXXX).");
            return "lottery/public_status";
        }

        Optional<PublicLotteryStatus> found = lotteryService.lookupPublicStatus(
                ds,
                cleanCycle.isEmpty() ? null : cleanCycle,
                cleanLookup);

        if (found.isPresent()) {
            populateModel(model, tenant, publicCycles, cleanCycle, cleanLookup, found.get(), false, false, null);
        } else {
            populateModel(model, tenant, publicCycles, cleanCycle, cleanLookup, null, true, false, null);
        }
        return "lottery/public_status";
    }

    private static void populateModel(
            Model model,
            TenantDescriptor tenant,
            List<PublicCycleOption> publicCycles,
            String cycleCode,
            String publicLookupCode,
            PublicLotteryStatus statusResult,
            boolean notFound,
            boolean rateLimited,
            String error) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("publicCycles", publicCycles);
        model.addAttribute("cycleCode", cycleCode);
        model.addAttribute("publicLookupCode", publicLookupCode);
        model.addAttribute("statusResult", statusResult);
        model.addAttribute("notFound", notFound);
        model.addAttribute("rateLimited", rateLimited);
        model.addAttribute("error", error);
    }

    private static List<PublicCycleOption> loadPublicCycles(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT c.cycle_code, c.title, c.grade_level, sc.name AS school_name
                        FROM dbo.lottery_cycles AS c
                        JOIN dbo.schools AS sc ON sc.id = c.school_id
                        WHERE c.status COLLATE DATABASE_DEFAULT IN (N'open', N'committed', N'drawn', N'closed')
                        ORDER BY c.opens_at DESC, c.id DESC
                        """)
                .query((rs, n) -> new PublicCycleOption(
                        rs.getString("cycle_code"),
                        rs.getString("title"),
                        rs.getString("grade_level"),
                        rs.getString("school_name")))
                .list();
    }

    private static TenantDescriptor requireTenant() {
        return TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district"));
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static String sanitizeCode(String raw, int maxLen) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim().toUpperCase(Locale.ROOT);
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }
}
