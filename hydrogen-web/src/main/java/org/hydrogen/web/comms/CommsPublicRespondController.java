package org.hydrogen.web.comms;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.comms.CommsModels.FamilyFeedPostView;
import org.hydrogen.domain.comms.CommsModels.MagicLinkRespondView;
import org.hydrogen.domain.comms.CommsResponseService;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.security.ClientAddress;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.shell.UiShellContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Zero-login guardian magic-link responder ({@code /comms/respond/{token}}).
 *
 * <p>Authorization is the 256-bit opaque token in the URL; only its SHA-256 hash is stored and
 * resolved by {@link CommsResponseService#resolveMagicToken}. Served by the isolated
 * {@code @Order(10)} {@link CommsPublicSecurityConfig} chain (null security context, synchronizer CSRF,
 * nonce CSP, {@code Referrer-Policy: no-referrer}).
 *
 * <p>Safety invariants:
 * <ul>
 *   <li>Per-IP sliding-window throttle (60 requests per 5 minutes, hard-bounded key map).</li>
 *   <li>{@code Cache-Control: private, no-store} on every response, including redirects.</li>
 *   <li>Unknown, malformed, and unpublished tokens all answer an identical {@code 404}.</li>
 *   <li>Expired tokens render read-only and reject every write.</li>
 *   <li>Redirect error codes are fixed keys mapped to fixed messages; no request text is reflected.</li>
 * </ul>
 */
@Controller
@ConditionalOnDataWorkspaceRole
@NonStudentEndpoint(reason = "Zero-login guardian magic-link post responder")
public class CommsPublicRespondController {

    static final int MAX_REQUESTS = 60;
    static final Duration WINDOW = Duration.ofMinutes(5);
    static final int MAX_TRACKED_IPS = 10_000;
    private static final Pattern TOKEN_SHAPE = Pattern.compile("^[A-Za-z0-9_-]{8,128}$");
    private static final DateTimeFormatter WHEN_FMT = DateTimeFormatter.ofPattern("EEE, MMM d 'at' h:mm a", Locale.US);

    private static final Map<String, String> ERROR_MESSAGES = Map.of(
            "expired", "This link has expired. Please ask the school for a new link.",
            "full", "That sign-up slot is already full. Please choose another one.",
            "invalid", "We could not save your response. Please review your choice and try again.",
            "failed", "We could not save your response right now. Please try again in a moment.");

    private final TenantPoolManager pools;
    private final CommsResponseService responseService;
    private final TrustedProxyMatcher trustedProxies;
    private final ZoneId districtZone;
    private final Clock clock;
    private final Map<String, Deque<Long>> attempts = new ConcurrentHashMap<>();

    @Autowired
    public CommsPublicRespondController(
            TenantPoolManager pools,
            CommsResponseService responseService,
            ObjectProvider<TrustedProxyMatcher> trustedProxiesProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        this(
                pools,
                responseService,
                trustedProxiesProvider != null
                        ? trustedProxiesProvider.getIfAvailable(
                                () -> new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128")))
                        : new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128")),
                ZoneId.of(timeZone),
                Clock.systemUTC());
    }

    public CommsPublicRespondController(
            TenantPoolManager pools,
            CommsResponseService responseService,
            TrustedProxyMatcher trustedProxies,
            ZoneId districtZone,
            Clock clock) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.responseService = Objects.requireNonNull(responseService, "responseService");
        this.trustedProxies = Objects.requireNonNull(trustedProxies, "trustedProxies");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ---- GET /comms/respond/{token} --------------------------------------------------------------------

    @GetMapping("/comms/respond/{token}")
    @NonStudentEndpoint(reason = "Zero-login guardian magic-link post responder; shows only the post and first names")
    public ModelAndView show(
            @PathVariable("token") String token,
            @RequestParam(name = "saved", required = false) String saved,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response) {
        guard(request, response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        MagicLinkRespondView view = resolve(ds, token);
        FamilyFeedPostView post = view.post();

        Long schoolId = view.schoolId();
        boolean hasSchool = schoolId != null && schoolId > 0;
        String districtName = UiShellContext.resolveDistrictName(tenant.displayName());
        String schoolName = hasSchool && view.schoolName() != null && !view.schoolName().isBlank()
                ? view.schoolName()
                : null;
        String logoUrl = hasSchool ? UiShellContext.schoolLogoUrl(schoolId) : null;
        if (logoUrl == null) {
            logoUrl = UiShellContext.districtLogoUrl();
        }
        String accentClass = hasSchool
                ? UiShellContext.schoolAccentBodyClass(schoolId)
                : UiShellContext.districtAccentBodyClass();

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", districtName);
        model.put("schoolName", schoolName);
        model.put("brandThemeHref", UiShellContext.brandThemeCssHref());
        model.put("logoUrl", logoUrl);
        model.put("accentClass", accentClass);
        model.put("token", token);
        model.put("view", view);
        model.put("post", post);
        model.put("expired", view.expired());
        model.put("saved", "1".equals(saved));
        model.put("errorMessage", error == null ? null : ERROR_MESSAGES.get(error));
        model.put("eventLabel", formatWhen(post.eventStartsAt()));
        model.put("dueLabel", formatWhen(post.responseDueAt()));
        return new ModelAndView("comms/public_respond", model);
    }

    // ---- POST handlers ---------------------------------------------------------------------------------

    @PostMapping("/comms/respond/{token}/rsvp")
    @NonStudentEndpoint(reason = "Zero-login guardian magic-link RSVP; no student PII")
    public ModelAndView rsvp(
            @PathVariable("token") String token,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "note", required = false) String note,
            HttpServletRequest request,
            HttpServletResponse response) {
        return respond(token, request, response, (ds, recipientId) ->
                responseService.submitRsvp(ds, recipientId, status, note, "magic_link"));
    }

    @PostMapping("/comms/respond/{token}/claim")
    @NonStudentEndpoint(reason = "Zero-login guardian magic-link volunteer or supply claim; no student PII")
    public ModelAndView claim(
            @PathVariable("token") String token,
            @RequestParam(name = "itemId", required = false) Long itemId,
            @RequestParam(name = "qty", required = false, defaultValue = "1") int qty,
            @RequestParam(name = "note", required = false) String note,
            HttpServletRequest request,
            HttpServletResponse response) {
        return respond(token, request, response, (ds, recipientId) -> {
            requireItem(itemId);
            responseService.claimSignupItem(ds, recipientId, itemId, qty, note, "magic_link");
        });
    }

    @PostMapping("/comms/respond/{token}/release")
    @NonStudentEndpoint(reason = "Zero-login guardian magic-link slot release; no student PII")
    public ModelAndView release(
            @PathVariable("token") String token,
            @RequestParam(name = "itemId", required = false) Long itemId,
            HttpServletRequest request,
            HttpServletResponse response) {
        return respond(token, request, response, (ds, recipientId) -> {
            requireItem(itemId);
            responseService.releaseSignupClaim(ds, recipientId, itemId);
        });
    }

    @PostMapping("/comms/respond/{token}/poll")
    @NonStudentEndpoint(reason = "Zero-login guardian magic-link poll vote; no student PII")
    public ModelAndView poll(
            @PathVariable("token") String token,
            @RequestParam(name = "itemId", required = false) Long itemId,
            HttpServletRequest request,
            HttpServletResponse response) {
        return respond(token, request, response, (ds, recipientId) -> {
            requireItem(itemId);
            responseService.submitPollVote(ds, recipientId, itemId, "magic_link");
        });
    }

    @PostMapping("/comms/respond/{token}/ack")
    @NonStudentEndpoint(reason = "Zero-login guardian magic-link acknowledgment; no student PII")
    public ModelAndView acknowledge(
            @PathVariable("token") String token,
            HttpServletRequest request,
            HttpServletResponse response) {
        return respond(token, request, response, (ds, recipientId) ->
                responseService.acknowledgePost(ds, recipientId, "magic_link"));
    }

    // ---- Internals -------------------------------------------------------------------------------------

    @FunctionalInterface
    private interface ResponseAction {
        void run(DataSource ds, long recipientId);
    }

    private ModelAndView respond(
            String token, HttpServletRequest request, HttpServletResponse response, ResponseAction action) {
        guard(request, response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        MagicLinkRespondView view = resolve(ds, token);
        if (view.expired()) {
            return redirect(token, "error", "expired");
        }
        try {
            action.run(ds, view.recipientId());
        } catch (IllegalStateException ex) {
            String msg = ex.getMessage();
            boolean full = msg != null && msg.toLowerCase(Locale.ROOT).contains("full");
            return redirect(token, "error", full ? "full" : "failed");
        } catch (IllegalArgumentException ex) {
            return redirect(token, "error", "invalid");
        }
        return redirect(token, "saved", "1");
    }

    private MagicLinkRespondView resolve(DataSource ds, String token) {
        if (token == null || !TOKEN_SHAPE.matcher(token).matches()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Link not found");
        }
        Optional<MagicLinkRespondView> found = responseService.resolveMagicToken(ds, token);
        return found.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Link not found"));
    }

    private static void requireItem(Long itemId) {
        if (itemId == null || itemId <= 0) {
            throw new IllegalArgumentException("Choose an option.");
        }
    }

    private static ModelAndView redirect(String token, String param, String value) {
        // The token is validated against TOKEN_SHAPE before any redirect is built, so it is URL-safe.
        RedirectView redirect = new RedirectView("/comms/respond/" + token + "?" + param + "=" + value, true, false, false);
        redirect.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(redirect);
    }

    private String formatWhen(Instant instant) {
        return instant == null ? null : WHEN_FMT.format(instant.atZone(districtZone));
    }

    /** Applies no-store headers, then the per-IP throttle. Throws 429 when the client is over the limit. */
    private void guard(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
        String ip = ClientAddress.of(request, trustedProxies);
        if (!tryAcquire(ip)) {
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(WINDOW.toSeconds()));
            throw new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS, "Too many requests from this connection. Please wait and try again.");
        }
    }

    boolean tryAcquire(String clientIp) {
        long now = clock.millis();
        long cutoff = now - WINDOW.toMillis();
        String key = clientIp == null || clientIp.isBlank() ? "unknown" : clientIp.trim();
        if (!attempts.containsKey(key) && attempts.size() >= MAX_TRACKED_IPS) {
            pruneStale(cutoff);
            if (attempts.size() >= MAX_TRACKED_IPS) {
                // Hard bound: new clients share one overflow bucket rather than growing the map.
                key = "overflow";
            }
        }
        boolean[] allowed = {false};
        attempts.compute(key, (k, existing) -> {
            Deque<Long> deque = existing == null ? new ArrayDeque<>() : existing;
            while (!deque.isEmpty() && deque.peekFirst() <= cutoff) {
                deque.pollFirst();
            }
            if (deque.size() < MAX_REQUESTS) {
                deque.addLast(now);
                allowed[0] = true;
            }
            return deque;
        });
        return allowed[0];
    }

    private void pruneStale(long cutoff) {
        attempts.keySet().forEach(k -> attempts.computeIfPresent(
                k, (ignored, d) -> d.isEmpty() || d.peekLast() <= cutoff ? null : d));
    }

    private static TenantDescriptor requireTenant() {
        return TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district"));
    }
}
