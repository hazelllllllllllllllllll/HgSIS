package org.hydrogen.web.mtss;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.mtss.MtssInboundSyncService;
import org.hydrogen.domain.mtss.MtssSyncModels.SyncHubDashboard;
import org.hydrogen.domain.mtss.MtssSyncModels.SyncPreviewResult;
import org.hydrogen.domain.mtss.MtssSyncModels.SyncSourceKind;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * District &amp; building administrator Universal Inbound Data Sync Hub ({@code /district/mtss-sync}),
 * supporting host-SIS shadow CSV/SFTP imports, universal assessment screeners, reusable mapping
 * profiles, post-sync Early Warning (EWS) recalculation, and inbound Ed-Fi / MiDataHub readiness.
 */
@Controller
@ConditionalOnDataWorkspaceRole
@RequestMapping("/district/mtss-sync")
public class MtssSyncController {

    private static final MediaType TEXT_CSV_UTF8 = new MediaType("text", "csv", StandardCharsets.UTF_8);

    private final TenantPoolManager pools;
    private final MtssInboundSyncService syncService;
    private final HomeReachService reachService;
    private final SchoolDirectory schools;

    public MtssSyncController(
            TenantPoolManager pools,
            MtssInboundSyncService syncService,
            HomeReachService reachService,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.syncService = Objects.requireNonNull(syncService, "syncService");
        this.reachService = Objects.requireNonNull(reachService, "reachService");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    @GetMapping
    @NonStudentEndpoint(reason = "District MTSS inbound data sync hub configuration, presets, and run audit history; no student PII rendered")
    public String index(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        requireSyncActor(ds);

        SyncHubDashboard dashboard = syncService.loadDashboard(ds);
        List<SchoolOption> activeSchools = schools.active(ds);

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/district/mtss-sync");
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("schools", activeSchools);
        model.addAttribute("sisExportKinds", SyncSourceKind.sisExportKinds());
        model.addAttribute("screenerKinds", SyncSourceKind.screenerKinds());
        model.addAttribute("csvKinds", SyncSourceKind.csvImportableKinds());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "mtss/sync_hub";
    }

    @PostMapping("/import")
    @AuditsStudentAccess(action = "mtss_inbound_sync_import")
    public String importCsv(
            @RequestParam("file") MultipartFile file,
            @RequestParam("sourceKind") String sourceKindKey,
            @RequestParam(name = "dryRun", defaultValue = "false") boolean dryRun,
            @RequestParam(name = "recalculateEws", defaultValue = "false") boolean recalculateEws,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireSyncActor(ds);

        SyncSourceKind kind = SyncSourceKind.fromDbValue(sourceKindKey).orElse(null);
        if (kind == null || !kind.isCsvImportable()) {
            redirect.addAttribute("error", "Choose a supported CSV sync preset before uploading.");
            return "redirect:/district/mtss-sync";
        }
        if (file == null || file.isEmpty()) {
            redirect.addAttribute("error", "Choose a CSV file to upload.");
            return "redirect:/district/mtss-sync";
        }

        try {
            SyncPreviewResult result = syncService.runCsvImport(
                    ds,
                    actorId,
                    kind,
                    file.getOriginalFilename(),
                    file.getInputStream(),
                    dryRun,
                    recalculateEws,
                    schoolId);
            redirect.addFlashAttribute("previewResult", result);
            if (dryRun) {
                redirect.addAttribute("notice", "Dry-run preview finished for \"" + result.sourceLabel()
                        + "\": " + result.rowsMatched() + " matched, " + result.rowsSkipped()
                        + " skipped. No student records were changed.");
            } else {
                String ewsNote = result.ewsRecalculated() ? " Early Warning (EWS) snapshots were refreshed." : "";
                redirect.addAttribute("notice", "Imported \"" + result.sourceLabel() + "\": "
                        + result.rowsUpserted() + " saved, " + result.rowsSkipped() + " skipped." + ewsNote);
            }
        } catch (IllegalArgumentException | IOException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/district/mtss-sync";
    }

    @PostMapping("/profiles")
    @NonStudentEndpoint(reason = "Saves a reusable column-mapping profile for MTSS inbound CSV sync; no student data")
    public String saveProfile(
            @RequestParam("profileName") String profileName,
            @RequestParam("sourceKind") String sourceKindKey,
            @RequestParam(name = "mappingJson", required = false) String mappingJson,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireSyncActor(ds);

        SyncSourceKind kind = SyncSourceKind.fromDbValue(sourceKindKey).orElse(null);
        if (kind == null) {
            redirect.addAttribute("error", "Choose a valid sync source preset.");
            return "redirect:/district/mtss-sync";
        }
        try {
            var saved = syncService.saveProfile(ds, actorId, profileName, kind, mappingJson);
            redirect.addAttribute("notice", "Saved mapping profile \"" + saved.profileName() + "\".");
        } catch (IllegalArgumentException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/district/mtss-sync";
    }

    @PostMapping("/recalculate-ews")
    @AuditsStudentAccess(action = "mtss_sync_recalculate_ews")
    public String recalculateEws(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireSyncActor(ds);

        try {
            int refreshed = syncService.recalculateEwsForDistrict(ds, actorId, schoolId);
            redirect.addAttribute("notice", "Recalculated Early Warning (EWS) snapshots for "
                    + refreshed + " active student" + (refreshed == 1 ? "." : "s."));
        } catch (RuntimeException ex) {
            redirect.addAttribute("error", "We couldn't refresh Early Warning snapshots right now. " + ex.getMessage());
        }
        return "redirect:/district/mtss-sync";
    }

    @GetMapping("/templates/{kind}.csv")
    @NonStudentEndpoint(reason = "Downloads a synthetic sample CSV template with column headers; no student data")
    public ResponseEntity<byte[]> downloadTemplate(
            @PathVariable("kind") String kindKey,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        requireSyncActor(ds);

        String cleanKey = kindKey == null ? "" : kindKey.replaceAll("(?i)\\.csv$", "");
        SyncSourceKind kind = SyncSourceKind.fromDbValue(cleanKey).orElse(null);
        if (kind == null || !kind.isCsvImportable()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Sample CSV template not found.");
        }

        byte[] payload = syncService.sampleCsvFor(kind).getBytes(StandardCharsets.UTF_8);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(TEXT_CSV_UTF8);
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename("mtss-" + kind.dbValue() + "-sample.csv", StandardCharsets.UTF_8)
                .build());
        headers.setCacheControl("private, no-store");
        headers.add(HttpHeaders.VARY, "Cookie");
        headers.set("X-Content-Type-Options", "nosniff");
        return ResponseEntity.ok().headers(headers).body(payload);
    }

    private long requireSyncActor(DataSource ds) {
        AuthUser user = TemplateSecurity.currentUser();
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to open the MTSS Data Sync Hub.");
        }
        HomeReach reach = reachService.reachOf(ds, user.userId());
        if (!reach.hasPermission("mtss.sync_manage") && !reach.hasPermission("district.settings")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "We can't open the MTSS Data Sync Hub for your account. Ask a district admin for access.");
        }
        return user.userId();
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.addHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }
}
