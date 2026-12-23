package org.hydrogen.web.reports;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
import org.hydrogen.domain.ai.AiAvailability;
import org.hydrogen.domain.dataworkspace.CatalogColumn;
import org.hydrogen.domain.dataworkspace.CatalogView;
import org.hydrogen.domain.reports.ReportException;
import org.hydrogen.domain.reports.VisualReportBuilderService;
import org.hydrogen.domain.reports.VisualReportBuilderService.AiNarrativeResult;
import org.hydrogen.domain.reports.VisualReportBuilderService.BuilderQuerySpec;
import org.hydrogen.domain.reports.VisualReportBuilderService.CompiledQueryPreview;
import org.hydrogen.domain.reports.VisualReportBuilderService.SaveVisualReportRequest;
import org.hydrogen.domain.reports.VisualReportBuilderService.SavedVisualReport;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import tools.jackson.databind.json.JsonMapper;

/**
 * Web controller for the Non-SQL Visual Report Builder ({@code /reports/builder}) with live
 * {@code sis_query} preview, saved visual report specs, and optional ZDR-gated AI commentary verified
 * fail-closed by {@code NumericCitationVerifier}.
 */
@Controller
@RequestMapping("/reports/builder")
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "visual_report_builder")
public class VisualReportBuilderController {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final VisualReportBuilderService builderService;
    private final TenantPoolManager pools;

    public VisualReportBuilderController(
            VisualReportBuilderService builderService, TenantPoolManager pools) {
        this.builderService = Objects.requireNonNull(builderService, "builderService");
        this.pools = Objects.requireNonNull(pools, "pools");
    }

    public record SaveForm(
            String title,
            String description,
            String blockKind,
            String blockTitle,
            boolean sharedWithDistrict) {

        static final SaveForm EMPTY = new SaveForm("", "", "table", "", false);
    }

    @GetMapping
    @AuditsStudentAccess(action = "visual_report_builder")
    public String index(
            @RequestParam(name = "reportId", required = false) Long reportId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        RequestCtx ctx = requireBuilderUser(request, response);
        List<CatalogView> catalogViews = builderService.listCatalogViews(ctx.ds(), ctx.userId());

        String specJson = defaultSpecJson(catalogViews);
        SaveForm saveForm = SaveForm.EMPTY;
        Long loadedReportId = null;

        if (reportId != null) {
            Optional<SavedVisualReport> found = builderService.findVisualReport(ctx.ds(), ctx.userId(), reportId);
            if (found.isPresent()) {
                SavedVisualReport saved = found.get();
                specJson = saved.specJson();
                loadedReportId = saved.report().id();
                String primaryKind = saved.report().blocks().isEmpty()
                        ? "table"
                        : saved.report().blocks().getFirst().kind().jsonValue();
                String primaryTitle = saved.report().blocks().isEmpty()
                        ? saved.report().title()
                        : saved.report().blocks().getFirst().title();
                saveForm = new SaveForm(
                        saved.report().title(),
                        saved.report().description() == null ? "" : saved.report().description(),
                        primaryKind,
                        primaryTitle,
                        saved.report().sharedWithDistrict());
            }
        }

        return renderBuilder(
                ctx,
                model,
                request,
                catalogViews,
                specJson,
                saveForm,
                null,
                null,
                loadedReportId,
                null,
                notice(request));
    }

