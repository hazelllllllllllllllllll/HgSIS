package org.hydrogen.web.students;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.enrollment.QuickJumpResult;
import org.hydrogen.domain.enrollment.QuickJumpService;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

/**
 * {@code GET /quick-jump?q=...}: what the Quick Jump box submits. It sends the browser straight to the one
 * screen or student that matches, or else to the student list with the same search so the user can choose.
 * The destination is always built here from ids and fixed paths, never copied from the request, so it
 * cannot be made to send anyone off the site. Every request is audited because it searches students.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class QuickJumpController {

    private static final int MAX_QUERY = 200;

    private final StudentWeb web;
    private final QuickJumpService quickJump;

    public QuickJumpController(StudentWeb web, QuickJumpService quickJump) {
        this.web = web;
        this.quickJump = quickJump;
    }

    @GetMapping("/quick-jump")
    @AuditsStudentAccess(action = "quick_jump")
    public ModelAndView jump(
            @RequestParam(name = "q", defaultValue = "") String q,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        String typed = q.length() > MAX_QUERY ? q.substring(0, MAX_QUERY) : q;
        QuickJumpResult result = quickJump.jump(web.ds(), typed, web.viewFilter(actor));
        return web.redirect(result.destination());
    }
}
