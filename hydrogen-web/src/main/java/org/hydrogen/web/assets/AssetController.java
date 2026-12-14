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
import org.hydrogen.domain.assets.AssetInventoryService;
import org.hydrogen.domain.assets.AssetKioskService;
import org.hydrogen.domain.assets.AssetModels.*;
import org.hydrogen.domain.assets.AssetPdfService;
import org.hydrogen.domain.assets.AssetWithdrawalGuardService;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentService;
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
 * Web controller for 1:1 Devices, Chromebooks &amp; Asset Tracking Phase 1 ({@code /assets/**} and
 * {@code /students/{id}/assets/**}).
 *
 * <p>Enforces FERPA access logging ({@link AuditsStudentAccess} / {@link NonStudentEndpoint}),
 * {@code Cache-Control: private, no-store}, {@code Vary: Cookie}, zero student names in {@code <title>},
 * server-rendered Privacy Blur, {@code reach = 'none'} isolation on {@code /students/{id}/assets},
 * sub-2-second {@code .frame--focus} Barcode Kiosk JSON + form endpoints, and zero-egress PDF receipts.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "assets")
public class AssetController {

    private static final long MAX_IMPORT_BYTES = 4 * 1024 * 1024;

    private final TenantPoolManager pools;
    private final AssetAccessService access;
    private final AssetInventoryService inventory;
    private final AssetKioskService kiosk;
    private final AssetWithdrawalGuardService withdrawalGuard;
    private final AssetPdfService pdfs;
    private final StudentService students;
    private final SchoolDirectory schools;

    public AssetController(
            TenantPoolManager pools,
            AssetAccessService access,
            AssetInventoryService inventory,
            AssetKioskService kiosk,
            AssetWithdrawalGuardService withdrawalGuard,
            AssetPdfService pdfs,
            StudentService students,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.kiosk = Objects.requireNonNull(kiosk, "kiosk");
        this.withdrawalGuard = Objects.requireNonNull(withdrawalGuard, "withdrawalGuard");
        this.pdfs = Objects.requireNonNull(pdfs, "pdfs");
        this.students = Objects.requireNonNull(students, "students");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    // ---- Role-Smart Default Landing (/assets) -----------------------------------------------------------

    @GetMapping("/assets")
    @NonStudentEndpoint("Role-smart redirect into permitted Assets section; returns no student data")
    public String landing(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        DataSource ds = ds();
        long actor = requireActor(request);
        DeskAccess desk = requireDesk(ds, actor);
        if (desk.canKioskScan() && (desk.reachNoneOnly() || !desk.canWithdrawalClearance())) {
            return "redirect:/assets/scan";
        }
        if (desk.canWithdrawalClearance() && !desk.canManageCatalog()) {
            return "redirect:/assets/withdrawals";
        }
        if (desk.canKioskScan()) {
            return "redirect:/assets/scan";
        }
        if (desk.canWithdrawalClearance()) {
            return "redirect:/assets/withdrawals";
        }
        return "redirect:/assets/inventory";
    }

    // ---- Sub-2-Second Barcode Kiosk (/assets/scan, .frame--focus) ---------------------------------------

    @GetMapping("/assets/scan")
    @AuditsStudentAccess(action = "viewed_asset_kiosk")
    public String scan(
            @RequestParam(name = "mode", defaultValue = "checkout") String mode,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "sessionId", required = false) Long sessionId,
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
        List<CollectionSessionView> sessions;
        List<RecentScanRow> recentScans;
        KioskSessionTally tally;
        try {
            desk = access.requireKioskAccess(ds, actor);
            sessions = inventory.listSessions(ds, actor, schoolId);
            recentScans = kiosk.listRecentScans(ds, actor, schoolId, 25);
            tally = kiosk.loadTodayTally(ds, actor, schoolId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolHeaderName(visibleSchools, schoolId, desk.districtWide()));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("access", desk);
        model.addAttribute("mode", normalizeKioskMode(mode));
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("selectedSchoolId", schoolId != null ? schoolId
                : (visibleSchools.size() == 1 ? visibleSchools.getFirst().id() : null));
        model.addAttribute("sessions", sessions);
        model.addAttribute("selectedSessionId", sessionId != null ? sessionId
                : (sessions.isEmpty() ? null : sessions.getFirst().id()));
        model.addAttribute("recentScans", recentScans);
        model.addAttribute("tally", tally);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "assets/scan";
    }

    @GetMapping("/assets/api/lookup-borrower")
    @ResponseBody
    @AuditsStudentAccess(action = "kiosk_lookup_borrower")
    public List<BorrowerLookupResult> apiLookupBorrower(
            @RequestParam("q") String query,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        try {
            return kiosk.lookupBorrower(ds(), requireActor(request), query);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
    }

    @PostMapping(value = "/assets/api/kiosk/checkout", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    @AuditsStudentAccess(action = "kiosk_checkout_asset")
    public KioskActionResult apiCheckout(
            @RequestBody CheckoutRequest req,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        try {
            return kiosk.checkout(ds(), requireActor(request), req);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
    }

    @PostMapping(value = "/assets/api/kiosk/collect", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    @AuditsStudentAccess(action = "kiosk_return_asset")
    public KioskActionResult apiCollect(
            @RequestBody CollectionReturnRequest req,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        try {
            return kiosk.collectReturn(ds(), requireActor(request), req);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
    }

    @PostMapping(value = "/assets/api/kiosk/loaner-swap", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    @AuditsStudentAccess(action = "kiosk_loaner_swap")
    public KioskActionResult apiLoanerSwap(
            @RequestBody LoanerSwapRequest req,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        try {
            return kiosk.loanerSwap(ds(), requireActor(request), req);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
    }

    @PostMapping(value = "/assets/api/kiosk/audit", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    @NonStudentEndpoint("Physical asset location audit scan only; returns no student data")
    public KioskActionResult apiAudit(
            @RequestBody AuditScanRequest req,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        try {
            return kiosk.auditScan(ds(), requireActor(request), req);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
    }

    public record UndoBody(long assignmentId) {}

    @PostMapping(value = "/assets/api/kiosk/undo", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    @AuditsStudentAccess(action = "kiosk_undo_scan")
    public KioskActionResult apiUndo(
            @RequestBody UndoBody body,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        try {
            return kiosk.undoCheckout(ds(), requireActor(request), body == null ? 0L : body.assignmentId());
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
    }

    // ---- No-JS Progressive-Enhancement Form Fallbacks for Kiosk -----------------------------------------

    @PostMapping("/assets/scan/checkout")
    @AuditsStudentAccess(action = "kiosk_checkout_asset")
    public String formCheckout(
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "studentBarcode", required = false) String studentBarcode,
            @RequestParam("assetBarcode") String assetBarcode,
            @RequestParam(name = "assignmentKind", defaultValue = "primary_1to1") String assignmentKind,
            @RequestParam(name = "chargerIssued", defaultValue = "false") boolean chargerIssued,
            @RequestParam(name = "caseIssued", defaultValue = "false") boolean caseIssued,
            @RequestParam(name = "sessionId", required = false) Long sessionId,
            @RequestParam(name = "forceReassign", defaultValue = "false") boolean forceReassign,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = ds();
        long actor = requireActor(request);
        try {
            Long resolvedStudentId = studentId;
            if ((resolvedStudentId == null || resolvedStudentId <= 0)
                    && studentBarcode != null && !studentBarcode.isBlank()) {
                List<BorrowerLookupResult> matches = kiosk.lookupBorrower(ds, actor, studentBarcode);
                if (!matches.isEmpty()) {
                    resolvedStudentId = matches.getFirst().studentId();
                }
            }
            if (resolvedStudentId == null || resolvedStudentId <= 0) {
                redirect.addAttribute("error", "No student matched that ID.");
                return "redirect:/assets/scan?mode=checkout";
            }
            KioskActionResult res = kiosk.checkout(ds, actor, new CheckoutRequest(
                    resolvedStudentId, assetBarcode, assignmentKind, chargerIssued, caseIssued,
                    null, sessionId, forceReassign, null));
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
        return "redirect:/assets/scan?mode=checkout";
    }

    @PostMapping("/assets/scan/collect")
    @AuditsStudentAccess(action = "kiosk_return_asset")
    public String formCollect(
            @RequestParam("assetBarcode") String assetBarcode,
            @RequestParam(name = "conditionHotkey", defaultValue = "1") int conditionHotkey,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            KioskActionResult res = kiosk.collectReturn(ds(), requireActor(request),
                    new CollectionReturnRequest(assetBarcode, conditionHotkey, conditionHotkey != 2, true, notes));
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
        return "redirect:/assets/scan?mode=collection";
    }

    @PostMapping("/assets/scan/loaner-swap")
    @AuditsStudentAccess(action = "kiosk_loaner_swap")
    public String formLoanerSwap(
            @RequestParam("brokenAssetBarcode") String brokenAssetBarcode,
            @RequestParam("loanerAssetBarcode") String loanerAssetBarcode,
            @RequestParam(name = "damageCode", defaultValue = "cracked_screen") String damageCode,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            KioskActionResult res = kiosk.loanerSwap(ds(), requireActor(request),
                    new LoanerSwapRequest(brokenAssetBarcode, loanerAssetBarcode, damageCode, "moderate", null, notes));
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

    @PostMapping("/assets/scan/audit")
    @NonStudentEndpoint("Physical asset location audit form post only; returns no student data")
    public String formAudit(
            @RequestParam("assetBarcode") String assetBarcode,
            @RequestParam("schoolId") long schoolId,
            @RequestParam(name = "storageLocation", required = false) String storageLocation,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            KioskActionResult res = kiosk.auditScan(ds(), requireActor(request),
                    new AuditScanRequest(assetBarcode, schoolId, storageLocation));
            if (res.ok()) {
                redirect.addAttribute("notice", res.headline());
            } else {
                redirect.addAttribute("error", res.headline());
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        return "redirect:/assets/scan?mode=audit";
    }

    @PostMapping("/assets/scan/sessions")
    @NonStudentEndpoint("Creates a distribution or collection session container with no student PII")
    public String createSession(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("sessionKind") String sessionKind,
            @RequestParam("title") String title,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            long id = inventory.createSession(ds(), requireActor(request),
                    new CreateSessionRequest(schoolId, sessionKind, title));
            redirect.addAttribute("sessionId", id);
            redirect.addAttribute("notice", "Session created.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/assets/scan";
    }

    // ---- Inventory & Asset Detail (/assets/inventory, /assets/items/{id}) -------------------------------

    @GetMapping("/assets/inventory")
    @AuditsStudentAccess(action = "viewed_asset_inventory")
    public String inventoryPage(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "category", required = false) String category,
            @RequestParam(name = "state", required = false) String state,
            @RequestParam(name = "modelId", required = false) Long modelId,
            @RequestParam(name = "loanerPool", defaultValue = "false") boolean loanerPool,
            @RequestParam(name = "warrantySoon", defaultValue = "false") boolean warrantySoon,
            @RequestParam(name = "filter", required = false) String filterPreset,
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
        InventoryPageView page;
        boolean overdueOnly = "overdue_loaners".equalsIgnoreCase(filterPreset);
        try {
            desk = access.requireDeskAccess(ds, actor);
            page = inventory.loadInventory(ds, actor, new InventoryFilter(
                    schoolId, category, state, modelId, loanerPool, warrantySoon, overdueOnly, query));
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolHeaderName(visibleSchools, schoolId, desk.districtWide()));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("access", desk);
        model.addAttribute("page", page);
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("selectedSchoolId", schoolId);
        model.addAttribute("selectedCategory", category == null ? "" : category);
        model.addAttribute("selectedState", state == null ? "" : state);
        model.addAttribute("selectedModelId", modelId);
        model.addAttribute("loanerPoolOnly", loanerPool);
        model.addAttribute("warrantySoon", warrantySoon);
        model.addAttribute("overdueOnly", overdueOnly);
        model.addAttribute("query", query == null ? "" : query);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "assets/inventory";
    }

    @PostMapping("/assets/inventory/models")
    @NonStudentEndpoint("Creates hardware or textbook catalog model definition with no student data")
    public String createModel(
            @RequestParam("category") String category,
            @RequestParam(name = "manufacturer", required = false) String manufacturer,
            @RequestParam("modelName") String modelName,
            @RequestParam(name = "modelNumber", required = false) String modelNumber,
            @RequestParam(name = "isbn13", required = false) String isbn13,
            @RequestParam(name = "subjectArea", required = false) String subjectArea,
            @RequestParam(name = "replacementDollars", defaultValue = "0") String replacementDollars,
            @RequestParam(name = "chargerDollars", defaultValue = "0") String chargerDollars,
            @RequestParam(name = "warrantyMonths", required = false) Integer warrantyMonths,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            inventory.createModel(ds(), requireActor(request), new CreateModelRequest(
                    category, manufacturer, modelName, modelNumber, isbn13, subjectArea, true,
                    parseDollarsToCents(replacementDollars), parseDollarsToCents(chargerDollars), warrantyMonths));
            redirect.addAttribute("notice", "Model added to catalog.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/assets/inventory";
    }

    @PostMapping("/assets/inventory/items")
    @NonStudentEndpoint("Creates tracked physical asset catalog item with no student data")
    public String createAsset(
            @RequestParam("assetTag") String assetTag,
            @RequestParam(name = "serialNumber", required = false) String serialNumber,
            @RequestParam("modelId") long modelId,
            @RequestParam("homeSchoolId") long homeSchoolId,
            @RequestParam(name = "fundingSource", required = false) String fundingSource,
            @RequestParam(name = "purchaseOrderNumber", required = false) String purchaseOrderNumber,
            @RequestParam(name = "purchasedOn", required = false) String purchasedOn,
            @RequestParam(name = "warrantyExpiresOn", required = false) String warrantyExpiresOn,
            @RequestParam(name = "purchaseCostDollars", required = false) String purchaseCostDollars,
            @RequestParam(name = "loanerPool", defaultValue = "false") boolean loanerPool,
            @RequestParam(name = "conditionGrade", defaultValue = "good") String conditionGrade,
            @RequestParam(name = "storageLocation", required = false) String storageLocation,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            Integer costCents = (purchaseCostDollars == null || purchaseCostDollars.isBlank())
                    ? null : parseDollarsToCents(purchaseCostDollars);
            long id = inventory.createAsset(ds(), requireActor(request), new CreateAssetRequest(
                    assetTag, serialNumber, modelId, homeSchoolId, fundingSource, purchaseOrderNumber,
                    parseOptionalDate(purchasedOn, "Purchased on"),
                    parseOptionalDate(warrantyExpiresOn, "Warranty expires on"),
                    costCents, loanerPool, conditionGrade, storageLocation, notes));
            redirect.addAttribute("notice", "Asset " + assetTag.trim() + " added.");
            return "redirect:/assets/items/" + id;
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
            return "redirect:/assets/inventory";
        }
    }

    @PostMapping("/assets/inventory/import")
    @NonStudentEndpoint("Bulk imports physical asset catalog rows with no student data")
    public String importCsv(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("file") MultipartFile file,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        if (file == null || file.isEmpty() || file.getSize() > MAX_IMPORT_BYTES) {
            redirect.addAttribute("error", "Choose a CSV file under 4 MB.");
            return "redirect:/assets/inventory";
        }
        try {
            CsvImportResult res = inventory.importCatalogCsv(ds(), requireActor(request), schoolId, file.getBytes());
            redirect.addAttribute("notice", "Imported " + res.createdCount() + " asset(s) ("
                    + res.skippedDuplicates() + " duplicate tag(s) skipped).");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IOException | IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/assets/inventory";
    }

    @GetMapping("/assets/items/{assetId}")
    @AuditsStudentAccess(action = "viewed_asset_detail")
    public String assetDetail(
            @PathVariable("assetId") long assetId,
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
        AssetDetailView detail;
        try {
            desk = access.requireDeskAccess(ds, actor);
            detail = inventory.loadAssetDetail(ds, actor, assetId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Asset not found"));
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", detail.currentSchoolName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("access", desk);
        model.addAttribute("asset", detail);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "assets/item_detail";
    }

    @PostMapping("/assets/items/{assetId}/return")
    @AuditsStudentAccess(action = "kiosk_return_asset")
    public String returnFromDetail(
            @PathVariable("assetId") long assetId,
            @RequestParam("assetTag") String assetTag,
            @RequestParam(name = "conditionHotkey", defaultValue = "1") int conditionHotkey,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            KioskActionResult res = kiosk.collectReturn(ds(), requireActor(request),
                    new CollectionReturnRequest(assetTag, conditionHotkey, conditionHotkey != 2, true, null));
            if (res.ok()) {
                redirect.addAttribute("notice", res.headline());
            } else {
                redirect.addAttribute("error", res.headline());
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        return "redirect:/assets/items/" + assetId;
    }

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
            inventory.markLostOrStolen(ds(), requireActor(request), assetId, targetState,
                    policeReportNumber, requestMdmDisable, note);
            redirect.addAttribute("notice", "Asset marked " + targetState + ".");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/assets/items/" + assetId;
    }

    @PostMapping("/assets/items/{assetId}/recover")
    @AuditsStudentAccess(action = "recovered_asset")
    public String recoverAsset(
            @PathVariable("assetId") long assetId,
            @RequestParam(name = "conditionGrade", defaultValue = "good") String conditionGrade,
            @RequestParam(name = "note", required = false) String note,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            inventory.recoverAsset(ds(), requireActor(request), assetId, conditionGrade, note);
            redirect.addAttribute("notice", "Asset recovered and returned to stock.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        return "redirect:/assets/items/" + assetId;
    }

    // ---- Withdrawal Clearance Queue (/assets/withdrawals) -----------------------------------------------

    @GetMapping("/assets/withdrawals")
    @AuditsStudentAccess(action = "viewed_asset_withdrawal_queue")
    public String withdrawals(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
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
        ClearanceQueueView queue;
        try {
            desk = access.requireWithdrawalClearance(ds, actor);
            queue = withdrawalGuard.loadClearanceQueue(ds, actor, schoolId);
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
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "assets/withdrawals";
    }

    @GetMapping("/assets/withdrawals/{studentId}")
    @AuditsStudentAccess(action = "viewed_asset_withdrawal_detail")
    public String withdrawalDetail(
            @PathVariable("studentId") long studentId,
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
        ClearanceStudentDetailView detail;
        try {
            desk = access.requireWithdrawalClearance(ds, actor);
            detail = withdrawalGuard.loadClearanceDetail(ds, actor, studentId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found"));
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", detail.schoolName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("access", desk);
        model.addAttribute("detail", detail);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "assets/withdrawal_detail";
    }

    @PostMapping("/assets/withdrawals/{studentId}/clear")
    @AuditsStudentAccess(action = "cleared_withdrawal_asset")
    public String clearWithdrawalItem(
            @PathVariable("studentId") long studentId,
            @RequestParam("assignmentId") long assignmentId,
            @RequestParam(name = "conditionGrade", defaultValue = "good") String conditionGrade,
            @RequestParam(name = "note", required = false) String note,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            withdrawalGuard.markCleared(ds(), requireActor(request), assignmentId, conditionGrade, note);
            redirect.addAttribute("notice", "Equipment verified returned and cleared.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/assets/withdrawals/" + studentId;
    }

    @PostMapping("/assets/withdrawals/{studentId}/mark-lost")
    @AuditsStudentAccess(action = "assessed_asset_damage")
    public String markWithdrawalLost(
            @PathVariable("studentId") long studentId,
            @RequestParam("assignmentId") long assignmentId,
            @RequestParam(name = "policeReportNumber", required = false) String policeReportNumber,
            @RequestParam(name = "note", required = false) String note,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            withdrawalGuard.markLostAndAssess(ds(), requireActor(request), assignmentId, policeReportNumber, note);
            redirect.addAttribute("notice", "Equipment marked lost and replacement assessment recorded.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/assets/withdrawals/" + studentId;
    }

    // ---- District Settings (/assets/settings) -----------------------------------------------------------

    @GetMapping("/assets/settings")
    @NonStudentEndpoint("District-level asset program policy settings only; no student data")
    public String settingsPage(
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
        try {
            desk = access.requireSettingsManage(ds, actor);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", "All schools");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("access", desk);
        model.addAttribute("settings", inventory.loadSettings(ds));
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "assets/settings";
    }

    @PostMapping("/assets/settings")
    @NonStudentEndpoint("Updates district-level asset program policy settings only; no student data")
    public String updateSettings(
            @RequestParam("withdrawalGuardMode") String withdrawalGuardMode,
            @RequestParam("transferDevicePolicy") String transferDevicePolicy,
            @RequestParam("defaultLoanerDays") int defaultLoanerDays,
            @RequestParam("repairSlaDays") int repairSlaDays,
            @RequestParam(name = "adpEnabled", defaultValue = "false") boolean adpEnabled,
            @RequestParam(name = "adpAnnualIncidentsCovered", defaultValue = "1") int adpAnnualIncidentsCovered,
            @RequestParam(name = "adpDeductibleDollars", defaultValue = "0") String adpDeductibleDollars,
            @RequestParam(name = "adpAnnualFeeDollars", defaultValue = "0") String adpAnnualFeeDollars,
            @RequestParam(name = "requireAgreementBeforeCheckout", defaultValue = "false") boolean requireAgreement,
            @RequestParam(name = "feesBridgeEnabled", defaultValue = "false") boolean feesBridgeEnabled,
            @RequestParam(name = "webhookIncludeSisId", defaultValue = "false") boolean webhookIncludeSisId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        try {
            inventory.updateSettings(ds(), requireActor(request), new AssetDistrictSettings(
                    withdrawalGuardMode, transferDevicePolicy, defaultLoanerDays, repairSlaDays,
                    adpEnabled, adpAnnualIncidentsCovered,
                    parseDollarsToCents(adpDeductibleDollars), parseDollarsToCents(adpAnnualFeeDollars),
                    requireAgreement, feesBridgeEnabled, webhookIncludeSisId));
            redirect.addAttribute("notice", "Asset settings saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/assets/settings";
    }

    // ---- Student Record Assets Pivot (/students/{studentId}/assets) -------------------------------------

    @GetMapping("/students/{studentId}/assets")
    @AuditsStudentAccess(action = "viewed_student_assets")
    public String studentAssetsTab(
            @PathVariable("studentId") long studentId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        StudentAssetsTabView tab;
        try {
            tab = inventory.loadStudentAssetsTab(ds, actor, studentId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        Student student = students.find(ds, studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found"));

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("student", student);
        model.addAttribute("tab", tab);
        return "assets/student";
    }

    // ---- Zero-Egress PDF Receipts, Checklists & Clearance Slips -----------------------------------------

    @GetMapping("/assets/assignments/{assignmentId}/receipt/pdf")
    @AuditsStudentAccess(action = "downloaded_asset_receipt_pdf")
    public ResponseEntity<byte[]> checkoutReceiptPdf(
            @PathVariable("assignmentId") long assignmentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        byte[] pdf;
        try {
            pdf = pdfs.renderCheckoutReceiptPdf(pools.primaryFor(tenant), requireActor(request),
                    tenant.displayName(), assignmentId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        return pdfResponse(pdf, "asset-checkout-receipt-" + assignmentId + ".pdf");
    }

    @GetMapping("/assets/sessions/{sessionId}/checklist/pdf")
    @AuditsStudentAccess(action = "downloaded_asset_collection_checklist_pdf")
    public ResponseEntity<byte[]> collectionChecklistPdf(
            @PathVariable("sessionId") long sessionId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        byte[] pdf;
        try {
            pdf = pdfs.renderCollectionChecklistPdf(pools.primaryFor(tenant), requireActor(request),
                    tenant.displayName(), sessionId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        return pdfResponse(pdf, "asset-collection-checklist-" + sessionId + ".pdf");
    }

    @GetMapping({"/students/{studentId}/assets/clearance/pdf"})
    @AuditsStudentAccess(action = "downloaded_asset_clearance_pdf")
    public ResponseEntity<byte[]> withdrawalClearancePdfByPath(
            @PathVariable("studentId") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        return renderClearancePdfResponse(studentId, request, response);
    }

    @GetMapping("/assets/withdrawals/slip")
    @AuditsStudentAccess(action = "downloaded_asset_clearance_pdf")
    public ResponseEntity<byte[]> withdrawalClearancePdfByQuery(
            @RequestParam("student") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        return renderClearancePdfResponse(studentId, request, response);
    }

    // ---- Helpers ----------------------------------------------------------------------------------------

    private ResponseEntity<byte[]> renderClearancePdfResponse(
            long studentId, HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        byte[] pdf;
        try {
            pdf = pdfs.renderWithdrawalClearanceSlipPdf(pools.primaryFor(tenant), requireActor(request),
                    tenant.displayName(), studentId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        return pdfResponse(pdf, "asset-withdrawal-clearance-" + studentId + ".pdf");
    }

    private static ResponseEntity<byte[]> pdfResponse(byte[] bytes, String fileName) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline().filename(fileName, StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.APPLICATION_PDF)
                .body(bytes);
    }

    private DataSource ds() {
        return pools.primaryFor(TenantContext.requireCurrent());
    }

    private DeskAccess requireDesk(DataSource ds, long actor) {
        try {
            return access.requireDeskAccess(ds, actor);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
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

    private static String normalizeKioskMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "checkout";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "collection", "loaner_swap", "audit" -> raw.trim().toLowerCase(Locale.ROOT);
            default -> "checkout";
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
            throw new IllegalArgumentException("Enter a valid dollar amount (for example 35.00).");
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
