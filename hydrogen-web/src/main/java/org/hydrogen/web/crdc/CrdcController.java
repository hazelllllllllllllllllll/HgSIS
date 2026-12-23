package org.hydrogen.web.crdc;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.crdc.CrdcAccessService;
import org.hydrogen.domain.crdc.CrdcModels;
import org.hydrogen.domain.crdc.CrdcModels.CreateCrdcRunRequest;
import org.hydrogen.domain.crdc.CrdcModels.CrdcAccessDeniedException;
import org.hydrogen.domain.crdc.CrdcModels.CrdcAccessScope;
import org.hydrogen.domain.crdc.CrdcModels.CrdcCrossTabPack;
import org.hydrogen.domain.crdc.CrdcModels.CrdcExportPack;
import org.hydrogen.domain.crdc.CrdcModels.CrdcImmutableRunException;
import org.hydrogen.domain.crdc.CrdcModels.CrdcModule;
import org.hydrogen.domain.crdc.CrdcModels.CrdcModuleTable;
import org.hydrogen.domain.crdc.CrdcModels.CrdcRunDetail;
import org.hydrogen.domain.crdc.CrdcModels.CrdcRunSummary;
import org.hydrogen.domain.crdc.CrdcModels.CrdcValidationException;
import org.hydrogen.domain.crdc.CrdcModels.FederalRaceEthnicity;
import org.hydrogen.domain.crdc.CrdcModels.SchoolOption;
import org.hydrogen.domain.crdc.CrdcModels.SchoolYearOption;
import org.hydrogen.domain.crdc.CrdcModels.SuppressionStatus;
import org.hydrogen.domain.crdc.CrdcSubmissionService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Web controller for the Biennial Federal Civil Rights Data Collection (CRDC) Workbench ({@code /crdc/**}, {@code V091}).
 *
 * <p>Security &amp; FERPA invariants:
 * <ul>
 *   <li>Controller and every handler carry {@link AuditsStudentAccess} with {@code action = "crdc_reporting"}.</li>
 *   <li>Every response sets {@code Cache-Control: private, no-store} and {@code Vary: Cookie}.</li>
 *   <li>All POST mutations require Spring Security CSRF tokens and {@code crdc.manage} permission.</li>
 *   <li>Raw (unsuppressed) cell previews require {@code crdc.manage}; {@code crdc.view}-only users see
 *       suppressed counts only and receive {@code 403 Forbidden} when requesting raw counts or ZIP export.</li>
 *   <li>ZIP export returns {@code application/zip} with deterministic {@code X-Content-SHA256} checksum header.</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "crdc_reporting")
public class CrdcController {

    private static final DateTimeFormatter UTC_TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy HH:mm 'UTC'", Locale.US);
    private static final MediaType APPLICATION_ZIP = MediaType.parseMediaType("application/zip");

    private final TenantPoolManager pools;
    private final CrdcAccessService accessService;
    private final CrdcSubmissionService submissionService;

    public CrdcController(
            TenantPoolManager pools,
            CrdcAccessService accessService,
            CrdcSubmissionService submissionService) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.submissionService = Objects.requireNonNull(submissionService, "submissionService");
    }

    // ---- CRDC Workbench Index (/crdc) ----------------------------------------------------------------------

    @GetMapping("/crdc")
    @AuditsStudentAccess(action = "crdc_reporting")
    public String index(
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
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

        CrdcAccessScope scope;
        List<CrdcRunSummary> runs;
        try {
            scope = accessService.requireAnyView(ds, actor);
            runs = submissionService.listRuns(ds, actor, schoolYearId, schoolId);
        } catch (CrdcAccessDeniedException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        List<SchoolYearOption> schoolYears = accessService.listSchoolYears(ds);
        List<SchoolOption> schools = accessService.listAccessibleSchools(ds, scope);
        long defaultYearId = schoolYearId != null && schoolYearId > 0
                ? schoolYearId
                : (schoolYears.isEmpty() ? 0L : schoolYears.getFirst().id());
        String defaultCycle = schoolYears.isEmpty() ? "2025-26" : schoolYears.getFirst().name();

        long finalizedCount = runs.stream().filter(CrdcRunSummary::isFinalized).count();
        long draftOrPreviewCount = runs.size() - finalizedCount;
        long totalSuppressedAcrossRuns = runs.stream().mapToLong(CrdcRunSummary::suppressedCellCount).sum();

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", resolveScopeBannerName(schools, schoolId));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("scope", scope);
        model.addAttribute("runs", runs);
        model.addAttribute("schoolYears", schoolYears);
        model.addAttribute("schools", schools);
        model.addAttribute("selectedSchoolYearId", schoolYearId);
        model.addAttribute("selectedSchoolId", schoolId);
        model.addAttribute("defaultSchoolYearId", defaultYearId);
        model.addAttribute("defaultCycleCode", defaultCycle);
        model.addAttribute("defaultThreshold", CrdcModels.DEFAULT_SUPPRESSION_THRESHOLD);
        model.addAttribute("totalRuns", runs.size());
        model.addAttribute("finalizedCount", finalizedCount);
        model.addAttribute("draftOrPreviewCount", draftOrPreviewCount);
        model.addAttribute("totalSuppressedAcrossRuns", totalSuppressedAcrossRuns);
        model.addAttribute("notice", blankToNull(notice));
        model.addAttribute("error", blankToNull(error));
        return "crdc/index";
    }

    // ---- Create Draft CRDC Run (POST /crdc/runs) -----------------------------------------------------------

    @PostMapping("/crdc/runs")
    @AuditsStudentAccess(action = "crdc_reporting")
    public String createRun(
            @RequestParam(name = "schoolYearId") long schoolYearId,
            @RequestParam(name = "crdcCycleCode") String crdcCycleCode,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "suppressionThreshold", required = false) Integer suppressionThreshold,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        try {
            Long normalizedSchoolId = (schoolId == null || schoolId <= 0) ? null : schoolId;
            CrdcRunDetail created = submissionService.createDraftRun(
                    ds,
                    actor,
                    new CreateCrdcRunRequest(schoolYearId, crdcCycleCode, normalizedSchoolId, suppressionThreshold));
            redirect.addAttribute(
                    "notice",
                    "CRDC snapshot run #" + created.run().id() + " generated across all 5 modules ("
                            + created.run().suppressedCellCount() + " suppressed cells).");
            return "redirect:/crdc/runs/" + created.run().id();
        } catch (CrdcAccessDeniedException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
            return "redirect:/crdc";
        }
    }

    // ---- CRDC Run Detail (GET /crdc/runs/{id}) -------------------------------------------------------------

    @GetMapping("/crdc/runs/{id}")
    @AuditsStudentAccess(action = "crdc_reporting")
    public String runDetail(
            @PathVariable("id") long runId,
            @RequestParam(name = "module", required = false) String moduleCode,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        CrdcAccessScope scope;
        CrdcRunDetail detail;
        try {
            scope = accessService.requireAnyView(ds, actor);
            detail = submissionService.previewRun(ds, actor, runId, false);
        } catch (CrdcAccessDeniedException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (CrdcValidationException e) {
            throw toHttpException(e);
        }

        CrdcRunSummary run = detail.run();
        CrdcCrossTabPack pack = detail.pack();
        CrdcModule activeModule = CrdcModule.fromCode(moduleCode).orElse(CrdcModule.ENROLLMENT);
        CrdcModuleTable activeModuleTable = pack.module(activeModule)
                .orElseGet(() -> new CrdcModuleTable(activeModule, List.of(), 0, 0, 0));
        boolean canManageRun = scope.canManageScope(run.schoolId());

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", run.scopeLabel());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("run", run);
        model.addAttribute("pack", pack);
        model.addAttribute("canManageRun", canManageRun);
        model.addAttribute("allModules", List.of(CrdcModule.values()));
        model.addAttribute("activeModule", activeModule);
        model.addAttribute("activeModuleTable", activeModuleTable);
        model.addAttribute("races", List.of(FederalRaceEthnicity.values()));
        model.addAttribute("notice", blankToNull(notice));
        model.addAttribute("error", blankToNull(error));
        return "crdc/run";
    }

    // ---- Side-by-Side Raw vs Suppressed Preview (GET /crdc/runs/{id}/suppression-preview) ------------------

    @GetMapping("/crdc/runs/{id}/suppression-preview")
    @AuditsStudentAccess(action = "crdc_reporting")
    public String suppressionPreview(
            @PathVariable("id") long runId,
            @RequestParam(name = "module", required = false) String moduleCode,
            @RequestParam(name = "raw", required = false) String rawParam,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        CrdcAccessScope scope;
        CrdcRunDetail detail;
        boolean showRaw;
        try {
            scope = accessService.requireAnyView(ds, actor);
            CrdcRunSummary summary = submissionService.getRunSummary(ds, actor, runId)
                    .orElseThrow(() -> new CrdcValidationException("CRDC submission run #" + runId + " was not found."));
            boolean canManageRun = scope.canManageScope(summary.schoolId());
            if (rawParam != null && !rawParam.isBlank()) {
                showRaw = isTruthy(rawParam);
            } else {
                showRaw = canManageRun;
            }
            // Delegates raw-view enforcement to CrdcSubmissionService + CrdcAccessService (crdc.manage required).
            detail = submissionService.previewRun(ds, actor, runId, showRaw);
        } catch (CrdcAccessDeniedException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (CrdcValidationException e) {
            throw toHttpException(e);
        }

        CrdcRunSummary run = detail.run();
        CrdcCrossTabPack pack = detail.pack();
        CrdcModule activeModule = CrdcModule.fromCode(moduleCode).orElse(CrdcModule.ENROLLMENT);
        CrdcModuleTable activeModuleTable = pack.module(activeModule)
                .orElseGet(() -> new CrdcModuleTable(activeModule, List.of(), 0, 0, 0));
        boolean canManageRun = scope.canManageScope(run.schoolId());

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", run.scopeLabel());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("run", run);
        model.addAttribute("pack", pack);
        model.addAttribute("canManageRun", canManageRun);
        model.addAttribute("rawCountsVisible", detail.rawCountsVisible());
        model.addAttribute("allModules", List.of(CrdcModule.values()));
        model.addAttribute("activeModule", activeModule);
        model.addAttribute("activeModuleTable", activeModuleTable);
        model.addAttribute("races", List.of(FederalRaceEthnicity.values()));
        model.addAttribute("notice", blankToNull(notice));
        model.addAttribute("error", blankToNull(error));
        return "crdc/suppression";
    }

    // ---- Finalize CRDC Run (POST /crdc/runs/{id}/finalize) -------------------------------------------------

    @PostMapping("/crdc/runs/{id}/finalize")
    @AuditsStudentAccess(action = "crdc_reporting")
    public String finalizeRun(
            @PathVariable("id") long runId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        try {
            CrdcRunDetail finalized = submissionService.finalizeRun(ds, actor, runId);
            redirect.addAttribute(
                    "notice",
                    "CRDC run #" + finalized.run().id() + " finalized and locked. SHA-256: "
                            + finalized.run().packSha256Hex());
            return "redirect:/crdc/runs/" + runId;
        } catch (CrdcAccessDeniedException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (CrdcImmutableRunException e) {
            redirect.addAttribute("error", e.getMessage());
            return "redirect:/crdc/runs/" + runId;
        } catch (CrdcValidationException e) {
            throw toHttpException(e);
        }
    }

    // ---- Export Deterministic SHA-256 CSV ZIP Pack (GET /crdc/runs/{id}/export.zip) ------------------------

    @GetMapping("/crdc/runs/{id}/export.zip")
    @AuditsStudentAccess(action = "crdc_reporting")
    public ResponseEntity<byte[]> exportZip(
            @PathVariable("id") long runId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        CrdcExportPack exportPack;
        try {
            exportPack = submissionService.exportZip(ds, actor, runId);
        } catch (CrdcAccessDeniedException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (CrdcValidationException e) {
            throw toHttpException(e);
        }

        byte[] zipBytes = exportPack.zipBytes();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(APPLICATION_ZIP);
        headers.setContentLength(zipBytes.length);
        headers.setContentDisposition(ContentDisposition.attachment().filename(exportPack.zipFileName()).build());
        headers.set(HttpHeaders.CACHE_CONTROL, "private, no-store");
        headers.set(HttpHeaders.VARY, "Cookie");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("X-Content-SHA256", exportPack.packSha256Hex());
        return ResponseEntity.ok().headers(headers).body(zipBytes);
    }

    // ---- Template Formatting & Helpers ---------------------------------------------------------------------

    public static String formatTimestamp(Instant instant) {
        return instant == null ? "—" : UTC_TS_FMT.format(instant.atZone(ZoneOffset.UTC));
    }

    public static String statusBadgeClass(String status) {
        if (status == null) {
            return "crdc-badge--draft";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case CrdcModels.STATUS_FINALIZED -> "crdc-badge--finalized";
            case CrdcModels.STATUS_PREVIEWED -> "crdc-badge--previewed";
            default -> "crdc-badge--draft";
        };
    }

    public static String statusLabel(String status) {
        if (status == null) {
            return "Draft";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case CrdcModels.STATUS_FINALIZED -> "Finalized";
            case CrdcModels.STATUS_PREVIEWED -> "Previewed";
            default -> "Draft";
        };
    }

    public static String cellSuppressionClass(SuppressionStatus status) {
        if (status == null) {
            return "";
        }
        return switch (status) {
            case PRIMARY -> "crdc-cell--masked-primary";
            case SECONDARY -> "crdc-cell--masked-secondary";
            case VISIBLE -> "";
        };
    }

    public static String suppressionBadgeClass(SuppressionStatus status) {
        if (status == null) {
            return "crdc-badge--open";
        }
        return switch (status) {
            case PRIMARY -> "crdc-badge--primary";
            case SECONDARY -> "crdc-badge--secondary";
            case VISIBLE -> "crdc-badge--open";
        };
    }

    public static String suppressionLabel(SuppressionStatus status) {
        if (status == null) {
            return "Visible";
        }
        return switch (status) {
            case PRIMARY -> "Primary";
            case SECONDARY -> "Secondary";
            case VISIBLE -> "Visible";
        };
    }

    private static ResponseStatusException toHttpException(CrdcValidationException e) {
        String msg = e.getMessage() == null ? "Invalid CRDC request." : e.getMessage();
        HttpStatus status = msg.toLowerCase(Locale.ROOT).contains("was not found")
                ? HttpStatus.NOT_FOUND
                : HttpStatus.BAD_REQUEST;
        return new ResponseStatusException(status, msg, e);
    }

    private static String resolveScopeBannerName(List<SchoolOption> schools, Long selectedSchoolId) {
        if (selectedSchoolId != null && selectedSchoolId > 0) {
            for (SchoolOption s : schools) {
                if (s.id() == selectedSchoolId.longValue()) {
                    return s.name();
                }
            }
        }
        return "District-Wide";
    }

    private static boolean isTruthy(String raw) {
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return "true".equals(norm) || "1".equals(norm) || "yes".equals(norm) || "raw".equals(norm);
    }

    static long requireActor(HttpServletRequest request) {
        var auth = TemplateSecurity.currentUser();
        if (auth != null && auth.userId() > 0) {
            return auth.userId();
        }
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    static String requestPath(HttpServletRequest request) {
        String q = request.getQueryString();
        return q == null || q.isEmpty() ? request.getRequestURI() : request.getRequestURI() + "?" + q;
    }

    private static String blankToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
