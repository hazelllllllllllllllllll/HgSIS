package org.hydrogen.web.signage;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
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
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.kiosk.KioskMode;
import org.hydrogen.domain.kiosk.KioskStationModels.ResolvedStation;
import org.hydrogen.domain.kiosk.KioskStationService;
import org.hydrogen.domain.signage.TvSignageModels.LiveHonorRollBlock;
import org.hydrogen.domain.signage.TvSignageModels.LiveSignageWidgetsData;
import org.hydrogen.domain.signage.TvSignageModels.ResolvedTvPlaybackPayload;
import org.hydrogen.domain.signage.TvSignageModels.SignageSlideView;
import org.hydrogen.domain.signage.TvSignageModels.SlideElement;
import org.hydrogen.domain.signage.TvSignageService;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.kiosk.KioskStationController;
import org.hydrogen.web.security.ClientAddress;
import org.hydrogen.web.security.SignInRateLimiter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import tools.jackson.databind.json.JsonMapper;

/**
 * The paired hallway TV player.
 *
 * <ul>
 *   <li>{@code POST /kiosk/signage/accept-handoff}: the central pairing screen hands the one-time district device
 *       token over with a top-level form post (or a native app posts JSON). The token is verified as a live
 *       {@link KioskMode#TV_SIGNAGE} station and stored in the same {@code HttpOnly} {@code HYDROGEN_KIOSK_DEVICE}
 *       cookie the other kiosk modes use.</li>
 *   <li>{@code GET /kiosk/signage}: the 16:9 player page. The first payload rides in a {@code data-initial-payload}
 *       attribute (no inline script); {@code /js/tv-signage-player.js} renders it and refreshes every 30 seconds
 *       from {@code GET /kiosk/signage/deck}.</li>
 *   <li>{@code GET /api/v1/tv/signage/deck}: the same payload for native TV apps, authenticated with the
 *       {@code X-Kiosk-Device-Token} header (or the device cookie when one is sent).</li>
 * </ul>
 *
 * <p>The device cookie keeps the {@code /kiosk} path {@link KioskStationController} writes and clears, so
 * {@code /kiosk/unpair} still removes it; the browser player therefore refreshes from {@code /kiosk/signage/deck}.
 *
 * <p>Payload FERPA rules live in {@link TvSignageService}: honor roll names are first name plus last initial and
 * exclude every directory opt-out and every active stability case.
 */
@Controller
@ConditionalOnDataWorkspaceRole
public class TvSignagePlayerController {

    public static final String DEVICE_TOKEN_HEADER = "X-Kiosk-Device-Token";
    static final String PLAYER_PATH = "/kiosk/signage";
    static final String PAIR_PATH = "/tv/pair";
    private static final Duration DEVICE_COOKIE_MAX_AGE = Duration.ofDays(365);
    private static final SignInRateLimiter.Limit HANDOFF_LIMIT = new SignInRateLimiter.Limit(20, Duration.ofMinutes(5));
    private static final int MAX_JSON_BODY_BYTES = 8192;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final TenantPoolManager pools;
    private final KioskStationService kioskService;
    private final TvSignageService signageService;
    private final TrustedProxyMatcher trustedProxies;
    private final boolean secureCookie;
    private final SignInRateLimiter rateLimiter = new SignInRateLimiter(Clock.systemUTC());

    public TvSignagePlayerController(
            TenantPoolManager pools,
            KioskStationService kioskService,
            TvSignageService signageService,
            ObjectProvider<TrustedProxyMatcher> trustedProxies,
            @Value("${hydrogen.auth.session.secure-cookie:true}") boolean secureCookie) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.kioskService = Objects.requireNonNull(kioskService, "kioskService");
        this.signageService = Objects.requireNonNull(signageService, "signageService");
        this.trustedProxies = trustedProxies.getIfAvailable(
                () -> new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128")));
        this.secureCookie = secureCookie;
    }

    // ---- 1. Central handoff -> device cookie ------------------------------------------------------------

