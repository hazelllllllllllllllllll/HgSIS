package org.hydrogen.web.parking;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.lockers.LockerParkingAccessService;
import org.hydrogen.domain.lockers.LockerParkingModels;
import org.hydrogen.domain.lockers.LockerParkingModels.IssueParkingPermitRequest;
import org.hydrogen.domain.lockers.LockerParkingModels.ParkingFeeCatalogOption;
import org.hydrogen.domain.lockers.LockerParkingModels.ParkingLotView;
import org.hydrogen.domain.lockers.LockerParkingModels.ParkingPermitView;
import org.hydrogen.domain.lockers.LockerParkingModels.RevokeParkingPermitRequest;
import org.hydrogen.domain.lockers.LockerParkingModels.SaveParkingLotRequest;
import org.hydrogen.domain.lockers.LockerParkingModels.SchoolAccess;
import org.hydrogen.domain.lockers.ParkingPermitService;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Administrative console for school parking lots and student parking permits ({@code /parking/**}).
 *
 * <p>Enforces school-scoped {@code parking.view} / {@code parking.manage} RBAC, FERPA
 * {@link AuditsStudentAccess} logging on every handler, {@code Cache-Control: private, no-store},
 * {@code Vary: Cookie}, CSRF protection on every POST, zero student names in {@code <title>}, and
 * {@code data-pii-blur} on student names and license plates.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/parking")
@AuditsStudentAccess(action = "parking")
public class ParkingAdminController {

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /** Selectable active student option scoped to a building. */
    public record StudentChoice(long id, String sisId, String displayName, String gradeLevel) {}

    private final TenantPoolManager pools;
    private final LockerParkingAccessService accessService;
    private final ParkingPermitService parkingService;
    private final SchoolDirectory schoolDirectory;

    public ParkingAdminController(
            TenantPoolManager pools,
            LockerParkingAccessService accessService,
            ParkingPermitService parkingService,
            SchoolDirectory schoolDirectory) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.parkingService = Objects.requireNonNull(parkingService, "parkingService");
        this.schoolDirectory = Objects.requireNonNull(schoolDirectory, "schoolDirectory");
    }

    // ---- Permits Ledger, Search & Issuance -----------------------------------------------------------------

    @GetMapping
    @AuditsStudentAccess(action = "viewed_parking_permits")
    public String index(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "lotId", required = false) Long lotId,
            @RequestParam(name = "status", defaultValue = "active") String status,
            @RequestParam(name = "q", defaultValue = "") String query,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        SchoolAccess access = requireView(ds, actor, resolvedSchoolId);

        String normalizedStatus = normalizeStatusFilter(status);
        String cleanQuery = query == null ? "" : query.trim();
        Long normalizedLotId = lotId != null && lotId > 0 ? lotId : null;

        List<SchoolOption> visibleSchools = visibleSchools(ds, accessibleIds);
        List<ParkingLotView> lots;
        List<ParkingPermitView> permits;
        List<ParkingFeeCatalogOption> feeCatalogItems;
        try {
            lots = parkingService.listLots(ds, actor, resolvedSchoolId, false);
            permits = parkingService.listPermits(
                    ds, actor, resolvedSchoolId, null, normalizedLotId, normalizedStatus, cleanQuery);
            feeCatalogItems = parkingService.listParkingFeeCatalogItems(ds, actor, resolvedSchoolId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        boolean feesModuleActive = parkingService.isFeesModuleActive(ds);
        List<ParkingLotView> activeLots = lots.stream().filter(ParkingLotView::active).toList();
        List<StudentChoice> students = access.canManageParking()
                ? loadActiveStudentsForSchool(ds, resolvedSchoolId)
                : List.of();

        int totalCapacity = activeLots.stream().mapToInt(ParkingLotView::capacity).sum();
        int activePermitsCount = activeLots.stream().mapToInt(ParkingLotView::activePermitCount).sum();
        int availableSpots = activeLots.stream().mapToInt(ParkingLotView::availableSpots).sum();
        long fullLotsCount = activeLots.stream()
                .filter(l -> l.capacity() > 0 && l.availableSpots() == 0)
                .count();

        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("lots", lots);
        model.addAttribute("activeLots", activeLots);
        model.addAttribute("permits", permits);
        model.addAttribute("feeCatalogItems", feeCatalogItems);
        model.addAttribute("feesModuleActive", feesModuleActive);
        model.addAttribute("students", students);
        model.addAttribute("selectedLotId", normalizedLotId);
        model.addAttribute("selectedStatus", normalizedStatus);
        model.addAttribute("query", cleanQuery);
        model.addAttribute("totalCapacity", totalCapacity);
        model.addAttribute("activePermitsCount", activePermitsCount);
        model.addAttribute("availableSpots", availableSpots);
        model.addAttribute("fullLotsCount", fullLotsCount);
        model.addAttribute("notice", sanitizeMessage(notice));
        model.addAttribute("error", sanitizeMessage(error));
        return "parking/index";
    }

    // ---- Parking Lots Management ---------------------------------------------------------------------------

    @GetMapping("/lots")
    @AuditsStudentAccess(action = "viewed_parking_lots")
    public String lots(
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

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        SchoolAccess access = requireView(ds, actor, resolvedSchoolId);

        List<SchoolOption> visibleSchools = visibleSchools(ds, accessibleIds);
        List<ParkingLotView> lots;
        List<ParkingFeeCatalogOption> feeCatalogItems;
        try {
            lots = parkingService.listLots(ds, actor, resolvedSchoolId, false);
            feeCatalogItems = parkingService.listParkingFeeCatalogItems(ds, actor, resolvedSchoolId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("lots", lots);
        model.addAttribute("feeCatalogItems", feeCatalogItems);
        model.addAttribute("feesModuleActive", parkingService.isFeesModuleActive(ds));
        model.addAttribute("notice", sanitizeMessage(notice));
        model.addAttribute("error", sanitizeMessage(error));
        return "parking/lots";
    }

    @PostMapping("/lots")
    @AuditsStudentAccess(action = "saved_parking_lot")
    public String saveLot(
            @RequestParam(name = "id", required = false) Long id,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "lotCode", defaultValue = "") String lotCode,
            @RequestParam(name = "name", defaultValue = "") String name,
            @RequestParam(name = "capacity", defaultValue = "0") int capacity,
            @RequestParam(name = "defaultFeeCatalogId", required = false) Long defaultFeeCatalogId,
            @RequestParam(name = "active", required = false) Boolean active,
            @RequestParam(name = "activeSubmitted", defaultValue = "false") boolean activeSubmitted,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        requireManage(ds, actor, resolvedSchoolId);
        redirect.addAttribute("schoolId", resolvedSchoolId);

        boolean resolvedActive = active != null ? active : !activeSubmitted;

        try {
            SaveParkingLotRequest saveReq = new SaveParkingLotRequest(
                    resolvedSchoolId,
                    lotCode,
                    name,
                    capacity,
                    defaultFeeCatalogId != null && defaultFeeCatalogId > 0 ? defaultFeeCatalogId : null,
                    resolvedActive);
            if (id != null && id > 0) {
                ParkingLotView updated = parkingService.updateLot(ds, actor, id, saveReq);
                redirect.addAttribute("notice", "Updated parking lot " + updated.lotCode() + ".");
            } else {
                ParkingLotView created = parkingService.createLot(ds, actor, saveReq);
                redirect.addAttribute("notice", "Created parking lot " + created.lotCode() + ".");
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        } catch (DataIntegrityViolationException e) {
            redirect.addAttribute("error", "A parking lot with that code already exists in this building.");
        }
        return "redirect:/parking/lots";
    }

    // ---- Issue & Revoke Permits ----------------------------------------------------------------------------

    @PostMapping("/permits/issue")
    @AuditsStudentAccess(action = "issued_parking_permit")
    public String issuePermit(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam("lotId") long lotId,
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "sisId", required = false) String sisId,
            @RequestParam(name = "permitNumber", defaultValue = "") String permitNumber,
            @RequestParam(name = "licensePlate", defaultValue = "") String licensePlate,
            @RequestParam(name = "vehicleMake", required = false) String vehicleMake,
            @RequestParam(name = "vehicleModel", required = false) String vehicleModel,
            @RequestParam(name = "vehicleColor", required = false) String vehicleColor,
            @RequestParam(name = "vehicleYear", required = false) String vehicleYearRaw,
            @RequestParam(name = "assessFee", defaultValue = "false") boolean assessFee,
            @RequestParam(name = "feeCatalogId", required = false) Long feeCatalogId,
            @RequestParam(name = "feeAmountOverride", required = false) String feeAmountOverrideRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        Long targetSchoolId = schoolId;
        if (targetSchoolId == null && lotId > 0) {
            try {
                Optional<ParkingLotView> lot = parkingService.getLot(ds, actor, lotId);
                if (lot.isPresent()) {
                    targetSchoolId = lot.get().schoolId();
                }
            } catch (SecurityException e) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
            }
        }
        long resolvedSchoolId = resolveSchoolId(accessibleIds, targetSchoolId);
        requireManage(ds, actor, resolvedSchoolId);
        redirect.addAttribute("schoolId", resolvedSchoolId);

        try {
            long resolvedStudentId = resolveStudentId(ds, resolvedSchoolId, studentId, sisId);
            Integer vehicleYear = parseOptionalInteger(vehicleYearRaw, "Vehicle year");
            BigDecimal feeOverride = parseOptionalDecimal(feeAmountOverrideRaw, "Parking fee amount");
            ParkingPermitView issued = parkingService.issuePermit(ds, actor, new IssueParkingPermitRequest(
                    resolvedSchoolId,
                    null,
                    lotId,
                    resolvedStudentId,
                    permitNumber,
                    licensePlate,
                    vehicleMake,
                    vehicleModel,
                    vehicleColor,
                    vehicleYear,
                    assessFee,
                    feeCatalogId != null && feeCatalogId > 0 ? feeCatalogId : null,
                    feeOverride));
            StringBuilder notice = new StringBuilder("Issued permit ")
                    .append(issued.permitNumber())
                    .append(" in ")
                    .append(issued.lotName())
                    .append('.');
            if (assessFee) {
                if ("posted".equalsIgnoreCase(issued.feeSyncStatus())) {
                    notice.append(" Parking fee charge posted.");
                } else if ("fees_module_inactive".equalsIgnoreCase(issued.feeSyncStatus())) {
                    notice.append(" Fees module is inactive; recorded without fee billing.");
                }
            }
            redirect.addAttribute("notice", notice.toString());
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        } catch (DataIntegrityViolationException e) {
            redirect.addAttribute("error", "Permit number or student already has an active parking permit.");
        }
        return "redirect:/parking";
    }

    @PostMapping("/permits/{id}/revoke")
    @AuditsStudentAccess(action = "revoked_parking_permit")
    public String revokePermit(
            @PathVariable("id") long permitId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "reason", defaultValue = "") String reason,
            @RequestParam(name = "voidUnpaidFee", defaultValue = "false") boolean voidUnpaidFee,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        if (schoolId != null) {
            long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
            requireManage(ds, actor, resolvedSchoolId);
            redirect.addAttribute("schoolId", resolvedSchoolId);
        }

        try {
            ParkingPermitView revoked = parkingService.revokePermit(
                    ds, actor, permitId, new RevokeParkingPermitRequest(reason, voidUnpaidFee));
            if (schoolId == null) {
                redirect.addAttribute("schoolId", revoked.schoolId());
            }
            String msg = "Revoked permit " + revoked.permitNumber() + ".";
            if (voidUnpaidFee && "voided".equalsIgnoreCase(revoked.feeSyncStatus())) {
                msg += " Unpaid parking fee voided.";
            }
            redirect.addAttribute("notice", msg);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/parking";
    }

    // ---- Static View Helpers (used by JTE templates) -------------------------------------------------------

    /** Rounds lot utilization percentage to nearest 5% bucket (0..100) for CSP-safe CSS classes. */
    public static int capacityBucket(int activeCount, int capacity) {
        if (capacity <= 0 || activeCount <= 0) {
            return 0;
        }
        int pct = (int) Math.round((activeCount * 100.0) / capacity);
        int clamped = Math.max(0, Math.min(100, pct));
        return ((clamped + 2) / 5) * 5;
    }

    public static String statusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Active";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "active" -> "Active";
            case "revoked" -> "Revoked";
            case "expired" -> "Expired";
            default -> status;
        };
    }

    public static String statusChipClass(String status) {
        if (status == null) {
            return "b3c-chip--ok";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "active" -> "b3c-chip--ok";
            case "revoked" -> "b3c-chip--alert";
            case "expired" -> "b3c-chip--warn";
            default -> "";
        };
    }

    public static String feeSyncLabel(String feeSyncStatus) {
        if (feeSyncStatus == null || feeSyncStatus.isBlank()) {
            return "Not billed";
        }
        return switch (feeSyncStatus.trim().toLowerCase(Locale.ROOT)) {
            case "posted" -> "Fee posted";
            case "fees_module_inactive" -> "Fees inactive";
            case "voided" -> "Fee voided";
            case "not_billed" -> "Not billed";
            default -> feeSyncStatus;
        };
    }

    public static String feeSyncChipClass(String feeSyncStatus) {
        if (feeSyncStatus == null) {
            return "";
        }
        return switch (feeSyncStatus.trim().toLowerCase(Locale.ROOT)) {
            case "posted" -> "b3c-chip--ok";
            case "fees_module_inactive" -> "b3c-chip--warn";
            case "voided" -> "";
            default -> "";
        };
    }

    public static String formatIssuedDate(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return DATE_FMT.format(instant.atZone(SchedulingClock.districtZone()));
    }

    public static String formatUsd(BigDecimal amount) {
        if (amount == null) {
            return "$0.00";
        }
        return "$" + amount.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    // ---- Internal Helpers ----------------------------------------------------------------------------------

    private List<Long> requireAccessibleSchools(DataSource ds, long actor) {
        List<Long> ids = accessService.accessibleParkingSchoolIds(ds, actor);
        if (ids.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to access Parking Permits.");
        }
        return ids;
    }

    private long resolveSchoolId(List<Long> accessibleIds, Long requestedSchoolId) {
        if (requestedSchoolId == null) {
            return accessibleIds.getFirst();
        }
        if (!accessibleIds.contains(requestedSchoolId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to access Parking Permits for school " + requestedSchoolId);
        }
        return requestedSchoolId;
    }

    private SchoolAccess requireView(DataSource ds, long actor, long schoolId) {
        try {
            return accessService.requireParkingView(ds, actor, schoolId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
    }

    private SchoolAccess requireManage(DataSource ds, long actor, long schoolId) {
        try {
            return accessService.requireParkingManage(ds, actor, schoolId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
    }

    private List<SchoolOption> visibleSchools(DataSource ds, List<Long> accessibleIds) {
        return schoolDirectory.active(ds).stream()
                .filter(sc -> accessibleIds.contains(sc.id()))
                .toList();
    }

    private static String schoolNameFor(List<SchoolOption> visibleSchools, long resolvedSchoolId) {
        return visibleSchools.stream()
                .filter(sc -> sc.id() == resolvedSchoolId)
                .map(SchoolOption::name)
                .findFirst()
                .orElse("Building");
    }

    private void populateShellAttributes(
            Model model,
            TenantDescriptor tenant,
            List<SchoolOption> visibleSchools,
            long resolvedSchoolId,
            SchoolAccess access,
            HttpServletRequest request) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolNameFor(visibleSchools, resolvedSchoolId));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("selectedSchoolId", resolvedSchoolId);
        model.addAttribute("access", access);
    }

    private static List<StudentChoice> loadActiveStudentsForSchool(DataSource ds, long schoolId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT TOP (500)
                               st.id,
                               st.sis_id,
                               st.first_name,
                               st.last_name,
                               st.preferred_first_name,
                               COALESCE(e.grade_level, st.grade_level) AS grade_level
                        FROM dbo.students AS st
                        LEFT JOIN dbo.enrollments AS e
                          ON e.student_id = st.id
                         AND e.school_id = ?
                         AND e.end_date IS NULL
                        WHERE st.status COLLATE DATABASE_DEFAULT = N'active'
                          AND (st.school_id = ? OR e.id IS NOT NULL)
                        ORDER BY st.last_name ASC, st.first_name ASC, st.id ASC
                        """)
                .params(schoolId, schoolId)
                .query((rs, n) -> new StudentChoice(
                        rs.getLong("id"),
                        rs.getString("sis_id"),
                        LockerParkingModels.formatStudentName(
                                rs.getString("first_name"),
                                rs.getString("last_name"),
                                rs.getString("preferred_first_name")),
                        rs.getString("grade_level")))
                .list();
    }

    private static long resolveStudentId(DataSource ds, long schoolId, Long studentId, String sisId) {
        if (studentId != null && studentId > 0) {
            return studentId;
        }
        if (sisId != null && !sisId.isBlank()) {
            return JdbcClient.create(ds)
                    .sql("""
                            SELECT TOP (1) st.id
                            FROM dbo.students AS st
                            WHERE st.sis_id COLLATE DATABASE_DEFAULT = ?
                              AND st.status COLLATE DATABASE_DEFAULT = N'active'
                              AND (
                                  st.school_id = ?
                                  OR EXISTS (
                                      SELECT 1
                                      FROM dbo.enrollments AS e
                                      WHERE e.student_id = st.id
                                        AND e.school_id = ?
                                        AND e.end_date IS NULL
                                  )
                              )
                            ORDER BY st.id ASC
                            """)
                    .params(sisId.trim(), schoolId, schoolId)
                    .query(Long.class)
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException(
                            "No active student matched that student ID in this building."));
        }
        throw new IllegalArgumentException("Select a student or enter a student ID.");
    }

    private static String normalizeStatusFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return "active";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "active", "revoked", "expired", "all" -> raw.trim().toLowerCase(Locale.ROOT);
            default -> "active";
        };
    }

    private static Integer parseOptionalInteger(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(label + " must be a whole number.");
        }
    }

    private static BigDecimal parseOptionalDecimal(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(label + " must be a valid dollar amount (for example 35.00).");
        }
    }

    private static String sanitizeMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() > 260 ? trimmed.substring(0, 260) : trimmed;
    }

    private static long requireActor(HttpServletRequest request) {
        var auth = TemplateSecurity.currentUser();
        if (auth != null && auth.userId() > 0) {
            return auth.userId();
        }
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static String requestPath(HttpServletRequest request) {
        String q = request.getQueryString();
        return q == null || q.isEmpty() ? request.getRequestURI() : request.getRequestURI() + "?" + q;
    }
}
