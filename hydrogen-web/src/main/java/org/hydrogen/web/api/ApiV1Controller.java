package org.hydrogen.web.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.api.ApiV1QueryService;
import org.hydrogen.domain.api.ApiV1QueryService.EnrollmentApiDto;
import org.hydrogen.domain.api.ApiV1QueryService.Page;
import org.hydrogen.domain.api.ApiV1QueryService.SectionApiDto;
import org.hydrogen.domain.api.ApiV1QueryService.StudentApiDto;
import org.hydrogen.domain.api.OAuthPkceService;
import org.hydrogen.domain.api.OAuthPkceService.VerifiedAccessToken;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Scope-gated, read-only REST API ({@code /api/v1/**}) authenticated strictly by OAuth2 PKCE Bearer tokens.
 *
 * <ul>
 *   <li>Every list takes {@code limit} (default 50, max 200) and an {@code afterId} keyset cursor and returns
 *       {@code page.nextAfterId} while more rows remain.</li>
 *   <li>{@code GET /api/v1/students} — requires {@code students:read} ({@link AuditsStudentAccess})</li>
 *   <li>{@code GET /api/v1/students/{id}} — requires {@code students:read} ({@link AuditsStudentAccess})</li>
 *   <li>{@code GET /api/v1/sections} — requires {@code sections:read} ({@link AuditsStudentAccess}; the section
 *       list derives from student schedules for guardian and student tokens)</li>
 *   <li>{@code GET /api/v1/enrollments} — requires {@code enrollments:read} ({@link AuditsStudentAccess})</li>
 * </ul>
 */
@RestController
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping(path = "/api/v1", produces = MediaType.APPLICATION_JSON_VALUE)
public class ApiV1Controller {

    public static final String HEADER_FERPA_REDISCLOSURE_PROHIBITED = "X-FERPA-Redisclosure-Prohibited";

    private final TenantPoolManager pools;
    private final ApiV1QueryService queryService;

    public ApiV1Controller(TenantPoolManager pools, ApiV1QueryService queryService) {
        this.pools = pools;
        this.queryService = queryService;
    }

    @GetMapping("/students")
    @AuditsStudentAccess(action = "api_v1_students_list")
    public ResponseEntity<Map<String, Object>> listStudents(
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestParam(name = "afterId", required = false) Long afterId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_STUDENTS_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            Page<StudentApiDto> page = queryService.listStudents(ds(tenant), auth.token().userId(), limit, afterId);
            return ResponseEntity.ok(pageBody(page));
        } catch (IllegalArgumentException badPaging) {
            return badPaging(badPaging);
        }
    }

    @GetMapping("/students/{id}")
    @AuditsStudentAccess(action = "api_v1_student_show")
    public ResponseEntity<Map<String, Object>> showStudent(
            @PathVariable("id") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_STUDENTS_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        Optional<StudentApiDto> found = queryService.findStudent(ds(tenant), auth.token().userId(), studentId);
        if (found.isEmpty()) {
            return errorResponse(HttpStatus.NOT_FOUND, null, "not_found", "Student not found in authorized scope.");
        }
        return ResponseEntity.ok(Map.of("data", found.get()));
    }

    @GetMapping("/sections")
    @AuditsStudentAccess(action = "api_v1_sections_list")
    public ResponseEntity<Map<String, Object>> listSections(
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestParam(name = "afterId", required = false) Long afterId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_SECTIONS_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            Page<SectionApiDto> page = queryService.listSections(ds(tenant), auth.token().userId(), limit, afterId);
            return ResponseEntity.ok(pageBody(page));
        } catch (IllegalArgumentException badPaging) {
            return badPaging(badPaging);
        }
    }

    @GetMapping("/enrollments")
    @AuditsStudentAccess(action = "api_v1_enrollments_list")
    public ResponseEntity<Map<String, Object>> listEnrollments(
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestParam(name = "afterId", required = false) Long afterId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_ENROLLMENTS_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            Page<EnrollmentApiDto> page =
                    queryService.listEnrollments(ds(tenant), auth.token().userId(), limit, afterId);
            return ResponseEntity.ok(pageBody(page));
        } catch (IllegalArgumentException badPaging) {
            return badPaging(badPaging);
        }
    }

    private static Map<String, Object> pageBody(Page<?> page) {
        Map<String, Object> paging = new LinkedHashMap<>();
        paging.put("limit", page.limit());
        paging.put("nextAfterId", page.nextAfterId());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", page.data());
        body.put("page", paging);
        return body;
    }

    private static ResponseEntity<Map<String, Object>> badPaging(IllegalArgumentException ex) {
        return errorResponse(HttpStatus.BAD_REQUEST, null, "invalid_request", ex.getMessage());
    }

    private record EitherAuth(VerifiedAccessToken token, ResponseEntity<Map<String, Object>> failure) {}

    private static EitherAuth authorize(
            HttpServletRequest request,
            TenantDescriptor tenant,
            String requiredScope) {
        Optional<VerifiedAccessToken> tokenOpt = ApiSecurityConfig.verifiedToken(request)
                .filter(tok -> tok.districtSlug().equals(tenant.slug()));
        if (tokenOpt.isEmpty()) {
            return new EitherAuth(null, errorResponse(
                    HttpStatus.UNAUTHORIZED,
                    "Bearer realm=\"hydrogen-api\", error=\"invalid_token\"",
                    "unauthorized",
                    "Valid Bearer access token required."));
        }
        VerifiedAccessToken token = tokenOpt.get();
        if (!token.hasScope(requiredScope)) {
            return new EitherAuth(null, errorResponse(
                    HttpStatus.FORBIDDEN,
                    "Bearer realm=\"hydrogen-api\", error=\"insufficient_scope\", scope=\"" + requiredScope + "\"",
                    "insufficient_scope",
                    "Token lacks required scope: " + requiredScope));
        }
        return new EitherAuth(token, null);
    }

    private static ResponseEntity<Map<String, Object>> errorResponse(
            HttpStatus status,
            String wwwAuthenticate,
            String code,
            String message) {
        Map<String, Object> errorObj = new LinkedHashMap<>();
        errorObj.put("code", code);
        errorObj.put("message", message);
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status);
        if (wwwAuthenticate != null) {
            builder.header(HttpHeaders.WWW_AUTHENTICATE, wwwAuthenticate);
        }
        return builder.body(Map.of("error", errorObj));
    }

    private DataSource ds(TenantDescriptor tenant) {
        return pools.primaryFor(tenant);
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, HttpHeaders.AUTHORIZATION);
        response.setHeader(HEADER_FERPA_REDISCLOSURE_PROHIBITED, "true");
    }
}
