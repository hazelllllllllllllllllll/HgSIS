package org.hydrogen.hub.web;

import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.regex.Pattern;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.hub.ingest.CountyIngestAuthException;
import org.hydrogen.hub.ingest.CountyIngestProperties;
import org.hydrogen.hub.ingest.CountyIngestSignatureVerifier;
import org.hydrogen.hub.ingest.CountyIngestSignatureVerifier.VerificationStatus;
import org.hydrogen.hub.ingest.CountyIngestValidationException;
import org.hydrogen.hub.ingest.CountySnapshotIngestReceipt;
import org.hydrogen.hub.ingest.CountySnapshotIngestService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Authenticated HMAC-SHA256 snapshot ingestion endpoint ({@code POST /api/ingest/snapshots}),
 * active strictly under {@link HydrogenRole#HUB}.
 *
 * <p>Enforces a hard 256 KB body limit ({@code 413}), fails closed on missing/invalid/stale HMAC
 * or unknown/inactive districts ({@code 401}), rejects PII and unsuppressed small cells ({@code
 * 400}), and sets {@code Cache-Control: no-store} on every response.
 */
@RestController
@RequestMapping("/api/ingest")
@ConditionalOnHydrogenRole(HydrogenRole.HUB)
public class CountySnapshotIngestController {

    private static final Logger log = LoggerFactory.getLogger(CountySnapshotIngestController.class);
    private static final String CACHE_CONTROL_NO_STORE = "no-store";
    private static final int MAX_SLUG_LENGTH = 63;
    private static final Pattern SLUG_PATTERN = Pattern.compile("^[a-z0-9]([a-z0-9-]*[a-z0-9])?$");

    private final CountyIngestSignatureVerifier signatureVerifier;
    private final CountySnapshotIngestService ingestService;
    private final int maxBodyBytes;

    public CountySnapshotIngestController(
            CountyIngestSignatureVerifier signatureVerifier,
            CountySnapshotIngestService ingestService,
            CountyIngestProperties properties) {
        this.signatureVerifier = Objects.requireNonNull(signatureVerifier, "signatureVerifier");
        this.ingestService = Objects.requireNonNull(ingestService, "ingestService");
        this.maxBodyBytes = Objects.requireNonNull(properties, "properties").getMaxBodyBytes();
    }

    @PostMapping(path = "/snapshots", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> ingestSnapshot(
            @RequestHeader(name = CountyIngestSignatureVerifier.HEADER_TIMESTAMP, required = false)
                    String timestampHeader,
            @RequestHeader(name = CountyIngestSignatureVerifier.HEADER_SIGNATURE, required = false)
                    String signatureHeader,
            @RequestHeader(name = CountyIngestSignatureVerifier.HEADER_DISTRICT, required = false)
                    String districtHeader,
            HttpServletRequest request)
            throws IOException {

        // 1. Enforce strict body size cap before buffering (handles both Content-Length and chunked).
        long contentLength = request.getContentLengthLong();
        if (contentLength > maxBodyBytes) {
            return errorResponse(
                    HttpStatus.CONTENT_TOO_LARGE,
                    "payload_too_large",
                    "Request body exceeds maximum allowed size of " + maxBodyBytes + " bytes");
        }
        byte[] rawBody = readBoundedBody(request.getInputStream(), maxBodyBytes);
        if (rawBody == null) {
            return errorResponse(
                    HttpStatus.CONTENT_TOO_LARGE,
                    "payload_too_large",
                    "Request body exceeds maximum allowed size of " + maxBodyBytes + " bytes");
        }

        // 2. Reject missing/malformed HMAC headers immediately before parsing untrusted payload.
        if (!CountyIngestSignatureVerifier.isValidTimestampHeader(timestampHeader)
                || !CountyIngestSignatureVerifier.isValidSignatureHeader(signatureHeader)) {
            log.warn("Rejected snapshot ingest: malformed or missing HMAC headers");
            return unauthorizedResponse();
        }

        // 3. Resolve district slug from X-Hydrogen-District header (or top-level JSON string fallback)
        //    and validate format strictly BEFORE signature verification or logging untrusted input.
        String districtSlug = (districtHeader != null)
                ? trimHttpWhitespace(districtHeader)
                : ingestService.peekDistrictSlug(rawBody).orElse(null);
        if (!isValidDistrictSlug(districtSlug)) {
            log.warn("Rejected snapshot ingest: missing or malformed districtSlug");
            return unauthorizedResponse();
        }

        // 4. Verify HMAC-SHA256 signature & ±5m replay window against exact raw bytes.
        VerificationStatus verification =
                signatureVerifier.verify(districtSlug, timestampHeader, signatureHeader, rawBody);
        if (verification != VerificationStatus.VALID) {
            log.warn("Rejected snapshot ingest for district {}: {}", districtSlug, verification);
            return unauthorizedResponse();
        }

        // 5. Verify active district, reject PII / small-cell / schema violations, and upsert idempotently.
        try {
            CountySnapshotIngestReceipt receipt = ingestService.ingest(districtSlug, rawBody);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL_NO_STORE)
                    .header("X-Content-Type-Options", "nosniff")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(receipt);
        } catch (CountyIngestAuthException e) {
            log.warn("Rejected snapshot ingest for district {}: {}", districtSlug, e.reason());
            return unauthorizedResponse();
        } catch (CountyIngestValidationException e) {
            log.warn("Rejected snapshot payload for district {}: {} - {}", districtSlug, e.code(), e.getMessage());
            return errorResponse(HttpStatus.BAD_REQUEST, e.code(), e.getMessage());
        }
    }

    private static boolean isValidDistrictSlug(String districtSlug) {
        return districtSlug != null
                && !districtSlug.isEmpty()
                && districtSlug.length() <= MAX_SLUG_LENGTH
                && SLUG_PATTERN.matcher(districtSlug).matches();
    }

    private static String trimHttpWhitespace(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && (value.charAt(start) == ' ' || value.charAt(start) == '\t')) {
            start++;
        }
        while (end > start && (value.charAt(end - 1) == ' ' || value.charAt(end - 1) == '\t')) {
            end--;
        }
        return value.substring(start, end);
    }

    private static byte[] readBoundedBody(InputStream inputStream, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = inputStream.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                return null;
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static ResponseEntity<IngestErrorBody> unauthorizedResponse() {
        return errorResponse(
                HttpStatus.UNAUTHORIZED,
                "unauthorized",
                "Invalid, stale, or missing snapshot ingest authentication");
    }

    private static ResponseEntity<IngestErrorBody> errorResponse(HttpStatus status, String error, String message) {
        return ResponseEntity.status(status)
                .header(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL_NO_STORE)
                .header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.APPLICATION_JSON)
                .body(new IngestErrorBody(error, message));
    }

    public record IngestErrorBody(String error, String message) {}
}
