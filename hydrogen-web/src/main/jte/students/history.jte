@import org.hydrogen.domain.enrollment.HistoryPage
@import org.hydrogen.web.students.StudentFrame
@param StudentFrame frame
@param HistoryPage page
@param boolean firstPage
@template.students.frame(
    frame = frame,
    main = @`
        <section class="b3c-box" aria-labelledby="history-heading">
        <div class="b3c-box__head"><h2 class="b3c-box__title" id="history-heading">Change History</h2><span class="b3c-box__meta">Newest first · who changed what</span></div>
        @if(page.events().isEmpty())
            <p class="b3c-note">Nothing has been changed on this record yet.</p>
        @else
            @for (var event : page.events())
                <article class="sx-event">
                    <div class="sx-event-when b3c-num">${event.changedAt().toString().replace('T', ' ')}</div>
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
        </section>
    `
)
