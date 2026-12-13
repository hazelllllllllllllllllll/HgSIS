package org.hydrogen;

import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /healthz}: answers {@code 200 OK} when the process is up. {@code DistrictRoutingFilter} lets
 * this path through without a district host, so a load balancer can probe it by address. It reads no
 * database and returns no student data.
 */
@RestController
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint(reason = "Liveness only; touches no database")
class HealthController {

    @GetMapping(path = "/healthz", produces = MediaType.TEXT_PLAIN_VALUE)
    ResponseEntity<String> healthz() {
        return ResponseEntity.ok().header("Cache-Control", "no-store").body("OK");
    }
}
