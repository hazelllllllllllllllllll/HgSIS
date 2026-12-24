@import java.util.List
@import org.hydrogen.domain.enrollment.Enrollment
@import org.hydrogen.domain.lockers.LockerParkingModels.StudentProfileLockerParkingSummary
@import org.hydrogen.web.students.FormState
@import org.hydrogen.web.students.StudentFrame
@import org.hydrogen.web.ui.shell.UiShellContext
@param StudentFrame frame
@param FormState form
@param boolean editing
@param List<Enrollment> open
@param StudentProfileLockerParkingSummary lockerParkingSummary = null
!{var terms = UiShellContext.terminology();
  boolean mtssOnly = UiShellContext.isMtssStandalone();}
@template.students.frame(
    frame = frame,
    editing = editing,
    main = @`
        @if(editing)
            @template.students.problems(form = form)
            <section class="b3c-box" aria-labelledby="student-edit-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="student-edit-title">Edit Student</h2><span class="b3c-box__meta">Every change is kept in Change History</span></div>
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
                @template.students.field(form = form, name = "sisId", label = terms.localIdLabel(), required = true, pii = true, prefix = "e-")
                @template.students.field(form = form, name = "stateStudentId", label = terms.stateIdLabel(), pii = true, prefix = "e-")
                <div class="sx-actions">
                    @if(frame.canEdit())<button type="submit" class="sx-button">Save changes</button>@else<button type="submit" class="sx-button" disabled>Save changes</button><span class="sx-hint">Sign in to save.</span>@endif
                    <a class="sx-button sx-button-quiet" href="${frame.href("record")}">Cancel</a>
                </div>
            </form>
            </section>
        @else
            <div class="b3c-cols app-flat-boxes">
                <section class="app-flat-box app-flat-box--wide" aria-labelledby="student-summary-title">
                    <h2 class="app-flat-box__title" id="student-summary-title">Identity</h2>
                    <div class="sis-profile-grid sis-profile-grid--facts">
                        @template.students.profile_field(label = "Legal name", value = @`<span data-pii-blur>${frame.student().firstName()}@if(frame.student().middleName() != null) ${frame.student().middleName()}@endif ${frame.student().lastName()}@if(frame.student().generationCode() != null) ${frame.student().generationCode()}@endif</span>`)
                        @template.students.profile_field(label = "Preferred first name", value = @`@if(frame.student().preferredFirstName() != null)<span data-pii-blur>${frame.student().preferredFirstName()}</span>@else Not on file@endif`)
                        @template.students.profile_field(label = "Birth date", numeric = true, value = @`@if(frame.student().birthDate() != null)<span data-pii-blur>${frame.student().birthDate().toString()}</span>@else Not on file@endif`)
                        @template.students.profile_field(label = "Gender", value = @`@if(frame.student().gender() != null)${frame.student().gender()}@else Not on file@endif`)
                        @template.students.profile_field(label = "Multiple-birth order", numeric = true, value = @`@if(frame.student().multipleBirthOrder() != null)${frame.student().multipleBirthOrder()}@else Not on file@endif`)
                        @template.students.profile_field(label = "Graduation cohort year", numeric = true, value = @`@if(frame.student().graduationCohortYear() != null)${frame.student().graduationCohortYear()}@else Not on file@endif`)
                        @template.students.profile_field(label = terms.localIdLabel(), numeric = true, value = @`<span data-pii-blur>${frame.student().sisId()}</span>`)
                        @template.students.profile_field(label = terms.stateIdLabel(), numeric = true, value = @`@if(frame.student().stateStudentId() != null)<span data-pii-blur>${frame.student().stateStudentId()}</span>@else Not on file@endif`)
                        @template.students.profile_field(label = "Status", value = @`${frame.student().statusLabel()}`)
                    </div>
                </section>
                <section class="app-flat-box app-flat-box--wide" aria-labelledby="student-enrollment-title">
                    <h2 class="app-flat-box__title" id="student-enrollment-title">${mtssOnly ? "Synced enrollment snapshot" : "Current enrollment"}</h2>
                    @if(open.isEmpty())
                        @if (mtssOnly)
                            <p class="admin-list__empty">No active enrollment synced from ${UiShellContext.hostSisLabel()} yet.</p>
                        @else
                            <p class="admin-list__empty">This student has no open enrollment. The record, attendance and grades are kept; enroll the student again from <a href="${frame.href("enrollments")}">Enrollment &amp; FTE</a>.</p>
                        @endif
                    @else
                        @for (var enrollment : open)
                            <dl class="sis-kv">
                                <dt>${terms.buildingSingular()}</dt>
                                <dd>${enrollment.schoolName()}@if(enrollment.primary()) · primary@endif</dd>
                                <dt>Grade</dt>
                                <dd class="b3c-num">${enrollment.gradeLevel()}</dd>
                                <dt>Entry date</dt>
                                <dd class="b3c-num">${enrollment.startDate().toString()}</dd>
                                @if (!mtssOnly)
                                    <dt>FTE</dt>
                                    <dd class="b3c-num">${enrollment.fte().toPlainString()}</dd>
                                @endif
                            </dl>
                        @endfor
                        @if (mtssOnly)
                            <div class="sx-actions">
                                <a class="app-button app-button--main" href="/students/${frame.student().id()}/counseling/mtss">@template.layout.icon(name = "assignment")MTSS &amp; IRIP plans</a>
                                <a class="app-button app-button--standard" href="/students/${frame.student().id()}/counseling/ews">@template.layout.icon(name = "insights")Early Warning</a>
                                <a class="app-button app-button--standard" href="/students/${frame.student().id()}/assessments">@template.layout.icon(name = "grading")Assessments</a>
                            </div>
                        @else
                            <p class="sis-field__note"><a href="${frame.href("enrollments")}">Enrollment &amp; FTE</a></p>
                        @endif
                    @endif
                </section>
                @if (!mtssOnly && lockerParkingSummary != null)
                    @template.parking.student_profile_card(summary = lockerParkingSummary)
                @endif
            </div>
        @endif
    `
)
