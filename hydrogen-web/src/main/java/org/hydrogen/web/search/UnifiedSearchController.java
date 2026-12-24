package org.hydrogen.web.search;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.ScreenMatch;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.search.StudentPhotoService;
import org.hydrogen.domain.search.UnifiedSearchModels;
import org.hydrogen.domain.search.UnifiedSearchService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.students.QuickJumpController;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.ShellNavigation;
import org.hydrogen.web.ui.shell.UiShellContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.View;

/**
 * Unified search suggestions ({@code GET /search/suggest}) and student portrait endpoints
 * ({@code GET /students/{studentId}/photo}, {@code POST /students/{studentId}/photo}, and
 * {@code POST /students/{studentId}/photo/delete}).
 *
 * <p>Every endpoint requires an authenticated user, enforces school/role student scope, records a FERPA
 * {@code access_log_entries} row, and emits {@code Cache-Control: private, no-store}, {@code Vary: Cookie},
 * and {@code X-Content-Type-Options: nosniff}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "unified_search")
public class UnifiedSearchController {

    private static final int MAX_QUERY_LENGTH = 120;
    private static final int MIN_LIMIT = 1;
    private static final int MAX_LIMIT = 50;
    private static final String PHOTO_CSP = "default-src 'none'; sandbox";
    private static final Set<String> ALLOWED_PHOTO_TYPES = Set.of("image/jpeg", "image/png", "image/webp");
    private static final Set<String> FLASH_QUERY_KEYS = Set.of("notice", "error");

    private final TenantPoolManager pools;
    private final StudentScopeService studentScope;
    private final UnifiedSearchService searchService;
    private final StudentPhotoService photoService;
    private final ShellNavigation shellNavigation;

    @Autowired
    public UnifiedSearchController(
            TenantPoolManager pools,
            StudentScopeService studentScope,
            UnifiedSearchService searchService,
            StudentPhotoService photoService,
            ObjectProvider<ShellNavigation> shellNavigationProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
        this.searchService = Objects.requireNonNull(searchService, "searchService");
        this.photoService = Objects.requireNonNull(photoService, "photoService");
        this.shellNavigation = shellNavigationProvider != null ? shellNavigationProvider.getIfAvailable() : null;
    }

    @GetMapping(value = "/search/suggest", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "unified_search")
    public ResponseEntity<UnifiedSearchModels.UnifiedSearchResponse> suggest(
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(name = "scope", defaultValue = "all") String scope,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "limit", defaultValue = "10") int limit,
            HttpServletRequest request,
            HttpServletResponse response) {
        applyNoStoreHeaders(response);
        long actor = requireActor(request);
        DataSource ds = ds();
        boolean privacyBlurred = PrivacyBlurFilter.isBlurred(request);

        String trimmed = q == null ? "" : q.trim();
        if (trimmed.length() > MAX_QUERY_LENGTH) {
            trimmed = trimmed.substring(0, MAX_QUERY_LENGTH);
        }
        String normalizedScope = "students".equalsIgnoreCase(scope == null ? "" : scope.trim()) ? "students" : "all";
        Long validSchoolId = (schoolId != null && schoolId > 0L) ? schoolId : null;
        int clampedLimit = Math.min(Math.max(limit, MIN_LIMIT), MAX_LIMIT);

        List<ScreenMatch> permittedScreens = shellNavigation != null
                ? QuickJumpController.permittedScreensFrom(
                        UiShellContext.isMtssStandalone()
                                ? shellNavigation.forUserMtssStandalone(ds, actor)
                                : shellNavigation.forUser(ds, actor))
                : List.of();

        UnifiedSearchModels.UnifiedSearchResponse body = searchService.search(
                ds,
                actor,
                trimmed,
                normalizedScope,
                validSchoolId,
                clampedLimit,
                privacyBlurred,
                permittedScreens);

        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    @GetMapping("/students/{studentId}/photo")
    @AuditsStudentAccess(action = "viewed_student_photo")
    public ResponseEntity<byte[]> viewPhoto(
            @PathVariable("studentId") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        applyNoStoreHeaders(response);
        long actor = requireActor(request);
        DataSource ds = ds();
        requireViewableStudent(ds, actor, studentId);

        Optional<UnifiedSearchModels.StudentPhotoBinary> photoOpt = photoService.loadCurrentPhoto(ds, studentId);
        if (photoOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        UnifiedSearchModels.StudentPhotoBinary photo = photoOpt.get();
        String contentType = photo.contentType();
        MediaType mediaType = (contentType != null && ALLOWED_PHOTO_TYPES.contains(contentType.toLowerCase(Locale.ROOT)))
                ? MediaType.parseMediaType(contentType.toLowerCase(Locale.ROOT))
                : MediaType.APPLICATION_OCTET_STREAM;

        response.setHeader("Content-Security-Policy", PHOTO_CSP);
        return ResponseEntity.ok()
                .contentType(mediaType)
                .body(photo.bytes());
    }

    @PostMapping("/students/{studentId}/photo")
    @AuditsStudentAccess(action = "uploaded_student_photo")
    public ModelAndView uploadPhoto(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "photo", required = false) MultipartFile file,
            @RequestParam(name = "next", required = false) String next,
            HttpServletRequest request,
            HttpServletResponse response) {
        applyNoStoreHeaders(response);
        long actor = requireActor(request);
        DataSource ds = ds();
        requireViewableStudent(ds, actor, studentId);
        if (!photoService.canManagePhotos(ds, actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You do not have permission to manage student photos.");
        }

        String target = safeRedirectTarget(next, studentId);
        if (file == null || file.isEmpty()) {
            return redirectSeeOther(appendQueryParam(target, "error", "Choose a photo file to upload."));
        }
        if (file.getSize() > UnifiedSearchModels.MAX_PHOTO_BYTES) {
            return redirectSeeOther(appendQueryParam(target, "error", "Photo must be 512 KB or smaller."));
        }

        try {
            byte[] bytes = file.getBytes();
            if (bytes.length == 0) {
                return redirectSeeOther(appendQueryParam(target, "error", "Choose a photo file to upload."));
            }
            if (bytes.length > UnifiedSearchModels.MAX_PHOTO_BYTES) {
                return redirectSeeOther(appendQueryParam(target, "error", "Photo must be 512 KB or smaller."));
            }
            photoService.uploadPhoto(ds, actor, studentId, file.getContentType(), bytes, "upload");
            return redirectSeeOther(appendQueryParam(target, "notice", "Student photo updated."));
        } catch (IllegalArgumentException ex) {
            return redirectSeeOther(appendQueryParam(target, "error", safeErrorMessage(ex.getMessage())));
        } catch (IOException ex) {
            return redirectSeeOther(appendQueryParam(target, "error", "Could not read the uploaded photo file."));
        }
    }

    @PostMapping("/students/{studentId}/photo/delete")
    @AuditsStudentAccess(action = "deleted_student_photo")
    public ModelAndView deletePhoto(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "next", required = false) String next,
            HttpServletRequest request,
            HttpServletResponse response) {
        applyNoStoreHeaders(response);
        long actor = requireActor(request);
        DataSource ds = ds();
        requireViewableStudent(ds, actor, studentId);
        if (!photoService.canManagePhotos(ds, actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You do not have permission to manage student photos.");
        }

        photoService.deleteCurrentPhoto(ds, actor, studentId);
        String target = safeRedirectTarget(next, studentId);
        return redirectSeeOther(appendQueryParam(target, "notice", "Student photo removed."));
    }

    private DataSource ds() {
        return pools.primaryFor(TenantContext.requireCurrent());
    }

    private static void applyNoStoreHeaders(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static long requireActor(HttpServletRequest request) {
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0L) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private void requireViewableStudent(DataSource ds, long actor, long studentId) {
        if (studentId <= 0L) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        Integer count = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Integer.class)
                .single();
        if (count == null || count == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (!studentScope.canView(ds, actor, studentId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }

    private static String safeRedirectTarget(String next, long studentId) {
        String fallback = "/students/" + studentId + "/record";
        if (next == null || next.isBlank()) {
            return fallback;
        }
        String trimmed = next.trim();
        String safe = UiShellContext.safeLocalPath(trimmed);
        if ("/home".equals(safe) && !"/home".equals(trimmed) && !trimmed.startsWith("/home?")) {
            return fallback;
        }
        int hashIdx = safe.indexOf('#');
        if (hashIdx >= 0) {
            safe = safe.substring(0, hashIdx);
        }
        int qIdx = safe.indexOf('?');
        if (qIdx < 0) {
            return safe.isEmpty() ? fallback : safe;
        }
        String base = safe.substring(0, qIdx);
        if (base.isEmpty() || !base.startsWith("/") || base.startsWith("//")) {
            return fallback;
        }
        String rawQuery = safe.substring(qIdx + 1);
        List<String> kept = new ArrayList<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = (eq >= 0 ? pair.substring(0, eq) : pair).trim().toLowerCase(Locale.ROOT);
            if (!key.isEmpty() && !FLASH_QUERY_KEYS.contains(key)) {
                kept.add(pair);
            }
        }
        return kept.isEmpty() ? base : base + "?" + String.join("&", kept);
    }

    private static String appendQueryParam(String path, String name, String value) {
        String encoded = URLEncoder.encode(value, StandardCharsets.UTF_8);
        return path + (path.contains("?") ? "&" : "?") + name + "=" + encoded;
    }

    private static String safeErrorMessage(String message) {
        if (message == null || message.isBlank()) {
            return "Invalid photo file. Upload a JPEG, PNG, or WebP image up to 512 KB.";
        }
        String clean = message.replace('\r', ' ').replace('\n', ' ').trim();
        return clean.length() > 160 ? clean.substring(0, 160) : clean;
    }

    private static ModelAndView redirectSeeOther(String path) {
        String target = URI.create(path).toString();
        if (!target.startsWith("/") || target.startsWith("//")) {
            throw new IllegalArgumentException("Redirects must stay on this site: " + path);
        }
        View view = (model, request, response) -> {
            response.setStatus(HttpStatus.SEE_OTHER.value());
            response.setHeader(HttpHeaders.LOCATION, request.getContextPath() + target);
        };
        return new ModelAndView(view);
    }
}
