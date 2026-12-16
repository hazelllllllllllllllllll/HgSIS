package org.hydrogen.web.onboarding;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingAccessDeniedException;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingValidationException;
import org.hydrogen.domain.onboarding.DistrictOnboardingService;
import org.hydrogen.domain.onboarding.LegacyImportModels.ImportJobDetail;
import org.hydrogen.domain.onboarding.LegacyImportModels.ImportJobSummary;
import org.hydrogen.domain.onboarding.LegacyImportModels.ImportKind;
import org.hydrogen.domain.onboarding.LegacyImportModels.MappingProfileView;
import org.hydrogen.domain.onboarding.LegacyImportService;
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
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Web controller for the Legacy SIS Import Workbench ({@code /district/onboarding/import/**} and
 * {@code /district/onboarding/profiles/**}): OneRoster 1.1/1.2 CSV Zip upload, Michigan CEPI MSDS XML
 * import, flexible CSV upload with interactive column mapping, dry-run diff review, atomic commit/discard,
 * downloadable CSV templates and error reports, and reusable consortium mapping profile JSON export/import.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("Legacy SIS onboarding import workbench, column mapping, dry-run preview, and profile sharing")
public class LegacyImportController {

    private static final String EXTRA_CSS = "/css/onboarding.css";
    private static final MediaType TEXT_CSV_UTF8 = new MediaType("text", "csv", StandardCharsets.UTF_8);
    private static final MediaType APPLICATION_JSON_UTF8 = new MediaType("application", "json", StandardCharsets.UTF_8);
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);

    private final LegacyImportService importService;
    private final DistrictOnboardingService onboardingService;
    private final TenantPoolManager pools;

    public LegacyImportController(
            LegacyImportService importService,
            DistrictOnboardingService onboardingService,
            TenantPoolManager pools) {
        this.importService = Objects.requireNonNull(importService, "importService");
        this.onboardingService = Objects.requireNonNull(onboardingService, "onboardingService");
        this.pools = Objects.requireNonNull(pools, "pools");
    }

    @ExceptionHandler(OnboardingAccessDeniedException.class)
    public ResponseEntity<Void> handleDenied(OnboardingAccessDeniedException ex, HttpServletResponse response) {
        noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    // ---- Import Hub ------------------------------------------------------------------------------------

    @GetMapping("/district/onboarding/import")
    public String importHub(
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        return renderHub(ctx, request, model, noticeMessage(noticeCode), null);
    }

    @PostMapping("/district/onboarding/import/upload")
    public Object upload(
            @RequestParam(name = "kind") String kindRaw,
            @RequestParam(name = "profileId", required = false) String profileIdRaw,
            @RequestParam(name = "file") MultipartFile file,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            ImportKind kind = ImportKind.fromDbValue(kindRaw);
            Long profileId = parseOptionalPositiveLong(profileIdRaw);
            if (file == null || file.isEmpty()) {
                throw new OnboardingValidationException("Choose a non-empty file to upload.");
            }
            String fileName = safeFileName(file.getOriginalFilename(), kind);
            byte[] bytes = file.getBytes();
            Object uploaded = importService.uploadAndInspect(ctx.ds(), ctx.actor(), kind, fileName, bytes, profileId);
            long jobId = extractJobId(uploaded);
            String status = extractJobStatus(uploaded, kind);
            if ("mapping".equalsIgnoreCase(status)) {
                return seeOther("/district/onboarding/import/" + jobId + "/map");
            }
            return seeOther("/district/onboarding/import/" + jobId + "/review?notice=dry_run_ready");
        } catch (OnboardingValidationException | IllegalArgumentException | IOException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            return renderHub(ctx, request, model, null, ex.getMessage());
        }
    }

    // ---- Interactive Column Mapping --------------------------------------------------------------------

    @GetMapping("/district/onboarding/import/{jobId}/map")
    public String mapPage(
            @PathVariable("jobId") long jobId,
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        ImportJobDetail job = loadJobOrNotFound(ctx, jobId);
        return renderMap(ctx, request, model, job, noticeMessage(noticeCode), null);
    }

    @PostMapping("/district/onboarding/import/{jobId}/map")
    public Object applyMapping(
            @PathVariable("jobId") long jobId,
            @RequestParam(name = "saveProfileName", required = false) String saveProfileName,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        ImportJobDetail job = loadJobOrNotFound(ctx, jobId);
        try {
            Map<String, String> columnMap = extractColumnMap(request);
            String profileName = (saveProfileName == null || saveProfileName.isBlank()) ? null : saveProfileName.trim();
            importService.applyMappingAndDryRun(ctx.ds(), ctx.actor(), jobId, columnMap, profileName);
            return seeOther("/district/onboarding/import/" + jobId + "/review?notice=dry_run_ready");
        } catch (OnboardingValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            return renderMap(ctx, request, model, job, null, ex.getMessage());
        }
    }

    // ---- Dry-Run Review, Commit & Discard --------------------------------------------------------------

    @GetMapping("/district/onboarding/import/{jobId}/review")
    public String reviewPage(
            @PathVariable("jobId") long jobId,
            @RequestParam(name = "notice", required = false) String noticeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        ImportJobDetail job = loadJobOrNotFound(ctx, jobId);
        return renderReview(ctx, request, model, job, noticeMessage(noticeCode), null);
    }

    @PostMapping("/district/onboarding/import/{jobId}/commit")
    public Object commitJob(
            @PathVariable("jobId") long jobId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        ImportJobDetail job = loadJobOrNotFound(ctx, jobId);
        try {
            importService.commitJob(ctx.ds(), ctx.actor(), jobId);
            return seeOther("/district/onboarding/import/" + jobId + "/review?notice=committed");
        } catch (OnboardingValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            return renderReview(ctx, request, model, job, null, ex.getMessage());
        }
    }

    @PostMapping("/district/onboarding/import/{jobId}/discard")
    public Object discardJob(
            @PathVariable("jobId") long jobId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        ImportJobDetail job = loadJobOrNotFound(ctx, jobId);
        try {
            importService.discardJob(ctx.ds(), ctx.actor(), jobId);
            return seeOther("/district/onboarding/import?notice=discarded");
        } catch (OnboardingValidationException | IllegalArgumentException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            return renderReview(ctx, request, model, job, null, ex.getMessage());
        }
    }

    // ---- Downloads & Mapping Profile JSON Export / Import ----------------------------------------------

    @GetMapping("/district/onboarding/import/{jobId}/errors.csv")
    public ResponseEntity<byte[]> downloadErrorsCsv(
            @PathVariable("jobId") long jobId,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        byte[] csv;
        try {
            csv = toUtf8Bytes(importService.exportErrorsCsv(ctx.ds(), ctx.actor(), jobId));
        } catch (OnboardingValidationException | IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename("import-job-" + jobId + "-errors.csv", StandardCharsets.UTF_8)
                                .build().toString())
                .contentType(TEXT_CSV_UTF8)
                .body(csv);
    }

    @GetMapping("/district/onboarding/import/templates/{kind}.csv")
    public ResponseEntity<byte[]> downloadTemplate(
            @PathVariable("kind") String kindRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        authorize(request, response);
        ImportKind kind;
        try {
            kind = ImportKind.fromDbValue(kindRaw);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        }
        byte[] csv = toUtf8Bytes(importService.generateCsvTemplate(kind));
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename("hydrogen-" + kind.dbValue() + "-template.csv", StandardCharsets.UTF_8)
                                .build().toString())
                .contentType(TEXT_CSV_UTF8)
                .body(csv);
    }

    @GetMapping("/district/onboarding/profiles/{profileId}.json")
    public ResponseEntity<byte[]> exportProfileJson(
            @PathVariable("profileId") long profileId,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = authorize(request, response);
        byte[] json;
        try {
            json = toUtf8Bytes(importService.exportProfileJson(ctx.ds(), ctx.actor(), profileId));
        } catch (OnboardingValidationException | IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename("hydrogen-mapping-profile-" + profileId + ".json", StandardCharsets.UTF_8)
                                .build().toString())
                .contentType(APPLICATION_JSON_UTF8)
                .body(json);
    }

    @PostMapping("/district/onboarding/profiles/import")
    public Object importProfileJson(
            @RequestParam(name = "profileFile") MultipartFile profileFile,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = authorize(request, response);
        try {
            if (profileFile == null || profileFile.isEmpty()) {
                throw new OnboardingValidationException("Choose a non-empty JSON mapping profile file.");
            }
            String json = new String(profileFile.getBytes(), StandardCharsets.UTF_8);
            importService.importProfileJson(ctx.ds(), ctx.actor(), json);
            return seeOther("/district/onboarding/import?notice=profile_imported");
        } catch (OnboardingValidationException | IllegalArgumentException | IOException ex) {
            response.setStatus(HttpStatus.UNPROCESSABLE_ENTITY.value());
            return renderHub(ctx, request, model, null, ex.getMessage());
        }
    }

    // ---- Formatting & Helpers --------------------------------------------------------------------------

    public static String formatJobStatus(String status) {
        if (status == null || status.isBlank()) {
            return "Unknown";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "mapping" -> "Mapping";
            case "staged" -> "Staged";
            case "committed" -> "Committed";
            case "discarded" -> "Discarded";
            default -> status.trim();
        };
    }

    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TS_FMT.format(instant.atZone(DISTRICT_ZONE));
    }

    private String renderHub(
            Context ctx,
            HttpServletRequest request,
            Model model,
            String notice,
            String error) {
        List<ImportJobSummary> recentJobs = importService.listRecentJobs(ctx.ds(), ctx.actor());
        List<MappingProfileView> profiles = importService.listProfiles(ctx.ds(), ctx.actor(), null);
        boolean sandboxMode = onboardingService.loadLaunchpad(ctx.ds(), ctx.actor()).state().sandboxMode();

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/district/onboarding/import");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("sandboxMode", sandboxMode);
        model.addAttribute("recentJobs", recentJobs);
        model.addAttribute("profiles", profiles);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "onboarding/import_hub";
    }

    private String renderMap(
            Context ctx,
            HttpServletRequest request,
            Model model,
            ImportJobDetail job,
            String notice,
            String error) {
        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/district/onboarding/import/" + job.summary().id() + "/map");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("job", job);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "onboarding/import_map";
    }

    private String renderReview(
            Context ctx,
            HttpServletRequest request,
            Model model,
            ImportJobDetail job,
            String notice,
            String error) {
        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/district/onboarding/import/" + job.summary().id() + "/review");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("job", job);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "onboarding/import_review";
    }

    private ImportJobDetail loadJobOrNotFound(Context ctx, long jobId) {
        try {
            ImportJobDetail detail = importService.getJob(ctx.ds(), ctx.actor(), jobId);
            if (detail == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Import job not found.");
            }
            return detail;
        } catch (OnboardingValidationException | IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        }
    }

    private Context authorize(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Number id) || id.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to access legacy data import.");
        }
        long actor = id.longValue();
        DataSource ds = pools.primaryFor(tenant);
        onboardingService.requireAccess(ds, actor);
        return new Context(tenant, ds, actor);
    }

    private static Map<String, String> extractColumnMap(HttpServletRequest request) {
        Map<String, String[]> params = request.getParameterMap();
        TreeMap<Integer, String> headersByIdx = new TreeMap<>();
        TreeMap<Integer, String> targetsByIdx = new TreeMap<>();
        for (var entry : params.entrySet()) {
            String key = entry.getKey();
            String val = (entry.getValue() != null && entry.getValue().length > 0) ? entry.getValue()[0] : "";
            if (key.startsWith("hdr_")) {
                Integer idx = parseNonNegativeInt(key.substring(4));
                if (idx != null) {
                    headersByIdx.put(idx, val);
                }
            } else if (key.startsWith("col_")) {
                Integer idx = parseNonNegativeInt(key.substring(4));
                if (idx != null) {
                    targetsByIdx.put(idx, val);
                }
            }
        }
        Map<String, String> columnMap = new LinkedHashMap<>();
        for (var entry : headersByIdx.entrySet()) {
            String header = entry.getValue();
            String target = targetsByIdx.get(entry.getKey());
            if (header != null && !header.isBlank() && target != null && !target.isBlank()) {
                columnMap.put(header, target.trim());
            }
        }
        // Fallback for direct map[Header]=targetKey submissions
        if (columnMap.isEmpty()) {
            for (var entry : params.entrySet()) {
                String key = entry.getKey();
                if (key.startsWith("map[") && key.endsWith("]") && key.length() > 5) {
                    String header = key.substring(4, key.length() - 1);
                    String val = (entry.getValue() != null && entry.getValue().length > 0) ? entry.getValue()[0] : "";
                    if (!header.isBlank() && val != null && !val.isBlank()) {
                        columnMap.put(header, val.trim());
                    }
                }
            }
        }
        return columnMap;
    }

    private static long extractJobId(Object result) {
        if (result instanceof ImportJobDetail detail) {
            return detail.summary().id();
        }
        if (result instanceof ImportJobSummary summary) {
            return summary.id();
        }
        if (result instanceof Number num) {
            return num.longValue();
        }
        throw new IllegalStateException("Unexpected upload result: "
                + (result == null ? "null" : result.getClass().getName()));
    }

    private static String extractJobStatus(Object result, ImportKind kind) {
        if (result instanceof ImportJobDetail detail && detail.summary().status() != null) {
            return detail.summary().status();
        }
        if (result instanceof ImportJobSummary summary && summary.status() != null) {
            return summary.status();
        }
        return kind.isCsvKind() ? "mapping" : "staged";
    }

    private static byte[] toUtf8Bytes(Object payload) {
        if (payload instanceof byte[] bytes) {
            return bytes;
        }
        return (payload == null ? "" : String.valueOf(payload)).getBytes(StandardCharsets.UTF_8);
    }

    private static String safeFileName(String original, ImportKind kind) {
        if (original == null || original.isBlank()) {
            return kind.dbValue() + (kind == ImportKind.ONEROSTER_ZIP ? ".zip"
                    : (kind == ImportKind.MSDS_XML ? ".xml" : ".csv"));
        }
        String cleaned = original.replace('\\', '/');
        int slash = cleaned.lastIndexOf('/');
        if (slash >= 0) {
            cleaned = cleaned.substring(slash + 1);
        }
        cleaned = cleaned.trim();
        return cleaned.isEmpty() ? kind.dbValue() : cleaned;
    }

    private static Long parseOptionalPositiveLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long val = Long.parseLong(raw.trim());
            return val > 0 ? val : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Integer parseNonNegativeInt(String raw) {
        try {
            int val = Integer.parseInt(raw.trim());
            return val >= 0 ? val : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Vary", "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static View seeOther(String target) {
        RedirectView view = new RedirectView(target, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static String noticeMessage(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code.trim()) {
            case "dry_run_ready" -> "Dry-run preview complete. Review the diff summary and validation findings below before committing.";
            case "committed" -> "Import committed atomically. Live counts and readiness checks have been updated.";
            case "discarded" -> "Staged import discarded. No district records were modified.";
            case "profile_imported" -> "Consortium mapping profile imported and ready for CSV uploads.";
            default -> null;
        };
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long actor) {}
}
