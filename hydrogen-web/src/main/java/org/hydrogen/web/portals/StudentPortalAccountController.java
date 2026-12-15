package org.hydrogen.web.portals;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.Neighbors;
import org.hydrogen.domain.enrollment.SearchQuery;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentSearchService;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.portals.StudentPortalAccessDeniedException;
import org.hydrogen.domain.portals.StudentPortalAccountAccessService;
import org.hydrogen.domain.portals.StudentPortalAccountModels;
import org.hydrogen.domain.portals.StudentPortalAccountModels.*;
import org.hydrogen.domain.portals.StudentPortalAccountService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.domain.staff.StaffAccessService;
import org.hydrogen.domain.staff.StaffAccessService.StaffPermissions;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.portals.StudentPortalAccountPageModels.*;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.students.StudentFrame;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Web controller for Pilot Wave 2 Track 2A ({@code V044}):
 * <ul>
 *   <li>Single-student 1-click portal login provisioning, welcome resend, and revocation
 *       ({@code /students/{studentId}/portal-access*});</li>
 *   <li>Bulk student portal dry-run preview and batch provisioning
 *       ({@code /portals/invitations/students*}).</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class StudentPortalAccountController {

    private static final Logger log = LoggerFactory.getLogger(StudentPortalAccountController.class);
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private static final String FLASH_TAB_NOTICE = "spo.tab.flash.notice";
    private static final String FLASH_TAB_CONFLICT = "spo.tab.flash.conflict";
    private static final String FLASH_TAB_EMAIL = "spo.tab.flash.email";
    private static final String FLASH_BULK_NOTICE = "spo.bulk.flash.notice";
    private static final String FLASH_BULK_ERROR = "spo.bulk.flash.error";

    private final TenantPoolManager pools;
    private final StudentPortalAccountAccessService accessService;
    private final StudentPortalAccountService accountService;
    private final StudentService studentService;
    private final StudentSearchService studentSearchService;
    private final StudentScopeService studentScopeService;
    private final StaffAccessService staffAccessService;
    private final ObjectProvider<FindByIndexNameSessionRepository<? extends Session>> sessionRepositoryProvider;
    private final ZoneId districtZone;

    @Autowired
    public StudentPortalAccountController(
            TenantPoolManager pools,
            StudentPortalAccountAccessService accessService,
            StudentPortalAccountService accountService,
            StudentService studentService,
            StudentSearchService studentSearchService,
            StudentScopeService studentScopeService,
            ObjectProvider<StaffAccessService> staffAccessServiceProvider,
            ObjectProvider<FindByIndexNameSessionRepository<? extends Session>> sessionRepositoryProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.accountService = Objects.requireNonNull(accountService, "accountService");
        this.studentService = Objects.requireNonNull(studentService, "studentService");
        this.studentSearchService = Objects.requireNonNull(studentSearchService, "studentSearchService");
        this.studentScopeService = Objects.requireNonNull(studentScopeService, "studentScopeService");
        this.staffAccessService = staffAccessServiceProvider != null ? staffAccessServiceProvider.getIfAvailable() : null;
        this.sessionRepositoryProvider = sessionRepositoryProvider;
        this.districtZone = (timeZone == null || timeZone.isBlank())
                ? ZoneId.of("America/Detroit")
                : ZoneId.of(timeZone.trim());
    }

    // ---- Single-Student Portal Access Tab --------------------------------------------------------------

    @GetMapping("/students/{studentId}/portal-access")
    @AuditsStudentAccess(action = "viewed_student_portal_access")
    public String studentPortalTab(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "q", defaultValue = "") String q,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        StudentPortalStatus status = executeChecked(() -> accountService.loadStudentStatus(ds, actor, studentId))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found"));
        Student student = studentService.find(ds, studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found"));

        boolean canManage = accessService.canManageStudent(ds, actor, studentId);
        boolean canOpenBulk = accessService.manageScope(ds, actor).hasAccess();
        StudentFrame frame = buildStudentFrame(request, tenant, ds, actor, student, q);

        String flashNotice = takeFlash(request, FLASH_TAB_NOTICE);
        String flashConflict = takeFlash(request, FLASH_TAB_CONFLICT);
        String flashEmail = takeFlash(request, FLASH_TAB_EMAIL);

        String suggestedEmail = flashEmail != null
                ? flashEmail
                : (status.email() != null ? status.email() : "");

        String statusChipClass;
        String statusIcon;
        String statusLabel;
        if (status.enabled()) {
            statusChipClass = "b3c-chip b3c-chip--ok";
            statusIcon = "check_circle";
            statusLabel = "Enabled";
        } else if (status.isRevoked()) {
            statusChipClass = "b3c-chip b3c-chip--alert";
            statusIcon = "block";
            statusLabel = "Revoked";
        } else {
            statusChipClass = "b3c-chip";
            statusIcon = "link_off";
            statusLabel = "Not enabled";
        }

        boolean isOidc = StudentPortalAccountModels.AUTH_MODE_OIDC_SSO.equals(status.authMode());
        String authModeLabel = isOidc ? "OIDC SSO" : "Email OTP";
        String authModeHint = isOidc
                ? "District single sign-on manages this email domain."
                : "Student signs in with a 6-digit email verification code or passkey.";

        StudentPortalTabPage page = new StudentPortalTabPage(
                frame,
                canManage,
                canOpenBulk,
                accountService.isEmailDeliveryAvailable(),
                status.studentActive(),
                status.enabled(),
                status.isRevoked(),
                status.legacyCustomFieldOnly(),
                statusChipClass,
                statusIcon,
                statusLabel,
                status.email(),
                suggestedEmail,
                authModeLabel,
                authModeHint,
                formatDate(status.provisionedAt()),
                status.provisionedByName(),
                formatDate(status.revokedAt()),
                status.revokedByName(),
                formatDate(status.lastInviteSentAt()),
                formatTimestamp(status.lastSignInAt()),
                flashNotice,
                flashConflict);

        model.addAttribute("page", page);
        return "portals/student_portal_tab";
    }

    @PostMapping("/students/{studentId}/portal-access/enable")
    @AuditsStudentAccess(action = "enabled_student_portal_access")
    public RedirectView enableStudentPortal(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "email", defaultValue = "") String email,
            @RequestParam(name = "sendWelcomeEmail", defaultValue = "false") boolean sendWelcomeEmail,
            @RequestParam(name = "q", defaultValue = "") String q,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);

        ProvisionResult result = executeChecked(
                () -> accountService.enableStudentLogin(ds, actor, studentId, email, sendWelcomeEmail));
        if (!result.ok()) {
            putFlash(request, FLASH_TAB_CONFLICT,
                    result.error() != null ? result.error() : "Could not enable student portal access.");
            if (email != null && !email.isBlank()) {
                putFlash(request, FLASH_TAB_EMAIL, email.trim());
            }
        } else {
            StringBuilder msg = new StringBuilder("Student portal login enabled.");
            if (sendWelcomeEmail) {
                if (result.welcomeEmailSent()) {
                    msg.append(" Welcome email sent.");
                } else if (result.welcomeEmailNote() != null && !result.welcomeEmailNote().isBlank()) {
                    msg.append(' ').append(result.welcomeEmailNote());
                }
            }
            putFlash(request, FLASH_TAB_NOTICE, msg.toString());
        }
        return seeOther(studentTabRedirect(studentId, q));
    }

    @PostMapping("/students/{studentId}/portal-access/resend-welcome")
    @AuditsStudentAccess(action = "resent_student_portal_welcome")
    public RedirectView resendWelcomeEmail(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "q", defaultValue = "") String q,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);

        ProvisionResult result = executeChecked(() -> accountService.resendWelcomeEmail(ds, actor, studentId));
        if (!result.ok()) {
            putFlash(request, FLASH_TAB_CONFLICT,
                    result.error() != null ? result.error() : "Welcome email could not be sent.");
        } else {
            putFlash(request, FLASH_TAB_NOTICE, "Welcome email sent to the linked student login address.");
        }
        return seeOther(studentTabRedirect(studentId, q));
    }

    @PostMapping("/students/{studentId}/portal-access/revoke")
    @AuditsStudentAccess(action = "revoked_student_portal_access")
    public RedirectView revokeStudentPortal(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "q", defaultValue = "") String q,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        RevokeResult result = executeChecked(
                () -> accountService.revokeStudentLogin(ds, actor, studentId, tenant.slug()));
        if (!result.ok()) {
            putFlash(request, FLASH_TAB_CONFLICT,
                    result.error() != null ? result.error() : "Could not revoke student portal access.");
        } else {
            if (result.revokedUserId() != null) {
                purgeIndexedSessions(tenant.slug(), result.revokedUserId());
            }
            putFlash(request, FLASH_TAB_NOTICE, "Student portal access revoked and active sessions ended.");
        }
        return seeOther(studentTabRedirect(studentId, q));
    }

    // ---- Bulk Student Portal Onboarding Workspace ------------------------------------------------------

    @GetMapping("/portals/invitations/students")
    @NonStudentEndpoint(
            reason = "Bulk student portal onboarding workspace; per-student provisioning mutations are audited in dbo.record_changes and dbo.student_portal_accounts")
    public String bulkOnboardingWorkspace(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "gradeLevel", defaultValue = "") String gradeLevel,
            @RequestParam(name = "emailPattern", defaultValue = StudentPortalAccountService.DEFAULT_EMAIL_PATTERN) String emailPattern,
            @RequestParam(name = "sendWelcomeEmail", defaultValue = "false") boolean sendWelcomeEmail,
            @RequestParam(name = "preview", defaultValue = "0") String previewFlag,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        boolean runPreview = "1".equals(previewFlag) || "true".equalsIgnoreCase(previewFlag);
        BulkStudentPortalPreview preview = runPreview
                ? executeChecked(() -> accountService.previewBulkProvision(
                        ds, actor, schoolId, gradeLevel, emailPattern, Map.of()))
                : null;

        StudentPortalBulkPage page = buildBulkPage(
                request, tenant, ds, actor, schoolId, gradeLevel, emailPattern, "",
                sendWelcomeEmail, preview,
                takeFlash(request, FLASH_BULK_NOTICE),
                takeFlash(request, FLASH_BULK_ERROR));
        model.addAttribute("page", page);
        return "portals/student_portal_bulk";
    }

    @PostMapping("/portals/invitations/students/bulk-preview")
    @NonStudentEndpoint(reason = "Dry-run preview for bulk student portal provisioning; writes no student data")
    public String bulkPreview(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "gradeLevel", defaultValue = "") String gradeLevel,
            @RequestParam(name = "emailPattern", defaultValue = StudentPortalAccountService.DEFAULT_EMAIL_PATTERN) String emailPattern,
            @RequestParam(name = "overridesText", defaultValue = "") String overridesText,
            @RequestParam(name = "sendWelcomeEmail", defaultValue = "false") boolean sendWelcomeEmail,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        Map<Long, String> overrides = executeChecked(() -> {
            accessService.requireManageScope(ds, actor, schoolId);
            return accountService.parseSisIdOverrides(ds, overridesText);
        });
        BulkStudentPortalPreview preview = executeChecked(() -> accountService.previewBulkProvision(
                ds, actor, schoolId, gradeLevel, emailPattern, overrides));

        StudentPortalBulkPage page = buildBulkPage(
                request, tenant, ds, actor, schoolId, gradeLevel, emailPattern, overridesText,
                sendWelcomeEmail, preview, null, null);
        model.addAttribute("page", page);
        return "portals/student_portal_bulk";
    }

    @PostMapping("/portals/invitations/students/bulk-provision")
    @NonStudentEndpoint(
            reason = "Commits bulk student portal account provisioning; every account write is audited in dbo.record_changes")
    public RedirectView bulkProvisionCommit(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "gradeLevel", defaultValue = "") String gradeLevel,
            @RequestParam(name = "emailPattern", defaultValue = StudentPortalAccountService.DEFAULT_EMAIL_PATTERN) String emailPattern,
            @RequestParam(name = "overridesText", defaultValue = "") String overridesText,
            @RequestParam(name = "sendWelcomeEmail", defaultValue = "false") boolean sendWelcomeEmail,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);

        Map<Long, String> overrides = executeChecked(() -> {
            accessService.requireManageScope(ds, actor, schoolId);
            return accountService.parseSisIdOverrides(ds, overridesText);
        });
        BulkStudentPortalCommitResult commit = executeChecked(() -> accountService.bulkProvisionStudents(
                ds, actor, schoolId, gradeLevel, emailPattern, overrides, sendWelcomeEmail));

        StringBuilder summary = new StringBuilder();
        summary.append("Provisioned ").append(commit.provisionedCount()).append(" student portal account(s). ");
        summary.append(commit.skippedAlreadyEnabledCount()).append(" already linked, ");
        summary.append(commit.skippedConflictCount()).append(" skipped for conflict or validation.");
        if (sendWelcomeEmail) {
            summary.append(" Welcome emails sent: ").append(commit.emailsSentCount());
            if (commit.emailsSkippedCount() > 0) {
                summary.append(" (").append(commit.emailsSkippedCount()).append(" skipped)");
            }
            summary.append('.');
        }
        putFlash(request, FLASH_BULK_NOTICE, summary.toString());
        return seeOther("/portals/invitations/students");
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private StudentPortalBulkPage buildBulkPage(
            HttpServletRequest request,
            TenantDescriptor tenant,
            DataSource ds,
            long actor,
            Long schoolId,
            String gradeLevel,
            String emailPattern,
            String overridesText,
            boolean sendWelcomeEmail,
            BulkStudentPortalPreview preview,
            String notice,
            String error) {
        StudentPortalRosterSummary summary = executeChecked(() -> accountService.summarizeRoster(ds, actor, schoolId));
        List<SchoolOption> schools = executeChecked(() -> accountService.listAccessibleSchools(ds, actor));
        List<StudentPortalAccountRow> recent = executeChecked(
                () -> accountService.listRecentAccounts(ds, actor, schoolId, 50));

        boolean canViewStaff = false;
        boolean canManageInvitations = false;
        if (staffAccessService != null) {
            StaffPermissions perms = staffAccessService.evaluate(ds, actor);
            canViewStaff = perms.canViewDirectory();
            canManageInvitations = perms.canManageInvitations();
        }

        String effectivePattern = (emailPattern == null || emailPattern.isBlank())
                ? StudentPortalAccountService.DEFAULT_EMAIL_PATTERN
                : emailPattern.trim();
        String cleanGrade = gradeLevel == null ? "" : gradeLevel.trim();
        String cleanOverrides = overridesText == null ? "" : overridesText;

        List<BulkPreviewRowView> previewRows = preview == null
                ? List.of()
                : preview.rows().stream().map(this::toPreviewRowView).toList();
        List<RecentStudentAccountView> recentViews = recent.stream()
                .map(this::toRecentAccountView)
                .toList();

        return new StudentPortalBulkPage(
                tenant.displayName(),
                PrivacyBlurFilter.isBlurred(request),
                requestPath(request),
                canViewStaff,
                canManageInvitations,
                accountService.isEmailDeliveryAvailable(),
                notice,
                error,
                summary.activeStudents(),
                summary.enabledAccounts(),
                summary.revokedAccounts(),
                summary.unprovisionedStudents(),
                schoolId,
                schoolId == null ? "" : Long.toString(schoolId),
                cleanGrade,
                effectivePattern,
                StudentPortalAccountService.sampleEmailForPattern(effectivePattern),
                cleanOverrides,
                sendWelcomeEmail,
                schools,
                preview != null,
                preview == null ? 0 : preview.totalMatched(),
                preview == null ? 0 : preview.readyCount(),
                preview == null ? 0 : preview.alreadyEnabledCount(),
                preview == null ? 0 : preview.conflictCount(),
                preview == null ? 0 : preview.invalidCount(),
                previewRows,
                recentViews);
    }

    private BulkPreviewRowView toPreviewRowView(BulkStudentPortalPreviewRow r) {
        String chipClass;
        String chipIcon;
        String chipLabel;
        boolean conflict = r.isConflict();
        if (StudentPortalAccountModels.BULK_STATUS_READY.equals(r.status())) {
            chipClass = "b3c-chip b3c-chip--ok";
            chipIcon = "check_circle";
            chipLabel = "Ready";
        } else if (StudentPortalAccountModels.BULK_STATUS_ALREADY_ENABLED.equals(r.status())) {
            chipClass = "b3c-chip b3c-chip--info";
            chipIcon = "how_to_reg";
            chipLabel = "Already linked";
        } else if (conflict) {
            chipClass = "b3c-chip b3c-chip--alert";
            chipIcon = "error";
            chipLabel = "Conflict";
        } else {
            chipClass = "b3c-chip b3c-chip--warn";
            chipIcon = "warning";
            chipLabel = "Invalid";
        }
        String grade = (r.gradeLevel() == null || r.gradeLevel().isBlank()) ? "—" : r.gradeLevel();
        return new BulkPreviewRowView(
                r.studentId(),
                r.sisId(),
                r.displayName(),
                r.schoolName() + " · " + grade,
                r.proposedEmail() == null ? "" : r.proposedEmail(),
                r.status(),
                chipClass,
                chipIcon,
                chipLabel,
                r.reason() == null ? "" : r.reason(),
                conflict);
    }

    private RecentStudentAccountView toRecentAccountView(StudentPortalAccountRow r) {
        String chipClass = r.enabled() ? "b3c-chip b3c-chip--ok" : "b3c-chip b3c-chip--alert";
        String chipIcon = r.enabled() ? "check_circle" : "block";
        String chipLabel = r.enabled() ? "Enabled" : "Revoked";
        String modeLabel = StudentPortalAccountModels.AUTH_MODE_OIDC_SSO.equals(r.authMode())
                ? "OIDC SSO"
                : "Email OTP";
        String grade = (r.gradeLevel() == null || r.gradeLevel().isBlank()) ? "—" : r.gradeLevel();
        return new RecentStudentAccountView(
                r.studentId(),
                r.sisId(),
                r.displayName(),
                r.schoolName() + " · " + grade,
                r.email(),
                chipClass,
                chipIcon,
                chipLabel,
                modeLabel,
                formatDate(r.provisionedAt()),
                formatTimestamp(r.lastSignInAt()));
    }

    private StudentFrame buildStudentFrame(
            HttpServletRequest request,
            TenantDescriptor tenant,
            DataSource ds,
            long actor,
            Student student,
            String q) {
        String text = q == null ? "" : q.trim();
        Neighbors neighbors = Neighbors.none();
        SearchQuery query = SearchQuery.parse(text);
        ScopeFilter filter = studentScopeService.viewFilter(ds, actor);
        Neighbors found = studentSearchService.neighbors(ds, query, student.id(), filter);
        if (found.position() == 0 && query.status() != SearchQuery.Status.ALL) {
            found = studentSearchService.neighbors(ds, query.withAllStatuses(), student.id(), filter);
        }
        if (found.position() > 0) {
            neighbors = found;
        }
        return new StudentFrame(
                tenant.displayName(),
                PrivacyBlurFilter.isBlurred(request),
                student,
                "portal-access",
                text,
                neighbors,
                null,
                studentScopeService.canEdit(ds, actor, student.id()));
    }

    private void purgeIndexedSessions(String tenantSlug, long revokedUserId) {
        if (sessionRepositoryProvider == null || tenantSlug == null || tenantSlug.isBlank()) {
            return;
        }
        FindByIndexNameSessionRepository<? extends Session> repo = sessionRepositoryProvider.getIfAvailable();
        if (repo == null) {
            return;
        }
        String principalIndex = tenantSlug + ":" + revokedUserId;
        try {
            Map<String, ? extends Session> active = repo.findByIndexNameAndIndexValue(
                    FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME, principalIndex);
            for (String sessionId : active.keySet()) {
                repo.deleteById(sessionId);
            }
        } catch (RuntimeException ex) {
            log.warn("Failed to purge indexed Spring Sessions for principal {}", principalIndex, ex);
        }
    }

    private String formatDate(Instant instant) {
        return instant == null ? null : DATE_FMT.format(instant.atZone(districtZone));
    }

    private String formatTimestamp(Instant instant) {
        return instant == null ? null : TS_FMT.format(instant.atZone(districtZone));
    }

    private static String studentTabRedirect(long studentId, String q) {
        String base = "/students/" + studentId + "/portal-access";
        if (q == null || q.isBlank()) {
            return base;
        }
        return base + "?q=" + URLEncoder.encode(q.trim(), StandardCharsets.UTF_8);
    }

    private static RedirectView seeOther(String path) {
        RedirectView view = new RedirectView(path, true, false, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static <T> T executeChecked(java.util.function.Supplier<T> supplier) {
        try {
            return supplier.get();
        } catch (StudentPortalAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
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

    private static String requestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String qs = request.getQueryString();
        return (qs == null || qs.isBlank()) ? uri : uri + "?" + qs;
    }
}
