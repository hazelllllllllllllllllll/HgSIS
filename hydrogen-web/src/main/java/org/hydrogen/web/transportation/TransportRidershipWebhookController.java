package org.hydrogen.web.transportation;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.transportation.TransportSftpSyncService;
import org.hydrogen.domain.transportation.TransportationModels.IngestRidershipScanRequest;
import org.hydrogen.domain.transportation.TransportationModels.RidershipScanRecord;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Stateless HMAC-SHA256 signed RFID / telematics ridership scan webhook endpoint
 * ({@code POST /webhooks/transport/scans/{profileKey}}).
 *
 * <p>Reads raw request bytes (capped at 64 KB), verifies {@code X-Hydrogen-Signature} in constant time
 * against the contractor profile's encrypted webhook secret, and records deduplicated boarding/exiting
 * events via {@link TransportSftpSyncService}.
 */
@RestController
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "transport_ridership_scan_webhook")
public class TransportRidershipWebhookController {

    public static final String SIGNATURE_HEADER = "X-Hydrogen-Signature";
    public static final String TIMESTAMP_HEADER = "X-Hydrogen-Timestamp";
    public static final int MAX_BODY_BYTES = 64 * 1024;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final TenantPoolManager pools;
    private final TransportSftpSyncService sftpService;

    public TransportRidershipWebhookController(
            TenantPoolManager pools,
            TransportSftpSyncService sftpService) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.sftpService = Objects.requireNonNull(sftpService, "sftpService");
    }

    @PostMapping(
            path = "/webhooks/transport/scans/{profileKey}",
            produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "transport_ridership_scan_webhook")
    public ResponseEntity<Map<String, Object>> ingestRidershipScan(
            @PathVariable("profileKey") String profileKey,
            @RequestHeader(name = SIGNATURE_HEADER, required = false) String signatureHeader,
            @RequestHeader(name = TIMESTAMP_HEADER, required = false) String timestampHeader,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        byte[] rawBody;
        try {
            rawBody = readBoundedBody(request.getInputStream());
        } catch (BodyTooLargeException e) {
            return jsonResponse(413, Map.of("error", "Payload exceeds 64 KB limit."));
        } catch (IOException e) {
            return jsonResponse(HttpStatus.BAD_REQUEST.value(), Map.of("error", "Could not read request body."));
        }

        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        boolean validSig;
        try {
            validSig = signatureHeader != null
                    && !signatureHeader.isBlank()
                    && timestampHeader != null
                    && !timestampHeader.isBlank()
                    && sftpService.verifyWebhookSignature(ds, profileKey, timestampHeader, rawBody, signatureHeader);
        } catch (SecurityException e) {
            validSig = false;
        }
        if (!validSig) {
            return jsonResponse(
                    HttpStatus.UNAUTHORIZED.value(),
                    Map.of("error", "Invalid, expired, or missing webhook timestamp or signature."));
        }

        IngestRidershipScanRequest scanRequest;
        try {
            scanRequest = parsePayload(rawBody);
        } catch (IllegalArgumentException e) {
            return jsonResponse(HttpStatus.BAD_REQUEST.value(), Map.of("error", e.getMessage()));
        }

        try {
            Optional<RidershipScanRecord> recorded = sftpService.ingestRidershipScan(ds, profileKey, scanRequest);
            if (recorded.isEmpty()) {
                return jsonResponse(HttpStatus.NOT_FOUND.value(),
                        Map.of("status", "unmatched", "error", "No active student matched the supplied identifier."));
            }
            RidershipScanRecord rec = recorded.get();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "recorded");
            body.put("scanId", rec.id());
            body.put("studentId", rec.studentId());
            if (rec.eventType() != null) {
                body.put("eventType", rec.eventType());
            }
            if (rec.scannedAt() != null) {
                body.put("scannedAt", rec.scannedAt().toString());
            }
            return jsonResponse(HttpStatus.OK.value(), body);
        } catch (SecurityException e) {
            return jsonResponse(HttpStatus.UNAUTHORIZED.value(), Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return jsonResponse(HttpStatus.BAD_REQUEST.value(), Map.of("error", e.getMessage()));
        }
    }

    private static IngestRidershipScanRequest parsePayload(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            throw new IllegalArgumentException("Request body is empty.");
        }
        JsonNode root;
        try {
            root = JSON.readTree(rawBody);
        } catch (Exception e) {
            throw new IllegalArgumentException("Request body must be valid JSON.");
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Request body must be a JSON object.");
        }
        String externalEventId = textOrNull(root, "externalEventId");
        if (externalEventId == null) {
            throw new IllegalArgumentException("externalEventId is required.");
        }
        return new IngestRidershipScanRequest(
                textOrNull(root, "studentLocalId"),
                textOrNull(root, "studentStateId"),
                textOrNull(root, "eventType"),
                textOrNull(root, "legType"),
                textOrNull(root, "busNumber"),
                textOrNull(root, "routeCode"),
                textOrNull(root, "stopDescription"),
                textOrNull(root, "sourceVendor"),
                externalEventId,
                parseOptionalInstant(root.get("scannedAt")));
    }

    private static String textOrNull(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isString() && !node.isNumber()) {
            throw new IllegalArgumentException(field + " must be a string.");
        }
        String value = node.asString();
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static Instant parseOptionalInstant(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isIntegralNumber() && node.canConvertToLong()) {
            long raw = node.longValue();
            return Math.abs(raw) >= 100_000_000_000L ? Instant.ofEpochMilli(raw) : Instant.ofEpochSecond(raw);
        }
        if (!node.isString()) {
            throw new IllegalArgumentException("scannedAt must be an ISO-8601 timestamp.");
        }
        String raw = node.asString();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            return Instant.parse(trimmed);
        } catch (DateTimeParseException ignored) {
            try {
                return OffsetDateTime.parse(trimmed).toInstant();
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("scannedAt must be an ISO-8601 timestamp.");
            }
        }
    }

    private static byte[] readBoundedBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(4096, MAX_BODY_BYTES));
        byte[] buf = new byte[4096];
        int total = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
            total += read;
            if (total > MAX_BODY_BYTES) {
                throw new BodyTooLargeException();
            }
            out.write(buf, 0, read);
        }
        return out.toByteArray();
    }

    private static ResponseEntity<Map<String, Object>> jsonResponse(int statusCode, Map<String, Object> body) {
        return ResponseEntity.status(statusCode)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static void applySecurityHeaders(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static final class BodyTooLargeException extends IOException {
        private static final long serialVersionUID = 1L;
    }
}
