package org.hydrogen.web.comms;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.comms.CommsGroupService;
import org.hydrogen.domain.comms.CommsModels.CommsGroupDetail;
import org.hydrogen.domain.comms.CommsModels.CommsGroupView;
import org.hydrogen.domain.comms.CommsModels.CommsPostDetail;
import org.hydrogen.domain.comms.CommsModels.CommsPostSummary;
import org.hydrogen.domain.comms.CommsModels.ComposerOption;
import org.hydrogen.domain.comms.CommsModels.CreateGroupCommand;
import org.hydrogen.domain.comms.CommsModels.NudgeResult;
import org.hydrogen.domain.comms.CommsModels.PostItemDraft;
import org.hydrogen.domain.comms.CommsModels.PublishPostCommand;
import org.hydrogen.domain.comms.CommsModels.PublishPostResult;
import org.hydrogen.domain.comms.CommsModels.ReachabilitySummary;
import org.hydrogen.domain.comms.CommsModels.SmartDigestBatchResult;
import org.hydrogen.domain.comms.CommsPostService;
import org.hydrogen.domain.comms.CommsReachabilityService;
import org.hydrogen.domain.comms.CommsSmartDigestService;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.outreach.OutreachAccessDeniedException;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

/**
 * Staff web controller for the Unified Communications Hub ({@code /comms/**}, {@code V104}):
 * School/Class/Group feed, unified post composer (announcements, urgent alerts with optional
 * Hallway TV takeover, RSVP events, volunteer/supply sign-ups, polls, and form notices),
 * engagement tracking with 1-click non-responder nudging, 6:00 PM Smart Digest batch dispatch,
 * custom group rosters, and Contact Hygiene Reachability Radar.
 */
@Controller
@ConditionalOnDataWorkspaceRole
@AuditsStudentAccess(action = "communications_hub")
@RequestMapping("/comms")
public class CommsHubController {

    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final DateTimeFormatter DISPLAY_TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy · h:mm a z", Locale.US);
    private static final DateTimeFormatter SHORT_TS_FMT =
            DateTimeFormatter.ofPattern("MMM d · h:mm a", Locale.US);

    private final TenantPoolManager pools;
    private final CommsPostService postService;
    private final CommsGroupService groupService;
    private final CommsSmartDigestService smartDigestService;
    private final CommsReachabilityService reachabilityService;
    private final SchoolDirectory schools;

    public CommsHubController(
            TenantPoolManager pools,
            CommsPostService postService,
            CommsGroupService groupService,
            CommsSmartDigestService smartDigestService,
            CommsReachabilityService reachabilityService,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.postService = Objects.requireNonNull(postService, "postService");
        this.groupService = Objects.requireNonNull(groupService, "groupService");
        this.smartDigestService = Objects.requireNonNull(smartDigestService, "smartDigestService");
        this.reachabilityService = Objects.requireNonNull(reachabilityService, "reachabilityService");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    // ---- 1. Communications Hub Feed --------------------------------------------------------------------

    @GetMapping
    @AuditsStudentAccess(action = "viewed_comms_hub")
    public String index(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "groupId", required = false) Long groupId,
            @RequestParam(name = "kind", required = false) String kind,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "notified", required = false) Integer notified,
            @RequestParam(name = "bundled", required = false) Integer bundled,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        Long cleanSchoolId = normalizeOptionalId(schoolId);
        Long cleanGroupId = normalizeOptionalId(groupId);
        String cleanKind = cleanOptional(kind);