    @PostMapping("/preview")
    @AuditsStudentAccess(action = "visual_report_builder")
    public String preview(
            @RequestParam(name = "specJson", defaultValue = "") String specJson,
            @RequestParam(name = "title", defaultValue = "") String title,
            @RequestParam(name = "description", defaultValue = "") String description,
            @RequestParam(name = "blockKind", defaultValue = "table") String blockKind,
            @RequestParam(name = "blockTitle", defaultValue = "") String blockTitle,
            @RequestParam(name = "sharedWithDistrict", defaultValue = "false") boolean sharedWithDistrict,
            @RequestParam(name = "includeAiNarrative", defaultValue = "false") boolean includeAiNarrative,
            @RequestParam(name = "reportId", required = false) Long reportId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        RequestCtx ctx = requireBuilderUser(request, response);
        List<CatalogView> catalogViews = builderService.listCatalogViews(ctx.ds(), ctx.userId());
        SaveForm form = new SaveForm(title, description, blockKind, blockTitle, sharedWithDistrict);

        try {
            BuilderQuerySpec spec = builderService.parseSpecJson(specJson);
            CompiledQueryPreview preview = builderService.preview(ctx.tenant(), ctx.ds(), ctx.userId(), spec);
            AiNarrativeResult narrative = null;
            if (includeAiNarrative) {
                narrative = builderService.generateVerifiedNarrative(
                        ctx.ds(), ctx.userId(), title, reportId, preview, false);
            }
            return renderBuilder(
                    ctx,
                    model,
                    request,
                    catalogViews,
                    preview.specJson(),
                    form,
                    preview,
                    narrative,
                    reportId,
                    null,
                    "Preview ran read-only as sis_query (" + preview.rows().size() + " rows).");
        } catch (ReportException e) {
            response.setStatus(statusOf(e).value());
            return renderBuilder(
                    ctx,
                    model,
                    request,
                    catalogViews,
                    specJson.isBlank() ? defaultSpecJson(catalogViews) : specJson,
                    form,
                    null,
                    null,
                    reportId,
                    e.getMessage(),
                    null);
        }
    }

    @PostMapping("/narrative")
    @AuditsStudentAccess(action = "visual_report_builder")
    public String narrative(
            @RequestParam(name = "specJson", defaultValue = "") String specJson,
            @RequestParam(name = "title", defaultValue = "") String title,
            @RequestParam(name = "description", defaultValue = "") String description,
            @RequestParam(name = "blockKind", defaultValue = "table") String blockKind,
            @RequestParam(name = "blockTitle", defaultValue = "") String blockTitle,
            @RequestParam(name = "sharedWithDistrict", defaultValue = "false") boolean sharedWithDistrict,
            @RequestParam(name = "redactInsteadOfBlock", defaultValue = "false") boolean redactInsteadOfBlock,
            @RequestParam(name = "reportId", required = false) Long reportId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        RequestCtx ctx = requireBuilderUser(request, response);
        List<CatalogView> catalogViews = builderService.listCatalogViews(ctx.ds(), ctx.userId());
        SaveForm form = new SaveForm(title, description, blockKind, blockTitle, sharedWithDistrict);

        try {
            BuilderQuerySpec spec = builderService.parseSpecJson(specJson);
            CompiledQueryPreview preview = builderService.preview(ctx.tenant(), ctx.ds(), ctx.userId(), spec);
            AiNarrativeResult narrative = builderService.generateVerifiedNarrative(
                    ctx.ds(), ctx.userId(), title, reportId, preview, redactInsteadOfBlock);
            String noticeText = narrative.generated()
                    ? "AI narrative completed with deterministic numeric verification (" + narrative.status() + ")."
                    : narrative.unavailableReason();
            return renderBuilder(
                    ctx,
                    model,
                    request,
                    catalogViews,
                    preview.specJson(),
                    form,
                    preview,
                    narrative,
                    reportId,
                    null,
                    noticeText);
        } catch (ReportException e) {
            response.setStatus(statusOf(e).value());
            return renderBuilder(
                    ctx,
                    model,
                    request,
                    catalogViews,
                    specJson.isBlank() ? defaultSpecJson(catalogViews) : specJson,
                    form,
                    null,
                    null,
                    reportId,
                    e.getMessage(),
                    null);
        }
    }

    @PostMapping("/save")
    @AuditsStudentAccess(action = "visual_report_builder")
    public String save(
            @RequestParam(name = "title", defaultValue = "") String title,
            @RequestParam(name = "description", defaultValue = "") String description,
            @RequestParam(name = "blockKind", defaultValue = "table") String blockKind,
            @RequestParam(name = "blockTitle", defaultValue = "") String blockTitle,
            @RequestParam(name = "sharedWithDistrict", defaultValue = "false") boolean sharedWithDistrict,
            @RequestParam(name = "specJson", defaultValue = "") String specJson,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        RequestCtx ctx = requireBuilderUser(request, response);
        List<CatalogView> catalogViews = builderService.listCatalogViews(ctx.ds(), ctx.userId());
        SaveForm form = new SaveForm(title, description, blockKind, blockTitle, sharedWithDistrict);

        try {
            BuilderQuerySpec spec = builderService.parseSpecJson(specJson);
            SavedVisualReport saved = builderService.saveReport(
                    ctx.ds(),
                    ctx.userId(),
                    new SaveVisualReportRequest(
                            title, description, blockKind, blockTitle, sharedWithDistrict, spec));
            return redirect(request, "/reports/builder?reportId=" + saved.report().id() + "&saved");
        } catch (ReportException e) {
            response.setStatus(statusOf(e).value());
            return renderBuilder(
                    ctx,
                    model,
                    request,
                    catalogViews,
                    specJson.isBlank() ? defaultSpecJson(catalogViews) : specJson,
                    form,
                    null,
                    null,
                    null,
                    e.getMessage(),
                    null);
        }
    }

