package org.hydrogen.web.federation;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassHeaderContext;
import org.hydrogen.domain.classes.ClassWorkspaceService;
import org.hydrogen.domain.federation.LmsFederationModels.ActiveUserRef;
import org.hydrogen.domain.federation.LmsFederationModels.ClassHeaderPayload;
import org.hydrogen.domain.federation.LmsFederationModels.ClassSwitchOptionPayload;
import org.hydrogen.domain.federation.LmsFederationModels.FavoriteToggleRequest;
import org.hydrogen.domain.federation.LmsFederationModels.FavoriteToggleResponse;
import org.hydrogen.domain.federation.LmsFederationModels.GradePassbackReceipt;
import org.hydrogen.domain.federation.LmsFederationModels.GradePassbackRequest;
import org.hydrogen.domain.federation.LmsFederationModels.SchoolSummaryPayload;
import org.hydrogen.domain.federation.LmsFederationModels.ShellFavoritePayload;
import org.hydrogen.domain.federation.LmsFederationModels.ShellManifestPayload;
import org.hydrogen.domain.federation.LmsFederationModels.ShellNavAreaPayload;
import org.hydrogen.domain.federation.LmsFederationModels.ShellNavLinkPayload;
import org.hydrogen.domain.federation.LmsFederationModels.ShellNavModulePayload;
import org.hydrogen.domain.federation.LmsFederationModels.ShellWorkspacePayload;
import org.hydrogen.domain.federation.LmsFederationService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.shell.ShellNavigation;
import org.hydrogen.web.ui.shell.UiShellRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * HMAC-SHA256-authenticated server-to-server federation API for Hydrogen LMS Unified Suite Mode:
 * <ul>
 *   <li>{@code GET /api/federation/shell-manifest?actorEmail=...} — actor's real permission-filtered
 *       Orbit {@link ShellNavigation} areas, workspaces, schools, shared favorites, and district branding;</li>
 *   <li>{@code POST /api/federation/favorites/toggle} — shared Orbit shell favorite shortcut pin/unpin;</li>
 *   <li>{@code GET /api/federation/classes/{sectionId}/header?actorEmail=...} — shared Unified Class
 *       Workspace Header ({@link ClassWorkspaceService#loadHeaderContext});</li>
 *   <li>{@code POST /api/federation/gradebook/passback} — idempotent LMS &rarr; SIS gradebook passback.</li>
 * </ul>
 *
 * <p>Every endpoint requires {@code X-Hydrogen-Timestamp} (within &plusmn;5 minutes) and
 * {@code X-Hydrogen-Signature} ({@code sha256=<hex>}) computed over
 * {@code "<timestamp>\n<METHOD>\n<requestPath>\n<sha256Hex(rawBody)>"}.
 */
@RestController
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/api/federation")
public class LmsFederationController {

    public static final String HEADER_TIMESTAMP = "X-Hydrogen-Timestamp";
    public static final String HEADER_SIGNATURE = "X-Hydrogen-Signature";

    private static final byte[] EMPTY_BODY = new byte[0];
    private static final int MAX_FAVORITE_HREF_LENGTH = 200;
    private static final int MAX_FAVORITE_LABEL_LENGTH = 80;
    private static final int MAX_FAVORITE_AREA_LENGTH = 40;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final TenantPoolManager pools;
    private final LmsFederationService federationService;
    private final ClassWorkspaceService classWorkspaceService;
    private final ShellNavigation shellNavigation;
    private final UiShellRepository uiShellRepository;

    @Autowired
    public LmsFederationController(
            TenantPoolManager pools,
            LmsFederationService federationService,
            ClassWorkspaceService classWorkspaceService,
            ObjectProvider<ShellNavigation> shellNavigationProvider,
            ObjectProvider<UiShellRepository> uiShellRepositoryProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.federationService = Objects.requireNonNull(federationService, "federationService");
        this.classWorkspaceService = Objects.requireNonNull(classWorkspaceService, "classWorkspaceService");
        this.shellNavigation = shellNavigationProvider != null
                ? shellNavigationProvider.getIfAvailable(ShellNavigation::new)
                : new ShellNavigation();
        this.uiShellRepository = uiShellRepositoryProvider != null
                ? uiShellRepositoryProvider.getIfAvailable(UiShellRepository::new)
                : new UiShellRepository();
    }

    @GetMapping(value = "/shell-manifest", produces = MediaType.APPLICATION_JSON_VALUE)
    @NonStudentEndpoint("Federated Orbit shell navigation manifest; returns navigation metadata only, zero student records")
    public ResponseEntity<?> shellManifest(
            @RequestParam(name = "actorEmail", required = false) String actorEmail,
            @RequestHeader(name = HEADER_TIMESTAMP, required = false) String timestampHeader,
            @RequestHeader(name = HEADER_SIGNATURE, required = false) String signatureHeader,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        Optional<TenantDescriptor> tenantOpt = TenantContext.current();
        if (tenantOpt.isEmpty()) {
            return error(HttpStatus.NOT_FOUND, "tenant_not_found", "No active district resolved for request.");
        }
        TenantDescriptor tenant = tenantOpt.get();
        DataSource ds = pools.primaryFor(tenant);

        if (!federationService.verifyHmacSignature(
                ds, timestampHeader, signatureHeader, request.getMethod(), request.getRequestURI(), EMPTY_BODY)) {
            return error(HttpStatus.UNAUTHORIZED, "unauthorized", "Invalid or missing federation HMAC signature.");
        }
        if (actorEmail == null || actorEmail.isBlank()) {
            return error(HttpStatus.BAD_REQUEST, "missing_actor_email", "Query parameter actorEmail is required.");
        }

        Optional<ActiveUserRef> userOpt = federationService.findActiveUserByEmail(ds, actorEmail);
        if (userOpt.isEmpty()) {
            return error(HttpStatus.NOT_FOUND, "actor_not_found", "No active SIS user found for actorEmail.");
        }
        ActiveUserRef user = userOpt.get();

        ShellNavigation.NavigationView nav = shellNavigation.forUser(ds, user.userId());
        UiShellRepository.DistrictBranding branding = uiShellRepository.loadDistrictBranding(ds);
        String districtName = (branding.displayName() != null && !branding.displayName().isBlank())
                ? branding.displayName()
                : tenant.displayName();
        String accentColor = branding.accentColor() != null ? branding.accentColor() : "blue";

        List<ShellNavAreaPayload> areas = new ArrayList<>(nav.areas().size());
        for (ShellNavigation.NavArea area : nav.areas()) {
            List<ShellNavModulePayload> modules = new ArrayList<>(area.modules().size());
            for (ShellNavigation.NavModule mod : area.modules()) {
                modules.add(new ShellNavModulePayload(
                        mod.id(),
                        mod.label(),
                        mod.area(),
                        mod.href(),
                        mod.icon(),
                        mapLinks(mod.features()),
                        mapLinks(mod.reports()),
                        mapLinks(mod.codes()),
                        mapLinks(mod.settings()),
                        mapLinks(mod.utilities()),
                        mapLinks(mod.kiosks())));
            }
            areas.add(new ShellNavAreaPayload(area.id(), area.label(), area.icon(), modules));
        }

        List<ShellWorkspacePayload> workspaces = nav.workspaces().stream()
                .map(w -> new ShellWorkspacePayload(w.id(), w.label(), w.href(), w.icon()))
                .toList();

        List<SchoolSummaryPayload> schools = loadAccessibleSchools(ds, user.userId());
        List<ShellFavoritePayload> favorites = loadFavorites(ds, user.userId());

        ShellManifestPayload payload = new ShellManifestPayload(
                tenant.slug(),
                districtName,
                accentColor,
                publicBaseUrl(request),
                user.userId(),
                user.email(),
                user.displayName(),
                areas,
                workspaces,
                schools,
                nav.canViewReports(),
                nav.canViewOutreach(),
                nav.canManageDistrictSettings(),
                Instant.now(),
                favorites);
        return ResponseEntity.ok(payload);
    }

    @PostMapping(
            value = "/favorites/toggle",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @NonStudentEndpoint("Federated Orbit shell favorites toggle; stores user navigation shortcuts only")
    public ResponseEntity<?> toggleFavorite(
            @RequestHeader(name = HEADER_TIMESTAMP, required = false) String timestampHeader,
            @RequestHeader(name = HEADER_SIGNATURE, required = false) String signatureHeader,
            @RequestBody(required = false) byte[] rawBody,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        Optional<TenantDescriptor> tenantOpt = TenantContext.current();
        if (tenantOpt.isEmpty()) {
            return error(HttpStatus.NOT_FOUND, "tenant_not_found", "No active district resolved for request.");
        }
        DataSource ds = pools.primaryFor(tenantOpt.get());

        byte[] bodyBytes = rawBody == null ? EMPTY_BODY : rawBody;
        if (!federationService.verifyHmacSignature(
                ds, timestampHeader, signatureHeader, request.getMethod(), request.getRequestURI(), bodyBytes)) {
            return error(HttpStatus.UNAUTHORIZED, "unauthorized", "Invalid or missing federation HMAC signature.");
        }
        if (bodyBytes.length == 0) {
            return error(HttpStatus.BAD_REQUEST, "empty_body", "JSON favorite toggle payload is required.");
        }

        FavoriteToggleRequest toggleReq;
        try {
            toggleReq = JSON.readValue(bodyBytes, FavoriteToggleRequest.class);
        } catch (RuntimeException ex) {
            return error(HttpStatus.BAD_REQUEST, "invalid_json", "Malformed JSON favorite toggle payload.");
        }
        if (toggleReq == null) {
            return error(HttpStatus.BAD_REQUEST, "empty_body", "JSON favorite toggle payload is required.");
        }
        if (toggleReq.actorEmail() == null || toggleReq.actorEmail().isBlank()) {
            return error(HttpStatus.BAD_REQUEST, "missing_actor_email", "Field actorEmail is required.");
        }

        Optional<ActiveUserRef> userOpt = federationService.findActiveUserByEmail(ds, toggleReq.actorEmail());
        if (userOpt.isEmpty()) {
            return error(HttpStatus.NOT_FOUND, "actor_not_found", "No active SIS user found for actorEmail.");
        }
        ActiveUserRef user = userOpt.get();

        if (!isSafeFavoriteHref(toggleReq.href())) {
            return error(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_href",
                    "Favorite href must be a safe local path starting with '/'.");
        }
        String cleanHref = toggleReq.href().trim();

        String rawLabel = toggleReq.label() == null ? "" : toggleReq.label().trim();
        if (rawLabel.isEmpty()) {
            return error(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_label", "Favorite label must not be blank.");
        }
        String cleanLabel = truncate(rawLabel, MAX_FAVORITE_LABEL_LENGTH);

        String rawArea = toggleReq.area() == null ? "" : toggleReq.area().trim();
        String cleanArea = rawArea.isEmpty() ? null : truncate(rawArea, MAX_FAVORITE_AREA_LENGTH);

        boolean pinned = uiShellRepository.toggleFavorite(ds, user.userId(), cleanLabel, cleanHref, cleanArea);
        List<ShellFavoritePayload> updated = loadFavorites(ds, user.userId());
        return ResponseEntity.ok(new FavoriteToggleResponse(pinned, updated));
    }

    @GetMapping(value = "/classes/{sectionId}/header", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "federation_class_header")
    public ResponseEntity<?> classHeader(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "actorEmail", required = false) String actorEmail,
            @RequestHeader(name = HEADER_TIMESTAMP, required = false) String timestampHeader,
            @RequestHeader(name = HEADER_SIGNATURE, required = false) String signatureHeader,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        Optional<TenantDescriptor> tenantOpt = TenantContext.current();
        if (tenantOpt.isEmpty()) {
            return error(HttpStatus.NOT_FOUND, "tenant_not_found", "No active district resolved for request.");
        }
        DataSource ds = pools.primaryFor(tenantOpt.get());

        if (!federationService.verifyHmacSignature(
                ds, timestampHeader, signatureHeader, request.getMethod(), request.getRequestURI(), EMPTY_BODY)) {
            return error(HttpStatus.UNAUTHORIZED, "unauthorized", "Invalid or missing federation HMAC signature.");
        }
        if (actorEmail == null || actorEmail.isBlank()) {
            return error(HttpStatus.BAD_REQUEST, "missing_actor_email", "Query parameter actorEmail is required.");
        }

        Optional<ActiveUserRef> userOpt = federationService.findActiveUserByEmail(ds, actorEmail);
        if (userOpt.isEmpty()) {
            return error(HttpStatus.NOT_FOUND, "actor_not_found", "No active SIS user found for actorEmail.");
        }
        ActiveUserRef user = userOpt.get();
        request.setAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE, user.userId());

        Optional<ClassHeaderContext> headerOpt = classWorkspaceService.loadHeaderContext(ds, user.userId(), sectionId);
        if (headerOpt.isEmpty()) {
            if (!classWorkspaceService.sectionExists(ds, sectionId)) {
                return error(HttpStatus.NOT_FOUND, "section_not_found", "Active section not found.");
            }
            return error(HttpStatus.FORBIDDEN, "section_forbidden", "Actor is not authorized to access this section.");
        }

        ClassHeaderContext ctx = headerOpt.get();
        String courseworkUrl = ctx.lmsCourseworkUrl();
        if (courseworkUrl == null) {
            courseworkUrl = federationService.resolveCourseworkUrl(ds, sectionId);
        }
        List<ClassSwitchOptionPayload> switchOptions = ctx.accessibleClasses().stream()
                .map(c -> new ClassSwitchOptionPayload(
                        c.sectionId(),
                        c.courseCode(),
                        c.courseTitle(),
                        c.sectionNumber(),
                        c.periodLabel(),
                        c.room(),
                        c.schoolName(),
                        c.enrolledCount(),
                        c.standardsEnabled()))
                .toList();

        ClassHeaderPayload payload = new ClassHeaderPayload(
                ctx.sectionId(),
                ctx.courseCode(),
                ctx.courseTitle(),
                ctx.sectionNumber(),
                ctx.schoolId(),
                ctx.schoolName(),
                ctx.room(),
                ctx.periodLabel(),
                ctx.minutesPerDay(),
                ctx.enrolledCount(),
                ctx.attendanceSubmittedToday(),
                ctx.presentToday(),
                ctx.tardyToday(),
                ctx.absentToday(),
                ctx.missingAssignmentCount(),
                ctx.standardsEnabled(),
                ctx.iepCount(),
                publicBaseUrl(request),
                courseworkUrl,
                switchOptions);
        return ResponseEntity.ok(payload);
    }

    @PostMapping(
            value = "/gradebook/passback",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "federation_grade_passback")
    public ResponseEntity<?> gradePassback(
            @RequestHeader(name = HEADER_TIMESTAMP, required = false) String timestampHeader,
            @RequestHeader(name = HEADER_SIGNATURE, required = false) String signatureHeader,
            @RequestBody(required = false) byte[] rawBody,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        Optional<TenantDescriptor> tenantOpt = TenantContext.current();
        if (tenantOpt.isEmpty()) {
            return error(HttpStatus.NOT_FOUND, "tenant_not_found", "No active district resolved for request.");
        }
        DataSource ds = pools.primaryFor(tenantOpt.get());

        byte[] bodyBytes = rawBody == null ? EMPTY_BODY : rawBody;
        if (!federationService.verifyHmacSignature(
                ds, timestampHeader, signatureHeader, request.getMethod(), request.getRequestURI(), bodyBytes)) {
            return error(HttpStatus.UNAUTHORIZED, "unauthorized", "Invalid or missing federation HMAC signature.");
        }
        if (bodyBytes.length == 0) {
            return error(HttpStatus.BAD_REQUEST, "empty_body", "JSON grade passback payload is required.");
        }

        GradePassbackRequest passbackReq;
        try {
            passbackReq = JSON.readValue(bodyBytes, GradePassbackRequest.class);
        } catch (RuntimeException ex) {
            return error(HttpStatus.BAD_REQUEST, "invalid_json", "Malformed JSON grade passback payload.");
        }
        if (passbackReq == null) {
            return error(HttpStatus.BAD_REQUEST, "empty_body", "JSON grade passback payload is required.");
        }

        try {
            GradePassbackReceipt receipt = federationService.recordAndApplyPassback(ds, passbackReq);
            HttpStatus status = receipt.duplicate() ? HttpStatus.OK : HttpStatus.CREATED;
            return ResponseEntity.status(status).body(receipt);
        } catch (IllegalArgumentException ex) {
            return error(HttpStatus.UNPROCESSABLE_ENTITY, "validation_error", ex.getMessage());
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private List<ShellFavoritePayload> loadFavorites(DataSource ds, long userId) {
        return uiShellRepository.listFavorites(ds, userId).stream()
                .map(f -> new ShellFavoritePayload(f.label(), f.href(), f.area()))
                .toList();
    }

    private static boolean isSafeFavoriteHref(String href) {
        if (href == null || href.isEmpty()) {
            return false;
        }
        for (int i = 0; i < href.length(); i++) {
            char c = href.charAt(i);
            if (c == '\\' || c < 0x20 || c == 0x7f) {
                return false;
            }
        }
        String trimmed = href.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_FAVORITE_HREF_LENGTH) {
            return false;
        }
        if (!trimmed.startsWith("/") || trimmed.startsWith("//")) {
            return false;
        }
        return !trimmed.contains("://");
    }

    private static String truncate(String value, int maxLen) {
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private static List<ShellNavLinkPayload> mapLinks(List<ShellNavigation.NavLink> links) {
        if (links == null || links.isEmpty()) {
            return List.of();
        }
        return links.stream()
                .map(l -> new ShellNavLinkPayload(l.label(), l.href()))
                .toList();
    }

    private static List<SchoolSummaryPayload> loadAccessibleSchools(DataSource ds, long userId) {
        return JdbcClient.create(ds).sql("""
                        SELECT s.id, s.name
                        FROM dbo.schools s
                        WHERE s.active = 1
                          AND (
                              EXISTS (
                                  SELECT 1
                                  FROM dbo.user_role_assignments ura
                                  JOIN dbo.users u ON u.id = ura.user_id
                                  WHERE ura.user_id = ?
                                    AND ura.active = 1
                                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                    AND u.status = N'active'
                                    AND ura.school_id IS NULL
                              )
                              OR s.id IN (
                                  SELECT ura.school_id
                                  FROM dbo.user_role_assignments ura
                                  JOIN dbo.users u ON u.id = ura.user_id
                                  WHERE ura.user_id = ?
                                    AND ura.active = 1
                                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                    AND u.status = N'active'
                                    AND ura.school_id IS NOT NULL
                              )
                          )
                        ORDER BY s.name ASC, s.id ASC
                        """)
                .params(userId, userId)
                .query((rs, n) -> new SchoolSummaryPayload(rs.getLong("id"), rs.getString("name")))
                .list();
    }

    private static String publicBaseUrl(HttpServletRequest request) {
        String scheme = request.getScheme() == null ? "https" : request.getScheme();
        String host = request.getServerName() == null ? "localhost" : request.getServerName();
        int port = request.getServerPort();
        boolean defaultPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443)
                || port <= 0;
        return defaultPort ? (scheme + "://" + host) : (scheme + "://" + host + ":" + port);
    }

    private static void applySecurityHeaders(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", code, "message", message == null ? "" : message));
    }
}
