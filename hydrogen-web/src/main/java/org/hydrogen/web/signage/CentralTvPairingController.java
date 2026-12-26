package org.hydrogen.web.signage;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.signage.CentralTvPairingService;
import org.hydrogen.domain.signage.TvSignageModels.StartedTvPairing;
import org.hydrogen.domain.signage.TvSignageModels.TvPairingPollResult;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.security.ClientAddress;
import org.hydrogen.web.security.CspNonceFilter;
import org.hydrogen.web.security.SignInRateLimiter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * Central multi-district / multi-school TV pairing.
 *
 * <ul>
 *   <li>{@code GET /tv/pair} and the two JSON pairing calls run with <em>no</em> district {@code Host} header
 *       ({@code DistrictRoutingFilter#CENTRAL_TV_PAIR_PATHS}), so a hallway TV browser or fleet TV app only ever
 *       needs one central address and shows a 6-character code an admin claims from any district.</li>
 *   <li>{@code POST /api/v1/tv/mdm/enroll} runs inside a district and redeems a building MDM enrollment token for a
 *       zero-touch pairing.</li>
 * </ul>
 *
 * <p>Security: {@link TvSignageSecurityConfig} ({@code @Order(0)}). None of these routes read or write student data.
 */
@Controller
@ConditionalOnDataWorkspaceRole
public class CentralTvPairingController {

    private static final SignInRateLimiter.Limit START_LIMIT = new SignInRateLimiter.Limit(30, Duration.ofMinutes(5));
    /** One TV polls every 3s (100 per 5 min); leave room for a handful of TVs behind one school NAT address. */
    private static final SignInRateLimiter.Limit POLL_LIMIT = new SignInRateLimiter.Limit(1500, Duration.ofMinutes(5));
    private static final SignInRateLimiter.Limit MDM_LIMIT = new SignInRateLimiter.Limit(30, Duration.ofMinutes(5));

    private final ObjectProvider<CentralTvPairingService> pairingServiceProvider;
    private final ObjectProvider<TenantPoolManager> poolsProvider;
    private final ObjectProvider<TenantRegistry> registryProvider;
    private final TrustedProxyMatcher trustedProxies;
    private final SignInRateLimiter rateLimiter = new SignInRateLimiter(Clock.systemUTC());

    public CentralTvPairingController(
            ObjectProvider<CentralTvPairingService> pairingServiceProvider,
            ObjectProvider<TenantPoolManager> poolsProvider,
            ObjectProvider<TenantRegistry> registryProvider,
            ObjectProvider<TrustedProxyMatcher> trustedProxies) {
        this.pairingServiceProvider = Objects.requireNonNull(pairingServiceProvider, "pairingServiceProvider");
        this.poolsProvider = Objects.requireNonNull(poolsProvider, "poolsProvider");
        this.registryProvider = Objects.requireNonNull(registryProvider, "registryProvider");
        this.trustedProxies = trustedProxies.getIfAvailable(
                () -> new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128")));
    }

    // ---- 1. Central 10-foot pairing screen ---------------------------------------------------------------

    @GetMapping("/tv/pair")
    @NonStudentEndpoint(reason = "Central TV pairing code screen; shows no student data and needs no district host")
    public String pairScreen(
            @RequestParam(name = "fresh", required = false) String fresh,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        // The handoff is a top-level form post to the claiming district's own origin, which the default
        // form-action 'self' would refuse. Widen form-action only, for this one page, to http(s) origins.
        String nonce = CspNonceFilter.currentNonce(request);
        String handoffTargets = request.isSecure() ? "https:" : "https: http:";
        response.setHeader("Content-Security-Policy", "default-src 'self'; "
                + "script-src 'self' 'nonce-" + nonce + "'; "
                + "style-src 'self' 'nonce-" + nonce + "'; "
                + "img-src 'self' data:; "
                + "font-src 'self'; "
                + "connect-src 'self'; "
                + "object-src 'none'; "
                + "base-uri 'none'; "
                + "frame-ancestors 'none'; "
                + "form-action 'self' " + handoffTargets);
        model.addAttribute("freshStart", fresh != null && !fresh.isBlank() && !"0".equals(fresh));
        return "signage/tv_pair";
    }

    // ---- 2. Central JSON pairing API -------------------------------------------------------------------

    @PostMapping(value = "/api/v1/tv/pair/start", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    @NonStudentEndpoint(reason = "Starts an anonymous central TV pairing session; returns only a code and poll secret")
    public ResponseEntity<?> start(
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest request) {
        String clientIp = ClientAddress.of(request, trustedProxies);
        if (!rateLimiter.tryAcquire("tv-pair-start", clientIp, START_LIMIT)) {
            return error(HttpStatus.TOO_MANY_REQUESTS, "rate_limited", "Too many pairing codes requested. Wait a few minutes.");
        }
        CentralTvPairingService service = pairingServiceProvider.getIfAvailable();
        if (service == null || !service.isAvailable()) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "pairing_unavailable", "Central TV pairing is not configured.");
        }
        try {
            StartedTvPairing started = service.startPairing(
                    stringField(body, "deviceLabel"), stringField(body, "devicePlatform"), clientIp);
            return ResponseEntity.ok().headers(apiHeaders()).body(started);
        } catch (IllegalStateException ex) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "pairing_unavailable", "Central TV pairing is not configured.");
        }
    }

    @PostMapping(value = "/api/v1/tv/pair/poll", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    @NonStudentEndpoint(reason = "Polls a central TV pairing session; returns only district routing and a device token")
    public ResponseEntity<?> poll(
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest request) {
        String clientIp = ClientAddress.of(request, trustedProxies);
        if (!rateLimiter.tryAcquire("tv-pair-poll", clientIp, POLL_LIMIT)) {
            return error(HttpStatus.TOO_MANY_REQUESTS, "rate_limited", "Polling too quickly. Slow down.");
        }
        CentralTvPairingService service = pairingServiceProvider.getIfAvailable();
        if (service == null || !service.isAvailable()) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "pairing_unavailable", "Central TV pairing is not configured.");
        }
        try {
            TvPairingPollResult result = service.pollPairing(stringField(body, "pollSecret"));
            if ("claimed".equals(result.status()) && !isTrustedClaimedBaseUrl(result)) {
                return ResponseEntity.ok().headers(apiHeaders()).body(TvPairingPollResult.expired());
            }
            return ResponseEntity.ok().headers(apiHeaders()).body(result);
        } catch (IllegalStateException ex) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "pairing_unavailable", "Central TV pairing is not configured.");
        }
    }

    // ---- 3. Zero-touch MDM enrollment (district host) ------------------------------------------------------

    @PostMapping(value = "/api/v1/tv/mdm/enroll", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    @NonStudentEndpoint(reason = "Redeems a building MDM enrollment token for a TV device token; no student data")
    public ResponseEntity<?> mdmEnroll(
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest request) {
        String clientIp = ClientAddress.of(request, trustedProxies);
        if (!rateLimiter.tryAcquire("tv-mdm-enroll", clientIp, MDM_LIMIT)) {
            return error(HttpStatus.TOO_MANY_REQUESTS, "rate_limited", "Too many enrollment attempts. Wait a few minutes.");
        }
        CentralTvPairingService service = pairingServiceProvider.getIfAvailable();
        TenantPoolManager pools = poolsProvider.getIfAvailable();
        if (service == null || pools == null) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "enrollment_unavailable", "TV enrollment is not available.");
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        Optional<TvPairingPollResult> enrolled = service.redeemMdmEnrollmentToken(
                ds,
                tenant.slug(),
                tenant.displayName(),
                requestOrigin(request),
                stringField(body, "enrollmentToken"),
                stringField(body, "deviceLabel"),
                clientIp);
        if (enrolled.isEmpty()) {
            return error(HttpStatus.UNAUTHORIZED, "invalid_enrollment_token",
                    "That enrollment token is not valid or was revoked.");
        }
        return ResponseEntity.ok().headers(apiHeaders()).body(enrolled.get());
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private boolean isTrustedClaimedBaseUrl(TvPairingPollResult result) {
        String raw = result.districtBaseUrl();
        if (raw == null || raw.isBlank()) {
            return true;
        }
        URI uri;
        try {
            uri = URI.create(raw.trim());
        } catch (IllegalArgumentException ex) {
            return false;
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if ((!"https".equals(scheme) && !"http".equals(scheme))
                || uri.getUserInfo() != null
                || uri.getHost() == null
                || uri.getHost().isBlank()) {
            return false;
        }
        TenantRegistry registry = registryProvider.getIfAvailable();
        if (registry == null || result.districtSlug() == null || result.districtSlug().isBlank()) {
            return true;
        }
        Optional<TenantDescriptor> resolved = registry.findByHost(uri.getHost().toLowerCase(Locale.ROOT));
        return resolved.isPresent() && resolved.get().slug().equals(result.districtSlug());
    }

    /** {@code scheme://host[:port]} as the device reached us (after {@code PublicOriginFilter}). */
    static String requestOrigin(HttpServletRequest request) {
        String scheme = request.getScheme() == null ? "https" : request.getScheme().toLowerCase(Locale.ROOT);
        String host = request.getServerName();
        if (host == null || host.isBlank()) {
            host = "localhost";
        }
        if (host.indexOf(':') >= 0 && !host.startsWith("[")) {
            host = "[" + host + "]";
        }
        int port = request.getServerPort();
        boolean defaultPort = port <= 0
                || ("https".equals(scheme) && port == 443)
                || ("http".equals(scheme) && port == 80);
        return scheme + "://" + host + (defaultPort ? "" : ":" + port);
    }

    private static String stringField(Map<String, Object> body, String key) {
        if (body == null) {
            return null;
        }
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        String s = value.toString();
        return s.length() > 512 ? s.substring(0, 512) : s;
    }

    static HttpHeaders apiHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.CACHE_CONTROL, "private, no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    static ResponseEntity<Map<String, Object>> error(HttpStatus status, String code, String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code);
        err.put("message", message);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", err);
        return ResponseEntity.status(status).headers(apiHeaders()).body(body);
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }
}
