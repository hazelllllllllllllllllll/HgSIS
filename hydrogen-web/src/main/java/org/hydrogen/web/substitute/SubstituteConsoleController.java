package org.hydrogen.web.substitute;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.domain.substitute.SubstituteConsoleService;
import org.hydrogen.domain.substitute.SubstituteDayPassService;
import org.hydrogen.domain.substitute.SubstituteModels.ConsoleSection;
import org.hydrogen.domain.substitute.SubstituteModels.PassPreview;
import org.hydrogen.domain.substitute.SubstituteModels.RedeemOutcome;
import org.hydrogen.domain.substitute.SubstituteModels.RedeemedPass;
import org.hydrogen.domain.substitute.SubstituteModels.RollCallResult;
import org.hydrogen.domain.substitute.SubstituteModels.SectionSheet;
import org.hydrogen.domain.substitute.SubstituteModels.SubstituteActor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.security.AuthUserSecurityContextRepository;
import org.hydrogen.web.security.ClientAddress;
import org.hydrogen.web.security.HydrogenAuthentication;
import org.hydrogen.web.security.SignInRateLimiter;
import org.hydrogen.web.security.SubPassAuthentication;
import org.hydrogen.web.security.SubPassSession;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The substitute's side: Day Pass sign-in ({@code /sub}, {@code /sub/pass/{token}}, {@code /sub/redeem},
 * {@code /sub/sign-out}) and the classroom console ({@code /sub/console/**}).
 *
 * <ul>
 *   <li>{@code GET /sub/pass/{token}} only SHOWS a confirmation; nothing is redeemed until the person presses the
 *       button ({@code POST /sub/redeem}, CSRF-protected), so link scanners and prefetchers never use up a pass.
 *   <li>A redeem moves to a brand-new session, stores the {@link SubPassSession}, and sets the idle timeout to
 *       {@code min(time left on the pass, the school's Day Pass idle timeout)} (120 minutes by default).
 *   <li>Console routes serve a Day Pass ({@code ROLE_SUB_PASS}) or a signed-in Tier-2 substitute / internal prep
 *       teacher. Roll-call is written with the substitute's own attribution, never the absent teacher's.
 * </ul>
 *
 * <p>Every response is {@code Cache-Control: private, no-store} with {@code Vary: Cookie}; no student name ever
 * reaches a {@code <title>}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class SubstituteConsoleController {

    private static final SignInRateLimiter.Limit REDEEM_LIMIT = new SignInRateLimiter.Limit(20, Duration.ofMinutes(15));
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE MMM d", Locale.US);
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("h:mm a", Locale.US);

    private final TenantPoolManager pools;
    private final SubstituteDayPassService passes;
    private final SubstituteConsoleService console;
    private final ObjectProvider<AuthUserSecurityContextRepository> contexts;
    private final ObjectProvider<SignInRateLimiter> limiter;
    private final ObjectProvider<TrustedProxyMatcher> trustedProxies;

    public SubstituteConsoleController(
            TenantPoolManager pools,
            SubstituteDayPassService passes,
            SubstituteConsoleService console,
            ObjectProvider<AuthUserSecurityContextRepository> contexts,
            ObjectProvider<SignInRateLimiter> limiter,
            ObjectProvider<TrustedProxyMatcher> trustedProxies) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.passes = Objects.requireNonNull(passes, "passes");
        this.console = Objects.requireNonNull(console, "console");
        this.contexts = Objects.requireNonNull(contexts, "contexts");
        this.limiter = Objects.requireNonNull(limiter, "limiter");
        this.trustedProxies = Objects.requireNonNull(trustedProxies, "trustedProxies");
    }

    // ---- Day Pass sign-in ----------------------------------------------------------------------------------------

    @GetMapping("/sub")
    @NonStudentEndpoint(reason = "Substitute Day Pass code entry; no student data")
    public String codeEntry(
            @RequestParam(name = "expired", required = false) String expired,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("expired", expired != null);
        model.addAttribute("error", null);
        model.addAttribute("token", null);
        model.addAttribute("preview", null);
        return "substitute/redeem";
    }

    @GetMapping("/sub/pass/{qrToken}")
    @NonStudentEndpoint(reason = "Substitute Day Pass confirmation; shows no student data and never redeems")
    public String confirmPass(@PathVariable("qrToken") String qrToken, HttpServletResponse response, Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        Optional<PassPreview> preview = passes.preview(ds, qrToken);
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("expired", false);
        model.addAttribute("token", preview.isPresent() ? qrToken : null);
        model.addAttribute("preview", preview.orElse(null));
        model.addAttribute("error", preview.isPresent() ? null : "This pass link is not valid or has expired.");
        if (preview.isEmpty()) {
            response.setStatus(HttpStatus.NOT_FOUND.value());
        }
        return "substitute/redeem";
    }

    @PostMapping("/sub/redeem")
    @NonStudentEndpoint(reason = "Substitute Day Pass redemption; no student data")
    public String redeem(
            @RequestParam(name = "code", required = false) String code,
            @RequestParam(name = "token", required = false) String token,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        SignInRateLimiter rateLimiter = limiter.getIfAvailable();
        if (rateLimiter != null && !rateLimiter.tryAcquire("sub-redeem", clientAddress(request), REDEEM_LIMIT)) {
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            return refuse(model, tenant, token, "Too many attempts. Wait a few minutes and try again.");
        }

        RedeemOutcome outcome = token != null && !token.isBlank()
                ? passes.redeemQrToken(ds, token)
                : passes.redeemCode(ds, code);
        if (!outcome.ok()) {
            response.setStatus(outcome.locked() ? HttpStatus.LOCKED.value() : HttpStatus.BAD_REQUEST.value());
            return refuse(model, tenant, null, outcome.error());
        }

        RedeemedPass pass = outcome.pass();
        // Session fixation: a brand-new session (new id, no CSRF token), never the one the request arrived on.
        HttpSession old = request.getSession(false);
        if (old != null) {
            old.invalidate();
        }
        HttpSession session = request.getSession(true);
        Instant now = Instant.now();
        long untilExpiry = Math.max(60, Duration.between(now, pass.expiresAt()).toSeconds());
        long idle = Math.min(untilExpiry, Duration.ofMinutes(pass.idleTimeoutMinutes()).toSeconds());
        session.setMaxInactiveInterval((int) Math.min(idle, Integer.MAX_VALUE));
        SubPassSession subPass = new SubPassSession(
                tenant.slug(), pass.passId(), pass.assignmentId(), pass.schoolId(), pass.substituteDisplayName(),
                now, pass.expiresAt());
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new SubPassAuthentication(subPass));
        SecurityContextHolder.setContext(context);
        AuthUserSecurityContextRepository repository = contexts.getIfAvailable();
        if (repository != null) {
            repository.saveContext(context, request, response);
        } else {
            session.setAttribute(AuthUserSecurityContextRepository.SUB_PASS_ATTRIBUTE, subPass);
        }
        passes.bindSession(ds, pass.passId(), session.getId());
        return "redirect:/sub/console";
    }

    @PostMapping("/sub/sign-out")
    @NonStudentEndpoint(reason = "Substitute sign-out; no student data")
    public String signOut(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        boolean pass = SecurityContextHolder.getContext().getAuthentication() instanceof SubPassAuthentication;
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        return pass ? "redirect:/sub" : "redirect:/sign-in";
    }

    private String refuse(Model model, TenantDescriptor tenant, String token, String error) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("expired", false);
        model.addAttribute("token", token);
        model.addAttribute("preview", null);
        model.addAttribute("error", error);
        return "substitute/redeem";
    }

    private String clientAddress(HttpServletRequest request) {
        TrustedProxyMatcher matcher = trustedProxies.getIfAvailable();
        return matcher == null ? request.getRemoteAddr() : ClientAddress.of(request, matcher);
    }

    // ---- Console ---------------------------------------------------------------------------------------------------

    @GetMapping("/sub/console")
    @AuditsStudentAccess(action = "viewed_sub_console")
    public String consoleHome(HttpServletRequest request, HttpServletResponse response, Model model) {
        noStore(response);
        SubstituteActor actor = requireActor();
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        List<ConsoleSection> sections = console.sections(ds, actor, SchedulingClock.today());
        if (!sections.isEmpty()) {
            return "redirect:/sub/console/sections/" + sections.get(0).sectionId();
        }
        populate(model, request, actor, sections, null, null, null);
        return "substitute/console";
    }

    @GetMapping("/sub/console/sections/{sectionId}")
    @AuditsStudentAccess(action = "viewed_sub_console")
    public String section(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        SubstituteActor actor = requireActor();
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        LocalDate today = SchedulingClock.today();
        List<ConsoleSection> sections = console.sections(ds, actor, today);
        Optional<SectionSheet> sheet = console.sheet(ds, actor, sectionId, today);
        if (sheet.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You are not covering this section today.");
        }
        populate(model, request, actor, sections, sheet.get(), notice, error);
        return "substitute/console";
    }

    @PostMapping("/sub/console/sections/{sectionId}/attendance")
    @AuditsStudentAccess(action = "submitted_sub_attendance")
    public String submitAttendance(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> params,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        SubstituteActor actor = requireActor();
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        Map<Long, String> marks = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (e.getKey().startsWith("mark_")) {
                try {
                    marks.put(Long.parseLong(e.getKey().substring("mark_".length())), e.getValue());
                } catch (NumberFormatException ignored) {
                    // Not a student mark field.
                }
            }
        }
        RollCallResult result;
        try {
            result = console.submitRollCall(ds, actor, sectionId, SchedulingClock.today(), marks);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        if (result.ok()) {
            String message = "Saved " + result.savedCount() + " marks"
                    + (result.deskLockedPreserved() > 0
                            ? "; " + result.deskLockedPreserved() + " desk-locked mark(s) preserved"
                            : "")
                    + ".";
            redirect.addAttribute("notice", message);
        } else {
            redirect.addAttribute("error", result.error());
        }
        return "redirect:/sub/console/sections/" + sectionId;
    }

    private void populate(
            Model model,
            HttpServletRequest request,
            SubstituteActor actor,
            List<ConsoleSection> sections,
            SectionSheet sheet,
            String notice,
            String error) {
        TenantDescriptor tenant = TenantContext.requireCurrent();
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        String passUntil = null;
        if (authentication instanceof SubPassAuthentication pass) {
            passUntil = CLOCK.format(ZonedDateTime.ofInstant(pass.session().expiresAt(), SchedulingClock.districtZone()));
        }
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("dayLabel", DAY.format(SchedulingClock.today()));
        model.addAttribute("substituteName", actor.displayName() == null ? "" : actor.displayName());
        model.addAttribute("onPass", actor.isPass());
        model.addAttribute("passUntil", passUntil);
        model.addAttribute("sections", sections);
        model.addAttribute("sheet", sheet);
        model.addAttribute("schoolName", sections.isEmpty() ? "" : sections.get(0).schoolName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", request.getRequestURI());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
    }

    /** The signed-in substitute: a Day Pass, or a Tier-2 account / internal prep teacher. Never an anonymous caller. */
    static SubstituteActor requireActor() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof SubPassAuthentication pass) {
            SubPassSession s = pass.session();
            return SubstituteActor.pass(s.passId(), s.assignmentId(), s.substituteDisplayName());
        }
        if (authentication instanceof HydrogenAuthentication hydrogen) {
            return SubstituteActor.user(hydrogen.user().userId(), hydrogen.user().displayName());
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }
}
