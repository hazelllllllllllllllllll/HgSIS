package org.hydrogen.web.consortium;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.consortium.ConsortiumConsoleService;
import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumAccessDeniedException;
import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumConsoleSnapshot;
import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumValidationException;
import org.hydrogen.domain.consortium.ConsortiumModels.CreateBlueprintCommand;
import org.hydrogen.domain.consortium.ConsortiumModels.CreateProgramLinkCommand;
import org.hydrogen.domain.consortium.ConsortiumModels.DistrictLifecycleStatus;
import org.hydrogen.domain.consortium.ConsortiumModels.EntityKind;
import org.hydrogen.domain.consortium.ConsortiumModels.ProgramKind;
import org.hydrogen.domain.consortium.ConsortiumModels.RegisterDistrictCommand;
import org.hydrogen.domain.consortium.ConsortiumModels.UpdateConsortiumSettingsCommand;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Web controller for the Regional Consortium Multi-District Provisioning Console ({@code /consortium/**}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint(reason = "Regional consortium multi-district administration")
public class ConsortiumConsoleController {

    private static final String EXTRA_CSS = "/css/consortium.css";
    private static final ZoneId CONSORTIUM_ZONE = ZoneId.of("America/Detroit");
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);
    private static final MediaType TEXT_PLAIN_UTF8 = MediaType.parseMediaType("text/plain; charset=utf-8");

    private final ConsortiumConsoleService consortiumService;
    private final TenantPoolManager pools;

    public ConsortiumConsoleController(
            ConsortiumConsoleService consortiumService,
            TenantPoolManager pools) {
        this.consortiumService = Objects.requireNonNull(consortiumService, "consortiumService");
        this.pools = Objects.requireNonNull(pools, "pools");
    }

    @ExceptionHandler(ConsortiumAccessDeniedException.class)
    public ResponseEntity<Void> handleDenied(ConsortiumAccessDeniedException ex, HttpServletResponse response) {
        noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    // ---- 1. Hosted Districts Fleet ---------------------------------------------------------------------

    @GetMapping("/consortium")
    public String fleet(
            @RequestParam(name = "status", required = false) String statusFilter,
            @RequestParam(name = "q", required = false) String searchQuery,
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        ConsortiumConsoleSnapshot snapshot = consortiumService.loadConsole(
                ctx.ds(), ctx.actor(), statusFilter, searchQuery);
        return renderFleet(ctx, request, model, snapshot, statusFilter, searchQuery, noticeMessage(noticeCode), null);
    }

    @PostMapping("/consortium/districts")
    public Object registerDistrict(
            @RequestParam(name = "displayName", defaultValue = "") String displayName,
            @RequestParam(name = "slug", defaultValue = "") String slug,
            @RequestParam(name = "stateDistrictCode", required = false) String stateDistrictCode,
            @RequestParam(name = "entityKind", defaultValue = "lea") String entityKindRaw,
            @RequestParam(name = "blueprintId", required = false) String blueprintIdRaw,
            @RequestParam(name = "initialAdminName", required = false) String initialAdminName,
            @RequestParam(name = "initialAdminEmail", required = false) String initialAdminEmail,
            @RequestParam(name = "hostname", required = false) String hostname,
            @RequestParam(name = "databaseName", required = false) String databaseName,
            @RequestParam(name = "countyHubConnected", defaultValue = "false") boolean countyHubConnected,
            @RequestParam(name = "ssoConfigured", defaultValue = "false") boolean ssoConfigured,
            @RequestParam(name = "midatahubConfigured", defaultValue = "false") boolean midatahubConfigured,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            EntityKind kind = EntityKind.fromDbValue(entityKindRaw);
            Long blueprintId = parseOptionalId(blueprintIdRaw, "Regional blueprint");
            consortiumService.registerDistrict(
                    ctx.ds(),
                    ctx.actor(),
                    new RegisterDistrictCommand(
                            slug,
                            displayName,
                            stateDistrictCode,
                            kind,
                            hostname,
                            databaseName,
                            null,
                            blueprintId,
                            initialAdminEmail,
                            initialAdminName,
                            countyHubConnected,
                            ssoConfigured,
                            midatahubConfigured));
            return seeOther("/consortium?notice=district_registered");
        } catch (ConsortiumValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            ConsortiumConsoleSnapshot snapshot = consortiumService.loadConsole(ctx.ds(), ctx.actor(), null, null);
            return renderFleet(ctx, request, model, snapshot, null, null, null, ex.getMessage());
        }
    }

    @PostMapping("/consortium/districts/{id}/provision")
    public Object provisionDistrict(
            @PathVariable("id") long districtId,
            @RequestParam(name = "liveApply", defaultValue = "false") boolean liveApply,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            consortiumService.provisionDistrict(ctx.ds(), ctx.actor(), districtId, liveApply);
            return seeOther("/consortium?notice=" + (liveApply ? "district_provisioned" : "district_staged"));
        } catch (ConsortiumValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            ConsortiumConsoleSnapshot snapshot = consortiumService.loadConsole(ctx.ds(), ctx.actor(), null, null);
            return renderFleet(ctx, request, model, snapshot, null, null, null, ex.getMessage());
        }
    }

    @PostMapping("/consortium/districts/{id}/health")
    public Object refreshHealth(
            @PathVariable("id") long districtId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            consortiumService.refreshDistrictHealth(ctx.ds(), ctx.actor(), districtId);
            return seeOther("/consortium?notice=health_refreshed");
        } catch (ConsortiumValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            ConsortiumConsoleSnapshot snapshot = consortiumService.loadConsole(ctx.ds(), ctx.actor(), null, null);
            return renderFleet(ctx, request, model, snapshot, null, null, null, ex.getMessage());
        }
    }

    @PostMapping("/consortium/districts/{id}/status")
    public Object updateDistrictStatus(
            @PathVariable("id") long districtId,
            @RequestParam(name = "status") String statusRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            DistrictLifecycleStatus nextStatus = DistrictLifecycleStatus.fromDbValue(statusRaw);
            consortiumService.updateDistrictStatus(ctx.ds(), ctx.actor(), districtId, nextStatus);
            return seeOther("/consortium?notice=status_updated");
        } catch (ConsortiumValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            ConsortiumConsoleSnapshot snapshot = consortiumService.loadConsole(ctx.ds(), ctx.actor(), null, null);
            return renderFleet(ctx, request, model, snapshot, null, null, null, ex.getMessage());
        }
    }

    // ---- 2. Regional Blueprints ------------------------------------------------------------------------

    @GetMapping("/consortium/blueprints")
    public String blueprints(
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        ConsortiumConsoleSnapshot snapshot = consortiumService.loadConsole(ctx.ds(), ctx.actor(), null, null);
        return renderBlueprints(ctx, request, model, snapshot, noticeMessage(noticeCode), null);
    }

    @PostMapping("/consortium/blueprints")
    public Object createBlueprint(
            @RequestParam(name = "displayName", defaultValue = "") String displayName,
            @RequestParam(name = "blueprintKey", defaultValue = "") String blueprintKey,
            @RequestParam(name = "description", required = false) String description,
            @RequestParam(name = "entityKind", defaultValue = "lea") String entityKindRaw,
            @RequestParam(name = "terminologyJson", defaultValue = "{}") String terminologyJson,
            @RequestParam(name = "modulesJson", defaultValue = "{}") String modulesJson,
            @RequestParam(name = "mappingProfilesJson", defaultValue = "[]") String mappingProfilesJson,
            @RequestParam(name = "ssoProvider", defaultValue = "oidc_entra") String ssoProvider,
            @RequestParam(name = "midatahubEnabled", defaultValue = "false") boolean midatahubEnabled,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            EntityKind kind = EntityKind.fromDbValue(entityKindRaw);
            consortiumService.createBlueprint(
                    ctx.ds(),
                    ctx.actor(),
                    new CreateBlueprintCommand(
                            blueprintKey,
                            displayName,
                            description,
                            kind,
                            terminologyJson,
                            modulesJson,
                            mappingProfilesJson,
                            ssoProvider,
                            midatahubEnabled));
            return seeOther("/consortium/blueprints?notice=blueprint_created");
        } catch (ConsortiumValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            ConsortiumConsoleSnapshot snapshot = consortiumService.loadConsole(ctx.ds(), ctx.actor(), null, null);
            return renderBlueprints(ctx, request, model, snapshot, null, ex.getMessage());
        }
    }

    @PostMapping("/consortium/districts/{id}/blueprint")
    public Object pushBlueprintToDistrict(
            @PathVariable("id") long districtId,
            @RequestParam(name = "blueprintId") long blueprintId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            consortiumService.pushBlueprintToDistrict(ctx.ds(), ctx.actor(), districtId, blueprintId);
            return seeOther("/consortium/blueprints?notice=blueprint_pushed");
        } catch (ConsortiumValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            ConsortiumConsoleSnapshot snapshot = consortiumService.loadConsole(ctx.ds(), ctx.actor(), null, null);
            return renderBlueprints(ctx, request, model, snapshot, null, ex.getMessage());
        }
    }

    // ---- 3. Shared Regional Programs -------------------------------------------------------------------

    @GetMapping("/consortium/programs")
    public String programs(
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        ConsortiumConsoleSnapshot snapshot = consortiumService.loadConsole(ctx.ds(), ctx.actor(), null, null);
        return renderPrograms(ctx, request, model, snapshot, noticeMessage(noticeCode), null);
    }

    @PostMapping("/consortium/programs")
    public Object createProgramLink(
            @RequestParam(name = "sendingDistrictId") long sendingDistrictId,
            @RequestParam(name = "hostDistrictId") long hostDistrictId,
            @RequestParam(name = "programKind", defaultValue = "cte") String programKindRaw,
            @RequestParam(name = "programName", defaultValue = "") String programName,
            @RequestParam(name = "hostBuildingCode", required = false) String hostBuildingCode,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            ProgramKind kind = ProgramKind.fromDbValue(programKindRaw);
            consortiumService.createProgramLink(
                    ctx.ds(),
                    ctx.actor(),
                    new CreateProgramLinkCommand(
                            sendingDistrictId,
                            hostDistrictId,
                            kind,
                            programName,
                            hostBuildingCode,
                            notes));
            return seeOther("/consortium/programs?notice=program_created");
        } catch (ConsortiumValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            ConsortiumConsoleSnapshot snapshot = consortiumService.loadConsole(ctx.ds(), ctx.actor(), null, null);
            return renderPrograms(ctx, request, model, snapshot, null, ex.getMessage());
        }
    }

    @PostMapping("/consortium/programs/{id}/toggle")
    public Object toggleProgramLink(
            @PathVariable("id") long linkId,
            @RequestParam(name = "active") boolean active,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            consortiumService.toggleProgramLink(ctx.ds(), ctx.actor(), linkId, active);
            return seeOther("/consortium/programs?notice=" + (active ? "program_activated" : "program_deactivated"));
        } catch (ConsortiumValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            ConsortiumConsoleSnapshot snapshot = consortiumService.loadConsole(ctx.ds(), ctx.actor(), null, null);
            return renderPrograms(ctx, request, model, snapshot, null, ex.getMessage());
        }
    }

    // ---- 4. Consortium Settings & Activity Log ---------------------------------------------------------

    @GetMapping("/consortium/settings")
    public String settings(
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        ConsortiumConsoleSnapshot snapshot = consortiumService.loadConsole(ctx.ds(), ctx.actor(), null, null);
        return renderSettings(ctx, request, model, snapshot, noticeMessage(noticeCode), null);
    }

    @PostMapping("/consortium/settings")
    public Object updateSettings(
            @RequestParam(name = "consortiumName", defaultValue = "") String consortiumName,
            @RequestParam(name = "isdCode", required = false) String isdCode,
            @RequestParam(name = "countyHubUrl", required = false) String countyHubUrl,
            @RequestParam(name = "baseDomain", defaultValue = "") String baseDomain,
            @RequestParam(name = "sqlServerHost", defaultValue = "") String sqlServerHost,
            @RequestParam(name = "dbNamePrefix", defaultValue = "") String dbNamePrefix,
            @RequestParam(name = "defaultSsoProvider", defaultValue = "oidc_entra") String defaultSsoProvider,
            @RequestParam(name = "defaultSsoIssuerUrl", required = false) String defaultSsoIssuerUrl,
            @RequestParam(name = "defaultMidatahubEnabled", defaultValue = "false") boolean defaultMidatahubEnabled,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            consortiumService.updateSettings(
                    ctx.ds(),
                    ctx.actor(),
                    new UpdateConsortiumSettingsCommand(
                            consortiumName,
                            isdCode,
                            countyHubUrl,
                            baseDomain,
                            sqlServerHost,
                            dbNamePrefix,
                            defaultSsoProvider,
                            defaultSsoIssuerUrl,
                            defaultMidatahubEnabled));
            return seeOther("/consortium/settings?notice=settings_saved");
        } catch (ConsortiumValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            ConsortiumConsoleSnapshot snapshot = consortiumService.loadConsole(ctx.ds(), ctx.actor(), null, null);
            return renderSettings(ctx, request, model, snapshot, null, ex.getMessage());
        }
    }

    // ---- 5. Deployment Script Downloads ----------------------------------------------------------------

    @GetMapping("/consortium/districts/{id}/provision.sql")
    public ResponseEntity<byte[]> downloadDistrictSql(
            @PathVariable("id") long districtId,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        try {
            String sql = consortiumService.exportDistrictSqlScript(ctx.ds(), ctx.actor(), districtId);
            return scriptAttachment(sql, "hydrogen-district-" + districtId + "-provision.sql");
        } catch (ConsortiumValidationException | IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        }
    }

    @GetMapping("/consortium/districts/{id}/provision.ps1")
    public ResponseEntity<byte[]> downloadDistrictPowerShell(
            @PathVariable("id") long districtId,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        try {
            String ps1 = consortiumService.exportDistrictPowerShellScript(ctx.ds(), ctx.actor(), districtId);
            return scriptAttachment(ps1, "hydrogen-district-" + districtId + "-provision.ps1");
        } catch (ConsortiumValidationException | IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        }
    }

    @GetMapping("/consortium/scripts/fleet-upgrade.ps1")
    public ResponseEntity<byte[]> downloadFleetUpgradeScript(
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        String ps1 = consortiumService.exportFleetUpgradeScript(ctx.ds(), ctx.actor());
        return scriptAttachment(ps1, "hydrogen-consortium-fleet-upgrade.ps1");
    }

    // ---- Template Formatting Helpers -------------------------------------------------------------------

    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TS_FMT.format(instant.atZone(CONSORTIUM_ZONE));
    }

    public static String formatSsoProvider(String provider) {
        if (provider == null || provider.isBlank()) {
            return "Not configured";
        }
        return switch (provider.trim().toLowerCase(Locale.ROOT)) {
            case "oidc_entra" -> "Microsoft Entra ID (OIDC)";
            case "oidc_google" -> "Google Workspace (OIDC)";
            case "oidc_adfs" -> "ADFS / On-Premises OIDC";
            case "passwordless_only" -> "Email Passcode / Passkeys";
            default -> provider.trim();
        };
    }

    public static String formatRunStatus(String status) {
        if (status == null || status.isBlank()) {
            return "Unknown";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "succeeded", "completed", "ok" -> "Succeeded";
            case "dry_run", "dry_run_ok" -> "Dry Run";
            case "staged" -> "Staged";
            case "running", "in_progress" -> "Running";
            case "failed", "error" -> "Failed";
            default -> status.trim();
        };
    }

    // ---- Internal Rendering & Auth Helpers -------------------------------------------------------------

    private String renderFleet(
            Context ctx,
            HttpServletRequest request,
            Model model,
            ConsortiumConsoleSnapshot snapshot,
            String statusFilter,
            String searchQuery,
            String notice,
            String error) {
        populateCommon(ctx, request, model, "/consortium", snapshot, notice, error);
        model.addAttribute("statusFilter", statusFilter == null ? "" : statusFilter.trim());
        model.addAttribute("searchQuery", searchQuery == null ? "" : searchQuery.trim());
        return "consortium/index";
    }

    private String renderBlueprints(
            Context ctx,
            HttpServletRequest request,
            Model model,
            ConsortiumConsoleSnapshot snapshot,
            String notice,
            String error) {
        populateCommon(ctx, request, model, "/consortium/blueprints", snapshot, notice, error);
        return "consortium/blueprints";
    }

    private String renderPrograms(
            Context ctx,
            HttpServletRequest request,
            Model model,
            ConsortiumConsoleSnapshot snapshot,
            String notice,
            String error) {
        populateCommon(ctx, request, model, "/consortium/programs", snapshot, notice, error);
        return "consortium/programs";
    }

    private String renderSettings(
            Context ctx,
            HttpServletRequest request,
            Model model,
            ConsortiumConsoleSnapshot snapshot,
            String notice,
            String error) {
        populateCommon(ctx, request, model, "/consortium/settings", snapshot, notice, error);
        return "consortium/settings";
    }

    private void populateCommon(
            Context ctx,
            HttpServletRequest request,
            Model model,
            String currentPath,
            ConsortiumConsoleSnapshot snapshot,
            String notice,
            String error) {
        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", currentPath);
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("snapshot", snapshot);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
    }

    private Context authorize(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Number id) || id.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to access the consortium console.");
        }
        long actor = id.longValue();
        DataSource ds = pools.primaryFor(tenant);
        consortiumService.requireAccess(ds, actor);
        return new Context(tenant, ds, actor);
    }

    private static ResponseEntity<byte[]> scriptAttachment(String body, String filename) {
        byte[] bytes = (body == null ? "" : body).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(filename, StandardCharsets.UTF_8)
                                .build()
                                .toString())
                .contentType(TEXT_PLAIN_UTF8)
                .contentLength(bytes.length)
                .body(bytes);
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static View seeOther(String target) {
        RedirectView view = new RedirectView(target, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static Long parseOptionalId(String raw, String fieldLabel) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long val = Long.parseLong(raw.trim());
            if (val <= 0) {
                throw new ConsortiumValidationException(fieldLabel + " must be a positive identifier.");
            }
            return val;
        } catch (NumberFormatException ex) {
            throw new ConsortiumValidationException(fieldLabel + " is invalid.");
        }
    }

    private static String noticeMessage(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "district_registered" -> "Hosted district registered and staged for provisioning.";
            case "district_staged" -> "Dry-run provisioning completed. Download the SQL Server and PowerShell scripts to deploy.";
            case "district_provisioned" -> "Live provisioning run completed and logged.";
            case "health_refreshed" -> "District database health check refreshed.";
            case "status_updated" -> "Hosted district lifecycle status updated.";
            case "blueprint_created" -> "Regional blueprint created and ready for fleet assignment.";
            case "blueprint_pushed" -> "Regional blueprint pushed to hosted district and recorded in the audit log.";
            case "program_created" -> "Shared regional program link created.";
            case "program_activated" -> "Shared regional program link activated.";
            case "program_deactivated" -> "Shared regional program link deactivated.";
            case "settings_saved" -> "Consortium settings and hosting defaults saved.";
            default -> null;
        };
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long actor) {}
}
