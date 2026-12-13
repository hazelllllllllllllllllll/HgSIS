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
    tree = @`
        <ul class="b3c-tree-list">
            <li><span class="b3c-tree-item is-active" aria-current="page">General / Summary</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Family &amp; Contacts</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Enrollment &amp; FTE</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Schedule</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Attendance</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Current Grades</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Transcript</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">IEP / 504 Plan</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Outreach Log</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Change History</span></li>
        </ul>
    `,
    main = @`
        <section class="b3c-strip" aria-label="Student">
            <div class="b3c-photo" aria-hidden="true">
                <svg viewBox="0 0 24 24" focusable="false"><circle cx="12" cy="8" r="4"/><path d="M4 21c0-4 3.6-7 8-7s8 3 8 7z"/></svg>
            </div>
            <div class="b3c-strip-text">
                <h1 class="b3c-name"><span data-pii-blur>${student.displayName()}</span></h1>
                <p class="b3c-ids">
                    ID <span class="b3c-num" data-pii-blur>${student.sisId()}</span>
                    · UIC @if (student.uic() != null)<span class="b3c-num" data-pii-blur>${student.uic()}</span>@else Not on file@endif
                    · @if (student.gradeLevel() != null)Grade <span class="b3c-num">${student.gradeLevel()}</span>@else Grade not on file@endif
                </p>
                <p class="b3c-ids">Home: ${student.schoolName()} · Guardian phone: <span class="b3c-num" data-pii-blur>Not on file</span></p>
            </div>
            <div class="b3c-flags">
                <span class="b3c-flag@if (!"active".equalsIgnoreCase(student.status())) b3c-flag-warn@endif"><span class="b3c-dot" aria-hidden="true"></span>${student.statusLabel()}</span>
            </div>
        </section>
        <div class="b3c-sec-head"><span>Student Summary</span><span class="b3c-sec-meta">From the ${districtName} record</span></div>
        <table class="b3c-table">
            <caption class="b3c-sr-only">Student summary</caption>
            <tbody>
                <tr><th scope="row">School</th><td>${student.schoolName()}</td></tr>
                <tr><th scope="row">Grade</th><td class="b3c-num">@if (student.gradeLevel() != null)${student.gradeLevel()}@else Not on file@endif</td></tr>
                <tr><th scope="row">Status</th><td>${student.statusLabel()}</td></tr>
                <tr><th scope="row">SIS ID</th><td class="b3c-num"><span data-pii-blur>${student.sisId()}</span></td></tr>
                <tr><th scope="row">UIC</th><td class="b3c-num">@if (student.uic() != null)<span data-pii-blur>${student.uic()}</span>@else Not on file@endif</td></tr>
                <tr><th scope="row">Preferred first name</th><td>@if (student.preferredFirstName() != null)<span data-pii-blur>${student.preferredFirstName()}</span>@else Not on file@endif</td></tr>
                <tr><th scope="row">Guardian phone</th><td class="b3c-num"><span data-pii-blur>Not on file</span></td></tr>
            </tbody>
        </table>
        <p class="b3c-note">The other record sections arrive in later milestones.</p>
    `,
    rail = @`
        <button type="button" class="b3c-primary" disabled>Edit Student</button>
        <h2 class="b3c-act-head">Record Actions</h2>
        <ul class="b3c-act-list">
            <li><span class="b3c-act-link" aria-disabled="true">Log Absence / Excuse</span></li>
            <li><span class="b3c-act-link" aria-disabled="true">Transfer / Withdraw</span></li>
            <li><span class="b3c-act-link" aria-disabled="true">Edit Schedule</span></li>
            <li><span class="b3c-act-link" aria-disabled="true">Print Transcript PDF</span></li>
        </ul>
        <h2 class="b3c-act-head">Tools</h2>
        <ul class="b3c-act-list">
            <li><span class="b3c-act-link" aria-disabled="true">Ask AI (Scoped)</span></li>
            <li><span class="b3c-act-link" aria-disabled="true">Copy TSV Row</span></li>
        </ul>
    `
)
