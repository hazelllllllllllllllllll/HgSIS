@import java.util.Collection
@import java.util.List
@import org.hydrogen.domain.enrollment.DuplicateCandidate
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.web.students.FormState
@param String districtName
@param boolean privacyBlurred
@param boolean canEdit
@param FormState form
@param List<DuplicateCandidate> duplicates
@param boolean canConfirm
@param List<SchoolOption> schools
@param List<String> grades
@param Collection<String> roles
@param String entryCodeHint
@template.layout.b3c_shell(
    pageTitle = "New student",
    districtName = districtName,
    schoolName = "All schools",
    privacyBlurred = privacyBlurred,
    currentPath = "/students/new",
    activeModule = "Students",
    stepper = @`<a class="b3c-step" href="/students">‹ Student list</a>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item" href="/students">Student List</a></li>
            <li><span class="b3c-tree-item is-active" aria-current="page">New Student</span></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
        <div class="b3c-sec-head"><span>New Student</span><span class="b3c-sec-meta">${districtName}</span></div>
        @if(!canEdit)
            <p class="sx-warn" role="status">Sign in to add a student. You can look at the form, but it will not save.</p>
        @endif
        @template.students.problems(form = form)
        @if(!duplicates.isEmpty())
            <div class="sx-warn" role="alert">
                <strong>This may be a student who is already on file:</strong>
                <ul>
                    @for (var match : duplicates)
                        <li><a href="/students/${match.studentId()}/record"><span data-pii-blur>${match.displayName()}</span></a>,
                            @if(match.birthDate() != null)born <span data-pii-blur>${match.birthDate().toString()}</span>, @endif
                            @if(match.gradeLevel() != null)grade ${match.gradeLevel()}, @endif
                            ${match.schoolName()}, ${match.status()}: ${match.reason()}.</li>
                    @endfor
                </ul>
                @if(canConfirm)
                    <p>If this is a different student, tick the box and save again.</p>
                @else
                    <p>A state student ID belongs to one student, so this cannot be saved as a new student. Open the student on file instead.</p>
                @endif
            </div>
        @endif
        <form method="post" action="/students" class="sx-form" autocomplete="off">
            @template.layout.csrf()
            <fieldset class="sx-actions"><legend class="sx-legend">Student</legend></fieldset>
            @template.students.field(form = form, name = "firstName", label = "Legal first name", required = true, pii = true)
            @template.students.field(form = form, name = "middleName", label = "Middle name", pii = true)
            @template.students.field(form = form, name = "lastName", label = "Legal last name", required = true, pii = true)
            @template.students.field(form = form, name = "generationCode", label = "Generation", hint = "Jr., Sr., II, III")
            @template.students.field(form = form, name = "preferredFirstName", label = "Preferred first name", pii = true)
            @template.students.field(form = form, name = "birthDate", label = "Birth date", type = "date", required = true, pii = true)
            @template.students.field(form = form, name = "gender", label = "Gender")
            @template.students.field(form = form, name = "multipleBirthOrder", label = "Multiple-birth order", type = "number", hint = "Blank, or 1 to 9")
            @template.students.field(form = form, name = "sisId", label = "Student number", pii = true, hint = "Leave blank to assign the next one")
            @template.students.field(form = form, name = "stateStudentId", label = "State student ID", pii = true, hint = "Leave blank until the state issues one")
            <fieldset class="sx-actions"><legend class="sx-legend">Enrollment</legend></fieldset>
            <div class="sx-field">
                <label for="f-schoolId">School <span class="sx-req">(required)</span></label>
                <select id="f-schoolId" name="schoolId" required>
                    <option value="">Choose a school</option>
                    @for (var school : schools)
                        <option value="${school.id()}" selected="${form.is("schoolId", Long.toString(school.id()))}">${school.name()}</option>
                    @endfor
                </select>
                @if(form.error("schoolId") != null)<span class="sx-error">${form.error("schoolId")}</span>@endif
            </div>
            <div class="sx-field">
                <label for="f-gradeLevel">Grade <span class="sx-req">(required)</span></label>
                <select id="f-gradeLevel" name="gradeLevel" required>
                    <option value="">Choose a grade</option>
                    @for (var grade : grades)
                        <option value="${grade}" selected="${form.is("gradeLevel", grade)}">${grade}</option>
                    @endfor
                </select>
                @if(form.error("gradeLevel") != null)<span class="sx-error">${form.error("gradeLevel")}</span>@endif
            </div>
            @template.students.field(form = form, name = "entryDate", label = "Entry date", type = "date", required = true)
            @template.students.field(form = form, name = "entryCode", label = "Entry code", hint = "The state's two-digit entry code, if you have one")
            @template.students.field(form = form, name = "fte", label = "FTE", hint = "1.00 is full time")
            <div class="sx-field">
                <label for="f-role">Kind of enrollment</label>
                <select id="f-role" name="role">
                    @for (var role : roles)
                        <option value="${role}" selected="${form.is("role", role)}">${role.replace('_', ' ')}</option>
                    @endfor
                </select>
            </div>
            @if(canConfirm)
                <div class="sx-field">
                    <label for="f-confirmNotDuplicate"><input id="f-confirmNotDuplicate" type="checkbox" name="confirmNotDuplicate" value="yes" checked="${form.on("confirmNotDuplicate")}"> This is a different student</label>
                </div>
            @endif
            <div class="sx-actions">
                @if(canEdit)<button type="submit" class="sx-button">Create student</button>@else<button type="submit" class="sx-button" disabled>Create student</button>@endif
                <a class="sx-button sx-button-quiet" href="/students">Cancel</a>
            </div>
        </form>
        </div>
    `,
    rail = @`
        <h2 class="b3c-act-head">Before you save</h2>
        <p class="sx-hint">Saving checks for a student who is already on file, by state ID, or by birth date and name.</p>
        <p class="sx-hint">Guardians and emergency contacts are added on the student's Family &amp; Contacts page.</p>
    `
)
