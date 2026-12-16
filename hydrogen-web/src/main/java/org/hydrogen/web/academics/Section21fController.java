package org.hydrogen.web.academics;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.academics.AcademicsAccessDeniedException;
import org.hydrogen.domain.academics.Section21fModels.LogTwiCmd;
import org.hydrogen.domain.academics.Section21fModels.Section21fDashboard;
import org.hydrogen.domain.academics.Section21fModels.SubmitRequestCmd;
import org.hydrogen.domain.academics.Section21fService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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
 * Web controller for Michigan Section 21f Virtual Course Entitlement, Parent Consent,
 * 8 Statutory Denial Grounds, Certificated Mentor Validation, and 4-Week Count Day
 * Two-Way Interaction Logs ({@code V066}, {@code MCL 388.1621f}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/academics/section-21f")
@AuditsStudentAccess(action = "section_21f_virtual")
public class Section21fController {

    private static final String EXTRA_CSS = "/css/academics.css";
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final DateTimeFormatter SHORT_DATE_FMT =
            DateTimeFormatter.ofPattern("MMM d", Locale.US);
    private static final DateTimeFormatter FULL_DATE_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US);
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);

    private final Section21fService section21fService;
    private final TenantPoolManager pools;

    @Autowired
    public Section21fController(
            Section21fService section21fService,
            TenantPoolManager pools) {
        this.section21fService = Objects.requireNonNull(section21fService, "section21fService");
        this.pools = Objects.requireNonNull(pools, "pools");
    }

    @ExceptionHandler(AcademicsAccessDeniedException.class)
    public ResponseEntity<Void> handleDenied(
            AcademicsAccessDeniedException ex,
            HttpServletResponse response) {
        noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .build();
    }

    @GetMapping({"", "/"})
    public String dashboard(
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "countDate", required = false) String countDateRaw,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorParam,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        Long schoolId = parsePositiveLongOrNull(schoolIdRaw);
        LocalDate countDateOverride = parseOptionalDate(countDateRaw);

        Section21fDashboard dashboard = section21fService.loadDashboard(
                ctx.ds(), ctx.actor(), schoolId, countDateOverride);

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("schoolName", "Section 21f Virtual");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/academics/section-21f");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("notice", noticeMessage(noticeCode));
        model.addAttribute("error", sanitizeError(errorParam));
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("filterSchoolId", schoolId);
        model.addAttribute("filterCountDate", dashboard.activeCountDate() != null
                ? dashboard.activeCountDate().toString()
                : "");
        model.addAttribute("denialReasons", Section21fService.STATUTORY_DENIAL_REASONS);
        model.addAttribute("twiChannels", Section21fService.TWI_CHANNELS);
        model.addAttribute("todayIso", LocalDate.now(DISTRICT_ZONE).toString());
        return "academics/section_21f";
    }

    @PostMapping("/requests")
    public View submitRequest(
            @RequestParam(name = "studentId", defaultValue = "") String studentIdRaw,
            @RequestParam(name = "schoolYearId", defaultValue = "") String schoolYearIdRaw,
            @RequestParam(name = "termCode", defaultValue = "") String termCodeRaw,
            @RequestParam(name = "courseId", defaultValue = "") String courseIdRaw,
            @RequestParam(name = "providerName", required = false) String providerNameRaw,
            @RequestParam(name = "parentConsentGiven", required = false) String parentConsentRaw,
            @RequestParam(name = "parentConsentByGuardianId", required = false) String guardianIdRaw,
            @RequestParam(name = "edpAligned", required = false) String edpAlignedRaw,
            @RequestParam(name = "notes", required = false) String notesRaw,
            @RequestParam(name = "filterSchoolId", required = false) String filterSchoolIdRaw,
            @RequestParam(name = "filterCountDate", required = false) String filterCountDateRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        String filterSuffix = buildFilterSuffix(
                parsePositiveLongOrNull(filterSchoolIdRaw),
                parseOptionalDate(filterCountDateRaw));
        try {
            long studentId = parseRequiredId(studentIdRaw, "Student");
            long schoolYearId = parseRequiredId(schoolYearIdRaw, "School year");
            String termCode = requireText(termCodeRaw, "Term code");
            long courseId = parseRequiredId(courseIdRaw, "Course");
            Long guardianId = parseOptionalId(guardianIdRaw, "Consenting guardian");
            boolean parentConsentGiven = isChecked(parentConsentRaw);
            boolean edpAligned = isChecked(edpAlignedRaw);

            SubmitRequestCmd cmd = new SubmitRequestCmd(
                    studentId,
                    schoolYearId,
                    termCode,
                    courseId,
                    clean(providerNameRaw),
                    parentConsentGiven,
                    guardianId,
                    parentConsentGiven ? Instant.now() : null,
                    edpAligned,
                    clean(notesRaw));

            section21fService.submitRequest(ctx.ds(), ctx.actor(), cmd);
            return seeOther("/academics/section-21f?notice=request_submitted" + filterSuffix);
        } catch (AcademicsAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/academics/section-21f?error=" + urlEncode(ex.getMessage()) + filterSuffix);
        }
    }

    @PostMapping("/requests/{id}/approve")
    public View approveRequest(
            @PathVariable("id") long requestId,
            @RequestParam(name = "mentorUserId", defaultValue = "") String mentorUserIdRaw,
            @RequestParam(name = "filterSchoolId", required = false) String filterSchoolIdRaw,
            @RequestParam(name = "filterCountDate", required = false) String filterCountDateRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        String filterSuffix = buildFilterSuffix(
                parsePositiveLongOrNull(filterSchoolIdRaw),
                parseOptionalDate(filterCountDateRaw));
        try {
            long mentorUserId = parseRequiredId(mentorUserIdRaw, "Certificated mentor");
            section21fService.approveRequest(ctx.ds(), ctx.actor(), requestId, mentorUserId);
            return seeOther("/academics/section-21f?notice=request_approved" + filterSuffix);
        } catch (AcademicsAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/academics/section-21f?error=" + urlEncode(ex.getMessage()) + filterSuffix);
        }
    }

    @PostMapping("/requests/{id}/deny")
    public View denyRequest(
            @PathVariable("id") long requestId,
            @RequestParam(name = "denialReasonCode", defaultValue = "") String denialReasonCodeRaw,
            @RequestParam(name = "denialWrittenNoticeSentOn", required = false) String noticeSentOnRaw,
            @RequestParam(name = "isdAppealRightsIncluded", required = false) String isdAppealRightsRaw,
            @RequestParam(name = "filterSchoolId", required = false) String filterSchoolIdRaw,
            @RequestParam(name = "filterCountDate", required = false) String filterCountDateRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        String filterSuffix = buildFilterSuffix(
                parsePositiveLongOrNull(filterSchoolIdRaw),
                parseOptionalDate(filterCountDateRaw));
        try {
            String reasonCode = requireText(denialReasonCodeRaw, "Statutory denial reason");
            LocalDate noticeSentOn = parseOptionalDate(noticeSentOnRaw);
            boolean isdAppealRightsIncluded = isChecked(isdAppealRightsRaw);
            section21fService.denyRequest(
                    ctx.ds(),
                    ctx.actor(),
                    requestId,
                    reasonCode,
                    noticeSentOn,
                    isdAppealRightsIncluded);
            return seeOther("/academics/section-21f?notice=request_denied" + filterSuffix);
        } catch (AcademicsAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/academics/section-21f?error=" + urlEncode(ex.getMessage()) + filterSuffix);
        }
    }

    @PostMapping("/twi")
    public View logTwoWayInteraction(
            @RequestParam(name = "section21fRequestId", required = false) String requestIdRaw,
            @RequestParam(name = "studentId", defaultValue = "") String studentIdRaw,
            @RequestParam(name = "sectionId", required = false) String sectionIdRaw,
            @RequestParam(name = "countDayAuditId", required = false) String countDayAuditIdRaw,
            @RequestParam(name = "countWeekNumber", defaultValue = "") String countWeekRaw,
            @RequestParam(name = "weekStartsOn", required = false) String weekStartsOnRaw,
            @RequestParam(name = "weekEndsOn", required = false) String weekEndsOnRaw,
            @RequestParam(name = "mentorUserId", defaultValue = "") String mentorUserIdRaw,
            @RequestParam(name = "channel", defaultValue = "") String channelRaw,
            @RequestParam(name = "twoWayVerified", required = false) String twoWayVerifiedRaw,
            @RequestParam(name = "fourDayBreakWaiver", required = false) String breakWaiverRaw,
            @RequestParam(name = "courseContentSummary", defaultValue = "") String summaryRaw,
            @RequestParam(name = "filterSchoolId", required = false) String filterSchoolIdRaw,
            @RequestParam(name = "filterCountDate", required = false) String filterCountDateRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        LocalDate filterCountDate = parseOptionalDate(filterCountDateRaw);
        String filterSuffix = buildFilterSuffix(parsePositiveLongOrNull(filterSchoolIdRaw), filterCountDate);
        try {
            Long section21fRequestId = parseOptionalId(requestIdRaw, "Section 21f request");
            long studentId = parseRequiredId(studentIdRaw, "Student");
            Long sectionId = parseOptionalId(sectionIdRaw, "Section");
            Long countDayAuditId = parseOptionalId(countDayAuditIdRaw, "Count Day audit");
            int weekNumber = parseRequiredInt(countWeekRaw, "Count week number", 1, 4);

            LocalDate weekStart = parseOptionalDate(weekStartsOnRaw);
            LocalDate weekEnd = parseOptionalDate(weekEndsOnRaw);
            if (weekStart == null && filterCountDate != null) {
                weekStart = filterCountDate.plusDays((long) (weekNumber - 1) * 7L);
            }
            if (weekStart == null) {
                throw new IllegalArgumentException("Week start date is required.");
            }
            if (weekEnd == null) {
                weekEnd = weekStart.plusDays(6);
            }

            long mentorUserId = parseRequiredId(mentorUserIdRaw, "Certificated mentor");
            String channel = requireText(channelRaw, "Interaction channel");
            String summary = requireText(summaryRaw, "Course content summary");
            boolean twoWayVerified = isChecked(twoWayVerifiedRaw);
            boolean breakWaiver = isChecked(breakWaiverRaw) || "break_waiver".equalsIgnoreCase(channel);
            Instant now = Instant.now();

            LogTwiCmd cmd = new LogTwiCmd(
                    section21fRequestId,
                    studentId,
                    sectionId,
                    countDayAuditId,
                    weekNumber,
                    weekStart,
                    weekEnd,
                    mentorUserId,
                    now,
                    channel,
                    twoWayVerified,
                    twoWayVerified && !breakWaiver ? now : null,
                    summary,
                    breakWaiver);

            section21fService.logTwoWayInteraction(ctx.ds(), ctx.actor(), cmd);
            return seeOther("/academics/section-21f?notice=twi_logged" + filterSuffix);
        } catch (AcademicsAccessDeniedException denied) {
            throw denied;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return seeOther("/academics/section-21f?error=" + urlEncode(ex.getMessage()) + filterSuffix);
        }
    }

    // ---- Template Formatting Helpers -------------------------------------------------------------------

    public static String statusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Unknown";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "requested" -> "Requested";
            case "approved" -> "Approved";
            case "denied" -> "Denied";
            case "appealed_isd" -> "Appealed to ISD";
            case "enrolled" -> "Enrolled";
            case "withdrawn" -> "Withdrawn";
            default -> status.trim().replace('_', ' ');
        };
    }

    public static String statusChipClass(String status) {
        if (status == null || status.isBlank()) {
            return "";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "approved", "enrolled" -> "b3c-chip--ok";
            case "requested" -> "b3c-chip--info";
            case "appealed_isd" -> "b3c-chip--warn";
            case "denied" -> "b3c-chip--alert";
            default -> "";
        };
    }

    public static String channelLabel(String channel) {
        if (channel == null || channel.isBlank()) {
            return "—";
        }
        String key = channel.trim().toLowerCase(Locale.ROOT);
        Map<String, String> labels = Section21fService.TWI_CHANNELS;
        return labels.getOrDefault(key, channel.trim().replace('_', ' '));
    }

    public static String formatShortRange(LocalDate start, LocalDate end) {
        if (start == null || end == null) {
            return "—";
        }
        return SHORT_DATE_FMT.format(start) + " – " + SHORT_DATE_FMT.format(end);
    }

    public static String formatDate(LocalDate date) {
        if (date == null) {
            return "—";
        }
        return FULL_DATE_FMT.format(date);
    }

    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TS_FMT.format(instant.atZone(DISTRICT_ZONE));
    }

    public static String cycleKindLabel(String cycleKind) {
        if (cycleKind == null || cycleKind.isBlank()) {
            return "Count Day";
        }
        return switch (cycleKind.trim().toLowerCase(Locale.ROOT)) {
            case "fall_october" -> "Fall October Count";
            case "spring_february" -> "Spring February Count";
            default -> cycleKind.trim().replace('_', ' ');
        };
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private Context resolveContext(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Number id) || id.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to access Section 21f.");
        }
        DataSource ds = pools.primaryFor(tenant);
        return new Context(tenant, ds, id.longValue());
    }

    private static String buildFilterSuffix(Long schoolId, LocalDate countDate) {
        StringBuilder sb = new StringBuilder();
        if (schoolId != null && schoolId > 0) {
            sb.append("&schoolId=").append(schoolId);
        }
        if (countDate != null) {
            sb.append("&countDate=").append(countDate);
        }
        return sb.toString();
    }

    private static boolean isChecked(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        return "true".equals(trimmed) || "1".equals(trimmed) || "on".equals(trimmed) || "yes".equals(trimmed);
    }

    private static long parseRequiredId(String raw, String label) {
        Long value = parseOptionalId(raw, label);
        if (value == null) {
            throw new IllegalArgumentException(label + " is required.");
        }
        return value;
    }

    private static Long parseOptionalId(String raw, String label) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            return null;
        }
        try {
            long value = Long.parseLong(trimmed);
            if (value <= 0) {
                throw new IllegalArgumentException(label + " must be a positive identifier.");
            }
            return value;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(label + " is invalid.");
        }
    }

    private static Long parsePositiveLongOrNull(String raw) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            return null;
        }
        try {
            long val = Long.parseLong(trimmed);
            return val > 0 ? val : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static int parseRequiredInt(String raw, String label, int min, int max) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            throw new IllegalArgumentException(label + " is required.");
        }
        try {
            int val = Integer.parseInt(trimmed);
            if (val < min || val > max) {
                throw new IllegalArgumentException(label + " must be between " + min + " and " + max + ".");
            }
            return val;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(label + " must be a whole number.");
        }
    }

    private static LocalDate parseOptionalDate(String raw) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            return null;
        }
        try {
            return LocalDate.parse(trimmed);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Date must use YYYY-MM-DD format.");
        }
    }

    private static String requireText(String raw, String label) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            throw new IllegalArgumentException(label + " is required.");
        }
        return trimmed;
    }

    private static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String sanitizeError(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() > 320 ? trimmed.substring(0, 320) : trimmed;
    }

    private static String urlEncode(String raw) {
        String safe = (raw == null || raw.isBlank()) ? "Action could not be completed." : raw.trim();
        if (safe.length() > 280) {
            safe = safe.substring(0, 280);
        }
        return URLEncoder.encode(safe, StandardCharsets.UTF_8);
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

    private static String noticeMessage(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "request_submitted" -> "Section 21f virtual course request submitted.";
            case "request_approved" -> "Section 21f request approved with certificated mentor assigned.";
            case "request_denied" -> "Section 21f request denied on statutory ground with ISD appeal rights documented.";
            case "twi_logged" -> "Count Day two-way interaction log recorded.";
            default -> null;
        };
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long actor) {}
}
