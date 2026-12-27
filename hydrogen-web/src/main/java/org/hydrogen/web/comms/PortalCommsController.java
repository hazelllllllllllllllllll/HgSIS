package org.hydrogen.web.comms;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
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
import org.hydrogen.domain.comms.CommsModels.FamilyFeedPostView;
import org.hydrogen.domain.comms.CommsModels.GuardianDeliveryPrefs;
import org.hydrogen.domain.comms.CommsResponseService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.portals.PortalChromeLoader;
import org.hydrogen.web.portals.PortalChromeModel;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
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
 * Family Portal School Feed ({@code /portal/comms}): a pinned Action Needed strip above a calm
 * chronological School and Class Feed, plus the guardian's Smart 6 PM Digest vs. Instant preferences.
 *
 * <p>Security and FERPA invariants:
 * <ul>
 *   <li>Served by the main authenticated chain ({@code /portal/**}); the signed-in guardian is resolved from
 *       the session via {@link CommsResponseService#findGuardianIdByUserId}. Non-guardian accounts (for
 *       example student viewers) receive {@code 403}.</li>
 *   <li>Every handler is audited with {@code @AuditsStudentAccess(action = "portal_comms")}.</li>
 *   <li>Every write verifies {@link CommsResponseService#recipientBelongsToGuardian} and answers {@code 403}
 *       for another family's recipient row.</li>
 *   <li>{@code Cache-Control: private, no-store} and {@code Vary: Cookie} on every response; redirect
 *       parameters carry only fixed codes, never names or free text.</li>
 * </ul>
 */
@Controller
@ConditionalOnDataWorkspaceRole
@AuditsStudentAccess(action = "portal_comms")
public class PortalCommsController {

    private static final DateTimeFormatter WHEN_FMT = DateTimeFormatter.ofPattern("EEE, MMM d 'at' h:mm a", Locale.US);
    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US);

    private static final Map<String, String> NOTICES = Map.of(
            "prefs_saved", "We saved your notification preferences.",
            "saved", "We saved your response.");
    private static final Map<String, String> ERRORS = Map.of(
            "full", "That sign-up slot is already full. Please choose another one.",
            "invalid", "We could not save your response. Please review your choice and try again.",
            "failed", "We could not save your response right now. Please try again in a moment.");

    /** Display strings for one feed card, keyed by recipient id in the page model. */
    public record PostLabels(String published, String event, String due) {}

    private final TenantPoolManager pools;
    private final CommsResponseService responseService;
    private final PortalAccessService portalService;
    private final PortalChromeLoader portalChromeLoader;
    private final ZoneId districtZone;

    @Autowired
    public PortalCommsController(
            TenantPoolManager pools,
            CommsResponseService responseService,
            ObjectProvider<PortalAccessService> portalServiceProvider,
            ObjectProvider<PortalChromeLoader> portalChromeLoaderProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.responseService = Objects.requireNonNull(responseService, "responseService");
        PortalAccessService resolvedPortal =
                portalServiceProvider != null ? portalServiceProvider.getIfAvailable() : null;
        this.portalService = resolvedPortal != null ? resolvedPortal : new PortalAccessService();
        PortalChromeLoader resolvedChrome =
                portalChromeLoaderProvider != null ? portalChromeLoaderProvider.getIfAvailable() : null;
        this.portalChromeLoader = resolvedChrome != null ? resolvedChrome : new PortalChromeLoader(this.portalService);
        this.districtZone = ZoneId.of(timeZone);
    }

    // ---- GET /portal/comms -----------------------------------------------------------------------------

    @GetMapping("/portal/comms")
    @AuditsStudentAccess(action = "portal_comms")
    public ModelAndView showFeed(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long guardianId = requireGuardian(ds, actor);

        List<FamilyFeedPostView> feed = responseService.listFamilyFeed(ds, guardianId);
        List<FamilyFeedPostView> actionNeededPosts = new ArrayList<>();
        List<FamilyFeedPostView> newsFeedPosts = new ArrayList<>();
        Map<Long, PostLabels> labels = new LinkedHashMap<>();
        for (FamilyFeedPostView post : feed) {
            (post.actionNeeded() ? actionNeededPosts : newsFeedPosts).add(post);
            labels.put(post.recipientId(), new PostLabels(
                    formatDay(post.publishedAt()), formatWhen(post.eventStartsAt()), formatWhen(post.responseDueAt())));
        }
        GuardianDeliveryPrefs prefs = responseService.loadGuardianPrefs(ds, guardianId);
        PortalChromeModel portalChrome = portalChromeLoader.load(ds, actor, null, PortalChromeModel.TAB_HOME);

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/portal/comms");
        model.put("portalChrome", portalChrome);
        model.put("actionNeededPosts", List.copyOf(actionNeededPosts));
        model.put("newsFeedPosts", List.copyOf(newsFeedPosts));
        model.put("labels", labels);
        model.put("prefs", prefs);
        model.put("notice", notice == null ? null : NOTICES.get(notice));
        model.put("error", error == null ? null : ERRORS.get(error));
        return new ModelAndView("portals/comms", model);
    }

    // ---- POST /portal/comms/prefs ----------------------------------------------------------------------

    @PostMapping("/portal/comms/prefs")
    @AuditsStudentAccess(action = "portal_comms")
    public ModelAndView savePrefs(
            @RequestParam(name = "deliveryMode", required = false) String deliveryMode,
            @RequestParam(name = "preferEmail", required = false) String preferEmail,
            @RequestParam(name = "preferSms", required = false) String preferSms,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long guardianId = requireGuardian(ds, actor);
        GuardianDeliveryPrefs current = responseService.loadGuardianPrefs(ds, guardianId);
        responseService.saveGuardianPrefs(
                ds,
                guardianId,
                deliveryMode,
                current.digestHourLocal(),
                preferEmail != null,
                preferSms != null);
        return redirect("notice", "prefs_saved");
    }

    // ---- POST /portal/comms/{recipientId}/... ----------------------------------------------------------

    @PostMapping("/portal/comms/{recipientId}/rsvp")
    @AuditsStudentAccess(action = "portal_comms")
    public ModelAndView rsvp(
            @PathVariable("recipientId") long recipientId,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "note", required = false) String note,
            HttpServletRequest request,
            HttpServletResponse response) {
        return respond(recipientId, request, response, ds ->
                responseService.submitRsvp(ds, recipientId, status, note, "portal"));
    }

    @PostMapping("/portal/comms/{recipientId}/claim")
    @AuditsStudentAccess(action = "portal_comms")
    public ModelAndView claim(
            @PathVariable("recipientId") long recipientId,
            @RequestParam(name = "itemId", required = false) Long itemId,
            @RequestParam(name = "qty", required = false, defaultValue = "1") int qty,
            @RequestParam(name = "note", required = false) String note,
            HttpServletRequest request,
            HttpServletResponse response) {
        return respond(recipientId, request, response, ds -> {
            requireItem(itemId);
            responseService.claimSignupItem(ds, recipientId, itemId, qty, note, "portal");
        });
    }

    @PostMapping("/portal/comms/{recipientId}/release")
    @AuditsStudentAccess(action = "portal_comms")
    public ModelAndView release(
            @PathVariable("recipientId") long recipientId,
            @RequestParam(name = "itemId", required = false) Long itemId,
            HttpServletRequest request,
            HttpServletResponse response) {
        return respond(recipientId, request, response, ds -> {
            requireItem(itemId);
            responseService.releaseSignupClaim(ds, recipientId, itemId);
        });
    }

    @PostMapping("/portal/comms/{recipientId}/poll")
    @AuditsStudentAccess(action = "portal_comms")
    public ModelAndView poll(
            @PathVariable("recipientId") long recipientId,
            @RequestParam(name = "itemId", required = false) Long itemId,
            HttpServletRequest request,
            HttpServletResponse response) {
        return respond(recipientId, request, response, ds -> {
            requireItem(itemId);
            responseService.submitPollVote(ds, recipientId, itemId, "portal");
        });
    }

    @PostMapping("/portal/comms/{recipientId}/ack")
    @AuditsStudentAccess(action = "portal_comms")
    public ModelAndView acknowledge(
            @PathVariable("recipientId") long recipientId,
            HttpServletRequest request,
            HttpServletResponse response) {
        return respond(recipientId, request, response, ds ->
                responseService.acknowledgePost(ds, recipientId, "portal"));
    }

    // ---- Internals -------------------------------------------------------------------------------------

    @FunctionalInterface
    private interface ResponseAction {
        void run(DataSource ds);
    }

    private ModelAndView respond(
            long recipientId, HttpServletRequest request, HttpServletResponse response, ResponseAction action) {
        noStore(response);
        long actor = requireActor(request);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long guardianId = requireGuardian(ds, actor);
        if (!responseService.recipientBelongsToGuardian(ds, recipientId, guardianId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "That post is not addressed to your family.");
        }
        try {
            action.run(ds);
        } catch (IllegalStateException ex) {
            String msg = ex.getMessage();
            boolean full = msg != null && msg.toLowerCase(Locale.ROOT).contains("full");
            return redirect("error", full ? "full" : "failed");
        } catch (IllegalArgumentException ex) {
            return redirect("error", "invalid");
        }
        return redirect("notice", "saved");
    }

    private long requireGuardian(DataSource ds, long actor) {
        Optional<Long> guardianId = responseService.findGuardianIdByUserId(ds, actor);
        return guardianId.orElseThrow(() -> new ResponseStatusException(
                HttpStatus.FORBIDDEN, "The School Feed is available to guardian accounts."));
    }

    private static void requireItem(Long itemId) {
        if (itemId == null || itemId <= 0) {
            throw new IllegalArgumentException("Choose an option.");
        }
    }

    private static ModelAndView redirect(String param, String value) {
        RedirectView redirect = new RedirectView("/portal/comms?" + param + "=" + value, true, false, false);
        redirect.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(redirect);
    }

    private String formatWhen(Instant instant) {
        return instant == null ? null : WHEN_FMT.format(instant.atZone(districtZone));
    }

    private String formatDay(Instant instant) {
        return instant == null ? null : DAY_FMT.format(instant.atZone(districtZone));
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static long requireActor(HttpServletRequest request) {
        var user = TemplateSecurity.currentUser();
        if (user != null && user.userId() > 0) {
            return user.userId();
        }
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }
}
