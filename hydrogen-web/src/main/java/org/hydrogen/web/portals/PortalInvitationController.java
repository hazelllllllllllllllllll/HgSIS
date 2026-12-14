package org.hydrogen.web.portals;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.EmailOtpService;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.staff.GuardianInvitationService;
import org.hydrogen.domain.staff.StaffAccessDeniedException;
import org.hydrogen.domain.staff.StaffAccessService;
import org.hydrogen.domain.staff.StaffAccessService.StaffPermissions;
import org.hydrogen.domain.staff.StaffModels.*;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.security.ClientAddress;
import org.hydrogen.web.security.SignInRateLimiter;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.staff.StaffPageModels.*;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

/**
 * Guardian Portal Bulk Invitations, Printable Family Letter Packet, and Public Activation controller
 * ({@code V041} Track 1B).
 *
 * <p>Separate controller class (never modifying {@link PortalController}). Ephemeral raw activation codes
 * for the printable letter batch are held strictly in bounded, short-lived server memory indexed by a
 * session-bound handle (never persisted in SQL Server or Spring Session JDBC).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class PortalInvitationController {

    public static final String PRINT_BATCH_SESSION_KEY = "portal_invitation_print_batch";
    private static final String FLASH_NOTICE = "portal_inv.flash.notice";
    private static final String FLASH_ERROR = "portal_inv.flash.error";
    private static final String ACTIVATE_BUCKET = "portal-activate";
    private static final SignInRateLimiter.Limit ACTIVATE_LIMIT =
            new SignInRateLimiter.Limit(15, Duration.ofMinutes(15));
    private static final Duration PRINT_BATCH_TTL = Duration.ofMinutes(15);
    private static final int MAX_STASHED_BATCHES = 128;
    private static final String GENERIC_ACTIVATE_ERROR =
            "That activation code or verification detail could not be matched. Check your invitation letter or contact your school front desk.";
    private static final String RATE_LIMIT_ACTIVATE_ERROR =
            "Too many activation attempts from this connection. Wait 15 minutes before trying again.";

    private record StashedBatch(
            String districtSlug,
            long actorUserId,
            String batchKey,
            List<PrintInvitationLetter> letters,
            Instant expiresAt) {}

    private final TenantPoolManager pools;
    private final StaffAccessService accessService;
    private final GuardianInvitationService invitationService;
    private final SignInRateLimiter rateLimiter;
    private final TrustedProxyMatcher trustedProxies;
    private final EmailOtpService emailOtpService;
    private final Clock clock;
    private final ZoneId districtZone;
    private final ConcurrentHashMap<String, StashedBatch> printBatchStash = new ConcurrentHashMap<>();

    @Autowired
    public PortalInvitationController(
            TenantPoolManager pools,
            StaffAccessService accessService,
            GuardianInvitationService invitationService,
            ObjectProvider<SignInRateLimiter> rateLimiterProvider,
            ObjectProvider<TrustedProxyMatcher> trustedProxiesProvider,
            ObjectProvider<EmailOtpService> emailOtpServiceProvider,
            ObjectProvider<Clock> clockProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.invitationService = Objects.requireNonNull(invitationService, "invitationService");
        Clock effectiveClock = clockProvider != null ? clockProvider.getIfUnique(Clock::systemUTC) : Clock.systemUTC();
        this.clock = effectiveClock;
        this.rateLimiter = rateLimiterProvider != null
                ? rateLimiterProvider.getIfAvailable(() -> new SignInRateLimiter(effectiveClock))
                : new SignInRateLimiter(effectiveClock);
        this.trustedProxies = trustedProxiesProvider != null
                ? trustedProxiesProvider.getIfAvailable(() -> new TrustedProxyMatcher(List.of()))
                : new TrustedProxyMatcher(List.of());
        this.emailOtpService = emailOtpServiceProvider != null ? emailOtpServiceProvider.getIfAvailable() : null;
        this.districtZone = (timeZone == null || timeZone.isBlank())
                ? ZoneId.of("America/Detroit")
                : ZoneId.of(timeZone.trim());
    }

    // ---- Staff Console: Guardian Portal Invitations ----------------------------------------------------

    @GetMapping("/portals/invitations")
    @AuditsStudentAccess(action = "viewed_portal_invitations")
    public String invitations(
            @RequestParam(name = "q", defaultValue = "") String query,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "grade", defaultValue = "") String gradeLevel,
            @RequestParam(name = "status", defaultValue = "") String status,
            @RequestParam(name = "delivery", defaultValue = "") String deliveryChannel,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        StaffPermissions perms = requireInvitationsPermission(ds, actor);

        InvitationFilter filter = new InvitationFilter(query, schoolId, gradeLevel, status, deliveryChannel, "");
        InvitationSummaryCounts counts = executeChecked(() -> invitationService.summarizeCounts(ds, actor, schoolId));
        List<GuardianInvitationRow> rows = executeChecked(() -> invitationService.listInvitations(ds, actor, filter));
        List<SchoolOption> schools = executeChecked(() -> invitationService.listAccessibleSchools(ds, actor));

        StashedBatch batch = findStashedBatch(request, tenant.slug(), actor);
        Instant now = clock.instant();
        List<InvitationRowView> rowViews = rows.stream()
                .map(r -> toInvitationRowView(r, now, districtZone))
                .toList();

        boolean hasFilters = !filter.query().isEmpty()
                || filter.schoolId() != null
                || !filter.gradeLevel().isEmpty()
                || (!filter.status().isEmpty() && !"all".equalsIgnoreCase(filter.status()))
                || (!filter.deliveryChannel().isEmpty() && !"all".equalsIgnoreCase(filter.deliveryChannel()));

        PortalInvitationsPage page = new PortalInvitationsPage(
                tenant.displayName(),
                PrivacyBlurFilter.isBlurred(request),
                requestPath(request),
                perms.canViewDirectory(),
                perms.canManageInvitations(),
                takeFlash(request, FLASH_NOTICE),
                takeFlash(request, FLASH_ERROR),
                counts.unlinkedActiveGuardians(),
                counts.pendingInvitations(),
                counts.redeemedAccounts(),
                counts.expiredOrRevoked(),
                batch != null && !batch.letters().isEmpty(),
                batch == null ? 0 : batch.letters().size(),
                filter.query(),
                filter.schoolId(),
                filter.gradeLevel(),
                filter.status(),
                filter.deliveryChannel(),
                hasFilters,
                schools,
                rowViews);
        model.addAttribute("page", page);
        return "portals/invitations";
    }

    @PostMapping("/portals/invitations/bulk")
    @AuditsStudentAccess(action = "issued_bulk_portal_invitations")
    public String generateBulk(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "gradeLevel", required = false) String gradeLevel,
            @RequestParam(name = "studentSisId", required = false) String studentSisId,
            @RequestParam(name = "deliveryChannel", defaultValue = "email") String deliveryChannel,
            @RequestParam(name = "expiryDays", defaultValue = "14") int expiryDays,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireInvitationsPermission(ds, actor);

        String activationUrl = buildActivationUrl(request);
        BulkInvitationCommand cmd = new BulkInvitationCommand(
                schoolId, gradeLevel, studentSisId, List.of(),
                deliveryChannel, expiryDays, activationUrl, tenant.displayName());
        ServiceResult<BulkInvitationResult> result = executeChecked(
                () -> invitationService.generateBulkInvitations(ds, actor, cmd));
        if (!result.ok()) {
            putFlash(request, FLASH_ERROR, joinProblems(result.problems()));
            return "redirect:/portals/invitations#stf-bulk-invite";
        }

        BulkInvitationResult bulk = result.value();
        stashPrintBatch(request, tenant.slug(), actor, bulk.batchKey(), bulk.printLetters());

        if ("print_letter".equalsIgnoreCase(deliveryChannel) || "both".equalsIgnoreCase(deliveryChannel)) {
            return "redirect:/portals/invitations/print";
        }
        putFlash(request, FLASH_NOTICE, "Generated " + bulk.issuedCount()
                + " guardian invitation(s). " + bulk.emailedCount() + " activation email(s) sent.");
        return "redirect:/portals/invitations";
    }

    @GetMapping("/portals/invitations/print")
    @AuditsStudentAccess(action = "printed_portal_invitation_letters")
    public String printLetters(
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireInvitationsPermission(ds, actor);

        StashedBatch batch = findStashedBatch(request, tenant.slug(), actor);
        List<PrintLetterView> letters = batch == null ? List.of() : batch.letters().stream()
                .map(l -> new PrintLetterView(
                        l.invitationId(),
                        l.districtName(),
                        l.schoolName(),
                        l.guardianName(),
                        l.guardianEmail() != null && !l.guardianEmail().isBlank()
                                ? l.guardianEmail()
                                : "Not on file — enter your personal email during activation",
                        l.studentDisplayName(),
                        l.studentSisId(),
                        l.gradeLevel() != null && !l.gradeLevel().isBlank() ? l.gradeLevel() : "—",
                        l.activationUrl(),
                        l.rawActivationCode(),
                        l.expiresOn() != null ? l.expiresOn().toString() : "",
                        l.generatedOn() != null ? l.generatedOn().toString() : ""))
                .toList();

        PortalInvitationsPrintPage page = new PortalInvitationsPrintPage(
                tenant.displayName(),
                batch == null ? "" : batch.batchKey(),
                PrivacyBlurFilter.isBlurred(request),
                letters);
        model.addAttribute("page", page);
        return "portals/invitations_print";
    }

    @PostMapping("/portals/invitations/print/clear")
    @AuditsStudentAccess(action = "cleared_portal_invitation_print_batch")
    public String clearPrintBatch(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireInvitationsPermission(ds, actor);

        clearStashedBatch(request);
        putFlash(request, FLASH_NOTICE, "Printable invitation batch cleared from active session.");
        return "redirect:/portals/invitations";
    }

    @PostMapping("/portals/invitations/{id}/resend")
    @AuditsStudentAccess(action = "resent_portal_invitation")
    public String resend(
            @PathVariable("id") long invitationId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireInvitationsPermission(ds, actor);

        ServiceResult<PrintInvitationLetter> result = executeChecked(
                () -> invitationService.resendInvitation(
                        ds, actor, invitationId, buildActivationUrl(request), tenant.displayName()));
        if (!result.ok()) {
            putFlash(request, FLASH_ERROR, joinProblems(result.problems()));
        } else {
            PrintInvitationLetter letter = result.value();
            stashPrintBatch(request, tenant.slug(), actor, letter.batchKey(), List.of(letter));
            putFlash(request, FLASH_NOTICE, "Issued a fresh activation code and revoked the previous invitation.");
        }
        return "redirect:/portals/invitations";
    }

    @PostMapping("/portals/invitations/{id}/revoke")
    @AuditsStudentAccess(action = "revoked_portal_invitation")
    public String revoke(
            @PathVariable("id") long invitationId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        requireInvitationsPermission(ds, actor);

        ServiceResult<Long> result = executeChecked(
                () -> invitationService.revokeInvitation(ds, actor, invitationId));
        if (!result.ok()) {
            putFlash(request, FLASH_ERROR, joinProblems(result.problems()));
        } else {
            putFlash(request, FLASH_NOTICE, "Guardian portal invitation revoked.");
        }
        return "redirect:/portals/invitations";
    }

    // ---- Public Guardian Activation Flow (/portal/activate) --------------------------------------------

    @GetMapping("/portal/activate")
    @NonStudentEndpoint(reason = "Public guardian portal activation; zero student PII disclosed prior to full verification")
    public String activateForm(
            @RequestParam(name = "token", required = false) String tokenParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        // Pre-fill ONLY the token input field without querying or disclosing any database record!
        String prefilled = tokenParam == null ? "" : tokenParam.trim();
        if (prefilled.length() > 128) {
            prefilled = prefilled.substring(0, 128);
        }
        model.addAttribute("page", new PortalActivatePage(
                tenant.displayName(),
                TemplateSecurity.cspNonce(),
                TemplateSecurity.csrf(),
                prefilled,
                "",
                null,
                false,
                null));
        return "portals/activate";
    }

    @PostMapping("/portal/activate")
    @NonStudentEndpoint(reason = "Public guardian portal activation; zero student PII disclosed prior to full verification")
    public String activateSubmit(
            @RequestParam(name = "token", required = false) String token,
            @RequestParam(name = "code", required = false) String codeAlias,
            @RequestParam(name = "studentBirthDate", required = false) String birthDateRaw,
            @RequestParam(name = "studentLastName", required = false) String studentLastName,
            @RequestParam(name = "email", required = false) String email,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        String clientIp = ClientAddress.of(request, trustedProxies);
        if (!rateLimiter.tryAcquire(ACTIVATE_BUCKET, clientIp, ACTIVATE_LIMIT)) {
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            model.addAttribute("page", new PortalActivatePage(
                    tenant.displayName(),
                    TemplateSecurity.cspNonce(),
                    TemplateSecurity.csrf(),
                    "",
                    email == null ? "" : email.trim(),
                    RATE_LIMIT_ACTIVATE_ERROR,
                    false,
                    null));
            return "portals/activate";
        }

        String rawToken = (token != null && !token.isBlank()) ? token.trim() : (codeAlias == null ? "" : codeAlias.trim());
        LocalDate parsedDob = parseDateOrNull(birthDateRaw);
        Long signedInUserId = resolveOptionalSignedInUserId(request);
        DataSource ds = pools.primaryFor(tenant);

        RedeemInvitationResult outcome = invitationService.redeemInvitation(
                ds, new RedeemInvitationCommand(rawToken, parsedDob, studentLastName, email, signedInUserId));

        if (outcome.outcome() != RedeemOutcome.CLAIMED) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            model.addAttribute("page", new PortalActivatePage(
                    tenant.displayName(),
                    TemplateSecurity.cspNonce(),
                    TemplateSecurity.csrf(),
                    "",
                    email == null ? "" : email.trim(),
                    GENERIC_ACTIVATE_ERROR,
                    false,
                    null));
            return "portals/activate";
        }

        if (outcome.alreadySignedIn()) {
            response.setStatus(HttpStatus.SEE_OTHER.value());
            response.setHeader(HttpHeaders.LOCATION, "/portal");
            return null;
        }

        if (emailOtpService != null && outcome.normalizedEmail() != null) {
            emailOtpService.issue(ds, tenant.slug(), outcome.normalizedEmail(), clientIp);
        }

        model.addAttribute("page", new PortalActivatePage(
                tenant.displayName(),
                TemplateSecurity.cspNonce(),
                TemplateSecurity.csrf(),
                "",
                "",
                null,
                true,
                outcome.normalizedEmail()));
        return "portals/activate";
    }

    // ---- Internal helpers ------------------------------------------------------------------------------

    private void stashPrintBatch(
            HttpServletRequest request,
            String districtSlug,
            long actorUserId,
            String batchKey,
            List<PrintInvitationLetter> letters) {
        purgeExpiredBatches();
        HttpSession session = request.getSession(true);
        Object existing = session.getAttribute(PRINT_BATCH_SESSION_KEY);
        if (existing instanceof String oldHandle) {
            printBatchStash.remove(oldHandle);
        }
        String handle = UUID.randomUUID().toString();
        session.setAttribute(PRINT_BATCH_SESSION_KEY, handle);
        printBatchStash.put(handle, new StashedBatch(
                districtSlug, actorUserId, batchKey, List.copyOf(letters), clock.instant().plus(PRINT_BATCH_TTL)));
    }

    private StashedBatch findStashedBatch(HttpServletRequest request, String districtSlug, long actorUserId) {
        purgeExpiredBatches();
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object attr = session.getAttribute(PRINT_BATCH_SESSION_KEY);
        if (!(attr instanceof String handle)) {
            return null;
        }
        StashedBatch batch = printBatchStash.get(handle);
        if (batch == null
                || !batch.districtSlug().equals(districtSlug)
                || batch.actorUserId() != actorUserId
                || !batch.expiresAt().isAfter(clock.instant())) {
            printBatchStash.remove(handle);
            session.removeAttribute(PRINT_BATCH_SESSION_KEY);
            return null;
        }
        return batch;
    }

    private void clearStashedBatch(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return;
        }
        Object attr = session.getAttribute(PRINT_BATCH_SESSION_KEY);
        if (attr instanceof String handle) {
            printBatchStash.remove(handle);
        }
        session.removeAttribute(PRINT_BATCH_SESSION_KEY);
    }

    private void purgeExpiredBatches() {
        Instant now = clock.instant();
        printBatchStash.entrySet().removeIf(e -> !e.getValue().expiresAt().isAfter(now));
        if (printBatchStash.size() > MAX_STASHED_BATCHES) {
            printBatchStash.clear();
        }
    }

    private static InvitationRowView toInvitationRowView(GuardianInvitationRow r, Instant now, ZoneId zone) {
        String chipClass;
        String icon;
        String label;
        if ("claimed".equals(r.status())) {
            chipClass = "b3c-chip b3c-chip--ok";
            icon = "how_to_reg";
            label = "Redeemed";
        } else if ("revoked".equals(r.status())) {
            chipClass = "b3c-chip b3c-chip--alert";
            icon = "block";
            label = "Revoked";
        } else if ("expired".equals(r.status()) || !r.isPendingAndActive(now)) {
            chipClass = "b3c-chip b3c-chip--warn";
            icon = "schedule";
            label = "Expired";
        } else if ("print_letter".equals(r.deliveryChannel())) {
            chipClass = "b3c-chip b3c-chip--info";
            icon = "article";
            label = "Print ready";
        } else if (r.sentAt() != null) {
            chipClass = "b3c-chip b3c-chip--info";
            icon = "mail";
            label = "Email sent";
        } else {
            chipClass = "b3c-chip b3c-chip--info";
            icon = "mail";
            label = "Pending";
        }

        String studentSummary = r.studentDisplayName() + " (" + r.studentSisId() + ")";
        String expiresOnText = r.expiresAt() == null ? "—" : LocalDate.ofInstant(r.expiresAt(), zone).toString();
        String emailText = r.email() != null && !r.email().isBlank() ? r.email() : "No email on file";

        return new InvitationRowView(
                r.id(),
                r.guardianName(),
                emailText,
                studentSummary,
                r.schoolName(),
                r.maskedCodePreview(),
                r.status(),
                chipClass,
                icon,
                label,
                expiresOnText,
                r.isPendingAndActive(now));
    }

    private static String buildActivationUrl(HttpServletRequest request) {
        String scheme = request.getScheme();
        String host = request.getServerName();
        int port = request.getServerPort();
        boolean defaultPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443);
        return scheme + "://" + host + (defaultPort ? "" : ":" + port) + "/portal/activate";
    }

    private StaffPermissions requireInvitationsPermission(DataSource ds, long actor) {
        StaffPermissions perms = accessService.evaluate(ds, actor);
        if (!perms.canManageInvitations()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Guardian portal invitation access denied");
        }
        return perms;
    }

    private static <T> T executeChecked(java.util.function.Supplier<T> supplier) {
        try {
            return supplier.get();
        } catch (StaffAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        }
    }

    private static long requireActor(HttpServletRequest request) {
        Long id = resolveOptionalSignedInUserId(request);
        if (id != null && id > 0) {
            return id;
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign-in required");
    }

    private static Long resolveOptionalSignedInUserId(HttpServletRequest request) {
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        var user = TemplateSecurity.currentUser();
        if (user != null && user.userId() > 0) {
            return user.userId();
        }
        return null;
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static void putFlash(HttpServletRequest request, String key, String value) {
        HttpSession session = request.getSession(false);
        if (session != null && value != null && !value.isBlank()) {
            session.setAttribute(key, value);
        }
    }

    private static String takeFlash(HttpServletRequest request, String key) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object v = session.getAttribute(key);
        if (v != null) {
            session.removeAttribute(key);
        }
        return v instanceof String s && !s.isBlank() ? s : null;
    }

    private static String joinProblems(List<Problem> problems) {
        return problems.stream().map(Problem::message).reduce((a, b) -> a + " " + b).orElse("Invalid request.");
    }

    private static LocalDate parseDateOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String requestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String qs = request.getQueryString();
        return (qs == null || qs.isBlank()) ? uri : uri + "?" + qs;
    }
}
