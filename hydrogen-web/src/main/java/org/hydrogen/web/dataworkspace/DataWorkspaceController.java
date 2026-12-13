package org.hydrogen.web.dataworkspace;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.domain.dataworkspace.CatalogView;
import org.hydrogen.domain.dataworkspace.DataWorkspaceAccess;
import org.hydrogen.domain.dataworkspace.DataWorkspaceAccessService;
import org.hydrogen.domain.dataworkspace.DataWorkspaceCsvExporter;
import org.hydrogen.domain.dataworkspace.DataWorkspaceService;
import org.hydrogen.domain.dataworkspace.QueryExecutionResult;
import org.hydrogen.domain.dataworkspace.SavedQuery;
import org.hydrogen.domain.dataworkspace.SavedQueryInput;
import org.hydrogen.domain.dataworkspace.SavedQueryService;
import org.hydrogen.domain.dataworkspace.SchemaCatalogService;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.students.FormState;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

/**
 * Two-pane SQL Data Workspace routes ({@code /data}, {@code /data/run}, {@code /data/export.csv},
 * {@code /data/saved}, {@code /data/saved/{id}/delete}).
 *
 * <p>Enabled on both {@code web} and dedicated {@code reporting} role nodes via
 * {@link ConditionalOnDataWorkspaceRole}. Every route is FERPA-audited, sets
 * {@code Cache-Control: private, no-store} and {@code Vary: Cookie}, enforces workspace permission
 * gating, and executes SQL strictly through {@link DataWorkspaceService} ({@code TsqlAllowlistValidator}
 * + {@code SqlEngineShapeVerifier} + {@code sis_query}).
 */
@Controller
@ConditionalOnDataWorkspaceRole
@AuditsStudentAccess(action = "data_workspace")
public class DataWorkspaceController {

    private static final String DEFAULT_SQL =
            "SELECT TOP 25 sis_id, last_name, first_name, school_name, grade_level\n"
                    + "FROM reporting.students_v\n"
                    + "ORDER BY last_name, first_name";

    private final DataWorkspaceWeb web;
    private final DataWorkspaceAccessService accessService;
    private final SchemaCatalogService catalogService;
    private final SavedQueryService savedQueryService;
    private final DataWorkspaceService workspaceService;
    private final DataWorkspaceCsvExporter csvExporter;

    public DataWorkspaceController(
            DataWorkspaceWeb web,
            DataWorkspaceAccessService accessService,
            SchemaCatalogService catalogService,
            SavedQueryService savedQueryService,
            DataWorkspaceService workspaceService,
            DataWorkspaceCsvExporter csvExporter) {
        this.web = Objects.requireNonNull(web, "web");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.catalogService = Objects.requireNonNull(catalogService, "catalogService");
        this.savedQueryService = Objects.requireNonNull(savedQueryService, "savedQueryService");
        this.workspaceService = Objects.requireNonNull(workspaceService, "workspaceService");
        this.csvExporter = Objects.requireNonNull(csvExporter, "csvExporter");
    }

    @GetMapping("/data")
    @AuditsStudentAccess(action = "viewed_data_workspace")
    public ModelAndView index(
            @RequestParam(name = "savedQueryId", required = false) Long savedQueryId,
            @RequestParam(name = "notice", required = false) String notice,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = DataWorkspaceWeb.actor(request);
        DataSource ds = web.ds();
        DataWorkspaceAccess access = requireAccess(ds, actor);

        SavedQuery selected = loadSelectedOrThrow(ds, actor, savedQueryId);
        String sql = selected != null ? selected.sqlText() : DEFAULT_SQL;

        return web.page("dataworkspace/index", buildModel(
                request, ds, actor, access, selected, sql, null, DataWorkspaceWeb.noticeText(notice), false,
                FormState.empty()));
    }

    @PostMapping("/data/run")
    @AuditsStudentAccess(action = "ran_data_workspace_query")
    public ModelAndView run(
            @RequestParam(name = "sql", required = false) String sql,
            @RequestParam(name = "savedQueryId", required = false) Long savedQueryId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = DataWorkspaceWeb.actor(request);
        TenantDescriptor tenant = web.tenant();
        DataSource ds = web.ds();
        DataWorkspaceAccess access = requireAccess(ds, actor);

        SavedQuery selected = loadSelectedOrThrow(ds, actor, savedQueryId);
        String sqlToRun = (sql != null && !sql.isBlank())
                ? sql
                : (selected != null ? selected.sqlText() : (sql == null ? "" : sql));

        QueryExecutionResult result = workspaceService.executePreview(ds, tenant, actor, sqlToRun);
        HttpStatus status = httpStatusFor(result);
        return web.withStatus("dataworkspace/index", buildModel(
                request, ds, actor, access, selected, sqlToRun, result, null, false, FormState.empty()), status);
    }

