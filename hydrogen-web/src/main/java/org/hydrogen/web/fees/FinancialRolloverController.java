package org.hydrogen.web.fees;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.rollover.FinancialRolloverModels.*;
import org.hydrogen.domain.rollover.FinancialRolloverService;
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
 * Web controller for Bulk Fee (Fund 11/29) &amp; Cafeteria (Fund 25) Year-End Balance Rollover
 * ({@code /fees/rollover/**}, {@code V092}).
 *
 * <p>Enforces {@code rollover.financial} authorization, {@link AuditsStudentAccess} logging on every
 * handler, {@code Cache-Control: private, no-store}, {@code Vary: Cookie}, CSRF validation on POSTs,
 * strict Fund 11/29 vs. Fund 25 separation, and zero student names in {@code <title>}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "financial_rollover")
public class FinancialRolloverController {

    private static final DateTimeFormatter UTC_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private final TenantPoolManager pools;
    private final FinancialRolloverService rolloverService;

    public FinancialRolloverController(
            TenantPoolManager pools,
            FinancialRolloverService rolloverService) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.rolloverService = Objects.requireNonNull(rolloverService, "rolloverService");
    }

    // ---- 1. Overview & Dry-Run Launcher (GET /fees/rollover) --------------------------------------------

    @GetMapping("/fees/rollover")
    @AuditsStudentAccess(action = "financial_rollover")
    public String index(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        RolloverDashboard dashboard;
        try {
            dashboard = rolloverService.loadDashboard(ds, actor);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        populateShell(model, request, tenant, dashboard.districtWide() ? "All schools" : "Assigned schools",
                notice, error);
        model.addAttribute("dashboard", dashboard);
        return "fees/rollover/index";
    }

    // ---- 2. Calculate Dry-Run Preview (POST /fees/rollover/preview) -------------------------------------

    @PostMapping("/fees/rollover/preview")
    @AuditsStudentAccess(action = "financial_rollover")
    public String preview(
            @RequestParam("sourceSchoolYearId") long sourceSchoolYearId,
            @RequestParam("targetSchoolYearId") long targetSchoolYearId,
            @RequestParam(name = "scope", defaultValue = "both") String scope,
            @RequestParam(name = "enrollmentRolloverRunId", required = false) Long enrollmentRolloverRunId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);

        try {
            RolloverRunDetail detail = rolloverService.previewRollover(
                    ds, actor, new PreviewRolloverRequest(
                            sourceSchoolYearId, targetSchoolYearId, scope, enrollmentRolloverRunId));
            redirect.addAttribute("notice",
                    "Created dry-run preview #" + detail.run().id() + " with "
                            + detail.run().totalItems() + " account item(s). Review totals before executing.");
            return "redirect:/fees/rollover/" + detail.run().id();
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
            return "redirect:/fees/rollover";
        }
    }

    // ---- 3. Dry-Run Preview / Executed Run Detail (GET /fees/rollover/{runId}) --------------------------

    @GetMapping("/fees/rollover/{runId}")
    @AuditsStudentAccess(action = "financial_rollover")
    public String runDetail(
            @PathVariable("runId") long runId,
            @RequestParam(name = "domain", required = false) String domainFilter,
            @RequestParam(name = "progression", required = false) String progressionFilter,
            @RequestParam(name = "disposition", required = false) String dispositionFilter,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        RolloverRunDetail detail;
        try {
            detail = rolloverService.loadRunDetail(
                    ds, actor, runId, domainFilter, progressionFilter, dispositionFilter);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }

        populateShell(model, request, tenant, "All schools", notice, error);
        model.addAttribute("detail", detail);
        model.addAttribute("domainFilter", domainFilter == null ? "" : domainFilter.trim());
        model.addAttribute("progressionFilter", progressionFilter == null ? "" : progressionFilter.trim());
        model.addAttribute("dispositionFilter", dispositionFilter == null ? "" : dispositionFilter.trim());
        return "fees/rollover/preview";
    }

    // ---- 4. Execute Rollover Atomically (POST /fees/rollover/{runId}/execute) ---------------------------

    @PostMapping("/fees/rollover/{runId}/execute")
    @AuditsStudentAccess(action = "financial_rollover")
    public String execute(
            @PathVariable("runId") long runId,
            @RequestParam(name = "confirmExecute", required = false) String confirmExecute,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);

        if (confirmExecute != null && "false".equalsIgnoreCase(confirmExecute.trim())) {
            redirect.addAttribute("error", "Confirm rollover execution before posting year-end ledger entries.");
            return "redirect:/fees/rollover/" + runId;
        }

        try {
            RolloverRunDetail detail = rolloverService.executeRollover(ds, actor, runId);
            if (detail.alreadyExecuted()) {
                redirect.addAttribute("notice",
                        "Run #" + runId + " was already executed. No duplicate ledger entries were posted.");
            } else {
                redirect.addAttribute("notice",
                        "Executed rollover run #" + runId + ": " + detail.run().carryForwardCount()
                                + " carry-forward item(s) posted and " + detail.run().graduatingQueueCount()
                                + " graduating/withdrawn item(s) queued for closeout.");
            }
            return "redirect:/fees/rollover/" + runId;
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        } catch (IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
            return "redirect:/fees/rollover/" + runId;
        }
    }

    // ---- 5. Graduating Senior Closeout Queue (GET /fees/rollover/{runId}/graduating) --------------------

    @GetMapping("/fees/rollover/{runId}/graduating")
    @AuditsStudentAccess(action = "financial_rollover")
    public String graduatingQueue(
            @PathVariable("runId") long runId,
            @RequestParam(name = "domain", required = false) String domainFilter,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        RolloverRunDetail queue;
        try {
            queue = rolloverService.loadGraduatingQueue(ds, actor, runId, domainFilter);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }

        populateShell(model, request, tenant, "All schools", notice, error);
        model.addAttribute("detail", queue);
        model.addAttribute("domainFilter", domainFilter == null ? "" : domainFilter.trim());
        return "fees/rollover/graduating_queue";
    }

    // ---- 6. Resolve Graduating Item (POST /fees/rollover/items/{itemId}/resolve) ------------------------

    @PostMapping("/fees/rollover/items/{itemId}/resolve")
    @AuditsStudentAccess(action = "financial_rollover")
    public String resolveItem(
            @PathVariable("itemId") long itemId,
            @RequestParam(name = "runId", required = false) Long runId,
            @RequestParam("disposition") String disposition,
            @RequestParam(name = "targetSiblingStudentId", required = false) Long targetSiblingStudentId,
            @RequestParam(name = "resolutionNote", required = false) String resolutionNote,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);

        try {
            RolloverItemView resolved = rolloverService.resolveGraduatingItem(
                    ds, actor, itemId, new ResolveGraduatingItemRequest(
                            disposition, targetSiblingStudentId, resolutionNote));
            redirect.addAttribute("notice",
                    "Resolved " + resolved.domainLabel() + " (" + resolved.fundLabel() + ") closeout item #"
                            + resolved.id() + " as " + dispositionLabel(resolved.disposition()) + ".");
            return "redirect:/fees/rollover/" + resolved.rolloverRunId() + "/graduating";
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
            if (runId != null && runId > 0) {
                return "redirect:/fees/rollover/" + runId + "/graduating";
            }
            return "redirect:/fees/rollover";
        }
    }

    // ---- 7. Graduating Closeout CSV Export (GET /fees/rollover/{runId}/graduating.csv) ------------------

    @GetMapping("/fees/rollover/{runId}/graduating.csv")
    @AuditsStudentAccess(action = "financial_rollover")
    public ResponseEntity<byte[]> exportGraduatingCsv(
            @PathVariable("runId") long runId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);

        byte[] csvBytes;
        try {
            csvBytes = rolloverService.exportGraduatingCsv(ds, actor, runId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }

        String filename = "financial-rollover-" + runId + "-graduating.csv";
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(filename, StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.parseMediaType("text/csv; charset=utf-8"))
                .body(csvBytes);
    }

    // ---- Presentation Helpers (Static, Pure for JTE) ----------------------------------------------------

    public static String statusLabel(String status) {
        if (status == null) {
            return "Unknown";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "preview" -> "Dry-run preview";
            case "executed" -> "Executed";
            default -> status;
        };
    }

    public static String statusChipClass(String status) {
        return "executed".equalsIgnoreCase(status) ? "fr-chip--executed" : "fr-chip--preview";
    }

    public static String scopeLabel(String scope) {
        if (scope == null) {
            return "Fees + Cafeteria";
        }
        return switch (scope.trim().toLowerCase(Locale.ROOT)) {
            case "fees" -> "Fees only (Fund 11/29)";
            case "cafeteria" -> "Cafeteria only (Fund 25)";
            default -> "Fees (Fund 11/29) + Cafeteria (Fund 25)";
        };
    }

    public static String progressionLabel(String progression) {
        if (progression == null) {
            return "Returning";
        }
        return switch (progression.trim().toLowerCase(Locale.ROOT)) {
            case "graduating" -> "Graduating";
            case "withdrawn" -> "Withdrawn";
            default -> "Returning";
        };
    }

    public static String progressionChipClass(String progression) {
        if (progression == null) {
            return "fr-chip--returning";
        }
        return switch (progression.trim().toLowerCase(Locale.ROOT)) {
            case "graduating" -> "fr-chip--graduating";
            case "withdrawn" -> "fr-chip--withdrawn";
            default -> "fr-chip--returning";
        };
    }

    public static String dispositionLabel(String disposition) {
        if (disposition == null) {
            return "Pending";
        }
        return switch (disposition.trim().toLowerCase(Locale.ROOT)) {
            case "carry_forward" -> "Carry forward";
            case "pending_refund" -> "Pending refund";
            case "sibling_transfer" -> "Sibling transfer";
            case "write_off" -> "Write off";
            case "settled" -> "Settled";
            default -> disposition;
        };
    }

    public static String dispositionChipClass(String disposition) {
        if (disposition == null) {
            return "fr-chip--pending";
        }
        return switch (disposition.trim().toLowerCase(Locale.ROOT)) {
            case "carry_forward", "settled", "sibling_transfer" -> "fr-chip--settled";
            case "write_off" -> "fr-chip--writeoff";
            default -> "fr-chip--pending";
        };
    }

    public static String formatInstantUtc(Instant instant) {
        return instant == null ? "—" : UTC_FMT.format(instant);
    }

    // ---- Internal Controller Helpers --------------------------------------------------------------------

    private void populateShell(
            Model model,
            HttpServletRequest request,
            TenantDescriptor tenant,
            String schoolName,
            String notice,
            String error) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolName);
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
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
