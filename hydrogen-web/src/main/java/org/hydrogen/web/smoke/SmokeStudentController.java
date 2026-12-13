package org.hydrogen.web.smoke;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.student.SmokeStudent;
import org.hydrogen.domain.student.SmokeStudentRepository;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.server.ResponseStatusException;

/**
 * {@code GET /students/{id}}: the walking-skeleton student page, rendered in the B3-C shell from a real
 * row of the district the request belongs to. Every request is written to the FERPA access log, a
 * missing student included.
 *
 * <p>A walking-skeleton page for the conformance suites, not a product route: it is registered only under
 * the {@code conformance} profile, so a production build never serves it.
 */
@Controller
@Profile("conformance")
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class SmokeStudentController {

    private final SmokeStudentRepository students;
    private final TenantPoolManager pools;

    public SmokeStudentController(SmokeStudentRepository students, TenantPoolManager pools) {
        this.students = students;
        this.pools = pools;
    }

    @GetMapping("/students/{id}")
    @AuditsStudentAccess(action = "viewed_student")
    public String show(
            @PathVariable("id") long id,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Vary", "Cookie");
        TenantDescriptor tenant = TenantContext.requireCurrent();
        SmokeStudent student = students.findById(pools.replicaOrPrimaryFor(tenant), id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        model.addAttribute("student", student);
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/students/" + student.id());
        return "students/smoke_show";
    }
}
