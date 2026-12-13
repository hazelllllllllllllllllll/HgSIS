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
            <li><span class="b3c-tree-item" aria-disabled="true">Schedule</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Attendance</span></li>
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
        <section class="b3c-strip" aria-label="Student">
            <div class="b3c-photo" aria-hidden="true">
                <svg viewBox="0 0 24 24" focusable="false"><circle cx="12" cy="8" r="4"/><path d="M4 21c0-4 3.6-7 8-7s8 3 8 7z"/></svg>
            </div>
            <div class="b3c-strip-text">
                <h1 class="b3c-name"><span data-pii-blur>${frame.student().displayName()}</span>@if(frame.student().generationCode() != null) <span data-pii-blur>${frame.student().generationCode()}</span>@endif</h1>
                <p class="b3c-ids">
                    ID <span class="b3c-num" data-pii-blur>${frame.student().sisId()}</span>
                    · State ID @if (frame.student().stateStudentId() != null)<span class="b3c-num" data-pii-blur>${frame.student().stateStudentId()}</span>@else Not on file@endif
                    · @if (frame.student().gradeLevel() != null)Grade <span class="b3c-num">${frame.student().gradeLevel()}</span>@else Grade not on file@endif
                </p>
                <p class="b3c-ids">Home: ${frame.student().schoolName()}</p>
            </div>
            <div class="b3c-flags">
                <span class="b3c-flag@if (!"active".equalsIgnoreCase(frame.student().status())) b3c-flag-warn@endif"><span class="b3c-dot" aria-hidden="true"></span>${frame.student().statusLabel()}</span>
            </div>
        </section>
        @if(frame.notice() != null)
            <p class="sx-notice" role="status">${frame.notice()}</p>
        @endif
        ${main}
        </div>
    `,
    rail = rail)
