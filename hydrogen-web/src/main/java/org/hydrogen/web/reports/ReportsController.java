package org.hydrogen.web.reports;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.reports.BlockReport;
import org.hydrogen.domain.reports.BlockReportService;
import org.hydrogen.domain.reports.ExecutedBlockReport;
import org.hydrogen.domain.reports.ReportBlock;
import org.hydrogen.domain.reports.ReportException;
import org.hydrogen.domain.reports.ReportSchedule;
import org.hydrogen.domain.reports.ScheduledReportEmailService;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.domain.roles.RoleSummary;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.View;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Web controller for unified JSON-defined block reports and count-only scheduled email delivery.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class ReportsController {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private final BlockReportService reports;
    private final ScheduledReportEmailService schedules;
    private final RoleService roles;
    private final TenantPoolManager pools;

    public ReportsController(
            BlockReportService reports,
            ScheduledReportEmailService schedules,
            RoleService roles,
            TenantPoolManager pools) {
        this.reports = Objects.requireNonNull(reports, "reports");
        this.schedules = Objects.requireNonNull(schedules, "schedules");
        this.roles = Objects.requireNonNull(roles, "roles");
        this.pools = Objects.requireNonNull(pools, "pools");
    }

    public record NewReportForm(
            String title,
            String description,
            String blockKind,
            String blockTitle,
            String blockSql,
            String blocksJson,
            boolean sharedWithDistrict) {

        static final NewReportForm EMPTY = new NewReportForm(
                "",
                "",
                "metric",
                "Enrolled students",
                "SELECT COUNT(*) AS student_count FROM reporting.students_v",
                "",
                false);
    }

    public record NewScheduleForm(String cronExpr, List<String> recipientRoles) {
        static final NewScheduleForm EMPTY = new NewScheduleForm("0 7 * * 1-5", List.of());
    }

    @GetMapping("/reports")
    @AuditsStudentAccess("reports.index.view")
    public String index(
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        RequestCtx ctx = requireReportUser(request, response);
        return renderIndex(ctx, model, request, NewReportForm.EMPTY, null, notice(request));
    }

    @PostMapping("/reports")
    @AuditsStudentAccess("reports.create")
    public String create(
            @RequestParam(name = "title", defaultValue = "") String title,
            @RequestParam(name = "description", defaultValue = "") String description,
            @RequestParam(name = "blocksJson", required = false) String blocksJson,
            @RequestParam(name = "blockKind", defaultValue = "table") String blockKind,
            @RequestParam(name = "blockTitle", defaultValue = "") String blockTitle,
            @RequestParam(name = "blockSql", defaultValue = "") String blockSql,
            @RequestParam(name = "sharedWithDistrict", defaultValue = "false") boolean sharedWithDistrict,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        RequestCtx ctx = requireReportUser(request, response);
        NewReportForm form = new NewReportForm(
                title,
                description,
                blockKind,
                blockTitle,
                blockSql,
                blocksJson == null ? "" : blocksJson,
                sharedWithDistrict);
        try {
            List<ReportBlock> parsedBlocks = resolveBlocksFromForm(blocksJson, blockKind, blockTitle, blockSql);
            BlockReport created = reports.createReport(
                    ctx.ds(),
                    ctx.userId(),
                    new BlockReportService.CreateReportRequest(
                            title, description, parsedBlocks, sharedWithDistrict));
            return redirect(request, "/reports/" + created.id() + "?created");
        } catch (ReportException e) {
            response.setStatus(statusOf(e).value());
            return renderIndex(ctx, model, request, form, e.getMessage(), null);
        }
    }

    @GetMapping("/reports/{id}")
    @AuditsStudentAccess("reports.show.execute")
    public String show(
            @PathVariable("id") long reportId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        RequestCtx ctx = requireReportUser(request, response);
        try {
            ExecutedBlockReport executed =
                    reports.executeReport(ctx.tenant(), ctx.ds(), ctx.userId(), reportId);
            return renderShow(ctx, model, request, executed, NewScheduleForm.EMPTY, null, notice(request));
        } catch (ReportException e) {
            throw new ResponseStatusException(statusOf(e), e.getMessage(), e);
        }
    }

    @PostMapping("/reports/{id}/schedules")
    @AuditsStudentAccess("reports.schedule.create")
    public String createSchedule(
            @PathVariable("id") long reportId,
            @RequestParam(name = "cronExpr", defaultValue = "") String cronExpr,
            @RequestParam(name = "recipientRoles", required = false) List<String> recipientRoles,
            @RequestParam(name = "recipientRolesJson", required = false) String recipientRolesJson,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        RequestCtx ctx = requireReportUser(request, response);
        List<String> submittedRoles = recipientRoles == null ? List.of() : recipientRoles;
        try {
            List<String> resolvedRoles = resolveRecipientRoles(recipientRoles, recipientRolesJson);
            submittedRoles = resolvedRoles;
            schedules.createSchedule(
                    ctx.ds(),
                    ctx.userId(),
                    reportId,
                    new ScheduledReportEmailService.CreateScheduleRequest(cronExpr, resolvedRoles));
            return redirect(request, "/reports/" + reportId + "?scheduled");
        } catch (ReportException e) {
            if (e.kind() == ReportException.Kind.NOT_FOUND) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
            }
            HttpStatus status = statusOf(e);
            ExecutedBlockReport executed;
            try {
                executed = reports.executeReport(ctx.tenant(), ctx.ds(), ctx.userId(), reportId);
            } catch (ReportException cannotRerender) {
                // The page behind the form cannot be rebuilt either; answer with the original refusal.
                throw new ResponseStatusException(status, e.getMessage(), e);
            }
            response.setStatus(status.value());
            return renderShow(
                    ctx, model, request, executed, new NewScheduleForm(cronExpr, submittedRoles), e.getMessage(), null);
        }
    }

    @PostMapping("/reports/{id}/schedules/{scheduleId}/deactivate")
    @AuditsStudentAccess("reports.schedule.deactivate")
    public String deactivateSchedule(
            @PathVariable("id") long reportId,
            @PathVariable("scheduleId") long scheduleId,
            HttpServletRequest request,
            HttpServletResponse response) {
        RequestCtx ctx = requireReportUser(request, response);
        try {
            schedules.deactivateSchedule(ctx.ds(), ctx.userId(), reportId, scheduleId);
            return redirect(request, "/reports/" + reportId + "?unscheduled");
        } catch (ReportException e) {
            throw new ResponseStatusException(statusOf(e), e.getMessage(), e);
        }
    }

    // ---- Rendering & form helpers -----------------------------------------------------------------------

    private List<ReportBlock> resolveBlocksFromForm(
            String blocksJson, String blockKind, String blockTitle, String blockSql) {
        if (blocksJson != null && !blocksJson.isBlank()) {
            return reports.parseBlocksJson(blocksJson);
        }
        ReportBlock.Kind kind;
        try {
            kind = ReportBlock.Kind.fromString(blockKind);
        } catch (IllegalArgumentException e) {
            throw new ReportException(ReportException.Kind.INVALID, e.getMessage(), e);
        }
        String effectiveTitle = (blockTitle == null || blockTitle.isBlank()) ? "Block 1" : blockTitle.trim();
        return List.of(new ReportBlock("block_1", kind, effectiveTitle, blockSql == null ? "" : blockSql));
    }

    private static List<String> resolveRecipientRoles(List<String> formList, String rawJson) {
        if (rawJson != null && !rawJson.isBlank()) {
            try {
                List<String> parsed = JSON.readValue(rawJson, STRING_LIST);
                return parsed == null ? List.of() : List.copyOf(parsed);
            } catch (RuntimeException e) {
                throw new ReportException(
                        ReportException.Kind.INVALID, "recipientRolesJson must be a JSON array of role keys.", e);
            }
        }
        if (formList == null) {
            return List.of();
        }
        List<String> cleaned = new ArrayList<>();
        for (String item : formList) {
            if (item != null && !item.isBlank()) {
                cleaned.add(item.trim());
            }
        }
        return List.copyOf(cleaned);
    }

    private String renderIndex(
            RequestCtx ctx,
            Model model,
            HttpServletRequest request,
            NewReportForm form,
            String error,
            String notice) {
        List<BlockReport> visible = reports.listVisibleReports(ctx.ds(), ctx.userId());
        model.addAttribute("reports", visible);
        model.addAttribute("form", form);
        model.addAttribute("mayShareDistrict", reports.mayShareDistrictWide(ctx.ds(), ctx.userId()));
        shell(model, ctx, request, "/reports", error, notice);
        return "reports/index";
    }

    private String renderShow(
            RequestCtx ctx,
            Model model,
            HttpServletRequest request,
            ExecutedBlockReport executed,
            NewScheduleForm scheduleForm,
            String error,
            String notice) {
        List<ReportSchedule> reportSchedules =
                schedules.listSchedulesForReport(ctx.ds(), ctx.userId(), executed.report().id());
        List<RoleSummary> availableRoles = roles.summaries(ctx.ds());
        boolean maySchedule = executed.report().ownerUserId() == ctx.userId()
                || roles.accessOf(ctx.ds(), ctx.userId()).isDistrictAdmin();
        model.addAttribute("executed", executed);
        model.addAttribute("schedules", reportSchedules);
        model.addAttribute("availableRoles", availableRoles);
        model.addAttribute("scheduleForm", scheduleForm);
        model.addAttribute("maySchedule", maySchedule);
        shell(model, ctx, request, "/reports/" + executed.report().id(), error, notice);
        return "reports/show";
    }

    private static void shell(
            Model model,
            RequestCtx ctx,
            HttpServletRequest request,
            String currentPath,
            String error,
            String notice) {
        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", currentPath);
        model.addAttribute("error", error);
        model.addAttribute("notice", notice);
    }

    private static String notice(HttpServletRequest request) {
        if (request.getParameter("created") != null) {
            return "The block report was created.";
        }
        if (request.getParameter("scheduled") != null) {
            return "The count-only email schedule was created.";
        }
        if (request.getParameter("unscheduled") != null) {
            return "The email schedule was turned off.";
        }
        return null;
    }

    private static String redirect(HttpServletRequest request, String path) {
        request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
        return "redirect:" + path;
    }

    private record RequestCtx(long userId, TenantDescriptor tenant, DataSource ds) {}

    private RequestCtx requireReportUser(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Vary", "Cookie");
        if (!(request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        if (!reports.mayUseReports(ds, id.longValue())) {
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
