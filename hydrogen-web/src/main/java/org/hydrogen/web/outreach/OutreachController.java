package org.hydrogen.web.outreach;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.outreach.AttendanceCalloutRequest;
import org.hydrogen.domain.outreach.AttendanceCalloutRun;
import org.hydrogen.domain.outreach.AttendanceCalloutService;
import org.hydrogen.domain.outreach.BroadcastComposeRequest;
import org.hydrogen.domain.outreach.BroadcastPreview;
import org.hydrogen.domain.outreach.ContactOptOutEntry;
import org.hydrogen.domain.outreach.ContactOptOutService;
import org.hydrogen.domain.outreach.OutreachAccessDeniedException;
import org.hydrogen.domain.outreach.OutreachAccessService;
import org.hydrogen.domain.outreach.OutreachAccessService.SchoolScope;
import org.hydrogen.domain.outreach.OutreachBroadcast;
import org.hydrogen.domain.outreach.OutreachBroadcastService;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachDelivery;
import org.hydrogen.domain.outreach.OutreachPriority;
import org.hydrogen.domain.outreach.OutreachSectionOption;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.students.FormState;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

/**
 * Web routes for the Family Outreach Broadcast Console ({@code /outreach}, {@code /outreach/new},
 * {@code /outreach/{id}}), unexcused Attendance Callouts ({@code POST /outreach/attendance-callouts}),
 * and the TCPA / manual Opt-Out compliance ledger ({@code POST /outreach/opt-outs}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "outreach")
public class OutreachController {

    private final OutreachWeb web;
    private final OutreachAccessService accessService;
    private final OutreachBroadcastService broadcastService;
    private final AttendanceCalloutService calloutService;
    private final ContactOptOutService optOutService;
    private final SchoolDirectory schools;

    public OutreachController(
            OutreachWeb web,
            OutreachAccessService accessService,
            OutreachBroadcastService broadcastService,
            AttendanceCalloutService calloutService,
            ContactOptOutService optOutService,
            SchoolDirectory schools) {
        this.web = web;
        this.accessService = accessService;
        this.broadcastService = broadcastService;
        this.calloutService = calloutService;
        this.optOutService = optOutService;
        this.schools = schools;
    }

    @GetMapping("/outreach")
    @AuditsStudentAccess(action = "viewed_outreach_console")
    public ModelAndView index(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "notice", required = false) String notice,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = OutreachWeb.actor(request);
        try {
            SchoolScope scope = accessService.requireUseScope(web.ds(), actor);
            if (schoolId != null && !scope.allowsSchool(schoolId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
            return web.page("outreach/index",
                    indexModel(request, actor, scope, schoolId, notice, FormState.empty()));
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @GetMapping("/outreach/new")
    @AuditsStudentAccess(action = "viewed_outreach_composer")
    public ModelAndView newBroadcast(
            @RequestParam Map<String, String> queryParams,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = OutreachWeb.actor(request);
        try {
            SchoolScope scope = accessService.requireUseScope(web.ds(), actor);
            List<Problem> parseProblems = new ArrayList<>();
            BroadcastPreview preview = null;
            FormState formState = queryParams.isEmpty() ? FormState.empty() : FormState.filled(queryParams);

            if ("1".equals(OutreachWeb.field(queryParams, "preview"))) {
                BroadcastComposeRequest previewReq = parseComposeRequest(request, queryParams, scope, parseProblems);
                if (parseProblems.isEmpty()) {
                    preview = broadcastService.preview(web.ds(), actor, previewReq);
                } else {
                    formState = FormState.of(queryParams, parseProblems);
                }
            }
            return web.page("outreach/new", composerModel(request, actor, scope, formState, preview));
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @PostMapping("/outreach")
    @AuditsStudentAccess(action = "launched_outreach_broadcast")
    public ModelAndView createBroadcast(
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = OutreachWeb.actor(request);
        try {
            SchoolScope scope = accessService.requireUseScope(web.ds(), actor);
            List<Problem> problems = new ArrayList<>();
            BroadcastComposeRequest composeReq = parseComposeRequest(request, form, scope, problems);

            // Verify school scope before validation refusal so cross-school attempts always fail with 403.
            accessService.requireTargetSchoolAccess(web.ds(), actor, composeReq.schoolId());

            if ("preview".equalsIgnoreCase(OutreachWeb.field(form, "intent"))) {
                if (!problems.isEmpty()) {
                    return web.refused("outreach/new",
                            composerModel(request, actor, scope, FormState.of(form, problems), null));
                }
                BroadcastPreview preview = broadcastService.preview(web.ds(), actor, composeReq);
                Map<String, String> preserved = withSelectedChannels(form, composeReq.channels());
                return web.page("outreach/new",
                        composerModel(request, actor, scope, FormState.filled(preserved), preview));
            }

            if (!problems.isEmpty()) {
                Map<String, String> preserved = withSelectedChannels(form, composeReq.channels());
                return web.refused("outreach/new",
                        composerModel(request, actor, scope, FormState.of(preserved, problems), null));
            }

            ServiceResult<OutreachBroadcast> created = broadcastService.createAndEnqueue(web.ds(), actor, composeReq);
            if (created.ok()) {
                return web.redirect("/outreach/" + created.value().id() + "?notice=broadcast_launched");
            }
            Map<String, String> preserved = withSelectedChannels(form, composeReq.channels());
            return web.refused("outreach/new",
                    composerModel(request, actor, scope, FormState.of(preserved, created.problems()), null));
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @GetMapping("/outreach/{id}")
    @AuditsStudentAccess(action = "viewed_outreach_broadcast")
    public ModelAndView showBroadcast(
            @PathVariable("id") long id,
            @RequestParam(name = "notice", required = false) String notice,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = OutreachWeb.actor(request);
        try {
            SchoolScope scope = accessService.requireUseScope(web.ds(), actor);
            OutreachBroadcast broadcast = broadcastService.findBroadcast(web.ds(), actor, id)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
            List<OutreachDelivery> deliveries = broadcastService.listDeliveries(web.ds(), actor, id);

            Map<String, Object> model = OutreachWeb.model();
            model.put("districtName", web.tenant().displayName());
            model.put("schoolName", broadcast.schoolName());
            model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            model.put("currentPath", "/outreach/" + id);
            model.put("broadcast", broadcast);
            model.put("deliveries", deliveries);
            model.put("web", web);
            model.put("canCompose", !scope.isNone());
            model.put("notice", OutreachWeb.noticeText(notice));
            return web.page("outreach/show", model);
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @PostMapping("/outreach/attendance-callouts")
    @AuditsStudentAccess(action = "triggered_attendance_callout")
    public ModelAndView triggerAttendanceCallout(
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = OutreachWeb.actor(request);
        try {
            SchoolScope scope = accessService.requireUseScope(web.ds(), actor);
            List<Problem> problems = new ArrayList<>();
            Long schoolId = OutreachWeb.longOrNull(form, "schoolId", problems, "school");
            if (schoolId == null) {
                problems.add(Problem.of("schoolId", "Choose a school for the attendance callout run."));
            } else {
                // Enforce cross-school 403 immediately.
                accessService.requireTargetSchoolAccess(web.ds(), actor, schoolId);
            }

            LocalDate targetDate = web.settings().today();
            String rawDate = OutreachWeb.field(form, "attendanceDate");
            if (!rawDate.isEmpty()) {
                try {
                    targetDate = LocalDate.parse(rawDate);
                } catch (DateTimeParseException ex) {
                    problems.add(Problem.of("attendanceDate", "Use a date formatted as YYYY-MM-DD."));
                }
            }

            List<OutreachChannel> channels = OutreachWeb.parseChannels(
                    request, form, List.of(OutreachChannel.VOICE, OutreachChannel.SMS), problems);
            String customBody = OutreachWeb.fieldOrNull(form, "customBodyText");

            if (!problems.isEmpty()) {
                return web.refused("outreach/index",
                        indexModel(request, actor, scope, null, null, FormState.of(form, problems)));
            }

            ServiceResult<AttendanceCalloutRun> result = calloutService.triggerCallout(
                    web.ds(),
                    actor,
                    new AttendanceCalloutRequest(schoolId, targetDate, channels, null, customBody));
            if (result.ok()) {
                return web.redirect("/outreach/" + result.value().broadcastId() + "?notice=callout_launched");
            }
            return web.refused("outreach/index",
                    indexModel(request, actor, scope, schoolId, null, FormState.of(form, result.problems())));
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @PostMapping("/outreach/opt-outs")
    @AuditsStudentAccess(action = "updated_outreach_opt_out")
    public ModelAndView updateOptOut(
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = OutreachWeb.actor(request);
        try {
            SchoolScope scope = accessService.requireUseScope(web.ds(), actor);
            List<Problem> problems = new ArrayList<>();

            String rawChannel = OutreachWeb.field(form, "channel");
            OutreachChannel channel = null;
            if (rawChannel.isEmpty()) {
                problems.add(Problem.of("channel", "Select a channel."));
            } else {
                try {
                    channel = OutreachChannel.fromString(rawChannel);
                } catch (IllegalArgumentException ex) {
                    problems.add(Problem.of("channel", "Select SMS, Voice, or Email."));
                }
            }

            String destination = OutreachWeb.field(form, "destination");
            if (destination.isEmpty()) {
                problems.add(Problem.of("destination", "Enter a phone number or email address."));
            }

            String action = OutreachWeb.field(form, "action");
            if (action.isEmpty()) {
                action = OutreachWeb.field(form, "mode");
            }
            boolean revoking = "revoke".equalsIgnoreCase(action)
                    || "opt_in".equalsIgnoreCase(action)
                    || "start".equalsIgnoreCase(action);
            String keyword = OutreachWeb.fieldOrNull(form, "keyword");

            if (revoking) {
                // A bare outreach.use clerk can record an opt-out but never lift one. The domain service
                // refuses a carrier STOP for everyone, whatever their permissions.
                accessService.requireManageScope(web.ds(), actor);
            }

            if (!problems.isEmpty()) {
                return web.refused("outreach/index",
                        indexModel(request, actor, scope, null, null, FormState.of(form, problems)));
            }

            ServiceResult<ContactOptOutEntry> result = revoking
                    ? optOutService.revokeOptOut(
                            web.ds(), actor, channel, destination, ContactOptOutService.SOURCE_STAFF_OVERRIDE, keyword)
                    : optOutService.recordOptOut(
                            web.ds(), actor, channel, destination, ContactOptOutService.SOURCE_STAFF_OVERRIDE, keyword);

            if (result.ok()) {
                return web.redirect("/outreach?notice=" + (revoking ? "opt_out_revoked" : "opt_out_saved"));
            }
            return web.refused("outreach/index",
                    indexModel(request, actor, scope, null, null, FormState.of(form, result.problems())));
        } catch (OutreachAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    private BroadcastComposeRequest parseComposeRequest(
            HttpServletRequest request,
            Map<String, String> form,
            SchoolScope scope,
            List<Problem> problems) {
        Long schoolId = OutreachWeb.longOrNull(form, "schoolId", problems, "school");
        Long sectionId = OutreachWeb.longOrNull(form, "sectionId", problems, "section");
        String gradeLevel = OutreachWeb.fieldOrNull(form, "gradeLevel");

        String rawPriority = OutreachWeb.field(form, "priority");
        if (rawPriority.isEmpty()) {
            rawPriority = OutreachWeb.field(form, "category");
        }
        OutreachPriority priority = OutreachPriority.ROUTINE;
        if (!rawPriority.isEmpty()) {
            try {
                priority = OutreachPriority.fromString(rawPriority);
            } catch (IllegalArgumentException ex) {
                problems.add(Problem.of("priority", "Select Standard or Emergency."));
            }
        }

        List<OutreachChannel> defaultChannels = "1".equals(OutreachWeb.field(form, "preview"))
                ? List.of(OutreachChannel.SMS, OutreachChannel.VOICE, OutreachChannel.EMAIL)
                : List.of();
        List<OutreachChannel> channels = OutreachWeb.parseChannels(request, form, defaultChannels, problems);
        if (priority.isEmergency() && channels.isEmpty()) {
            channels = List.of(OutreachChannel.SMS, OutreachChannel.VOICE, OutreachChannel.EMAIL);
        }

        String title = OutreachWeb.fieldOrNull(form, "title");
        String bodyText = OutreachWeb.fieldOrNull(form, "bodyText");
        if (bodyText == null) {
            bodyText = OutreachWeb.fieldOrNull(form, "body");
        }

        // If a school-scoped user has exactly one school and left schoolId blank on a GET preview, do NOT
        // auto-fill on POST: cross-school / district-wide POST without schoolId must fail scope check (403).
        if ("GET".equalsIgnoreCase(request.getMethod())
                && schoolId == null
                && !scope.allowsDistrictWide()
                && scope.schoolIds().size() == 1) {
            schoolId = scope.schoolIds().iterator().next();
        }

        return new BroadcastComposeRequest(
                schoolId, gradeLevel, sectionId, priority, channels, title, bodyText, null);
    }

    private Map<String, Object> indexModel(
            HttpServletRequest request,
            long actor,
            SchoolScope scope,
            Long selectedSchoolId,
            String notice,
            FormState form) {
        List<SchoolOption> accessibleSchools = accessibleSchools(scope);
        List<OutreachBroadcast> broadcasts = broadcastService.listBroadcasts(web.ds(), actor, selectedSchoolId, 50);
        List<AttendanceCalloutRun> calloutRuns = calloutService.listCalloutRuns(web.ds(), actor, selectedSchoolId, 25);
        List<ContactOptOutEntry> optOuts = optOutService.listOptOuts(web.ds(), scope, false, 100);

        int totalQueued = broadcasts.stream().mapToInt(OutreachBroadcast::queuedCount).sum();
        int totalSent = broadcasts.stream().mapToInt(OutreachBroadcast::sentCount).sum();
        int totalSuppressed = broadcasts.stream().mapToInt(OutreachBroadcast::totalSuppressedCount).sum();
        int totalFailed = broadcasts.stream().mapToInt(OutreachBroadcast::failedCount).sum();

        String schoolLabel = resolveSchoolHeaderLabel(scope, accessibleSchools, selectedSchoolId);

        Map<String, Object> model = OutreachWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("schoolName", schoolLabel);
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/outreach");
        model.put("accessibleSchools", accessibleSchools);
        model.put("allowsDistrictWide", scope.allowsDistrictWide());
        model.put("selectedSchoolId", selectedSchoolId);
        model.put("broadcasts", broadcasts);
        model.put("calloutRuns", calloutRuns);
        model.put("optOuts", optOuts);
        model.put("canRevokeOptOuts", !accessService.manageScope(web.ds(), actor).isNone());
        model.put("totalQueued", totalQueued);
        model.put("totalSent", totalSent);
        model.put("totalSuppressed", totalSuppressed);
        model.put("totalFailed", totalFailed);
        model.put("today", web.settings().today().toString());
        model.put("quietHoursLabel",
                web.settings().quietStart() + "–" + web.settings().quietEnd() + " (" + web.settings().zone() + ")");
        model.put("web", web);
        model.put("notice", OutreachWeb.noticeText(notice));
        model.put("form", form);
        return model;
    }

    private Map<String, Object> composerModel(
            HttpServletRequest request,
            long actor,
            SchoolScope scope,
            FormState form,
            BroadcastPreview preview) {
        List<SchoolOption> accessibleSchools = accessibleSchools(scope);
        List<String> gradeLevels = broadcastService.listAvailableGradeLevels(web.ds(), actor, null);
        List<OutreachSectionOption> sections = broadcastService.listAvailableSections(web.ds(), actor, null);

        String schoolLabel = resolveSchoolHeaderLabel(scope, accessibleSchools, null);

        Map<String, Object> model = OutreachWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("schoolName", schoolLabel);
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/outreach/new");
        model.put("accessibleSchools", accessibleSchools);
        model.put("allowsDistrictWide", scope.allowsDistrictWide());
        model.put("canSendEmergency", !accessService.manageScope(web.ds(), actor).isNone());
        model.put("gradeLevels", gradeLevels);
        model.put("sections", sections);
        model.put("quietHoursLabel",
                web.settings().quietStart() + "–" + web.settings().quietEnd() + " (" + web.settings().zone() + ")");
        model.put("preview", preview);
        model.put("form", form);
        return model;
    }

    private List<SchoolOption> accessibleSchools(SchoolScope scope) {
        List<SchoolOption> all = schools.active(web.ds());
        if (scope.allowsDistrictWide()) {
            return all;
        }
        return all.stream().filter(s -> scope.allowsSchool(s.id())).toList();
    }

    private static String resolveSchoolHeaderLabel(
            SchoolScope scope, List<SchoolOption> accessibleSchools, Long selectedSchoolId) {
        if (selectedSchoolId != null) {
            return accessibleSchools.stream()
                    .filter(s -> s.id() == selectedSchoolId.longValue())
                    .map(SchoolOption::name)
                    .findFirst()
                    .orElse("Selected school");
        }
        if (scope.allowsDistrictWide()) {
            return "All schools";
        }
        if (accessibleSchools.size() == 1) {
            return accessibleSchools.get(0).name();
        }
        return accessibleSchools.size() + " assigned schools";
    }

    private static Map<String, String> withSelectedChannels(
            Map<String, String> form, List<OutreachChannel> channels) {
        Map<String, String> copy = new LinkedHashMap<>(form);
        Set<OutreachChannel> set = channels.stream().collect(Collectors.toSet());
        for (OutreachChannel ch : OutreachChannel.values()) {
            if (set.contains(ch)) {
                copy.put("channel_" + ch.dbValue(), "1");
            }
        }
        return copy;
    }
}
