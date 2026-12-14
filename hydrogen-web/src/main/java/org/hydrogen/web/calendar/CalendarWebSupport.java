package org.hydrogen.web.calendar;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.calendar.CalendarAccessService;
import org.hydrogen.domain.calendar.CalendarValidationException;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.calendar.CalendarPageModels.BannerModel;
import org.hydrogen.web.calendar.CalendarPageModels.PivotPermissions;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;

/** Shared tenant, security-header, flash-banner, and parsing helpers for Track 1A calendar/academic controllers. */
@Component
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class CalendarWebSupport {

    private static final String FLASH_PREFIX = "hydrogen.cal.flash.";

    public enum PageKey {
        CALENDAR,
        YEARS,
        GRADING,
        ATTENDANCE_CODES
    }

    private final TenantPoolManager pools;

    public CalendarWebSupport(TenantPoolManager pools) {
        this.pools = Objects.requireNonNull(pools, "pools");
    }

    public TenantDescriptor tenant() {
        return TenantContext.requireCurrent();
    }

    public DataSource ds() {
        return pools.primaryFor(tenant());
    }

    public long requireActor(HttpServletRequest request) {
        if (!(request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id)
                || id.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        return id.longValue();
    }

    public void noStore(HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Vary", "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    public PivotPermissions pivotPermissions(CalendarAccessService access, DataSource ds, long actorUserId) {
        return new PivotPermissions(
                access.calendarViewScope(ds, actorUserId).hasAccess(),
                access.calendarManageScope(ds, actorUserId).hasAccess(),
                access.gradingSetupScope(ds, actorUserId).hasAccess(),
                access.attendanceCodesScope(ds, actorUserId).hasAccess());
    }

    public void flashSuccess(HttpServletRequest request, PageKey key, String title, String detail) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            String base = FLASH_PREFIX + key.name();
            session.setAttribute(base + ".tone", "cal-banner--ok");
            session.setAttribute(base + ".role", "status");
            session.setAttribute(base + ".title", title == null ? "" : title);
            session.setAttribute(base + ".detail", detail == null ? "" : detail);
        }
    }

    public void flashError(HttpServletRequest request, PageKey key, String title, String detail) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            String base = FLASH_PREFIX + key.name();
            session.setAttribute(base + ".tone", "cal-banner--danger");
            session.setAttribute(base + ".role", "alert");
            session.setAttribute(base + ".title", title == null ? "" : title);
            session.setAttribute(base + ".detail", detail == null ? "" : detail);
        }
    }

    public BannerModel takeFlash(HttpServletRequest request, PageKey key) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        String base = FLASH_PREFIX + key.name();
        Object tone = session.getAttribute(base + ".tone");
        if (tone instanceof String t && !t.isBlank()) {
            String role = session.getAttribute(base + ".role") instanceof String r ? r : "status";
            String title = session.getAttribute(base + ".title") instanceof String ti ? ti : "";
            String detail = session.getAttribute(base + ".detail") instanceof String d ? d : "";
            session.removeAttribute(base + ".tone");
            session.removeAttribute(base + ".role");
            session.removeAttribute(base + ".title");
            session.removeAttribute(base + ".detail");
            return new BannerModel(t, role, title, detail, null, null);
        }
        return null;
    }

    public String seeOther(HttpServletRequest request, String path) {
        request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
        return "redirect:" + path;
    }

    public static Long parseOptionalLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            throw new CalendarValidationException("Invalid numeric identifier.");
        }
    }

    public static Integer parseOptionalInt(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            throw new CalendarValidationException(label + " must be a whole number.");
        }
    }

    public static int parseRequiredInt(String raw, String label) {
        Integer v = parseOptionalInt(raw, label);
        if (v == null) {
            throw new CalendarValidationException(label + " is required.");
        }
        return v;
    }

    public static BigDecimal parseOptionalDecimal(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            throw new CalendarValidationException(label + " must be a valid decimal number.");
        }
    }

    public static BigDecimal parseRequiredDecimal(String raw, String label) {
        BigDecimal v = parseOptionalDecimal(raw, label);
        if (v == null) {
            throw new CalendarValidationException(label + " is required.");
        }
        return v;
    }

    public static LocalDate parseOptionalDate(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new CalendarValidationException(label + " must use YYYY-MM-DD format.");
        }
    }

    public static LocalDate parseRequiredDate(String raw, String label) {
        LocalDate d = parseOptionalDate(raw, label);
        if (d == null) {
            throw new CalendarValidationException(label + " is required.");
        }
        return d;
    }

    public static YearMonth parseOptionalYearMonth(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return YearMonth.parse(raw.trim());
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
