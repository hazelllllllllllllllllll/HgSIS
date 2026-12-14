@import gg.jte.Content
@import org.hydrogen.web.students.StudentFrame
@param StudentFrame frame
@param Content main
@param boolean editing = false
@param Content rail = null
!{String qSuffix = frame.q().isEmpty() ? "" : "?q=" + java.net.URLEncoder.encode(frame.q(), java.nio.charset.StandardCharsets.UTF_8);}
<%-- Every page of one student's record: the page header with the Working List stepper, then the student header
     (one block, the same on every page), then the record's sections as lower-case pivots, then the page. The old
     record tree and action rail are gone: the pivots are the sections, and the header holds the actions. --%>
@template.layout.b3c_shell(
    pageTitle = "Student record · " + frame.tabTitle(),
    districtName = frame.districtName(),
    schoolName = frame.student().schoolName(),
    privacyBlurred = frame.privacyBlurred(),
    currentPath = frame.currentPath(),
    activeModule = "Students",
    stepper = @`
        @if(frame.steps())
            <span class="b3c-list-meta">Student <b class="b3c-num">${frame.neighbors().position()}</b> of <b class="b3c-num">${frame.neighbors().total()}</b></span>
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
    recordHeader = @`
        @template.layout.student_header(
            displayName = frame.student().displayName(),
            generationCode = frame.student().generationCode(),
            sisId = frame.student().sisId(),
            stateId = frame.student().stateStudentId(),
            gradeLevel = frame.student().gradeLevel(),
            schoolName = frame.student().schoolName(),
            status = frame.student().status(),
            statusLabel = frame.student().statusLabel(),
            preferredName = frame.student().preferredFirstName(),
            compact = frame.tab().equals("history"),
            actions = @`@template.layout.student_actions(studentId = frame.student().id(), qSuffix = qSuffix, canEdit = frame.canEdit(), editing = editing)`
        )
    `,
    pivots = @`@template.layout.student_pivots(studentId = frame.student().id(), qSuffix = qSuffix, current = frame.tab())`,
    rail = rail,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
        @if(frame.notice() != null)
            <p class="sx-notice" role="status">${frame.notice()}</p>
        @endif
        ${main}
        </div>
    `)
