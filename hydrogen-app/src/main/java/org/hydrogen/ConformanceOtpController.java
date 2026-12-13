package org.hydrogen;

import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Conformance-only inbox for {@link ConformanceOtpStore}: returns the latest email sign-in code issued for
 * an address in the active district. Absent outside the {@code conformance} profile.
 */
@RestController
@Profile("conformance")
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("Conformance-only OTP inbox")
class ConformanceOtpController {

    private final ConformanceOtpStore store;

    ConformanceOtpController(ConformanceOtpStore store) {
        this.store = store;
    }

    @GetMapping(path = "/_conformance/otp", produces = MediaType.TEXT_PLAIN_VALUE)
    ResponseEntity<String> latest(@RequestParam("email") String email) {
        String district = TenantContext.requireCurrent().slug();
        String code = store.latest(district, email)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(code);
    }
}
