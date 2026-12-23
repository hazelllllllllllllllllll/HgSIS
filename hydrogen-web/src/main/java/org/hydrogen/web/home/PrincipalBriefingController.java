package org.hydrogen.web.home;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.home.BriefingModels.BriefingAccessDeniedException;
import org.hydrogen.domain.home.BriefingModels.NudgeResult;
import org.hydrogen.domain.home.BriefingModels.PrincipalBriefing;
import org.hydrogen.domain.home.BriefingModels.SnapshotResult;
import org.hydrogen.domain.home.PrincipalBriefingService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Principal Morning Briefing command view ({@code /home/briefing}), 1-click teacher roll-call nudges
 * ({@code POST /home/briefing/nudge}), and daily baseline snapshot capture ({@code POST /home/briefing/snapshot}).
 *
 * <p>Every route is audited under {@code principal_morning_briefing}, sets
 * {@code Cache-Control: private, no-store} and {@code Vary: Cookie}, requires a signed-in user ({@code 401}),
 * enforces school scope and {@code home.briefing_view} / {@code home.briefing_nudge} ({@code 403}), and relies
 * on Spring Security CSRF protection for all POST mutations.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "principal_morning_briefing")
public class PrincipalBriefingController {

    private static final int MAX_MESSAGE_LENGTH = 240;

    private final TenantPoolManager pools;
    private final PrincipalBriefingService briefingService;
    private final ZoneId timeZone;

    @Autowired
    public PrincipalBriefingController(
            TenantPoolManager pools,
            PrincipalBriefingService briefingService,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.briefingService = Objects.requireNonNull(briefingService, "briefingService");
        this.timeZone = ZoneId.of(timeZone == null || timeZone.isBlank() ? "America/Detroit" : timeZone.trim());
    }

    public PrincipalBriefingController(
            TenantPoolManager pools,
            PrincipalBriefingService briefingService) {
        this(pools, briefingService, "America/Detroit");
    }

    @GetMapping("/home/briefing")
    @AuditsStudentAccess(action = "principal_morning_briefing")
    public ModelAndView briefing(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "date", required = false) String dateRaw,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        LocalDate requestedDate = parseOptionalDate(dateRaw);

        PrincipalBriefing briefing;
        try {
            briefing = briefingService.loadBriefing(ds, actor, schoolId, requestedDate);
        } catch (BriefingAccessDeniedException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", buildBriefingPath(briefing.school().schoolId(), briefing.briefingDate(), null, null));
        model.put("briefing", briefing);
        model.put("timeZone", timeZone);
        model.put("notice", resolveNotice(notice));
        model.put("error", resolveError(error));
        return new ModelAndView("home/briefing", model);
    }

    @PostMapping("/home/briefing/nudge")
    @AuditsStudentAccess(action = "principal_morning_briefing")
    public ModelAndView nudge(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("sectionId") long sectionId,
            @RequestParam(name = "date", required = false) String dateRaw,
            @RequestParam(name = "channel", defaultValue = "in_app") String channel,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        LocalDate requestedDate = parseOptionalDate(dateRaw);

        NudgeResult result;
        try {
            result = briefingService.nudgeUnsubmittedSection(ds, actor, schoolId, sectionId, requestedDate, channel);
        } catch (BriefingAccessDeniedException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }

        LocalDate redirectDate = result.attendanceDate() != null ? result.attendanceDate() : requestedDate;
        if (result.ok()) {
            return seeOther(buildBriefingPath(schoolId, redirectDate, "nudged", null));
        }
        if (result.onCooldown()) {
            return seeOther(buildBriefingPath(schoolId, redirectDate, null, "nudge_cooldown"));
        }
        return seeOther(buildBriefingPath(schoolId, redirectDate, "already_submitted", null));
    }

    @PostMapping("/home/briefing/snapshot")
    @AuditsStudentAccess(action = "principal_morning_briefing")
    public ModelAndView captureSnapshot(
            @RequestParam("schoolId") long schoolId,
            @RequestParam(name = "date", required = false) String dateRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = actor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        LocalDate requestedDate = parseOptionalDate(dateRaw);

        SnapshotResult result;
        try {
            result = briefingService.captureSnapshot(ds, actor, schoolId, requestedDate);
        } catch (BriefingAccessDeniedException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }

        LocalDate redirectDate = (result.snapshot() != null && result.snapshot().briefingDate() != null)
                ? result.snapshot().briefingDate()
                : requestedDate;
        String noticeCode = result.created() ? "snapshot_created" : "snapshot_updated";
        return seeOther(buildBriefingPath(schoolId, redirectDate, noticeCode, null));
    }

    // ---- helpers ------------------------------------------------------------------------------------------

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static long actor(HttpServletRequest request) {
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private static LocalDate parseOptionalDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid date format. Use YYYY-MM-DD.", e);
        }
    }

    private static String buildBriefingPath(long schoolId, LocalDate date, String noticeCode, String errorCode) {
        StringBuilder sb = new StringBuilder("/home/briefing?schoolId=").append(schoolId);
        if (date != null) {
            sb.append("&date=").append(date);
        }
        if (noticeCode != null && !noticeCode.isBlank()) {
            sb.append("&notice=").append(noticeCode);
        }
        if (errorCode != null && !errorCode.isBlank()) {
            sb.append("&error=").append(errorCode);
        }
        return sb.toString();
    }

    private static ModelAndView seeOther(String path) {
        RedirectView view = new RedirectView(URI.create(path).toString(), true, false, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(view);
    }

    private static String resolveNotice(String raw) {
        String clean = sanitizeText(raw);
        if (clean == null) {
            return null;
        }
        return switch (clean) {
            case "nudged" -> "We sent a roll-call reminder to the teacher.";
            case "already_submitted" -> "Attendance has already been submitted for that class.";
            case "snapshot_created" -> "We saved today's morning briefing baseline snapshot.";
            case "snapshot_updated" -> "We refreshed today's morning briefing baseline snapshot.";
            default -> clean;
        };
    }

    private static String resolveError(String raw) {
        String clean = sanitizeText(raw);
        if (clean == null) {
            return null;
        }
        return switch (clean) {
            case "nudge_cooldown" -> "We already sent a roll-call reminder for that class within the last 15 minutes. Please wait before sending another.";
            default -> clean;
        };
    }

    private static String sanitizeText(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_MESSAGE_LENGTH));
        for (int i = 0; i < raw.length() && sb.length() < MAX_MESSAGE_LENGTH; i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c != 0x7f) {
                sb.append(c);
            }
        }
        String trimmed = sb.toString().trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
