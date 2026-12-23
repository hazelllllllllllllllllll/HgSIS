package org.hydrogen.web.health;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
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
import org.hydrogen.domain.hallpass.ClinicEPassHandoffService;
import org.hydrogen.domain.hallpass.HallPassModels.PendingClinicArrivalRow;
import org.hydrogen.domain.health.HealthAccessService;
import org.hydrogen.domain.health.HealthPhase2Models.*;
import org.hydrogen.domain.health.HealthPhase2Service;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Web controller for School Health &amp; Clinic Phase 2: the Daily Clinic Log with its attendance dismissal handoff
 * ({@code /health/clinic}) and medication orders, inventory and the MAR ({@code /health/medications}).
 *
 * <p>Tier 2B only. Authorization lives in {@link HealthPhase2Service}; a {@link SecurityException} becomes a 403.
 * Every response is {@code Cache-Control: private, no-store} with {@code Vary: Cookie}, page titles never carry a
 * student name, and student names render with server-side Privacy Blur hooks.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "health_clinic")
public class ClinicOperationsController {

    private final TenantPoolManager pools;
    private final HealthAccessService access;
    private final HealthPhase2Service clinic;
    private final SchoolDirectory schools;
    private ClinicEPassHandoffService clinicEPassHandoff;

    public ClinicOperationsController(
            TenantPoolManager pools,
            HealthAccessService access,
            HealthPhase2Service clinic,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.clinic = Objects.requireNonNull(clinic, "clinic");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    @Autowired(required = false)
    public void setClinicEPassHandoffService(ObjectProvider<ClinicEPassHandoffService> provider) {
        this.clinicEPassHandoff = provider != null ? provider.getIfAvailable() : null;
    }

    // ---- Daily Clinic Log -----------------------------------------------------------------------------------

    @GetMapping("/health/clinic")
    @AuditsStudentAccess(action = "viewed_health_clinic")
    public String clinicLog(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "date", required = false) String dateRaw,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        HealthAccessService.DeskAccess desk = access.deskAccessFor(ds, actor);

        ClinicDashboardView dashboard;
        Map<Long, List<PickupContact>> contacts = new LinkedHashMap<>();
        try {
            dashboard = clinic.loadClinicDashboard(ds, actor, schoolId, parseOptionalDate(dateRaw, "Date"));
            for (ClinicVisitRow v : dashboard.inClinic()) {
                contacts.putIfAbsent(v.studentId(), clinic.listStudentPickupContacts(ds, actor, v.studentId()));
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }

        List<SchoolOption> visible = visibleSchools(ds, desk);
        List<PendingClinicArrivalRow> expectedClinicArrivals = loadExpectedClinicArrivals(ds, actor, schoolId, visible);
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolHeaderName(visible, schoolId, desk.districtWide()));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("expectedClinicArrivals", expectedClinicArrivals);
        model.addAttribute("pickupContacts", contacts);
        model.addAttribute("schools", visible);
        model.addAttribute("selectedSchoolId", schoolId);
        model.addAttribute("canManageScreenings", desk.canManageScreenings());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "health/clinic";
    }

