package org.hydrogen.web.health;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.hallpass.ClinicEPassHandoffService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Tier-2B Clinic E-Pass Handoff controller ({@code /health/clinic/epass/**}).
 *
 * <p>Provides 1-tap {@code Receive in Clinic} and {@code Return to Class} actions for clinic operations staff
 * holding {@code health.clinic_log}. Delegates visit creation and pass completion to
 * {@link ClinicEPassHandoffService} without leaking any clinical fields back to classroom, kiosk, or student
 * hall pass views.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "health_clinic_epass")
public class ClinicEPassController {

    private final TenantPoolManager pools;
    private final ClinicEPassHandoffService handoff;

    public ClinicEPassController(TenantPoolManager pools, ClinicEPassHandoffService handoff) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.handoff = Objects.requireNonNull(handoff, "handoff");
    }

    @PostMapping("/health/clinic/epass/{passId}/receive")
    @AuditsStudentAccess(action = "received_clinic_epass_arrival")
    public String receiveInClinic(
            @PathVariable("passId") long passId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "date", required = false) String date,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            handoff.receiveInClinic(ds, actor, passId);
            redirect.addAttribute("notice", "Student received in the clinic and checked in to the Daily Clinic Log.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        preserveClinicFilters(redirect, schoolId, date);
        return "redirect:/health/clinic";
    }

    @PostMapping("/health/clinic/epass/{passId}/return")
    @AuditsStudentAccess(action = "returned_clinic_epass_student")
    public String returnFromClinic(
            @PathVariable("passId") long passId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "date", required = false) String date,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            handoff.returnFromClinic(ds, actor, passId);
            redirect.addAttribute("notice", "Clinic E-Pass completed and student marked returned to class.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        preserveClinicFilters(redirect, schoolId, date);
        return "redirect:/health/clinic";
    }

    private static void preserveClinicFilters(RedirectAttributes redirect, Long schoolId, String date) {
        if (schoolId != null && schoolId > 0) {
            redirect.addAttribute("schoolId", schoolId);
        }
        if (date != null && !date.isBlank()) {
            redirect.addAttribute("date", date.trim());
        }
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static long requireActor(HttpServletRequest request) {
        var user = TemplateSecurity.currentUser();
        if (user != null) {
            return user.userId();
        }
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in required");
    }
}
