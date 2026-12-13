@import java.util.List
@import org.hydrogen.domain.enrollment.Enrollment
@import org.hydrogen.web.students.FormState
@import org.hydrogen.web.students.StudentFrame
@param StudentFrame frame
@param FormState form
@param boolean editing
@param List<Enrollment> open
@template.students.frame(
    frame = frame,
    main = @`
        @if(editing)
            @template.students.problems(form = form)
            <div class="b3c-sec-head"><span>Edit Student</span><span class="b3c-sec-meta">Every change is kept in Change History</span></div>
            <form method="post" action="/students/${frame.student().id()}/edit" class="sx-form" autocomplete="off">
                @template.layout.csrf()
                <input type="hidden" name="q" value="${frame.q()}">
                @template.students.field(form = form, name = "firstName", label = "Legal first name", required = true, pii = true, prefix = "e-")
                @template.students.field(form = form, name = "middleName", label = "Middle name", pii = true, prefix = "e-")
                @template.students.field(form = form, name = "lastName", label = "Legal last name", required = true, pii = true, prefix = "e-")
                @template.students.field(form = form, name = "generationCode", label = "Generation", prefix = "e-")
                @template.students.field(form = form, name = "preferredFirstName", label = "Preferred first name", pii = true, prefix = "e-")
                @template.students.field(form = form, name = "birthDate", label = "Birth date", type = "date", pii = true, prefix = "e-")
                @template.students.field(form = form, name = "gender", label = "Gender", prefix = "e-")
                @template.students.field(form = form, name = "multipleBirthOrder", label = "Multiple-birth order", type = "number", prefix = "e-")
                @template.students.field(form = form, name = "graduationCohortYear", label = "Graduation cohort year", type = "number", prefix = "e-")
                @template.students.field(form = form, name = "sisId", label = "Student number", required = true, pii = true, prefix = "e-")
                @template.students.field(form = form, name = "stateStudentId", label = "State student ID", pii = true, prefix = "e-")
                <div class="sx-actions">
                    @if(frame.canEdit())<button type="submit" class="sx-button">Save changes</button>@else<button type="submit" class="sx-button" disabled>Save changes</button><span class="sx-hint">Sign in to save.</span>@endif
                    <a class="sx-button sx-button-quiet" href="${frame.href("record")}">Cancel</a>
                </div>
            </form>
        @else
            <div class="b3c-sec-head"><span>Student Summary</span><span class="b3c-sec-meta">From the ${frame.districtName()} record</span></div>
            <table class="b3c-table">
                <caption class="b3c-sr-only">Student summary</caption>
                <tbody>
                    <tr><th scope="row">Legal name</th><td><span data-pii-blur>${frame.student().firstName()}@if(frame.student().middleName() != null) ${frame.student().middleName()}@endif ${frame.student().lastName()}@if(frame.student().generationCode() != null) ${frame.student().generationCode()}@endif</span></td></tr>
                    <tr><th scope="row">Preferred first name</th><td>@if(frame.student().preferredFirstName() != null)<span data-pii-blur>${frame.student().preferredFirstName()}</span>@else Not on file@endif</td></tr>
                    <tr><th scope="row">Birth date</th><td class="b3c-num">@if(frame.student().birthDate() != null)<span data-pii-blur>${frame.student().birthDate().toString()}</span>@else Not on file@endif</td></tr>
                    <tr><th scope="row">Gender</th><td>@if(frame.student().gender() != null)${frame.student().gender()}@else Not on file@endif</td></tr>
                    <tr><th scope="row">Multiple-birth order</th><td class="b3c-num">@if(frame.student().multipleBirthOrder() != null)${frame.student().multipleBirthOrder()}@else Not on file@endif</td></tr>
                    <tr><th scope="row">Graduation cohort year</th><td class="b3c-num">@if(frame.student().graduationCohortYear() != null)${frame.student().graduationCohortYear()}@else Not on file@endif</td></tr>
                    <tr><th scope="row">Student number</th><td class="b3c-num"><span data-pii-blur>${frame.student().sisId()}</span></td></tr>
                    <tr><th scope="row">State student ID</th><td class="b3c-num">@if(frame.student().stateStudentId() != null)<span data-pii-blur>${frame.student().stateStudentId()}</span>@else Not on file@endif</td></tr>
                    <tr><th scope="row">Status</th><td>${frame.student().statusLabel()}</td></tr>
                </tbody>
            </table>
            <div class="b3c-sec-head"><span>Current Enrollment</span><span class="b3c-sec-meta"><a href="${frame.href("enrollments")}">Enrollment &amp; FTE</a></span></div>
            @if(open.isEmpty())
                <p class="b3c-note">This student has no open enrollment. The record, attendance and grades are kept; enroll the student again from Enrollment &amp; FTE.</p>
            @else
                <table class="b3c-table">
                    <caption class="b3c-sr-only">Open enrollments</caption>
                    <tbody>
                        @for (var enrollment : open)
                            <tr><th scope="row">${enrollment.schoolName()}</th><td>Grade <span class="b3c-num">${enrollment.gradeLevel()}</span> · FTE <span class="b3c-num">${enrollment.fte().toPlainString()}</span> · since <span class="b3c-num">${enrollment.startDate().toString()}</span>@if(enrollment.primary()) · primary@endif</td></tr>
                        @endfor
                    </tbody>
                </table>
            @endif
        @endif
    `,
    rail = @`
        @if(editing)
            <button type="button" class="b3c-primary" disabled>Editing</button>
        @elseif(frame.canEdit())
            <a class="b3c-primary sx-rail-primary" href="/students/${frame.student().id()}/edit${frame.q().isEmpty() ? "" : "?q=" + java.net.URLEncoder.encode(frame.q(), java.nio.charset.StandardCharsets.UTF_8)}">Edit Student</a>
        @else
            <button type="button" class="b3c-primary" disabled>Edit Student</button>
            <p class="sx-hint">Sign in to edit.</p>
        @endif
        <h2 class="b3c-act-head">Record Actions</h2>
        <ul class="b3c-act-list">
            <li><a class="b3c-act-link" href="${frame.href("enrollments")}">Transfer / Withdraw</a></li>
            <li><a class="b3c-act-link" href="${frame.href("guardians")}">Guardians &amp; Contacts</a></li>
            <li><a class="b3c-act-link" href="${frame.href("history")}">Change History</a></li>
        </ul>
        <h2 class="b3c-act-head">Tools</h2>
        <ul class="b3c-act-list">
            <li><span class="b3c-act-link" aria-disabled="true">Log Absence / Excuse</span></li>
            <li><span class="b3c-act-link" aria-disabled="true">Print Transcript PDF</span></li>
        </ul>
    `
)
