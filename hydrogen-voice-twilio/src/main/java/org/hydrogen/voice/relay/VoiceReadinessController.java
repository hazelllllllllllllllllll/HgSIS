package org.hydrogen.voice.relay;

import java.util.Objects;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Load-balancer readiness probe for {@code roles=voice} nodes.
 * Flips immediately from {@code 200 OK} to {@code 503 Service Unavailable} once drain begins
 * so load balancers stop routing new ConversationRelay WebSockets while active calls finish.
 */
@RestController
@ConditionalOnHydrogenRole(HydrogenRole.VOICE)
@ConditionalOnProperty(name = "hydrogen.voice.relay-token-secret")
public class VoiceReadinessController {

    public record VoiceReadinessStatus(String status, int activeCalls) {}

    private final VoiceDrainCoordinator drainCoordinator;

    public VoiceReadinessController(VoiceDrainCoordinator drainCoordinator) {
        this.drainCoordinator = Objects.requireNonNull(drainCoordinator, "drainCoordinator is required");
    }

    @GetMapping("/healthz/ready")
    public ResponseEntity<VoiceReadinessStatus> readiness() {
        int active = drainCoordinator.activeCalls();
        if (drainCoordinator.isDraining()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new VoiceReadinessStatus("DRAINING", active));
        }
        return ResponseEntity.ok(new VoiceReadinessStatus("READY", active));
    }
}