    // ---- Rendering helpers ------------------------------------------------------------------------------

    private String renderBuilder(
            RequestCtx ctx,
            Model model,
            HttpServletRequest request,
            List<CatalogView> catalogViews,
            String specJson,
            SaveForm saveForm,
            CompiledQueryPreview preview,
            AiNarrativeResult narrative,
            Long loadedReportId,
            String error,
            String notice) {
        List<SavedVisualReport> savedReports = builderService.listSavedVisualReports(ctx.ds(), ctx.userId());
        AiAvailability aiAvailability = builderService.aiAvailability(ctx.ds());

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/reports/builder");
        model.addAttribute("catalogViews", catalogViews);
        model.addAttribute("catalogJson", serializeCatalogJson(catalogViews));
        model.addAttribute("savedReports", savedReports);
        model.addAttribute("saveForm", saveForm);
        model.addAttribute("specJson", specJson);
        model.addAttribute("preview", preview);
        model.addAttribute("narrative", narrative);
        model.addAttribute("aiAvailability", aiAvailability);
        model.addAttribute("mayShareDistrict", builderService.mayShareDistrictWide(ctx.ds(), ctx.userId()));
        model.addAttribute("loadedReportId", loadedReportId);
        model.addAttribute("error", error);
        model.addAttribute("notice", notice);
        return "reports/builder";
    }

    private static String serializeCatalogJson(List<CatalogView> views) {
        List<Map<String, Object>> payload = new ArrayList<>(views.size());
        for (CatalogView view : views) {
            List<Map<String, Object>> cols = new ArrayList<>(view.columns().size());
            for (CatalogColumn col : view.columns()) {
                Map<String, Object> colObj = new LinkedHashMap<>();
                colObj.put("name", col.name());
                colObj.put("dataType", col.dataType());
                cols.add(colObj);
            }
            Map<String, Object> viewObj = new LinkedHashMap<>();
            viewObj.put("qualifiedName", view.qualifiedName());
            viewObj.put("description", view.description());
            viewObj.put("columns", cols);
            payload.add(viewObj);
        }
        return JSON.writeValueAsString(payload);
    }

    private String defaultSpecJson(List<CatalogView> views) {
        if (views.isEmpty()) {
            return builderService.serializeSpecJson(new BuilderQuerySpec(
                    "reporting.students_v",
                    List.of("sis_id", "school_name", "grade_level", "status"),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    50));
        }
        CatalogView chosen = views.stream()
                .filter(v -> "reporting.students_v".equalsIgnoreCase(v.qualifiedName()))
                .findFirst()
                .orElse(views.getFirst());
        List<String> cols = chosen.columns().stream()
                .limit(4)
                .map(CatalogColumn::name)
                .toList();
        return builderService.serializeSpecJson(new BuilderQuerySpec(
                chosen.qualifiedName(),
                cols,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                50));
    }

    private static String notice(HttpServletRequest request) {
        if (request.getParameter("saved") != null) {
            return "The visual report and specification were saved.";
        }
        return null;
    }

    private static String redirect(HttpServletRequest request, String path) {
        request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
        return "redirect:" + path;
    }

    private record RequestCtx(long userId, TenantDescriptor tenant, DataSource ds) {}

    private RequestCtx requireBuilderUser(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Vary", "Cookie");
        if (!(request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        if (!builderService.mayUseBuilder(ds, id.longValue())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return new RequestCtx(id.longValue(), tenant, ds);
    }

    private static HttpStatus statusOf(ReportException e) {
        return switch (e.kind()) {
            case FORBIDDEN -> HttpStatus.FORBIDDEN;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case INVALID, PII_REJECTED -> HttpStatus.BAD_REQUEST;
        };
    }
}
