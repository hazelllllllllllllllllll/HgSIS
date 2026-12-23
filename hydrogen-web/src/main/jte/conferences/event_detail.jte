@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.web.conferences.ConferenceWebSupport
@import org.hydrogen.web.conferences.ConferenceWebSupport.ConferenceAccess
@import org.hydrogen.web.conferences.ConferenceWebSupport.EventSummaryRow
@import org.hydrogen.web.conferences.ConferenceWebSupport.SlotRosterRow
@import org.hydrogen.web.conferences.ConferenceWebSupport.TeacherOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param ConferenceAccess access
@param long actorUserId
@param EventSummaryRow event
@param List<TeacherOption> teachers
@param List<SlotRosterRow> slots
@param Long filterTeacherUserId = null
@param String filterDate = ""
@param String defaultRoom = ""
@param long bookedCount
@param long openCount
@param long blockedCount
@param long checkedInCount
@param long interpreterCount
@param String notice = null
@param String error = null
!{String schoolQuery = "?schoolId=" + selectedSchoolId;}
!{String defaultSlotDate = event.startsOn() != null ? event.startsOn().toString() : "";}
@template.layout.b3c_shell(
    pageTitle = "Conference Schedule",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Conferences",
    heading = event.title(),
    stepper = @`<span class="b3c-list-meta">${ConferenceWebSupport.formatDateRange(event.startsOn(), event.endsOn())} · <b class="b3c-num">${slots.size()}</b> visible slots · <b class="b3c-num">${bookedCount}</b> booked</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/conferences${schoolQuery}">All events</a>`,
    pivots = @`
        @template.layout.pivot(label = "Conference events", href = "/conferences" + schoolQuery, current = false)
        @template.layout.pivot(label = "Slots & check-in", href = "/conferences/events/" + event.id(), current = true)
        @if (access.canOpenInterpreterQueue())
            @template.layout.pivot(label = "Interpreter queue", href = "/conferences/interpreters" + schoolQuery + "&eventId=" + event.id(), current = false)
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

            <section class="cf-meta-strip" aria-label="Event status and controls">
                <div class="cf-meta-strip__item">
                    <span class="cf-meta-strip__label">Status</span>
                    <span class="${ConferenceWebSupport.eventStatusTagClass(event.status())}">${ConferenceWebSupport.eventStatusLabel(event.status())}</span>
                </div>
                <div class="cf-meta-strip__item">
                    <span class="cf-meta-strip__label">Conference dates</span>
                    <span class="cf-meta-strip__value b3c-num">${ConferenceWebSupport.formatDateRange(event.startsOn(), event.endsOn())}</span>
                </div>
                <div class="cf-meta-strip__item">
                    <span class="cf-meta-strip__label">Default length</span>
                    <span class="cf-meta-strip__value b3c-num">${event.defaultSlotMinutes()} minutes</span>
                </div>
                <div class="cf-meta-strip__item">
                    <span class="cf-meta-strip__label">Sibling buffer</span>
                    <span class="cf-meta-strip__value b3c-num">${event.minSiblingBufferMinutes()} minutes</span>
                </div>
                <div class="cf-meta-strip__item">
                    <span class="cf-meta-strip__label">Virtual meetings</span>
                    <span class="cf-meta-strip__value">${event.allowVirtual() ? "Allowed" : "In person only"}</span>
                </div>
                @if (access.canManage())
                    <div class="cf-meta-strip__actions">
                        @if (!"open".equals(event.status()) && !"cancelled".equals(event.status()))
                            <form method="post" action="/conferences/events/${event.id()}/status" class="cf-inline-form">
                                @template.layout.csrf()
                                <input type="hidden" name="status" value="open">
                                <input type="hidden" name="returnTo" value="detail">
                                <button type="submit" class="app-button app-button--main">Open for booking</button>
                            </form>
                        @endif
                        @if ("open".equals(event.status()))
                            <form method="post" action="/conferences/events/${event.id()}/status" class="cf-inline-form">
                                @template.layout.csrf()
                                <input type="hidden" name="status" value="closed">
                                <input type="hidden" name="returnTo" value="detail">
                                <button type="submit" class="app-button app-button--standard">Close booking</button>
                            </form>
                        @endif
                        @if (!"cancelled".equals(event.status()))
                            <form method="post" action="/conferences/events/${event.id()}/status" class="cf-inline-form">
                                @template.layout.csrf()
                                <input type="hidden" name="status" value="cancelled">
                                <input type="hidden" name="returnTo" value="detail">
                                <button type="submit" class="app-button app-button--standard">Cancel event</button>
                            </form>
                        @endif
                    </div>
                @endif
            </section>

            <dl class="b3c-figures" aria-label="Event slot summary">
                <div class="cf-fig--accent">
                    <dt>Booked appointments</dt>
                    <dd class="b3c-num">${bookedCount}</dd>
                    <dd class="cf-fig__sub">Confirmed family conferences</dd>
                </div>
                <div class="cf-fig--ok">
                    <dt>Open slots</dt>
                    <dd class="b3c-num">${openCount}</dd>
                    <dd class="cf-fig__sub">Available for family booking</dd>
                </div>
                <div class="cf-fig--indigo">
                    <dt>Checked in or completed</dt>
                    <dd class="b3c-num">${checkedInCount}</dd>
                    <dd class="cf-fig__sub">Recorded at the check-in desk</dd>
                </div>
                <div class="${interpreterCount > 0 ? "cf-fig--warn" : "cf-fig--neutral"}">
                    <dt>Interpreter requests</dt>
                    <dd class="b3c-num">${interpreterCount}</dd>
                    <dd class="cf-fig__sub"><span class="b3c-num">${blockedCount}</span> blocked slots</dd>
                </div>
            </dl>

            <section class="b3c-box" aria-labelledby="cf-slot-builder-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cf-slot-builder-title">Generate teacher slots</h2>
                    <span class="b3c-box__meta">Bulk slot builder with break exclusion</span>
                </div>
                <p class="b3c-quiet">We build evenly spaced conference slots and automatically skip any time overlapping your lunch or dinner break. Existing slots at the same time stay untouched.</p>

                <form class="cf-form-grid cf-form-grid--four" method="post" action="/conferences/events/${event.id()}/slots/generate">
                    @template.layout.csrf()

                    @if (access.canManage())
                        <div class="app-field">
                            <label class="app-field__label" for="cf-gen-teacher">Teacher</label>
                            <select class="app-field__select" id="cf-gen-teacher" name="teacherUserId" required>
                                @for (var t : teachers)
                                    <option value="${t.userId()}" selected="${t.userId() == actorUserId}">${t.displayName()}${t.defaultRoom() != null && !t.defaultRoom().isBlank() ? " · " + t.defaultRoom() : ""}</option>
                                @endfor
                            </select>
                        </div>
                    @else
                        <input type="hidden" name="teacherUserId" value="${actorUserId}">
                    @endif

                    <div class="app-field">
                        <label class="app-field__label" for="cf-gen-date">Conference date</label>
                        <input class="app-field__input" id="cf-gen-date" type="date" name="slotDate"
                               value="${defaultSlotDate}" min="${event.startsOn() != null ? event.startsOn().toString() : ""}"
                               max="${event.endsOn() != null ? event.endsOn().toString() : ""}" required>
                    </div>

                    <div class="app-field">
                        <label class="app-field__label" for="cf-gen-start">Start time</label>
                        <input class="app-field__input" id="cf-gen-start" type="time" name="startTime"
                               value="15:30" required>
                    </div>

                    <div class="app-field">
                        <label class="app-field__label" for="cf-gen-end">End time</label>
                        <input class="app-field__input" id="cf-gen-end" type="time" name="endTime"
                               value="19:30" required>
                    </div>

                    <div class="app-field">
                        <label class="app-field__label" for="cf-gen-minutes">Slot length (minutes)</label>
                        <input class="app-field__input b3c-num" id="cf-gen-minutes" type="number" name="slotMinutes"
                               min="5" max="120" value="${event.defaultSlotMinutes()}" required>
                    </div>

                    <div class="app-field">
                        <label class="app-field__label" for="cf-gen-room">Room label</label>
                        <input class="app-field__input" id="cf-gen-room" type="text" name="locationLabel"
                               maxlength="120" value="${defaultRoom}" placeholder="e.g. Room 204">
                    </div>

                    <div class="app-field">
                        <label class="app-field__label" for="cf-gen-mode">Meeting mode</label>
                        <select class="app-field__select" id="cf-gen-mode" name="meetingMode" required>
                            <option value="in_person">In person</option>
                            @if (event.allowVirtual())
                                <option value="hybrid">In person or virtual</option>
                                <option value="virtual">Virtual only</option>
                            @endif
                        </select>
                    </div>

                    @if (event.allowVirtual())
                        <div class="app-field">
                            <label class="app-field__label" for="cf-gen-url">Virtual meeting link (optional)</label>
                            <input class="app-field__input" id="cf-gen-url" type="url" name="virtualMeetingUrl"
                                   maxlength="512" placeholder="Secure video meeting link">
                        </div>
                    @endif

                    <div class="cf-break-group">
                        <p class="cf-break-group__title">Lunch or dinner break exclusion (optional)</p>
                        <div class="app-field">
                            <label class="app-field__label" for="cf-gen-break-start">Break starts</label>
                            <input class="app-field__input" id="cf-gen-break-start" type="time" name="breakStartTime">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cf-gen-break-end">Break ends</label>
                            <input class="app-field__input" id="cf-gen-break-end" type="time" name="breakEndTime">
                        </div>
                    </div>

                    <div class="cf-form-actions">
                        <button type="submit" class="app-button app-button--main">Generate slots</button>
                    </div>
                </form>
            </section>

            <form class="b3c-filter" method="get" action="/conferences/events/${event.id()}">
                <div class="app-field cf-filter-field">
                    <label class="app-field__label" for="cf-roster-teacher">Filter by teacher</label>
                    <select class="app-field__select" id="cf-roster-teacher" name="teacherUserId">
                        <option value="">All teachers</option>
                        @for (var t : teachers)
                            <option value="${t.userId()}" selected="${filterTeacherUserId != null && filterTeacherUserId == t.userId()}">${t.displayName()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field cf-filter-field">
                    <label class="app-field__label" for="cf-roster-date">Filter by date</label>
                    <input class="app-field__input" id="cf-roster-date" type="date" name="date" value="${filterDate}">
                </div>
                <div class="cf-filter-actions">
                    <button type="submit" class="app-button app-button--standard">Apply filter</button>
                    @if (filterTeacherUserId != null || (filterDate != null && !filterDate.isBlank()))
                        <a class="app-button app-button--standard" href="/conferences/events/${event.id()}">Clear filter</a>
                    @endif
                </div>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="cf-roster-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cf-roster-title">Live slot roster &amp; teacher check-in desk</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${slots.size()}</span> slots shown</span>
                </div>
                @if (slots.isEmpty())
                    <p class="b3c-box__empty">No conference slots match this view yet. Use the slot builder above to create slots.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Conference slot roster">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Conference slots, booked families, interpreter requests, and teacher check-in controls</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Date &amp; time</th>
                                    <th scope="col">Teacher</th>
                                    <th scope="col">Room &amp; mode</th>
                                    <th scope="col">Slot status</th>
                                    <th scope="col">Student &amp; guardian</th>
                                    <th scope="col">Check-in</th>
                                    <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var s : slots)
                                    !{boolean booked = s.isBooked();}
                                    !{boolean canEditSlot = access.canManage() || s.teacherUserId() == actorUserId;}
                                    !{String effectiveMode = booked && s.bookingMode() != null ? s.bookingMode() : s.meetingMode();}
                                    <tr class="${ConferenceWebSupport.slotRowClass(s.slotStatus(), booked, s.checkinStatus())}">
                                        <td class="b3c-num">
                                            <div class="cf-cell-stack">
                                                <strong>${ConferenceWebSupport.formatSlotDay(s.startsAt())}</strong>
                                                <span class="cf-cell-sub">${ConferenceWebSupport.formatTimeRange(s.startsAt(), s.endsAt())}</span>
                                            </div>
                                        </td>
                                        <td>${s.teacherName()}</td>
                                        <td>
                                            <div class="cf-cell-stack">
                                                <span>${s.locationLabel() != null && !s.locationLabel().isBlank() ? s.locationLabel() : "—"}</span>
                                                <span class="cf-cell-sub">${ConferenceWebSupport.meetingModeLabel(effectiveMode)}</span>
                                            </div>
                                        </td>
                                        <td>
                                            <span class="${ConferenceWebSupport.slotStatusTagClass(s.slotStatus(), booked)}">
                                                ${ConferenceWebSupport.slotStatusLabel(s.slotStatus(), booked)}
                                            </span>
                                        </td>
                                        <td>
                                            @if (booked)
                                                <div class="cf-cell-stack">
                                                    <span>
                                                        <a href="/students/${s.studentId()}/record" data-pii-blur="true"><strong>${s.studentName()}</strong></a>
                                                        @if (s.studentSisId() != null && !s.studentSisId().isBlank())
                                                            <span class="b3c-quiet"> · <span class="b3c-num" data-pii-blur="true">${s.studentSisId()}</span></span>
                                                        @endif
                                                    </span>
                                                    @if (s.guardianName() != null && !s.guardianName().isBlank())
                                                        <span class="cf-cell-sub">Guardian: <span data-pii-blur="true">${s.guardianName()}</span></span>
                                                    @endif
                                                    @if (s.interpreterNeeded())
                                                        <div>
                                                            <span class="${ConferenceWebSupport.interpreterStatusTagClass(s.interpreterStatus())}">
                                                                Interpreter: ${s.interpreterLanguage() != null && !s.interpreterLanguage().isBlank() ? s.interpreterLanguage() : "Requested"} (${ConferenceWebSupport.interpreterStatusLabel(s.interpreterStatus())})
                                                            </span>
                                                        </div>
                                                    @endif
                                                </div>
                                            @else
                                                <span class="b3c-quiet">Available</span>
                                            @endif
                                        </td>
                                        <td>
                                            @if (booked)
                                                <div class="cf-cell-stack">
                                                    <span class="${ConferenceWebSupport.checkinStatusTagClass(s.checkinStatus())}">
                                                        ${ConferenceWebSupport.checkinStatusLabel(s.checkinStatus())}
                                                    </span>
                                                    @if (s.checkedInAt() != null)
                                                        <span class="cf-cell-sub b3c-num">${ConferenceWebSupport.formatTime(s.checkedInAt())}</span>
                                                    @endif
                                                </div>
                                            @else
                                                <span class="b3c-quiet">—</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            @if (canEditSlot)
                                                <div class="cf-action-group">
                                                    @if (booked)
                                                        <form method="post" action="/conferences/bookings/${s.bookingId()}/checkin" class="cf-inline-form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="checkinStatus" value="checked_in">
                                                            @if (filterTeacherUserId != null)
                                                                <input type="hidden" name="teacherUserId" value="${filterTeacherUserId}">
                                                            @endif
                                                            @if (filterDate != null && !filterDate.isBlank())
                                                                <input type="hidden" name="date" value="${filterDate}">
                                                            @endif
                                                            <button type="submit" class="app-button ${"checked_in".equals(s.checkinStatus()) ? "app-button--standard" : "app-button--main"}">Check in</button>
                                                        </form>
                                                        <form method="post" action="/conferences/bookings/${s.bookingId()}/checkin" class="cf-inline-form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="checkinStatus" value="completed">
                                                            @if (filterTeacherUserId != null)
                                                                <input type="hidden" name="teacherUserId" value="${filterTeacherUserId}">
                                                            @endif
                                                            @if (filterDate != null && !filterDate.isBlank())
                                                                <input type="hidden" name="date" value="${filterDate}">
                                                            @endif
                                                            <button type="submit" class="app-button app-button--standard">Complete</button>
                                                        </form>
                                                        <form method="post" action="/conferences/bookings/${s.bookingId()}/checkin" class="cf-inline-form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="checkinStatus" value="no_show">
                                                            @if (filterTeacherUserId != null)
                                                                <input type="hidden" name="teacherUserId" value="${filterTeacherUserId}">
                                                            @endif
                                                            @if (filterDate != null && !filterDate.isBlank())
                                                                <input type="hidden" name="date" value="${filterDate}">
                                                            @endif
                                                            <button type="submit" class="app-button app-button--standard">No show</button>
                                                        </form>
                                                    @elseif ("blocked".equals(s.slotStatus()))
                                                        <form method="post" action="/conferences/slots/${s.slotId()}/block" class="cf-inline-form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="blocked" value="false">
                                                            @if (filterTeacherUserId != null)
                                                                <input type="hidden" name="teacherUserId" value="${filterTeacherUserId}">
                                                            @endif
                                                            @if (filterDate != null && !filterDate.isBlank())
                                                                <input type="hidden" name="date" value="${filterDate}">
                                                            @endif
                                                            <button type="submit" class="app-button app-button--main">Unblock slot</button>
                                                        </form>
                                                    @elseif ("open".equals(s.slotStatus()))
                                                        <form method="post" action="/conferences/slots/${s.slotId()}/block" class="cf-inline-form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="blocked" value="true">
                                                            @if (filterTeacherUserId != null)
                                                                <input type="hidden" name="teacherUserId" value="${filterTeacherUserId}">
                                                            @endif
                                                            @if (filterDate != null && !filterDate.isBlank())
                                                                <input type="hidden" name="date" value="${filterDate}">
                                                            @endif
                                                            <button type="submit" class="app-button app-button--standard">Block slot</button>
                                                        </form>
                                                    @endif
                                                </div>
                                            @endif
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
