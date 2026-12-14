package org.hydrogen.web.substitute;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.substitute.SubstituteAccessService;
import org.hydrogen.domain.substitute.SubstituteAccessService.DeskAccess;
import org.hydrogen.domain.substitute.SubstituteModels;
import org.hydrogen.domain.substitute.SubstitutePhase2Models;
import org.hydrogen.domain.substitute.SubstitutePhase2Models.*;
import org.hydrogen.domain.substitute.SubstituteSyncAndPayrollService;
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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Web controller for Substitute Console Phase 2:
 * <ul>
 *   <li>Absence CSV import dry-run preview &amp; idempotent commit ({@code /substitutes/import},
 *       {@code /substitutes/import/preview}, {@code /substitutes/import/commit});</li>
 *   <li>Inbound signed webhook management ({@code /substitutes/webhooks}, {@code /substitutes/webhooks/settings})
 *       and HMAC-SHA256 ingestion ({@code POST /webhooks/substitutes/imports/{endpointId}});</li>
 *   <li>Payroll coverage reconciliation &amp; formula-safe CSV export ({@code /substitutes/payroll},
 *       {@code /substitutes/payroll.csv});</li>
 *   <li>End-of-Day substitute feedback dashboard &amp; acknowledgement ({@code /substitutes/feedback},
 *       {@code /substitutes/feedback/{noteId}/acknowledge}).</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class SubstitutePhase2Controller {

    private static final MediaType TEXT_CSV_UTF8 = new MediaType("text", "csv", StandardCharsets.UTF_8);

    private final TenantPoolManager pools;
    private final SubstituteAccessService access;
    private final SubstituteSyncAndPayrollService phase2;
    private final SchoolDirectory schools;

    public SubstitutePhase2Controller(
            TenantPoolManager pools,
            SubstituteAccessService access,
            SubstituteSyncAndPayrollService phase2,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.phase2 = Objects.requireNonNull(phase2, "phase2");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    // ---- 1. Absence CSV Import (/substitutes/import) ---------------------------------------------------

    @GetMapping("/substitutes/import")
    @NonStudentEndpoint(reason = "Manages staff absence CSV import presets and batch history; no student PII")
    public String importPage(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "preset", required = false, defaultValue = "frontline") String preset,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccess(ds, actor);
        List<SchoolOption> importSchools = importableSchools(ds, desk);
        if (importSchools.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to import substitute absences.");
        }
        SchoolOption selected = resolveSchool(importSchools, schoolId);
        List<ImportRunSummary> recentRuns = phase2.listRecentImportRuns(ds, actor, selected.id(), 15);

        populateImportModel(model, tenant, request, desk, importSchools, selected, preset, "",
                null, recentRuns, notice, error);
        return "substitute/import";
    }

    @PostMapping("/substitutes/import/preview")
    @NonStudentEndpoint(reason = "Runs dry-run validation of staff absence CSV before commit; no student PII")
    public String previewImport(
            @RequestParam("schoolId") long schoolId,
            @RequestParam(name = "preset", defaultValue = "frontline") String preset,
            @RequestParam(name = "csvFile", required = false) MultipartFile csvFile,
            @RequestParam(name = "csvText", required = false) String csvText,
            @RequestParam(name = "jobIdCol", required = false) String jobIdCol,
            @RequestParam(name = "teacherEmailCol", required = false) String teacherEmailCol,
            @RequestParam(name = "teacherStaffIdCol", required = false) String teacherStaffIdCol,
            @RequestParam(name = "startsOnCol", required = false) String startsOnCol,
            @RequestParam(name = "endsOnCol", required = false) String endsOnCol,
            @RequestParam(name = "spanCol", required = false) String spanCol,
            @RequestParam(name = "subFirstCol", required = false) String subFirstCol,
            @RequestParam(name = "subLastCol", required = false) String subLastCol,
            @RequestParam(name = "subEmailCol", required = false) String subEmailCol,
            @RequestParam(name = "statusCol", required = false) String statusCol,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        return handleImportPost(false, schoolId, preset, csvFile, csvText,
                new CsvColumnMapping(jobIdCol, teacherEmailCol, teacherStaffIdCol, startsOnCol, endsOnCol,
                        spanCol, subFirstCol, subLastCol, subEmailCol, statusCol),
                request, response, model);
    }

    @PostMapping("/substitutes/import/commit")
    @NonStudentEndpoint(reason = "Commits idempotent staff absence CSV rows into substitute coverage; no student PII")
    public String commitImport(
            @RequestParam("schoolId") long schoolId,
            @RequestParam(name = "preset", defaultValue = "frontline") String preset,
            @RequestParam(name = "csvFile", required = false) MultipartFile csvFile,
            @RequestParam(name = "csvText", required = false) String csvText,
            @RequestParam(name = "jobIdCol", required = false) String jobIdCol,
            @RequestParam(name = "teacherEmailCol", required = false) String teacherEmailCol,
            @RequestParam(name = "teacherStaffIdCol", required = false) String teacherStaffIdCol,
            @RequestParam(name = "startsOnCol", required = false) String startsOnCol,
            @RequestParam(name = "endsOnCol", required = false) String endsOnCol,
            @RequestParam(name = "spanCol", required = false) String spanCol,
            @RequestParam(name = "subFirstCol", required = false) String subFirstCol,
            @RequestParam(name = "subLastCol", required = false) String subLastCol,
            @RequestParam(name = "subEmailCol", required = false) String subEmailCol,
            @RequestParam(name = "statusCol", required = false) String statusCol,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        return handleImportPost(true, schoolId, preset, csvFile, csvText,
                new CsvColumnMapping(jobIdCol, teacherEmailCol, teacherStaffIdCol, startsOnCol, endsOnCol,
                        spanCol, subFirstCol, subLastCol, subEmailCol, statusCol),
                request, response, model);
    }

    private String handleImportPost(
            boolean commit,
            long schoolId,
            String preset,
            MultipartFile csvFile,
            String csvText,
            CsvColumnMapping overrides,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccess(ds, actor);
        List<SchoolOption> importSchools = importableSchools(ds, desk);
        if (importSchools.isEmpty() || !desk.can(SubstituteAccessService.PERM_IMPORT, schoolId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to import substitute absences.");
        }
        SchoolOption selected = resolveSchool(importSchools, schoolId);
        String payload = extractCsvPayload(csvFile, csvText);

        AbsenceImportResult result = null;
        String notice = null;
        String error = null;
        try {
            result = commit
                    ? phase2.commitAbsenceCsv(ds, actor, selected.id(), preset, payload, overrides)
                    : phase2.previewAbsenceCsv(ds, actor, selected.id(), preset, payload, overrides);
            if (commit) {
                notice = "Import committed (run #" + result.importRunId() + "): "
                        + result.createdCount() + " created, "
                        + result.updatedCount() + " updated, "
                        + result.unchangedCount() + " unchanged, "
                        + result.cancelledCount() + " cancelled, "
                        + result.errorCount() + " error(s).";
            } else {
                notice = "Dry-run preview complete. Review rows below before committing.";
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            error = e.getMessage();
        }

        List<ImportRunSummary> recentRuns = phase2.listRecentImportRuns(ds, actor, selected.id(), 15);
        populateImportModel(model, tenant, request, desk, importSchools, selected, preset,
                commit ? "" : payload, result, recentRuns, notice, error);
        return "substitute/import";
    }

    private void populateImportModel(
            Model model,
            TenantDescriptor tenant,
            HttpServletRequest request,
            DeskAccess desk,
            List<SchoolOption> importSchools,
            SchoolOption selected,
            String preset,
            String csvText,
            AbsenceImportResult result,
            List<ImportRunSummary> recentRuns,
            String notice,
            String error) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", selected.name());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schools", importSchools);
        model.addAttribute("schoolId", selected.id());
        model.addAttribute("preset", preset == null || preset.isBlank() ? "frontline" : preset);
        model.addAttribute("presets", SubstitutePhase2Models.IMPORT_PRESETS);
        model.addAttribute("defaultMapping", CsvColumnMapping.forPreset(preset));
        model.addAttribute("csvText", csvText == null ? "" : csvText);
        model.addAttribute("result", result);
        model.addAttribute("recentRuns", recentRuns);
        model.addAttribute("canDesk", desk.canAny(SubstituteAccessService.PERM_DESK));
        model.addAttribute("canImport", true);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
    }

    // ---- 2. Inbound Signed Webhooks (/substitutes/webhooks & /webhooks/substitutes/imports/{id}) -------

    @GetMapping("/substitutes/webhooks")
    @NonStudentEndpoint(reason = "Lists configured vendor absence webhook endpoints; no student PII")
    public String webhooksPage(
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
        DeskAccess desk = access.deskAccess(ds, actor);
        List<SchoolOption> importSchools = importableSchools(ds, desk);
        if (importSchools.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to manage substitute webhooks.");
        }
        Long scopedSchool = (schoolId != null && schoolId > 0) ? resolveSchool(importSchools, schoolId).id() : null;
        List<WebhookEndpointSummary> endpoints = phase2.listWebhookEndpoints(ds, actor, scopedSchool);
        List<ImportRunSummary> recentRuns = phase2.listRecentImportRuns(ds, actor, scopedSchool, 15).stream()
                .filter(r -> "webhook".equals(r.sourceKind()))
                .toList();

        populateWebhooksModel(model, tenant, request, desk, importSchools, scopedSchool,
                endpoints, recentRuns, null, notice, error);
        return "substitute/webhooks";
    }

    @PostMapping("/substitutes/webhooks/settings")
    @NonStudentEndpoint(reason = "Creates, rotates, or toggles vendor absence webhook endpoints; no student PII")
    public String updateWebhookSettings(
            @RequestParam("action") String action,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "vendor", required = false) String vendor,
            @RequestParam(name = "label", required = false) String label,
            @RequestParam(name = "endpointId", required = false) Long endpointId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccess(ds, actor);
        List<SchoolOption> importSchools = importableSchools(ds, desk);
        if (importSchools.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to manage substitute webhooks.");
        }

        try {
            String act = action == null ? "" : action.trim().toLowerCase(java.util.Locale.ROOT);
            if ("create".equals(act)) {
                Long normalizedSchool = (schoolId != null && schoolId > 0) ? schoolId : null;
                CreatedWebhookEndpoint created = phase2.createWebhookEndpoint(
                        ds, tenant.slug(), actor, normalizedSchool, vendor, label);
                List<WebhookEndpointSummary> endpoints = phase2.listWebhookEndpoints(ds, actor, null);
                List<ImportRunSummary> recentRuns = phase2.listRecentImportRuns(ds, actor, null, 15).stream()
                        .filter(r -> "webhook".equals(r.sourceKind())).toList();
                populateWebhooksModel(model, tenant, request, desk, importSchools, normalizedSchool,
                        endpoints, recentRuns, created,
                        "Webhook endpoint created. Copy the signing secret now; it will not be shown again.", null);
                return "substitute/webhooks";
            }
            if ("rotate".equals(act) && endpointId != null && endpointId > 0) {
                CreatedWebhookEndpoint rotated = phase2.rotateWebhookSecret(ds, tenant.slug(), actor, endpointId);
                List<WebhookEndpointSummary> endpoints = phase2.listWebhookEndpoints(ds, actor, null);
                List<ImportRunSummary> recentRuns = phase2.listRecentImportRuns(ds, actor, null, 15).stream()
                        .filter(r -> "webhook".equals(r.sourceKind())).toList();
                populateWebhooksModel(model, tenant, request, desk, importSchools, rotated.schoolId(),
                        endpoints, recentRuns, rotated,
                        "Signing secret rotated. Copy the new secret now; it will not be shown again.", null);
                return "substitute/webhooks";
            }
            if (("enable".equals(act) || "disable".equals(act)) && endpointId != null && endpointId > 0) {
                phase2.setWebhookActive(ds, actor, endpointId, "enable".equals(act));
                redirect.addAttribute("notice", "enable".equals(act) ? "Webhook endpoint enabled." : "Webhook endpoint disabled.");
                return "redirect:/substitutes/webhooks";
            }
            redirect.addAttribute("error", "Unsupported webhook action.");
            return "redirect:/substitutes/webhooks";
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
            return "redirect:/substitutes/webhooks";
        }
    }

    @PostMapping("/webhooks/substitutes/imports/{endpointId}")
    @ResponseBody
    @NonStudentEndpoint(reason = "HMAC-SHA256 authenticated vendor absence webhook ingestion; no student PII")
    public ResponseEntity<Map<String, Object>> receiveSignedWebhook(
            @PathVariable("endpointId") long endpointId,
            @RequestHeader(name = "X-Hydrogen-Timestamp", required = false) String timestampHeader,
            @RequestHeader(name = "X-Hydrogen-Signature", required = false) String signatureHeader,
            @RequestHeader(name = HttpHeaders.CONTENT_TYPE, required = false) String contentType,
            @RequestBody(required = false) byte[] rawBody,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        try {
            WebhookIngestResult res = phase2.ingestSignedWebhook(
                    ds, tenant.slug(), endpointId, timestampHeader, signatureHeader, rawBody, contentType);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("importRunId", res.importRunId());
            body.put("endpointId", res.endpointId());
            body.put("status", res.status());
            body.put("created", res.createdCount());
            body.put("updated", res.updatedCount());
            body.put("unchanged", res.unchangedCount());
            body.put("cancelled", res.cancelledCount());
            body.put("errors", res.errorCount());
            body.put("message", res.message());
            return ResponseEntity.ok(body);
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("error", e.getMessage()));
        }
    }

    private void populateWebhooksModel(
            Model model,
            TenantDescriptor tenant,
            HttpServletRequest request,
            DeskAccess desk,
            List<SchoolOption> importSchools,
            Long selectedSchoolId,
            List<WebhookEndpointSummary> endpoints,
            List<ImportRunSummary> recentRuns,
            CreatedWebhookEndpoint justCreated,
            String notice,
            String error) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", selectedSchoolId == null ? "All schools" : schoolNameFor(importSchools, selectedSchoolId));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schools", importSchools);
        model.addAttribute("selectedSchoolId", selectedSchoolId);
        model.addAttribute("districtWideImport", Boolean.TRUE.equals(desk.districtWide().get(SubstituteAccessService.PERM_IMPORT)));
        model.addAttribute("vendors", SubstitutePhase2Models.WEBHOOK_VENDORS);
        model.addAttribute("endpoints", endpoints);
        model.addAttribute("recentRuns", recentRuns);
        model.addAttribute("justCreated", justCreated);
        model.addAttribute("canDesk", desk.canAny(SubstituteAccessService.PERM_DESK));
        model.addAttribute("canImport", true);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
    }

    // ---- 3. Payroll Coverage Reconciliation & CSV Export (/substitutes/payroll & /substitutes/payroll.csv)

    @GetMapping({"/substitutes/payroll", "/substitutes/timecards"})
    @NonStudentEndpoint(reason = "Reconciles staff substitute coverage units and payroll handoff; no student PII")
    public String payrollPage(
            @RequestParam(name = "from", required = false) String fromRaw,
            @RequestParam(name = "to", required = false) String toRaw,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "vendor", required = false) String vendor,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccess(ds, actor);
        List<SchoolOption> deskSchools = deskSchools(ds, desk);
        if (deskSchools.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view substitute payroll.");
        }
        Long scopedSchool = (schoolId != null && schoolId > 0) ? resolveSchool(deskSchools, schoolId).id() : null;
        PayrollSummary summary;
        String error = null;
        try {
            summary = phase2.loadPayrollSummary(
                    ds, actor, parseOptionalDate(fromRaw), parseOptionalDate(toRaw), scopedSchool, vendor);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            error = e.getMessage();
            summary = phase2.loadPayrollSummary(ds, actor, null, null, scopedSchool, vendor);
        }

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", scopedSchool == null ? "All schools" : schoolNameFor(deskSchools, scopedSchool));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schools", deskSchools);
        model.addAttribute("selectedSchoolId", scopedSchool);
        model.addAttribute("vendors", SubstituteModels.VENDORS);
        model.addAttribute("vendorFilter", vendor == null ? "" : vendor);
        model.addAttribute("summary", summary);
        model.addAttribute("canDesk", true);
        model.addAttribute("canImport", desk.canAny(SubstituteAccessService.PERM_IMPORT));
        model.addAttribute("error", error);
        return "substitute/payroll";
    }

    @GetMapping("/substitutes/payroll.csv")
    @NonStudentEndpoint(reason = "Exports formula-safe staff substitute payroll coverage CSV; no student PII")
    public ResponseEntity<byte[]> payrollCsv(
            @RequestParam(name = "from", required = false) String fromRaw,
            @RequestParam(name = "to", required = false) String toRaw,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "vendor", required = false) String vendor,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        PayrollExportResult exported;
        try {
            exported = phase2.exportPayrollCsv(
                    ds, actor, parseOptionalDate(fromRaw), parseOptionalDate(toRaw), schoolId, vendor);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(exported.fileName(), StandardCharsets.UTF_8)
                                .build().toString())
                .contentType(TEXT_CSV_UTF8)
                .body(exported.content());
    }

    // ---- 4. End-of-Day Substitute Feedback (/substitutes/feedback) -------------------------------------

    @GetMapping("/substitutes/feedback")
    @AuditsStudentAccess(action = "viewed_sub_feedback")
    public String feedbackPage(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "from", required = false) String fromRaw,
            @RequestParam(name = "to", required = false) String toRaw,
            @RequestParam(name = "flaggedOnly", defaultValue = "false") boolean flaggedOnly,
            @RequestParam(name = "unreadOnly", defaultValue = "false") boolean unreadOnly,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccess(ds, actor);
        List<SchoolOption> deskSchools = deskSchools(ds, desk);

        LocalDate from = parseOptionalDate(fromRaw);
        LocalDate to = parseOptionalDate(toRaw);
        FeedbackDashboardView dashboard;
        try {
            dashboard = phase2.loadFeedbackDashboard(ds, actor, schoolId, from, to, flaggedOnly, unreadOnly);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName",
                (schoolId != null && schoolId > 0) ? schoolNameFor(deskSchools, schoolId)
                        : (dashboard.adminView() ? "All schools" : "My classes"));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schools", deskSchools);
        model.addAttribute("selectedSchoolId", schoolId);
        model.addAttribute("fromIso", from != null ? from.toString() : phase2.today().minusDays(14).toString());
        model.addAttribute("toIso", to != null ? to.toString() : phase2.today().toString());
        model.addAttribute("flaggedOnly", flaggedOnly);
        model.addAttribute("unreadOnly", unreadOnly);
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("canDesk", desk.canAny(SubstituteAccessService.PERM_DESK));
        model.addAttribute("canImport", desk.canAny(SubstituteAccessService.PERM_IMPORT));
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "substitute/feedback";
    }

    @PostMapping("/substitutes/feedback/{noteId}/acknowledge")
    @AuditsStudentAccess(action = "acknowledged_sub_feedback")
    public String acknowledgeFeedback(
            @PathVariable("noteId") long noteId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "flaggedOnly", defaultValue = "false") boolean flaggedOnly,
            @RequestParam(name = "unreadOnly", defaultValue = "false") boolean unreadOnly,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            phase2.acknowledgeNote(ds, actor, noteId);
            redirect.addAttribute("notice", "Substitute note marked reviewed.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        if (schoolId != null && schoolId > 0) {
            redirect.addAttribute("schoolId", schoolId);
        }
        if (flaggedOnly) {
            redirect.addAttribute("flaggedOnly", true);
        }
        if (unreadOnly) {
            redirect.addAttribute("unreadOnly", true);
        }
        return "redirect:/substitutes/feedback";
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private List<SchoolOption> importableSchools(DataSource ds, DeskAccess desk) {
        return schools.active(ds).stream()
                .filter(s -> desk.can(SubstituteAccessService.PERM_IMPORT, s.id()))
                .toList();
    }

    private List<SchoolOption> deskSchools(DataSource ds, DeskAccess desk) {
        return schools.active(ds).stream()
                .filter(s -> desk.can(SubstituteAccessService.PERM_DESK, s.id()))
                .toList();
    }

    private static SchoolOption resolveSchool(List<SchoolOption> visible, Long requestedId) {
        if (requestedId != null && requestedId > 0) {
            return visible.stream()
                    .filter(s -> s.id() == requestedId)
                    .findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "School not in scope."));
        }
        return visible.getFirst();
    }

    private static String schoolNameFor(List<SchoolOption> options, long schoolId) {
        return options.stream()
                .filter(s -> s.id() == schoolId)
                .map(SchoolOption::name)
                .findFirst()
                .orElse("School");
    }

    private static String extractCsvPayload(MultipartFile file, String pastedText) {
        if (file != null && !file.isEmpty()) {
            try {
                return new String(file.getBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalArgumentException("Could not read uploaded CSV file.", e);
            }
        }
        return pastedText == null ? "" : pastedText;
    }

    private static LocalDate parseOptionalDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Date must use YYYY-MM-DD format.");
        }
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
}
