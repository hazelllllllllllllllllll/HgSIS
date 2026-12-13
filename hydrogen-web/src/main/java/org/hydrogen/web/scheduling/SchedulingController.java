package org.hydrogen.web.scheduling;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import org.hydrogen.domain.scheduling.RosterEntry;
import org.hydrogen.domain.scheduling.SchedulingScopeService;
import org.hydrogen.domain.scheduling.SchedulingScopeService.SchoolScope;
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
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "scheduling")
public class SchedulingController {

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

        ServiceResult<Long> result = problems.isEmpty()
                ? courseSections.createSection(web.ds(), new SectionInput(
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
            @RequestParam(name = "notice", required = false) String notice,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SchedulingWeb.actor(request);
        Section section = requireViewableSection(actor, sectionId);
        LocalDate asOfDate = parseOptionalDate(asOf);
        return web.page("scheduling/section_roster",
                sectionRosterModel(request, actor, section, asOfDate, notice, FormState.empty()));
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
        Section section = requireViewableSection(actor, sectionId);
        LocalDate asOfDate = parseOptionalDate(asOf);
        String csv = studentSchedules.exportRosterCsv(
                web.rosterFor(actor, studentSchedules.sectionRoster(web.ds(), section.id(), asOfDate)));
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"section-" + section.id() + "-roster.csv\"")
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
        Section section = requireViewableSection(actor, sectionId);
        if (!schedulingScope.canEditMasterAtSchool(web.ds(), actor, section.schoolId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        List<Problem> problems = new ArrayList<>();
        long studentId = SchedulingWeb.requiredLong(form, "studentId", problems, "Choose a student to enroll.");
        if (studentId > 0) {
            web.requireEditableStudentSchedule(actor, studentId);
        }
        LocalDate startDate = SchedulingWeb.dateOrDefault(form, "startDate", LocalDate.now(), problems);
        String seatNumber = SchedulingWeb.fieldOrNull(form, "seatNumber");

        ServiceResult<Long> result = problems.isEmpty()
                ? studentSchedules.enrollInSection(web.ds(), actor, new EnrollStudentRequest(
                        studentId, section.id(), startDate, null, seatNumber))
                : ServiceResult.failed(problems);
        if (result.ok()) {
            return web.redirect("/scheduling/sections/" + section.id() + "?notice=student_enrolled");
        }
        return web.refused("scheduling/section_roster",
                sectionRosterModel(request, actor, section, null, null, FormState.of(form, result.problems())));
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
        Section section = requireViewableSection(actor, sectionId);
        if (!schedulingScope.canEditMasterAtSchool(web.ds(), actor, section.schoolId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        StudentScheduleEntry entry = studentSchedules.findScheduleEntry(web.ds(), scheduleId)
                .filter(e -> e.sectionId() == section.id())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        web.requireEditableStudentSchedule(actor, entry.studentId());

        List<Problem> problems = new ArrayList<>();
        LocalDate endDate = SchedulingWeb.dateOrDefault(form, "endDate", LocalDate.now(), problems);
        ServiceResult<Void> result = problems.isEmpty()
                ? studentSchedules.dropFromSection(web.ds(), actor, scheduleId, endDate)
                : ServiceResult.failed(problems);
        if (result.ok()) {
            return web.redirect("/scheduling/sections/" + section.id() + "?notice=student_dropped");
        }
        return web.refused("scheduling/section_roster",
                sectionRosterModel(request, actor, section, null, null, FormState.of(form, result.problems())));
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
                studentScheduleModel(request, actor, student, q, notice, FormState.empty()));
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
            Section target = courseSections.findSection(web.ds(), sectionId).orElse(null);
            if (target == null || !target.active()) {
                problems.add(Problem.of("sectionId", "That section was not found or is inactive."));
            } else {
                SchoolScope viewScope = schedulingScope.masterViewScope(web.ds(), actor);
                if (!viewScope.allows(target.schoolId()) && !viewScope.allows(target.effectiveSchoolId())) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN);
                }
            }
        }
        LocalDate startDate = SchedulingWeb.dateOrDefault(form, "startDate", LocalDate.now(), problems);
        String seatNumber = SchedulingWeb.fieldOrNull(form, "seatNumber");

        ServiceResult<Long> result = problems.isEmpty()
                ? studentSchedules.enrollInSection(web.ds(), actor, new EnrollStudentRequest(
                        student.id(), sectionId, startDate, null, seatNumber))
                : ServiceResult.failed(problems);
        if (result.ok()) {
            return web.redirect("/students/" + student.id() + "/schedule?notice=section_added" + qSuffix(q));
        }
        return web.refused("scheduling/student_schedule",
                studentScheduleModel(request, actor, student, q, null, FormState.of(form, result.problems())));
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
        studentSchedules.findScheduleEntry(web.ds(), scheduleId)
                .filter(entry -> entry.studentId() == student.id())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        String q = SchedulingWeb.field(form, "q");
        List<Problem> problems = new ArrayList<>();
        LocalDate endDate = SchedulingWeb.dateOrDefault(form, "endDate", LocalDate.now(), problems);
        ServiceResult<Void> result = problems.isEmpty()
                ? studentSchedules.dropFromSection(web.ds(), actor, scheduleId, endDate)
                : ServiceResult.failed(problems);
        if (result.ok()) {
            return web.redirect("/students/" + student.id() + "/schedule?notice=section_dropped" + qSuffix(q));
        }
        return web.refused("scheduling/student_schedule",
                studentScheduleModel(request, actor, student, q, null, FormState.of(form, result.problems())));
    }

