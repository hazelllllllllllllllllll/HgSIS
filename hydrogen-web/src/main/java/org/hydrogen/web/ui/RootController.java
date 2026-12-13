package org.hydrogen.web.ui;

import jakarta.servlet.http.HttpServletRequest;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.security.TemplateSecurity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * {@code GET /}: sends signed-in users to the student list and anonymous visitors to the sign-in page.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("Root redirect")
public class RootController {

    @GetMapping("/")
    public String root(HttpServletRequest request) {
        boolean signedIn = TemplateSecurity.currentUser() != null
                || request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number;
        return signedIn ? "redirect:/students" : "redirect:/sign-in";
    }
}
