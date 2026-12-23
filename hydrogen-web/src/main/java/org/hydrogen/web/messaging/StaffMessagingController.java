package org.hydrogen.web.messaging;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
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
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.messaging.FamilyDigestPreferenceService;
import org.hydrogen.domain.messaging.FamilyMessagingService;
import org.hydrogen.domain.messaging.MessagingAccessService;
import org.hydrogen.domain.messaging.MessagingModels.CreateThreadRequest;
import org.hydrogen.domain.messaging.MessagingModels.DigestHealthSummary;
import org.hydrogen.domain.messaging.MessagingModels.FamilyDigestPreference;
import org.hydrogen.domain.messaging.MessagingModels.FamilyMessageView;
import org.hydrogen.domain.messaging.MessagingModels.MessageNotifyStatus;
import org.hydrogen.domain.messaging.MessagingModels.MessageThreadDetail;
import org.hydrogen.domain.messaging.MessagingModels.MessageThreadSummary;
import org.hydrogen.domain.messaging.MessagingModels.MessagingAccessDeniedException;
import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage;
import org.hydrogen.domain.messaging.MessagingModels.MessagingPermissions;
import org.hydrogen.domain.messaging.MessagingModels.MessagingPolicyBlockedException;
import org.hydrogen.domain.messaging.MessagingModels.ReachableGuardianOption;
import org.hydrogen.domain.messaging.MessagingModels.RenderedWeeklyDigest;
import org.hydrogen.domain.messaging.MessagingModels.ReplyMessageRequest;
import org.hydrogen.domain.messaging.MessagingModels.ThreadInboxFilter;
import org.hydrogen.domain.messaging.MessagingModels.ThreadStatus;
import org.hydrogen.domain.messaging.MessagingModels.WeeklyDigestPayload;
import org.hydrogen.domain.messaging.WeeklyFamilyDigestService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.messaging.StaffMessagingModels.DigestPreviewTarget;
import org.hydrogen.web.messaging.StaffMessagingModels.InboxStats;
import org.hydrogen.web.messaging.StaffMessagingModels.SectionFilterOption;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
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
 * Staff and teacher controller for Two-Way Teacher–Family Messaging and Weekly Digest Health
 * ({@code /messages/**}, {@code V089}).
 *
 * <p>Security &amp; privacy invariants:
 * <ul>
 *   <li>Every route carries FERPA {@code @AuditsStudentAccess}, sets {@code Cache-Control: private, no-store}
 *       with {@code Vary: Cookie}, requires authentication ({@code 401}), and enforces {@code own_classes} /
 *       school-scoped RBAC ({@code 403}) fail-closed.</li>
 *   <li>Custody/{@code no_contact} and FERPA Age-18 transfer-of-rights blocks are enforced server-side on every
 *       thread creation, reply, and digest preview.</li>
 *   <li>Student names never appear in {@code <title>}; student and guardian names carry {@code data-pii-blur}.</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "messaging")
public class StaffMessagingController {

    private static final int DEFAULT_INBOX_LIMIT = 150;
    private static final int DEFAULT_DIGEST_RUN_LIMIT = 100;

    private final TenantPoolManager pools;
    private final MessagingAccessService accessService;
    private final FamilyMessagingService messagingService;
    private final WeeklyFamilyDigestService digestService;
    private final FamilyDigestPreferenceService preferenceService;

    public StaffMessagingController(
            TenantPoolManager pools,
            MessagingAccessService accessService,
            FamilyMessagingService messagingService,
            WeeklyFamilyDigestService digestService,
            FamilyDigestPreferenceService preferenceService) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.messagingService = Objects.requireNonNull(messagingService, "messagingService");
        this.digestService = Objects.requireNonNull(digestService, "digestService");
        this.preferenceService = Objects.requireNonNull(preferenceService, "preferenceService");
    }

    // ---- Staff Messaging Inbox -------------------------------------------------------------------------

    @GetMapping("/messages")
    @AuditsStudentAccess(action = "viewed_staff_messages_inbox")
    public String inbox(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "sectionId", required = false) Long sectionId,
            @RequestParam(name = "status", required = false) String statusRaw,
            @RequestParam(name = "unreadOnly", defaultValue = "false") boolean unreadOnly,
            @RequestParam(name = "schoolWide", defaultValue = "false") boolean schoolWide,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireModuleEnabled(ds);

        MessagingPermissions perms = accessService.staffPermissions(ds, actor);
        if (!perms.canUse() && !perms.canManage()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to use family messaging.");
        }

        List<Long> accessibleSchoolIds = accessService.accessibleSchoolIds(ds, actor);
        Long resolvedSchoolId = resolveOptionalSchoolId(accessibleSchoolIds, schoolId);
        List<SchoolOption> visibleSchools = loadVisibleSchools(ds, accessibleSchoolIds);

        ThreadStatus statusFilter = null;
        String normalizedStatus = "";
        if (statusRaw != null && !statusRaw.isBlank()) {
            try {
                statusFilter = ThreadStatus.fromDb(statusRaw);
                normalizedStatus = statusFilter.dbValue();
            } catch (IllegalArgumentException e) {
                error = "Choose a valid conversation status filter.";
            }
        }

        Long effectiveSectionId = (sectionId != null && sectionId > 0) ? sectionId : null;
        boolean includeManaged = schoolWide && perms.canManage();

        List<MessageThreadSummary> threads;
        try {
            threads = messagingService.listStaffThreads(
                    ds,
                    actor,
                    new ThreadInboxFilter(
                            resolvedSchoolId,
                            effectiveSectionId,
                            statusFilter,
                            unreadOnly,
                            includeManaged,
                            DEFAULT_INBOX_LIMIT));
        } catch (MessagingAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }

        List<Long> sectionSchools = resolvedSchoolId != null ? List.of(resolvedSchoolId) : accessibleSchoolIds;
        List<SectionFilterOption> sections = loadVisibleSections(ds, actor, perms.canManage(), sectionSchools);

        int openCount = 0;
        int unreadCount = 0;
        int deferredCount = 0;
        for (MessageThreadSummary t : threads) {
            if (t.status() == ThreadStatus.OPEN) {
                openCount++;
            }
            if (t.unreadCount() > 0) {
                unreadCount++;
            }
            if (t.hasDeferredNotification()) {
                deferredCount++;
            }
        }
        InboxStats stats = new InboxStats(threads.size(), openCount, unreadCount, deferredCount);

        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, perms, request);
        model.addAttribute("sections", sections);
        model.addAttribute("selectedSectionId", effectiveSectionId);
        model.addAttribute("statusFilter", normalizedStatus);
        model.addAttribute("unreadOnly", unreadOnly);
        model.addAttribute("schoolWideView", includeManaged);
        model.addAttribute("stats", stats);
        model.addAttribute("threads", threads);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "messaging/staff_inbox";
    }

    // ---- New Conversation Composer (Reachable-Only Picker) ---------------------------------------------

    @GetMapping("/messages/new")
    @AuditsStudentAccess(action = "viewed_staff_message_composer")
    public String newThreadForm(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "sectionId", required = false) Long sectionId,
            @RequestParam(name = "q", required = false) String searchQuery,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireModuleEnabled(ds);

        MessagingPermissions perms = accessService.staffPermissions(ds, actor);
        if (!perms.canUse() && !perms.canManage()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to start family conversations.");
        }

        List<Long> accessibleSchoolIds = accessService.accessibleSchoolIds(ds, actor);
        Long resolvedSchoolId = resolveOptionalSchoolId(accessibleSchoolIds, schoolId);
        List<SchoolOption> visibleSchools = loadVisibleSchools(ds, accessibleSchoolIds);
        Long effectiveSectionId = (sectionId != null && sectionId > 0) ? sectionId : null;
        String cleanQuery = searchQuery == null ? "" : searchQuery.trim();

        List<ReachableGuardianOption> reachable = accessService.listReachableGuardians(
                ds, actor, resolvedSchoolId, effectiveSectionId, cleanQuery.isEmpty() ? null : cleanQuery);

        List<ReachableGuardianOption> contactableOptions = new ArrayList<>();
        List<ReachableGuardianOption> blockedOptions = new ArrayList<>();
        for (ReachableGuardianOption opt : reachable) {
            if (opt.contactable()) {
                contactableOptions.add(opt);
            } else {
                blockedOptions.add(opt);
            }
        }

        List<Long> sectionSchools = resolvedSchoolId != null ? List.of(resolvedSchoolId) : accessibleSchoolIds;
        List<SectionFilterOption> sections = loadVisibleSections(ds, actor, perms.canManage(), sectionSchools);

        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, perms, request);
        model.addAttribute("sections", sections);
        model.addAttribute("selectedSectionId", effectiveSectionId);
        model.addAttribute("searchQuery", cleanQuery);
        model.addAttribute("contactableOptions", contactableOptions);
        model.addAttribute("blockedOptions", blockedOptions);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "messaging/staff_new";
    }

    @PostMapping("/messages")
    @AuditsStudentAccess(action = "created_staff_message_thread")
    public String createThread(
            @RequestParam(name = "recipientKey", required = false) String recipientKey,
            @RequestParam(name = "studentId", required = false) Long studentIdParam,
            @RequestParam(name = "guardianId", required = false) Long guardianIdParam,
            @RequestParam(name = "sectionId", required = false) Long sectionIdParam,
            @RequestParam(name = "subject", defaultValue = "") String subject,
            @RequestParam(name = "body", defaultValue = "") String body,
            @RequestParam(name = "originalLanguage", defaultValue = "en") String originalLanguageRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireModuleEnabled(ds);

        MessagingPermissions perms = accessService.staffPermissions(ds, actor);
        if (!perms.canUse() && !perms.canManage()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to send family messages.");
        }

        Long studentId = studentIdParam;
        Long guardianId = guardianIdParam;
        Long sectionId = (sectionIdParam != null && sectionIdParam > 0) ? sectionIdParam : null;

        if (recipientKey != null && !recipientKey.isBlank()) {
            String[] parts = recipientKey.trim().split(":");
            if (parts.length < 2 || parts.length > 3) {
                redirect.addAttribute("error", "Choose a valid student and guardian from the picker.");
                return "redirect:/messages/new";
            }
            try {
                studentId = Long.parseLong(parts[0]);
                guardianId = Long.parseLong(parts[1]);
                if (parts.length == 3) {
                    long parsedSec = Long.parseLong(parts[2]);
                    sectionId = parsedSec > 0 ? parsedSec : null;
                }
            } catch (NumberFormatException e) {
                redirect.addAttribute("error", "Choose a valid student and guardian from the picker.");
                return "redirect:/messages/new";
            }
        }

        if (studentId == null || studentId <= 0 || guardianId == null || guardianId <= 0) {
            redirect.addAttribute("error", "Select a student and guardian before sending a message.");
            return "redirect:/messages/new";
        }

        MessagingLanguage lang = MessagingLanguage.parseNullable(originalLanguageRaw);
        if (lang == null) {
            redirect.addAttribute("error", "Choose a supported message language.");
            return "redirect:/messages/new";
        }

        try {
            MessageThreadDetail detail = messagingService.createOrReuseThread(
                    ds,
                    actor,
                    new CreateThreadRequest(studentId, guardianId, sectionId, subject, body, lang));
            boolean deferred = !detail.messages().isEmpty()
                    && detail.messages().getLast().notifyStatus() == MessageNotifyStatus.DEFERRED_QUIET_HOURS;
            String noticeMsg = deferred
                    ? "We saved your message in the family portal and deferred external alerts until quiet hours end."
                    : "We sent your message and opened the conversation.";
            redirect.addAttribute("notice", noticeMsg);
            return "redirect:/messages/" + detail.thread().id();
        } catch (MessagingAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (MessagingPolicyBlockedException blocked) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, blocked.getMessage());
        } catch (IllegalArgumentException invalid) {
            redirect.addAttribute("error", invalid.getMessage());
            return "redirect:/messages/new";
        }
    }

    // ---- Dual-Language Thread View, Reply & Status Management ------------------------------------------

    @GetMapping("/messages/{threadId}")
    @AuditsStudentAccess(action = "viewed_staff_message_thread")
    public String viewThread(
            @PathVariable("threadId") long threadId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireModuleEnabled(ds);

        MessageThreadDetail detail;
        try {
            detail = messagingService.getStaffThreadDetail(ds, actor, threadId, true);
        } catch (MessagingAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }

        MessagingPermissions perms = accessService.staffPermissionsForSchool(ds, actor, detail.thread().schoolId());

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", detail.thread().schoolName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("permissions", perms);
        model.addAttribute("detail", detail);
        model.addAttribute("translationEnabled", messagingService.isTranslationActive());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "messaging/staff_thread";
    }

    @PostMapping("/messages/{threadId}")
    @AuditsStudentAccess(action = "replied_staff_message_thread")
    public String replyToThread(
            @PathVariable("threadId") long threadId,
            @RequestParam(name = "body", defaultValue = "") String body,
            @RequestParam(name = "originalLanguage", defaultValue = "en") String originalLanguageRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireModuleEnabled(ds);

        MessagingLanguage lang = MessagingLanguage.parseNullable(originalLanguageRaw);
        if (lang == null) {
            redirect.addAttribute("error", "Choose a supported message language.");
            return "redirect:/messages/" + threadId;
        }

        try {
            FamilyMessageView posted = messagingService.postStaffReply(
                    ds, actor, new ReplyMessageRequest(threadId, body, lang));
            String noticeMsg = posted.notifyStatus() == MessageNotifyStatus.DEFERRED_QUIET_HOURS
                    ? "We saved your reply in the family portal and deferred external alerts until quiet hours end."
                    : "We sent your reply.";
            redirect.addAttribute("notice", noticeMsg);
            return "redirect:/messages/" + threadId;
        } catch (MessagingAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (MessagingPolicyBlockedException blocked) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, blocked.getMessage());
        } catch (IllegalArgumentException invalid) {
            redirect.addAttribute("error", invalid.getMessage());
            return "redirect:/messages/" + threadId;
        }
    }

    @PostMapping("/messages/{threadId}/status")
    @AuditsStudentAccess(action = "updated_staff_message_thread_status")
    public String updateThreadStatus(
            @PathVariable("threadId") long threadId,
            @RequestParam("status") String statusRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireModuleEnabled(ds);

        ThreadStatus newStatus;
        try {
            newStatus = ThreadStatus.fromDb(statusRaw);
        } catch (IllegalArgumentException invalid) {
            redirect.addAttribute("error", "Choose a valid thread status.");
            return "redirect:/messages/" + threadId;
        }

        try {
            MessageThreadSummary updated = messagingService.updateThreadStatus(ds, actor, threadId, newStatus);
            redirect.addAttribute(
                    "notice",
                    "We updated the conversation status to "
                            + StaffMessagingModels.threadStatusLabel(updated.status()) + ".");
            return "redirect:/messages/" + threadId;
        } catch (MessagingAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (IllegalStateException conflict) {
            redirect.addAttribute("error", conflict.getMessage());
            return "redirect:/messages/" + threadId;
        }
    }

    // ---- Admin Weekly Digest Run Monitor & Preview -----------------------------------------------------

    @GetMapping("/messages/digests")
    @AuditsStudentAccess(action = "viewed_weekly_digest_health")
    public String digestHealth(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "weekEnding", required = false) String weekEndingRaw,
            @RequestParam(name = "previewPair", required = false) String previewPair,
            @RequestParam(name = "previewStudentId", required = false) Long previewStudentIdParam,
            @RequestParam(name = "previewGuardianId", required = false) Long previewGuardianIdParam,
            @RequestParam(name = "previewLang", required = false) String previewLangRaw,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireModuleEnabled(ds);

        List<Long> digestSchoolIds;
        try {
            digestSchoolIds = accessService.requireDigestManageAccess(ds, actor, schoolId);
        } catch (MessagingAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }

        List<Long> allDigestSchoolIds = accessService.digestManageSchoolIds(ds, actor);
        List<SchoolOption> visibleSchools = loadVisibleSchools(ds, allDigestSchoolIds);
        Long resolvedSchoolId = (schoolId != null && schoolId > 0) ? schoolId : null;

        LocalDate requestedWeek = null;
        if (weekEndingRaw != null && !weekEndingRaw.isBlank()) {
            try {
                requestedWeek = WeeklyFamilyDigestService.resolveWeekEndingFriday(LocalDate.parse(weekEndingRaw.trim()));
            } catch (DateTimeParseException e) {
                error = "Enter a valid YYYY-MM-DD date for the week ending Friday.";
            }
        }

        DigestHealthSummary health;
        try {
            health = digestService.getDigestHealthSummary(
                    ds, actor, resolvedSchoolId, requestedWeek, DEFAULT_DIGEST_RUN_LIMIT);
        } catch (MessagingAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }

        List<DigestPreviewTarget> previewTargets = loadDigestPreviewTargets(ds, actor, resolvedSchoolId, digestSchoolIds);

        Long pStudentId = previewStudentIdParam;
        Long pGuardianId = previewGuardianIdParam;
        if (previewPair != null && !previewPair.isBlank()) {
            String[] parts = previewPair.trim().split(":");
            if (parts.length == 2) {
                try {
                    pStudentId = Long.parseLong(parts[0]);
                    pGuardianId = Long.parseLong(parts[1]);
                } catch (NumberFormatException ignored) {
                    error = "Select a valid student and guardian pair to preview.";
                }
            }
        }

        String cleanPreviewLang = "";
        MessagingLanguage langOverride = null;
        if (previewLangRaw != null && !previewLangRaw.isBlank()) {
            langOverride = MessagingLanguage.parseNullable(previewLangRaw);
            if (langOverride != null) {
                cleanPreviewLang = langOverride.code();
            } else {
                error = "Choose a supported preview language (en, es, ar, or bn).";
            }
        }

        RenderedWeeklyDigest renderedPreview = null;
        if (pStudentId != null && pStudentId > 0 && pGuardianId != null && pGuardianId > 0) {
            try {
                // Always run the domain privacy + authorization check first.
                renderedPreview = digestService.previewDigestForStudent(
                        ds, actor, pStudentId, pGuardianId, health.weekEndingDate());
                if (langOverride != null && langOverride != renderedPreview.language()) {
                    FamilyDigestPreference basePref =
                            preferenceService.getEffectivePreference(ds, pGuardianId, pStudentId);
                    FamilyDigestPreference previewPref = new FamilyDigestPreference(
                            basePref.id(),
                            basePref.guardianId(),
                            basePref.studentId(),
                            basePref.enabled(),
                            basePref.deliveryChannel(),
                            langOverride,
                            basePref.includeGrades(),
                            basePref.includeAttendance(),
                            basePref.includeBalances(),
                            basePref.updatedByUserId(),
                            basePref.updatedAt());
                    WeeklyDigestPayload payload = digestService.buildDigestPayload(
                            ds, pGuardianId, pStudentId, health.weekEndingDate(), previewPref);
                    renderedPreview = digestService.templateRenderer().render(payload);
                }
            } catch (MessagingAccessDeniedException denied) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
            } catch (MessagingPolicyBlockedException blocked) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, blocked.getMessage());
            } catch (IllegalArgumentException invalid) {
                error = invalid.getMessage();
            }
        }

        MessagingPermissions perms = accessService.staffPermissions(ds, actor);
        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, perms, request);
        model.addAttribute("weekEndingIso", health.weekEndingDate().toString());
        model.addAttribute("health", health);
        model.addAttribute("previewTargets", previewTargets);
        model.addAttribute("previewStudentId", pStudentId);
        model.addAttribute("previewGuardianId", pGuardianId);
        model.addAttribute("previewLanguageCode", cleanPreviewLang);
        model.addAttribute("renderedPreview", renderedPreview);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "messaging/staff_digest_health";
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static long requireActor(HttpServletRequest request) {
        var auth = TemplateSecurity.currentUser();
        if (auth != null && auth.userId() > 0) {
            return auth.userId();
        }
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id
                && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private void requireModuleEnabled(DataSource ds) {
        if (!accessService.isModuleEnabled(ds)) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND, "Two-Way Family Messaging is not enabled for this district.");
        }
    }

    private static Long resolveOptionalSchoolId(List<Long> accessibleIds, Long requestedSchoolId) {
        if (accessibleIds == null || accessibleIds.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to access family messaging.");
        }
        if (requestedSchoolId == null) {
            return null;
        }
        if (!accessibleIds.contains(requestedSchoolId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to access family messaging for this building.");
        }
        return requestedSchoolId;
    }

    private static String requestPath(HttpServletRequest request) {
        String q = request.getQueryString();
        return q == null || q.isEmpty() ? request.getRequestURI() : request.getRequestURI() + "?" + q;
    }

    private static void populateShellAttributes(
            Model model,
            TenantDescriptor tenant,
            List<SchoolOption> visibleSchools,
            Long resolvedSchoolId,
            MessagingPermissions perms,
            HttpServletRequest request) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", StaffMessagingModels.schoolNameFor(visibleSchools, resolvedSchoolId));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("selectedSchoolId", resolvedSchoolId);
        model.addAttribute("permissions", perms);
    }

    private static List<SchoolOption> loadVisibleSchools(DataSource ds, List<Long> accessibleIds) {
        if (accessibleIds == null || accessibleIds.isEmpty()) {
            return List.of();
        }
        return JdbcClient.create(ds)
                .sql("SELECT id, name FROM dbo.schools WHERE active = 1 ORDER BY name ASC, id ASC")
                .query((rs, n) -> new SchoolOption(rs.getLong("id"), rs.getString("name")))
                .list()
                .stream()
                .filter(sc -> accessibleIds.contains(sc.id()))
                .toList();
    }

    private static List<SectionFilterOption> loadVisibleSections(
            DataSource ds, long actorUserId, boolean canManageSchool, List<Long> schoolIds) {
        if (schoolIds == null || schoolIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(", ", schoolIds.stream().map(id -> "?").toList());
        JdbcClient jdbc = JdbcClient.create(ds);

        if (canManageSchool) {
            return jdbc.sql("""
                            SELECT sec.id, sec.school_id, c.course_code, c.title, sec.section_number
                            FROM dbo.sections AS sec
                            JOIN dbo.courses AS c ON c.id = sec.course_id
                            WHERE sec.active = 1
                              AND sec.school_id IN (""" + placeholders + """
                            )
                            ORDER BY c.course_code ASC, sec.section_number ASC, sec.id ASC
                            """)
                    .params(schoolIds)
                    .query((rs, n) -> new SectionFilterOption(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            formatSectionLabel(
                                    rs.getString("course_code"),
                                    rs.getString("title"),
                                    rs.getString("section_number"))))
                    .list();
        }

        List<Object> params = new ArrayList<>();
        params.add(actorUserId);
        params.addAll(schoolIds);
        return jdbc.sql("""
                        SELECT DISTINCT sec.id, sec.school_id, c.course_code, c.title, sec.section_number
                        FROM dbo.section_teachers AS st
                        JOIN dbo.sections AS sec ON sec.id = st.section_id AND sec.active = 1
                        JOIN dbo.courses AS c ON c.id = sec.course_id
                        WHERE st.user_id = ?
                          AND st.active = 1
                          AND sec.school_id IN (""" + placeholders + """
                        )
                        ORDER BY c.course_code ASC, sec.section_number ASC, sec.id ASC
                        """)
                .params(params)
                .query((rs, n) -> new SectionFilterOption(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        formatSectionLabel(
                                rs.getString("course_code"),
                                rs.getString("title"),
                                rs.getString("section_number"))))
                .list();
    }

    private List<DigestPreviewTarget> loadDigestPreviewTargets(
            DataSource ds, long actorUserId, Long selectedSchoolId, List<Long> authorizedSchoolIds) {
        List<ReachableGuardianOption> reachable = accessService.listReachableGuardians(
                ds, actorUserId, selectedSchoolId, null, null);
        Map<String, DigestPreviewTarget> deduped = new LinkedHashMap<>();
        for (ReachableGuardianOption opt : reachable) {
            if (!opt.contactable() || !authorizedSchoolIds.contains(opt.schoolId())) {
                continue;
            }
            String key = opt.studentId() + ":" + opt.guardianId();
            deduped.putIfAbsent(key, new DigestPreviewTarget(
                    opt.studentId(),
                    opt.guardianId(),
                    opt.schoolId(),
                    opt.studentDisplayName(),
                    opt.guardianDisplayName(),
                    opt.schoolName(),
                    opt.preferredLanguage()));
        }
        return List.copyOf(deduped.values());
    }

    private static String formatSectionLabel(String courseCode, String courseTitle, String sectionNumber) {
        String code = courseCode == null ? "" : courseCode.trim();
        String title = courseTitle == null ? "" : courseTitle.trim();
        String sec = sectionNumber == null ? "" : sectionNumber.trim();
        StringBuilder sb = new StringBuilder();
        if (!code.isEmpty()) {
            sb.append(code);
        }
        if (!title.isEmpty()) {
            if (!sb.isEmpty()) {
                sb.append(" · ");
            }
            sb.append(title);
        }
        if (!sec.isEmpty()) {
            sb.append(" (Sec ").append(sec).append(')');
        }
        return sb.isEmpty() ? "Section" : sb.toString();
    }
}
