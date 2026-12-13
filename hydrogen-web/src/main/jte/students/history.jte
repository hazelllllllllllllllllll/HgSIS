@import org.hydrogen.domain.enrollment.HistoryPage
@import org.hydrogen.web.students.StudentFrame
@param StudentFrame frame
@param HistoryPage page
@param boolean firstPage
@template.students.frame(
    frame = frame,
    main = @`
        <div class="b3c-sec-head"><span>Change History</span><span class="b3c-sec-meta">Newest first · who changed what</span></div>
        @if(page.events().isEmpty())
            <p class="b3c-note">Nothing has been changed on this record yet.</p>
        @else
            @for (var event : page.events())
                <article class="sx-event">
                    <div class="sx-event-when">${event.changedAt().toString().replace('T', ' ')}</div>
                    <div><span data-pii-blur>${event.summary()}</span></div>
                    <div class="sx-event-detail"><span data-pii-blur>${event.detail()}</span></div>
                </article>
            @endfor
            @if(page.hasMore())
                <p class="sx-pager"><a href="${frame.href("history")}${frame.q().isEmpty() ? "?" : "&"}before=${page.nextBefore()}" rel="next">Older changes ›</a></p>
            @endif
            @if(!firstPage)
                <p class="sx-pager"><a href="${frame.href("history")}">‹ Back to the newest</a></p>
            @endif
        @endif
    `,
    rail = @`
        <a class="b3c-primary sx-rail-primary" href="${frame.href("record")}">Back to Record</a>
        <h2 class="b3c-act-head">About this list</h2>
        <p class="sx-hint">Changes to the student, enrollments, guardians, emergency contacts and household. Nothing here can be edited.</p>
    `
)
