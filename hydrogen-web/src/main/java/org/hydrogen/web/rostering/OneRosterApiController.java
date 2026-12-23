package org.hydrogen.web.rostering;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.rostering.OneRosterExportService;
import org.hydrogen.domain.rostering.OneRosterGradebookService;
import org.hydrogen.domain.rostering.OneRosterGradebookService.ForbiddenScopeException;
import org.hydrogen.domain.rostering.OneRosterGradebookService.ResourceNotFoundException;
import org.hydrogen.domain.rostering.OneRosterOAuthService;
import org.hydrogen.domain.rostering.OneRosterOAuthService.OAuthTokenException;
import org.hydrogen.domain.rostering.RosteringModels.IssuedTokenResult;
import org.hydrogen.domain.rostering.RosteringModels.OneRosterCollectionPage;
import org.hydrogen.domain.rostering.RosteringModels.OneRosterGradebookWriteResult;
import org.hydrogen.domain.rostering.RosteringModels.OneRosterLineItemInput;
import org.hydrogen.domain.rostering.RosteringModels.OneRosterResultInput;
import org.hydrogen.domain.rostering.RosteringModels.OneRosterVersion;
import org.hydrogen.domain.rostering.RosteringModels.VerifiedRosteringToken;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Outbound IMS OneRoster 1.1 and 1.2 REST API + Writable Gradebook controller ({@code /ims/oneroster/**}).
 *
 * <ul>
 *   <li>{@code POST /ims/oneroster/oauth/token} — OAuth 2.0 {@code client_credentials} Bearer token exchange;</li>
 *   <li>{@code GET /ims/oneroster/{v1p1|v1p2}/{collection}} and {@code /{sourcedId}} — scope-gated
 *       OneRoster 1.1 &amp; 1.2 reads with {@code X-Total-Count} pagination headers;</li>
 *   <li>{@code PUT /ims/oneroster/{v1p1|v1p2}/lineItems/{sourcedId}} and {@code /results/{sourcedId}} —
 *       writable gradebook endpoints guarded by {@code gradebook.createput}, school scope, and open
 *       grading period locks.</li>
 * </ul>
 */
@RestController
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping(path = "/ims/oneroster", produces = MediaType.APPLICATION_JSON_VALUE)
public class OneRosterApiController {

    public static final String HEADER_TOTAL_COUNT = "X-Total-Count";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final TenantPoolManager pools;
    private final OneRosterOAuthService oauthService;
    private final OneRosterExportService exportService;
    private final OneRosterGradebookService gradebookService;

    public OneRosterApiController(
            TenantPoolManager pools,
            OneRosterOAuthService oauthService,
            OneRosterExportService exportService,
            OneRosterGradebookService gradebookService) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.oauthService = Objects.requireNonNull(oauthService, "oauthService");
        this.exportService = Objects.requireNonNull(exportService, "exportService");
        this.gradebookService = Objects.requireNonNull(gradebookService, "gradebookService");
    }

    // ---- OAuth 2.0 Client Credentials Token Exchange ----------------------------------------------------

    @PostMapping(path = "/oauth/token", produces = MediaType.APPLICATION_JSON_VALUE)
    @NonStudentEndpoint(reason = "OneRoster OAuth2 client_credentials token exchange; returns no student PII")
    public ResponseEntity<Map<String, Object>> issueToken(
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader,
            @RequestParam(name = "grant_type", required = false) String grantType,
            @RequestParam(name = "client_id", required = false) String formClientId,
            @RequestParam(name = "client_secret", required = false) String formClientSecret,
            @RequestParam(name = "scope", required = false) String scope,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        response.setHeader("Pragma", "no-cache");

        if (grantType == null || !"client_credentials".equals(grantType.trim())) {
            return oauthError(HttpStatus.BAD_REQUEST, "unsupported_grant_type",
                    "Only grant_type=client_credentials is supported.");
        }

        String clientId = formClientId;
        String clientSecret = formClientSecret;
        if (authorizationHeader != null && authorizationHeader.trim().toLowerCase(Locale.ROOT).startsWith("basic ")) {
            String[] parsed = decodeBasicAuth(authorizationHeader.trim().substring(6).trim());
            if (parsed == null) {
                return oauthError(HttpStatus.UNAUTHORIZED, "invalid_client", "Malformed HTTP Basic authorization header.");
            }
            if (clientId == null || clientId.isBlank()) {
                clientId = parsed[0];
            }
            if (clientSecret == null || clientSecret.isBlank()) {
                clientSecret = parsed[1];
            }
        }

        TenantDescriptor tenant = TenantContext.requireCurrent();
        try {
            IssuedTokenResult issued = oauthService.issueToken(ds(tenant), clientId, clientSecret, scope);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("access_token", issued.accessToken());
            body.put("token_type", issued.tokenType());
            body.put("expires_in", issued.expiresInSeconds());
            body.put("scope", issued.scope());
            return ResponseEntity.ok(body);
        } catch (OAuthTokenException ex) {
            HttpStatus status = HttpStatus.resolve(ex.httpStatus());
            return oauthError(status != null ? status : HttpStatus.UNAUTHORIZED, ex.errorCode(), ex.getMessage());
        }
    }

    // ---- Non-Student Structural Catalog Endpoints (orgs, academicSessions, courses) ---------------------

    @GetMapping("/{version:v1p1|v1p2}/{collection:orgs|academicSessions|courses}")
    @NonStudentEndpoint(reason = "OneRoster org, academicSession, and course catalog; returns no student PII")
    public ResponseEntity<Map<String, Object>> listCatalogCollection(
            @PathVariable("version") String versionSegment,
            @PathVariable("collection") String collection,
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestParam(name = "offset", required = false) Integer offset,
            @RequestParam(name = "status", required = false) String status,
            HttpServletRequest request,
            HttpServletResponse response) {
        return handleCollectionGet(
                versionSegment, collection, OneRosterOAuthService.SCOPE_ROSTER_READ,
                limit, offset, status, request, response);
    }

    @GetMapping("/{version:v1p1|v1p2}/{collection:orgs|academicSessions|courses}/{sourcedId}")
    @NonStudentEndpoint(reason = "OneRoster org, academicSession, or course record; returns no student PII")
    public ResponseEntity<Map<String, Object>> getCatalogRecord(
            @PathVariable("version") String versionSegment,
            @PathVariable("collection") String collection,
            @PathVariable("sourcedId") String sourcedId,
            HttpServletRequest request,
            HttpServletResponse response) {
        return handleSingleGet(
                versionSegment, collection, sourcedId, OneRosterOAuthService.SCOPE_ROSTER_READ,
                request, response);
    }

    // ---- Audited Student Roster Endpoints (classes, users, enrollments) ---------------------------------

    @GetMapping("/{version:v1p1|v1p2}/{collection:classes|users|enrollments}")
    @AuditsStudentAccess(action = "oneroster_roster_read")
    public ResponseEntity<Map<String, Object>> listRosterCollection(
            @PathVariable("version") String versionSegment,
            @PathVariable("collection") String collection,
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestParam(name = "offset", required = false) Integer offset,
            @RequestParam(name = "status", required = false) String status,
            HttpServletRequest request,
            HttpServletResponse response) {
        return handleCollectionGet(
                versionSegment, collection, OneRosterOAuthService.SCOPE_ROSTER_READ,
                limit, offset, status, request, response);
    }

    @GetMapping("/{version:v1p1|v1p2}/{collection:classes|users|enrollments}/{sourcedId}")
    @AuditsStudentAccess(action = "oneroster_roster_read")
    public ResponseEntity<Map<String, Object>> getRosterRecord(
            @PathVariable("version") String versionSegment,
            @PathVariable("collection") String collection,
            @PathVariable("sourcedId") String sourcedId,
            HttpServletRequest request,
            HttpServletResponse response) {
        return handleSingleGet(
                versionSegment, collection, sourcedId, OneRosterOAuthService.SCOPE_ROSTER_READ,
                request, response);
    }

    // ---- Audited Demographics Endpoints -----------------------------------------------------------------

    @GetMapping("/{version:v1p1|v1p2}/demographics")
    @AuditsStudentAccess(action = "oneroster_demographics_read")
    public ResponseEntity<Map<String, Object>> listDemographics(
            @PathVariable("version") String versionSegment,
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestParam(name = "offset", required = false) Integer offset,
            @RequestParam(name = "status", required = false) String status,
            HttpServletRequest request,
            HttpServletResponse response) {
        return handleCollectionGet(
                versionSegment, "demographics", OneRosterOAuthService.SCOPE_DEMOGRAPHICS_READ,
                limit, offset, status, request, response);
    }

    @GetMapping("/{version:v1p1|v1p2}/demographics/{sourcedId}")
    @AuditsStudentAccess(action = "oneroster_demographics_read")
    public ResponseEntity<Map<String, Object>> getDemographicsRecord(
            @PathVariable("version") String versionSegment,
            @PathVariable("sourcedId") String sourcedId,
            HttpServletRequest request,
            HttpServletResponse response) {
        return handleSingleGet(
                versionSegment, "demographics", sourcedId, OneRosterOAuthService.SCOPE_DEMOGRAPHICS_READ,
                request, response);
    }

    // ---- Audited Gradebook Read Endpoints (categories, lineItems, results) ------------------------------

    @GetMapping("/{version:v1p1|v1p2}/{collection:categories|lineItems|results}")
    @AuditsStudentAccess(action = "oneroster_gradebook_read")
    public ResponseEntity<Map<String, Object>> listGradebookCollection(
            @PathVariable("version") String versionSegment,
            @PathVariable("collection") String collection,
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestParam(name = "offset", required = false) Integer offset,
            @RequestParam(name = "status", required = false) String status,
            HttpServletRequest request,
            HttpServletResponse response) {
        return handleCollectionGet(
                versionSegment, collection, OneRosterOAuthService.SCOPE_GRADEBOOK_READ,
                limit, offset, status, request, response);
    }

    @GetMapping("/{version:v1p1|v1p2}/{collection:categories|lineItems|results}/{sourcedId}")
    @AuditsStudentAccess(action = "oneroster_gradebook_read")
    public ResponseEntity<Map<String, Object>> getGradebookRecord(
            @PathVariable("version") String versionSegment,
            @PathVariable("collection") String collection,
            @PathVariable("sourcedId") String sourcedId,
            HttpServletRequest request,
            HttpServletResponse response) {
        return handleSingleGet(
                versionSegment, collection, sourcedId, OneRosterOAuthService.SCOPE_GRADEBOOK_READ,
                request, response);
    }

    // ---- Audited Writable Gradebook Endpoints (PUT lineItems & results) ---------------------------------

    @PutMapping(path = "/{version:v1p1|v1p2}/lineItems/{sourcedId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "oneroster_gradebook_write")
    public ResponseEntity<Map<String, Object>> putLineItem(
            @PathVariable("version") String versionSegment,
            @PathVariable("sourcedId") String sourcedId,
            @RequestBody(required = false) String rawBody,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        OneRosterVersion version = OneRosterVersion.fromPathSegment(versionSegment);
        AuthOutcome auth = authorize(request, version, OneRosterOAuthService.SCOPE_GRADEBOOK_CREATEPUT);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            OneRosterLineItemInput input = parseLineItemInput(sourcedId, rawBody);
            OneRosterGradebookWriteResult result = gradebookService.putLineItem(
                    ds(TenantContext.requireCurrent()), auth.token(), version, sourcedId, input);
            HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
            return ResponseEntity.status(status).body(result.payload());
        } catch (ForbiddenScopeException ex) {
            return imsError(HttpStatus.FORBIDDEN, "forbidden", ex.getMessage());
        } catch (ResourceNotFoundException ex) {
            return imsError(HttpStatus.NOT_FOUND, "unknownobject", ex.getMessage());
        } catch (IllegalStateException ex) {
            return imsError(HttpStatus.UNPROCESSABLE_ENTITY, "invaliddata", ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return imsError(HttpStatus.BAD_REQUEST, "invaliddata", ex.getMessage());
        }
    }

    @PutMapping(path = "/{version:v1p1|v1p2}/results/{sourcedId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "oneroster_gradebook_write")
    public ResponseEntity<Map<String, Object>> putResult(
            @PathVariable("version") String versionSegment,
            @PathVariable("sourcedId") String sourcedId,
            @RequestBody(required = false) String rawBody,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        OneRosterVersion version = OneRosterVersion.fromPathSegment(versionSegment);
        AuthOutcome auth = authorize(request, version, OneRosterOAuthService.SCOPE_GRADEBOOK_CREATEPUT);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            OneRosterResultInput input = parseResultInput(sourcedId, rawBody);
            OneRosterGradebookWriteResult result = gradebookService.putResult(
                    ds(TenantContext.requireCurrent()), auth.token(), version, sourcedId, input);
            HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
            return ResponseEntity.status(status).body(result.payload());
        } catch (ForbiddenScopeException ex) {
            return imsError(HttpStatus.FORBIDDEN, "forbidden", ex.getMessage());
        } catch (ResourceNotFoundException ex) {
            return imsError(HttpStatus.NOT_FOUND, "unknownobject", ex.getMessage());
        } catch (IllegalStateException ex) {
            return imsError(HttpStatus.UNPROCESSABLE_ENTITY, "invaliddata", ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return imsError(HttpStatus.BAD_REQUEST, "invaliddata", ex.getMessage());
        }
    }

    // ---- Shared Request Handlers & Parsers --------------------------------------------------------------

    private ResponseEntity<Map<String, Object>> handleCollectionGet(
            String versionSegment,
            String collection,
            String requiredScope,
            Integer limit,
            Integer offset,
            String status,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        OneRosterVersion version = OneRosterVersion.fromPathSegment(versionSegment);
        AuthOutcome auth = authorize(request, version, requiredScope);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            OneRosterCollectionPage page = exportService.listCollection(
                    ds(TenantContext.requireCurrent()),
                    version,
                    collection,
                    limit,
                    offset,
                    status,
                    auth.token().schoolScopeIds());
            response.setHeader(HEADER_TOTAL_COUNT, String.valueOf(page.totalCount()));
            return ResponseEntity.ok(Map.of(page.rootKey(), page.items()));
        } catch (IllegalArgumentException ex) {
            return imsError(HttpStatus.BAD_REQUEST, "invaliddata", ex.getMessage());
        }
    }

    private ResponseEntity<Map<String, Object>> handleSingleGet(
            String versionSegment,
            String collection,
            String sourcedId,
            String requiredScope,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        OneRosterVersion version = OneRosterVersion.fromPathSegment(versionSegment);
        AuthOutcome auth = authorize(request, version, requiredScope);
        if (auth.failure() != null) {
            return auth.failure();
        }
        Optional<Map<String, Object>> found = exportService.findBySourcedId(
                ds(TenantContext.requireCurrent()),
                version,
                collection,
                sourcedId,
                auth.token().schoolScopeIds());
        if (found.isEmpty()) {
            return imsError(HttpStatus.NOT_FOUND, "unknownobject",
                    "Record not found in " + collection + ": " + sourcedId);
        }
        return ResponseEntity.ok(Map.of(OneRosterExportService.singularKeyFor(collection), found.get()));
    }

    private record AuthOutcome(VerifiedRosteringToken token, ResponseEntity<Map<String, Object>> failure) {}

    private static AuthOutcome authorize(
            HttpServletRequest request, OneRosterVersion version, String requiredScope) {
        Optional<VerifiedRosteringToken> tokenOpt = OneRosterSecurityConfig.verifiedToken(request);
        if (tokenOpt.isEmpty()) {
            return new AuthOutcome(null,
                    imsError(HttpStatus.UNAUTHORIZED, "unauthorized", "Valid Bearer access token required."));
        }
        VerifiedRosteringToken token = tokenOpt.get();
        if (!token.allowsVersion(version)) {
            return new AuthOutcome(null,
                    imsError(HttpStatus.FORBIDDEN, "forbidden",
                            "Client is not enabled for OneRoster " + version.versionNumber() + "."));
        }
        if (!token.hasScope(requiredScope)) {
            return new AuthOutcome(null,
                    imsError(HttpStatus.FORBIDDEN, "forbidden",
                            "Bearer token lacks required scope: " + requiredScope));
        }
        return new AuthOutcome(token, null);
    }

    private static OneRosterLineItemInput parseLineItemInput(String pathSourcedId, String rawBody) {
        JsonNode root = parseJsonObject(rawBody);
        JsonNode node = root.has("lineItem") && root.get("lineItem").isObject() ? root.get("lineItem") : root;

        String title = textField(node, "title");
        String description = textField(node, "description");
        String classSourcedId = refField(node, "class", "classSourcedId");
        String categorySourcedId = refField(node, "category", "categorySourcedId");
        String gradingPeriodSourcedId = refField(node, "gradingPeriod", "gradingPeriodSourcedId");
        LocalDate assignDate = parseLocalDate(textField(node, "assignDate"), "assignDate");
        LocalDate dueDate = parseLocalDate(textField(node, "dueDate"), "dueDate");
        BigDecimal minVal = parseDecimal(node.get("resultValueMin"), "resultValueMin");
        BigDecimal maxVal = parseDecimal(node.get("resultValueMax"), "resultValueMax");

        return new OneRosterLineItemInput(
                pathSourcedId, title, description, classSourcedId, categorySourcedId,
                assignDate, dueDate, minVal, maxVal, gradingPeriodSourcedId);
    }

    private static OneRosterResultInput parseResultInput(String pathSourcedId, String rawBody) {
        JsonNode root = parseJsonObject(rawBody);
        JsonNode node = root.has("result") && root.get("result").isObject() ? root.get("result") : root;

        String lineItemSourcedId = refField(node, "lineItem", "lineItemSourcedId");
        String studentSourcedId = refField(node, "student", "studentSourcedId");
        String scoreStatus = textField(node, "scoreStatus");
        BigDecimal score = parseDecimal(node.get("score"), "score");
        String comment = textField(node, "comment");
        Instant scoreDate = parseInstantOrDate(textField(node, "scoreDate"));

        return new OneRosterResultInput(
                pathSourcedId, lineItemSourcedId, studentSourcedId, scoreStatus, score, comment, scoreDate);
    }

    private static JsonNode parseJsonObject(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw new IllegalArgumentException("JSON request body is required.");
        }
        try {
            JsonNode root = JSON.readTree(rawBody);
            if (root == null || !root.isObject()) {
                throw new IllegalArgumentException("Request body must be a JSON object.");
            }
            return root;
        } catch (RuntimeException ex) {
            if (ex instanceof IllegalArgumentException iae) {
                throw iae;
            }
            throw new IllegalArgumentException("Malformed JSON request body.");
        }
    }

    private static String textField(JsonNode node, String key) {
        JsonNode child = node.get(key);
        if (child == null || child.isNull()) {
            return null;
        }
        return child.asString();
    }

    private static String refField(JsonNode node, String objectKey, String flatKey) {
        JsonNode obj = node.get(objectKey);
        if (obj != null && obj.isObject()) {
            String sid = textField(obj, "sourcedId");
            if (sid != null && !sid.isBlank()) {
                return sid;
            }
        }
        return textField(node, flatKey);
    }

    private static BigDecimal parseDecimal(JsonNode node, String fieldName) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.decimalValue();
        }
        String raw = node.asString();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid numeric value for " + fieldName + ": " + raw);
        }
    }

    private static LocalDate parseLocalDate(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String clean = raw.trim();
        if (clean.length() >= 10) {
            clean = clean.substring(0, 10);
        }
        try {
            return LocalDate.parse(clean);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Invalid ISO date for " + fieldName + ": " + raw);
        }
    }

    private static Instant parseInstantOrDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String clean = raw.trim();
        try {
            return Instant.parse(clean);
        } catch (DateTimeParseException ignored) {
            try {
                return LocalDate.parse(clean.length() >= 10 ? clean.substring(0, 10) : clean)
                        .atStartOfDay()
                        .toInstant(java.time.ZoneOffset.UTC);
            } catch (DateTimeParseException ex) {
                throw new IllegalArgumentException("Invalid scoreDate: " + raw);
            }
        }
    }

    private static String[] decodeBasicAuth(String encoded) {
        try {
            String decoded = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
            int colon = decoded.indexOf(':');
            if (colon <= 0) {
                return null;
            }
            return new String[] {decoded.substring(0, colon), decoded.substring(colon + 1)};
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private DataSource ds(TenantDescriptor tenant) {
        return pools.primaryFor(tenant);
    }

    private static void applySecurityHeaders(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader(OneRosterSecurityConfig.HEADER_FERPA_REDISCLOSURE_PROHIBITED, "true");
    }

    private static ResponseEntity<Map<String, Object>> oauthError(
            HttpStatus status, String error, String description) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        body.put("error_description", description);
        return ResponseEntity.status(status).body(body);
    }

    private static ResponseEntity<Map<String, Object>> imsError(
            HttpStatus status, String codeMinor, String description) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("imsx_codeMajor", "failure");
        item.put("imsx_severity", "error");
        item.put("imsx_codeMinor", codeMinor);
        item.put("imsx_description", description);
        return ResponseEntity.status(status).body(Map.of("imsx_statusInfoSet", List.of(item)));
    }
}
