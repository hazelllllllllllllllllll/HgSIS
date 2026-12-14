package org.hydrogen.web.assets;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.assets.AssetAccessService;
import org.hydrogen.domain.assets.AssetAccessService.DeskAccess;
import org.hydrogen.domain.assets.AssetMdmSyncService;
import org.hydrogen.domain.assets.AssetMdmSyncService.CsvExportResult;
import org.hydrogen.domain.assets.AssetPhase2Models.*;
import org.hydrogen.domain.assets.AssetRepairService;
import org.hydrogen.domain.assets.AssetRepairService.TechnicianOption;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Web controller for 1:1 Devices, Chromebooks &amp; Asset Tracking Phase 2:
 * <ul>
 *   <li>1-Click Loaner-Swap &amp; Swap-Back kiosk actions (form + JSON);</li>
 *   <li>Repair Ticket Queue &amp; Vendor RMA workbench ({@code /assets/repairs/**});</li>
 *   <li>Damage Assessment wired to live {@code FeesAssetFeeBridge} with graceful offline settlement fallback;</li>
 *   <li>Lost/Stolen marking emitting FERPA-minimized device-only outbound webhooks;</li>
 *   <li>MDM Sync Console ({@code /assets/sync/**}) with write-only encrypted credentials, dry-run diff preview,
 *       idempotent commit, formula-safe CSV export, and webhook delivery audit.</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class AssetPhase2Controller {

    private static final long MAX_SYNC_CSV_BYTES = 8 * 1024 * 1024;

    private final TenantPoolManager pools;
    private final AssetAccessService access;
    private final AssetRepairService repairs;
    private final AssetMdmSyncService mdmSync;
    private final SchoolDirectory schools;

    public AssetPhase2Controller(
            TenantPoolManager pools,
            AssetAccessService access,
            AssetRepairService repairs,
            AssetMdmSyncService mdmSync,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.repairs = Objects.requireNonNull(repairs, "repairs");
        this.mdmSync = Objects.requireNonNull(mdmSync, "mdmSync");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    // ---- 1. Kiosk 1-Click Loaner-Swap & Swap-Back -------------------------------------------------------

    @PostMapping("/assets/scan/loaner-swap")
    @AuditsStudentAccess(action = "kiosk_loaner_swap")
    public String formLoanerSwap(
            @RequestParam("brokenAssetBarcode") String brokenAssetBarcode,
            @RequestParam("loanerAssetBarcode") String loanerAssetBarcode,
            @RequestParam(name = "damageCode", defaultValue = "cracked_screen") String damageCode,
            @RequestParam(name = "severity", defaultValue = "moderate") String severity,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            LoanerSwapResult res = repairs.loanerSwap(ds(), requireActor(request),
                    new LoanerSwapRequest(brokenAssetBarcode, loanerAssetBarcode, damageCode, severity, null, notes));
            if (res.ok()) {
                redirect.addAttribute("notice", res.headline());
            } else {
                redirect.addAttribute("error", res.headline());
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/assets/scan?mode=loaner_swap";
    }

    @PostMapping("/assets/scan/swap-back")
    @AuditsStudentAccess(action = "kiosk_loaner_swap_back")
    public String formSwapBack(
            @RequestParam(name = "repairTicketId", required = false) Long repairTicketId,
            @RequestParam(name = "primaryAssetBarcode", required = false) String primaryAssetBarcode,
            @RequestParam(name = "loanerAssetBarcode", required = false) String loanerAssetBarcode,
            @RequestParam(name = "resolutionNotes", required = false) String resolutionNotes,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            LoanerSwapBackResult res = repairs.swapBack(
                    ds(), requireActor(request), repairTicketId, primaryAssetBarcode, loanerAssetBarcode, resolutionNotes);
            if (res.ok()) {
                redirect.addAttribute("notice", res.headline());
            } else {
                redirect.addAttribute("error", res.headline());
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        if ("ticket".equals(returnTo) && repairTicketId != null && repairTicketId > 0) {
            return "redirect:/assets/repairs/" + repairTicketId;
        }
        return "redirect:/assets/scan?mode=loaner_swap";
    }

    public record ApiSwapBackBody(
            Long repairTicketId,
            String primaryAssetBarcode,
            String loanerAssetBarcode,
            String resolutionNotes) {}

    @PostMapping(value = "/assets/api/kiosk/swap-back", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    @AuditsStudentAccess(action = "kiosk_loaner_swap_back")
    public LoanerSwapBackResult apiSwapBack(
            @RequestBody ApiSwapBackBody body,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        try {
            return repairs.swapBack(
                    ds(),
                    requireActor(request),
                    body == null ? null : body.repairTicketId(),
                    body == null ? null : body.primaryAssetBarcode(),
                    body == null ? null : body.loanerAssetBarcode(),
                    body == null ? null : body.resolutionNotes());
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
    }

    // ---- 2. Repair Ticket Queue, Vendor RMA & Damage Assessment -----------------------------------------

    @GetMapping("/assets/repairs")
    @AuditsStudentAccess(action = "viewed_asset_repairs")
    public String repairsQueue(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "bucket", defaultValue = "open") String bucket,
            @RequestParam(name = "filter", required = false) String filterAlias,
            @RequestParam(name = "damageCode", required = false) String damageCode,
            @RequestParam(name = "severity", required = false) String severity,
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        String effectiveBucket = (filterAlias != null && !filterAlias.isBlank()) ? filterAlias : bucket;
        DeskAccess desk;
        RepairQueueView queue;
        try {
            desk = access.requireRepairsManage(ds, actor);
            queue = repairs.loadRepairQueue(ds, actor, new RepairFilter(
                    schoolId, effectiveBucket, damageCode, severity, query));
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolHeaderName(visibleSchools, schoolId, desk.districtWide()));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("access", desk);
        model.addAttribute("queue", queue);
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("selectedSchoolId", schoolId);
        model.addAttribute("bucket", normalizeBucket(effectiveBucket));
        model.addAttribute("selectedDamageCode", damageCode == null ? "" : damageCode);
        model.addAttribute("selectedSeverity", severity == null ? "" : severity);
        model.addAttribute("query", query == null ? "" : query);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "assets/repairs";
    }

    @PostMapping("/assets/repairs")
    @AuditsStudentAccess(action = "created_asset_repair")
    public String openRepair(
            @RequestParam(name = "assetBarcode", required = false) String assetBarcode,
            @RequestParam(name = "assetId", required = false) Long assetId,
            @RequestParam(name = "damageCode", defaultValue = "cracked_screen") String damageCode,
            @RequestParam(name = "severity", defaultValue = "moderate") String severity,
            @RequestParam(name = "diagnosisNotes", required = false) String diagnosisNotes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            long id = repairs.openRepairTicket(ds(), requireActor(request),
                    new OpenRepairRequest(assetBarcode, assetId, damageCode, severity, diagnosisNotes));
            redirect.addAttribute("notice", "Repair ticket opened.");
            return "redirect:/assets/repairs/" + id;
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
            return "redirect:/assets/repairs";
        }
    }

    @GetMapping("/assets/repairs/{ticketId}")
    @AuditsStudentAccess(action = "viewed_asset_repair_detail")
    public String repairDetail(
            @PathVariable("ticketId") long ticketId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        DeskAccess desk;
        RepairTicketDetail detail;
        List<TechnicianOption> technicians;
        try {
            desk = access.requireRepairsManage(ds, actor);
            detail = repairs.loadRepairDetail(ds, actor, ticketId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Repair ticket not found"));
            technicians = repairs.listTechnicians(ds, actor, detail.schoolId());
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", detail.schoolName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("access", desk);
        model.addAttribute("ticket", detail);
        model.addAttribute("technicians", technicians);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "assets/repair_detail";
    }

    @PostMapping("/assets/repairs/{ticketId}/status")
    @AuditsStudentAccess(action = "updated_asset_repair")
    public String updateRepairStatus(
            @PathVariable("ticketId") long ticketId,
            @RequestParam("status") String status,
            @RequestParam(name = "damageCode", required = false) String damageCode,
            @RequestParam(name = "severity", required = false) String severity,
            @RequestParam(name = "assignedTechUserId", required = false) Long assignedTechUserId,
            @RequestParam(name = "vendorName", required = false) String vendorName,
            @RequestParam(name = "rmaNumber", required = false) String rmaNumber,
            @RequestParam(name = "sentToVendorOn", required = false) String sentToVendorOn,
            @RequestParam(name = "returnedFromVendorOn", required = false) String returnedFromVendorOn,
            @RequestParam(name = "diagnosisNotes", required = false) String diagnosisNotes,
            @RequestParam(name = "resolutionNotes", required = false) String resolutionNotes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            repairs.updateRepairTicket(ds(), requireActor(request), ticketId, new UpdateRepairRequest(
                    status,
                    damageCode,
                    severity,
                    assignedTechUserId,
                    vendorName,
                    rmaNumber,
                    parseOptionalDate(sentToVendorOn, "Sent to vendor"),
                    parseOptionalDate(returnedFromVendorOn, "Returned from vendor"),
                    diagnosisNotes,
                    resolutionNotes));
            redirect.addAttribute("notice", "Repair ticket saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/assets/repairs/" + ticketId;
    }

    @PostMapping("/assets/repairs/{ticketId}/damage")
    @AuditsStudentAccess(action = "assessed_asset_damage")
    public String assessDamage(
            @PathVariable("ticketId") long ticketId,
            @RequestParam(name = "assessmentReason", required = false) String assessmentReason,
            @RequestParam("coverageType") String coverageType,
            @RequestParam(name = "policeReportNumber", required = false) String policeReportNumber,
            @RequestParam(name = "assessedDollars", defaultValue = "0.00") String assessedDollars,
            @RequestParam(name = "waivedDollars", defaultValue = "0.00") String waivedDollars,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            DamageAssessmentView saved = repairs.assessDamage(ds(), requireActor(request), ticketId,
                    new AssessDamageRequest(
                            assessmentReason,
                            coverageType,
                            policeReportNumber,
                            parseDollarsToCents(assessedDollars),
                            parseDollarsToCents(waivedDollars),
                            notes));
            if ("posted_to_fees".equals(saved.feeSyncStatus())) {
                redirect.addAttribute("notice",
                        "Damage assessment saved and posted to student account (CHG-" + saved.externalFeeChargeId() + ").");
            } else {
                redirect.addAttribute("notice", "Damage assessment saved.");
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/assets/repairs/" + ticketId;
    }

    @PostMapping("/assets/repairs/{ticketId}/damage/{assessmentId}/settle")
    @AuditsStudentAccess(action = "settled_asset_damage")
    public String settleDamage(
            @PathVariable("ticketId") long ticketId,
            @PathVariable("assessmentId") long assessmentId,
            @RequestParam("action") String action,
            @RequestParam(name = "note", required = false) String note,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            DamageAssessmentView updated = repairs.settleDamageAssessment(
                    ds(), requireActor(request), ticketId, assessmentId, action, note);
            redirect.addAttribute("notice", "waived".equals(updated.feeSyncStatus())
                    ? "Damage charge waived." : "Damage charge marked paid offline.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/assets/repairs/" + ticketId;
    }

    // ---- 3. Lost / Stolen Marking (FERPA-Minimized Device-Only Webhook) ---------------------------------

    @PostMapping("/assets/items/{assetId}/lost-stolen")
    @AuditsStudentAccess(action = "marked_asset_lost_or_stolen")
    public String markLostOrStolen(
            @PathVariable("assetId") long assetId,
            @RequestParam("targetState") String targetState,
            @RequestParam(name = "policeReportNumber", required = false) String policeReportNumber,
            @RequestParam(name = "requestMdmDisable", defaultValue = "false") boolean requestMdmDisable,
            @RequestParam(name = "confirmed", defaultValue = "false") boolean confirmed,
            @RequestParam(name = "note", required = false) String note,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        if (!confirmed) {
            redirect.addAttribute("error", "Confirm that this device is lost or stolen before submitting.");
            return "redirect:/assets/items/" + assetId;
        }
        try {
            var deliveries = repairs.markLostOrStolen(ds(), requireActor(request), assetId, targetState,
                    policeReportNumber, requestMdmDisable, note);
            String msg = "Asset marked " + targetState + "."
                    + (deliveries.isEmpty() ? "" : " Queued " + deliveries.size() + " outbound webhook delivery(s).");
            redirect.addAttribute("notice", msg);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/assets/items/" + assetId;
    }

    // ---- 4. MDM Sync Console, Dry-Run Preview, Idempotent Commit, CSV Export & Webhook Audit ------------

    @GetMapping("/assets/sync")
    @NonStudentEndpoint("MDM sync console, profiles, dry-run diff preview, and device-only webhook audit; returns no student PII")
    public String syncConsole(
            @RequestParam(name = "tab", defaultValue = "profiles") String tab,
            @RequestParam(name = "batchId", required = false) Long batchId,
            @RequestParam(name = "actionFilter", defaultValue = "all") String actionFilter,
            @RequestParam(name = "eventType", required = false) String eventType,
            @RequestParam(name = "webhookStatus", required = false) String webhookStatus,
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        DeskAccess desk;
        SyncConsoleKpis kpis;
        List<SyncProfileView> profiles;
        List<SyncBatchHistoryRow> batches;
        MdmSyncPreview activePreview = null;
        List<LostStolenWebhookRow> webhooks;
        WebhookAuditKpis webhookKpis;
        try {
            desk = access.requireMdmSync(ds, actor);
            kpis = mdmSync.loadConsoleKpis(ds, actor);
            profiles = mdmSync.listProfiles(ds, actor);
            batches = mdmSync.listBatchHistory(ds, actor, 30);
            if (batchId != null && batchId > 0) {
                activePreview = mdmSync.loadBatchPreview(ds, actor, batchId, actionFilter).orElse(null);
            }
            webhooks = repairs.listAssetWebhooks(ds, actor, eventType, webhookStatus, query, 50);
            webhookKpis = repairs.loadWebhookAuditKpis(ds, actor);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", desk.districtWide() ? "All schools"
                : (visibleSchools.size() == 1 ? visibleSchools.getFirst().name() : "Assigned schools"));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("access", desk);
        model.addAttribute("tab", normalizeSyncTab(tab, activePreview != null));
        model.addAttribute("kpis", kpis);
        model.addAttribute("profiles", profiles);
        model.addAttribute("batches", batches);
        model.addAttribute("preview", activePreview);
        model.addAttribute("actionFilter", actionFilter == null ? "all" : actionFilter);
        model.addAttribute("webhooks", webhooks);
        model.addAttribute("webhookKpis", webhookKpis);
        model.addAttribute("eventType", eventType == null ? "" : eventType);
        model.addAttribute("webhookStatus", webhookStatus == null ? "" : webhookStatus);
        model.addAttribute("query", query == null ? "" : query);
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "assets/sync";
    }

    @PostMapping("/assets/sync/profiles/{profileId}")
    @NonStudentEndpoint("Updates MDM sync profile settings and write-only encrypted credentials; no student data")
    public String saveSyncProfile(
            @PathVariable("profileId") long profileId,
            @RequestParam("displayName") String displayName,
            @RequestParam("mdmPlatform") String mdmPlatform,
            @RequestParam(name = "transportProviderId", required = false) String transportProviderId,
            @RequestParam(name = "credentialsPlaintext", required = false) String credentialsPlaintext,
            @RequestParam(name = "clearCredentials", defaultValue = "false") boolean clearCredentials,
            @RequestParam(name = "columnMappingJson", required = false) String columnMappingJson,
            @RequestParam(name = "optionsJson", required = false) String optionsJson,
            @RequestParam(name = "scheduleCron", required = false) String scheduleCron,
            @RequestParam(name = "autoCreateMissingAssets", defaultValue = "false") boolean autoCreateMissingAssets,
            @RequestParam(name = "enableDisableOnLostStolen", defaultValue = "false") boolean enableDisableOnLostStolen,
            @RequestParam(name = "active", defaultValue = "false") boolean active,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        try {
            mdmSync.updateProfile(
                    pools.primaryFor(tenant),
                    tenant.slug(),
                    requireActor(request),
                    profileId,
                    new SaveSyncProfileRequest(
                            displayName, mdmPlatform, transportProviderId,
                            credentialsPlaintext, clearCredentials,
                            columnMappingJson, optionsJson, scheduleCron,
                            autoCreateMissingAssets, enableDisableOnLostStolen, active));
            redirect.addAttribute("notice", "Sync profile updated.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/assets/sync?tab=profiles";
    }

    @PostMapping("/assets/sync/preview")
    @NonStudentEndpoint("Uploads MDM CSV into non-mutating dry-run diff preview batch; no student data")
    public String previewSyncCsv(
            @RequestParam("profileId") long profileId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam("file") MultipartFile file,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        if (file == null || file.isEmpty() || file.getSize() > MAX_SYNC_CSV_BYTES) {
            redirect.addAttribute("error", "Choose a CSV file under 8 MB.");
            return "redirect:/assets/sync?tab=profiles";
        }
        try {
            MdmSyncPreview preview = mdmSync.previewCsvSync(
                    ds(), requireActor(request), profileId, schoolId,
                    file.getOriginalFilename(), file.getBytes());
            redirect.addAttribute("tab", "batches");
            redirect.addAttribute("batchId", preview.batchId());
            redirect.addAttribute("notice", "Dry-run preview created (" + preview.totalRows() + " row(s) analyzed; zero assets modified yet).");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IOException | IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/assets/sync";
    }

    @PostMapping("/assets/sync/commit")
    @NonStudentEndpoint("Idempotently commits a dry-run MDM sync preview batch into dbo.assets; no student data")
    public String commitSyncBatch(
            @RequestParam("batchId") long batchId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            MdmSyncCommitResult result = mdmSync.commitSyncBatch(ds(), requireActor(request), batchId);
            redirect.addAttribute("tab", "batches");
            redirect.addAttribute("batchId", batchId);
            redirect.addAttribute("notice", result.alreadyCommitted()
                    ? "Sync batch #" + batchId + " was already committed."
                    : "Sync batch #" + batchId + " committed (" + result.updatedCount() + " updated, "
                            + result.createdCount() + " created, " + result.skippedLockedCount() + " locked skipped).");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/assets/sync";
    }

    @PostMapping("/assets/sync/batches/{batchId}/cancel")
    @NonStudentEndpoint("Cancels a dry-run MDM sync preview batch; no student data")
    public String cancelSyncBatch(
            @PathVariable("batchId") long batchId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            mdmSync.cancelSyncBatch(ds(), requireActor(request), batchId);
            redirect.addAttribute("tab", "batches");
            redirect.addAttribute("notice", "Dry-run preview batch #" + batchId + " cancelled.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/assets/sync";
    }

    @GetMapping("/assets/sync/export.csv")
    @NonStudentEndpoint("Exports formula-safe MDM device annotation CSV with opaque student numbers only")
    public ResponseEntity<byte[]> exportSyncCsv(
            @RequestParam(name = "profileId", required = false) Long profileId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        CsvExportResult exported;
        try {
            exported = mdmSync.exportCustodyCsv(ds(), requireActor(request), profileId, schoolId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(exported.filename(), StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.parseMediaType("text/csv; charset=utf-8"))
                .body(exported.csvBytes());
    }

    @PostMapping("/assets/sync/webhooks/{deliveryId}/retry")
    @NonStudentEndpoint("Re-queues a failed device-only asset webhook delivery; no student data")
    public String retryAssetWebhook(
            @PathVariable("deliveryId") long deliveryId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            repairs.retryAssetWebhook(ds(), requireActor(request), deliveryId);
            redirect.addAttribute("tab", "webhooks");
            redirect.addAttribute("notice", "Webhook delivery #" + deliveryId + " queued for retry.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("tab", "webhooks");
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/assets/sync";
    }

    // ---- Helpers ----------------------------------------------------------------------------------------

    private DataSource ds() {
        return pools.primaryFor(TenantContext.requireCurrent());
    }

    private List<SchoolOption> visibleSchools(DataSource ds, DeskAccess desk) {
        return schools.active(ds).stream()
                .filter(s -> desk.allowsSchool(s.id()))
                .toList();
    }

    private static String schoolHeaderName(List<SchoolOption> visible, Long selectedSchoolId, boolean districtWide) {
        if (selectedSchoolId != null) {
            return visible.stream()
                    .filter(s -> s.id() == selectedSchoolId)
                    .map(SchoolOption::name)
                    .findFirst()
                    .orElse("Selected school");
        }
        return districtWide ? "All schools" : (visible.size() == 1 ? visible.getFirst().name() : "Assigned schools");
    }

    private static String normalizeBucket(String raw) {
        if (raw == null || raw.isBlank()) {
            return "open";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "awaiting_parts", "repaired_ready", "pending_assessment", "closed", "backlog", "all" ->
                    raw.trim().toLowerCase(Locale.ROOT);
            default -> "open";
        };
    }

    private static String normalizeSyncTab(String raw, boolean hasBatch) {
        if (raw == null || raw.isBlank()) {
            return hasBatch ? "batches" : "profiles";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "batches", "webhooks" -> raw.trim().toLowerCase(Locale.ROOT);
            default -> "profiles";
        };
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static long requireActor(HttpServletRequest request) {
        var user = TemplateSecurity.currentUser();
        if (user != null) {
            return user.userId();
        }
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in required");
    }

    private static String requestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String qs = request.getQueryString();
        return (qs == null || qs.isBlank()) ? uri : uri + "?" + qs;
    }

    private static int parseDollarsToCents(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            BigDecimal bd = new BigDecimal(raw.replace("$", "").replace(",", "").trim());
            if (bd.signum() < 0) {
                throw new IllegalArgumentException("Amount cannot be negative.");
            }
            return bd.movePointRight(2).intValueExact();
        } catch (NumberFormatException | ArithmeticException e) {
            throw new IllegalArgumentException("Enter a valid dollar amount (for example 45.00).");
        }
    }

    private static LocalDate parseOptionalDate(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(label + " must be YYYY-MM-DD.");
        }
    }
}
