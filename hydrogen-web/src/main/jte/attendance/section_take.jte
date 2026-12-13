@import org.hydrogen.domain.attendance.AttendanceCode
@import org.hydrogen.domain.attendance.AttendanceQueryService.SectionAttendanceSheet
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param SectionAttendanceSheet sheet
@param String notice
@param String error
@param boolean canOpenDesk
!{var sec = sheet.section();}
!{var buildingName = sec.hostSchoolName() != null ? sec.hostSchoolName() : sec.schoolName();}
<%-- This sheet may be shown on a classroom display, so it carries roll-call only: no clerk comments, excuse
     reasons or office codes. A row the Attendance Desk has locked shows the lock and nothing about the mark. --%>
@template.layout.b3c_shell(
    pageTitle = "Take Attendance · " + sec.courseCode() + " §" + sec.sectionNumber(),
    districtName = districtName,
    schoolName = buildingName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Attendance",
    stepper = @`
        <span class="b3c-list-meta">
            <b>${sec.courseCode()}</b> §${sec.sectionNumber()}
            @if (sec.periodCode() != null) · Period <b class="b3c-num">${sec.periodCode()}</b>@endif
            · <span class="b3c-num">${sheet.attendanceDate().toString()}</span>
        </span>
    `,
    tree = @`
        <ul class="b3c-tree-list">
            <li><span class="b3c-tree-item is-active" aria-current="page">Take Class Attendance</span></li>
            @if (canOpenDesk)
                <li><a class="b3c-tree-item" href="/attendance/clerk?date=${sheet.attendanceDate().toString()}">Attendance Desk</a></li>
                <li><a class="b3c-tree-item" href="/attendance/excuses">Absence Excuses</a></li>
            @endif
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page" data-attendance-sheet>
            <div class="b3c-sec-head">
                <span>${sec.courseCode()} · ${sec.courseTitle()} (§${sec.sectionNumber()})</span>
                <span class="b3c-sec-meta">
                    ${buildingName}
                    @if (sec.room() != null) · Room ${sec.room()}@endif
                    @if (sec.periodCode() != null) · Period ${sec.periodCode()} (${sec.instructionalMinutes()} min)@endif
                </span>
            </div>

            <form method="get" action="/attendance/sections/${sec.sectionId()}" class="sx-form">
                <div class="sx-field">
                    <label for="att-date">Date</label>
                    <input id="att-date" type="date" name="date" value="${sheet.attendanceDate().toString()}">
                </div>
                <div class="sx-actions">
                    <button type="submit" class="sx-button sx-button-quiet">Load date</button>
                    @if (sec.submitted())
                        <span class="b3c-flag"><span class="b3c-dot" aria-hidden="true"></span>Submitted@if (sec.submittedByName() != null) by ${sec.submittedByName()}@endif</span>
                    @else
                        <span class="b3c-flag b3c-flag-warn"><span class="b3c-dot" aria-hidden="true"></span>Not yet submitted</span>
                    @endif
                </div>
            </form>

            @if (notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif
            @if (error != null)
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            <p class="b3c-note" id="att-keys">
                Keyboard: focus a row and press <kbd>P</kbd>, <kbd>A</kbd> or <kbd>T</kbd> to mark it and move to the next
                student; <kbd>↑</kbd> and <kbd>↓</kbd> move between students.
            </p>

            <form method="post" action="/attendance/sections/${sec.sectionId()}">
                @template.layout.csrf()
                <input type="hidden" name="date" value="${sheet.attendanceDate().toString()}">

                <div class="sx-actions">
                    <span class="b3c-sec-meta" data-attendance-summary aria-live="polite">Roster: ${sheet.roster().size()}</span>
                    <button type="button" class="sx-button sx-button-quiet" data-mark-all-present>Mark All Unmarked Present</button>
                    <button type="submit" class="sx-button" data-attendance-submit>Submit Attendance</button>
                </div>

                @if (sheet.roster().isEmpty())
                    <p class="b3c-note">No students are actively scheduled in this section on ${sheet.attendanceDate().toString()}.</p>
                @else
                    <table class="b3c-table" aria-describedby="att-keys">
                        <caption class="b3c-sr-only">Roster for ${sec.courseCode()} §${sec.sectionNumber()} on ${sheet.attendanceDate().toString()}</caption>
                        <thead>
                            <tr><th scope="col">Student</th><th scope="col">Mark</th></tr>
                        </thead>
                        <tbody>
                            @for (var row : sheet.roster())
                                <tr data-attendance-row
                                    data-student-id="${row.studentId()}"
                                    data-locked="${row.clerkLocked() ? "true" : "false"}"
                                    tabindex="${row.clerkLocked() ? "-1" : "0"}"
                                    aria-label="${row.displayName()}">
                                    <td>
                                        <a href="/students/${row.studentId()}/attendance" data-pii-blur>${row.displayName()}</a>
                                        <br><span class="b3c-sec-meta">ID <span class="b3c-num" data-pii-blur>${row.sisId()}</span>@if (row.gradeLevel() != null) · Grade <span class="b3c-num">${row.gradeLevel()}</span>@endif@if (row.seatNumber() != null) · Seat <span class="b3c-num">${row.seatNumber()}</span>@endif</span>
                                        @if (!row.earlierMarks().isEmpty())
                                            <br><span class="b3c-sec-meta">Earlier today:
                                            @for (var prev : row.earlierMarks())
                                                !{var teacherCode = sheet.teacherCodes().stream().anyMatch(c -> c.code().equalsIgnoreCase(prev.code()));}
                                                <span class="b3c-num">${prev.periodCode()}</span> @if (teacherCode)${prev.code()}@else Desk@endif
                                            @endfor
                                            </span>
                                        @endif
                                    </td>
                                    <td>
                                        @if (row.clerkLocked())
                                            <span class="b3c-flag b3c-flag-warn" data-locked-badge><span class="b3c-dot" aria-hidden="true"></span>Locked by Attendance Desk</span>
                                            <span class="b3c-sr-only">The Attendance Desk's mark stands and cannot be changed here.</span>
                                        @else
                                            <span role="radiogroup" aria-label="Mark for ${row.displayName()}">
                                            @for (AttendanceCode code : sheet.teacherCodes())
                                                !{var isChecked = code.code().equalsIgnoreCase(row.currentCode());}
                                                <label class="sx-button@if (!isChecked) sx-button-quiet@endif" data-code-option="${code.code()}">
                                                    <input type="radio"
                                                           data-attendance-radio
                                                           name="marks[${row.studentId()}]"
                                                           value="${code.code()}"
                                                           checked="${isChecked}">
                                                    ${code.code()} ${code.label()}
                                                </label>
                                            @endfor
                                            </span>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                @endif

                <div class="sx-actions">
                    <span class="sx-hint">Students left unmarked are saved as Present. Rows locked by the Attendance Desk are never changed.</span>
                    <button type="submit" class="sx-button">Submit Attendance</button>
                </div>
            </form>
        </div>
        <script src="/js/attendance_grid.js" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `,
    rail = @`
        <h2 class="b3c-act-head">Attendance</h2>
        <ul class="b3c-act-list">
            @if (canOpenDesk)
                <li><a class="b3c-act-link" href="/attendance/clerk?date=${sheet.attendanceDate().toString()}">Attendance Desk</a></li>
                <li><a class="b3c-act-link" href="/attendance/excuses">Absence Excuses</a></li>
            @endif
        </ul>
        <h2 class="b3c-act-head">Marks</h2>
        <p class="b3c-note">P Present · A Absent · T Tardy. Excused and other marks are recorded by the Attendance Desk.</p>
    `
)
