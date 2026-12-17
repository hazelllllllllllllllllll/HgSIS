@import org.hydrogen.domain.student.SmokeStudent
@param SmokeStudent student
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@template.layout.b3c_shell(
    pageTitle = "Student record",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    stepper = @`
        <span class="b3c-list-meta">Student <b>${student.position()}</b> of <b>${student.total()}</b></span>
        @if (student.previousId() != null)
            <a class="b3c-step" href="/students/${student.previousId()}" rel="prev">‹ Prev</a>
        @else
            <span class="b3c-step" aria-disabled="true">‹ Prev</span>
        @endif
        @if (student.nextId() != null)
            <a class="b3c-step" href="/students/${student.nextId()}" rel="next">Next ›</a>
        @else
            <span class="b3c-step" aria-disabled="true">Next ›</span>
        @endif
    `,
    recordHeader = @`
        @template.layout.student_header(
            displayName = student.displayName(),
            sisId = student.sisId(),
            stateIdLabel = "UIC",
            stateId = student.uic(),
            gradeLevel = student.gradeLevel(),
            schoolName = student.schoolName(),
            status = student.status(),
            statusLabel = student.statusLabel(),
            extraMeta = @`Guardian phone: <span class="b3c-num" data-pii-blur>Not on file</span>`
        )
    `,
    main = @`
        <section class="b3c-box" aria-labelledby="smoke-summary-title">
        <div class="b3c-box__head"><h2 class="b3c-box__title" id="smoke-summary-title">Student Summary</h2><span class="b3c-box__meta">From the ${districtName} record</span></div>
        <table class="b3c-table b3c-table--facts">
            <caption class="b3c-sr-only">Student summary</caption>
            <tbody>
                <tr><th scope="row">School</th><td>${student.schoolName()}</td></tr>
                <tr><th scope="row">Grade</th><td class="b3c-num">@if (student.gradeLevel() != null)${student.gradeLevel()}@else Not on file@endif</td></tr>
                <tr><th scope="row">Status</th><td>${student.statusLabel()}</td></tr>
                <tr><th scope="row">Student ID</th><td class="b3c-num"><span data-pii-blur>${student.sisId()}</span></td></tr>
                <tr><th scope="row">UIC</th><td class="b3c-num">@if (student.uic() != null)<span data-pii-blur>${student.uic()}</span>@else Not on file@endif</td></tr>
                <tr><th scope="row">Preferred first name</th><td>@if (student.preferredFirstName() != null)<span data-pii-blur>${student.preferredFirstName()}</span>@else Not on file@endif</td></tr>
                <tr><th scope="row">Guardian phone</th><td class="b3c-num"><span data-pii-blur>Not on file</span></td></tr>
            </tbody>
        </table>
        <p class="b3c-note">This summary lists the core identifiers on file for this student.</p>
        </section>
    `
)
