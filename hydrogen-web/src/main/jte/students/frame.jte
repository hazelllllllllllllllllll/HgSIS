@import gg.jte.Content
@import org.hydrogen.web.students.StudentFrame
@param StudentFrame frame
@param Content main
@param Content rail
@template.layout.b3c_shell(
    pageTitle = "Student record · " + frame.tabTitle(),
    districtName = frame.districtName(),
    schoolName = frame.student().schoolName(),
    privacyBlurred = frame.privacyBlurred(),
    currentPath = frame.currentPath(),
    activeModule = "Students",
    stepper = @`
        @if(frame.steps())
            <span class="b3c-list-meta">Student <b>${frame.neighbors().position()}</b> of <b>${frame.neighbors().total()}</b></span>
            @if (frame.neighbors().previousId() != null)
                <a class="b3c-step" href="${frame.hrefFor(frame.neighbors().previousId(), frame.tab())}" rel="prev">‹ Prev</a>
            @else
                <span class="b3c-step" aria-disabled="true">‹ Prev</span>
            @endif
            @if (frame.neighbors().nextId() != null)
                <a class="b3c-step" href="${frame.hrefFor(frame.neighbors().nextId(), frame.tab())}" rel="next">Next ›</a>
            @else
                <span class="b3c-step" aria-disabled="true">Next ›</span>
            @endif
        @else
            <a class="b3c-step" href="${frame.listHref()}">‹ Student list</a>
        @endif
    `,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item@if(frame.tab().equals("record")) is-active@endif" href="${frame.href("record")}" aria-current="${frame.tab().equals("record") ? "page" : null}">General / Summary</a></li>
            <li><a class="b3c-tree-item@if(frame.tab().equals("guardians")) is-active@endif" href="${frame.href("guardians")}" aria-current="${frame.tab().equals("guardians") ? "page" : null}">Family &amp; Contacts</a></li>
            <li><a class="b3c-tree-item@if(frame.tab().equals("enrollments")) is-active@endif" href="${frame.href("enrollments")}" aria-current="${frame.tab().equals("enrollments") ? "page" : null}">Enrollment &amp; FTE</a></li>
            <li><a class="b3c-tree-item@if(frame.tab().equals("schedule")) is-active@endif" href="${frame.href("schedule")}" aria-current="${frame.tab().equals("schedule") ? "page" : null}">Schedule</a></li>
            <li><a class="b3c-tree-item@if(frame.tab().equals("attendance")) is-active@endif" href="${frame.href("attendance")}" aria-current="${frame.tab().equals("attendance") ? "page" : null}">Attendance</a></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Current Grades</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Transcript</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">IEP / 504 Plan</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Outreach Log</span></li>
            <li><a class="b3c-tree-item@if(frame.tab().equals("history")) is-active@endif" href="${frame.href("history")}" aria-current="${frame.tab().equals("history") ? "page" : null}">Change History</a></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
        @template.layout.student_header(
            displayName = frame.student().displayName(),
            generationCode = frame.student().generationCode(),
            sisId = frame.student().sisId(),
            stateId = frame.student().stateStudentId(),
            gradeLevel = frame.student().gradeLevel(),
            schoolName = frame.student().schoolName(),
            status = frame.student().status(),
            statusLabel = frame.student().statusLabel()
        )
        @if(frame.notice() != null)
            <p class="sx-notice" role="status">${frame.notice()}</p>
        @endif
        ${main}
        </div>
    `,
    rail = rail)
