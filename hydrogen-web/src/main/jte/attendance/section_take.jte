@import java.util.List
@import org.hydrogen.domain.attendance.AttendanceQueryService.SectionAttendanceSheet
@import org.hydrogen.web.attendance.TeacherAttendanceController.CodeOption
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param SectionAttendanceSheet sheet
@param List<CodeOption> codeOptions
@param boolean idsToggleOn
@param boolean showIds
@param String notice
@param String error
@param boolean canOpenDesk
!{var sec = sheet.section();}
!{var buildingName = sec.hostSchoolName() != null ? sec.hostSchoolName() : sec.schoolName();}
!{var defaultCode = codeOptions.stream().filter(CodeOption::defaultPresent).map(CodeOption::code).findFirst().orElse(codeOptions.isEmpty() ? "" : codeOptions.get(0).code());}
!{var withKeys = codeOptions.stream().filter(o -> o.shortcut() != null).toList();}
<%-- This sheet may be shown on a classroom smart board, so the class can see it. It carries roll-call for this class
     only: no marks from the student's other periods, no desk codes or their labels, no comments or excuse reasons, no
     links into student records, and SIS IDs only when the user turned them on and privacy blur is off. A row the
     Attendance Desk locked or set shows only that the desk did. --%>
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
        <div class="sx-page" data-attendance-sheet data-default-code="${defaultCode}">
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

            @if (!privacyBlurred)
                <form method="post" action="/attendance/sections/${sec.sectionId()}/ids" class="sx-inline">
                    @template.layout.csrf()
                    <input type="hidden" name="date" value="${sheet.attendanceDate().toString()}">
                    <input type="hidden" name="show" value="${idsToggleOn ? "false" : "true"}">
                    <button type="submit" class="sx-button sx-button-quiet" aria-pressed="${idsToggleOn ? "true" : "false"}" data-show-ids-toggle>
                        ${idsToggleOn ? "Hide IDs" : "Show IDs"}
                    </button>
                </form>
            @endif

            @if (notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif
            @if (error != null)
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            @if (!withKeys.isEmpty())
                <p class="b3c-note" id="att-keys">
                    Keyboard: focus a row and press
                    @for (var o : withKeys)<kbd>${o.shortcut()}</kbd> (${o.label()}) @endfor
                    to mark it and move to the next student; <kbd>↑</kbd> and <kbd>↓</kbd> move between students.
                </p>
            @endif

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
                            <tr><th scope="col">Student and mark</th></tr>
                        </thead>
                        <tbody>
                            @for (var row : sheet.roster())
                                <tr data-attendance-row
                                    data-student-id="${row.studentId()}"
                                    data-locked="${row.clerkLocked() ? "true" : "false"}"
                                    data-desk-set="${row.deskSet() ? "true" : "false"}"
                                    tabindex="${row.clerkLocked() ? "-1" : "0"}"
                                    aria-label="${row.displayName()}">
                                    <td>
                                        <span data-pii-blur>${row.displayName()}</span>
                                        @if (showIds || row.gradeLevel() != null || row.seatNumber() != null)
                                            <span class="b3c-sec-meta">@if (showIds) ID <span class="b3c-num" data-pii-blur>${row.sisId()}</span>@endif@if (row.gradeLevel() != null) · Grade <span class="b3c-num">${row.gradeLevel()}</span>@endif@if (row.seatNumber() != null) · Seat <span class="b3c-num">${row.seatNumber()}</span>@endif</span>
                                        @endif
                                        <br>
                                        @if (row.clerkLocked())
                                            <span class="b3c-flag b3c-flag-warn" data-locked-badge><span class="b3c-dot" aria-hidden="true"></span>Locked by Attendance Desk</span>
                                            <span class="b3c-sr-only">The Attendance Desk's mark stands and cannot be changed here.</span>
                                        @else
                                            @if (row.deskSet())
                                                <span class="b3c-flag" data-desk-set-badge><span class="b3c-dot" aria-hidden="true"></span>Set by Attendance Desk</span>
                                                <span class="b3c-sr-only">Leave it, or choose a mark below to change it.</span>
                                            @endif
                                            <span class="sx-actions" role="radiogroup" aria-label="Mark for ${row.displayName()}">
                                            @for (var o : codeOptions)
                                                !{var isChecked = !row.deskSet() && o.code().equalsIgnoreCase(row.currentCode());}
                                                <label class="sx-button@if (!isChecked) sx-button-quiet@endif" data-code-option="${o.code()}" data-code-label="${o.label()}" data-shortcut="${o.shortcut()}">
                                                    <input type="radio"
                                                           data-attendance-radio
                                                           name="marks[${row.studentId()}]"
                                                           value="${o.code()}"
                                                           checked="${isChecked}">
                                                    ${o.code()}<span class="b3c-sr-only"> ${o.label()}</span>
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
                    <span class="sx-hint">Students with no mark yet are saved as Present; marks already recorded stay as they are unless you change them. Rows locked by the Attendance Desk are never changed.</span>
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
        <p class="b3c-note">@for (var o : codeOptions)${o.code()} ${o.label()} · @endfor Other marks are recorded by the Attendance Desk.</p>
    `
)
