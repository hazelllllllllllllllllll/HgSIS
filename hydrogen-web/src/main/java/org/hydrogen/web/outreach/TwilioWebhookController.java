package org.hydrogen.web.outreach;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.InboundSmsOutcome;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.StatusCallbackOutcome;
import org.hydrogen.domain.outreach.provider.CommsWebhookService;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Stateless HMAC-SHA1 signed Twilio webhook endpoints for inbound SMS ({@code STOP}/{@code START}/{@code HELP})
 * and delivery status callbacks.
 *
 * <p>Every request MUST carry a valid {@code X-Twilio-Signature} verified in constant time against the
 * district's decrypted Twilio Auth Token; invalid, missing, or unconfigured signatures fail closed with
 * HTTP {@code 403 Forbidden} and zero database mutations.
 */
@RestController
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("Stateless HMAC-SHA1 verified Twilio inbound SMS and delivery status webhooks")
public class TwilioWebhookController {

    public static final String SIGNATURE_HEADER = "X-Twilio-Signature";

    private final TenantPoolManager pools;
    private final CommsWebhookService webhookService;

    public TwilioWebhookController(TenantPoolManager pools, CommsWebhookService webhookService) {
        this.pools = pools;
        this.webhookService = webhookService;
    }

    @PostMapping(
            path = "/webhooks/twilio/sms-inbound",
            consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE,
            produces = MediaType.APPLICATION_XML_VALUE)
    @NonStudentEndpoint("Stateless HMAC-SHA1 verified Twilio inbound STOP/START/HELP SMS webhook")
    public ResponseEntity<String> inboundSms(
            @RequestHeader(name = SIGNATURE_HEADER, required = false) String signature,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        InboundSmsOutcome outcome = webhookService.handleInboundSms(
                ds,
                tenant.slug(),
                tenant.displayName(),
                request.getRequestURI(),
                requestOrigin(request),
                request.getQueryString(),
                extractFormParams(request),
                signature);
        if (!outcome.signatureValid()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .contentType(MediaType.TEXT_PLAIN)
                    .body("Forbidden");
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_XML)
                .body(outcome.twimlXml());
    }

    @PostMapping(
            path = "/webhooks/twilio/voice",
            consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE,
            produces = MediaType.APPLICATION_XML_VALUE)
    @NonStudentEndpoint("Stateless HMAC-SHA1 verified Twilio voice call prompt and DTMF 9 opt-out webhook")
    public ResponseEntity<String> inboundVoice(
            @RequestHeader(name = SIGNATURE_HEADER, required = false) String signature,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        InboundSmsOutcome outcome = webhookService.handleInboundVoice(
                ds,
                tenant.slug(),
                tenant.displayName(),
                request.getRequestURI(),
                requestOrigin(request),
                request.getQueryString(),
                extractFormParams(request),
                signature);
        if (!outcome.signatureValid()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .contentType(MediaType.TEXT_PLAIN)
                    .body("Forbidden");
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_XML)
                .body(outcome.twimlXml());
    }

    @PostMapping(
            path = "/webhooks/twilio/status",
            consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    @NonStudentEndpoint("Stateless HMAC-SHA1 verified Twilio delivery status callback webhook")
    public ResponseEntity<Void> statusCallback(
            @RequestHeader(name = SIGNATURE_HEADER, required = false) String signature,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        StatusCallbackOutcome outcome = webhookService.handleStatusCallback(
                ds,
                tenant.slug(),
                request.getRequestURI(),
                requestOrigin(request),
                request.getQueryString(),
                extractFormParams(request),
                signature);
        if (!outcome.signatureValid()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.noContent().build();
    }

    private static Map<String, String> extractFormParams(HttpServletRequest request) {
        Map<String, String> out = new LinkedHashMap<>();
        request.getParameterMap().forEach((key, values) -> {
            if (key != null) {
                out.put(key, (values == null || values.length == 0 || values[0] == null) ? "" : values[0]);
            }
        });
        return out;
    }

    private static String requestOrigin(HttpServletRequest request) {
        String scheme = request.getScheme();
        String host = request.getServerName();
        int port = request.getServerPort();
        boolean isDefault = ("https".equalsIgnoreCase(scheme) && port == 443)
                || ("http".equalsIgnoreCase(scheme) && port == 80)
                || port <= 0;
        return isDefault ? (scheme + "://" + host) : (scheme + "://" + host + ":" + port);
    }

    private static void applySecurityHeaders(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }
}
