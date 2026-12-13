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
            <div class="app-flat-boxes">
                <section class="app-flat-box app-flat-box--wide" aria-labelledby="student-summary-title">
                    <h2 class="app-flat-box__title" id="student-summary-title">Student summary</h2>
                    <div class="sis-profile-grid">
                        @template.students.profile_field(label = "Legal name", value = @`<span data-pii-blur>${frame.student().firstName()}@if(frame.student().middleName() != null) ${frame.student().middleName()}@endif ${frame.student().lastName()}@if(frame.student().generationCode() != null) ${frame.student().generationCode()}@endif</span>`)
                        @template.students.profile_field(label = "Preferred first name", value = @`@if(frame.student().preferredFirstName() != null)<span data-pii-blur>${frame.student().preferredFirstName()}</span>@else Not on file@endif`)
                        @template.students.profile_field(label = "Birth date", numeric = true, value = @`@if(frame.student().birthDate() != null)<span data-pii-blur>${frame.student().birthDate().toString()}</span>@else Not on file@endif`)
                        @template.students.profile_field(label = "Gender", value = @`@if(frame.student().gender() != null)${frame.student().gender()}@else Not on file@endif`)
                        @template.students.profile_field(label = "Multiple-birth order", numeric = true, value = @`@if(frame.student().multipleBirthOrder() != null)${frame.student().multipleBirthOrder()}@else Not on file@endif`)
                        @template.students.profile_field(label = "Graduation cohort year", numeric = true, value = @`@if(frame.student().graduationCohortYear() != null)${frame.student().graduationCohortYear()}@else Not on file@endif`)
                        @template.students.profile_field(label = "Student number", numeric = true, value = @`<span class="app-code" data-pii-blur>${frame.student().sisId()}</span>`)
                        @template.students.profile_field(label = "State student ID", numeric = true, value = @`@if(frame.student().stateStudentId() != null)<span class="app-code" data-pii-blur>${frame.student().stateStudentId()}</span>@else Not on file@endif`)
                        @template.students.profile_field(label = "Status", value = @`${frame.student().statusLabel()}`)
                    </div>
                </section>
                <section class="app-flat-box" aria-labelledby="student-enrollment-title">
                    <h2 class="app-flat-box__title" id="student-enrollment-title">Current enrollment</h2>
                    @if(open.isEmpty())
                        <p class="admin-list__empty">This student has no open enrollment. The record, attendance and grades are kept; enroll the student again from <a href="${frame.href("enrollments")}">Enrollment &amp; FTE</a>.</p>
                    @else
                        @for (var enrollment : open)
                            <dl class="sis-kv">
                                <dt>School</dt>
                                <dd>${enrollment.schoolName()}@if(enrollment.primary()) · primary@endif</dd>
                                <dt>Grade</dt>
                                <dd class="b3c-num">${enrollment.gradeLevel()}</dd>
                                <dt>Entry date</dt>
                                <dd class="b3c-num">${enrollment.startDate().toString()}</dd>
                                <dt>FTE</dt>
                                <dd class="b3c-num">${enrollment.fte().toPlainString()}</dd>
                            </dl>
                        @endfor
                        <p class="sis-field__note"><a href="${frame.href("enrollments")}">Enrollment &amp; FTE</a></p>
                    @endif
                </section>
            </div>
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
            <li><a class="b3c-act-link" href="${frame.href("schedule")}">Schedule</a></li>
            <li><a class="b3c-act-link" href="${frame.href("attendance")}">Attendance</a></li>
            <li><a class="b3c-act-link" href="${frame.href("history")}">Change History</a></li>
        </ul>
        <h2 class="b3c-act-head">Tools</h2>
        <ul class="b3c-act-list">
            <li><a class="b3c-act-link" href="/attendance/excuses?studentId=${frame.student().id()}">Log Absence / Excuse</a></li>
            <li><span class="b3c-act-link" aria-disabled="true">Print Transcript PDF</span></li>
        </ul>
    `
)
