@import java.util.List
@import org.hydrogen.domain.conferences.ConferenceModels.PortalGuardianProfile
@import org.hydrogen.web.portals.PortalChromeModel
@import org.hydrogen.web.portals.PortalConferenceController.BookingRowView
@import org.hydrogen.web.portals.PortalConferenceController.ChildScheduleView
@import org.hydrogen.web.portals.PortalConferenceController.ChildTeacherPanel
@import org.hydrogen.web.portals.PortalConferenceController.EventOptionView
@import org.hydrogen.web.portals.PortalConferenceController.SlotRowView
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalChromeModel portalChrome = null
@param PortalGuardianProfile guardian
@param List<EventOptionView> events
@param Long selectedEventId = null
@param List<BookingRowView> confirmedBookings
@param List<ChildScheduleView> children
@param int lockedChildCount = 0
@param int totalOpenSlots = 0
@param int totalSiblingConflicts = 0
@param List<String> interpreterLanguages
@param String notice = null
@param String error = null
@template.layout.portal_shell(
    pageTitle = "Parent-Teacher Conferences",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = "Family Portal",
    studentViewer = false,
    extraCss = "/css/conferences.css",
    main = @`
        <div class="pt-context">
            <div class="pt-context__identity">
                <h1 class="pt-title">Parent-Teacher Conferences</h1>
                <p class="pt-ids">
                    Book non-overlapping conference times across your family's teachers
                    · <b class="b3c-num">${confirmedBookings.size()}</b> confirmed
                    · <b class="b3c-num">${totalOpenSlots}</b> open ${totalOpenSlots == 1 ? "slot" : "slots"}
                </p>
            </div>
            <div class="pt-quick-links">
                @if (!confirmedBookings.isEmpty())
                    <a class="app-button app-button--main" href="/portal/conferences/itinerary.ics">@template.layout.icon(name = "download")Download family itinerary (.ics)</a>
                @endif
                <a class="app-button app-button--text" href="/portal">@template.layout.icon(name = "arrow_back")Back to Family Portal</a>
            </div>
        </div>

        @if (notice != null && !notice.isBlank())
            <div class="b3c-banner b3c-banner--ok" role="status" data-toast>
                @template.layout.icon(name = "check_circle")
                <span>${notice}</span>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="b3c-banner b3c-banner--danger" role="alert">
                @template.layout.icon(name = "error")
                <span>${error}</span>
            </div>
        @endif

        @if (guardian.interpreterNeeded())
            <div class="b3c-banner b3c-banner--info" role="note">
                @template.layout.icon(name = "language")
                <span>
                    <strong>Language interpreter preference active</strong>
                    @if (guardian.preferredLanguage() != null && !guardian.preferredLanguage().isBlank())
                        (<span class="cf-tag cf-tag--interpreter-requested">${guardian.preferredLanguage()}</span>)
                    @endif
                    — we automatically include a language interpreter request when you book, and you can adjust it per conference below.
                </span>
            </div>
        @endif

        @if (lockedChildCount > 0)
            <div class="b3c-banner b3c-banner--warn" role="note">
                @template.layout.icon(name = "lock")
                <span>
                    <b class="b3c-num">${lockedChildCount}</b> linked ${lockedChildCount == 1 ? "student is" : "students are"} not shown because FERPA transfers educational rights at age 18 until the student grants adult consent in their Student Portal.
                </span>
            </div>
        @endif

        <dl class="b3c-figures" aria-label="Family conference summary">
            <div class="cf-fig--accent">
                <dt>Eligible children</dt>
                <dd class="b3c-num">${children.size()}</dd>
            </div>
            <div class="cf-fig--ok">
                <dt>Confirmed bookings</dt>
                <dd class="b3c-num">${confirmedBookings.size()}</dd>
            </div>
            <div class="cf-fig--indigo">
                <dt>Open times</dt>
                <dd class="b3c-num">${totalOpenSlots}</dd>
            </div>
            <div class="${totalSiblingConflicts > 0 ? "cf-fig--warn" : "cf-fig--neutral"}">
                <dt>Sibling conflicts avoided</dt>
                <dd class="b3c-num">${totalSiblingConflicts}</dd>
            </div>
        </dl>

        <section class="b3c-box" aria-labelledby="family-bookings-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="family-bookings-title">Your family's confirmed conferences</h2>
                <div class="pt-quick-links">
                    @if (!confirmedBookings.isEmpty())
                        <a class="app-button app-button--standard" href="/portal/conferences/itinerary.ics">@template.layout.icon(name = "download")Download family itinerary (.ics)</a>
                    @else
                        <span class="b3c-box__meta">No conferences booked yet</span>
                    @endif
                </div>
            </div>

            @if (confirmedBookings.isEmpty())
                <p class="b3c-box__empty">You have not booked any conferences yet. Select an open time slot with your child's teacher below, and we will automatically protect your family from overlapping sibling times.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table b3c-table-wide pt-stack">
                        <caption class="b3c-sr-only">Booked parent-teacher conferences</caption>
                        <thead>
                            <tr>
                                <th scope="col">Date &amp; time</th>
                                <th scope="col">Student</th>
                                <th scope="col">Teacher &amp; event</th>
                                <th scope="col">Location &amp; mode</th>
                                <th scope="col">Interpreter</th>
                                <th scope="col">Actions</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (BookingRowView booking : confirmedBookings)
                                <tr>
                                    <td data-label="Date &amp; time">
                                        <div class="cf-cell-stack">
                                            <strong class="b3c-num">${booking.dayLabel()}</strong>
                                            <span class="cf-cell-sub b3c-num">${booking.timeRangeLabel()}</span>
                                        </div>
                                    </td>
                                    <td data-label="Student">
                                        <div class="cf-cell-stack">
                                            <strong data-pii-blur>${booking.studentName()}</strong>
                                            <span class="cf-cell-sub">Grade <span class="b3c-num">${booking.studentGradeLevel()}</span></span>
                                        </div>
                                    </td>
                                    <td data-label="Teacher &amp; event">
                                        <div class="cf-cell-stack">
                                            <strong>${booking.teacherName()}</strong>
                                            <span class="cf-cell-sub">${booking.eventTitle()} · ${booking.schoolName()}</span>
                                            @if (!booking.guardianNotes().isBlank())
                                                <span class="cf-cell-sub" data-pii-blur>Notes: ${booking.guardianNotes()}</span>
                                            @endif
                                        </div>
                                    </td>
                                    <td data-label="Location &amp; mode">
                                        <div class="cf-cell-stack">
                                            <span class="${"virtual".equals(booking.meetingMode()) ? "cf-tag cf-tag--virtual" : "cf-tag cf-tag--booked"}">${booking.meetingModeLabel()}</span>
                                            @if ("virtual".equals(booking.meetingMode()) && booking.virtualMeetingUrl() != null)
                                                <a href="${booking.virtualMeetingUrl()}" target="_blank" rel="noopener noreferrer">Join virtual meeting</a>
                                            @elseif (!booking.locationLabel().isBlank())
                                                <span class="cf-cell-sub">${booking.locationLabel()}</span>
                                            @endif
                                        </div>
                                    </td>
                                    <td data-label="Interpreter">
                                        @if (booking.interpreterNeeded())
                                            <div class="cf-cell-stack">
                                                <span class="${booking.interpreterTagClass()}">@template.layout.icon(name = "language")${booking.interpreterStatusLabel()}</span>
                                                @if (!booking.interpreterLanguage().isBlank())
                                                    <span class="cf-cell-sub">${booking.interpreterLanguage()}</span>
                                                @endif
                                            </div>
                                        @else
                                            <span class="b3c-quiet">Not requested</span>
                                        @endif
                                    </td>
                                    <td data-label="Actions" class="b3c-table-wide__actions">
                                        <div class="cf-action-group">
                                            <a class="app-button app-button--standard" href="${booking.icsHref()}">@template.layout.icon(name = "download").ics</a>
                                            <form method="post" action="${booking.cancelAction()}" class="pt-inline-form">
                                                @template.layout.csrf()
                                                @if (selectedEventId != null)
                                                    <input type="hidden" name="eventId" value="${selectedEventId}">
                                                @endif
                                                <button type="submit" class="app-button app-button--standard app-button--danger">@template.layout.icon(name = "cancel")Cancel</button>
                                            </form>
                                        </div>
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        @if (events.size() > 1)
            <section class="b3c-box" aria-labelledby="event-filter-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="event-filter-title">Filter conference events</h2>
                    <span class="b3c-box__meta b3c-num">${events.size()} open events</span>
                </div>
                <form method="get" action="/portal/conferences" class="cf-inline-form">
                    <div class="app-field cf-filter-field">
                        <label class="app-field__label" for="portal-conference-event-filter">Conference event</label>
                        <select id="portal-conference-event-filter" class="app-field__select" name="eventId">
                            <option value="" selected="${selectedEventId == null}">All open events</option>
                            @for (EventOptionView ev : events)
                                <option value="${ev.eventId()}" selected="${selectedEventId != null && selectedEventId.longValue() == ev.eventId()}">${ev.title()} · ${ev.schoolName()} (${ev.dateRangeLabel()})</option>
                            @endfor
                        </select>
                    </div>
                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "calendar_month")Filter</button>
                    @if (selectedEventId != null)
                        <a class="app-button app-button--text" href="/portal/conferences">Show all</a>
                    @endif
                </form>
            </section>
        @endif

        @if (children.isEmpty())
            <section class="b3c-box" aria-labelledby="no-children-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="no-children-title">Linked students</h2>
                </div>
                <p class="b3c-box__empty">We did not find any students currently eligible for family conference scheduling on this account. If your student is 18 or older, FERPA transfers educational rights to the student until they grant adult consent in their Student Portal.</p>
            </section>
        @elseif (events.isEmpty())
            <section class="b3c-box" aria-labelledby="no-events-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="no-events-title">Upcoming conference scheduling</h2>
                </div>
                <p class="b3c-box__empty">There are no open parent-teacher conference events at your children's schools right now. Check back once your school opens its scheduling period.</p>
            </section>
        @else
            @for (EventOptionView ev : events)
                @if (selectedEventId == null || selectedEventId.longValue() == ev.eventId())
                    <section class="cf-meta-strip" aria-label="Conference event details">
                        <div class="cf-meta-strip__item">
                            <span class="cf-meta-strip__label">Conference event</span>
                            <span class="cf-meta-strip__value">${ev.title()} · ${ev.schoolName()}</span>
                        </div>
                        <div class="cf-meta-strip__item">
                            <span class="cf-meta-strip__label">Dates</span>
                            <span class="cf-meta-strip__value b3c-num">${ev.dateRangeLabel()}</span>
                        </div>
                        <div class="cf-meta-strip__item">
                            <span class="cf-meta-strip__label">Sibling buffer</span>
                            <span class="cf-meta-strip__value b3c-num">${ev.minSiblingBufferMinutes() > 0 ? (ev.minSiblingBufferMinutes() + " min between conferences") : "No overlap allowed"}</span>
                        </div>
                        <div class="cf-meta-strip__item">
                            <span class="cf-meta-strip__label">Meeting options</span>
                            <span class="cf-meta-strip__value">${ev.allowVirtual() ? "In person & virtual" : "In person"}</span>
                        </div>
                    </section>
                @endif
            @endfor

            @for (ChildScheduleView child : children)
                <section class="b3c-box" aria-labelledby="child-schedule-${child.studentId()}">
                    <div class="b3c-box__head">
                        <div>
                            <h2 class="b3c-box__title" id="child-schedule-${child.studentId()}" data-pii-blur>${child.studentName()}</h2>
                            <p class="b3c-quiet">
                                Grade <b class="b3c-num">${child.gradeLevel()}</b>
                                · ${child.schoolName()}
                                @if (!child.relationship().isBlank()) · ${child.relationship()}@endif
                            </p>
                        </div>
                        <span class="b3c-chip ${child.confirmedCount() > 0 ? "b3c-chip--ok" : "b3c-chip--info"}">
                            @template.layout.icon(name = child.confirmedCount() > 0 ? "check" : "schedule")
                            <span class="b3c-num">${child.confirmedCount()}</span> booked
                        </span>
                    </div>

                    @if (child.teachers().isEmpty())
                        <p class="b3c-box__empty">We did not find any active scheduled teachers for this student yet.</p>
                    @else
                        @for (ChildTeacherPanel teacher : child.teachers())
                            <div class="pt-disclosure">
                                <div class="pt-strip-bar">
                                    <div class="pt-strip-bar__info">
                                        @template.layout.icon(name = "school")
                                        <div>
                                            <h3 class="b3c-box__title">${teacher.teacherName()}</h3>
                                            <p class="b3c-quiet">
                                                @if (!teacher.courseTitles().isBlank())${teacher.courseTitles()}@else Assigned teacher@endif
                                                @if (!teacher.room().isBlank()) · Room ${teacher.room()}@endif
                                            </p>
                                        </div>
                                    </div>
                                    <div class="pt-quick-links">
                                        @if (teacher.existingBooking() != null)
                                            <span class="cf-tag cf-tag--booked">@template.layout.icon(name = "event_available")Booked · ${teacher.existingBooking().dayLabel()}, ${teacher.existingBooking().timeRangeLabel()}</span>
                                        @endif
                                        <span class="cf-tag ${teacher.availableCount() > 0 ? "cf-tag--open" : "cf-tag--closed"} b3c-num">${teacher.availableCount()} open</span>
                                        @if (teacher.siblingConflictCount() > 0)
                                            <span class="cf-tag cf-tag--blocked b3c-num">${teacher.siblingConflictCount()} sibling ${teacher.siblingConflictCount() == 1 ? "conflict" : "conflicts"}</span>
                                        @endif
                                    </div>
                                </div>

                                @if (teacher.slots().isEmpty())
                                    <p class="b3c-quiet">This teacher hasn't posted conference times yet. Check back soon.</p>
                                @else
                                    <div class="b3c-box__scroll">
                                        <table class="b3c-table b3c-table-wide pt-stack">
                                            <caption class="b3c-sr-only">Available conference time slots for ${teacher.teacherName()}</caption>
                                            <thead>
                                                <tr>
                                                    <th scope="col">Date &amp; time</th>
                                                    <th scope="col">Location &amp; mode</th>
                                                    <th scope="col">Availability</th>
                                                    <th scope="col">Action</th>
                                                </tr>
                                            </thead>
                                            <tbody>
                                                @for (SlotRowView slot : teacher.slots())
                                                    <tr class="${slot.bookedByYou() ? "cf-row--booked" : (slot.siblingConflict() || slot.blocked() || slot.taken() ? "cf-row--blocked" : "")}">
                                                        <td data-label="Date &amp; time">
                                                            <div class="cf-cell-stack">
                                                                <strong class="b3c-num">${slot.dayLabel()}</strong>
                                                                <span class="cf-cell-sub b3c-num">${slot.timeRangeLabel()}</span>
                                                                @if (events.size() > 1 && !slot.eventTitle().isBlank())
                                                                    <span class="cf-cell-sub">${slot.eventTitle()}</span>
                                                                @endif
                                                            </div>
                                                        </td>
                                                        <td data-label="Location &amp; mode">
                                                            <div class="cf-cell-stack">
                                                                <span>${slot.meetingModeLabel()}</span>
                                                                @if (!slot.locationLabel().isBlank())
                                                                    <span class="cf-cell-sub">${slot.locationLabel()}</span>
                                                                @endif
                                                            </div>
                                                        </td>
                                                        <td data-label="Availability">
                                                            @if (slot.bookable())
                                                                <span class="cf-tag cf-tag--open">Open</span>
                                                            @elseif (slot.bookedByYou())
                                                                <div class="cf-cell-stack">
                                                                    <span class="cf-tag cf-tag--booked">Booked by you</span>
                                                                    @if (slot.ownBookingStudentName() != null)
                                                                        <span class="cf-cell-sub">For <span data-pii-blur>${slot.ownBookingStudentName()}</span></span>
                                                                    @endif
                                                                </div>
                                                            @elseif (slot.siblingConflict())
                                                                <div class="cf-cell-stack">
                                                                    <span class="cf-tag cf-tag--blocked">Sibling conflict</span>
                                                                    <span class="cf-cell-sub">
                                                                        Overlaps
                                                                        @if (slot.siblingConflictStudentName() != null && !slot.siblingConflictStudentName().isBlank())
                                                                            <span data-pii-blur>${slot.siblingConflictStudentName()}</span>'s conference
                                                                        @else
                                                                            another family conference
                                                                        @endif
                                                                        @if (slot.minSiblingBufferMinutes() > 0)
                                                                            (<span class="b3c-num">${slot.minSiblingBufferMinutes()}</span> min buffer)
                                                                        @endif
                                                                    </span>
                                                                </div>
                                                            @elseif (slot.taken())
                                                                <span class="cf-tag">Booked</span>
                                                            @else
                                                                <span class="cf-tag cf-tag--blocked">Unavailable</span>
                                                            @endif
                                                        </td>
                                                        <td data-label="Action" class="b3c-table-wide__actions">
                                                            @if (slot.bookable())
                                                                <details class="pt-disclosure">
                                                                    <summary class="app-button app-button--main">Select time</summary>
                                                                    <form method="post" action="/portal/conferences/book" class="cf-form-grid pt-card-actions">
                                                                        @template.layout.csrf()
                                                                        <input type="hidden" name="slotId" value="${slot.slotId()}">
                                                                        <input type="hidden" name="studentId" value="${child.studentId()}">
                                                                        @if (selectedEventId != null)
                                                                            <input type="hidden" name="eventId" value="${selectedEventId}">
                                                                        @endif
                                                                        <input type="hidden" name="interpreterToggleSubmitted" value="1">

                                                                        <div class="app-field">
                                                                            <label class="app-field__label" for="mode-${child.studentId()}-${slot.slotId()}">Meeting mode</label>
                                                                            @if (slot.allowInPerson() && slot.allowVirtual())
                                                                                <select id="mode-${child.studentId()}-${slot.slotId()}" class="app-field__select" name="meetingMode">
                                                                                    <option value="in_person" selected>In person</option>
                                                                                    <option value="virtual">Virtual</option>
                                                                                </select>
                                                                            @elseif (slot.allowVirtual())
                                                                                <input type="hidden" name="meetingMode" value="virtual">
                                                                                <span class="cf-tag cf-tag--virtual">Virtual</span>
                                                                            @else
                                                                                <input type="hidden" name="meetingMode" value="in_person">
                                                                                <span class="cf-tag cf-tag--booked">In person</span>
                                                                            @endif
                                                                        </div>

                                                                        <div class="app-field">
                                                                            <label class="app-field__label" for="lang-${child.studentId()}-${slot.slotId()}">Interpreter language</label>
                                                                            <select id="lang-${child.studentId()}-${slot.slotId()}" class="app-field__select" name="interpreterLanguage">
                                                                                <option value="">School default</option>
                                                                                @for (String lang : interpreterLanguages)
                                                                                    <option value="${lang}" selected="${guardian.preferredLanguage() != null && guardian.preferredLanguage().equalsIgnoreCase(lang)}">${lang}</option>
                                                                                @endfor
                                                                            </select>
                                                                        </div>

                                                                        <label class="app-check cf-form-grid__full">
                                                                            <input class="app-check__input" type="checkbox" name="interpreterNeeded" value="true" checked="${guardian.interpreterNeeded()}">
                                                                            <span>Request a language interpreter for this conference</span>
                                                                        </label>

                                                                        <div class="app-field cf-form-grid__full">
                                                                            <label class="app-field__label" for="notes-${child.studentId()}-${slot.slotId()}">Notes for teacher (optional)</label>
                                                                            <textarea id="notes-${child.studentId()}-${slot.slotId()}"
                                                                                      class="app-field__input app-field__input--multiline"
                                                                                      name="guardianNotes"
                                                                                      maxlength="1000"
                                                                                      rows="2"
                                                                                      placeholder="Optional topics or questions you would like to discuss"></textarea>
                                                                        </div>

                                                                        <div class="cf-form-actions">
                                                                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "event_available")Confirm booking</button>
                                                                        </div>
                                                                    </form>
                                                                </details>
                                                            @elseif (slot.bookedByYou() && slot.ownBookingId() != null)
                                                                <a class="app-button app-button--standard" href="/portal/conferences/bookings/${slot.ownBookingId()}.ics">@template.layout.icon(name = "download")Download .ics</a>
                                                            @elseif (slot.siblingConflict())
                                                                <button type="button" class="app-button app-button--standard" disabled>Sibling conflict</button>
                                                            @else
                                                                <button type="button" class="app-button app-button--standard" disabled>Unavailable</button>
                                                            @endif
                                                        </td>
                                                    </tr>
                                                @endfor
                                            </tbody>
                                        </table>
                                    </div>
                                @endif
                            </div>
                        @endfor
                    @endif
                </section>
            @endfor
        @endif
    `
)
