package org.hydrogen.web.messaging;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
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
import org.hydrogen.domain.messaging.FamilyDigestPreferenceService;
import org.hydrogen.domain.messaging.FamilyMessagingService;
import org.hydrogen.domain.messaging.MessagingAccessService;
import org.hydrogen.domain.messaging.MessagingModels.DigestDeliveryChannel;
import org.hydrogen.domain.messaging.MessagingModels.FamilyDigestPreference;
import org.hydrogen.domain.messaging.MessagingModels.FamilyMessageView;
import org.hydrogen.domain.messaging.MessagingModels.GuardianPrivacyCheck;
import org.hydrogen.domain.messaging.MessagingModels.GuardianProfile;
import org.hydrogen.domain.messaging.MessagingModels.MessageNotifyStatus;
import org.hydrogen.domain.messaging.MessagingModels.MessageThreadDetail;
import org.hydrogen.domain.messaging.MessagingModels.MessageThreadSummary;
import org.hydrogen.domain.messaging.MessagingModels.MessagingAccessDeniedException;
import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage;
import org.hydrogen.domain.messaging.MessagingModels.MessagingPolicyBlockedException;
import org.hydrogen.domain.messaging.MessagingModels.ReplyMessageRequest;
import org.hydrogen.domain.messaging.MessagingModels.ThreadStatus;
import org.hydrogen.domain.messaging.MessagingModels.UpsertDigestPreferenceRequest;
import org.hydrogen.domain.outreach.OutreachSettings;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.LinkedStudentCard;
import org.hydrogen.domain.portals.PortalAccessService.PortalHomeView;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.messaging.PortalMessagingModels.DigestStudentSummary;
import org.hydrogen.web.messaging.PortalMessagingModels.PortalChildOption;
import org.hydrogen.web.messaging.PortalMessagingModels.PortalInboxStats;
import org.hydrogen.web.messaging.PortalMessagingModels.PortalMessageEntryView;
import org.hydrogen.web.messaging.PortalMessagingModels.PortalQuietHoursNotice;
import org.hydrogen.web.messaging.PortalMessagingModels.PortalThreadRowView;
import org.hydrogen.web.portals.PortalChromeLoader;
import org.hydrogen.web.portals.PortalChromeModel;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Family Portal Two-Way Messaging Inbox &amp; Friday Weekly Digest Preferences controller
 * ({@code /portal/messages}, {@code /portal/messages/{threadId}}, {@code /portal/digest-preferences}).
 *
 * <p>Security &amp; FERPA invariants:
 * <ul>
 *   <li>Annotated with {@code @AuditsStudentAccess(action = "portal_messaging")} on the controller and every
 *       handler so every inbox read, thread read, reply, and digest preference update is logged.</li>
 *   <li>Emits {@code Cache-Control: private, no-store} and {@code Vary: Cookie} on every response.</li>
 *   <li>Verifies active guardian identity and strict thread/student ownership on every request (returning
 *       {@code 403 Forbidden} for other guardians, non-guardian accounts, custody-restricted links, or
 *       FERPA Age-18 locked conversations).</li>
 *   <li>Never puts student names in {@code <title>} or redirect query parameters, and marks every student
 *       and guardian name with {@code data-pii-blur} in templates.</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "portal_messaging")
public class PortalMessagingController {

    private final TenantPoolManager pools;
    private final MessagingAccessService accessService;
    private final FamilyMessagingService messagingService;
    private final FamilyDigestPreferenceService preferenceService;
    private final PortalAccessService portalService;
    private final PortalChromeLoader portalChromeLoader;