        try {
            List<CommsPostSummary> posts = postService.listFeed(ds, actor, cleanSchoolId, cleanGroupId, cleanKind);
            List<CommsGroupView> groups = groupService.listGroups(ds, actor, cleanSchoolId);
            List<SchoolOption> schoolList = schools.active(ds);
            int pendingDigestCount = smartDigestService.countPendingDigestRecipients(ds);
            boolean canManageGroups = postService.canManageGroups(ds, actor);
            boolean canUseUrgentOverride = postService.canUseUrgentOverride(ds, actor);

            List<CommsPostSummary> pinnedPosts = posts.stream()
                    .filter(p -> p.pinned() || "urgent".equals(p.postKind()))
                    .toList();
            List<CommsPostSummary> feedPosts = posts.stream()
                    .filter(p -> !p.pinned() && !"urgent".equals(p.postKind()))
                    .toList();

            model.addAttribute("districtName", tenant.displayName());
            model.addAttribute("schoolName", resolveSchoolLabel(schoolList, cleanSchoolId));
            model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            model.addAttribute("currentPath", requestPath(request));
            model.addAttribute("posts", posts);
            model.addAttribute("pinnedPosts", pinnedPosts);
            model.addAttribute("feedPosts", feedPosts);
            model.addAttribute("groups", groups);
            model.addAttribute("schools", schoolList);
            model.addAttribute("selectedSchoolId", cleanSchoolId);
            model.addAttribute("selectedGroupId", cleanGroupId);
            model.addAttribute("selectedKind", cleanKind == null ? "" : cleanKind);
            model.addAttribute("pendingDigestCount", pendingDigestCount);
            model.addAttribute("canManageGroups", canManageGroups);
            model.addAttribute("canUseUrgentOverride", canUseUrgentOverride);
            model.addAttribute("noticeText", resolveFeedNotice(notice, notified, bundled));
            model.addAttribute("error", cleanOptional(error));
            return "comms/index";
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    // ---- 2. Unified Post Composer ----------------------------------------------------------------------

    @GetMapping("/new")
    @AuditsStudentAccess(action = "viewed_comms_composer")
    public String compose(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "groupId", required = false) Long groupId,
            @RequestParam(name = "kind", required = false) String kind,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        Long cleanSchoolId = normalizeOptionalId(schoolId);
        Long cleanGroupId = normalizeOptionalId(groupId);
        String defaultKind = cleanOptional(kind);
        if (defaultKind == null) {
            defaultKind = "announcement";
        }

        try {
            List<SchoolOption> schoolList = schools.active(ds);
            List<CommsGroupView> groups = groupService.listGroups(ds, actor, null);
            List<ComposerOption> sections = postService.listSectionOptions(ds, actor);
            List<ComposerOption> formTemplates = postService.listFormTemplateOptions(ds);
            boolean canUseUrgentOverride = postService.canUseUrgentOverride(ds, actor);

            String defaultAudience = cleanGroupId != null ? "group" : "school";

            model.addAttribute("districtName", tenant.displayName());
            model.addAttribute("schoolName", resolveSchoolLabel(schoolList, cleanSchoolId));
            model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            model.addAttribute("currentPath", "/comms/new");
            model.addAttribute("schools", schoolList);
            model.addAttribute("groups", groups);
            model.addAttribute("sections", sections);
            model.addAttribute("formTemplates", formTemplates);
            model.addAttribute("canUseUrgentOverride", canUseUrgentOverride);
            model.addAttribute("selectedSchoolId", cleanSchoolId);
            model.addAttribute("selectedGroupId", cleanGroupId);
            model.addAttribute("defaultPostKind", defaultKind);
            model.addAttribute("defaultAudienceKind", defaultAudience);
            model.addAttribute("error", cleanOptional(error));
            return "comms/compose";
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @PostMapping
    @AuditsStudentAccess(action = "published_comms_post")
    public ResponseEntity<Void> publishPost(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "postKind", defaultValue = "announcement") String postKind,
            @RequestParam(name = "title", defaultValue = "") String title,
            @RequestParam(name = "bodyText", defaultValue = "") String bodyText,
            @RequestParam(name = "audienceKind", defaultValue = "school") String audienceKind,
            @RequestParam(name = "audienceGrade", required = false) String audienceGrade,
            @RequestParam(name = "sectionId", required = false) Long sectionId,
            @RequestParam(name = "groupId", required = false) Long groupId,
            @RequestParam(name = "deliveryMode", defaultValue = "smart_digest") String deliveryMode,
            @RequestParam(name = "channels", required = false) List<String> channelsParam,
            @RequestParam(name = "pinned", defaultValue = "false") boolean pinned,
            @RequestParam(name = "triggerTvTakeover", defaultValue = "false") boolean triggerTvTakeover,
            @RequestParam(name = "formTemplateId", required = false) Long formTemplateId,
            @RequestParam(name = "eventStartsAt", required = false) String eventStartsAtRaw,
            @RequestParam(name = "eventLocation", required = false) String eventLocation,
            @RequestParam(name = "responseDueAt", required = false) String responseDueAtRaw,
            @RequestParam(name = "itemLabel", required = false) String[] itemLabels,
            @RequestParam(name = "itemDetail", required = false) String[] itemDetails,
            @RequestParam(name = "itemQty", required = false) String[] itemQtys,
            @RequestParam(name = "itemKind", required = false) String[] itemKinds,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        try {
            Set<String> channels = parseChannels(channelsParam);
            Instant eventStartsAt = parseOptionalDateTime(eventStartsAtRaw, "Event start time");
            Instant responseDueAt = parseOptionalDateTime(responseDueAtRaw, "Response due time");
            List<PostItemDraft> items = parseItems(postKind, itemLabels, itemDetails, itemQtys, itemKinds);

            PublishPostCommand cmd = new PublishPostCommand(
                    normalizeOptionalId(schoolId),
                    postKind,
                    title,
                    bodyText,
                    audienceKind,
                    cleanOptional(audienceGrade),
                    normalizeOptionalId(sectionId),
                    normalizeOptionalId(groupId),
                    deliveryMode,
                    channels,
                    pinned,
                    triggerTvTakeover,
                    normalizeOptionalId(formTemplateId),
                    eventStartsAt,
                    cleanOptional(eventLocation),
                    responseDueAt,
                    items);

            PublishPostResult result = postService.publishPost(ds, actor, cmd);
            return seeOther(response, "/comms/" + result.postId() + "?notice=published");
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (IllegalArgumentException invalid) {
            return seeOther(response, "/comms/new?error=" + encodeParam(invalid.getMessage()));
        }
    }

    // ---- 3. Post Detail, Engagement Tracking, Nudge, Pin & Archive -------------------------------------

    @GetMapping("/{postId:\\d+}")
    @AuditsStudentAccess(action = "viewed_comms_post_detail")
    public String detail(
            @PathVariable("postId") long postId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "nudgedCount", required = false) Integer nudgedCount,
            @RequestParam(name = "skippedCooldown", required = false) Integer skippedCooldown,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        try {
            CommsPostDetail postDetail = postService.getPostDetail(ds, actor, postId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Post not found."));

            CommsPostSummary summary = postDetail.summary();
            int nonResponderCount = summary.requiresAction()
                    ? summary.nonResponderCount()
                    : Math.max(0, summary.recipientCount() - summary.readCount());

            model.addAttribute("districtName", tenant.displayName());
            model.addAttribute("schoolName", summary.schoolName() != null ? summary.schoolName() : "All Schools");
            model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            model.addAttribute("currentPath", "/comms/" + postId);
            model.addAttribute("detail", postDetail);
            model.addAttribute("summary", summary);
            model.addAttribute("nonResponderCount", nonResponderCount);
            model.addAttribute("noticeText", resolveDetailNotice(notice, nudgedCount, skippedCooldown));
            model.addAttribute("error", cleanOptional(error));
            return "comms/detail";
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @PostMapping("/{postId:\\d+}/nudge")
    @AuditsStudentAccess(action = "nudged_comms_post_non_responders")
    public ResponseEntity<Void> nudge(
            @PathVariable("postId") long postId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(requireTenant());
        long actor = requireActor(request);

        try {
            NudgeResult res = postService.nudgeNonResponders(ds, actor, postId);
            return seeOther(
                    response,
                    "/comms/" + postId
                            + "?notice=nudged&nudgedCount=" + res.nudgedCount()
                            + "&skippedCooldown=" + res.skippedCooldownCount());
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (IllegalArgumentException invalid) {
            return seeOther(response, "/comms/" + postId + "?error=" + encodeParam(invalid.getMessage()));
        }
    }

    @PostMapping("/{postId:\\d+}/pin")
    @AuditsStudentAccess(action = "toggled_comms_post_pin")
    public ResponseEntity<Void> togglePin(
            @PathVariable("postId") long postId,
            @RequestParam(name = "pinned", required = false) Boolean pinned,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(requireTenant());
        long actor = requireActor(request);

        try {
            boolean nextPinned;
            if (pinned != null) {
                nextPinned = pinned;
            } else {
                CommsPostDetail current = postService.getPostDetail(ds, actor, postId)
                        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Post not found."));
                nextPinned = !current.summary().pinned();
            }
            postService.togglePin(ds, actor, postId, nextPinned);
            return seeOther(response, "/comms/" + postId + "?notice=" + (nextPinned ? "pinned" : "unpinned"));
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (IllegalArgumentException invalid) {
            return seeOther(response, "/comms/" + postId + "?error=" + encodeParam(invalid.getMessage()));
        }
    }

    @PostMapping("/{postId:\\d+}/archive")
    @AuditsStudentAccess(action = "archived_comms_post")
    public ResponseEntity<Void> archivePost(
            @PathVariable("postId") long postId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(requireTenant());
        long actor = requireActor(request);

        try {
            postService.archivePost(ds, actor, postId);
            return seeOther(response, "/comms?notice=archived");
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (IllegalArgumentException invalid) {
            return seeOther(response, "/comms/" + postId + "?error=" + encodeParam(invalid.getMessage()));
        }
    }

    // ---- 4. Daily 6:00 PM Smart Digest Batch Trigger ---------------------------------------------------

    @PostMapping("/digest/run-now")
    @AuditsStudentAccess(action = "ran_comms_smart_digest")
    public ResponseEntity<Void> runSmartDigestNow(
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(requireTenant());
        long actor = requireActor(request);

        try {
            if (!postService.canManageHub(ds, actor) && !postService.canUseUrgentOverride(ds, actor)) {
                throw new OutreachAccessDeniedException("Not authorized to run the Smart Digest batch.");
            }
            SmartDigestBatchResult result = smartDigestService.runDailyDigestBatch(ds, null);
            return seeOther(
                    response,
                    "/comms?notice=digest_ran&notified=" + result.guardiansNotified()
                            + "&bundled=" + result.postsBundled());
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    // ---- 5. Custom Groups & Rosters --------------------------------------------------------------------

    @GetMapping("/groups")
    @AuditsStudentAccess(action = "viewed_comms_groups")
    public String listGroups(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        Long cleanSchoolId = normalizeOptionalId(schoolId);

        try {
            List<CommsGroupView> groups = groupService.listGroups(ds, actor, cleanSchoolId);
            List<SchoolOption> schoolList = schools.active(ds);
            boolean canManageGroups = postService.canManageGroups(ds, actor);

            model.addAttribute("districtName", tenant.displayName());
            model.addAttribute("schoolName", resolveSchoolLabel(schoolList, cleanSchoolId));
            model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            model.addAttribute("currentPath", requestPath(request));
            model.addAttribute("groups", groups);
            model.addAttribute("schools", schoolList);
            model.addAttribute("selectedSchoolId", cleanSchoolId);
            model.addAttribute("canManageGroups", canManageGroups);
            model.addAttribute("noticeText", resolveGroupNotice(notice, null));
            model.addAttribute("error", cleanOptional(error));
            return "comms/groups";
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @PostMapping("/groups")
    @AuditsStudentAccess(action = "created_comms_group")
    public ResponseEntity<Void> createGroup(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "name", defaultValue = "") String name,
            @RequestParam(name = "groupType", defaultValue = "custom") String groupType,
            @RequestParam(name = "description", required = false) String description,
            @RequestParam(name = "allowFamilyReplies", defaultValue = "false") boolean allowFamilyReplies,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(requireTenant());
        long actor = requireActor(request);

        try {
            CommsGroupView created = groupService.createGroup(
                    ds,
                    actor,
                    new CreateGroupCommand(
                            normalizeOptionalId(schoolId),
                            name,
                            groupType,
                            cleanOptional(description),
                            allowFamilyReplies));
            return seeOther(response, "/comms/groups/" + created.id() + "?notice=group_created");
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (IllegalArgumentException invalid) {
            return seeOther(response, "/comms/groups?error=" + encodeParam(invalid.getMessage()));
        }
    }

    @GetMapping("/groups/{groupId:\\d+}")
    @AuditsStudentAccess(action = "viewed_comms_group_detail")
    public String groupDetail(
            @PathVariable("groupId") long groupId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "addedCount", required = false) Integer addedCount,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        try {
            CommsGroupDetail detail = groupService.getGroupDetail(ds, actor, groupId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Group not found."));
            List<SchoolOption> schoolList = schools.active(ds);
            boolean canEditGroup = postService.canManageGroups(ds, actor)
                    || groupService.isGroupModerator(ds, groupId, actor);

            model.addAttribute("districtName", tenant.displayName());
            model.addAttribute("schoolName", detail.group().schoolName() != null ? detail.group().schoolName() : "District-wide");
            model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            model.addAttribute("currentPath", "/comms/groups/" + groupId);
            model.addAttribute("detail", detail);
            model.addAttribute("group", detail.group());
            model.addAttribute("members", detail.members());
            model.addAttribute("schools", schoolList);
            model.addAttribute("canEditGroup", canEditGroup);
            model.addAttribute("noticeText", resolveGroupNotice(notice, addedCount));
            model.addAttribute("error", cleanOptional(error));
            return "comms/group_detail";
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @PostMapping("/groups/{groupId:\\d+}/members/grade")
    @AuditsStudentAccess(action = "added_comms_group_members_by_grade")
    public ResponseEntity<Void> addMembersByGrade(
            @PathVariable("groupId") long groupId,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "gradeLevel", defaultValue = "") String gradeLevel,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(requireTenant());
        long actor = requireActor(request);

        try {
            int added = groupService.addStudentsByGrade(ds, actor, groupId, normalizeOptionalId(schoolId), gradeLevel);
            return seeOther(
                    response,
                    "/comms/groups/" + groupId + "?notice=members_added&addedCount=" + added);
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (IllegalArgumentException invalid) {
            return seeOther(response, "/comms/groups/" + groupId + "?error=" + encodeParam(invalid.getMessage()));
        }
    }

    @PostMapping("/groups/{groupId:\\d+}/members/{membershipId:\\d+}/remove")
    @AuditsStudentAccess(action = "removed_comms_group_member")
    public ResponseEntity<Void> removeMember(
            @PathVariable("groupId") long groupId,
            @PathVariable("membershipId") long membershipId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(requireTenant());
        long actor = requireActor(request);

        try {
            groupService.removeMember(ds, actor, groupId, membershipId);
            return seeOther(response, "/comms/groups/" + groupId + "?notice=member_removed");
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (IllegalArgumentException invalid) {
            return seeOther(response, "/comms/groups/" + groupId + "?error=" + encodeParam(invalid.getMessage()));
        }
    }

    @PostMapping("/groups/{groupId:\\d+}/archive")
    @AuditsStudentAccess(action = "archived_comms_group")
    public ResponseEntity<Void> archiveGroup(
            @PathVariable("groupId") long groupId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(requireTenant());
        long actor = requireActor(request);

        try {
            groupService.archiveGroup(ds, actor, groupId);
            return seeOther(response, "/comms/groups?notice=group_archived");
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        } catch (IllegalArgumentException invalid) {
            return seeOther(response, "/comms/groups/" + groupId + "?error=" + encodeParam(invalid.getMessage()));
        }
    }

    // ---- 6. Contact Hygiene & Reachability Radar -------------------------------------------------------

    @GetMapping("/reachability")
    @AuditsStudentAccess(action = "viewed_comms_reachability")
    public String reachability(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        Long cleanSchoolId = normalizeOptionalId(schoolId);

        try {
            ReachabilitySummary summary = reachabilityService.loadReachabilitySummary(ds, actor, cleanSchoolId);
            List<SchoolOption> schoolList = schools.active(ds);

            model.addAttribute("districtName", tenant.displayName());
            model.addAttribute("schoolName", resolveSchoolLabel(schoolList, cleanSchoolId));
            model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            model.addAttribute("currentPath", requestPath(request));
            model.addAttribute("summary", summary);
            model.addAttribute("schools", schoolList);
            model.addAttribute("selectedSchoolId", cleanSchoolId);
            return "comms/reachability";
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    // ---- Template formatting helpers -------------------------------------------------------------------

    public static String formatInstant(Instant instant) {
        if (instant == null) {
            return "Not set";
        }
        return DISPLAY_TS_FMT.format(instant.atZone(DISTRICT_ZONE));
    }

    public static String formatShortInstant(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return SHORT_TS_FMT.format(instant.atZone(DISTRICT_ZONE));
    }

    public static String deliveryStatusLabel(String mode) {
        if (mode == null) {
            return "Portal";
        }
        return switch (mode.toLowerCase(Locale.ROOT)) {
            case "digest_queued" -> "Queued for 6 PM Digest";
            case "digest_sent" -> "Sent in Daily Digest";
            case "instant_sent" -> "Sent Instantly";
            case "urgent_sent" -> "Urgent Override Sent";
            case "portal_only" -> "Portal Only";
            default -> mode;
        };
    }

    public static String rsvpLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Responded";
        }
        return switch (status.toLowerCase(Locale.ROOT)) {
            case "attending" -> "Attending";
            case "maybe" -> "Maybe";
            case "not_attending" -> "Unable to attend";
            default -> status;
        };
    }

    // ---- Internal helpers ------------------------------------------------------------------------------

    private static TenantDescriptor requireTenant() {
        return TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "No active district context."));
    }

    private static long requireActor(HttpServletRequest request) {
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id
                && id.longValue() > 0) {
            return id.longValue();
        }
        var auth = TemplateSecurity.currentUser();
        if (auth != null && auth.userId() > 0) {
            return auth.userId();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static ResponseEntity<Void> seeOther(HttpServletResponse response, String location) {
        noStore(response);
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.LOCATION, location)
                .build();
    }

    private static Long normalizeOptionalId(Long id) {
        return (id != null && id > 0) ? id : null;
    }

    private static String cleanOptional(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim();
    }

    private static String encodeParam(String raw) {
        return URLEncoder.encode(raw == null ? "Invalid request." : raw, StandardCharsets.UTF_8);
    }

    private static String requestPath(HttpServletRequest request) {
        String q = request.getQueryString();
        return (q == null || q.isEmpty()) ? request.getRequestURI() : request.getRequestURI() + "?" + q;
    }

    private static String resolveSchoolLabel(List<SchoolOption> schoolList, Long selectedSchoolId) {
        if (selectedSchoolId == null) {
            return "All Schools";
        }
        return schoolList.stream()
                .filter(s -> s.id() == selectedSchoolId)
                .map(SchoolOption::name)
                .findFirst()
                .orElse("Selected School");
    }

    private static Set<String> parseChannels(List<String> rawChannels) {
        Set<String> channels = new LinkedHashSet<>();
        if (rawChannels != null) {
            for (String entry : rawChannels) {
                if (entry == null || entry.isBlank()) {
                    continue;
                }
                for (String token : entry.split(",")) {
                    String clean = token.trim().toLowerCase(Locale.ROOT);
                    if (!clean.isEmpty()) {
                        channels.add(clean);
                    }
                }
            }
        }
        return channels;
    }

    private static Instant parseOptionalDateTime(String raw, String fieldLabel) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            return Instant.parse(trimmed);
        } catch (DateTimeParseException ignored) {
            // Fall through to local datetime parser used by HTML datetime-local inputs.
        }
        try {
            return LocalDateTime.parse(trimmed).atZone(DISTRICT_ZONE).toInstant();
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException(fieldLabel + " must be a valid date and time.");
        }
    }

    private static List<PostItemDraft> parseItems(
            String postKind,
            String[] labels,
            String[] details,
            String[] qtys,
            String[] kinds) {
        if (labels == null || labels.length == 0) {
            return List.of();
        }
        String cleanPostKind = postKind == null ? "" : postKind.trim().toLowerCase(Locale.ROOT);
        if (!"signup".equals(cleanPostKind) && !"poll".equals(cleanPostKind)) {
            return List.of();
        }
        List<PostItemDraft> out = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            String label = labels[i] == null ? "" : labels[i].trim();
            if (label.isEmpty()) {
                continue;
            }
            String detail = (details != null && i < details.length && details[i] != null && !details[i].isBlank())
                    ? details[i].trim()
                    : null;
            String itemKind;
            if ("poll".equals(cleanPostKind)) {
                itemKind = "poll_option";
            } else {
                String rawKind = (kinds != null && i < kinds.length && kinds[i] != null)
                        ? kinds[i].trim().toLowerCase(Locale.ROOT)
                        : "volunteer_slot";
                itemKind = "supply_item".equals(rawKind) ? "supply_item" : "volunteer_slot";
            }
            int qty = 1;
            if (!"poll_option".equals(itemKind) && qtys != null && i < qtys.length && qtys[i] != null && !qtys[i].isBlank()) {
                try {
                    qty = Math.max(1, Math.min(500, Integer.parseInt(qtys[i].trim())));
                } catch (NumberFormatException ignored) {
                    qty = 1;
                }
            }
            out.add(new PostItemDraft(itemKind, label, detail, qty));
        }
        return List.copyOf(out);
    }

    private static String resolveFeedNotice(String code, Integer notified, Integer bundled) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code) {
            case "archived" -> "Post archived and removed from the active feed.";
            case "digest_ran" -> {
                int g = notified == null ? 0 : notified;
                int p = bundled == null ? 0 : bundled;
                yield g == 0
                        ? "Smart Digest batch ran: no new pending recipients needed delivery."
                        : "Smart Digest batch sent to " + g + " guardian" + (g == 1 ? "" : "s")
                                + " (" + p + " bundled post" + (p == 1 ? "" : "s") + ").";
            }
            default -> null;
        };
    }

    private static String resolveDetailNotice(String code, Integer nudgedCount, Integer skippedCooldown) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code) {
            case "published" -> "Post published and queued for eligible family recipients.";
            case "pinned" -> "Post pinned to the top of the Communications Hub feed.";
            case "unpinned" -> "Post unpinned from the top of the feed.";
            case "nudged" -> {
                int nudged = nudgedCount == null ? 0 : nudgedCount;
                int skipped = skippedCooldown == null ? 0 : skippedCooldown;
                if (nudged == 0 && skipped > 0) {
                    yield "No new reminders sent: " + skipped + " recipient"
                            + (skipped == 1 ? " is" : "s are") + " within the 12-hour reminder cooldown.";
                }
                if (nudged == 0) {
                    yield "Everyone on this post has already read or responded.";
                }
                yield "Reminder queued for " + nudged + " non-responder" + (nudged == 1 ? "" : "s")
                        + (skipped > 0 ? " (" + skipped + " skipped due to 12-hour cooldown)." : ".");
            }
            default -> null;
        };
    }

    private static String resolveGroupNotice(String code, Integer addedCount) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return switch (code) {
            case "group_created" -> "Communication group created. You have been added as a moderator.";
            case "group_archived" -> "Communication group archived.";
            case "member_removed" -> "Member removed from this group.";
            case "members_added" -> {
                int count = addedCount == null ? 0 : addedCount;
                yield count == 0
                        ? "No active students matched that school and grade level."
                        : "Synced " + count + " active student" + (count == 1 ? "" : "s") + " into this group.";
            }
            default -> null;
        };
    }
}