    // ---- view models --------------------------------------------------------------------------------

    private Section requireViewableSection(long actor, long sectionId) {
        Section section = courseSections.findSection(web.ds(), sectionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!schedulingScope.canViewSectionRoster(web.ds(), actor, section)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return section;
    }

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
        List<SchoolOption> viewableSchools = allActiveSchools.stream()
                .filter(s -> viewScope.allows(s.id()))
                .toList();
        SchoolScope editScope = schedulingScope.masterEditScope(web.ds(), actor);
        List<SchoolOption> editableSchools = allActiveSchools.stream()
                .filter(s -> editScope.allows(s.id()))
                .toList();

        List<Section> sections = courseSections.listSections(
                web.ds(), yearId, schoolId, termId, periodCode, dayCode, allowedSchools);
        List<TermOption> terms = courseSections.listTerms(web.ds(), yearId, schoolId);
        List<BellPeriod> periods = bellSchedules.listSchoolPeriods(web.ds(), schoolId, yearId);
        List<Course> courses = courseSections.listCourses(web.ds(), schoolId, true);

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
        model.put("allSchools", allActiveSchools);
        model.put("editableSchools", editableSchools);
        model.put("terms", terms);
        model.put("periods", periods);
        model.put("courses", courses);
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
            Section section,
            LocalDate asOfDate,
            String notice,
            FormState form) {
        List<RosterEntry> fullRoster = studentSchedules.sectionRoster(web.ds(), section.id(), asOfDate);
        List<RosterEntry> roster = web.rosterFor(actor, fullRoster);
        String rosterTsv = studentSchedules.exportRosterTsv(roster);
        boolean canManageRoster = schedulingScope.canEditMasterAtSchool(web.ds(), actor, section.schoolId());

        Map<String, Object> model = SchedulingWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/scheduling/sections/" + section.id());
        model.put("section", section);
        model.put("roster", roster);
        model.put("rosterTsv", rosterTsv);
        model.put("viewableStudentIds", web.viewableScheduleStudentIds(actor, fullRoster));
        model.put("canManageRoster", canManageRoster);
        model.put("eligibleStudents", canManageRoster ? web.schedulableStudents(actor, section) : List.of());
        model.put("today", LocalDate.now().toString());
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
            FormState form) {
        String cleanQ = q == null ? "" : q.trim();
        boolean canEdit = schedulingScope.canEditStudentSchedule(web.ds(), actor, student.id());
        Long yearId = courseSections.currentSchoolYearId(web.ds()).orElse(null);
        List<StudentScheduleEntry> activeSchedule = studentSchedules.studentSchedule(web.ds(), student.id(), null);
        List<StudentScheduleEntry> pastSchedule = studentSchedules.studentPastSchedule(web.ds(), student.id());

        // Available sections offered by the student's home school (including cross-campus sections hosted elsewhere)
        List<Section> availableSections = canEdit
                ? courseSections.listSections(web.ds(), yearId, student.schoolId(), null, null, null, null)
                : List.of();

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
        model.put("today", LocalDate.now().toString());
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