    @Autowired
    public PortalMessagingController(
            TenantPoolManager pools,
            MessagingAccessService accessService,
            FamilyMessagingService messagingService,
            FamilyDigestPreferenceService preferenceService,
            ObjectProvider<PortalAccessService> portalServiceProvider,
            ObjectProvider<PortalChromeLoader> portalChromeLoaderProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.messagingService = Objects.requireNonNull(messagingService, "messagingService");
        this.preferenceService = Objects.requireNonNull(preferenceService, "preferenceService");
        PortalAccessService resolvedPortal =
                portalServiceProvider != null ? portalServiceProvider.getIfAvailable() : null;
        this.portalService = resolvedPortal != null ? resolvedPortal : new PortalAccessService();
        PortalChromeLoader resolvedChrome =
                portalChromeLoaderProvider != null ? portalChromeLoaderProvider.getIfAvailable() : null;
        this.portalChromeLoader = resolvedChrome != null ? resolvedChrome : new PortalChromeLoader(this.portalService);
    }

    public PortalMessagingController(
            TenantPoolManager pools,
            MessagingAccessService accessService,
            FamilyMessagingService messagingService,
            FamilyDigestPreferenceService preferenceService,
            PortalAccessService portalService) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.messagingService = Objects.requireNonNull(messagingService, "messagingService");
        this.preferenceService = Objects.requireNonNull(preferenceService, "preferenceService");
        this.portalService = portalService != null ? portalService : new PortalAccessService();
        this.portalChromeLoader = new PortalChromeLoader(this.portalService);
    }

    // ---- GET /portal/messages --------------------------------------------------------------------------

    @GetMapping("/portal/messages")
    @AuditsStudentAccess(action = "portal_messaging")
    public ModelAndView showInbox(
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        GuardianProfile guardian;
        List<MessageThreadSummary> allRawThreads;
        try {
            guardian = accessService.requireGuardianProfile(ds, actor);
            if (studentId != null) {
                accessService.requireGuardianForStudent(ds, actor, studentId);
            }
            allRawThreads = messagingService.listGuardianThreads(ds, actor);
        } catch (MessagingAccessDeniedException | MessagingPolicyBlockedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        }

        OutreachSettings outreachSettings = accessService.complianceGuard().settings();
        ZoneId zone = outreachSettings.zone();
        PortalHomeView portalHome = safeResolvePortalHome(ds, actor);

        List<PortalChildOption> eligibleChildren = new ArrayList<>();
        int lockedChildCount = 0;
        if (portalHome != null) {
            for (LinkedStudentCard card : portalHome.linkedStudents()) {
                if (card.allowed()) {
                    GuardianPrivacyCheck check = accessService.checkGuardianPrivacy(ds, card.studentId(), guardian.guardianId());
                    if (check.allowed()) {
                        eligibleChildren.add(new PortalChildOption(
                                card.studentId(),
                                card.displayName(),
                                card.gradeLevel() == null || card.gradeLevel().isBlank() ? "—" : card.gradeLevel(),
                                card.schoolName()));
                    } else if (check.ferpaAge18Blocked()) {
                        lockedChildCount++;
                    }
                } else {
                    lockedChildCount++;
                }
            }
        }

        List<PortalThreadRowView> allowedRows = new ArrayList<>();
        int totalUnreadAllAllowed = 0;
        int openThreadsCount = 0;
        int ferpaLockedThreadsCount = 0;
        for (MessageThreadSummary summary : allRawThreads) {
            GuardianPrivacyCheck check = accessService.checkGuardianPrivacy(ds, summary.studentId(), guardian.guardianId());
            if (!check.allowed()) {
                if (check.ferpaAge18Blocked()) {
                    ferpaLockedThreadsCount++;
                }
                continue;
            }
            totalUnreadAllAllowed += Math.max(0, summary.unreadCount());
            if (studentId != null && summary.studentId() != studentId.longValue()) {
                continue;
            }
            if (summary.status() == ThreadStatus.OPEN) {
                openThreadsCount++;
            }
            allowedRows.add(PortalMessagingModels.toThreadRow(summary, zone));
        }

        int effectiveLockedCount = Math.max(lockedChildCount, ferpaLockedThreadsCount > 0 ? 1 : 0);
        PortalChromeModel portalChrome = buildPortalChrome(
                ds, actor, portalHome, studentId, PortalChromeModel.TAB_MESSAGES, totalUnreadAllAllowed);
        PortalInboxStats stats = new PortalInboxStats(
                allowedRows.size(),
                openThreadsCount,
                totalUnreadAllAllowed,
                eligibleChildren.size(),
                effectiveLockedCount);
        PortalQuietHoursNotice quietHours = PortalMessagingModels.buildQuietHoursNotice(outreachSettings);
        FamilyDigestPreference householdPref = loadHouseholdPreference(ds, actor, guardian);

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", studentId != null ? "/portal/messages?studentId=" + studentId : "/portal/messages");
        model.put("portalChrome", portalChrome);
        model.put("guardian", guardian);
        model.put("stats", stats);
        model.put("threads", List.copyOf(allowedRows));
        model.put("eligibleChildren", List.copyOf(eligibleChildren));
        model.put("selectedStudentId", studentId);
        model.put("quietHours", quietHours);
        model.put("householdPref", householdPref);
        model.put("notice", sanitizeMessage(notice));
        model.put("error", sanitizeMessage(error));
        return new ModelAndView("messaging/portal_inbox", model);
    }

    // ---- GET /portal/messages/{threadId} ---------------------------------------------------------------

    @GetMapping("/portal/messages/{threadId}")
    @AuditsStudentAccess(action = "portal_messaging")
    public ModelAndView showThread(
            @PathVariable("threadId") long threadId,
            @RequestParam(name = "view", required = false, defaultValue = "both") String view,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        GuardianProfile guardian;
        MessageThreadDetail detail;
        try {
            guardian = accessService.requireGuardianProfile(ds, actor);
            detail = messagingService.getGuardianThreadDetail(ds, actor, threadId, true);
        } catch (MessagingAccessDeniedException | MessagingPolicyBlockedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        }

        OutreachSettings outreachSettings = accessService.complianceGuard().settings();
        ZoneId zone = outreachSettings.zone();
        String viewMode = PortalMessagingModels.normalizeViewMode(view);

        List<PortalMessageEntryView> entries = new ArrayList<>(detail.messages().size());
        boolean anyTranslated = false;
        boolean anyDeferred = false;
        for (FamilyMessageView msg : detail.messages()) {
            PortalMessageEntryView entry = PortalMessagingModels.toMessageEntry(msg, zone);
            entries.add(entry);
            if (entry.hasTranslation()) {
                anyTranslated = true;
            }
            if (entry.notifyStatus() == MessageNotifyStatus.DEFERRED_QUIET_HOURS) {
                anyDeferred = true;
            }
        }

        MessagingLanguage threadLanguage = detail.thread().guardianLanguage() != null
                ? detail.thread().guardianLanguage()
                : guardian.preferredLanguage();
        if (threadLanguage == null) {
            threadLanguage = MessagingLanguage.EN;
        }

        PortalHomeView portalHome = safeResolvePortalHome(ds, actor);
        int unreadCount = countGuardianUnread(ds, actor, guardian.guardianId());
        Long activeStudent = detail.ferpaAge18Locked() ? null : detail.thread().studentId();
        PortalChromeModel portalChrome = buildPortalChrome(
                ds, actor, portalHome, activeStudent, PortalChromeModel.TAB_MESSAGES, unreadCount);
        PortalQuietHoursNotice quietHours = PortalMessagingModels.buildQuietHoursNotice(outreachSettings);

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/portal/messages/" + threadId);
        model.put("portalChrome", portalChrome);
        model.put("guardian", guardian);
        model.put("detail", detail);
        model.put("messages", List.copyOf(entries));
        model.put("anyTranslated", anyTranslated);
        model.put("anyDeferred", anyDeferred);
        model.put("viewMode", viewMode);
        model.put("threadLanguage", threadLanguage);
        model.put("translationActive", messagingService.isTranslationActive());
        model.put("quietHours", quietHours);
        model.put("notice", sanitizeMessage(notice));
        model.put("error", sanitizeMessage(error));

        ModelAndView mv = new ModelAndView("messaging/portal_thread", model);
        if (detail.ferpaAge18Locked()) {
            mv.setStatus(HttpStatus.FORBIDDEN);
        }
        return mv;
    }

    // ---- POST /portal/messages/{threadId} --------------------------------------------------------------

    @PostMapping("/portal/messages/{threadId}")
    @AuditsStudentAccess(action = "portal_messaging")
    public ModelAndView replyToThread(
            @PathVariable("threadId") long threadId,
            @RequestParam(name = "body", required = false) String body,
            @RequestParam(name = "originalLanguage", required = false) String originalLanguage,
            @RequestParam(name = "view", required = false) String view,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        MessagingLanguage lang = MessagingLanguage.parseNullable(originalLanguage);
        if (originalLanguage != null && !originalLanguage.isBlank() && lang == null) {
            return redirectToThread(threadId, view, "error", "Please choose one of the supported message languages.");
        }

        FamilyMessageView posted;
        try {
            posted = messagingService.postGuardianReply(
                    ds, actor, new ReplyMessageRequest(threadId, body, lang));
        } catch (MessagingAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        } catch (MessagingPolicyBlockedException blocked) {
            if ("thread_locked".equals(blocked.reasonCode()) || "thread_archived".equals(blocked.reasonCode())) {
                return redirectToThread(
                        threadId, view, "error", PortalMessagingModels.lockReasonMessage(blocked.reasonCode()));
            }
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, blocked.getMessage(), blocked);
        } catch (IllegalArgumentException validation) {
            String detail = sanitizeMessage(validation.getMessage());
            return redirectToThread(
                    threadId,
                    view,
                    "error",
                    detail == null ? "Please write a message before sending your reply." : detail);
        }

        String noticeMessage = posted.notifyStatus() == MessageNotifyStatus.DEFERRED_QUIET_HOURS
                ? "Your reply was saved in this conversation. Because quiet hours are active, the teacher alert will send when quiet hours end."
                : "Your reply was sent and saved to this conversation.";
        return redirectToThread(threadId, view, "notice", noticeMessage);
    }

    // ---- GET /portal/digest-preferences ----------------------------------------------------------------

    @GetMapping("/portal/digest-preferences")
    @AuditsStudentAccess(action = "portal_messaging")
    public ModelAndView showDigestPreferences(
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        GuardianProfile guardian;
        List<FamilyDigestPreference> savedRows;
        try {
            guardian = accessService.requireGuardianProfile(ds, actor);
            if (studentId != null) {
                accessService.requireGuardianForStudent(ds, actor, studentId);
            }
            savedRows = preferenceService.listPreferencesForGuardian(ds, actor);
        } catch (MessagingAccessDeniedException | MessagingPolicyBlockedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        }

        FamilyDigestPreference householdDefault = null;
        Map<Long, FamilyDigestPreference> overridesByStudent = new LinkedHashMap<>();
        for (FamilyDigestPreference row : savedRows) {
            if (row.studentId() == null) {
                householdDefault = row;
            } else {
                overridesByStudent.put(row.studentId(), row);
            }
        }
        if (householdDefault == null) {
            householdDefault = synthesizedDefault(guardian);
        }

        PortalHomeView portalHome = safeResolvePortalHome(ds, actor);
        List<DigestStudentSummary> studentSummaries = new ArrayList<>();
        int lockedChildCount = 0;
        String selectedStudentName = null;
        if (portalHome != null) {
            for (LinkedStudentCard card : portalHome.linkedStudents()) {
                if (card.allowed()) {
                    GuardianPrivacyCheck check = accessService.checkGuardianPrivacy(ds, card.studentId(), guardian.guardianId());
                    if (check.allowed()) {
                        FamilyDigestPreference effective =
                                preferenceService.getEffectivePreference(ds, guardian.guardianId(), card.studentId());
                        studentSummaries.add(new DigestStudentSummary(
                                card.studentId(),
                                card.displayName(),
                                card.gradeLevel() == null || card.gradeLevel().isBlank() ? "—" : card.gradeLevel(),
                                card.schoolName(),
                                overridesByStudent.containsKey(card.studentId()),
                                effective));
                        if (studentId != null && card.studentId() == studentId.longValue()) {
                            selectedStudentName = card.displayName();
                        }
                    } else if (check.ferpaAge18Blocked()) {
                        lockedChildCount++;
                    }
                } else {
                    lockedChildCount++;
                }
            }
        }

        FamilyDigestPreference activePreference = studentId != null
                ? preferenceService.getEffectivePreference(ds, guardian.guardianId(), studentId)
                : householdDefault;

        int unreadCount = countGuardianUnread(ds, actor, guardian.guardianId());
        PortalChromeModel portalChrome = buildPortalChrome(
                ds, actor, portalHome, studentId, PortalChromeModel.TAB_MESSAGES, unreadCount);
        PortalQuietHoursNotice quietHours =
                PortalMessagingModels.buildQuietHoursNotice(accessService.complianceGuard().settings());

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", studentId != null
                ? "/portal/digest-preferences?studentId=" + studentId
                : "/portal/digest-preferences");
        model.put("portalChrome", portalChrome);
        model.put("guardian", guardian);
        model.put("selectedStudentId", studentId);
        model.put("selectedStudentName", selectedStudentName);
        model.put("preference", activePreference);
        model.put("householdDefault", householdDefault);
        model.put("students", List.copyOf(studentSummaries));
        model.put("lockedChildCount", lockedChildCount);
        model.put("quietHours", quietHours);
        model.put("notice", sanitizeMessage(notice));
        model.put("error", sanitizeMessage(error));
        return new ModelAndView("messaging/portal_digest_prefs", model);
    }

    // ---- POST /portal/digest-preferences ---------------------------------------------------------------

    @PostMapping("/portal/digest-preferences")
    @AuditsStudentAccess(action = "portal_messaging")
    public ModelAndView saveDigestPreferences(
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "enabled", required = false, defaultValue = "false") boolean enabled,
            @RequestParam(name = "deliveryChannel", required = false, defaultValue = "email") String deliveryChannel,
            @RequestParam(name = "preferredLanguage", required = false, defaultValue = "en") String preferredLanguage,
            @RequestParam(name = "includeGrades", required = false, defaultValue = "false") boolean includeGrades,
            @RequestParam(name = "includeAttendance", required = false, defaultValue = "false") boolean includeAttendance,
            @RequestParam(name = "includeBalances", required = false, defaultValue = "false") boolean includeBalances,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        DigestDeliveryChannel channel;
        MessagingLanguage language;
        try {
            channel = DigestDeliveryChannel.fromDb(deliveryChannel);
            language = MessagingLanguage.fromCode(preferredLanguage);
        } catch (IllegalArgumentException invalid) {
            return redirectToDigestPrefs(
                    studentId, "error", "Please select a valid delivery channel and supported language.");
        }

        try {
            preferenceService.upsertGuardianPreference(
                    ds,
                    actor,
                    new UpsertDigestPreferenceRequest(
                            studentId,
                            enabled,
                            channel,
                            language,
                            includeGrades,
                            includeAttendance,
                            includeBalances));
        } catch (MessagingAccessDeniedException | MessagingPolicyBlockedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        }

        String noticeMessage = enabled
                ? "We saved your Friday Weekly Digest preferences (" + PortalMessagingModels.deliveryChannelLabel(channel)
                        + " · " + PortalMessagingModels.languageLabel(language) + ")."
                : "We paused your Friday Weekly Digest deliveries. You can turn them back on anytime.";
        return redirectToDigestPrefs(studentId, "notice", noticeMessage);
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private PortalHomeView safeResolvePortalHome(DataSource ds, long actorUserId) {
        try {
            return portalService.resolvePortalHome(ds, actorUserId);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private PortalChromeModel buildPortalChrome(
            DataSource ds,
            long actorUserId,
            PortalHomeView portalHome,
            Long activeStudentId,
            String activeTab,
            int unreadCount) {
        PortalChromeModel base = portalHome != null
                ? portalChromeLoader.fromHome(portalHome, activeStudentId, activeTab, true, true, true, true, 0)
                : portalChromeLoader.load(ds, actorUserId, activeStudentId, activeTab, true, true, true, true, 0);
        return base.withMessages(!base.studentViewer(), unreadCount);
    }

    private int countGuardianUnread(DataSource ds, long guardianUserId, long guardianId) {
        try {
            int total = 0;
            for (MessageThreadSummary item : messagingService.listGuardianThreads(ds, guardianUserId)) {
                if (item.unreadCount() > 0
                        && accessService.checkGuardianPrivacy(ds, item.studentId(), guardianId).allowed()) {
                    total += item.unreadCount();
                }
            }
            return total;
        } catch (RuntimeException ignored) {
            return 0;
        }
    }

    private FamilyDigestPreference loadHouseholdPreference(
            DataSource ds, long guardianUserId, GuardianProfile guardian) {
        try {
            for (FamilyDigestPreference pref : preferenceService.listPreferencesForGuardian(ds, guardianUserId)) {
                if (pref.studentId() == null) {
                    return pref;
                }
            }
        } catch (RuntimeException ignored) {
            // Fall through to synthesized default.
        }
        return synthesizedDefault(guardian);
    }

    private static FamilyDigestPreference synthesizedDefault(GuardianProfile guardian) {
        MessagingLanguage fallbackLang = guardian.preferredLanguage() != null
                ? guardian.preferredLanguage()
                : MessagingLanguage.EN;
        return new FamilyDigestPreference(
                null,
                guardian.guardianId(),
                null,
                true,
                DigestDeliveryChannel.EMAIL,
                fallbackLang,
                true,
                true,
                true,
                null,
                null);
    }

    private static ModelAndView redirectToThread(
            long threadId, String view, String paramName, String message) {
        String safe = sanitizeMessage(message);
        StringBuilder url = new StringBuilder("/portal/messages/").append(threadId).append('?');
        String normalizedView = PortalMessagingModels.normalizeViewMode(view);
        if (!"both".equals(normalizedView)) {
            url.append("view=").append(normalizedView).append('&');
        }
        url.append(paramName)
                .append('=')
                .append(URLEncoder.encode(safe == null ? "Updated." : safe, StandardCharsets.UTF_8));
        RedirectView redirect = new RedirectView(url.toString(), true, false, false);
        redirect.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(redirect);
    }

    private static ModelAndView redirectToDigestPrefs(Long studentId, String paramName, String message) {
        String safe = sanitizeMessage(message);
        StringBuilder url = new StringBuilder("/portal/digest-preferences?");
        if (studentId != null && studentId.longValue() > 0) {
            url.append("studentId=").append(studentId).append('&');
        }
        url.append(paramName)
                .append('=')
                .append(URLEncoder.encode(safe == null ? "Updated." : safe, StandardCharsets.UTF_8));
        RedirectView redirect = new RedirectView(url.toString(), true, false, false);
        redirect.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(redirect);
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static long requireActor(HttpServletRequest request) {
        var user = TemplateSecurity.currentUser();
        if (user != null && user.userId() > 0) {
            return user.userId();
        }
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private static String sanitizeMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() > 260 ? trimmed.substring(0, 260) : trimmed;
    }
}
