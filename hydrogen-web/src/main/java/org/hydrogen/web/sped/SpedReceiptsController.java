package org.hydrogen.web.sped;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.AccommodationReceiptAuditMatrix;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.PlanReceiptAuditRow;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.TeacherAccommodationQueueItem;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedAccommodationReceiptService;
import org.hydrogen.domain.sped.SpedNotFoundException;
import org.hydrogen.domain.sped.SpedValidationException;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

/**
 * Web controller for Phase 2 Teacher Tier-1 Accommodation Read-Receipts ({@code /sped/accommodations/my-receipts})
 * and the Case-Manager / Director compliance audit matrix ({@code /sped/accommodations/audit}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "sped_receipts")
public class SpedReceiptsController {

    private final SpedWeb web;
    private final SpedAccessService accessService;
    private final SpedAccommodationReceiptService receiptService;

    public SpedReceiptsController(
            SpedWeb web,
            SpedAccessService accessService,
            SpedAccommodationReceiptService receiptService) {
        this.web = Objects.requireNonNull(web, "web");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.receiptService = Objects.requireNonNull(receiptService, "receiptService");
    }

    @ExceptionHandler(SpedAccessDeniedException.class)
    public ResponseEntity<Void> handleDenied(SpedAccessDeniedException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    @ExceptionHandler(SpedNotFoundException.class)
    public ResponseEntity<Void> handleNotFound(SpedNotFoundException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
    }

    @ExceptionHandler(SpedValidationException.class)
    public ResponseEntity<Void> handleValidation(SpedValidationException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).build();
    }

    @GetMapping("/sped/accommodations/my-receipts")
    @AuditsStudentAccess(action = "viewed_teacher_accomm_receipts")
    public ModelAndView myReceipts(
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "status", required = false, defaultValue = "all") String status,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();

        List<TeacherAccommodationQueueItem> allItems =
                receiptService.listMyStudentsAccommodationsQueue(ds, actor, schoolYearId);

        int acknowledgedCount = (int) allItems.stream().filter(TeacherAccommodationQueueItem::acknowledged).count();
        int pendingCount = allItems.size() - acknowledgedCount;

        String cleanStatus = (status == null || status.isBlank()) ? "all" : status.trim().toLowerCase(Locale.ROOT);
        List<TeacherAccommodationQueueItem> filtered = switch (cleanStatus) {
            case "pending" -> allItems.stream().filter(i -> !i.acknowledged()).toList();
            case "acknowledged" -> allItems.stream().filter(TeacherAccommodationQueueItem::acknowledged).toList();
            default -> allItems;
        };

        boolean canViewAudit = accessService.hasPermission(ds, actor, SpedAccessService.PERM_VIEW_PLANS)
                || accessService.hasPermission(ds, actor, SpedAccessService.PERM_MANAGE_IEP)
                || accessService.hasPermission(ds, actor, SpedAccessService.PERM_MANAGE_504);

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/sped/accommodations/my-receipts");
        model.put("items", filtered);
        model.put("totalCount", allItems.size());
        model.put("acknowledgedCount", acknowledgedCount);
        model.put("pendingCount", pendingCount);
        model.put("statusFilter", cleanStatus);
        model.put("canViewAudit", canViewAudit);
        SpedWeb.putPivotFlags(model, web.pivotFlags(accessService, actor));
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.RECEIPTS));
        return web.page("sped/receipts_my", model);
    }

    @PostMapping("/sped/accommodations/{supportPlanId}/acknowledge")
    @AuditsStudentAccess(action = "acknowledged_accommodations")
    public ModelAndView acknowledgeAccommodations(
            @PathVariable("supportPlanId") long supportPlanId,
            @RequestParam(name = "sectionId", required = false) String sectionId,
            @RequestParam(name = "status", required = false) String status,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        receiptService.acknowledgePlanAccommodations(
                web.ds(), actor, supportPlanId, SpedWeb.parseLongOrNull(sectionId));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.RECEIPTS, "Accommodation review acknowledged.");
        String cleanStatus = status == null ? "" : status.trim().toLowerCase(Locale.ROOT);
        if ("pending".equals(cleanStatus) || "acknowledged".equals(cleanStatus)) {
            return web.redirect("/sped/accommodations/my-receipts?status=" + cleanStatus);
        }
        return web.redirect("/sped/accommodations/my-receipts");
    }

    @GetMapping("/sped/accommodations/audit")
    @AuditsStudentAccess(action = "viewed_accomm_receipts_audit")
    public ModelAndView auditMatrix(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "onlyIncomplete", required = false) String onlyIncomplete,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();

        AccommodationReceiptAuditMatrix matrix =
                receiptService.loadComplianceAuditMatrix(ds, actor, schoolId, schoolYearId);

        boolean incompleteOnly = SpedWeb.ticked(onlyIncomplete);
        List<PlanReceiptAuditRow> plans = incompleteOnly
                ? matrix.plans().stream()
                        .filter(p -> p.assignedTeacherCount() > p.acknowledgedTeacherCount())
                        .toList()
                : matrix.plans();

        int pendingAssignments = Math.max(0, matrix.totalAssignments() - matrix.acknowledgedAssignments());

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/sped/accommodations/audit");
        model.put("matrix", matrix);
        model.put("plans", plans);
        model.put("pendingAssignments", pendingAssignments);
        model.put("onlyIncomplete", incompleteOnly);
        model.put("canAcknowledgeOwn", accessService.canAcknowledgeAccommodations(ds, actor));
        SpedWeb.putPivotFlags(model, web.pivotFlags(accessService, actor));
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.RECEIPTS));
        return web.page("sped/receipts_audit", model);
    }
}