    @PostMapping("/health/clinic/check-in")
    @AuditsStudentAccess(action = "checked_in_health_clinic_visit")
    public String checkIn(
            @RequestParam(name = "sisId", required = false) String sisId,
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam("chiefComplaintCode") String chiefComplaintCode,
            @RequestParam(name = "assessmentSummary", required = false) String assessmentSummary,
            @RequestParam(name = "temperatureF", required = false) String temperatureRaw,
            @RequestParam(name = "pulseBpm", required = false) Integer pulseBpm,
            @RequestParam(name = "spo2Pct", required = false) Integer spo2Pct,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            long sid = resolveStudent(ds, actor, studentId, sisId);
            clinic.checkInVisit(ds, actor, new CheckInRequest(
                    sid, chiefComplaintCode, assessmentSummary, parseOptionalDecimal(temperatureRaw, "Temperature"),
                    pulseBpm, spo2Pct));
            redirect.addAttribute("notice", "Student checked in to the clinic.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/health/clinic";
    }

    @PostMapping("/health/clinic/{visitId}/check-out")
    @AuditsStudentAccess(action = "checked_out_health_clinic_visit")
    public String checkOut(
            @PathVariable("visitId") long visitId,
            @RequestParam("status") String status,
            @RequestParam(name = "actionTaken", required = false) String actionTaken,
            @RequestParam(name = "pickupGuardianId", required = false) Long pickupGuardianId,
            @RequestParam(name = "pickupPersonName", required = false) String pickupPersonName,
            @RequestParam(name = "pickupIdVerified", defaultValue = "false") boolean pickupIdVerified,
            @RequestParam(name = "epassId", required = false) Long epassId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            CheckOutResult result = clinic.checkOutVisit(ds, actor, new CheckOutRequest(
                    visitId, status, actionTaken, pickupGuardianId, pickupPersonName, pickupIdVerified));
            if (epassId != null && epassId > 0 && clinicEPassHandoff != null) {
                try {
                    clinicEPassHandoff.returnFromClinic(ds, actor, epassId);
                } catch (IllegalArgumentException ignored) {
                    // Linked E-Pass was already returned or closed.
                }
            }
            redirect.addAttribute("notice", switch (result.attendanceHandoffStatus()) {
                case "pending_clerk" -> "Student checked out. Attendance dismissal is waiting on the attendance clerk.";
                case "posted_direct" -> "Student checked out. Excused absence posted to attendance.";
                default -> "Student checked out.";
            });
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/health/clinic";
    }

    @PostMapping("/health/clinic/{visitId}/handoff")
    @AuditsStudentAccess(action = "resolved_health_attendance_handoff")
    public String resolveHandoff(
            @PathVariable("visitId") long visitId,
            @RequestParam(name = "post", defaultValue = "false") boolean post,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            int rows = clinic.resolveAttendanceHandoff(ds, actor, visitId, post);
            redirect.addAttribute("notice", post
                    ? "Excused absence posted to attendance (" + rows + " period(s))."
                    : "Attendance dismissal closed without posting.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/health/clinic";
    }

    // ---- Medications, inventory & MAR -------------------------------------------------------------------

    @GetMapping("/health/medications")
    @AuditsStudentAccess(action = "viewed_health_medications")
    public String medications(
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
        HealthAccessService.DeskAccess desk = access.deskAccessFor(ds, actor);
        MedicationsDashboardView dashboard;
        try {
            dashboard = clinic.loadMedicationsDashboard(ds, actor, schoolId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        List<SchoolOption> visible = visibleSchools(ds, desk);
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolHeaderName(visible, schoolId, desk.districtWide()));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("schools", visible);
        model.addAttribute("selectedSchoolId", schoolId);
        model.addAttribute("canManageScreenings", desk.canManageScreenings());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "health/medications";
    }

    @PostMapping("/health/medications/orders")
    @AuditsStudentAccess(action = "created_health_medication_order")
    public String createOrder(
            @RequestParam(name = "sisId", required = false) String sisId,
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam("medicationName") String medicationName,
            @RequestParam("dosageText") String dosageText,
            @RequestParam("route") String route,
            @RequestParam("scheduleType") String scheduleType,
            @RequestParam(name = "scheduleTimes", required = false) String scheduleTimes,
            @RequestParam(name = "prnIndication", required = false) String prnIndication,
            @RequestParam(name = "controlled", defaultValue = "false") boolean controlled,
            @RequestParam(name = "selfCarryAuthorized", defaultValue = "false") boolean selfCarry,
            @RequestParam(name = "emergencyOverrideAllowed", defaultValue = "false") boolean emergencyOverride,
            @RequestParam(name = "prescriberName", required = false) String prescriberName,
            @RequestParam(name = "parentConsentOn", required = false) String parentConsentRaw,
            @RequestParam(name = "startsOn", required = false) String startsOnRaw,
            @RequestParam(name = "expiresOn", required = false) String expiresOnRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            long sid = resolveStudent(ds, actor, studentId, sisId);
            clinic.createMedicationOrder(ds, actor, new CreateMedOrderRequest(
                    sid, medicationName, dosageText, route, scheduleType, scheduleTimes, prnIndication, controlled,
                    selfCarry, emergencyOverride, prescriberName,
                    parseOptionalDate(parentConsentRaw, "Parent consent date"),
                    parseOptionalDate(startsOnRaw, "Start date"), parseOptionalDate(expiresOnRaw, "Expiration date")));
            redirect.addAttribute("notice", "Medication order saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/health/medications";
    }

    @PostMapping("/health/medications/orders/{orderId}/cosign")
    @AuditsStudentAccess(action = "cosigned_health_medication_order")
    public String cosignOrder(
            @PathVariable("orderId") long orderId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            clinic.cosignMedicationOrder(ds, actor, orderId);
            redirect.addAttribute("notice", "Medication order co-signed and active.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/health/medications";
    }

    @PostMapping("/health/medications/inventory")
    @AuditsStudentAccess(action = "received_health_medication_inventory")
    public String receiveInventory(
            @RequestParam("schoolId") long schoolId,
            @RequestParam(name = "existingInventoryId", required = false) Long existingInventoryId,
            @RequestParam(name = "medicationOrderId", required = false) Long medicationOrderId,
            @RequestParam(name = "medicationName", required = false) String medicationName,
            @RequestParam(name = "controlled", defaultValue = "false") boolean controlled,
            @RequestParam(name = "lotNumber", required = false) String lotNumber,
            @RequestParam(name = "expiresOn", required = false) String expiresOnRaw,
            @RequestParam(name = "storageLocation", required = false) String storageLocation,
            @RequestParam(name = "unitLabel", required = false) String unitLabel,
            @RequestParam("quantity") String quantityRaw,
            @RequestParam(name = "lowStockThreshold", required = false) String lowStockRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            clinic.receiveInventory(ds, actor, new ReceiveInventoryRequest(
                    schoolId, existingInventoryId != null && existingInventoryId > 0 ? existingInventoryId : null,
                    null, medicationOrderId != null && medicationOrderId > 0 ? medicationOrderId : null,
                    medicationName, controlled, lotNumber, parseOptionalDate(expiresOnRaw, "Lot expiration date"),
                    storageLocation, unitLabel, parseOptionalDecimal(quantityRaw, "Quantity"),
                    parseOptionalDecimal(lowStockRaw, "Low-stock threshold")));
            redirect.addAttribute("notice", "Medication inventory received.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/health/medications";
    }

    @PostMapping("/health/medications/mar")
    @AuditsStudentAccess(action = "recorded_health_mar_administration")
    public String recordMar(
            @RequestParam("orderId") long orderId,
            @RequestParam(name = "inventoryId", required = false) Long inventoryId,
            @RequestParam(name = "clinicVisitId", required = false) Long clinicVisitId,
            @RequestParam(name = "scheduledFor", required = false) String scheduledForRaw,
            @RequestParam("outcome") String outcome,
            @RequestParam(name = "doseQuantity", required = false) String doseRaw,
            @RequestParam(name = "notes", required = false) String notes,
            @RequestParam(name = "witnessUserId", required = false) Long witnessUserId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            clinic.recordMarAdministration(ds, actor, new RecordMarRequest(
                    orderId, inventoryId != null && inventoryId > 0 ? inventoryId : null, clinicVisitId,
                    parseOptionalDateTime(scheduledForRaw, "Scheduled time"), outcome,
                    parseOptionalDecimal(doseRaw, "Dose quantity"), notes, witnessUserId));
            redirect.addAttribute("notice", "Medication administration recorded.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/health/medications";
    }

    @PostMapping("/health/medications/mar/{marId}/amend")
    @AuditsStudentAccess(action = "amended_health_mar_administration")
    public String amendMar(
            @PathVariable("marId") long marId,
            @RequestParam("outcome") String outcome,
            @RequestParam("notes") String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            clinic.amendMarAdministration(ds, actor, marId, outcome, notes);
            redirect.addAttribute("notice", "Amendment appended to the medication administration record.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/health/medications";
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private List<PendingClinicArrivalRow> loadExpectedClinicArrivals(
            DataSource ds, long actor, Long selectedSchoolId, List<SchoolOption> visible) {
        if (clinicEPassHandoff == null) {
            return List.of();
        }
        try {
            if (selectedSchoolId != null && selectedSchoolId > 0) {
                return clinicEPassHandoff.listExpectedClinicArrivals(ds, actor, selectedSchoolId);
            }
            List<PendingClinicArrivalRow> combined = new ArrayList<>();
            for (SchoolOption school : visible) {
                combined.addAll(clinicEPassHandoff.listExpectedClinicArrivals(ds, actor, school.id()));
            }
            combined.sort(Comparator
                    .comparing((PendingClinicArrivalRow r) -> !"pending_clinic".equals(r.clinicArrivalStatus()))
                    .thenComparing(PendingClinicArrivalRow::issuedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparingLong(PendingClinicArrivalRow::passId));
            return List.copyOf(combined);
        } catch (SecurityException ignored) {
            return List.of();
        }
    }

    private long resolveStudent(DataSource ds, long actor, Long studentId, String sisId) {
        if (studentId != null && studentId > 0) {
            return studentId;
        }
        return clinic.findStudentIdBySisId(ds, actor, sisId)
                .orElseThrow(() -> new IllegalArgumentException("Student not found in your assigned buildings."));
    }

    private List<SchoolOption> visibleSchools(DataSource ds, HealthAccessService.DeskAccess desk) {
        return schools.active(ds).stream().filter(sc -> desk.allowsSchool(sc.id())).toList();
    }

    private static String schoolHeaderName(List<SchoolOption> visible, Long selectedSchoolId, boolean districtWide) {
        if (selectedSchoolId != null && selectedSchoolId > 0) {
            return visible.stream()
                    .filter(s -> s.id() == selectedSchoolId)
                    .map(SchoolOption::name)
                    .findFirst()
                    .orElse("Selected school");
        }
        return districtWide ? "All schools" : (visible.size() == 1 ? visible.getFirst().name() : "Assigned schools");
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

    private static LocalDateTime parseOptionalDateTime(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(label + " must be a valid date and time.");
        }
    }

    private static BigDecimal parseOptionalDecimal(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(label + " must be a number.");
        }
    }
}
