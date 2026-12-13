package org.hydrogen.web.scheduling;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.scheduling.BellPeriod;
import org.hydrogen.domain.scheduling.BellScheduleService;
import org.hydrogen.domain.scheduling.Course;
import org.hydrogen.domain.scheduling.CourseSectionService;
import org.hydrogen.domain.scheduling.EnrollStudentRequest;
import org.hydrogen.domain.scheduling.RosterVisibility;
import org.hydrogen.domain.scheduling.SchedulableStudent;
import org.hydrogen.domain.scheduling.SchedulingScopeService;
import org.hydrogen.domain.scheduling.SchedulingScopeService.SchoolScope;
import org.hydrogen.domain.scheduling.ScopedRoster;
import org.hydrogen.domain.scheduling.Section;
import org.hydrogen.domain.scheduling.SectionInput;
import org.hydrogen.domain.scheduling.StudentScheduleEntry;
import org.hydrogen.domain.scheduling.StudentScheduleService;
import org.hydrogen.domain.scheduling.TermOption;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.students.FormState;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

/**
 * Web routes for the Master Schedule matrix ({@code /scheduling}), cross-campus section creation and
 * section rosters ({@code /scheduling/sections/**}), and the conflict-aware Student Schedule tab
 * ({@code /students/{id}/schedule/**}).
 *
 * <p>Scheduling pages never link host-building staff to a visiting student's profile: roster names link to
 * the student's schedule only for viewers who may open that student in full, and the student tab itself is
 * closed to them.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "scheduling")
public class SchedulingController {

    /** Most students the enroll picker's search returns. */
    static final int STUDENT_SEARCH_LIMIT = 20;

    private record ViewableSection(Section section, RosterVisibility visibility) {}

    private final SchedulingWeb web;
    private final BellScheduleService bellSchedules;
    private final CourseSectionService courseSections;
    private final StudentScheduleService studentSchedules;
    private final SchedulingScopeService schedulingScope;
    private final SchoolDirectory schools;

    public SchedulingController(
            SchedulingWeb web,
            BellScheduleService bellSchedules,
            CourseSectionService courseSections,
            StudentScheduleService studentSchedules,
            SchedulingScopeService schedulingScope,
            SchoolDirectory schools) {
        this.web = web;
        this.bellSchedules = bellSchedules;
        this.courseSections = courseSections;
        this.studentSchedules = studentSchedules;
        this.schedulingScope = schedulingScope;
        this.schools = schools;
    }

    // ---- Master schedule (/scheduling) --------------------------------------------------------------

    @GetMapping("/scheduling")
    @AuditsStudentAccess(action = "viewed_master_schedule")
    public ModelAndView masterSchedule(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "termId", required = false) Long termId,
            @RequestParam(name = "periodCode", required = false) String periodCode,
            @RequestParam(name = "dayCode", required = false) String dayCode,
            @RequestParam(name = "notice", required = false) String notice,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SchedulingWeb.actor(request);
        SchoolScope viewScope = schedulingScope.masterViewScope(web.ds(), actor);
        if (viewScope.isNone()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        if (schoolId != null && !viewScope.allows(schoolId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return web.page("scheduling/index",
                masterModel(request, actor, viewScope, schoolId, termId, periodCode, dayCode, notice, FormState.empty()));
    }

    @PostMapping("/scheduling/sections")
    @AuditsStudentAccess(action = "created_section")
    public ModelAndView createSection(
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SchedulingWeb.actor(request);
        SchoolScope viewScope = schedulingScope.masterViewScope(web.ds(), actor);
        SchoolScope editScope = schedulingScope.masterEditScope(web.ds(), actor);
        if (editScope.isNone()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        List<Problem> problems = new ArrayList<>();
        long schoolId = SchedulingWeb.requiredLong(form, "schoolId", problems, "Choose an offering school.");
        if (schoolId > 0 && !editScope.allows(schoolId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Long hostSchoolId = SchedulingWeb.longOrNull(form, "hostSchoolId", problems, "host building");
        long courseId = SchedulingWeb.requiredLong(form, "courseId", problems, "Choose a course.");
        Long termId = SchedulingWeb.longOrNull(form, "termId", problems, "term");
        Long bellPeriodId = SchedulingWeb.longOrNull(form, "bellPeriodId", problems, "bell period");
        Integer maxEnrollment = SchedulingWeb.integerOrNull(form, "maxEnrollment", problems, "max seats");
        String sectionNumber = SchedulingWeb.field(form, "sectionNumber");
        String rotationDayCode = SchedulingWeb.fieldOrNull(form, "rotationDayCode");
        String room = SchedulingWeb.fieldOrNull(form, "room");

        Long schoolYearId = courseSections.currentSchoolYearId(web.ds()).orElse(null);
        if (schoolYearId == null) {
            problems.add(Problem.of("schoolYearId", "No school year is configured yet."));
        }

        // The service checks the host link, and that the period, course and term belong to the right schools.
        ServiceResult<Long> result = problems.isEmpty()
                ? courseSections.createSection(web.ds(), actor, new SectionInput(
                        schoolYearId, termId, schoolId, hostSchoolId, courseId, sectionNumber,
                        bellPeriodId, rotationDayCode, room, maxEnrollment, true))
                : ServiceResult.failed(problems);
        if (result.ok()) {
            return web.redirect("/scheduling/sections/" + result.value() + "?notice=section_created");
        }
        return web.refused("scheduling/index", masterModel(
                request, actor, viewScope, schoolId > 0 ? schoolId : null, null, null, null, null,
                FormState.of(form, result.problems())));
    }

    // ---- Section roster & exports (/scheduling/sections/{sectionId}) --------------------------------

    @GetMapping("/scheduling/sections/{sectionId}")
    @AuditsStudentAccess(action = "viewed_section_roster")
    public ModelAndView sectionRoster(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "asOf", required = false) String asOf,
            @RequestParam(name = "studentQ", required = false) String studentQ,
            @RequestParam(name = "notice", required = false) String notice,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SchedulingWeb.actor(request);
        ViewableSection viewable = requireViewableSection(request, actor, sectionId);
        LocalDate asOfDate = parseOptionalDate(asOf);
        return web.page("scheduling/section_roster",
                sectionRosterModel(request, actor, viewable, asOfDate, studentQ, notice, FormState.empty(), false));
    }

    /**
     * The enroll picker's search: students whose schedule the viewer may edit, matched and capped in SQL
     * ({@value #STUDENT_SEARCH_LIMIT} at most), as {@code <option>} elements. Only master-schedule editors at
     * the section's offering school may search.
     */
    @GetMapping("/scheduling/sections/{sectionId}/students")
    @AuditsStudentAccess(action = "searched_schedulable_students")
    public ModelAndView searchStudentsForSection(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "q", defaultValue = "") String q,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SchedulingWeb.actor(request);
        Section section = requireViewableSection(request, actor, sectionId).section();
        if (!schedulingScope.canEditMasterAtSchool(web.ds(), actor, section.schoolId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Map<String, Object> model = SchedulingWeb.model();
        model.put("matches", schedulingScope.searchSchedulableStudents(web.ds(), actor, q, STUDENT_SEARCH_LIMIT));
        model.put("q", q.trim());
        model.put("selectedId", "");
        return web.page("scheduling/student_options", model);
    }

    @GetMapping("/scheduling/sections/{sectionId}/export.csv")
    @AuditsStudentAccess(action = "exported_section_roster")
    public ResponseEntity<String> exportSectionRosterCsv(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "asOf", required = false) String asOf,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SchedulingWeb.actor(request);
        ViewableSection viewable = requireViewableSection(request, actor, sectionId);
        LocalDate asOfDate = parseOptionalDate(asOf);
        ScopedRoster roster = studentSchedules.sectionRoster(
                web.ds(), viewable.section().id(), asOfDate, viewable.visibility(), SchedulingWeb.today(request));
        // UTF-8 byte-order mark so spreadsheet apps read accented names correctly
        String csv = "﻿" + studentSchedules.exportRosterCsv(roster.rows());
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"section-" + viewable.section().id() + "-roster.csv\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csv);
    }

    @PostMapping("/scheduling/sections/{sectionId}/enroll")
    @AuditsStudentAccess(action = "enrolled_student_in_section")
    public ModelAndView enrollFromRoster(
            @PathVariable("sectionId") long sectionId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SchedulingWeb.actor(request);
        ViewableSection viewable = requireViewableSection(request, actor, sectionId);
        Section section = viewable.section();

        List<Problem> problems = new ArrayList<>();
        long studentId = SchedulingWeb.requiredLong(form, "studentId", problems, "Choose a student to enroll.");
        requireCanPlace(actor, section, studentId > 0 ? studentId : null);
        LocalDate startDate = SchedulingWeb.dateOrDefault(form, "startDate", SchedulingWeb.today(request), problems);
        String seatNumber = SchedulingWeb.fieldOrNull(form, "seatNumber");

        ServiceResult<Long> result = problems.isEmpty()
                ? studentSchedules.enrollInSection(web.ds(), actor, new EnrollStudentRequest(
                        studentId, section.id(), startDate, null, seatNumber, overrideRequested(form)))
                : ServiceResult.failed(problems);
        if (result.ok()) {
            return web.redirect("/scheduling/sections/" + section.id() + "?notice=student_enrolled");
        }
        return web.refused("scheduling/section_roster", sectionRosterModel(
                request, actor, viewable, null, null, null, FormState.of(form, result.problems()), isCapacityWarning(result)));
    }

    @PostMapping("/scheduling/sections/{sectionId}/schedules/{scheduleId}/drop")
    @AuditsStudentAccess(action = "dropped_student_from_section")
    public ModelAndView dropFromRoster(
            @PathVariable("sectionId") long sectionId,
            @PathVariable("scheduleId") long scheduleId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SchedulingWeb.actor(request);
        ViewableSection viewable = requireViewableSection(request, actor, sectionId);
        Section section = viewable.section();
        requireCanPlace(actor, section, null);
        StudentScheduleEntry entry = studentSchedules.findScheduleEntry(web.ds(), scheduleId)
                .filter(e -> e.sectionId() == section.id())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        web.requireEditableStudentSchedule(actor, entry.studentId());

        List<Problem> problems = new ArrayList<>();
        LocalDate endDate = SchedulingWeb.dateOrDefault(form, "endDate", SchedulingWeb.today(request), problems);
        ServiceResult<Void> result = problems.isEmpty()
                ? studentSchedules.dropFromSection(web.ds(), actor, scheduleId, endDate)
                : ServiceResult.failed(problems);
        if (result.ok()) {
            return web.redirect("/scheduling/sections/" + section.id() + "?notice=student_dropped");
        }
        return web.refused("scheduling/section_roster", sectionRosterModel(
                request, actor, viewable, null, null, null, FormState.of(form, result.problems()), false));
    }

    // ---- Student schedule tab (/students/{id}/schedule) ---------------------------------------------

    @GetMapping("/students/{id}/schedule")
    @AuditsStudentAccess(action = "viewed_student_schedule")
    public ModelAndView showStudentSchedule(
            @PathVariable("id") long id,
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(name = "notice", required = false) String notice,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SchedulingWeb.actor(request);
        Student student = web.requireViewableStudentSchedule(actor, id);
        return web.page("scheduling/student_schedule",
                studentScheduleModel(request, actor, student, q, notice, FormState.empty(), false));
    }

    @PostMapping("/students/{id}/schedule")
    @AuditsStudentAccess(action = "added_student_schedule")
    public ModelAndView addStudentSchedule(
            @PathVariable("id") long id,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SchedulingWeb.actor(request);
        Student student = web.requireEditableStudentSchedule(actor, id);
        String q = SchedulingWeb.field(form, "q");

        List<Problem> problems = new ArrayList<>();
        long sectionId = SchedulingWeb.requiredLong(form, "sectionId", problems, "Choose a section to add.");
        if (sectionId > 0) {
            Section target = courseSections.findSection(web.ds(), sectionId, SchedulingWeb.today(request)).orElse(null);
            if (target == null || !target.active()) {
                problems.add(Problem.of("sectionId", "That section was not found or is inactive."));
            } else {
                requireCanPlace(actor, target, student.id());
            }
        }
        LocalDate startDate = SchedulingWeb.dateOrDefault(form, "startDate", SchedulingWeb.today(request), problems);
        String seatNumber = SchedulingWeb.fieldOrNull(form, "seatNumber");

        ServiceResult<Long> result = problems.isEmpty()
                ? studentSchedules.enrollInSection(web.ds(), actor, new EnrollStudentRequest(
                        student.id(), sectionId, startDate, null, seatNumber, overrideRequested(form)))
                : ServiceResult.failed(problems);
        if (result.ok()) {
            return web.redirect("/students/" + student.id() + "/schedule?notice=section_added" + qSuffix(q));
        }
        return web.refused("scheduling/student_schedule", studentScheduleModel(
                request, actor, student, q, null, FormState.of(form, result.problems()), isCapacityWarning(result)));
    }

    @PostMapping("/students/{id}/schedule/{scheduleId}/drop")
    @AuditsStudentAccess(action = "dropped_student_schedule")
    public ModelAndView dropStudentSchedule(
            @PathVariable("id") long id,
            @PathVariable("scheduleId") long scheduleId,
            @RequestParam Map<String, String> form,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SchedulingWeb.actor(request);
        Student student = web.requireEditableStudentSchedule(actor, id);
        StudentScheduleEntry entry = studentSchedules.findScheduleEntry(web.ds(), scheduleId)
                .filter(e -> e.studentId() == student.id())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        Section section = courseSections.findSection(web.ds(), entry.sectionId(), SchedulingWeb.today(request))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        // Same rule as the roster drop: edit rights at the section's offering school plus the student's schedule.
        requireCanPlace(actor, section, student.id());

        String q = SchedulingWeb.field(form, "q");
        List<Problem> problems = new ArrayList<>();
        LocalDate endDate = SchedulingWeb.dateOrDefault(form, "endDate", SchedulingWeb.today(request), problems);
        ServiceResult<Void> result = problems.isEmpty()
                ? studentSchedules.dropFromSection(web.ds(), actor, scheduleId, endDate)
                : ServiceResult.failed(problems);
        if (result.ok()) {
            return web.redirect("/students/" + student.id() + "/schedule?notice=section_dropped" + qSuffix(q));
        }
        return web.refused("scheduling/student_schedule",
                studentScheduleModel(request, actor, student, q, null, FormState.of(form, result.problems()), false));
    }

    // ---- authorization ------------------------------------------------------------------------------

    private ViewableSection requireViewableSection(HttpServletRequest request, long actor, long sectionId) {
        Section section = courseSections.findSection(web.ds(), sectionId, SchedulingWeb.today(request))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        RosterVisibility visibility = schedulingScope.rosterVisibility(web.ds(), actor, section)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
        return new ViewableSection(section, visibility);
    }

    /**
     * The one check for every route that places or removes a student in a section, whichever page it comes
     * from: master-schedule edit rights at the section's <b>offering</b> school (host-building staff cannot
     * place students into another school's section), plus edit rights on the student's own schedule.
     */
    private void requireCanPlace(long actor, Section section, Long studentId) {
        if (!schedulingScope.canEditMasterAtSchool(web.ds(), actor, section.schoolId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        if (studentId != null) {
            web.requireEditableStudentSchedule(actor, studentId);
        }
    }

    /**
     * The confirmed capacity override. Every caller has already passed {@link #requireCanPlace}, so only
     * master-schedule editors at the offering school can send it.
     */
    private static boolean overrideRequested(Map<String, String> form) {
        return "1".equals(SchedulingWeb.field(form, "overrideCapacity"));
    }

    private static boolean isCapacityWarning(ServiceResult<?> result) {
        return !result.ok() && result.problems().stream()
                .allMatch(p -> StudentScheduleService.CAPACITY_FIELD.equals(p.field()));
    }

    // ---- view models --------------------------------------------------------------------------------

    private Map<String, Object> masterModel(
            HttpServletRequest request,
            long actor,
            SchoolScope viewScope,
            Long schoolId,
            Long termId,
            String periodCode,
            String dayCode,
            String notice,
            FormState form) {
        Long yearId = courseSections.currentSchoolYearId(web.ds()).orElse(null);
        Set<Long> allowedSchools = viewScope.unrestricted() ? null : viewScope.schoolIds();
        List<SchoolOption> allActiveSchools = schools.active(web.ds());
        Map<Long, SchoolOption> byId = allActiveSchools.stream()
                .collect(Collectors.toMap(SchoolOption::id, s -> s, (a, b) -> a, LinkedHashMap::new));
        List<SchoolOption> viewableSchools = allActiveSchools.stream()
                .filter(s -> viewScope.allows(s.id()))
                .toList();
        SchoolScope editScope = schedulingScope.masterEditScope(web.ds(), actor);
        List<SchoolOption> editableSchools = allActiveSchools.stream()
                .filter(s -> editScope.allows(s.id()))
                .filter(s -> schoolId == null || s.id() == schoolId)
                .toList();

        List<Section> sections = courseSections.listSections(
                web.ds(), yearId, schoolId, termId, periodCode, dayCode, allowedSchools, SchedulingWeb.today(request));
        List<TermOption> terms = courseSections.listTerms(web.ds(), yearId, schoolId);
        List<BellPeriod> periods = bellSchedules.listSchoolPeriods(web.ds(), schoolId, yearId);

        // Create-section options, limited to the schools the form can choose (see the page script):
        // courses and terms of the offering school or the district, periods of the building the section meets in.
        Set<Long> offeringIds = editableSchools.stream().map(SchoolOption::id)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Map<Long, Set<Long>> links = courseSections.activeHostLinks(web.ds());
        Map<Long, List<Long>> hostSenders = new LinkedHashMap<>();
        for (long sending : offeringIds) {
            for (long host : links.getOrDefault(sending, Set.of())) {
                if (byId.containsKey(host)) {
                    hostSenders.computeIfAbsent(host, k -> new ArrayList<>()).add(sending);
                }
            }
        }
        List<SchoolOption> hostSchools = hostSenders.keySet().stream().map(byId::get).toList();
        Map<Long, String> hostSending = new LinkedHashMap<>();
        hostSenders.forEach((host, senders) -> hostSending.put(host,
                senders.stream().map(String::valueOf).collect(Collectors.joining(" "))));
        Set<Long> meetingSchools = new LinkedHashSet<>(offeringIds);
        meetingSchools.addAll(hostSenders.keySet());
        List<BellPeriod> formPeriods = new ArrayList<>();
        Map<Long, Long> periodSchools = new LinkedHashMap<>();
        for (long school : meetingSchools) {
            for (BellPeriod p : bellSchedules.listSchoolPeriods(web.ds(), school, yearId)) {
                formPeriods.add(p);
                periodSchools.put(p.id(), school);
            }
        }
        List<Course> formCourses = courseSections.listCourses(web.ds(), schoolId, true).stream()
                .filter(c -> c.schoolId() == null || offeringIds.contains(c.schoolId()))
                .toList();
        List<TermOption> formTerms = courseSections.listTerms(web.ds(), yearId, schoolId).stream()
                .filter(t -> t.schoolId() == null || offeringIds.contains(t.schoolId()))
                .toList();

        String selectedSchoolName = schoolId == null
                ? "All schools"
                : viewableSchools.stream()
                        .filter(s -> s.id() == schoolId)
                        .map(SchoolOption::name)
                        .findFirst()
                        .orElse("Selected school");

        Map<String, Object> model = SchedulingWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("schoolName", selectedSchoolName);
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/scheduling");
        model.put("sections", sections);
        model.put("viewableSchools", viewableSchools);
        model.put("hostSchools", hostSchools);
        model.put("hostSending", hostSending);
        model.put("editableSchools", editableSchools);
        model.put("terms", terms);
        model.put("periods", periods);
        model.put("formTerms", formTerms);
        model.put("formPeriods", formPeriods);
        model.put("periodSchools", periodSchools);
        model.put("formCourses", formCourses);
        model.put("selectedSchoolId", schoolId);
        model.put("selectedTermId", termId);
        model.put("selectedPeriodCode", periodCode == null ? "" : periodCode.trim());
        model.put("selectedDayCode", dayCode == null ? "" : dayCode.trim());
        model.put("canEditMaster", !editScope.isNone());
        model.put("notice", SchedulingWeb.noticeText(notice));
        model.put("form", form);
        return model;
    }

    private Map<String, Object> sectionRosterModel(
            HttpServletRequest request,
            long actor,
            ViewableSection viewable,
            LocalDate asOfDate,
            String studentQ,
            String notice,
            FormState form,
            boolean offerOverride) {
        Section section = viewable.section();
        // One query for the rows, which of them the viewer sees, and which in full.
        ScopedRoster roster = studentSchedules.sectionRoster(
                web.ds(), section.id(), asOfDate, viewable.visibility(), SchedulingWeb.today(request));
        boolean canManageRoster = schedulingScope.canEditMasterAtSchool(web.ds(), actor, section.schoolId());
        String cleanQ = studentQ == null ? "" : studentQ.trim();
        List<SchedulableStudent> matches = canManageRoster && !cleanQ.isEmpty()
                ? schedulingScope.searchSchedulableStudents(web.ds(), actor, cleanQ, STUDENT_SEARCH_LIMIT)
                : List.of();

        Map<String, Object> model = SchedulingWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/scheduling/sections/" + section.id());
        model.put("section", section);
        model.put("roster", roster.rows());
        model.put("rosterTsv", studentSchedules.exportRosterTsv(roster.rows()));
        model.put("viewableStudentIds", roster.fullViewStudentIds());
        model.put("editableStudentIds", roster.editableStudentIds());
        model.put("partialRoster", roster.partial());
        model.put("canManageRoster", canManageRoster);
        model.put("studentQ", cleanQ);
        model.put("studentMatches", matches);
        model.put("offerOverride", offerOverride && canManageRoster);
        model.put("today", SchedulingWeb.today(request).toString());
        model.put("notice", SchedulingWeb.noticeText(notice));
        model.put("form", form);
        return model;
    }

    private Map<String, Object> studentScheduleModel(
            HttpServletRequest request,
            long actor,
            Student student,
            String q,
            String notice,
            FormState form,
            boolean offerOverride) {
        String cleanQ = q == null ? "" : q.trim();
        boolean canEdit = schedulingScope.canEditStudentSchedule(web.ds(), actor, student.id());
        Long yearId = courseSections.currentSchoolYearId(web.ds()).orElse(null);
        List<StudentScheduleEntry> activeSchedule = studentSchedules.studentSchedule(
                web.ds(), student.id(), null, SchedulingWeb.today(request));
        List<StudentScheduleEntry> pastSchedule = studentSchedules.studentPastSchedule(
                web.ds(), student.id(), SchedulingWeb.today(request));

        // Sections offered or hosted at the student's home school, limited to offering schools the actor may
        // place students into (the same rule the add route enforces).
        List<Section> availableSections = List.of();
        Set<Long> droppableScheduleIds = new LinkedHashSet<>();
        if (canEdit) {
            SchoolScope editScope = schedulingScope.masterEditScope(web.ds(), actor);
            // Drop buttons only where the drop route would allow it (edit rights at the offering school)
            for (StudentScheduleEntry e : activeSchedule) {
                if (editScope.allows(e.schoolId())) {
                    droppableScheduleIds.add(e.scheduleId());
                }
            }
            availableSections = courseSections.listSections(web.ds(), yearId, student.schoolId(), null, null, null, null,
                            SchedulingWeb.today(request))
                    .stream()
                    .filter(s -> editScope.allows(s.schoolId()))
                    .toList();
        }

        Map<String, Object> model = SchedulingWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("student", student);
        model.put("q", cleanQ);
        model.put("neighbors", web.neighborsFor(actor, student, cleanQ));
        model.put("canEdit", canEdit);
        model.put("activeSchedule", activeSchedule);
        model.put("pastSchedule", pastSchedule);
        model.put("availableSections", availableSections);
        model.put("droppableScheduleIds", droppableScheduleIds);
        model.put("offerOverride", offerOverride && canEdit);
        model.put("today", SchedulingWeb.today(request).toString());
        model.put("notice", SchedulingWeb.noticeText(notice));
        model.put("form", form);
        return model;
    }

    private static LocalDate parseOptionalDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String qSuffix(String q) {
        return q == null || q.isBlank() ? "" : "&q=" + URLEncoder.encode(q.trim(), StandardCharsets.UTF_8);
    }
}
