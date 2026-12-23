package org.hydrogen.web.lockers;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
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
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.lockers.LockerParkingAccessService;
import org.hydrogen.domain.lockers.LockerParkingModels.BatchRotateRequest;
import org.hydrogen.domain.lockers.LockerParkingModels.BatchRotateResult;
import org.hydrogen.domain.lockers.LockerParkingModels.HomeroomOption;
import org.hydrogen.domain.lockers.LockerParkingModels.LockerAssignmentView;
import org.hydrogen.domain.lockers.LockerParkingModels.LockerLookupHit;
import org.hydrogen.domain.lockers.LockerParkingModels.LockerView;
import org.hydrogen.domain.lockers.LockerParkingModels.MassAssignFilter;
import org.hydrogen.domain.lockers.LockerParkingModels.MassAssignPreview;
import org.hydrogen.domain.lockers.LockerParkingModels.MassAssignResult;
import org.hydrogen.domain.lockers.LockerParkingModels.RotateCombinationRequest;
import org.hydrogen.domain.lockers.LockerParkingModels.SaveLockerRequest;
import org.hydrogen.domain.lockers.LockerParkingModels.SchoolAccess;
import org.hydrogen.domain.lockers.LockerService;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.UiShellContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Administrative web controller for Building Lockers, Mass Locker Assignment, Combination Rotation,
 * and Quick Lookup ({@code /lockers/**}, {@code V087}).
 *
 * <p>Security &amp; FERPA invariants:
 * <ul>
 *   <li>Every route carries {@link AuditsStudentAccess}, sets {@code Cache-Control: private, no-store}
 *       with {@code Vary: Cookie}, requires an authenticated actor ({@code 401}), and enforces school-scoped
 *       {@code lockers.view} / {@code lockers.manage} permissions ({@code 403}).</li>
 *   <li>All POST mutations require Spring Security CSRF tokens and validate every school and locker scope.</li>
 *   <li>Page titles never contain student names; student names, IDs, and locker combinations carry
 *       {@code data-pii-blur}.</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "lockers")
public class LockerAdminController {

    private static final DateTimeFormatter TIMESTAMP_FMT = DateTimeFormatter.ofPattern("MMM d, yyyy HH:mm");

    /** Selectable active student option for individual locker assignment. */
    public record StudentChoice(long id, String sisId, String displayName, String gradeLevel) {}

    private final TenantPoolManager pools;
    private final LockerParkingAccessService accessService;
    private final LockerService lockerService;
    private final SchoolDirectory schoolDirectory;

    @Autowired
    public LockerAdminController(
            TenantPoolManager pools,
            LockerParkingAccessService accessService,
            LockerService lockerService,
            ObjectProvider<SchoolDirectory> schoolDirectoryProvider) {
        this(
                pools,
                accessService,
                lockerService,
                schoolDirectoryProvider != null
                        ? schoolDirectoryProvider.getIfAvailable(SchoolDirectory::new)
                        : new SchoolDirectory());
    }

    public LockerAdminController(
            TenantPoolManager pools,
            LockerParkingAccessService accessService,
            LockerService lockerService,
            SchoolDirectory schoolDirectory) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.lockerService = Objects.requireNonNull(lockerService, "lockerService");
        this.schoolDirectory = Objects.requireNonNull(schoolDirectory, "schoolDirectory");
    }

    // ---- Locker Inventory + Individual Assignment Console (/lockers) ---------------------------------------

    @GetMapping("/lockers")
    @AuditsStudentAccess(action = "viewed_lockers")
    public String index(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "building", required = false) String building,
            @RequestParam(name = "hallway", required = false) String hallway,
            @RequestParam(name = "status", defaultValue = "all") String status,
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
        SchoolAccess access = requireLockerView(ds, actor, resolvedSchoolId);

        String cleanBuilding = blankToNull(building);
        String cleanHallway = blankToNull(hallway);
        String cleanStatus = normalizeStatusFilter(status);

        List<LockerView> allLockers;
        List<LockerView> lockers;
        List<String> buildings;
        List<String> hallways;
        try {
            allLockers = lockerService.listLockers(ds, actor, resolvedSchoolId, null, null, null, null);
            Boolean oosFilter = switch (cleanStatus) {
                case "available", "assigned" -> Boolean.FALSE;
                case "oos" -> Boolean.TRUE;
                default -> null;
            };
            Boolean unassignedOnly = "available".equals(cleanStatus) ? Boolean.TRUE : null;
            List<LockerView> filtered = lockerService.listLockers(
                    ds, actor, resolvedSchoolId, cleanBuilding, cleanHallway, oosFilter, unassignedOnly);
            lockers = "assigned".equals(cleanStatus)
                    ? filtered.stream().filter(LockerView::assigned).toList()
                    : filtered;
            buildings = lockerService.listBuildings(ds, actor, resolvedSchoolId);
            hallways = lockerService.listHallways(ds, actor, resolvedSchoolId, cleanBuilding);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        long totalCount = allLockers.size();
        long assignedCount = allLockers.stream().filter(LockerView::assigned).count();
        long outOfServiceCount = allLockers.stream().filter(LockerView::outOfService).count();
        long availableCount = allLockers.stream().filter(l -> !l.outOfService() && !l.assigned()).count();

        List<LockerView> availableLockers = access.canManageLockers()
                ? allLockers.stream().filter(l -> !l.outOfService() && !l.assigned()).toList()
                : List.of();
        List<StudentChoice> unassignedStudents = access.canManageLockers()
                ? loadUnassignedActiveStudents(ds, resolvedSchoolId)
                : List.of();

        List<SchoolOption> visibleSchools = visibleSchools(ds, accessibleIds);
        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("lockers", lockers);
        model.addAttribute("buildings", buildings);
        model.addAttribute("hallways", hallways);
        model.addAttribute("selectedBuilding", cleanBuilding != null ? cleanBuilding : "");
        model.addAttribute("selectedHallway", cleanHallway != null ? cleanHallway : "");
        model.addAttribute("selectedStatus", cleanStatus);
        model.addAttribute("totalCount", totalCount);
        model.addAttribute("assignedCount", assignedCount);
        model.addAttribute("availableCount", availableCount);
        model.addAttribute("outOfServiceCount", outOfServiceCount);
        model.addAttribute("availableLockers", availableLockers);
        model.addAttribute("unassignedStudents", unassignedStudents);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "lockers/index";
    }

    @PostMapping("/lockers")
    @AuditsStudentAccess(action = "saved_locker")
    public String saveLocker(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "id", required = false) Long id,
            @RequestParam("building") String building,
            @RequestParam("hallway") String hallway,
            @RequestParam("lockerNumber") String lockerNumber,
            @RequestParam(name = "currentCombination", required = false) String currentCombination,
            @RequestParam(name = "combinationSlot", required = false) Integer combinationSlot,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        requireLockerManage(ds, actor, resolvedSchoolId);
        redirect.addAttribute("schoolId", resolvedSchoolId);

        String resolvedCombo = blankToNull(currentCombination);
        if (id == null && resolvedCombo == null) {
            resolvedCombo = LockerService.generateCombination();
        }
        SaveLockerRequest saveReq = new SaveLockerRequest(
                resolvedSchoolId,
                building,
                hallway,
                lockerNumber,
                resolvedCombo,
                combinationSlot,
                notes);

        try {
            if (id != null && id > 0) {
                LockerView updated = lockerService.updateLocker(ds, actor, id, saveReq);
                redirect.addAttribute(
                        "notice",
                        "We updated locker " + updated.building() + " " + updated.lockerNumber() + ".");
            } else {
                LockerView created = lockerService.createLocker(ds, actor, saveReq);
                redirect.addAttribute(
                        "notice",
                        "We added locker " + created.building() + " " + created.lockerNumber() + ".");
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (DataIntegrityViolationException e) {
            redirect.addAttribute("error", "A locker with that building and number already exists in this school.");
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/lockers";
    }

    @PostMapping("/lockers/{id}/out-of-service")
    @AuditsStudentAccess(action = "updated_locker_service_status")
    public String setOutOfService(
            @PathVariable("id") long lockerId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "outOfService", defaultValue = "true") boolean outOfService,
            @RequestParam(name = "reason", required = false) String reason,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        if (schoolId != null && schoolId > 0) {
            redirect.addAttribute("schoolId", schoolId);
        }

        try {
            LockerView updated = lockerService.setOutOfService(ds, actor, lockerId, outOfService, reason);
            redirect.addAttribute("schoolId", updated.schoolId());
            if (outOfService) {
                redirect.addAttribute(
                        "notice",
                        "We marked locker " + updated.building() + " " + updated.lockerNumber() + " out of service.");
            } else {
                redirect.addAttribute(
                        "notice",
                        "We returned locker " + updated.building() + " " + updated.lockerNumber() + " to service.");
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/lockers";
    }

    @PostMapping("/lockers/assign")
    @AuditsStudentAccess(action = "assigned_locker")
    public String assignLocker(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam("lockerId") long lockerId,
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "sisId", required = false) String sisId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        requireLockerManage(ds, actor, resolvedSchoolId);
        redirect.addAttribute("schoolId", resolvedSchoolId);

        try {
            long resolvedStudentId = resolveStudentId(ds, resolvedSchoolId, studentId, sisId);
            LockerAssignmentView assignment = lockerService.assignLocker(
                    ds, actor, resolvedSchoolId, lockerId, resolvedStudentId, schoolYearId);
            redirect.addAttribute(
                    "notice",
                    "We assigned locker " + assignment.building() + " " + assignment.lockerNumber() + ".");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (DataIntegrityViolationException e) {
            redirect.addAttribute("error", "That locker or student already has an active assignment for this year.");
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/lockers";
    }

    @PostMapping("/lockers/assignments/{id}/release")
    @AuditsStudentAccess(action = "released_locker_assignment")
    public String releaseAssignment(
            @PathVariable("id") long assignmentId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "returnTo", required = false) String returnTo,
            @RequestParam(name = "q", required = false) String q,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        if (schoolId != null && schoolId > 0) {
            redirect.addAttribute("schoolId", schoolId);
        }

        try {
            LockerAssignmentView released = lockerService.releaseAssignment(ds, actor, assignmentId);
            redirect.addAttribute("schoolId", released.schoolId());
            redirect.addAttribute(
                    "notice",
                    "We released locker " + released.building() + " " + released.lockerNumber() + ".");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        if ("lookup".equals(returnTo)) {
            if (q != null && !q.isBlank()) {
                redirect.addAttribute("q", q.trim());
            }
            return "redirect:/lockers/lookup";
        }
        return "redirect:/lockers";
    }

    // ---- Mass Locker Assignment Dry-Run & Atomic Commit (/lockers/mass-assign) -----------------------------

    @GetMapping("/lockers/mass-assign")
    @AuditsStudentAccess(action = "previewed_mass_locker_assignment")
    public String massAssignPage(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "gradeLevel", required = false) String gradeLevel,
            @RequestParam(name = "homeroomSectionId", required = false) Long homeroomSectionId,
            @RequestParam(name = "building", required = false) String building,
            @RequestParam(name = "hallway", required = false) String hallway,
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
        SchoolAccess access = requireLockerManage(ds, actor, resolvedSchoolId);

        String cleanGrade = blankToNull(gradeLevel);
        Long cleanHomeroomId = homeroomSectionId != null && homeroomSectionId > 0 ? homeroomSectionId : null;
        String cleanBuilding = blankToNull(building);
        String cleanHallway = blankToNull(hallway);

        List<String> buildings;
        List<String> hallways;
        List<String> gradeLevels;
        List<HomeroomOption> homerooms = List.of();
        MassAssignPreview preview = null;
        String resolvedError = error;

        try {
            buildings = lockerService.listBuildings(ds, actor, resolvedSchoolId);
            hallways = lockerService.listHallways(ds, actor, resolvedSchoolId, cleanBuilding);
            gradeLevels = lockerService.listGradeLevels(ds, actor, resolvedSchoolId);
            try {
                homerooms = lockerService.listHomerooms(ds, actor, resolvedSchoolId, null);
                MassAssignFilter filter = new MassAssignFilter(
                        resolvedSchoolId, null, cleanGrade, cleanHomeroomId, cleanBuilding, cleanHallway);
                preview = lockerService.previewMassAssign(ds, actor, filter);
            } catch (IllegalArgumentException | IllegalStateException e) {
                if (resolvedError == null || resolvedError.isBlank()) {
                    resolvedError = e.getMessage();
                }
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, accessibleIds);
        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("buildings", buildings);
        model.addAttribute("hallways", hallways);
        model.addAttribute("gradeLevels", gradeLevels);
        model.addAttribute("homerooms", homerooms);
        model.addAttribute("selectedGradeLevel", cleanGrade != null ? cleanGrade : "");
        model.addAttribute("selectedHomeroomSectionId", cleanHomeroomId);
        model.addAttribute("selectedBuilding", cleanBuilding != null ? cleanBuilding : "");
        model.addAttribute("selectedHallway", cleanHallway != null ? cleanHallway : "");
        model.addAttribute("preview", preview);
        model.addAttribute("notice", notice);
        model.addAttribute("error", resolvedError);
        return "lockers/mass_assign";
    }

    @PostMapping("/lockers/mass-assign/commit")
    @AuditsStudentAccess(action = "committed_mass_locker_assignment")
    public String commitMassAssign(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "gradeLevel", required = false) String gradeLevel,
            @RequestParam(name = "homeroomSectionId", required = false) Long homeroomSectionId,
            @RequestParam(name = "building", required = false) String building,
            @RequestParam(name = "hallway", required = false) String hallway,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        requireLockerManage(ds, actor, resolvedSchoolId);

        String cleanGrade = blankToNull(gradeLevel);
        Long cleanHomeroomId = homeroomSectionId != null && homeroomSectionId > 0 ? homeroomSectionId : null;
        String cleanBuilding = blankToNull(building);
        String cleanHallway = blankToNull(hallway);

        redirect.addAttribute("schoolId", resolvedSchoolId);
        if (cleanGrade != null) {
            redirect.addAttribute("gradeLevel", cleanGrade);
        }
        if (cleanHomeroomId != null) {
            redirect.addAttribute("homeroomSectionId", cleanHomeroomId);
        }
        if (cleanBuilding != null) {
            redirect.addAttribute("building", cleanBuilding);
        }
        if (cleanHallway != null) {
            redirect.addAttribute("hallway", cleanHallway);
        }

        try {
            MassAssignFilter filter = new MassAssignFilter(
                    resolvedSchoolId, null, cleanGrade, cleanHomeroomId, cleanBuilding, cleanHallway);
            MassAssignResult result = lockerService.commitMassAssign(ds, actor, filter);
            if (result.assignedCount() == 0) {
                redirect.addAttribute(
                        "notice",
                        "No new lockers were assigned for the selected filters.");
            } else if (result.remainingUnassignedCount() > 0) {
                redirect.addAttribute(
                        "notice",
                        "We assigned " + result.assignedCount() + " locker(s). "
                                + result.remainingUnassignedCount()
                                + " eligible student(s) still need an available locker.");
            } else {
                redirect.addAttribute(
                        "notice",
                        "We assigned " + result.assignedCount() + " locker(s) across this filter.");
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (DataIntegrityViolationException e) {
            redirect.addAttribute("error", "A concurrent locker update conflicted with this batch. Refresh and try again.");
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/lockers/mass-assign";
    }

    // ---- Combination Rotation & History (/lockers/rotate) --------------------------------------------------

    @GetMapping("/lockers/rotate")
    @AuditsStudentAccess(action = "viewed_locker_combinations")
    public String combinationsPage(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "building", required = false) String building,
            @RequestParam(name = "hallway", required = false) String hallway,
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
        SchoolAccess access = requireLockerManage(ds, actor, resolvedSchoolId);

        String cleanBuilding = blankToNull(building);
        String cleanHallway = blankToNull(hallway);

        List<LockerView> lockers;
        List<String> buildings;
        List<String> hallways;
        try {
            lockers = lockerService.listLockers(
                    ds, actor, resolvedSchoolId, cleanBuilding, cleanHallway, null, null);
            buildings = lockerService.listBuildings(ds, actor, resolvedSchoolId);
            hallways = lockerService.listHallways(ds, actor, resolvedSchoolId, cleanBuilding);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        long withHistoryCount = lockers.stream()
                .filter(l -> !l.combinationHistory().isEmpty())
                .count();
        long assignedCount = lockers.stream().filter(LockerView::assigned).count();

        List<SchoolOption> visibleSchools = visibleSchools(ds, accessibleIds);
        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("lockers", lockers);
        model.addAttribute("buildings", buildings);
        model.addAttribute("hallways", hallways);
        model.addAttribute("selectedBuilding", cleanBuilding != null ? cleanBuilding : "");
        model.addAttribute("selectedHallway", cleanHallway != null ? cleanHallway : "");
        model.addAttribute("withHistoryCount", withHistoryCount);
        model.addAttribute("assignedCount", assignedCount);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "lockers/combinations";
    }

    @PostMapping("/lockers/rotate")
    @AuditsStudentAccess(action = "rotated_locker_combinations")
    public String rotateCombinations(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "lockerId", required = false) Long lockerId,
            @RequestParam(name = "nextCombination", required = false) String nextCombination,
            @RequestParam(name = "nextSlot", required = false) Integer nextSlot,
            @RequestParam(name = "building", required = false) String building,
            @RequestParam(name = "hallway", required = false) String hallway,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        requireLockerManage(ds, actor, resolvedSchoolId);

        String cleanBuilding = blankToNull(building);
        String cleanHallway = blankToNull(hallway);
        redirect.addAttribute("schoolId", resolvedSchoolId);
        if (cleanBuilding != null) {
            redirect.addAttribute("building", cleanBuilding);
        }
        if (cleanHallway != null) {
            redirect.addAttribute("hallway", cleanHallway);
        }

        try {
            if (lockerId != null && lockerId > 0) {
                LockerView rotated = lockerService.rotateCombination(
                        ds, actor, lockerId, new RotateCombinationRequest(blankToNull(nextCombination), nextSlot));
                redirect.addAttribute(
                        "notice",
                        "We rotated locker " + rotated.building() + " " + rotated.lockerNumber()
                                + " to slot " + rotated.combinationSlot() + ".");
            } else {
                BatchRotateResult batch = lockerService.rotateCombinationsBatch(
                        ds, actor, new BatchRotateRequest(resolvedSchoolId, cleanBuilding, cleanHallway));
                redirect.addAttribute(
                        "notice",
                        "We rotated combinations for " + batch.rotatedCount() + " locker(s).");
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/lockers/rotate";
    }

    // ---- Instant Quick Lookup (/lockers/lookup) ------------------------------------------------------------

    @GetMapping("/lockers/lookup")
    @AuditsStudentAccess(action = "searched_lockers")
    public String lookupPage(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "building", required = false) String building,
            @RequestParam(name = "hallway", required = false) String hallway,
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
        SchoolAccess access = requireLockerView(ds, actor, resolvedSchoolId);

        String cleanQuery = blankToNull(q);
        String cleanBuilding = blankToNull(building);
        String cleanHallway = blankToNull(hallway);

        List<LockerLookupHit> hits;
        List<String> buildings;
        List<String> hallways;
        try {
            hits = lockerService.quickLookup(ds, actor, resolvedSchoolId, cleanQuery, cleanBuilding, cleanHallway, 100);
            buildings = lockerService.listBuildings(ds, actor, resolvedSchoolId);
            hallways = lockerService.listHallways(ds, actor, resolvedSchoolId, cleanBuilding);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, accessibleIds);
        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("hits", hits);
        model.addAttribute("buildings", buildings);
        model.addAttribute("hallways", hallways);
        model.addAttribute("query", cleanQuery != null ? cleanQuery : "");
        model.addAttribute("selectedBuilding", cleanBuilding != null ? cleanBuilding : "");
        model.addAttribute("selectedHallway", cleanHallway != null ? cleanHallway : "");
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "lockers/lookup";
    }

    // ---- Shared Authorization, Data & Formatting Helpers ---------------------------------------------------

    private List<Long> requireAccessibleSchools(DataSource ds, long actor) {
        List<Long> ids = accessService.accessibleLockerSchoolIds(ds, actor);
        if (ids.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to access Lockers.");
        }
        return ids;
    }

    private SchoolAccess requireLockerView(DataSource ds, long actor, long schoolId) {
        SchoolAccess access = accessService.accessForSchool(ds, actor, schoolId);
        if (!access.canViewLockers()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view lockers for this school.");
        }
        return access;
    }

    private SchoolAccess requireLockerManage(DataSource ds, long actor, long schoolId) {
        SchoolAccess access = accessService.accessForSchool(ds, actor, schoolId);
        if (!access.canManageLockers()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to manage lockers for this school.");
        }
        return access;
    }

    static long resolveSchoolId(List<Long> accessibleIds, Long requestedSchoolId) {
        if (requestedSchoolId != null) {
            if (!accessibleIds.contains(requestedSchoolId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for the requested school.");
            }
            return requestedSchoolId;
        }
        Long shellSchoolId = UiShellContext.activeSchoolId();
        if (shellSchoolId != null && accessibleIds.contains(shellSchoolId)) {
            return shellSchoolId;
        }
        return accessibleIds.getFirst();
    }

    private List<SchoolOption> visibleSchools(DataSource ds, List<Long> accessibleIds) {
        return schoolDirectory.active(ds).stream()
                .filter(sc -> accessibleIds.contains(sc.id()))
                .toList();
    }

    static String schoolNameFor(List<SchoolOption> schools, long selectedSchoolId) {
        for (SchoolOption sc : schools) {
            if (sc.id() == selectedSchoolId) {
                return sc.name();
            }
        }
        return "Assigned building";
    }

    private static List<StudentChoice> loadUnassignedActiveStudents(DataSource ds, long schoolId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        Long currentSy = jdbc.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class)
                .optional()
                .orElse(null);

        if (currentSy == null) {
            return jdbc.sql("""
                            SELECT DISTINCT st.id, st.sis_id, st.first_name, st.last_name,
                                   COALESCE(st.grade_level, N'') AS grade_level
                            FROM dbo.students AS st
                            WHERE st.status COLLATE DATABASE_DEFAULT = N'active'
                              AND (
                                  st.school_id = ?
                                  OR EXISTS (
                                      SELECT 1
                                      FROM dbo.enrollments AS e
                                      WHERE e.student_id = st.id
                                        AND e.school_id = ?
                                        AND e.end_date IS NULL
                                        AND e.status COLLATE DATABASE_DEFAULT = N'active'
                                  )
                              )
                            ORDER BY st.last_name ASC, st.first_name ASC, st.id ASC
                            """)
                    .params(schoolId, schoolId)
                    .query((rs, n) -> new StudentChoice(
                            rs.getLong("id"),
                            rs.getString("sis_id"),
                            rs.getString("last_name") + ", " + rs.getString("first_name"),
                            rs.getString("grade_level")))
                    .list();
        }

        return jdbc.sql("""
                        SELECT DISTINCT st.id, st.sis_id, st.first_name, st.last_name,
                               COALESCE(st.grade_level, N'') AS grade_level
                        FROM dbo.students AS st
                        WHERE st.status COLLATE DATABASE_DEFAULT = N'active'
                          AND (
                              st.school_id = ?
                              OR EXISTS (
                                  SELECT 1
                                  FROM dbo.enrollments AS e
                                  WHERE e.student_id = st.id
                                    AND e.school_id = ?
                                    AND e.end_date IS NULL
                                    AND e.status COLLATE DATABASE_DEFAULT = N'active'
                              )
                          )
                          AND NOT EXISTS (
                              SELECT 1
                              FROM dbo.student_locker_assignments AS sla
                              WHERE sla.student_id = st.id
                                AND sla.school_year_id = ?
                                AND sla.released_at IS NULL
                          )
                        ORDER BY st.last_name ASC, st.first_name ASC, st.id ASC
                        """)
                .params(schoolId, schoolId, currentSy)
                .query((rs, n) -> new StudentChoice(
                        rs.getLong("id"),
                        rs.getString("sis_id"),
                        rs.getString("last_name") + ", " + rs.getString("first_name"),
                        rs.getString("grade_level")))
                .list();
    }

    private static long resolveStudentId(DataSource ds, long schoolId, Long studentId, String sisId) {
        if (studentId != null && studentId > 0) {
            return studentId;
        }
        String cleanSis = blankToNull(sisId);
        if (cleanSis != null) {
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
                                        AND e.status COLLATE DATABASE_DEFAULT = N'active'
                                  )
                              )
                            ORDER BY st.id ASC
                            """)
                    .params(cleanSis, schoolId, schoolId)
                    .query(Long.class)
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException(
                            "We couldn't find an active student with that ID in this school."));
        }
        throw new IllegalArgumentException("Choose a student or enter a Student ID first.");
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

    private static String normalizeStatusFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return "all";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "available" -> "available";
            case "assigned" -> "assigned";
            case "oos" -> "oos";
            default -> "all";
        };
    }

    /** Formats a UTC instant in the district time zone for locker assignment and combination history display. */
    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TIMESTAMP_FMT.format(instant.atZone(SchedulingClock.districtZone()));
    }
}
