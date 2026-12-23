@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.web.conferences.ConferenceWebSupport
@import org.hydrogen.web.conferences.ConferenceWebSupport.ConferenceAccess
@import org.hydrogen.web.conferences.ConferenceWebSupport.EventSummaryRow
@import org.hydrogen.web.conferences.ConferenceWebSupport.SchoolYearOption
@import org.hydrogen.web.conferences.ConferenceWebSupport.TermOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param ConferenceAccess access
@param List<EventSummaryRow> events
@param List<SchoolYearOption> schoolYears
@param List<TermOption> terms
@param long openEventsCount
@param int totalSlotsCount
@param int bookedSlotsCount
@param int interpreterCount
@param String todayIso
@param String notice = null
@param String error = null
!{String schoolQuery = "?schoolId=" + selectedSchoolId;}
@template.layout.b3c_shell(
    pageTitle = "Parent-Teacher Conferences",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Conferences",
    heading = "Parent-teacher conferences",
    stepper = @`<span class="b3c-list-meta">We coordinate family booking schedules, teacher slots, and check-in · <b class="b3c-num">${events.size()}</b> events</span>`,
    headerActions = @`@if (access.canOpenInterpreterQueue())<a class="app-button app-button--standard" href="/conferences/interpreters${schoolQuery}">Interpreter queue</a>@endif`,
    pivots = @`
        @template.layout.pivot(label = "Conference events", href = "/conferences" + schoolQuery, current = true)
        @if (access.canOpenInterpreterQueue())
            @template.layout.pivot(label = "Interpreter queue", href = "/conferences/interpreters" + schoolQuery, current = false)
        @endif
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

            <dl class="b3c-figures" aria-label="Conference summary">
                <div class="cf-fig--accent">
                    <dt>Open events</dt>
                    <dd class="b3c-num">${openEventsCount}</dd>
                    <dd class="cf-fig__sub">Of <span class="b3c-num">${events.size()}</span> scheduled in ${schoolName}</dd>
                </div>
                <div class="cf-fig--ok">
                    <dt>Confirmed bookings</dt>
                    <dd class="b3c-num">${bookedSlotsCount}</dd>
                    <dd class="cf-fig__sub">Families scheduled with teachers</dd>
                </div>
                <div class="cf-fig--indigo">
                    <dt>Teacher slots built</dt>
                    <dd class="b3c-num">${totalSlotsCount}</dd>
                    <dd class="cf-fig__sub">Active appointments across events</dd>
                </div>
                <div class="${interpreterCount > 0 ? "cf-fig--warn" : "cf-fig--neutral"}">
                    <dt>Interpreter requests</dt>
                    <dd class="b3c-num">${interpreterCount}</dd>
                    <dd class="cf-fig__sub">Language support across bookings</dd>
                </div>
            </dl>

            @if (schools.size() > 1)
                <form class="b3c-filter" method="get" action="/conferences">
                    <div class="app-field cf-filter-field">
                        <label class="app-field__label" for="cf-school-filter">Building</label>
                        <select class="app-field__select" id="cf-school-filter" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <button type="submit" class="app-button app-button--standard">Switch building</button>
                </form>
            @endif

            @if (access.canManage())
                <section class="b3c-box" aria-labelledby="cf-create-event-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="cf-create-event-title">Create a conference event</h2>
                        <span class="b3c-box__meta">${schoolName}</span>
                    </div>
                    <p class="b3c-quiet">Set the dates, default appointment length, and sibling travel buffer so we can open family self-scheduling when teachers finish adding slots.</p>
                    <form class="cf-form-grid cf-form-grid--three" method="post" action="/conferences/events">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">

                        <div class="app-field cf-form-grid__full">
                            <label class="app-field__label" for="cf-title">Event title</label>
                            <input class="app-field__input" id="cf-title" type="text" name="title"
                                   maxlength="200" required placeholder="e.g. Fall family conferences">
                        </div>

                        <div class="app-field cf-form-grid__full">
                            <label class="app-field__label" for="cf-description">Family note (optional)</label>
                            <input class="app-field__input" id="cf-description" type="text" name="description"
                                   maxlength="2000" placeholder="Share helpful arrival details or interpreter support information">
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cf-school-year">School year</label>
                            <select class="app-field__select" id="cf-school-year" name="schoolYearId" required>
                                @for (var sy : schoolYears)
                                    <option value="${sy.id()}" selected="${sy.current()}">${sy.name()}${sy.current() ? " (Current)" : ""}</option>
                                @endfor
                            </select>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cf-term">Term (optional)</label>
                            <select class="app-field__select" id="cf-term" name="termId">
                                <option value="">All terms</option>
                                @for (var term : terms)
                                    <option value="${term.id()}">${term.name()}</option>
                                @endfor
                            </select>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cf-initial-status">Initial status</label>
                            <select class="app-field__select" id="cf-initial-status" name="status">
                                <option value="draft">Draft (staff setup)</option>
                                <option value="open">Open for family booking</option>
                            </select>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cf-starts-on">First conference date</label>
                            <input class="app-field__input" id="cf-starts-on" type="date" name="startsOn"
                                   value="${todayIso}" required>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cf-ends-on">Last conference date</label>
                            <input class="app-field__input" id="cf-ends-on" type="date" name="endsOn"
                                   value="${todayIso}" required>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cf-slot-minutes">Default slot length (minutes)</label>
                            <input class="app-field__input b3c-num" id="cf-slot-minutes" type="number"
                                   name="defaultSlotMinutes" min="5" max="120" value="15" required>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cf-booking-opens">Booking opens (optional)</label>
                            <input class="app-field__input" id="cf-booking-opens" type="datetime-local" name="bookingOpensAt">
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cf-booking-closes">Booking closes (optional)</label>
                            <input class="app-field__input" id="cf-booking-closes" type="datetime-local" name="bookingClosesAt">
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cf-sibling-buffer">Sibling buffer (minutes)</label>
                            <input class="app-field__input b3c-num" id="cf-sibling-buffer" type="number"
                                   name="minSiblingBufferMinutes" min="0" max="120" value="5" required>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="cf-reminder-hours">Reminder lead time (hours)</label>
                            <input class="app-field__input b3c-num" id="cf-reminder-hours" type="number"
                                   name="reminderHoursBefore" min="0" max="168" value="24" required>
                        </div>

                        <div class="cf-form-grid__full cf-check-row">
                            <label class="app-check" for="cf-allow-virtual">
                                <input class="app-check__input" id="cf-allow-virtual" type="checkbox"
                                       name="allowVirtual" value="true" checked>
                                <span>Allow virtual and hybrid conference slots</span>
                            </label>
                        </div>

                        <div class="cf-form-actions">
                            <button type="submit" class="app-button app-button--main">Create conference event</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="cf-events-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cf-events-list-title">Scheduled conference events in ${schoolName}</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${events.size()}</span> total</span>
                </div>
                @if (events.isEmpty())
                    <p class="b3c-box__empty">We do not have any conference events scheduled for ${schoolName} yet.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Conference events">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">School conference events, booking status, and slot totals</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Event</th>
                                    <th scope="col">Conference dates</th>
                                    <th scope="col">Settings</th>
                                    <th scope="col">Slots &amp; bookings</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var ev : events)
                                    <tr>
                                        <td>
                                            <div class="cf-cell-stack">
                                                <a href="/conferences/events/${ev.id()}"><strong>${ev.title()}</strong></a>
                                                <span class="cf-cell-sub">
                                                    ${ev.schoolYearName()}${ev.termName() != null && !ev.termName().isBlank() ? " · " + ev.termName() : ""}
                                                </span>
                                            </div>
                                        </td>
                                        <td class="b3c-num">${ConferenceWebSupport.formatDateRange(ev.startsOn(), ev.endsOn())}</td>
                                        <td>
                                            <div class="cf-cell-stack">
                                                <span class="b3c-num">${ev.defaultSlotMinutes()} min slots</span>
                                                <span class="cf-cell-sub">
                                                    ${ev.allowVirtual() ? "In person or virtual" : "In person only"} · <span class="b3c-num">${ev.minSiblingBufferMinutes()}</span> min sibling buffer
                                                </span>
                                            </div>
                                        </td>
                                        <td class="b3c-num">
                                            <div class="cf-cell-stack">
                                                <span><strong>${ev.bookedSlots()}</strong> booked · ${ev.openSlots()} open</span>
                                                <span class="cf-cell-sub">${ev.totalSlots()} total${ev.interpreterRequests() > 0 ? " · " + ev.interpreterRequests() + " interpreter" : ""}</span>
                                            </div>
                                        </td>
                                        <td>
                                            <span class="${ConferenceWebSupport.eventStatusTagClass(ev.status())}">
                                                ${ConferenceWebSupport.eventStatusLabel(ev.status())}
                                            </span>
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            <div class="cf-action-group">
                                                <a class="app-button app-button--standard" href="/conferences/events/${ev.id()}">Slots &amp; check-in</a>
                                                @if (access.canManage())
                                                    @if (!"open".equals(ev.status()) && !"cancelled".equals(ev.status()))
                                                        <form method="post" action="/conferences/events/${ev.id()}/status" class="cf-inline-form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="status" value="open">
                                                            <input type="hidden" name="returnTo" value="index">
                                                            <button type="submit" class="app-button app-button--main">Open booking</button>
                                                        </form>
                                                    @endif
                                                    @if ("open".equals(ev.status()))
                                                        <form method="post" action="/conferences/events/${ev.id()}/status" class="cf-inline-form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="status" value="closed">
                                                            <input type="hidden" name="returnTo" value="index">
                                                            <button type="submit" class="app-button app-button--standard">Close booking</button>
                                                        </form>
                                                    @endif
                                                    @if (!"cancelled".equals(ev.status()))
                                                        <form method="post" action="/conferences/events/${ev.id()}/status" class="cf-inline-form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="status" value="cancelled">
                                                            <input type="hidden" name="returnTo" value="index">
                                                            <button type="submit" class="app-button app-button--standard">Cancel</button>
                                                        </form>
                                                    @endif
                                                @endif
                                            </div>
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
