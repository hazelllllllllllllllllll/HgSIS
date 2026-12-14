package org.hydrogen.web.sped;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.AssignServiceProviderCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.CosignDecisionCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.GroupStudentSessionItem;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.LogGroupServiceSessionCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.LogServiceSessionCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.ServiceComplianceDashboard;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.ServiceComplianceRow;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.ServiceDeliverySession;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedNotFoundException;
import org.hydrogen.domain.sped.SpedServiceDeliveryService;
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
 * Web controller for Phase 2 Related-Service Delivery Capture (individual and multi-student group sessions),
 * prescribed-vs-delivered compliance variance %, provider assignments, and the clinical supervisor co-sign queue.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "sped_service_delivery")
public class SpedServiceDeliveryController {

    private static final BigDecimal HUNDRED = new BigDecimal("100.00");
    private static final int MAX_RECENT_SESSIONS = 30;

    private final SpedWeb web;
    private final SpedAccessService accessService;
    private final SpedServiceDeliveryService serviceDeliveryService;

    public SpedServiceDeliveryController(
            SpedWeb web,
            SpedAccessService accessService,
            SpedServiceDeliveryService serviceDeliveryService) {
        this.web = Objects.requireNonNull(web, "web");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.serviceDeliveryService = Objects.requireNonNull(serviceDeliveryService, "serviceDeliveryService");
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

    @GetMapping("/sped/services")
    @AuditsStudentAccess(action = "viewed_service_delivery_desk")
    public ModelAndView serviceDeliveryDesk(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "providerUserId", required = false) Long providerUserId,
            @RequestParam(name = "fromDate", required = false) String fromDate,
            @RequestParam(name = "toDate", required = false) String toDate,
            @RequestParam(name = "belowTargetOnly", required = false) String belowTargetOnly,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        accessService.requirePermission(ds, actor, SpedAccessService.PERM_SERVICE_DELIVERY);

        LocalDate parsedFrom = SpedWeb.parseDateOrNull(fromDate);
        LocalDate parsedTo = SpedWeb.parseDateOrNull(toDate);
        if (parsedFrom != null && parsedTo != null && parsedTo.isBefore(parsedFrom)) {
            throw new SpedValidationException("toDate must not precede fromDate");
        }

        ServiceComplianceDashboard dashboard = serviceDeliveryService.loadComplianceDashboard(
                ds, actor, schoolId, providerUserId, parsedFrom, parsedTo);

        boolean filterBelowTarget = SpedWeb.ticked(belowTargetOnly);
        List<ServiceComplianceRow> displayedRows = filterBelowTarget
                ? dashboard.rows().stream()
                        .filter(r -> r.compliancePct().compareTo(HUNDRED) < 0
                                || r.makeupOwedMinutes().compareTo(BigDecimal.ZERO) > 0)
                        .toList()
                : dashboard.rows();

        BigDecimal overallFulfillmentPct = computeOverallPct(
                dashboard.totalDeliveredMinutes(), dashboard.totalPrescribedMinutes());

        List<ServiceDeliverySession> recentSessions = loadRecentSessions(ds, actor, dashboard.rows());

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/sped/services");
        model.put("dashboard", dashboard);
        model.put("rows", displayedRows);
        model.put("recentSessions", recentSessions);
        model.put("overallFulfillmentPct", overallFulfillmentPct);
        model.put("fromDate", parsedFrom != null ? parsedFrom.toString() : "");
        model.put("toDate", parsedTo != null ? parsedTo.toString() : "");
        model.put("belowTargetOnly", filterBelowTarget);
        model.put("today", LocalDate.now().toString());
        model.put("canCosign", accessService.canCosignServices(ds, actor));
        SpedWeb.putPivotFlags(model, web.pivotFlags(accessService, actor));
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.SERVICES));
        return web.page("sped/services", model);
    }

    @PostMapping("/sped/services/sessions")
    @AuditsStudentAccess(action = "logged_service_session")
    public ModelAndView logServiceSession(
            @RequestParam(name = "selectedServiceKeys", required = false) List<String> selectedServiceKeys,
            @RequestParam(name = "supportPlanId", required = false) String supportPlanId,
            @RequestParam(name = "planServiceMinutesId", required = false) String planServiceMinutesId,
            @RequestParam(name = "sessionDate") String sessionDate,
            @RequestParam(name = "startTimeLocal", required = false) String startTimeLocal,
            @RequestParam(name = "endTimeLocal", required = false) String endTimeLocal,
            @RequestParam(name = "deliveryMode", required = false, defaultValue = "individual") String deliveryMode,
            @RequestParam(name = "sessionStatus", required = false, defaultValue = "delivered") String sessionStatus,
            @RequestParam(name = "missedReasonCode", required = false) String missedReasonCode,
            @RequestParam(name = "deliveredMinutes", required = false) String deliveredMinutes,
            @RequestParam(name = "makeupSession", required = false) String makeupSession,
            @RequestParam(name = "makeupOwedMinutes", required = false) String makeupOwedMinutes,
            @RequestParam(name = "cptHcpcsCode", required = false) String cptHcpcsCode,
            @RequestParam(name = "icd10Code", required = false) String icd10Code,
            @RequestParam(name = "sessionNote", required = false) String sessionNote,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();

        LocalDate date = SpedWeb.parseDateOrNull(sessionDate);
        if (date == null) {
            throw new SpedValidationException("sessionDate is required");
        }
        LocalTime startTime = SpedWeb.parseTimeOrNull(startTimeLocal);
        LocalTime endTime = SpedWeb.parseTimeOrNull(endTimeLocal);

        List<ServiceKey> keys = parseSelectedServiceKeys(selectedServiceKeys);
        if (keys.size() > 1) {
            List<GroupStudentSessionItem> items = new ArrayList<>(keys.size());
            for (ServiceKey key : keys) {
                String suffix = "_" + key.planServiceMinutesId();
                String itemStatus = firstNonBlank(request.getParameter("status" + suffix), sessionStatus, "delivered");
                String itemMissed = firstNonBlank(request.getParameter("missedReason" + suffix), missedReasonCode, null);
                BigDecimal itemMinutes = firstDecimal(
                        request.getParameter("minutes" + suffix), deliveredMinutes, BigDecimal.ZERO);
                boolean itemMakeup = request.getParameter("makeup" + suffix) != null
                        ? SpedWeb.ticked(request.getParameter("makeup" + suffix))
                        : SpedWeb.ticked(makeupSession);
                BigDecimal itemMakeupOwed = firstDecimal(
                        request.getParameter("makeupOwed" + suffix), makeupOwedMinutes, BigDecimal.ZERO);
                String itemCpt = firstNonBlank(request.getParameter("cpt" + suffix), cptHcpcsCode, null);
                String itemIcd10 = firstNonBlank(request.getParameter("icd10" + suffix), icd10Code, null);
                String itemNote = firstNonBlank(request.getParameter("note" + suffix), sessionNote, null);
                items.add(new GroupStudentSessionItem(
                        key.supportPlanId(),
                        key.planServiceMinutesId(),
                        itemStatus,
                        itemMissed,
                        itemMinutes,
                        itemMakeup,
                        itemMakeupOwed,
                        itemCpt,
                        itemIcd10,
                        itemNote));
            }
            String mode = (deliveryMode == null || deliveryMode.isBlank() || "individual".equalsIgnoreCase(deliveryMode))
                    ? "small_group"
                    : deliveryMode;
            List<ServiceDeliverySession> created = serviceDeliveryService.logGroupServiceSession(
                    ds, actor, new LogGroupServiceSessionCommand(date, startTime, endTime, mode, items));
            SpedWeb.flashNotice(
                    request,
                    SpedWeb.NoticePage.SERVICES,
                    "Logged group service session for " + created.size() + " students.");
            return web.redirect("/sped/services");
        }

        long resolvedPlanId;
        long resolvedServiceMinutesId;
        String resolvedStatus = sessionStatus;
        String resolvedMissed = missedReasonCode;
        BigDecimal resolvedMinutes = SpedWeb.parseBigDecimalOrNull(deliveredMinutes);
        boolean resolvedMakeup = SpedWeb.ticked(makeupSession);
        BigDecimal resolvedMakeupOwed = SpedWeb.parseBigDecimalOrNull(makeupOwedMinutes);
        String resolvedCpt = cptHcpcsCode;
        String resolvedIcd10 = icd10Code;
        String resolvedNote = sessionNote;

        if (keys.size() == 1) {
            ServiceKey key = keys.getFirst();
            resolvedPlanId = key.supportPlanId();
            resolvedServiceMinutesId = key.planServiceMinutesId();
            String suffix = "_" + resolvedServiceMinutesId;
            resolvedStatus = firstNonBlank(request.getParameter("status" + suffix), sessionStatus, "delivered");
            resolvedMissed = firstNonBlank(request.getParameter("missedReason" + suffix), missedReasonCode, null);
            resolvedMinutes = firstDecimal(
                    request.getParameter("minutes" + suffix), deliveredMinutes, BigDecimal.ZERO);
            if (request.getParameter("makeup" + suffix) != null) {
                resolvedMakeup = SpedWeb.ticked(request.getParameter("makeup" + suffix));
            }
            resolvedMakeupOwed = firstDecimal(
                    request.getParameter("makeupOwed" + suffix), makeupOwedMinutes, BigDecimal.ZERO);
            resolvedCpt = firstNonBlank(request.getParameter("cpt" + suffix), cptHcpcsCode, null);
            resolvedIcd10 = firstNonBlank(request.getParameter("icd10" + suffix), icd10Code, null);
            resolvedNote = firstNonBlank(request.getParameter("note" + suffix), sessionNote, null);
        } else {
            Long parsedPlan = SpedWeb.parseLongOrNull(supportPlanId);
            Long parsedPsm = SpedWeb.parseLongOrNull(planServiceMinutesId);
            if (parsedPlan == null || parsedPsm == null) {
                throw new SpedValidationException("Select at least one student service to log.");
            }
            resolvedPlanId = parsedPlan;
            resolvedServiceMinutesId = parsedPsm;
        }

        serviceDeliveryService.logServiceSession(
                ds,
                actor,
                new LogServiceSessionCommand(
                        resolvedPlanId,
                        resolvedServiceMinutesId,
                        date,
                        startTime,
                        endTime,
                        deliveryMode,
                        resolvedStatus,
                        SpedWeb.clean(resolvedMissed),
                        resolvedMinutes != null ? resolvedMinutes : BigDecimal.ZERO,
                        resolvedMakeup,
                        resolvedMakeupOwed != null ? resolvedMakeupOwed : BigDecimal.ZERO,
                        SpedWeb.clean(resolvedCpt),
                        SpedWeb.clean(resolvedIcd10),
                        SpedWeb.clean(resolvedNote)));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.SERVICES, "Service delivery session logged.");
        return web.redirect("/sped/services");
    }

    @PostMapping("/sped/services/sessions/{sessionId}/void")
    @AuditsStudentAccess(action = "voided_service_session")
    public ModelAndView voidServiceSession(
            @PathVariable("sessionId") long sessionId,
            @RequestParam(name = "voidReason") String voidReason,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        serviceDeliveryService.voidServiceSession(web.ds(), actor, sessionId, voidReason);
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.SERVICES, "Service delivery session voided.");
        return web.redirect("/sped/services");
    }

    @PostMapping("/students/{studentId}/sped/plans/{planId}/providers")
    @AuditsStudentAccess(action = "assigned_service_provider")
    public ModelAndView assignServiceProvider(
            @PathVariable("studentId") long studentId,
            @PathVariable("planId") long planId,
            @RequestParam(name = "planServiceMinutesId", required = false) String planServiceMinutesId,
            @RequestParam(name = "providerUserId") long providerUserId,
            @RequestParam(name = "discipline") String discipline,
            @RequestParam(name = "providerNpi", required = false) String providerNpi,
            @RequestParam(name = "requiresCosign", required = false) String requiresCosign,
            @RequestParam(name = "supervisorUserId", required = false) String supervisorUserId,
            @RequestParam(name = "startsOn", required = false) String startsOn,
            @RequestParam(name = "endsOn", required = false) String endsOn,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        serviceDeliveryService.assignServiceProvider(
                web.ds(),
                actor,
                studentId,
                new AssignServiceProviderCommand(
                        planId,
                        SpedWeb.parseLongOrNull(planServiceMinutesId),
                        providerUserId,
                        discipline,
                        SpedWeb.clean(providerNpi),
                        SpedWeb.ticked(requiresCosign),
                        SpedWeb.parseLongOrNull(supervisorUserId),
                        SpedWeb.parseDateOrNull(startsOn),
                        SpedWeb.parseDateOrNull(endsOn)));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Related-service provider assigned.");
        return web.redirect("/students/" + studentId + "/sped?planId=" + planId);
    }

    @GetMapping("/sped/services/cosign")
    @AuditsStudentAccess(action = "viewed_service_cosign_queue")
    public ModelAndView cosignQueue(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();

        List<ServiceDeliverySession> pendingSessions =
                serviceDeliveryService.listPendingCosignQueue(ds, actor, schoolId);
        long eligibleCount = pendingSessions.stream()
                .filter(s -> s.providerUserId() != actor)
                .count();
        long selfLoggedCount = pendingSessions.size() - eligibleCount;

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/sped/services/cosign");
        model.put("sessions", pendingSessions);
        model.put("actorUserId", actor);
        model.put("eligibleCount", (int) eligibleCount);
        model.put("selfLoggedCount", (int) selfLoggedCount);
        SpedWeb.putPivotFlags(model, web.pivotFlags(accessService, actor));
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.COSIGN));
        return web.page("sped/cosign", model);
    }

    @PostMapping("/sped/services/sessions/{sessionId}/cosign")
    @AuditsStudentAccess(action = "cosigned_service_session")
    public ModelAndView cosignSession(
            @PathVariable("sessionId") long sessionId,
            @RequestParam(name = "decision", required = false) String decision,
            @RequestParam(name = "approve", required = false) String approve,
            @RequestParam(name = "supervisorNote", required = false) String supervisorNote,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        boolean isApprove = (decision != null && !decision.isBlank())
                ? ("approve".equalsIgnoreCase(decision.trim()) || "cosigned".equalsIgnoreCase(decision.trim()))
                : SpedWeb.ticked(approve);
        serviceDeliveryService.cosignSession(
                web.ds(),
                actor,
                sessionId,
                new CosignDecisionCommand(isApprove, SpedWeb.clean(supervisorNote)));
        SpedWeb.flashNotice(
                request,
                SpedWeb.NoticePage.COSIGN,
                isApprove ? "Service session co-signed and approved." : "Service session returned for revision.");
        return web.redirect("/sped/services/cosign");
    }

    // ---- Helpers -------------------------------------------------------------------------------------

    private record ServiceKey(long supportPlanId, long planServiceMinutesId) {}

    private static List<ServiceKey> parseSelectedServiceKeys(List<String> rawList) {
        if (rawList == null || rawList.isEmpty()) {
            return List.of();
        }
        List<ServiceKey> out = new ArrayList<>();
        for (String entry : rawList) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            for (String token : entry.split(",")) {
                String trimmed = token.trim();
                int colon = trimmed.indexOf(':');
                if (colon <= 0 || colon >= trimmed.length() - 1) {
                    throw new SpedValidationException("Invalid service selection key: " + trimmed);
                }
                Long planId = SpedWeb.parseLongOrNull(trimmed.substring(0, colon));
                Long psmId = SpedWeb.parseLongOrNull(trimmed.substring(colon + 1));
                if (planId == null || psmId == null) {
                    throw new SpedValidationException("Invalid service selection key: " + trimmed);
                }
                out.add(new ServiceKey(planId, psmId));
            }
        }
        return List.copyOf(out);
    }

    private List<ServiceDeliverySession> loadRecentSessions(
            DataSource ds, long actor, List<ServiceComplianceRow> rows) {
        Map<Long, Long> studentByPlan = new LinkedHashMap<>();
        for (ServiceComplianceRow row : rows) {
            studentByPlan.putIfAbsent(row.supportPlanId(), row.studentId());
            if (studentByPlan.size() >= 15) {
                break;
            }
        }
        List<ServiceDeliverySession> sessions = new ArrayList<>();
        for (Map.Entry<Long, Long> entry : studentByPlan.entrySet()) {
            try {
                sessions.addAll(serviceDeliveryService.listSessionsForPlan(
                        ds, actor, entry.getValue(), entry.getKey(), false));
            } catch (SpedAccessDeniedException ignored) {
                // Skip any plan without full-plan read tier.
            }
        }
        sessions.sort(Comparator.comparing(ServiceDeliverySession::sessionDate, Comparator.reverseOrder())
                .thenComparing(ServiceDeliverySession::id, Comparator.reverseOrder()));
        return sessions.size() > MAX_RECENT_SESSIONS ? List.copyOf(sessions.subList(0, MAX_RECENT_SESSIONS)) : List.copyOf(sessions);
    }

    private static BigDecimal computeOverallPct(BigDecimal delivered, BigDecimal prescribed) {
        if (prescribed == null || prescribed.compareTo(BigDecimal.ZERO) <= 0) {
            return HUNDRED;
        }
        BigDecimal pct = delivered.multiply(HUNDRED).divide(prescribed, 1, RoundingMode.HALF_UP);
        return pct.compareTo(HUNDRED) > 0 ? HUNDRED : pct;
    }

    private static String firstNonBlank(String primary, String fallback, String defaultVal) {
        if (primary != null && !primary.isBlank()) {
            return primary.trim();
        }
        if (fallback != null && !fallback.isBlank()) {
            return fallback.trim();
        }
        return defaultVal;
    }

    private static BigDecimal firstDecimal(String primary, String fallback, BigDecimal defaultVal) {
        BigDecimal p = SpedWeb.parseBigDecimalOrNull(primary);
        if (p != null) {
            return p;
        }
        BigDecimal f = SpedWeb.parseBigDecimalOrNull(fallback);
        return f != null ? f : defaultVal;
    }
}
