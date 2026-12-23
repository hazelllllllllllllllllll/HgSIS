package org.hydrogen.hub.web;

import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Liveness probe ({@code GET /healthz}) for the standalone County Superintendent DMZ Hub. Touches
 * zero database tables and returns zero PII.
 */
@RestController
@ConditionalOnHydrogenRole(HydrogenRole.HUB)
public class CountyHubHealthController {

    @GetMapping(path = "/healthz", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> healthz() {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.TEXT_PLAIN)
                .body("OK");
    }
}
