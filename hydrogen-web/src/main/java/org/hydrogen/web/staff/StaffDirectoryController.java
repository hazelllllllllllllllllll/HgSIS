package org.hydrogen.web.staff;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.staff.StaffAccessDeniedException;
import org.hydrogen.domain.staff.StaffAccessService;
import org.hydrogen.domain.staff.StaffAccessService.StaffPermissions;
import org.hydrogen.domain.staff.StaffDirectoryService;
import org.hydrogen.domain.staff.StaffModels.*;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.staff.StaffPageModels.*;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

/**
 * Staff Directory, Michigan 6-digit PIC, MDE Credentials &amp; REP Assignments controller ({@code V041}).
 *
 * <p>All endpoints carry {@link NonStudentEndpoint}, set {@code Cache-Control: private, no-store},
 * {@code Vary: Cookie}, and {@code X-Content-Type-Options: nosniff}, and enforce permission and building
 * scoping through {@link StaffAccessService}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint(reason = "Staff directory and Michigan REP credential administration")
public class StaffDirectoryController {

    private static final String FLASH_NOTICE = "staff_admin.flash.notice";
    private static final String FLASH_ERROR = "staff_admin.flash.error";

    private final TenantPoolManager pools;
    private final StaffAccessService accessService;
    private final StaffDirectoryService staffService;

    public StaffDirectoryController(
            TenantPoolManager pools,
            StaffAccessService accessService,
            StaffDirectoryService staffService) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.staffService = Objects.requireNonNull(staffService, "staffService");
    }

    @GetMapping("/district/staff")
    @NonStudentEndpoint(reason = "Staff directory and Michigan REP credential administration")
    public String index(
            @RequestParam(name = "q", defaultValue = "") String query,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "status", defaultValue = "") String status,
            @RequestParam(name = "audit", defaultValue = "") String audit,
            @RequestParam(name = "filter", defaultValue = "") String filterAlias,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        StaffPermissions perms = requireDirectoryPermission(ds, actor);

        String effectiveAudit = !audit.isBlank() ? audit.trim() : filterAlias.trim();
        StaffFilter filter = new StaffFilter(query, schoolId, status, effectiveAudit, 60);
        StaffDirectoryResult directory = executeChecked(() -> staffService.listStaff(ds, actor, filter));
        List<SchoolOption> schools = executeChecked(() -> staffService.listAccessibleSchools(ds, actor));

        LocalDate today = staffService.today();
        List<StaffRowView> rows = directory.staff().stream()
                .map(s -> toRowView(s, today))
                .toList();

        boolean hasFilters = !filter.query().isEmpty()
                || filter.schoolId() != null
                || (!filter.employmentStatus().isEmpty() && !"all".equalsIgnoreCase(filter.employmentStatus()))
                || !filter.auditFilter().isEmpty();
        String activePivot = !filter.auditFilter().isEmpty() ? "audit" : "directory";

        StaffIndexPage page = new StaffIndexPage(
                tenant.displayName(),
                PrivacyBlurFilter.isBlurred(request),
                requestPath(request),
                activePivot,
                perms.canManageCredentials(),
                perms.canManageInvitations(),
                filter.query(),
                filter.schoolId(),
                filter.employmentStatus(),
                filter.auditFilter(),
                hasFilters,
                takeFlash(request, FLASH_NOTICE),
                takeFlash(request, FLASH_ERROR),
                directory.totalActiveStaff(),
                directory.validPicStaffCount(),
                directory.expiringCredentialCount(),
                directory.sectionsMissingPicOrCredentialCount(),
                schools,
                rows);
        model.addAttribute("page", page);
        return "staff/index";
    }

    @PostMapping("/district/staff")
    @NonStudentEndpoint(reason = "Create staff member profile and synchronize Michigan PIC")
    public String createStaff(
            @RequestParam(name = "legalFirstName", defaultValue = "") String legalFirstName,
            @RequestParam(name = "legalMiddleName", required = false) String legalMiddleName,
            @RequestParam(name = "legalLastName", defaultValue = "") String legalLastName,
            @RequestParam(name = "legalNameSuffix", required = false) String legalNameSuffix,
            @RequestParam(name = "email", defaultValue = "") String email,
            @RequestParam(name = "phone", required = false) String phone,
            @RequestParam(name = "pic", required = false) String pic,
            @RequestParam(name = "employeeNumber", required = false) String employeeNumber,
            @RequestParam(name = "primarySchoolId", required = false) Long primarySchoolId,
            @RequestParam(name = "jobTitle", required = false) String jobTitle,
            @RequestParam(name = "fte", required = false) String fteRaw,
            @RequestParam(name = "hireDate", required = false) String hireDateRaw,
            @RequestParam(name = "birthDate", required = false) String birthDateRaw,
            @RequestParam(name = "employmentStatus", defaultValue = "active") String employmentStatus,
            @RequestParam(name = "roomNumber", required = false) String roomNumber,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);

        BigDecimal fte = parseDecimalOrNull(fteRaw);
        if (fteRaw != null && !fteRaw.isBlank() && fte == null) {
            putFlash(request, FLASH_ERROR, "Enter a valid numeric FTE between 0.00 and 2.00.");
            return "redirect:/district/staff#stf-new-staff";
        }
        LocalDate hireDate = parseDateOrNull(hireDateRaw);
        LocalDate birthDate = parseDateOrNull(birthDateRaw);

        CreateStaffCommand cmd = new CreateStaffCommand(
                email, legalFirstName, legalMiddleName, legalLastName, legalNameSuffix,
                pic, employeeNumber, birthDate, hireDate, employmentStatus,
                primarySchoolId, fte, jobTitle, phone, roomNumber);
        ServiceResult<Long> result = executeChecked(() -> staffService.createStaffMember(ds, actor, cmd));
        if (!result.ok()) {
            putFlash(request, FLASH_ERROR, joinProblems(result.problems()));
            return "redirect:/district/staff#stf-new-staff";
        }
        putFlash(request, FLASH_NOTICE, "Staff member created.");
        return "redirect:/district/staff/" + result.value();
    }

    @GetMapping("/district/staff/{userId}")
    @NonStudentEndpoint(reason = "Staff profile, MDE credentials, and Michigan REP assignments")
    public String detail(
            @PathVariable("userId") long userId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "editCredentialId", required = false) Long editCredentialId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        StaffPermissions perms = requireDirectoryPermission(ds, actor);

        StaffDetail detail = executeChecked(() -> staffService.loadStaffDetail(ds, actor, userId, schoolYearId))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Staff member not found"));
        List<SchoolOption> schools = executeChecked(() -> staffService.listAccessibleSchools(ds, actor));
        List<SchoolYearOption> years = executeChecked(() -> staffService.listSchoolYears(ds, actor));
        long selectedYearId = schoolYearId != null && schoolYearId > 0
                ? schoolYearId
                : staffService.currentSchoolYearId(ds);

        List<CredentialRowView> credRows = detail.credentials().stream()
                .map(StaffDirectoryController::toCredentialRowView)
                .toList();
        CredentialRowView editingCred = null;
        if (editCredentialId != null && editCredentialId > 0) {
            editingCred = credRows.stream()
                    .filter(c -> c.id() == editCredentialId.longValue())
                    .findFirst().orElse(null);
        }
        List<RepAssignmentRowView> repRows = detail.repAssignments().stream()
                .map(r -> new RepAssignmentRowView(
                        r.id(),
                        r.schoolYearId(),
                        r.schoolYearName(),
                        r.schoolId(),
                        r.schoolName(),
                        r.stateSchoolCode() == null ? "—" : r.stateSchoolCode(),
                        r.repAssignmentCode(),
                        r.repFieldCode() == null ? "—" : r.repFieldCode(),
                        r.gradeSpan() == null ? "—" : r.gradeSpan(),
                        r.fte().toPlainString(),
                        r.active()))
                .toList();

        boolean hasExpiring = detail.credentials().stream().anyMatch(c -> c.expiringSoon() || c.expired());

        StaffDetailPage page = new StaffDetailPage(
                tenant.displayName(),
                PrivacyBlurFilter.isBlurred(request),
                requestPath(request),
                perms.canManageCredentials(),
                perms.canManageInvitations(),
                takeFlash(request, FLASH_NOTICE),
                takeFlash(request, FLASH_ERROR),
                detail.userId(),
                detail.displayName(),
                detail.email(),
                nullToEmpty(detail.pic()),
                detail.pic() != null && !detail.pic().isBlank() ? detail.pic() : "—",
                detail.validSixDigitPic(),
                nullToEmpty(detail.employeeNumber()),
                nullToEmpty(detail.legalFirstName()),
                nullToEmpty(detail.legalMiddleName()),
                nullToEmpty(detail.legalLastName()),
                nullToEmpty(detail.legalNameSuffix()),
                detail.birthDate() != null ? detail.birthDate().toString() : "",
                detail.hireDate() != null ? detail.hireDate().toString() : "",
                detail.terminationDate() != null ? detail.terminationDate().toString() : "",
                detail.employmentStatus(),
                employmentStatusLabel(detail.employmentStatus()),
                detail.primarySchoolId(),
                detail.primarySchoolName() != null ? detail.primarySchoolName() : "District",
                detail.fte().toPlainString(),
                nullToEmpty(detail.jobTitle()),
                nullToEmpty(detail.phone()),
                detail.phone() != null && !detail.phone().isBlank() ? detail.phone() : "—",
                nullToEmpty(detail.roomNumber()),
                hasExpiring,
                detail.roleSummaries(),
                credRows,
                editingCred,
                repRows,
                detail.totalActiveRepFte().toPlainString(),
                detail.repFteExceedsOne(),
                detail.activeSections(),
                detail.endorsementGaps(),
                schools,
                years,
                selectedYearId);
        model.addAttribute("page", page);
        return "staff/detail";
    }

    @PostMapping("/district/staff/{userId}/profile")
    @NonStudentEndpoint(reason = "Update staff profile and synchronize Michigan 6-digit PIC")
    public String updateProfile(
            @PathVariable("userId") long userId,
            @RequestParam(name = "pic", required = false) String pic,
            @RequestParam(name = "employeeNumber", required = false) String employeeNumber,
            @RequestParam(name = "legalFirstName", required = false) String legalFirstName,
            @RequestParam(name = "legalMiddleName", required = false) String legalMiddleName,
            @RequestParam(name = "legalLastName", required = false) String legalLastName,
            @RequestParam(name = "legalNameSuffix", required = false) String legalNameSuffix,
            @RequestParam(name = "birthDate", required = false) String birthDateRaw,
            @RequestParam(name = "hireDate", required = false) String hireDateRaw,
            @RequestParam(name = "terminationDate", required = false) String terminationDateRaw,
            @RequestParam(name = "employmentStatus", defaultValue = "active") String employmentStatus,
            @RequestParam(name = "primarySchoolId", required = false) Long primarySchoolId,
            @RequestParam(name = "fte", required = false) String fteRaw,
            @RequestParam(name = "jobTitle", required = false) String jobTitle,
            @RequestParam(name = "phone", required = false) String phone,
            @RequestParam(name = "roomNumber", required = false) String roomNumber,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);

        BigDecimal fte = parseDecimalOrNull(fteRaw);
        if (fteRaw != null && !fteRaw.isBlank() && fte == null) {
            putFlash(request, FLASH_ERROR, "Enter a valid numeric FTE between 0.00 and 2.00.");
            return "redirect:/district/staff/" + userId;
        }
        UpdateStaffProfileCommand cmd = new UpdateStaffProfileCommand(
                pic, employeeNumber, legalFirstName, legalMiddleName, legalLastName, legalNameSuffix,
                parseDateOrNull(birthDateRaw), parseDateOrNull(hireDateRaw), parseDateOrNull(terminationDateRaw),
                employmentStatus, primarySchoolId, fte, jobTitle, phone, roomNumber);
        ServiceResult<Long> result = executeChecked(() -> staffService.updateStaffProfile(ds, actor, userId, cmd));
        if (!result.ok()) {
            putFlash(request, FLASH_ERROR, joinProblems(result.problems()));
        } else {
            putFlash(request, FLASH_NOTICE, "Staff profile and Michigan PIC saved.");
        }
        return "redirect:/district/staff/" + userId;
    }

    @PostMapping("/district/staff/{userId}/credentials")
    @NonStudentEndpoint(reason = "Add or update educator MDE credential and endorsements")
    public String saveCredential(
            @PathVariable("userId") long userId,
            @RequestParam(name = "credentialId", required = false) Long credentialId,
            @RequestParam(name = "credentialNumber", defaultValue = "") String credentialNumber,
            @RequestParam(name = "credentialType", defaultValue = "") String credentialType,
            @RequestParam(name = "issuedOn", required = false) String issuedOnRaw,
            @RequestParam(name = "expiresOn", required = false) String expiresOnRaw,
            @RequestParam(name = "endorsements", required = false) String endorsementsCsv,
            @RequestParam(name = "status", defaultValue = "active") String status,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);

        List<String> endorsements = (endorsementsCsv == null || endorsementsCsv.isBlank())
                ? List.of()
                : List.of(endorsementsCsv);
        UpsertCredentialCommand cmd = new UpsertCredentialCommand(
                credentialId, credentialNumber, credentialType,
                parseDateOrNull(issuedOnRaw), parseDateOrNull(expiresOnRaw),
                endorsements, status, notes);
        ServiceResult<Long> result = executeChecked(() -> staffService.upsertCredential(ds, actor, userId, cmd));
        if (!result.ok()) {
            putFlash(request, FLASH_ERROR, joinProblems(result.problems()));
        } else {
            putFlash(request, FLASH_NOTICE, "Educator credential saved.");
        }
        return "redirect:/district/staff/" + userId + "#stf-credentials";
    }

    @PostMapping("/district/staff/{userId}/credentials/{credentialId}/deactivate")
    @NonStudentEndpoint(reason = "Deactivate educator MDE credential")
    public String deactivateCredential(
            @PathVariable("userId") long userId,
            @PathVariable("credentialId") long credentialId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);

        ServiceResult<Long> result = executeChecked(
                () -> staffService.deactivateCredential(ds, actor, userId, credentialId));
        if (!result.ok()) {
            putFlash(request, FLASH_ERROR, joinProblems(result.problems()));
        } else {
            putFlash(request, FLASH_NOTICE, "Credential marked inactive.");
        }
        return "redirect:/district/staff/" + userId + "#stf-credentials";
    }

    @PostMapping("/district/staff/{userId}/rep-assignments")
    @NonStudentEndpoint(reason = "Add or update Michigan REP assignment")
    public String saveRepAssignment(
            @PathVariable("userId") long userId,
            @RequestParam(name = "assignmentId", required = false) Long assignmentId,
            @RequestParam(name = "schoolYearId") long schoolYearId,
            @RequestParam(name = "schoolId") long schoolId,
            @RequestParam(name = "repAssignmentCode", defaultValue = "") String repAssignmentCode,
            @RequestParam(name = "repFieldCode", required = false) String repFieldCode,
            @RequestParam(name = "gradeSpan", required = false) String gradeSpan,
            @RequestParam(name = "fte", required = false) String fteRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);

        BigDecimal fte = parseDecimalOrNull(fteRaw);
        if (fte == null) {
            putFlash(request, FLASH_ERROR, "Enter a valid numeric REP FTE between 0.01 and 1.00.");
            return "redirect:/district/staff/" + userId + "#stf-rep";
        }
        UpsertRepAssignmentCommand cmd = new UpsertRepAssignmentCommand(
                assignmentId, schoolYearId, schoolId, repAssignmentCode, repFieldCode, gradeSpan, fte);
        ServiceResult<RepAssignmentSaveResult> result = executeChecked(
                () -> staffService.upsertRepAssignment(ds, actor, userId, cmd));
        if (!result.ok()) {
            putFlash(request, FLASH_ERROR, joinProblems(result.problems()));
        } else if (result.value().fteExceedsOneWarning()) {
            putFlash(request, FLASH_NOTICE, "REP assignment saved. Total active REP FTE for this year is "
                    + result.value().totalActiveFte().toPlainString() + " (exceeds 1.00).");
        } else {
            putFlash(request, FLASH_NOTICE, "REP assignment saved.");
        }
        return "redirect:/district/staff/" + userId + "?schoolYearId=" + schoolYearId + "#stf-rep";
    }

    @PostMapping("/district/staff/{userId}/rep-assignments/{assignmentId}/deactivate")
    @NonStudentEndpoint(reason = "Deactivate Michigan REP assignment")
    public String deactivateRepAssignment(
            @PathVariable("userId") long userId,
            @PathVariable("assignmentId") long assignmentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);

        ServiceResult<Long> result = executeChecked(
                () -> staffService.deactivateRepAssignment(ds, actor, userId, assignmentId));
        if (!result.ok()) {
            putFlash(request, FLASH_ERROR, joinProblems(result.problems()));
        } else {
            putFlash(request, FLASH_NOTICE, "REP assignment deactivated.");
        }
        return "redirect:/district/staff/" + userId + "#stf-rep";
    }

    // ---- View mapping & helpers ------------------------------------------------------------------------

    private static StaffRowView toRowView(StaffSummary s, LocalDate today) {
        String credClass;
        String credIcon;
        String credLabel;
        if (s.hasExpiredCredential()) {
            credClass = "b3c-chip b3c-chip--alert";
            credIcon = "error";
            credLabel = "Expired";
        } else if (s.hasExpiringCredential() && s.soonestExpiryOn() != null) {
            long days = Math.max(0, java.time.temporal.ChronoUnit.DAYS.between(today, s.soonestExpiryOn()));
            credClass = "b3c-chip b3c-chip--warn";
            credIcon = "schedule";
            credLabel = "Expiring in " + days + "d";
        } else if (s.hasPermitOnly()) {
            credClass = "b3c-chip b3c-chip--info";
            credIcon = "badge";
            credLabel = "Permit";
        } else if (s.activeCredentialCount() > 0) {
            credClass = "b3c-chip b3c-chip--ok";
            credIcon = "verified";
            credLabel = "Valid";
        } else if (s.activeSectionCount() > 0) {
            credClass = "b3c-chip b3c-chip--alert";
            credIcon = "error";
            credLabel = "Missing credential";
        } else {
            credClass = "b3c-quiet";
            credIcon = "";
            credLabel = "Not required";
        }

        String statusChip = switch (s.employmentStatus()) {
            case "active", "contracted" -> "b3c-chip b3c-chip--ok";
            case "on_leave" -> "b3c-chip b3c-chip--warn";
            default -> "b3c-chip";
        };

        return new StaffRowView(
                s.userId(),
                s.displayName(),
                s.email(),
                s.pic(),
                s.validSixDigitPic(),
                s.primarySchoolName() != null ? s.primarySchoolName() : "District",
                s.jobTitle() != null && !s.jobTitle().isBlank() ? s.jobTitle() : "Staff",
                s.fte().toPlainString() + " FTE",
                credClass,
                credIcon,
                credLabel,
                employmentStatusLabel(s.employmentStatus()),
                statusChip,
                s.activeSectionCount(),
                s.hasEndorsementGap());
    }

    private static CredentialRowView toCredentialRowView(StaffCredential c) {
        String expClass = "";
        String expIcon = "";
        String expText = "";
        if (c.expired()) {
            expClass = "b3c-chip b3c-chip--alert";
            expIcon = "error";
            expText = "Expired";
        } else if (c.expiringSoon() && c.daysUntilExpiry() != null) {
            expClass = "b3c-chip b3c-chip--warn";
            expIcon = "schedule";
            expText = "Expires in " + c.daysUntilExpiry() + "d";
        }
        String endLabel = c.endorsements().isEmpty() ? "—" : String.join(", ", c.endorsements());
        String endCsv = String.join(", ", c.endorsements());
        return new CredentialRowView(
                c.id(),
                c.credentialNumber(),
                c.credentialType(),
                credentialTypeLabel(c.credentialType()),
                endLabel,
                endCsv,
                c.issuedOn() != null ? c.issuedOn().toString() : "—",
                c.expiresOn() != null ? c.expiresOn().toString() : "No expiry",
                c.status(),
                credentialStatusLabel(c.status()),
                expClass,
                expIcon,
                expText,
                nullToEmpty(c.notes()));
    }

    private static String employmentStatusLabel(String status) {
        if (status == null) {
            return "Active";
        }
        return switch (status) {
            case "active" -> "Active";
            case "on_leave" -> "On leave";
            case "terminated" -> "Terminated";
            case "contracted" -> "Contracted";
            case "retired" -> "Retired";
            default -> status;
        };
    }

    private static String credentialTypeLabel(String type) {
        if (type == null) {
            return "Other";
        }
        return switch (type) {
            case "standard_teaching" -> "Standard Teaching";
            case "professional_teaching" -> "Professional Teaching";
            case "advanced_professional" -> "Advanced Professional";
            case "interim" -> "Interim Teaching";
            case "daily_permit" -> "Daily Substitute Permit";
            case "full_year_permit" -> "Full-Year Permit";
            case "expert_in_residence" -> "Expert in Residence";
            case "school_counselor" -> "School Counselor";
            case "administrator" -> "Administrator";
            case "related_service" -> "Related Service";
            default -> "Other";
        };
    }

    private static String credentialStatusLabel(String status) {
        if (status == null) {
            return "Active";
        }
        return switch (status) {
            case "active" -> "Active";
            case "expired" -> "Expired";
            case "pending_renewal" -> "Pending renewal";
            case "revoked" -> "Revoked";
            case "inactive" -> "Inactive";
            default -> status;
        };
    }

    private StaffPermissions requireDirectoryPermission(DataSource ds, long actor) {
        StaffPermissions perms = accessService.evaluate(ds, actor);
        if (!perms.canViewDirectory()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Staff directory access denied");
        }
        return perms;
    }

    private static <T> T executeChecked(java.util.function.Supplier<T> supplier) {
        try {
            return supplier.get();
        } catch (StaffAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        } catch (IllegalArgumentException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, missing.getMessage(), missing);
        }
    }

    private static long requireActor(HttpServletRequest request) {
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        var user = TemplateSecurity.currentUser();
        if (user != null && user.userId() > 0) {
            return user.userId();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign-in required");
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static void putFlash(HttpServletRequest request, String key, String value) {
        HttpSession session = request.getSession(false);
        if (session != null && value != null && !value.isBlank()) {
            session.setAttribute(key, value);
        }
    }

    private static String takeFlash(HttpServletRequest request, String key) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object v = session.getAttribute(key);
        if (v != null) {
            session.removeAttribute(key);
        }
        return v instanceof String s && !s.isBlank() ? s : null;
    }

    private static String joinProblems(List<Problem> problems) {
        return problems.stream().map(Problem::message).reduce((a, b) -> a + " " + b).orElse("Invalid input.");
    }

    private static BigDecimal parseDecimalOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static LocalDate parseDateOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static String requestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String qs = request.getQueryString();
        return (qs == null || qs.isBlank()) ? uri : uri + "?" + qs;
    }
}
