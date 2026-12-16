package org.hydrogen.web.attendance;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.attendance.CountDayAuditModels;
import org.hydrogen.domain.attendance.CountDayAuditModels.CountDayAccessDeniedException;
import org.hydrogen.domain.attendance.CountDayAuditModels.CountDayWorkbenchSnapshot;
import org.hydrogen.domain.attendance.CountDayAuditModels.TeacherPendingAttestation;
import org.hydrogen.domain.attendance.CountDayAuditModels.UpdateDeterminationRequest;
import org.hydrogen.domain.attendance.CountDayAuditService;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Web controller for the Michigan Count Day Audit Workbench, Coordinator Teacher Attestation Chase List,
 * and Teacher Electronic Attestation Desk ({@code /attendance/count-day/**}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/attendance/count-day")
@AuditsStudentAccess(action = "count_day_audit")
public class CountDayAuditController {

    private static final String EXTRA_CSS = "/css/count_day_audit.css";
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);

    /** Selectable school row for the Count Day determinations filter bar. */
    public record SchoolOption(long id, String name) {}

    private final CountDayAuditService auditService;
    private final TenantPoolManager pools;
    private final HomeReachService reachService;

    @Autowired
    public CountDayAuditController(
            CountDayAuditService auditService,
            TenantPoolManager pools,
            ObjectProvider<HomeReachService> reachServiceProvider) {
        this(auditService, pools, reachServiceProvider != null ? reachServiceProvider.getIfAvailable() : null);
    }

    public CountDayAuditController(
            CountDayAuditService auditService,
            TenantPoolManager pools,
            HomeReachService reachService) {
        this.auditService = Objects.requireNonNull(auditService, "auditService");
        this.pools = Objects.requireNonNull(pools, "pools");
        this.reachService = reachService;
    }

    @ExceptionHandler(CountDayAccessDeniedException.class)
    public ResponseEntity<Void> handleDenied(CountDayAccessDeniedException ex, HttpServletResponse response) {
        noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .build();
    }

    // ---- 1. Audit Workbench -----------------------------------------------------------------------------

    @GetMapping
    public String index(
            @RequestParam(name = "auditId", required = false) String auditIdRaw,
            @RequestParam(name = "status", required = false) String statusFilter,
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "reviewId", required = false) String reviewIdRaw,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        Long auditId = parsePositiveLongOrNull(auditIdRaw);
        Long schoolId = parsePositiveLongOrNull(schoolIdRaw);
        Long reviewId = parsePositiveLongOrNull(reviewIdRaw);
        String cleanStatus = clean(statusFilter);

        CountDayWorkbenchSnapshot snapshot = auditService.loadWorkbench(
                ctx.ds(), ctx.actor(), auditId, cleanStatus, schoolId);
        List<SchoolOption> schools = loadActiveSchools(ctx.ds());

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("schoolName", "Count Day Audit");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/attendance/count-day");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("snapshot", snapshot);
        model.addAttribute("schools", schools);
        model.addAttribute("statusFilter", cleanStatus == null ? "" : cleanStatus);
        model.addAttribute("schoolIdFilter", schoolId);
        model.addAttribute("reviewId", reviewId);
        model.addAttribute("defaultCountDate", LocalDate.now(DISTRICT_ZONE).toString());
        model.addAttribute("canViewAudit", true);
        model.addAttribute("showMyAttestations", canShowMyAttestations(ctx));
        model.addAttribute("notice", noticeMessage(noticeCode));
        model.addAttribute("error", errorMessage(errorCode));
        return "attendance/count_day/index";
    }

    @PostMapping("/audits")
    public View createOrRefreshAudit(
            @RequestParam(name = "cycleKind", defaultValue = "fall_october") String cycleKind,
            @RequestParam(name = "countDate", required = false) String countDateRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        String normalizedCycle = clean(cycleKind);
        if (normalizedCycle == null) {
            normalizedCycle = "fall_october";
        }
        LocalDate countDate = parseDateOrNull(countDateRaw);
        if (countDate == null) {
            countDate = LocalDate.now(DISTRICT_ZONE);
        }
        try {
            var summary = auditService.createOrRefreshAudit(ctx.ds(), ctx.actor(), normalizedCycle, countDate);
            return seeOther("/attendance/count-day?auditId=" + summary.id() + "&notice=audit_refreshed");
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/attendance/count-day?error=audit_refresh_failed");
        }
    }

    @PostMapping("/audits/{auditId}/determinations/{detId}")
    public View updateDetermination(
            @PathVariable("auditId") long auditId,
            @PathVariable("detId") long detId,
            @RequestParam(name = "claimedFte", required = false) String claimedFteRaw,
            @RequestParam(name = "auditStatus", required = false) String auditStatus,
            @RequestParam(name = "returnDate", required = false) String returnDateRaw,
            @RequestParam(name = "auditorNotes", required = false) String auditorNotes,
            @RequestParam(name = "evidenceRef", required = false) String evidenceRef,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        BigDecimal claimedFte = parseDecimalOrNull(claimedFteRaw);
        LocalDate returnDate = parseDateOrNull(returnDateRaw);
        UpdateDeterminationRequest updateReq = new UpdateDeterminationRequest(
                claimedFte,
                clean(auditStatus),
                returnDate,
                clean(auditorNotes),
                clean(evidenceRef));
        try {
            auditService.updateDetermination(ctx.ds(), ctx.actor(), auditId, detId, updateReq);
            return seeOther("/attendance/count-day?auditId=" + auditId + "&notice=determination_saved");
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/attendance/count-day?auditId=" + auditId + "&reviewId=" + detId + "&error=determination_invalid");
        }
    }

    @PostMapping("/audits/{auditId}/lock")
    public View lockAudit(
            @PathVariable("auditId") long auditId,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            auditService.lockAudit(ctx.ds(), ctx.actor(), auditId);
            return seeOther("/attendance/count-day?auditId=" + auditId + "&notice=audit_locked");
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/attendance/count-day?auditId=" + auditId + "&error=audit_lock_failed");
        }
    }

    @GetMapping("/audits/{auditId}/binder.pdf")
    public ResponseEntity<byte[]> downloadAuditBinderPdf(
            @PathVariable("auditId") long auditId,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            byte[] pdfBytes = auditService.renderAuditBinderPdf(ctx.ds(), ctx.actor(), auditId);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .header("X-Content-Type-Options", "nosniff")
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            ContentDisposition.attachment()
                                    .filename("count-day-audit-binder.pdf", StandardCharsets.UTF_8)
                                    .build()
                                    .toString())
                    .contentType(MediaType.APPLICATION_PDF)
                    .contentLength(pdfBytes.length)
                    .body(pdfBytes);
        } catch (IllegalArgumentException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Audit binder not found.");
        }
    }

    // ---- 2. Coordinator Teacher Attestation Chase List & Principal Co-Sign ------------------------------

    @GetMapping("/attestations")
    public String attestations(
            @RequestParam(name = "auditId", required = false) String auditIdRaw,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        Long auditId = parsePositiveLongOrNull(auditIdRaw);
        CountDayWorkbenchSnapshot snapshot = auditService.loadWorkbench(
                ctx.ds(), ctx.actor(), auditId, null, null);

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("schoolName", "Teacher Attestations");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/attendance/count-day/attestations");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("snapshot", snapshot);
        model.addAttribute("canViewAudit", true);
        model.addAttribute("showMyAttestations", canShowMyAttestations(ctx));
        model.addAttribute("notice", noticeMessage(noticeCode));
        model.addAttribute("error", errorMessage(errorCode));
        return "attendance/count_day/attestations";
    }

    @PostMapping("/audits/{auditId}/attestations/{attestId}/cosign")
    public View cosignAttestation(
            @PathVariable("auditId") long auditId,
            @PathVariable("attestId") long attestId,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        try {
            auditService.cosignAttestation(ctx.ds(), ctx.actor(), auditId, attestId);
            return seeOther("/attendance/count-day/attestations?auditId=" + auditId + "&notice=attestation_cosigned");
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/attendance/count-day/attestations?auditId=" + auditId + "&error=cosign_failed");
        }
    }

    // ---- 3. Teacher Electronic Attestation Desk ---------------------------------------------------------

    @GetMapping("/my-attestations")
    public String myAttestations(
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        List<TeacherPendingAttestation> sections = auditService.loadMyAttestations(ctx.ds(), ctx.actor());

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("schoolName", "Certify My Classes");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/attendance/count-day/my-attestations");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("sections", sections);
        model.addAttribute("canViewAudit", canViewAuditWorkbench(ctx));
        model.addAttribute("showMyAttestations", true);
        model.addAttribute("notice", noticeMessage(noticeCode));
        model.addAttribute("error", errorMessage(errorCode));
        return "attendance/count_day/my_attestations";
    }

    @PostMapping("/audits/{auditId}/sections/{sectionId}/attest")
    public View attestSection(
            @PathVariable("auditId") long auditId,
            @PathVariable("sectionId") long sectionId,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        String clientIp = request.getRemoteAddr();
        String userAgent = request.getHeader(HttpHeaders.USER_AGENT);
        try {
            auditService.attestSection(ctx.ds(), ctx.actor(), auditId, sectionId, clientIp, userAgent);
            return seeOther("/attendance/count-day/my-attestations?notice=section_attested");
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/attendance/count-day/my-attestations?error=attest_failed");
        }
    }

    // ---- Template formatting helpers --------------------------------------------------------------------

    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TS_FMT.format(instant.atZone(DISTRICT_ZONE));
    }

    public static String formatFte(BigDecimal fte) {
        if (fte == null) {
            return "0.00";
        }
        return fte.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    public static String shortHash(String sha256) {
        if (sha256 == null || sha256.isBlank()) {
            return "—";
        }
        String trimmed = sha256.trim();
        return trimmed.length() > 12 ? trimmed.substring(0, 12) : trimmed;
    }

    public static String auditStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Unknown";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "present_on_count_day" -> "Present on Count Day";
            case "excused_30_day_returned" -> "Returned (30-Day Excused)";
            case "unexcused_10_day_returned" -> "Returned (10-Day Unexcused)";
            case "pending_10_day_return" -> "Pending 10-Day Return";
            case "pending_30_day_return" -> "Pending 30-Day Return";
            case "fte_split_review" -> "FTE Split Review";
            case "ineligible" -> "Ineligible";
            default -> status.replace('_', ' ');
        };
    }

    public static String auditStatusChipClass(String status) {
        if (status == null || status.isBlank()) {
            return "";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "present_on_count_day", "excused_30_day_returned", "unexcused_10_day_returned" -> "b3c-chip--ok";
            case "pending_10_day_return", "pending_30_day_return" -> "b3c-chip--warn";
            case "fte_split_review" -> "b3c-chip--info";
            case "ineligible" -> "b3c-chip--alert";
            default -> "";
        };
    }

    public static String auditStatusIcon(String status) {
        if (status == null || status.isBlank()) {
            return "info";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "present_on_count_day" -> "check_circle";
            case "excused_30_day_returned", "unexcused_10_day_returned" -> "how_to_reg";
            case "pending_10_day_return" -> "schedule";
            case "pending_30_day_return" -> "hourglass_empty";
            case "fte_split_review" -> "tune";
            case "ineligible" -> "block";
            default -> "info";
        };
    }

    // ---- Internal helpers -------------------------------------------------------------------------------

    private Context resolveContext(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Number id) || id.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to access Count Day Audit.");
        }
        DataSource ds = pools.primaryFor(tenant);
        return new Context(tenant, ds, id.longValue());
    }

    private boolean canViewAuditWorkbench(Context ctx) {
        if (reachService == null) {
            return false;
        }
        HomeReach reach = reachService.reachOf(ctx.ds(), ctx.actor());
        return reach.hasPermission(CountDayAuditModels.PERM_COUNT_DAY_AUDIT)
                || reach.hasPermission(CountDayAuditModels.PERM_COUNT_DAY_CERTIFY);
    }

    private boolean canShowMyAttestations(Context ctx) {
        if (reachService == null) {
            return true;
        }
        HomeReach reach = reachService.reachOf(ctx.ds(), ctx.actor());
        return reach.hasTeaching()
                || reach.hasPermission(CountDayAuditModels.PERM_COUNT_DAY_ATTEST)
                || reach.hasPermission(CountDayAuditModels.PERM_COUNT_DAY_CERTIFY);
    }

    private static List<SchoolOption> loadActiveSchools(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT id, name FROM dbo.schools WHERE active = 1 ORDER BY name ASC, id ASC")
                .query((rs, n) -> new SchoolOption(rs.getLong("id"), rs.getString("name")))
                .list();
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static View seeOther(String target) {
        RedirectView view = new RedirectView(target, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static Long parsePositiveLongOrNull(String raw) {
        String s = clean(raw);
        if (s == null) {
            return null;
        }
        try {
            long val = Long.parseLong(s);
            return val > 0 ? val : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static LocalDate parseDateOrNull(String raw) {
        String s = clean(raw);
        if (s == null) {
            return null;
        }
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static BigDecimal parseDecimalOrNull(String raw) {
        String s = clean(raw);
        if (s == null) {
            return null;
        }
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String noticeMessage(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "audit_refreshed" -> "Count Day audit snapshot created and refreshed.";
            case "determination_saved" -> "Student Count Day determination saved.";
            case "audit_locked" -> "Count Day audit cycle locked and certified for ISD submission.";
            case "attestation_cosigned" -> "Principal co-signature recorded on teacher attestation.";
            case "section_attested" -> "Count Day attendance electronically certified and hashed.";
            default -> null;
        };
    }

    private static String errorMessage(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "audit_refresh_failed" -> "Unable to create or refresh the Count Day audit snapshot. Verify the cycle and count date.";
            case "determination_invalid" -> "Unable to update the determination. Confirm FTE, status, and that the audit cycle is still open.";
            case "audit_lock_failed" -> "Unable to lock this Count Day audit cycle.";
            case "cosign_failed" -> "Unable to record principal co-signature for this attestation.";
            case "attest_failed" -> "Unable to certify Count Day attendance for this section.";
            default -> null;
        };
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long actor) {}
}