    @PostMapping("/kiosk/signage/accept-handoff")
    @ResponseBody
    @NonStudentEndpoint(reason = "Exchanges a one-time TV device token for the device-scoped kiosk cookie")
    public ResponseEntity<?> acceptHandoff(HttpServletRequest request, HttpServletResponse response) throws IOException {
        boolean jsonClient = isJsonRequest(request);
        String clientIp = ClientAddress.of(request, trustedProxies);
        if (!rateLimiter.tryAcquire("tv-handoff", clientIp, HANDOFF_LIMIT)) {
            return handoffFailure(jsonClient, HttpStatus.TOO_MANY_REQUESTS, "rate_limited",
                    "Too many pairing attempts. Wait a few minutes.");
        }
        String rawToken = jsonClient ? readJsonDeviceToken(request) : request.getParameter("deviceToken");
        if (rawToken == null || rawToken.isBlank() || rawToken.length() > 128) {
            return handoffFailure(jsonClient, HttpStatus.UNAUTHORIZED, "invalid_device_token",
                    "This TV could not be connected. Show a new pairing code and try again.");
        }
        DataSource ds = currentDataSource();
        Optional<ResolvedStation> existingCookie = resolveFromCookie(request);
        if (existingCookie.isPresent()
                && existingCookie.get().isActive()
                && existingCookie.get().mode() != KioskMode.TV_SIGNAGE) {
            return handoffFailure(jsonClient, HttpStatus.CONFLICT, "kiosk_mode_conflict",
                    "This device is already paired to another kiosk mode. Unpair it first.");
        }
        Optional<ResolvedStation> stationOpt =
                kioskService.resolveByDeviceToken(ds, rawToken.trim(), clientIp);
        if (stationOpt.isEmpty() || stationOpt.get().mode() != KioskMode.TV_SIGNAGE) {
            return handoffFailure(jsonClient, HttpStatus.UNAUTHORIZED, "invalid_device_token",
                    "This TV could not be connected. Show a new pairing code and try again.");
        }
        if (stationOpt.get().isLocked()) {
            return handoffFailure(jsonClient, HttpStatus.LOCKED, "station_paused",
                    "This TV is paused by a school administrator.");
        }

        writeDeviceCookie(response, request, rawToken.trim());
        response.addHeader(HttpHeaders.VARY, "Cookie");
        if (jsonClient) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("redirectUrl", PLAYER_PATH);
            return ResponseEntity.ok().headers(CentralTvPairingController.apiHeaders()).body(body);
        }
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("X-Content-Type-Options", "nosniff")
                .location(URI.create(PLAYER_PATH))
                .build();
    }

    // ---- 2. The 16:9 browser player ---------------------------------------------------------------------

    @GetMapping(PLAYER_PATH)
    @NonStudentEndpoint(reason = "Hallway TV player; FERPA-filtered public signage only (first name + last initial)")
    public String player(HttpServletRequest request, HttpServletResponse response, Model model) {
        noStore(response);
        DataSource ds = currentDataSource();
        Optional<ResolvedStation> stationOpt = resolveFromCookie(request);
        if (stationOpt.isEmpty()) {
            return "redirect:" + PAIR_PATH;
        }
        ResolvedStation station = stationOpt.get();
        if (station.isLocked()) {
            return "redirect:/kiosk";
        }
        if (station.mode() != KioskMode.TV_SIGNAGE) {
            return "redirect:" + station.mode().kioskPath();
        }
        String payloadJson = "";
        try {
            ResolvedTvPlaybackPayload payload = sanitizeForPublicTv(
                    signageService.resolvePlaybackPayload(ds, station, null));
            payloadJson = JSON.writeValueAsString(payload);
        } catch (RuntimeException ex) {
            // The player falls back to its saved offline copy and retries on its 30-second refresh.
            payloadJson = "";
        }
        model.addAttribute("payloadJson", payloadJson);
        model.addAttribute("schoolName", station.schoolName() == null ? "" : station.schoolName());
        model.addAttribute("stationName", station.stationName() == null ? "" : station.stationName());
        return "signage/tv_player";
    }

    /** Same-origin refresh for the browser player (the {@code /kiosk}-scoped device cookie is sent here). */
    @GetMapping(value = PLAYER_PATH + "/deck", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    @NonStudentEndpoint(reason = "Hallway TV deck refresh; FERPA-filtered public signage only (first name + last initial)")
    public ResponseEntity<?> playerDeck(HttpServletRequest request, HttpServletResponse response) {
        response.addHeader(HttpHeaders.VARY, "Cookie");
        return deckFor(readDeviceCookie(request), request);
    }

    // ---- 3. Native TV app deck API --------------------------------------------------------------------

    @GetMapping(value = "/api/v1/tv/signage/deck", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    @NonStudentEndpoint(reason = "Hallway TV deck for native TV apps; FERPA-filtered public signage only")
    public ResponseEntity<?> apiDeck(HttpServletRequest request, HttpServletResponse response) {
        response.addHeader(HttpHeaders.VARY, DEVICE_TOKEN_HEADER + ", Cookie");
        String rawToken = request.getHeader(DEVICE_TOKEN_HEADER);
        if (rawToken == null || rawToken.isBlank()) {
            rawToken = readDeviceCookie(request);
        }
        return deckFor(rawToken, request);
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private ResponseEntity<?> deckFor(String rawToken, HttpServletRequest request) {
        DataSource ds = currentDataSource();
        if (rawToken == null || rawToken.isBlank()) {
            return CentralTvPairingController.error(HttpStatus.UNAUTHORIZED, "unpaired", "This TV is not paired.");
        }
        Optional<ResolvedStation> stationOpt =
                kioskService.resolveByDeviceToken(ds, rawToken.trim(), ClientAddress.of(request, trustedProxies));
        if (stationOpt.isEmpty() || stationOpt.get().mode() != KioskMode.TV_SIGNAGE) {
            return CentralTvPairingController.error(HttpStatus.UNAUTHORIZED, "unpaired", "This TV is not paired.");
        }
        if (stationOpt.get().isLocked()) {
            return CentralTvPairingController.error(HttpStatus.LOCKED, "station_paused",
                    "This TV is paused by a school administrator.");
        }
        ResolvedTvPlaybackPayload payload = sanitizeForPublicTv(
                signageService.resolvePlaybackPayload(ds, stationOpt.get(), null));
        return ResponseEntity.ok().headers(CentralTvPairingController.apiHeaders()).body(payload);
    }

    /**
     * Strips confidentiality metadata ({@code suppressedOptOutCount}) from public TV playback responses
     * and omits honor roll entries entirely whenever no active slide renders {@code widget_honor_roll}.
     */
    private static ResolvedTvPlaybackPayload sanitizeForPublicTv(ResolvedTvPlaybackPayload raw) {
        if (raw == null || raw.liveData() == null) {
            return raw;
        }
        boolean hasHonorRollWidget = false;
        for (SignageSlideView slide : raw.activeSlides()) {
            for (SlideElement element : slide.elements()) {
                if ("widget_honor_roll".equals(element.kind())) {
                    hasHonorRollWidget = true;
                    break;
                }
            }
            if (hasHonorRollWidget) {
                break;
            }
        }
        LiveSignageWidgetsData ld = raw.liveData();
        LiveHonorRollBlock hr = ld.honorRoll();
        LiveHonorRollBlock sanitizedHr = hasHonorRollWidget && hr != null
                ? new LiveHonorRollBlock(hr.termLabel(), hr.eligibleCount(), 0, hr.entries())
                : new LiveHonorRollBlock(hr != null ? hr.termLabel() : "", 0, 0, List.of());
        LiveSignageWidgetsData sanitizedLd = new LiveSignageWidgetsData(
                ld.bellSchedule(),
                ld.announcements(),
                ld.pbis(),
                sanitizedHr,
                ld.cafeteriaMenu(),
                ld.athletics(),
                ld.buses(),
                ld.attendance());
        return new ResolvedTvPlaybackPayload(
                raw.stationId(),
                raw.stationName(),
                raw.roomLabel(),
                raw.schoolId(),
                raw.schoolName(),
                raw.districtName(),
                raw.branding(),
                raw.deck(),
                raw.activeSlides(),
                raw.emergencyOverride(),
                sanitizedLd,
                raw.generatedAt(),
                raw.meta());
    }

    private ResponseEntity<?> handoffFailure(boolean jsonClient, HttpStatus status, String code, String message) {
        if (jsonClient) {
            return CentralTvPairingController.error(status, code, message);
        }
        // A TV browser: start over with a fresh code on this district's own pairing screen.
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("X-Content-Type-Options", "nosniff")
                .location(URI.create(PAIR_PATH + "?fresh=1"))
                .build();
    }

    private static boolean isJsonRequest(HttpServletRequest request) {
        String contentType = request.getContentType();
        return contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith(MediaType.APPLICATION_JSON_VALUE);
    }

    private static String readJsonDeviceToken(HttpServletRequest request) throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(MAX_JSON_BODY_BYTES);
        if (bytes.length == 0) {
            return null;
        }
        try {
            Map<?, ?> body = JSON.readValue(new String(bytes, StandardCharsets.UTF_8), Map.class);
            Object token = body == null ? null : body.get("deviceToken");
            return token == null ? null : token.toString();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private Optional<ResolvedStation> resolveFromCookie(HttpServletRequest request) {
        String rawToken = readDeviceCookie(request);
        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        return kioskService.resolveByDeviceToken(
                currentDataSource(), rawToken, ClientAddress.of(request, trustedProxies));
    }

    private DataSource currentDataSource() {
        return pools.primaryFor(TenantContext.requireCurrent());
    }

    private static String readDeviceCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (KioskStationController.DEVICE_COOKIE_NAME.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }

    /** Byte-for-byte the cookie {@link KioskStationController} writes on {@code /kiosk/pair}. */
    private void writeDeviceCookie(HttpServletResponse response, HttpServletRequest request, String rawToken) {
        ResponseCookie cookie = ResponseCookie.from(KioskStationController.DEVICE_COOKIE_NAME, rawToken)
                .httpOnly(true)
                .secure(secureCookie && request.isSecure())
                .sameSite("Lax")
                .path("/kiosk")
                .maxAge(DEVICE_COOKIE_MAX_AGE)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.addHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }
}
