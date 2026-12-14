@import org.hydrogen.web.home.HomeLabels
@import org.hydrogen.web.home.HomePage
@param HomePage page
!{var teacher = page.teacher();}
!{var staff = page.staff();}
!{var focus = teacher == null ? null : teacher.focus();}
!{var dateFormat = java.time.format.DateTimeFormatter.ofPattern("EEEE, MMMM d", java.util.Locale.US);}
!{String dateLine = teacher != null ? dateFormat.format(teacher.date()) + (teacher.dayLabel().isEmpty() ? "" : " · " + teacher.dayLabel()) : staff != null ? dateFormat.format(staff.date()) : null;}
!{String scopeLine = staff == null ? "My classes" : staff.districtWide() ? "All schools" : String.join(", ", staff.schoolNames());}
<%-- Smart Home on the design system's Home rules (ui/sis.css): a greeting line, then the one filled card beside the
     burnt-orange To do panel. Teachers get the Happening now card (the class, its room and roster, and the
     take-attendance button), staff get the Today card (a sentence, four linked figures, two actions). The page prints
     counts and class names only, never a student's name: Home can be on a classroom screen. --%>
@template.layout.b3c_shell(
    pageTitle = "Home",
    districtName = page.districtName(),
    schoolName = "My schools",
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.showDismissed() ? "/home?showDismissed=true" : "/home",
    activeModule = "Home",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${page.todos().openCount()}</b> to do</span>`,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sis-home">
        <div class="sis-home-banner">
            <h1 class="sis-home-banner__greeting">${page.greeting()}</h1>
            @if(dateLine != null)<p class="sis-home-banner__date">${dateLine} · ${scopeLine}</p>@endif
        </div>
        @if(!page.notice().isEmpty())
            <p class="sx-notice" role="status">${page.notice()}</p>
        @endif
        @if(page.isEmpty())
            <section class="b3c-box b3c-box--flush" aria-label="Getting started">
                <div class="b3c-box__head"><h2 class="b3c-box__title">Getting started</h2></div>
                <p class="b3c-box__empty">Nothing to show yet. Home lists your classes and To-Dos once you hold a role at a school.</p>
            </section>
        @endif

        <div class="sis-home-grid ${teacher != null ? "sis-home-grid--teacher" : "sis-home-grid--staff"}">
            @if(teacher != null)
                @if(focus != null)
                    <section class="sis-hero sis-hero--now sis-hero--accent" aria-label="Right now">
                        <p class="sis-hero__kicker">${focus.state().name().equals("NOW") ? "Happening now" : "Up next"}@if(focus.periodName() != null) · ${focus.periodName()}@elseif(focus.periodCode() != null) · ${focus.periodCode()}@endif</p>
                        <h2 class="sis-hero__title">${focus.courseTitle()}</h2>
                        <p class="sis-hero__meta">@if(focus.room() != null)Room ${focus.room()} · @endif<span class="b3c-num">${HomeLabels.times(focus)}</span> · <span class="b3c-num">${focus.rosterCount()}</span> students</p>
                        @if(focus.takesAttendance())
                            <p class="sis-hero__status">${focus.attendanceSubmitted() ? "Attendance submitted" : "Attendance not taken"}</p>
                        @endif
                        @if(focus.attendanceHref() != null)
                            <div class="sis-hero__actions">
                                <a class="sis-hero-btn sis-hero-btn--primary" href="${focus.attendanceHref()}">${focus.attendanceSubmitted() ? "Review attendance" : "Take attendance"}</a>
                            </div>
                        @endif
                    </section>
                @else
                    <section class="sis-hero sis-hero--calm" aria-label="Right now">
                        <p class="sis-hero__kicker">${HomeLabels.dayState(teacher.state())}</p>
                        <h2 class="sis-hero__title">@if(teacher.isEmpty())No classes today@else Nothing more to take today@endif</h2>
                    </section>
                @endif
            @elseif(staff != null)
                <section id="staff-today" class="sis-hero sis-hero--today sis-hero--accent" aria-label="Today summary">
                    <p class="sis-hero__kicker">Today at school</p>
                    <h2 class="sis-hero__title">@if(staff.classesExpected() == 0)No classes are meeting today@elseif(staff.unsubmittedTotal() == 0)Every class has submitted attendance@elseif(staff.unsubmittedTotal() == 1)1 class still owes attendance@else${staff.unsubmittedTotal()} classes still owe attendance@endif</h2>
                    <div class="sis-today-stats">
                        @if(page.canViewStudents())
                            <a class="sis-today-stat sis-today-stat--link" href="/students"><strong class="sis-today-stat__value b3c-num">${staff.activeStudents()}</strong><span class="sis-today-stat__label">Enrolled students</span></a>
                        @else
                            <div class="sis-today-stat"><strong class="sis-today-stat__value b3c-num">${staff.activeStudents()}</strong><span class="sis-today-stat__label">Enrolled students</span></div>
                        @endif
                        <a class="sis-today-stat sis-today-stat--link" href="/attendance/clerk"><strong class="sis-today-stat__value b3c-num">${staff.classesSubmitted()} of ${staff.classesExpected()}</strong><span class="sis-today-stat__label">Classes submitted</span><span class="sis-today-stat__detail b3c-num">${HomeLabels.percent(staff.submissionPercent())}</span></a>
                        <a class="sis-today-stat sis-today-stat--link" href="/attendance/excuses"><strong class="sis-today-stat__value b3c-num">${staff.pendingExcuses()}</strong><span class="sis-today-stat__label">Excuses to review</span></a>
                        <a class="sis-today-stat sis-today-stat--link" href="/attendance/clerk"><strong class="sis-today-stat__value b3c-num">${staff.unexcusedToday()}</strong><span class="sis-today-stat__label">Absent, no excuse</span></a>
                    </div>
                    <div class="sis-hero__actions">
                        <a class="sis-hero-btn sis-hero-btn--primary" href="/attendance/clerk">Open the attendance desk</a>
                        @if(staff.pendingExcuses() > 0)<a class="sis-hero-btn sis-hero-btn--ghost" href="/attendance/excuses">Review excuses</a>@endif
                    </div>
                </section>
            @else
                <section class="sis-hero sis-hero--calm" aria-label="Today">
                    <p class="sis-hero__kicker">Today</p>
                    <h2 class="sis-hero__title">Welcome to Hydrogen</h2>
                </section>
            @endif

            <section id="todos" class="sis-todo-panel" aria-labelledby="todos-title">
                <div class="sis-todo-panel__head">
                    <h2 class="sis-todo-panel__heading" id="todos-title">To do</h2>
                    <div class="sis-todo-panel__meta"><span class="sis-todo-panel__count b3c-num">${page.todos().openCount()} open</span>@if(page.todos().dismissedCount() > 0 && !page.showDismissed())<a class="sis-todo-panel__toggle" href="/home?showDismissed=true">Show <span class="b3c-num">${page.todos().dismissedCount()}</span> hidden</a>@endif@if(page.showDismissed())<a class="sis-todo-panel__toggle" href="/home">Hide dismissed</a>@endif</div>
                </div>
                <div class="sis-todo-panel__body">
                    @if(!page.hasTodos())
                        <p class="sis-todo-empty">Nothing needs your attention right now.</p>
                    @else
                        <ul class="sis-todo-list">
                            @for (var item : page.todos().items())
                                <li class="sis-todo-row${item.dismissed() ? " sis-todo-row--hidden" : ""}" data-count="${item.count()}">
                                    <div class="sis-todo-row__main">
                                        <span class="sis-todo-marker sis-todo-marker--due b3c-num" role="img" aria-label="${item.severity().label()}: ${item.count()}">${item.count()}</span>
                                        <div class="sis-todo-row__text">
                                            <strong class="sis-todo-row__title">${item.title()}</strong>
                                            <span class="sis-todo-row__subtitle"><span class="sis-todo-row__severity">${item.severity().label()}</span> · ${item.schoolName()}@if(!item.description().isEmpty()) · ${item.description()}@endif@if(item.dismissed()) · <strong>@if(item.snoozedUntil() != null)Snoozed until ${HomeLabels.snoozedUntil(item.snoozedUntil(), page.timeZone())}@else Hidden@endif</strong>@endif</span>
                                        </div>
                                        @if(!item.dismissed() && item.href() != null)
                                            <a class="sis-todo-go ${item == page.todos().items().get(0) ? "sis-todo-go--solid" : "sis-todo-go--outlined"}" href="${item.href()}">Open</a>
                                        @endif
                                    </div>
                                    <div class="sis-todo-row__foot">
                                        @if(item.dismissed())
                                            <form class="sx-inline" method="post" action="/home/todos/${item.key()}/restore">
                                                @template.layout.csrf()
                                                <button type="submit" class="sis-todo-control">Restore</button>
                                            </form>
                                        @else
                                            @if(item.canSnooze())
                                                <form class="sx-inline" method="post" action="/home/todos/${item.key()}/dismiss">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="snooze" value="true">
                                                    <button type="submit" class="sis-todo-control">Snooze 24 hours</button>
                                                </form>
                                            @endif
                                            <form class="sx-inline" method="post" action="/home/todos/${item.key()}/dismiss">
                                                @template.layout.csrf()
                                                <input type="hidden" name="snooze" value="false">
                                                <button type="submit" class="sis-todo-control">Dismiss</button>
                                            </form>
                                        @endif
                                    </div>
                                </li>
                            @endfor
                        </ul>
                    @endif
                    @if(!page.todos().skippedRules().isEmpty())
                        <p class="sx-warn" role="status">${page.todos().skippedRules().size()} installed check(s) could not run and were skipped.</p>
                    @endif
                </div>
            </section>
        </div>

        @if(teacher != null && staff != null)
            <section id="staff-today" class="sis-hero sis-hero--calm" aria-label="Today summary">
                <p class="sis-hero__kicker">Today at school</p>
                <h2 class="sis-hero__title">@if(staff.unsubmittedTotal() == 0)Every class has submitted attendance@else${staff.unsubmittedTotal()} classes still owe attendance@endif</h2>
                <div class="sis-hero__actions"><a class="sis-hero-btn sis-hero-btn--calm-primary" href="/attendance/clerk">Open the attendance desk</a></div>
            </section>
        @endif

        @if(teacher != null && !teacher.isEmpty())
            <section class="sis-day-strip-block" aria-label="Today's schedule">
                <div class="sis-day-strip">
                    @for (var slot : teacher.slots())
                        @if(slot.attendanceHref() != null)
                            <a class="sis-day-slot${slot.state().name().equals("NOW") ? " sis-day-slot--now" : slot.state().name().equals("DONE") ? " sis-day-slot--done" : ""}" href="${slot.attendanceHref()}" aria-current="${slot.state().name().equals("NOW") ? "true" : null}"><span class="sis-day-slot__head"><strong class="sis-day-slot__code">@if(slot.periodCode() != null)${slot.periodCode()}@else All day@endif</strong></span><span class="sis-day-slot__detail">${slot.courseTitle()}@if(slot.room() != null) · ${slot.room()}@endif</span></a>
                        @else
                            <div class="sis-day-slot"><span class="sis-day-slot__head"><strong class="sis-day-slot__code">@if(slot.periodCode() != null)${slot.periodCode()}@else All day@endif</strong></span><span class="sis-day-slot__detail">${slot.courseTitle()}@if(slot.room() != null) · ${slot.room()}@endif</span></div>
                        @endif
                    @endfor
                </div>
            </section>
        @endif

        @if(teacher != null)
            <section id="teacher-now" class="b3c-box b3c-box--flush" aria-labelledby="teacher-now-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="teacher-now-title">My classes today</h2><span class="b3c-box__meta">${HomeLabels.dayState(teacher.state())}</span></div>
                @if(teacher.isEmpty())
                    <p class="b3c-box__empty">You have no classes today.</p>
                @else
                    <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">My classes today</caption>
                        <thead>
                            <tr><th scope="col">Class</th><th scope="col">Period</th><th scope="col">Time</th><th scope="col">Status</th><th scope="col" class="b3c-table-wide__num">Students</th><th scope="col">Attendance</th><th scope="col"><span class="b3c-sr-only">Action</span></th></tr>
                        </thead>
                        <tbody>
                            @for (var slot : teacher.slots())
                                <tr aria-current="${slot.state().name().equals("NOW") ? "true" : "false"}">
                                    <th scope="row">${slot.courseTitle()} <span class="b3c-num">${slot.sectionNumber()}</span>@if(slot.room() != null) <span class="b3c-quiet">· Room ${slot.room()}</span>@endif</th>
                                    <td>@if(slot.periodCode() != null)${slot.periodCode()}@else All day@endif</td>
                                    <td class="b3c-num">${HomeLabels.times(slot)}</td>
                                    <td><strong>${HomeLabels.slotState(slot.state())}</strong></td>
                                    <td class="b3c-table-wide__num b3c-num">${slot.rosterCount()}</td>
                                    <td>${HomeLabels.attendance(slot)}</td>
                                    <td class="b3c-table-wide__actions">@if(slot.attendanceHref() != null)<a href="${slot.attendanceHref()}">@if(slot.attendanceSubmitted())Review attendance@else Take attendance@endif</a>@endif</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                    </div>
                @endif
            </section>
        @endif

        @if(staff != null && staff.unsubmittedTotal() > 0)
            <section class="b3c-box b3c-box--flush" aria-labelledby="unsubmitted-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="unsubmitted-title">Classes that have not submitted attendance</h2><span class="b3c-box__meta"><span class="b3c-num">${staff.classesSubmitted()}</span> of <span class="b3c-num">${staff.classesExpected()}</span> classes have submitted</span></div>
                <div class="b3c-box__scroll">
                <table class="b3c-table-wide">
                    <caption class="b3c-sr-only">Classes that have not submitted attendance</caption>
                    <thead>
                        <tr><th scope="col">Class</th><th scope="col">Period</th><th scope="col">Teacher</th><th scope="col"><span class="b3c-sr-only">Action</span></th></tr>
                    </thead>
                    <tbody>
                        @for (var roster : staff.unsubmitted())
                            <tr>
                                <th scope="row">${roster.courseTitle()} <span class="b3c-num">${roster.sectionNumber()}</span></th>
                                <td>@if(roster.periodCode() != null)${roster.periodCode()}@else All day@endif</td>
                                <td>${roster.teachers()}</td>
                                <td class="b3c-table-wide__actions">@if(roster.href() != null)<a href="${roster.href()}">Open roll</a>@endif</td>
                            </tr>
                        @endfor
                    </tbody>
                </table>
                </div>
            </section>
        @endif
        </div>
    `
)
