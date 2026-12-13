package org.hydrogen.web.students;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.enrollment.AddressInput;
import org.hydrogen.domain.enrollment.EmergencyContact;
import org.hydrogen.domain.enrollment.EmergencyContactInput;
import org.hydrogen.domain.enrollment.GuardianInput;
import org.hydrogen.domain.enrollment.GuardianLink;
import org.hydrogen.domain.enrollment.GuardianService;
import org.hydrogen.domain.enrollment.GuardianSummary;
import org.hydrogen.domain.enrollment.Household;
import org.hydrogen.domain.enrollment.HouseholdService;
import org.hydrogen.domain.enrollment.LinkInput;
import org.hydrogen.domain.enrollment.LinkedStudent;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

/**
 * The Family &amp; Contacts tab of a student: guardians and their links, emergency contacts, and the
 * household. A link is ended with a reason, never deleted. Every id in an address is checked to belong to
 * the student in that address, so a link, contact or household of another student is a 404.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/students/{id}")
@AuditsStudentAccess(action = "students_family")
public class StudentGuardiansController {

    private final StudentWeb web;
    private final GuardianService guardians;
    private final HouseholdService households;

    public StudentGuardiansController(StudentWeb web, GuardianService guardians, HouseholdService households) {
        this.web = web;
        this.guardians = guardians;
        this.households = households;
    }

    @GetMapping("/guardians")
    @AuditsStudentAccess(action = "viewed_student_guardians")
    public ModelAndView show(
            @PathVariable("id") long id,
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "edit", required = false) Long editLink,
            @RequestParam(name = "find", required = false) String find,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        Student student = web.requireViewableStudent(actor, id);
        FormState form = FormState.empty();
        String active = "";
        if (editLink != null) {
            GuardianLink link = ownedLink(id, editLink);
            form = FormState.filled(linkValues(link));
            active = "editGuardian";
        }
        return web.page("students/guardians", model(request, actor, student, q, notice, form, active, find));
    }

    @PostMapping("/guardians")
    @AuditsStudentAccess(action = "added_guardian")
    public ModelAndView add(
            @PathVariable("id") long id, @RequestParam Map<String, String> form, HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        Student student = web.requireEditableStudent(actor, id);
        String q = StudentWeb.field(form, "q");
        List<Problem> problems = new ArrayList<>();
        LinkInput link = linkInput(form, problems);
        ServiceResult<Long> result;
        String existing = StudentWeb.field(form, "guardianId");
        if (!existing.isEmpty()) {
            long guardianId = number(existing, problems, "guardianId");
            if (problems.isEmpty() && !web.canViewGuardian(actor, guardianId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
            result = problems.isEmpty() ? guardians.linkExisting(web.ds(), actor, id, guardianId, link) : ServiceResult.failed(problems);
        } else {
            result = guardians.add(web.ds(), actor, id, guardianInput(form), link);
        }
        if (result.ok()) {
            return web.redirect("/students/" + id + "/guardians?notice=guardian_added" + StudentsController.qSuffix(q));
        }
        return web.refused("students/guardians",
                model(request, actor, student, q, null, FormState.of(form, result.problems()), "addGuardian", null));
    }

    @PostMapping("/guardians/{linkId}")
    @AuditsStudentAccess(action = "updated_guardian")
    public ModelAndView update(
            @PathVariable("id") long id, @PathVariable("linkId") long linkId, @RequestParam Map<String, String> form,
            HttpServletRequest request, HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        Student student = web.requireEditableStudent(actor, id);
        ownedLink(id, linkId);
        String q = StudentWeb.field(form, "q");
        List<Problem> problems = new ArrayList<>();
        LinkInput link = linkInput(form, problems);
        ServiceResult<Void> result = problems.isEmpty()
                ? guardians.updateGuardianAndLink(web.ds(), actor, linkId, guardianInput(form), link)
                : ServiceResult.failed(problems);
        if (result.ok()) {
            return web.redirect("/students/" + id + "/guardians?notice=guardian_saved" + StudentsController.qSuffix(q));
        }
        return web.refused("students/guardians",
                model(request, actor, student, q, null, FormState.of(form, result.problems()), "editGuardian", null));
    }

    @PostMapping("/guardians/{linkId}/end")
    @AuditsStudentAccess(action = "ended_guardian_link")
    public ModelAndView end(
            @PathVariable("id") long id, @PathVariable("linkId") long linkId, @RequestParam Map<String, String> form,
            HttpServletRequest request, HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        Student student = web.requireEditableStudent(actor, id);
        ownedLink(id, linkId);
        String q = StudentWeb.field(form, "q");
        ServiceResult<Void> result = guardians.endLink(web.ds(), actor, linkId, StudentWeb.field(form, "reason"));
        if (result.ok()) {
            return web.redirect("/students/" + id + "/guardians?notice=link_ended" + StudentsController.qSuffix(q));
        }
        Map<String, String> values = new LinkedHashMap<>(form);
        values.put("endLinkId", Long.toString(linkId));
        return web.refused("students/guardians",
                model(request, actor, student, q, null, FormState.of(values, result.problems()), "endLink", null));
    }

    // ---- emergency contacts ---------------------------------------------------------------------------

    @PostMapping("/emergency-contacts")
    @AuditsStudentAccess(action = "added_emergency_contact")
    public ModelAndView addContact(
            @PathVariable("id") long id, @RequestParam Map<String, String> form, HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        Student student = web.requireEditableStudent(actor, id);
        String q = StudentWeb.field(form, "q");
        List<Problem> problems = new ArrayList<>();
        EmergencyContactInput input = contactInput(form, problems);
        ServiceResult<Long> result = problems.isEmpty()
                ? guardians.addEmergencyContact(web.ds(), actor, id, input)
                : ServiceResult.failed(problems);
        if (result.ok()) {
            return web.redirect("/students/" + id + "/guardians?notice=contact_added" + StudentsController.qSuffix(q));
        }
        return web.refused("students/guardians",
                model(request, actor, student, q, null, FormState.of(form, result.problems()), "addContact", null));
    }

    @PostMapping("/emergency-contacts/{contactId}")
    @AuditsStudentAccess(action = "updated_emergency_contact")
    public ModelAndView updateContact(
            @PathVariable("id") long id, @PathVariable("contactId") long contactId, @RequestParam Map<String, String> form,
            HttpServletRequest request, HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        Student student = web.requireEditableStudent(actor, id);
        ownedContact(id, contactId);
        String q = StudentWeb.field(form, "q");
        List<Problem> problems = new ArrayList<>();
        EmergencyContactInput input = contactInput(form, problems);
        ServiceResult<Void> result = problems.isEmpty()
                ? guardians.updateEmergencyContact(web.ds(), actor, contactId, input)
                : ServiceResult.failed(problems);
        if (result.ok()) {
            return web.redirect("/students/" + id + "/guardians?notice=contact_saved" + StudentsController.qSuffix(q));
        }
        return web.refused("students/guardians",
                model(request, actor, student, q, null, FormState.of(form, result.problems()), "addContact", null));
    }

    @PostMapping("/emergency-contacts/{contactId}/remove")
    @AuditsStudentAccess(action = "removed_emergency_contact")
    public ModelAndView removeContact(
            @PathVariable("id") long id, @PathVariable("contactId") long contactId, @RequestParam Map<String, String> form,
            HttpServletRequest request, HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        web.requireEditableStudent(actor, id);
        ownedContact(id, contactId);
        guardians.removeEmergencyContact(web.ds(), actor, contactId);
        return web.redirect("/students/" + id + "/guardians?notice=contact_removed" + StudentsController.qSuffix(StudentWeb.field(form, "q")));
    }

    // ---- household ------------------------------------------------------------------------------------

    @PostMapping("/household")
    @AuditsStudentAccess(action = "created_household")
    public ModelAndView createHousehold(
            @PathVariable("id") long id, @RequestParam Map<String, String> form, HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        Student student = web.requireEditableStudent(actor, id);
        String q = StudentWeb.field(form, "q");
        ServiceResult<Long> result;
        String existing = StudentWeb.field(form, "toHouseholdId");
        List<Problem> problems = new ArrayList<>();
        if (!existing.isEmpty()) {
            // "This student lives at another household": join one that is on file and visible in scope.
            long target = number(existing, problems, "toHouseholdId");
            if (problems.isEmpty() && !web.canViewHousehold(actor, target)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
            ServiceResult<Void> moved = problems.isEmpty() ? households.moveStudent(web.ds(), actor, id, target) : ServiceResult.failed(problems);
            result = moved.ok() ? ServiceResult.ok(target) : ServiceResult.failed(moved.problems());
        } else {
            result = households.create(web.ds(), actor, id, address(form));
        }
        if (result.ok()) {
            return web.redirect("/students/" + id + "/guardians?notice=household_saved" + StudentsController.qSuffix(q));
        }
        return web.refused("students/guardians",
                model(request, actor, student, q, null, FormState.of(form, result.problems()), "household", null));
    }

    @PostMapping("/household/{householdId}")
    @AuditsStudentAccess(action = "updated_household")
    public ModelAndView updateHousehold(
            @PathVariable("id") long id, @PathVariable("householdId") long householdId, @RequestParam Map<String, String> form,
            HttpServletRequest request, HttpServletResponse response) {
        web.noStore(response);
        long actor = StudentWeb.actor(request);
        Student student = web.requireEditableStudent(actor, id);
        if (households.forStudent(web.ds(), id).stream().noneMatch(h -> h.id() == householdId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        String q = StudentWeb.field(form, "q");
        ServiceResult<Void> result = households.updateAddress(web.ds(), actor, householdId, address(form));
        if (result.ok()) {
            return web.redirect("/students/" + id + "/guardians?notice=household_saved" + StudentsController.qSuffix(q));
        }
        Map<String, String> values = new LinkedHashMap<>(form);
        values.put("householdId", Long.toString(householdId));
        return web.refused("students/guardians",
                model(request, actor, student, q, null, FormState.of(values, result.problems()), "household", null));
    }

    // ---- page model and form reading ------------------------------------------------------------------

    private Map<String, Object> model(
            HttpServletRequest request, long actor, Student student, String q, String notice, FormState form, String activeForm,
            String find) {
        ScopeFilter scopeFilter = web.viewFilter(actor);
        List<GuardianLink> links = guardians.links(web.ds(), student.id());
        Map<Long, List<LinkedStudent>> alsoLinked = new LinkedHashMap<>();
        for (GuardianLink link : links) {
            if (link.active()) {
                alsoLinked.put(link.id(), guardians.linkedStudents(web.ds(), link.guardianId(), scopeFilter).stream()
                        .filter(s -> s.studentId() != student.id()).toList());
            }
        }
        List<GuardianSummary> found = find == null || find.isBlank() ? List.of() : guardians.search(web.ds(), find, scopeFilter);
        List<EmergencyContact> contacts = guardians.emergencyContacts(web.ds(), student.id());
        List<Household> homes = households.forStudent(web.ds(), student.id(), scopeFilter);
        Map<String, Object> model = StudentWeb.model();
        model.put("frame", web.frame(request, actor, student, "guardians", q, notice));
        model.put("links", links);
        model.put("alsoLinked", alsoLinked);
        model.put("contacts", contacts);
        model.put("households", homes);
        model.put("form", form);
        model.put("activeForm", activeForm);
        model.put("find", find == null ? "" : find.trim());
        model.put("found", found);
        return model;
    }

    private GuardianLink ownedLink(long studentId, long linkId) {
        return guardians.findLink(web.ds(), linkId)
                .filter(link -> link.studentId() == studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private void ownedContact(long studentId, long contactId) {
        guardians.findEmergencyContact(web.ds(), contactId)
                .filter(contact -> contact.studentId() == studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private static Map<String, String> linkValues(GuardianLink link) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("linkId", Long.toString(link.id()));
        values.put("firstName", link.firstName());
        values.put("lastName", link.lastName());
        values.put("email", link.email());
        values.put("phoneMobile", link.phoneMobile());
        values.put("phoneHome", link.phoneHome());
        values.put("phoneWork", link.phoneWork());
        values.put("preferredPhoneKind", link.preferredPhoneKind());
        values.put("relationship", link.relationship());
        values.put("educationalRights", link.educationalRights() == null ? "" : link.educationalRights() ? "yes" : "no");
        values.put("livesWith", link.livesWith() ? "on" : "");
        values.put("emergencyPriority", link.emergencyPriority() == null ? "" : link.emergencyPriority().toString());
        values.values().removeIf(java.util.Objects::isNull);
        return values;
    }

    private static GuardianInput guardianInput(Map<String, String> form) {
        return GuardianInput.builder(StudentWeb.fieldOrNull(form, "firstName"), StudentWeb.field(form, "lastName"))
                .email(StudentWeb.fieldOrNull(form, "email"))
                .mobile(StudentWeb.fieldOrNull(form, "phoneMobile"))
                .home(StudentWeb.fieldOrNull(form, "phoneHome"))
                .work(StudentWeb.fieldOrNull(form, "phoneWork"))
                .preferredPhoneKind(StudentWeb.fieldOrNull(form, "preferredPhoneKind"))
                .preferredLanguage(StudentWeb.fieldOrNull(form, "preferredLanguage"))
                .interpreterNeeded(StudentWeb.ticked(form, "interpreterNeeded"))
                .build();
    }

    private static LinkInput linkInput(Map<String, String> form, List<Problem> problems) {
        Boolean rights = switch (StudentWeb.field(form, "educationalRights")) {
            case "yes" -> Boolean.TRUE;
            case "no" -> Boolean.FALSE;
            default -> null;
        };
        return new LinkInput(StudentWeb.field(form, "relationship"), rights, StudentWeb.ticked(form, "livesWith"),
                StudentWeb.integer(form, "emergencyPriority", problems));
    }

    private static EmergencyContactInput contactInput(Map<String, String> form, List<Problem> problems) {
        return new EmergencyContactInput(StudentWeb.field(form, "firstName"), StudentWeb.field(form, "lastName"),
                StudentWeb.fieldOrNull(form, "relationship"), StudentWeb.field(form, "phonePrimary"),
                StudentWeb.fieldOrNull(form, "phoneAlternate"), StudentWeb.integer(form, "priority", problems),
                StudentWeb.ticked(form, "canPickUp"), StudentWeb.fieldOrNull(form, "notes"));
    }

    private static AddressInput address(Map<String, String> form) {
        return new AddressInput(StudentWeb.field(form, "street1"), StudentWeb.fieldOrNull(form, "street2"),
                StudentWeb.fieldOrNull(form, "city"), StudentWeb.fieldOrNull(form, "stateCode"),
                StudentWeb.fieldOrNull(form, "postalCode"));
    }

    private static long number(String text, List<Problem> problems, String field) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            problems.add(Problem.of(field, "Choose one from the list."));
            return 0;
        }
    }
}
