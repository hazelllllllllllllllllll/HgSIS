@import org.hydrogen.web.home.HomeLabels
@import org.hydrogen.web.home.HomePage
@param HomePage page
@template.layout.b3c_shell(
    pageTitle = "Home",
    districtName = page.districtName(),
    schoolName = "My schools",
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.showDismissed() ? "/home?showDismissed=true" : "/home",
    activeModule = "Home",
    stepper = @`<span class="b3c-list-meta"><b>${page.todos().openCount()}</b> to do</span>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><span class="b3c-tree-item is-active" aria-current="page">Home</span></li>
            @if(page.teacher() != null)
                <li><a class="b3c-tree-item" href="#teacher-now">My classes today</a></li>
            @endif
            @if(page.staff() != null)
                <li><a class="b3c-tree-item" href="#staff-today">Today at school</a></li>
            @endif
            <li><a class="b3c-tree-item" href="#todos">To do</a></li>
            @if(page.canViewStudents())
                <li><a class="b3c-tree-item" href="/students">Students</a></li>
            @endif
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
        <div class="b3c-sec-head"><span>${page.greeting()}</span><span class="b3c-sec-meta">${page.districtName()}</span></div>
        @if(!page.notice().isEmpty())
            <p class="sx-notice" role="status">${page.notice()}</p>
        @endif
        @if(page.isEmpty())
            <p class="b3c-note">Nothing to show yet. Home lists your classes and To-Dos once you hold a role at a school.</p>
        @endif

        @if(page.teacher() != null)
            <section id="teacher-now" aria-labelledby="teacher-now-title">
                <div class="b3c-sec-head"><span id="teacher-now-title">@template.layout.icon(name = "schedule")My classes today</span><span class="b3c-sec-meta">${HomeLabels.dayState(page.teacher().state())}@if(!page.teacher().dayLabel().isEmpty()) · ${page.teacher().dayLabel()}@endif · ${page.teacher().date().toString()}</span></div>
                @if(page.teacher().isEmpty())
                    <p class="b3c-note">You have no classes today.</p>
                @else
                    <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <caption class="b3c-sr-only">My classes today</caption>
                        <thead>
                            <tr><th scope="col">Class</th><th scope="col">Period</th><th scope="col">Time</th><th scope="col">Status</th><th scope="col">Students</th><th scope="col">Attendance</th><th scope="col">Action</th></tr>
                        </thead>
                        <tbody>
                            @for (var slot : page.teacher().slots())
                                <tr aria-current="${slot.state().name().equals("NOW") ? "true" : "false"}">
                                    <th scope="row">${slot.courseTitle()} <span class="b3c-num">${slot.sectionNumber()}</span>@if(slot.room() != null) · Room ${slot.room()}@endif</th>
                                    <td>@if(slot.periodCode() != null)${slot.periodCode()}@else All day@endif</td>
                                    <td class="b3c-num">${HomeLabels.times(slot)}</td>
                                    <td><strong>${HomeLabels.slotState(slot.state())}</strong></td>
                                    <td class="b3c-num">${slot.rosterCount()}</td>
                                    <td>${HomeLabels.attendance(slot)}</td>
                                    <td>@if(slot.attendanceHref() != null)<a class="sx-button" href="${slot.attendanceHref()}">@template.layout.icon(name = "fact_check")@if(slot.attendanceSubmitted())Review attendance@else Take attendance@endif</a>@endif</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                    </div>
                @endif
            </section>
        @endif

        @if(page.staff() != null)
            <section id="staff-today" aria-labelledby="staff-today-title">
                <div class="b3c-sec-head"><span id="staff-today-title">@template.layout.icon(name = "school")Today at school</span><span class="b3c-sec-meta">@if(page.staff().districtWide())All schools@else@for (var name : page.staff().schoolNames())${name} @endfor@endif · ${page.staff().date().toString()}</span></div>
                <table class="b3c-table">
                    <caption class="b3c-sr-only">Today at school</caption>
                    <tbody>
                        <tr><th scope="row">Enrolled students</th><td class="b3c-num">${page.staff().activeStudents()}</td></tr>
                        <tr><th scope="row">Attendance submitted</th><td class="b3c-num">${page.staff().classesSubmitted()} of ${page.staff().classesExpected()} classes (${HomeLabels.percent(page.staff().submissionPercent())})</td></tr>
                        <tr><th scope="row">Absence excuses waiting for review</th><td class="b3c-num">${page.staff().pendingExcuses()}</td></tr>
                        <tr><th scope="row">Students absent today with no excuse</th><td class="b3c-num">${page.staff().unexcusedToday()}</td></tr>
                        <tr><th scope="row">Students with no state student ID</th><td class="b3c-num">${page.staff().missingStateIds()}</td></tr>
                    </tbody>
                </table>
                @if(page.staff().unsubmittedTotal() > 0)
                    <div class="b3c-sec-head"><span>Classes that have not submitted attendance</span><span class="b3c-sec-meta">${page.staff().unsubmittedTotal()} in all</span></div>
                    <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <caption class="b3c-sr-only">Classes that have not submitted attendance</caption>
                        <thead>
                            <tr><th scope="col">Class</th><th scope="col">Period</th><th scope="col">Teacher</th><th scope="col">Action</th></tr>
                        </thead>
                        <tbody>
                            @for (var roster : page.staff().unsubmitted())
                                <tr>
                                    <th scope="row">${roster.courseTitle()} <span class="b3c-num">${roster.sectionNumber()}</span></th>
                                    <td>@if(roster.periodCode() != null)${roster.periodCode()}@else All day@endif</td>
                                    <td>${roster.teachers()}</td>
                                    <td>@if(roster.href() != null)<a class="sx-button sx-button-quiet" href="${roster.href()}">Open roll</a>@endif</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                    </div>
                @endif
            </section>
        @endif

        <section id="todos" aria-labelledby="todos-title">
            <div class="b3c-sec-head"><span id="todos-title">@template.layout.icon(name = "task_alt")To do</span><span class="b3c-sec-meta">${page.todos().openCount()} open@if(page.todos().dismissedCount() > 0 && !page.showDismissed()) · <a class="sx-button sx-button-quiet" href="/home?showDismissed=true">Show ${page.todos().dismissedCount()} hidden</a>@endif@if(page.showDismissed()) · <a class="sx-button sx-button-quiet" href="/home">Hide dismissed</a>@endif</span></div>
            @if(!page.hasTodos())
                <p class="b3c-note">Nothing needs your attention right now.</p>
            @else
                <div class="sx-table-wrap">
                <table class="b3c-table">
                    <caption class="b3c-sr-only">To do</caption>
                    <thead>
                        <tr><th scope="col">Priority</th><th scope="col">To do</th><th scope="col">Where</th><th scope="col">Count</th><th scope="col">Action</th></tr>
                    </thead>
                    <tbody>
                        @for (var item : page.todos().items())
                            <tr>
                                <td><span class="${HomeLabels.flagClass(item.severity())}">${item.severity().label()}</span></td>
                                <th scope="row">${item.title()}<br><span class="sx-hint">${item.description()}</span>@if(item.dismissed()) <strong>(@if(item.snoozedUntil() != null)Snoozed until ${HomeLabels.snoozedUntil(item.snoozedUntil(), page.timeZone())}@else Hidden@endif)</strong>@endif</th>
                                <td>${item.schoolName()}</td>
                                <td class="b3c-num">${item.count()}</td>
                                <td>
                                    @if(item.dismissed())
                                        <form class="sx-inline" method="post" action="/home/todos/${item.key()}/restore">
                                            @template.layout.csrf()
                                            <button type="submit" class="sx-button sx-button-quiet">Restore</button>
                                        </form>
                                    @else
                                        @if(item.href() != null)<a class="sx-button" href="${item.href()}">Open</a>@endif
                                        @if(item.canSnooze())
                                            <form class="sx-inline" method="post" action="/home/todos/${item.key()}/dismiss">
                                                @template.layout.csrf()
                                                <input type="hidden" name="snooze" value="true">
                                                <button type="submit" class="sx-button sx-button-quiet">Snooze 24 hours</button>
                                            </form>
                                        @endif
                                        <form class="sx-inline" method="post" action="/home/todos/${item.key()}/dismiss">
                                            @template.layout.csrf()
                                            <input type="hidden" name="snooze" value="false">
                                            <button type="submit" class="sx-button sx-button-quiet">Dismiss</button>
                                        </form>
                                    @endif
                                </td>
                            </tr>
                        @endfor
                    </tbody>
                </table>
                </div>
            @endif
            @if(!page.todos().skippedRules().isEmpty())
                <p class="sx-warn" role="status">${page.todos().skippedRules().size()} installed check(s) could not run and were skipped.</p>
            @endif
        </section>
        </div>
    `,
    rail = @`
        <h2 class="b3c-act-head">Go to</h2>
        <ul class="b3c-act-list">
            @if(page.canViewStudents())
                <li><a class="b3c-act-link" href="/students">Students</a></li>
            @endif
            @if(page.hasTodos() || page.todos().dismissedCount() > 0)
                <li><a class="b3c-act-link" href="#todos">To do</a></li>
            @endif
        </ul>
    `
)
