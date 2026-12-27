package org.hydrogen.web.rostering;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.rostering.CleverExportService;
import org.hydrogen.domain.rostering.OneRosterExportService;
import org.hydrogen.domain.rostering.OneRosterOAuthService;
import org.hydrogen.domain.rostering.ParentSquareExportService;
import org.hydrogen.domain.rostering.RosteringModels.CreatedClientResult;
import org.hydrogen.domain.rostering.RosteringModels.ExportBundleResult;
import org.hydrogen.domain.rostering.RosteringModels.ExportRunView;
import org.hydrogen.domain.rostering.RosteringModels.OneRosterVersion;
import org.hydrogen.domain.rostering.RosteringModels.RosteringClientView;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Admin console for outbound OneRoster 1.1/1.2 REST, writable gradebook clients, and
 * OneRoster + Clever CSV ZIP exports ({@code /integrations/rostering/**}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/integrations/rostering")
public class RosteringAdminController {

    private static final DateTimeFormatter SHORT_DT = DateTimeFormatter.ofPattern("MMM d, yyyy HH:mm");

    private final TenantPoolManager pools;
    private final OneRosterOAuthService oauthService;
    private final OneRosterExportService exportService;
    private final CleverExportService cleverExportService;
    private final ParentSquareExportService parentSquareExportService;
    private final ZoneId districtZone;

    @Autowired
    public RosteringAdminController(
            TenantPoolManager pools,
            OneRosterOAuthService oauthService,
            OneRosterExportService exportService,
            CleverExportService cleverExportService,
            ObjectProvider<ParentSquareExportService> parentSquareExportServiceProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        this(
                pools,
                oauthService,
                exportService,
                cleverExportService,
                parentSquareExportServiceProvider != null ? parentSquareExportServiceProvider.getIfAvailable() : null,
                timeZone);
    }

    /** Backward-compatible constructor (OneRoster + Clever only); the ParentSquare export uses a default service. */
    public RosteringAdminController(
            TenantPoolManager pools,
            OneRosterOAuthService oauthService,
            OneRosterExportService exportService,
            CleverExportService cleverExportService,
            String timeZone) {
        this(pools, oauthService, exportService, cleverExportService, (ParentSquareExportService) null, timeZone);
    }

    private RosteringAdminController(
            TenantPoolManager pools,
            OneRosterOAuthService oauthService,
            OneRosterExportService exportService,
            CleverExportService cleverExportService,
            ParentSquareExportService parentSquareExportService,
            String timeZone) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.oauthService = Objects.requireNonNull(oauthService, "oauthService");
        this.exportService = Objects.requireNonNull(exportService, "exportService");
        this.cleverExportService = Objects.requireNonNull(cleverExportService, "cleverExportService");
        this.parentSquareExportService =
                parentSquareExportService != null ? parentSquareExportService : new ParentSquareExportService();
        this.districtZone = ZoneId.of(timeZone);
    }

    // ---- View Models for integrations/rostering.jte -----------------------------------------------------

    public record SchoolOption(long id, String name) {}

    public record ClientRowView(
            long id,
            String clientId,
            String name,
            String oneRosterVersion,
            String scopesSummary,
            String schoolScopeLabel,
            boolean active,
            String lastUsedLabel,
            String rotatedLabel,
            String createdLabel) {}

    public record ExportRunRowView(
            long id,
            String formatLabel,
            String triggerSource,
            String actorLabel,
            int schoolCount,
            int rowCount,
            String sha256Short,
            String byteSizeLabel,
            String status,
            String summary,
            String createdLabel) {}

    public record RosteringPageModel(
            String districtName,
            boolean privacyBlurred,
            String currentPath,
            int activeClientCount,
            int totalClientCount,
            int exportRunCount,
            String notice,
            String noticeLevel,
            String newClientName,
            String newClientId,
            String newClientSecret,
            List<SchoolOption> schools,
            List<ClientRowView> clients,
            List<ExportRunRowView> recentRuns) {}

    // ---- Console GET ------------------------------------------------------------------------------------

    @GetMapping
    @NonStudentEndpoint(reason = "Outbound OneRoster + Clever rostering console; shows OAuth clients and aggregate export logs only, no student PII")
    public String console(
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireManage(ds, actor);

        List<SchoolOption> schools = loadSchools(ds);
        List<RosteringClientView> rawClients = oauthService.listClients(ds);
        List<ClientRowView> clients = rawClients.stream().map(this::toClientRow).toList();
        int activeCount = (int) rawClients.stream().filter(RosteringClientView::active).count();

        List<ExportRunView> rawRuns = exportService.listRecentExportRuns(ds, 25);
        List<ExportRunRowView> runs = rawRuns.stream().map(this::toExportRunRow).toList();

        String notice = flashString(model, "notice");
        String noticeLevel = flashString(model, "noticeLevel");
        if (noticeLevel == null) {
            noticeLevel = "ok";
        }

        RosteringPageModel page = new RosteringPageModel(
                tenant.displayName(),
                PrivacyBlurFilter.isBlurred(request),
                "/integrations/rostering",
                activeCount,
                clients.size(),
                runs.size(),
                notice,
                noticeLevel,
                flashString(model, "newClientName"),
                flashString(model, "newClientId"),
                flashString(model, "newClientSecret"),
                schools,
                clients,
                runs);
        model.addAttribute("page", page);
        return "integrations/rostering";
    }

    // ---- OAuth2 Client Management POSTs -----------------------------------------------------------------

    @PostMapping("/clients")
    @NonStudentEndpoint(reason = "Create outbound OneRoster OAuth2 client; no student PII")
    public String createClient(
            @RequestParam("name") String name,
            @RequestParam(name = "oneRosterVersion", defaultValue = "both") String oneRosterVersion,
            @RequestParam(name = "scopes", required = false) List<String> scopes,
            @RequestParam(name = "schoolIds", required = false) List<Long> schoolIds,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirectAttributes) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireManage(ds, actor);

        try {
            CreatedClientResult created = oauthService.createClient(
                    ds, actor, name, oneRosterVersion, scopes, schoolIds);
            redirectAttributes.addFlashAttribute("notice",
                    "We created the OneRoster OAuth2 client \"" + created.client().name() + "\".");
            redirectAttributes.addFlashAttribute("noticeLevel", "ok");
            redirectAttributes.addFlashAttribute("newClientName", created.client().name());
            redirectAttributes.addFlashAttribute("newClientId", created.client().clientId());
            redirectAttributes.addFlashAttribute("newClientSecret", created.plaintextSecret());
        } catch (IllegalArgumentException ex) {
            redirectAttributes.addFlashAttribute("notice", ex.getMessage());
            redirectAttributes.addFlashAttribute("noticeLevel", "danger");
        }
        return "redirect:/integrations/rostering";
    }

    @PostMapping("/clients/{id}/rotate")
    @NonStudentEndpoint(reason = "Rotate outbound OneRoster OAuth2 client secret; no student PII")
    public String rotateClient(
            @PathVariable("id") long clientPkId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirectAttributes) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireManage(ds, actor);

        try {
            CreatedClientResult rotated = oauthService.rotateSecret(ds, actor, clientPkId);
            redirectAttributes.addFlashAttribute("notice",
                    "We rotated the secret for \"" + rotated.client().name() + "\" and revoked earlier tokens.");
            redirectAttributes.addFlashAttribute("noticeLevel", "ok");
            redirectAttributes.addFlashAttribute("newClientName", rotated.client().name());
            redirectAttributes.addFlashAttribute("newClientId", rotated.client().clientId());
            redirectAttributes.addFlashAttribute("newClientSecret", rotated.plaintextSecret());
        } catch (IllegalArgumentException ex) {
            redirectAttributes.addFlashAttribute("notice", ex.getMessage());
            redirectAttributes.addFlashAttribute("noticeLevel", "danger");
        }
        return "redirect:/integrations/rostering";
    }

    @PostMapping("/clients/{id}/revoke")
    @NonStudentEndpoint(reason = "Revoke outbound OneRoster OAuth2 client; no student PII")
    public String revokeClient(
            @PathVariable("id") long clientPkId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirectAttributes) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireManage(ds, actor);

        try {
            oauthService.revokeClient(ds, actor, clientPkId);
            redirectAttributes.addFlashAttribute("notice",
                    "We revoked the OAuth2 client and invalidated its active Bearer tokens.");
            redirectAttributes.addFlashAttribute("noticeLevel", "ok");
        } catch (IllegalArgumentException ex) {
            redirectAttributes.addFlashAttribute("notice", ex.getMessage());
            redirectAttributes.addFlashAttribute("noticeLevel", "danger");
        }
        return "redirect:/integrations/rostering";
    }

    // ---- Audited CSV / ZIP Bundle Downloads -------------------------------------------------------------

    @PostMapping("/export/oneroster-1-1")
    @AuditsStudentAccess(action = "rostering_csv_export")
    public ResponseEntity<byte[]> exportOneRoster11(
            HttpServletRequest request,
            HttpServletResponse response) {
        return runZipExport(request, response, (ds, actor) ->
                exportService.exportCsvZip(ds, OneRosterVersion.V1P1, actor, "manual", Set.of()));
    }

    @PostMapping("/export/oneroster-1-2")
    @AuditsStudentAccess(action = "rostering_csv_export")
    public ResponseEntity<byte[]> exportOneRoster12(
            HttpServletRequest request,
            HttpServletResponse response) {
        return runZipExport(request, response, (ds, actor) ->
                exportService.exportCsvZip(ds, OneRosterVersion.V1P2, actor, "manual", Set.of()));
    }

    @PostMapping("/export/clever")
    @AuditsStudentAccess(action = "rostering_csv_export")
    public ResponseEntity<byte[]> exportClever(
            HttpServletRequest request,
            HttpServletResponse response) {
        return runZipExport(request, response, (ds, actor) ->
                cleverExportService.exportCleverZip(ds, actor, "manual", Set.of()));
    }

    @PostMapping("/export/parentsquare")
    @AuditsStudentAccess(action = "rostering_csv_export")
    public ResponseEntity<byte[]> exportParentSquare(
            HttpServletRequest request,
            HttpServletResponse response) {
        return runZipExport(request, response, (ds, actor) ->
                parentSquareExportService.exportParentSquareZip(ds, actor, "manual", Set.of()));
    }

    @FunctionalInterface
    private interface ZipExportCall {
        ExportBundleResult run(DataSource ds, long actor);
    }

    private ResponseEntity<byte[]> runZipExport(
            HttpServletRequest request, HttpServletResponse response, ZipExportCall call) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireManage(ds, actor);

        ExportBundleResult bundle = call.run(ds, actor);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/zip"));
        headers.setContentDisposition(ContentDisposition.attachment().filename(bundle.filename()).build());
        headers.setCacheControl("private, no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set(OneRosterSecurityConfig.HEADER_FERPA_REDISCLOSURE_PROHIBITED, "true");
        headers.setContentLength(bundle.zipBytes().length);
        return new ResponseEntity<>(bundle.zipBytes(), headers, HttpStatus.OK);
    }

    // ---- Internal Helpers -------------------------------------------------------------------------------

    private List<SchoolOption> loadSchools(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT id, name FROM dbo.schools WHERE active = 1 ORDER BY name ASC")
                .query((rs, n) -> new SchoolOption(rs.getLong("id"), rs.getString("name")))
                .list();
    }

    private ClientRowView toClientRow(RosteringClientView c) {
        String scopeLabel = c.schoolScopeIds().isEmpty()
                ? "All district schools"
                : c.schoolScopeIds().size() + (c.schoolScopeIds().size() == 1 ? " school" : " schools");
        return new ClientRowView(
                c.id(),
                c.clientId(),
                c.name(),
                "both".equals(c.oneRosterVersion()) ? "1.1 + 1.2" : c.oneRosterVersion(),
                String.join(", ", c.allowedScopes()),
                scopeLabel,
                c.active(),
                formatInstant(c.lastUsedAt(), "Never used"),
                formatInstant(c.rotatedAt(), "Original"),
                formatInstant(c.createdAt(), ""));
    }

    private ExportRunRowView toExportRunRow(ExportRunView r) {
        String formatLabel = switch (r.exportFormat()) {
            case "oneroster_1_1_csv" -> "OneRoster 1.1 CSV";
            case "oneroster_1_2_csv" -> "OneRoster 1.2 CSV";
            case "clever_5_file" -> "Clever 5-file + contacts";
            case ParentSquareExportService.EXPORT_FORMAT -> "ParentSquare 6-file CSV";
            default -> r.exportFormat();
        };
        String shaShort = r.sha256Hex() != null && r.sha256Hex().length() > 12
                ? r.sha256Hex().substring(0, 12) + "..."
                : (r.sha256Hex() == null ? "" : r.sha256Hex());
        return new ExportRunRowView(
                r.id(),
                formatLabel,
                r.triggerSource(),
                r.actorDisplayName() != null && !r.actorDisplayName().isBlank() ? r.actorDisplayName() : "System",
                r.schoolCount(),
                r.rowCount(),
                shaShort,
                formatBytes(r.byteSize()),
                r.status(),
                r.summary(),
                formatInstant(r.createdAt(), ""));
    }

    private String formatInstant(Instant instant, String fallback) {
        if (instant == null) {
            return fallback;
        }
        return SHORT_DT.format(instant.atZone(districtZone));
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        long kb = Math.max(1L, (bytes + 512) / 1024);
        return String.format(Locale.ROOT, "%,d KB", kb);
    }

    private void requireManage(DataSource ds, long actor) {
        if (!oauthService.hasManagePermission(ds, actor)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "You need the rostering.manage permission to open OneRoster + Clever rostering.");
        }
    }

    private static long requireActor(HttpServletRequest request) {
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number n && n.longValue() > 0) {
            return n.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to manage outbound rostering.");
    }

    private static String flashString(Model model, String key) {
        Object val = model.asMap().get(key);
        return val instanceof String s && !s.isBlank() ? s : null;
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }
}
