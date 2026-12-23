@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.web.conferences.ConferenceWebSupport
@import org.hydrogen.web.conferences.ConferenceWebSupport.ConferenceAccess
@import org.hydrogen.web.conferences.ConferenceWebSupport.EventSummaryRow
@import org.hydrogen.web.conferences.ConferenceWebSupport.InterpreterQueueRow
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param ConferenceAccess access
@param List<EventSummaryRow> events
@param Long selectedEventId = null
@param String statusFilter = ""
@param List<InterpreterQueueRow> queueRows
@param int totalCount
@param long requestedCount
@param long assignedCount
@param long confirmedCount
@param String notice = null
@param String error = null
!{String schoolQuery = "?schoolId=" + selectedSchoolId;}
@template.layout.b3c_shell(
    pageTitle = "Conference Interpreter Queue",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Conferences",
    heading = "EL interpreter queue",
    stepper = @`<span class="b3c-list-meta">Time-ordered conference interpreter schedule · <b class="b3c-num">${queueRows.size()}</b> shown · <b class="b3c-num">${requestedCount}</b> awaiting assignment</span>`,
    headerActions = @`@if (access.canOpenEvents())<a class="app-button app-button--standard" href="/conferences${schoolQuery}">Conference events</a>@endif`,
    pivots = @`
        @if (access.canOpenEvents())
            @template.layout.pivot(label = "Conference events", href = "/conferences" + schoolQuery, current = false)
        @endif
        @template.layout.pivot(label = "Interpreter queue", href = "/conferences/interpreters" + schoolQuery, current = true)
    `,
    extraCss = "/css/students.css,/css/conferences.css",
    main = @`
        <div class="cf-page">
            @if (notice != null && !notice.isBlank())
                <div class="cf-banner cf-banner--ok" role="status">
                    <div class="cf-banner__body"><p class="cf-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="cf-banner cf-banner--danger" role="alert">
                    <div class="cf-banner__body"><p class="cf-banner__title">${error}</p></div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Interpreter queue summary">
                <div class="${requestedCount > 0 ? "cf-fig--warn" : "cf-fig--ok"}">
                    <dt>Awaiting assignment</dt>
                    <dd class="b3c-num">${requestedCount}</dd>
                    <dd class="cf-fig__sub">Requests needing an interpreter</dd>
                </div>
                <div class="cf-fig--accent">
                    <dt>Assigned</dt>
                    <dd class="b3c-num">${assignedCount}</dd>
                    <dd class="cf-fig__sub">Interpreter matched to slot</dd>
                </div>
                <div class="cf-fig--ok">
                    <dt>Confirmed</dt>
                    <dd class="b3c-num">${confirmedCount}</dd>
                    <dd class="cf-fig__sub">Ready for family arrival</dd>
                </div>
                <div class="cf-fig--indigo">
                    <dt>Total requests</dt>
                    <dd class="b3c-num">${totalCount}</dd>
                    <dd class="cf-fig__sub">Across ${schoolName} conferences</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/conferences/interpreters">
                @if (schools.size() > 1)
                    <div class="app-field cf-filter-field">
                        <label class="app-field__label" for="cf-interp-school">Building</label>
                        <select class="app-field__select" id="cf-interp-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @else
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                @endif

                <div class="app-field cf-filter-field">
                    <label class="app-field__label" for="cf-interp-event">Conference event</label>
                    <select class="app-field__select" id="cf-interp-event" name="eventId">
                        <option value="">All events</option>
                        @for (var ev : events)
                            <option value="${ev.id()}" selected="${selectedEventId != null && selectedEventId == ev.id()}">${ev.title()}</option>
                        @endfor
                    </select>
                </div>

                <div class="app-field cf-filter-field">
                    <label class="app-field__label" for="cf-interp-status">Assignment status</label>
                    <select class="app-field__select" id="cf-interp-status" name="status">
                        <option value="" selected="${statusFilter == null || statusFilter.isEmpty()}">All statuses</option>
                        <option value="requested" selected="${"requested".equals(statusFilter)}">Requested</option>
                        <option value="assigned" selected="${"assigned".equals(statusFilter)}">Assigned</option>
                        <option value="confirmed" selected="${"confirmed".equals(statusFilter)}">Confirmed</option>
                    </select>
                </div>

                <div class="cf-filter-actions">
                    <button type="submit" class="app-button app-button--standard">Filter queue</button>
                    @if (selectedEventId != null || (statusFilter != null && !statusFilter.isEmpty()))
                        <a class="app-button app-button--standard" href="/conferences/interpreters${schoolQuery}">Clear filter</a>
                    @endif
                </div>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="cf-interp-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cf-interp-table-title">Interpreter schedule for ${schoolName}</h2>
                    <span class="b3c-box__meta">Ordered chronologically by slot start</span>
                </div>
                @if (queueRows.isEmpty())
                    <p class="b3c-box__empty">We have no interpreter requests matching this filter right now.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Interpreter assignment queue">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Time-ordered parent-teacher conference interpreter requests and assignments</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Slot time</th>
                                    <th scope="col">Language</th>
                                    <th scope="col">Student &amp; guardian</th>
                                    <th scope="col">Teacher &amp; event</th>
                                    <th scope="col">Room &amp; mode</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__actions">Assign &amp; confirm</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : queueRows)
                                    <tr>
                                        <td class="b3c-num">
                                            <div class="cf-cell-stack">
                                                <strong>${ConferenceWebSupport.formatSlotDay(row.startsAt())}</strong>
                                                <span class="cf-cell-sub">${ConferenceWebSupport.formatTimeRange(row.startsAt(), row.endsAt())}</span>
                                            </div>
                                        </td>
                                        <td><strong>${row.interpreterLanguage()}</strong></td>
                                        <td>
                                            <div class="cf-cell-stack">
                                                <span>
                                                    <a href="/students/${row.studentId()}/record" data-pii-blur="true"><strong>${row.studentName()}</strong></a>
                                                    @if (row.studentSisId() != null && !row.studentSisId().isBlank())
                                                        <span class="b3c-quiet"> · <span class="b3c-num" data-pii-blur="true">${row.studentSisId()}</span></span>
                                                    @endif
                                                </span>
                                                @if (row.guardianName() != null && !row.guardianName().isBlank())
                                                    <span class="cf-cell-sub">Guardian: <span data-pii-blur="true">${row.guardianName()}</span></span>
                                                @endif
                                            </div>
                                        </td>
                                        <td>
                                            <div class="cf-cell-stack">
                                                <span>${row.teacherName()}</span>
                                                <span class="cf-cell-sub">${row.eventTitle()}</span>
                                            </div>
                                        </td>
                                        <td>
                                            <div class="cf-cell-stack">
                                                <span>${row.locationLabel() != null && !row.locationLabel().isBlank() ? row.locationLabel() : "—"}</span>
                                                <span class="cf-cell-sub">${ConferenceWebSupport.meetingModeLabel(row.meetingMode())}</span>
                                            </div>
                                        </td>
                                        <td>
                                            <div class="cf-cell-stack">
                                                <span class="${ConferenceWebSupport.interpreterStatusTagClass(row.interpreterStatus())}">
                                                    ${ConferenceWebSupport.interpreterStatusLabel(row.interpreterStatus())}
                                                </span>
                                                @if (row.interpreterAssignedTo() != null && !row.interpreterAssignedTo().isBlank())
                                                    <span class="cf-cell-sub">${row.interpreterAssignedTo()}</span>
                                                @endif
                                            </div>
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            <form method="post" action="/conferences/interpreters/${row.bookingId()}/assign" class="cf-interp-assign-form">
                                                @template.layout.csrf()
                                                <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                @if (selectedEventId != null)
                                                    <input type="hidden" name="eventId" value="${selectedEventId}">
                                                @endif
                                                @if (statusFilter != null && !statusFilter.isEmpty())
                                                    <input type="hidden" name="status" value="${statusFilter}">
                                                @endif
                                                <label class="b3c-sr-only" for="cf-assignee-${row.bookingId()}">Interpreter name</label>
                                                <input class="app-field__input cf-inline-input"
                                                       id="cf-assignee-${row.bookingId()}"
                                                       type="text"
                                                       name="interpreterAssignedTo"
                                                       maxlength="160"
                                                       value="${row.interpreterAssignedTo() != null ? row.interpreterAssignedTo() : ""}"
                                                       placeholder="Interpreter name">
                                                <label class="b3c-sr-only" for="cf-istatus-${row.bookingId()}">Interpreter status</label>
                                                <select class="app-field__select cf-inline-select"
                                                        id="cf-istatus-${row.bookingId()}"
                                                        name="interpreterStatus">
                                                    <option value="requested" selected="${"requested".equals(row.interpreterStatus())}">Requested</option>
                                                    <option value="assigned" selected="${"assigned".equals(row.interpreterStatus())}">Assigned</option>
                                                    <option value="confirmed" selected="${"confirmed".equals(row.interpreterStatus())}">Confirmed</option>
                                                </select>
                                                <button type="submit" class="app-button app-button--main">Save</button>
                                            </form>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        </div>
    `
)
