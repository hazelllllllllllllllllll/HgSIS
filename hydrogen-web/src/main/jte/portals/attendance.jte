@import org.hydrogen.domain.portals.PortalAccessService.StudentPortalView
@import org.hydrogen.domain.portals.PortalAccessService.ViewerRole
@import org.hydrogen.domain.transportation.DailyDismissalModels.PortalDismissalView
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param StudentPortalView view
@param PortalChromeModel portalChrome = null
@param PortalDismissalView dismissalSummary = null
@template.layout.portal_shell(
    pageTitle = (view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal") + " · Attendance",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal",
    studentViewer = view.access().viewerRole() == ViewerRole.STUDENT,
    main = @`
        !{boolean isStudent = view.access().viewerRole() == ViewerRole.STUDENT;}
        @template.portals.nav(
            studentId = view.studentId(),
            studentDisplayName = view.studentDisplayName(),
            gradeLevel = view.gradeLevel(),
            schoolName = view.schoolName(),
            sisId = view.sisId(),
            activeTab = "attendance",
            portalChrome = portalChrome
        )

        <nav class="pt-subtabs" aria-label="Attendance and dismissal sections">
            <a class="app-button app-button--main" href="/portal/students/${view.studentId()}/attendance" aria-current="page">
                @template.layout.icon(name = "event_available")Attendance
            </a>
            @if (dismissalSummary != null)
                <a class="app-button app-button--standard" href="/portal/students/${view.studentId()}/dismissal">
                    @template.layout.icon(name = "route")Daily Dismissal
                </a>
            @endif
        </nav>

        @if (view.access().canViewAttendance() && view.attendance() != null)
            !{var att = view.attendance();}
            <section aria-labelledby="attendance-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="attendance-title">${isStudent ? "Your attendance" : "Attendance summary"}</h2>
                    <span class="b3c-box__meta b3c-num">${att.daysRecorded()} school ${att.daysRecorded() == 1 ? "day" : "days"} recorded</span>
                </div>
                <dl class="b3c-figures">
                    <div class="${att.daysAbsentUnexcused() > 0 ? "pt-fig--warn" : "pt-fig--ok"}">
                        <dt>Attendance rate</dt>
                        <dd class="b3c-num">${att.attendanceRatePercent().toPlainString()}%</dd>
                    </div>
                    <div class="pt-fig--ok">
                        <dt>Present</dt>
                        <dd class="b3c-num">${att.daysPresent()}</dd>
                    </div>
                    <div>
                        <dt>Tardy</dt>
                        <dd class="b3c-num">${att.daysTardy()}</dd>
                    </div>
                    <div>
                        <dt>Half-day</dt>
                        <dd class="b3c-num">${att.daysHalfDay()}</dd>
                    </div>
                    <div class="${att.daysAbsentExcused() > 0 ? "pt-fig--warn" : ""}">
                        <dt>Excused absences</dt>
                        <dd class="b3c-num">${att.daysAbsentExcused()}</dd>
                    </div>
                    <div class="${att.daysAbsentUnexcused() > 0 ? "pt-fig--danger" : "pt-fig--ok"}">
                        <dt>Unexcused absences</dt>
                        <dd class="b3c-num">${att.daysAbsentUnexcused()}</dd>
                    </div>
                </dl>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="recent-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="recent-title">Recent days</h2>
                </div>
                @if (att.recentDays().isEmpty())
                    <p class="b3c-box__empty">We haven't recorded any attendance days for this school year yet.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide pt-stack">
                            <caption class="b3c-sr-only">Recent attendance days</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Date</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__num">Time attended</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var day : att.recentDays())
                                    <tr>
                                        <td class="b3c-num" data-label="Date">${day.date().toString()}</td>
                                        <td data-label="Status">
                                            <span class="b3c-chip${day.dailyStatus().startsWith("absent") ? " b3c-chip--warn" : ("present".equals(day.dailyStatus()) ? " b3c-chip--ok" : "")}">${day.dailyStatus()}</span>
                                        </td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Time attended">${day.minutesPresent()} of ${day.minutesScheduled()} min</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        @else
            <section class="b3c-box">
                <p class="b3c-note">Attendance visibility is not enabled on this portal link.</p>
            </section>
        @endif

        @if (dismissalSummary != null)
            <section class="b3c-box" aria-labelledby="att-dismissal-title">
                <div class="pt-strip-bar">
                    <div class="pt-strip-bar__info">
                        @template.layout.icon(name = "route")
                        <div>
                            <h2 class="b3c-box__title" id="att-dismissal-title">Today's dismissal: ${dismissalSummary.todayPlan().resolvedModeLabel()}</h2>
                            <p class="b3c-quiet">
                                @if (dismissalSummary.canSubmitChange())
                                    Dismissal changes open until <span class="b3c-num">${dismissalSummary.cutoff().cutoffTimeLabel()}</span>
                                @else
                                    Dismissal changes are closed for today
                                @endif
                            </p>
                        </div>
                    </div>
                    <a class="app-button app-button--standard" href="/portal/students/${view.studentId()}/dismissal">Open daily dismissal</a>
                </div>
            </section>
        @endif
    `
)
