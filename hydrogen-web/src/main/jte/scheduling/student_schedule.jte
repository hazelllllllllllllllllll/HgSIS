@import java.net.URLEncoder
@import java.nio.charset.StandardCharsets
@import java.util.List
@import org.hydrogen.domain.enrollment.Neighbors
@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.scheduling.Section
@import org.hydrogen.domain.scheduling.StudentScheduleEntry
@import org.hydrogen.web.students.FormState
@param String districtName
@param boolean privacyBlurred
@param Student student
@param String q
@param Neighbors neighbors
@param boolean canEdit
@param List<StudentScheduleEntry> activeSchedule
@param List<StudentScheduleEntry> pastSchedule
@param List<Section> availableSections
@param boolean offerOverride
@param java.util.Set<Long> droppableScheduleIds
@param String today
@param String notice
@param FormState form
!{
    String qSuffix = q == null || q.isEmpty() ? "" : "?q=" + URLEncoder.encode(q, StandardCharsets.UTF_8);
    String currentPath = "/students/" + student.id() + "/schedule" + qSuffix;
    String listHref = q == null || q.isEmpty() ? "/students" : "/students?q=" + URLEncoder.encode(q, StandardCharsets.UTF_8);
    boolean hasSteps = neighbors.position() > 0;
}
@template.layout.b3c_shell(
    pageTitle = "Student record · Schedule",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    extraCss = "/css/students.css",
    headerActions = @`
        <a class="app-button app-button--standard" href="/students/${student.id()}/schedule/pdf">@template.layout.icon(name = "picture_as_pdf")Print Schedule</a>
        <a class="app-button app-button--standard" href="/students/${student.id()}/first-day-sheet/pdf">@template.layout.icon(name = "description")First Day Sheet</a>
    `,
    stepper = @`
        @if(hasSteps)
            <span class="b3c-list-meta">Student <b class="b3c-num">${neighbors.position()}</b> of <b class="b3c-num">${neighbors.total()}</b></span>
            @if (neighbors.previousId() != null)
                <a class="b3c-step" href="/students/${neighbors.previousId()}/schedule${qSuffix}" rel="prev">‹ Prev</a>
            @else
                <span class="b3c-step" aria-disabled="true">‹ Prev</span>
            @endif
            @if (neighbors.nextId() != null)
                <a class="b3c-step" href="/students/${neighbors.nextId()}/schedule${qSuffix}" rel="next">Next ›</a>
            @else
                <span class="b3c-step" aria-disabled="true">Next ›</span>
            @endif
        @else
            <a class="b3c-step" href="${listHref}">‹ Student list</a>
        @endif
    `,
    recordHeader = @`
        @template.layout.student_header(
            displayName = student.displayName(),
            generationCode = student.generationCode(),
            sisId = student.sisId(),
            stateId = student.stateStudentId(),
            gradeLevel = student.gradeLevel(),
            schoolName = student.schoolName(),
            status = student.status(),
            statusLabel = student.statusLabel(),
            preferredName = student.preferredFirstName(),
            compact = true,
            extraFlags = @`
                @for (var chip : org.hydrogen.web.students.StudentFrame.safetyChipsFor(student.id(), qSuffix))
                    <a class="b3c-chip ${chip.chipClass()}" href="${chip.href()}">@template.layout.icon(name = chip.icon())${chip.label()}</a>
                @endfor
            `,
            actions = @`@template.layout.student_actions(studentId = student.id(), qSuffix = qSuffix, canEdit = canEdit, showAbsence = org.hydrogen.web.students.StudentFrame.canLogAbsence())`
        )
    `,
    pivots = @`@template.layout.student_pivots(studentId = student.id(), qSuffix = qSuffix, current = "schedule")`,
    main = @`
        <div class="sx-page">
            @if(notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif
            @template.students.problems(form = form)

            <section class="b3c-box b3c-box--flush" aria-labelledby="active-sched-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="active-sched-title">Active Schedule</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${activeSchedule.size()}</span> active classes</span>
                </div>
                @if(activeSchedule.isEmpty())
                    <p class="b3c-box__empty">No active classes are scheduled for this student.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Active class schedule</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Period</th>
                                    <th scope="col">Time</th>
                                    <th scope="col">Days</th>
                                    <th scope="col">Course</th>
                                    <th scope="col">Section</th>
                                    <th scope="col">Building</th>
                                    <th scope="col">Room</th>
                                    <th scope="col">Seat</th>
                                    <th scope="col">Start date</th>
                                    @if(canEdit)
                                        <th scope="col" class="b3c-table-wide__actions">Action</th>
                                    @endif
                                </tr>
                            </thead>
                            <tbody>
                                @for (var entry : activeSchedule)
                                    <tr>
                                        <td class="b3c-num">@if(entry.periodCode() != null)${entry.periodCode()}@else —@endif</td>
                                        <td class="b3c-num">${entry.timeLabel()}</td>
                                        <td>${entry.dayLabel()}</td>
                                        <td class="admin-list__name">${entry.courseCode()} <span class="b3c-quiet">· ${entry.courseTitle()}</span></td>
                                        <td class="b3c-num"><a href="/scheduling/sections/${entry.sectionId()}">${entry.sectionNumber()}</a></td>
                                        <td>${entry.effectiveBuildingName()}</td>
                                        <td>@if(entry.room() != null)${entry.room()}@else<span class="b3c-quiet">Not on file</span>@endif</td>
                                        <td class="b3c-num">@if(entry.seatNumber() != null)${entry.seatNumber()}@else —@endif</td>
                                        <td class="b3c-num">${entry.startDate().toString()}</td>
                                        @if(canEdit)
                                            <td class="b3c-table-wide__actions">
                                                @if("dropped".equals(entry.status()) && entry.endDate() != null)
                                                    Leaves <span class="b3c-num">${entry.endDate().toString()}</span>
                                                @elseif(!droppableScheduleIds.contains(entry.scheduleId()))
                                                    —
                                                @else
                                                    <form method="post" action="/students/${student.id()}/schedule/${entry.scheduleId()}/drop" class="sx-inline">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="q" value="${q}">
                                                        <input type="hidden" name="endDate" value="${today}">
                                                        <button type="submit" class="sx-button sx-button-quiet">Drop</button>
                                                    </form>
                                                @endif
                                            </td>
                                        @endif
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if(canEdit)
                <section class="b3c-box" id="add-class" aria-labelledby="add-class-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="add-class-title">Add Class Section</h2>
                        <span class="b3c-box__meta">Enforces period overlap, rotation days, and cross-campus travel buffers</span>
                    </div>
                    @if(offerOverride)
                        <form method="post" action="/students/${student.id()}/schedule" class="sx-form" aria-label="Confirm adding over capacity">
                            @template.layout.csrf()
                            <p class="sx-notice" role="alert">This section is full. Adding the class anyway puts it over its seat limit, and the override is recorded under your name.</p>
                            <input type="hidden" name="q" value="${q}">
                            <input type="hidden" name="sectionId" value="${form.v("sectionId")}">
                            <input type="hidden" name="startDate" value="${form.v("startDate")}">
                            <input type="hidden" name="seatNumber" value="${form.v("seatNumber")}">
                            <input type="hidden" name="overrideCapacity" value="1">
                            <div class="sx-actions">
                                <button type="submit" class="sx-button">Add anyway</button>
                            </div>
                        </form>
                    @endif
                    <form method="post" action="/students/${student.id()}/schedule" class="sx-form">
                        @template.layout.csrf()
                        <input type="hidden" name="q" value="${q}">
                        <div class="sx-field">
                            <label for="sc-section">Section <span class="sx-req">(required)</span></label>
                            <select id="sc-section" name="sectionId" required>
                                <option value="">Choose section</option>
                                @for (var sec : availableSections)
                                    <option value="${sec.id()}" selected="${form.is("sectionId", Long.toString(sec.id()))}">${sec.periodCode() != null ? sec.periodCode() : "Unsched"} (${sec.dayLabel()}) · ${sec.courseCode()} §${sec.sectionNumber()} · ${sec.effectiveSchoolName()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="sc-start">Start date <span class="sx-req">(required)</span></label>
                            <input id="sc-start" type="date" name="startDate" value="${!form.v("startDate").isEmpty() ? form.v("startDate") : today}" required>
                        </div>
                        <div class="sx-field">
                            <label for="sc-seat">Seat</label>
                            <input id="sc-seat" name="seatNumber" value="${form.v("seatNumber")}" autocomplete="off">
                        </div>
                        <div class="sx-actions">
                            <button type="submit" class="sx-button">Add to Schedule</button>
                        </div>
                    </form>
                </section>
            @endif

            @if(!pastSchedule.isEmpty())
                <section class="b3c-box b3c-box--flush" aria-labelledby="past-sched-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="past-sched-title">Dropped &amp; Completed Classes</h2>
                        <span class="b3c-box__meta">Preserved in student history</span>
                    </div>
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Past and dropped classes</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Course</th>
                                    <th scope="col">Section</th>
                                    <th scope="col">Period</th>
                                    <th scope="col">Building</th>
                                    <th scope="col">Start date</th>
                                    <th scope="col">End date</th>
                                    <th scope="col">Status</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var entry : pastSchedule)
                                    <tr>
                                        <td class="admin-list__name">${entry.courseCode()} <span class="b3c-quiet">· ${entry.courseTitle()}</span></td>
                                        <td class="b3c-num">${entry.sectionNumber()}</td>
                                        <td class="b3c-num">@if(entry.periodCode() != null)${entry.periodCode()}@else —@endif</td>
                                        <td>${entry.effectiveBuildingName()}</td>
                                        <td class="b3c-num">${entry.startDate().toString()}</td>
                                        <td class="b3c-num">@if(entry.endDate() != null)${entry.endDate().toString()}@else —@endif</td>
                                        <td><span class="b3c-chip">${entry.status() == null || entry.status().isBlank() ? "" : Character.toUpperCase(entry.status().charAt(0)) + entry.status().substring(1).replace('_', ' ')}</span></td>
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