    @PostMapping("/data/export.csv")
    @AuditsStudentAccess(action = "exported_data_workspace_csv")
    public ResponseEntity<String> exportCsv(
            @RequestParam(name = "sql", required = false) String sql,
            @RequestParam(name = "savedQueryId", required = false) Long savedQueryId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = DataWorkspaceWeb.actor(request);
        TenantDescriptor tenant = web.tenant();
        DataSource ds = web.ds();
        requireAccess(ds, actor);

        SavedQuery selected = loadSelectedOrThrow(ds, actor, savedQueryId);
        String sqlToRun = (sql != null && !sql.isBlank())
                ? sql
                : (selected != null ? selected.sqlText() : (sql == null ? "" : sql));

        QueryExecutionResult result = workspaceService.executeExport(ds, tenant, actor, sqlToRun);
        if (!result.ok()) {
            return ResponseEntity.status(httpStatusFor(result))
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                    .body(result.errorMessage() == null ? "Query could not be exported." : result.errorMessage());
        }

        // UTF-8 BOM so spreadsheet software opens accented student names cleanly.
        String csv = "\uFEFF" + csvExporter.export(result);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"query-results.csv\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csv);
    }

    @PostMapping("/data/saved")
    @AuditsStudentAccess(action = "saved_data_workspace_query")
    public ModelAndView saveQuery(
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = DataWorkspaceWeb.actor(request);
        DataSource ds = web.ds();
        DataWorkspaceAccess access = requireAccess(ds, actor);

        String title = form.getOrDefault("title", "");
        String description = form.getOrDefault("description", "");
        String sql = form.getOrDefault("sql", "");
        String sharedRaw = form.getOrDefault("sharedWithDistrict", "");
        boolean sharedWithDistrict = "1".equals(sharedRaw)
                || "true".equalsIgnoreCase(sharedRaw)
                || "on".equalsIgnoreCase(sharedRaw);

        Long schoolId = access.districtWide() || access.schoolIds().isEmpty()
                ? null
                : access.schoolIds().iterator().next();

        ServiceResult<SavedQuery> created = savedQueryService.create(
                ds,
                actor,
                new SavedQueryInput(title, description, sql, sharedWithDistrict, schoolId),
                access.canShareDistrict());

        if (created.ok()) {
            return web.redirect("/data?savedQueryId=" + created.value().id() + "&notice=saved");
        }

        return web.withStatus(
                "dataworkspace/index",
                buildModel(
                        request,
                        ds,
                        actor,
                        access,
                        null,
                        sql,
                        null,
                        null,
                        true,
                        FormState.of(form, created.problems())),
                HttpStatus.UNPROCESSABLE_CONTENT);
    }

    @PostMapping("/data/saved/{id}/delete")
    @AuditsStudentAccess(action = "deleted_data_workspace_query")
    public ModelAndView deleteSavedQuery(
            @PathVariable("id") long id,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = DataWorkspaceWeb.actor(request);
        DataSource ds = web.ds();
        requireAccess(ds, actor);

        boolean deleted = savedQueryService.delete(ds, actor, id);
        if (!deleted) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return web.redirect("/data?notice=deleted");
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private DataWorkspaceAccess requireAccess(DataSource ds, long actor) {
        DataWorkspaceAccess access = accessService.accessOf(ds, actor);
        if (!access.canUseWorkspace()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return access;
    }

    private SavedQuery loadSelectedOrThrow(DataSource ds, long actor, Long savedQueryId) {
        if (savedQueryId == null) {
            return null;
        }
        return savedQueryService.findAccessible(ds, actor, savedQueryId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private static HttpStatus httpStatusFor(QueryExecutionResult result) {
        if (result.ok()) {
            return HttpStatus.OK;
        }
        if (result.rateLimited()) {
            return HttpStatus.TOO_MANY_REQUESTS;
        }
        return HttpStatus.UNPROCESSABLE_CONTENT;
    }

    private Map<String, Object> buildModel(
            HttpServletRequest request,
            DataSource ds,
            long actor,
            DataWorkspaceAccess access,
            SavedQuery selected,
            String sql,
            QueryExecutionResult result,
            String notice,
            boolean saveFormOpen,
            FormState saveForm) {
        List<CatalogView> allViews = catalogService.listViews(ds);
        List<CatalogView> reportingViews = new ArrayList<>();
        List<CatalogView> planViews = new ArrayList<>();
        for (CatalogView v : allViews) {
            if ("reporting_plans".equalsIgnoreCase(v.schemaName())) {
                planViews.add(v);
            } else {
                reportingViews.add(v);
            }
        }

        List<SavedQuery> myQueries = savedQueryService.listMyQueries(ds, actor);
        List<SavedQuery> sharedQueries = savedQueryService.listSharedQueries(ds, actor);
        String currentPath = selected != null ? "/data?savedQueryId=" + selected.id() : "/data";

        DataWorkspacePage page = new DataWorkspacePage(
                web.tenant().displayName(),
                access.scopeLabel(),
                PrivacyBlurFilter.isBlurred(request),
                currentPath,
                actor,
                access.canShareDistrict(),
                reportingViews,
                planViews,
                myQueries,
                sharedQueries,
                selected,
                sql,
                result,
                workspaceService.settings().previewRowCap(),
                workspaceService.settings().exportRowCap(),
                notice,
                saveFormOpen,
                saveForm);

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("page", page);
        return model;
    }
}
