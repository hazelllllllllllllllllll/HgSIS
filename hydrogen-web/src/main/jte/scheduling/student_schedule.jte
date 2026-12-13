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
    stepper = @`
        @if(hasSteps)
            <span class="b3c-list-meta">Student <b>${neighbors.position()}</b> of <b>${neighbors.total()}</b></span>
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
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item" href="/students/${student.id()}/record${qSuffix}">General / Summary</a></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/guardians${qSuffix}">Family &amp; Contacts</a></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/enrollments${qSuffix}">Enrollment &amp; FTE</a></li>
            <li><a class="b3c-tree-item is-active" href="${currentPath}" aria-current="page">Schedule</a></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/attendance${qSuffix}">Attendance</a></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Current Grades</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Transcript</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">IEP / 504 Plan</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Outreach Log</span></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/history${qSuffix}">Change History</a></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
            @template.layout.student_header(
                displayName = student.displayName(),
                generationCode = student.generationCode(),
                sisId = student.sisId(),
                stateId = student.stateStudentId(),
                gradeLevel = student.gradeLevel(),
                schoolName = student.schoolName(),
                status = student.status(),
                statusLabel = student.statusLabel()
            )
            @if(notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif
            @template.students.problems(form = form)

            <div class="b3c-sec-head">
                <span>Active Schedule</span>
                <span class="b3c-sec-meta"><span class="b3c-num">${activeSchedule.size()}</span> active classes</span>
            </div>
            @if(activeSchedule.isEmpty())
                <p class="b3c-note">No active classes are scheduled for this student.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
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
                                    <th scope="col">Action</th>
                                @endif
                            </tr>
                        </thead>
                        <tbody>
                            @for (var entry : activeSchedule)
                                <tr>
                                    <td class="b3c-num">@if(entry.periodCode() != null)${entry.periodCode()}@else —@endif</td>
                                    <td class="b3c-num">${entry.timeLabel()}</td>
                                    <td>${entry.dayLabel()}</td>
                                    <td><strong>${entry.courseCode()}</strong> · ${entry.courseTitle()}</td>
                                    <td class="b3c-num"><a href="/scheduling/sections/${entry.sectionId()}">${entry.sectionNumber()}</a></td>
                                    <td>${entry.effectiveBuildingName()}</td>
                                    <td>@if(entry.room() != null)${entry.room()}@else Not on file@endif</td>
                                    <td class="b3c-num">@if(entry.seatNumber() != null)${entry.seatNumber()}@else —@endif</td>
                                    <td class="b3c-num">${entry.startDate().toString()}</td>
                                    @if(canEdit)
                                        <td>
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

            @if(canEdit)
                <div class="b3c-sec-head" id="add-class">
                    <span>Add Class Section</span>
                    <span class="b3c-sec-meta">Enforces period overlap, rotation days, and cross-campus travel buffers</span>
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
            @endif

            @if(!pastSchedule.isEmpty())
                <div class="b3c-sec-head">
                    <span>Dropped &amp; Completed Classes</span>
                    <span class="b3c-sec-meta">Preserved in student history</span>
                </div>
                <div class="sx-table-wrap">
                    <table class="b3c-table">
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
                                    <td><strong>${entry.courseCode()}</strong> · ${entry.courseTitle()}</td>
                                    <td class="b3c-num">${entry.sectionNumber()}</td>
                                    <td class="b3c-num">@if(entry.periodCode() != null)${entry.periodCode()}@else —@endif</td>
                                    <td>${entry.effectiveBuildingName()}</td>
                                    <td class="b3c-num">${entry.startDate().toString()}</td>
                                    <td class="b3c-num">@if(entry.endDate() != null)${entry.endDate().toString()}@else —@endif</td>
                                    <td>${entry.status()}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </div>
    `,
    rail = @`
        <a class="b3c-primary sx-rail-primary" href="/students/${student.id()}/record${qSuffix}">Back to Record</a>
        <h2 class="b3c-act-head">Schedule</h2>
        <ul class="b3c-act-list">
            <li><a class="b3c-act-link" href="/scheduling">Master Schedule</a></li>
            <li><a class="b3c-act-link" href="/students/${student.id()}/attendance${qSuffix}">Attendance</a></li>
            <li><a class="b3c-act-link" href="/students/${student.id()}/enrollments${qSuffix}">Enrollment &amp; FTE</a></li>
            <li><a class="b3c-act-link" href="/students/${student.id()}/history${qSuffix}">Change History</a></li>
        </ul>
    `
)
