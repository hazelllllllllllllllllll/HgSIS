@import java.util.List
@import org.hydrogen.domain.attendance.AttendanceQueryService.SectionAttendanceSheet
@import org.hydrogen.domain.grading.gradebook.GradebookModels.AccessibleSection
@import org.hydrogen.web.attendance.TeacherAttendanceController.CodeOption
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param SectionAttendanceSheet sheet
@param List<CodeOption> codeOptions
@param List<AccessibleSection> accessibleSections = java.util.List.of()
@param org.hydrogen.domain.classes.ClassWorkspaceModels.ClassHeaderContext classHeader = null
@param boolean idsToggleOn
@param boolean showIds
@param String notice
@param String error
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
    linkModuleCrumb = false,
    stepper = @`
        @if (classHeader == null)
            <span class="b3c-list-meta">
                <b>${sec.courseCode()}</b> §${sec.sectionNumber()}
                @if (sec.periodCode() != null) · Period <b class="b3c-num">${sec.periodCode()}</b>@endif
                · <span class="b3c-num">${sheet.attendanceDate().toString()}</span>
            </span>
        @endif
    `,
    heading = classHeader != null ? null : sec.courseTitle(),
    recordHeader = @`
        @if (classHeader != null)
            @template.classes.class_header(header = classHeader, activeTab = "attendance", dateParam = sheet.attendanceDate().toString())
        @endif
    `,
    headerActions = @`
        @if (classHeader == null)
            <a class="app-button app-button--standard" href="/gradebook/sections/${sec.sectionId()}">@template.layout.icon(name = "grading")Gradebook</a>
        @endif
    `,
    pivots = @`
        @if (classHeader != null)
            @template.classes.class_pivots(header = classHeader, activeTab = "attendance", dateParam = sheet.attendanceDate().toString())
        @else
            @template.layout.pivot(label = "Class attendance", href = "/attendance/sections/" + sec.sectionId() + "?date=" + sheet.attendanceDate().toString(), current = true)
            @template.layout.pivot(label = "Seating chart", href = "/attendance/sections/" + sec.sectionId() + "/seating?date=" + sheet.attendanceDate().toString(), current = false)
        @endif
    `,
    extraCss = "/css/students.css,/css/class_workspace.css",
    main = @`
        <div class="sx-page" data-attendance-sheet data-default-code="${defaultCode}">
            <p class="b3c-ids b3c-ids--sheet">
                <span><b>${sec.courseCode()}</b> <span class="b3c-num">§${sec.sectionNumber()}</span></span>
                <span>${buildingName}</span>
                @if (sec.room() != null)<span>Room ${sec.room()}</span>@endif
                @if (sec.periodCode() != null)<span>Period <span class="b3c-num">${sec.periodCode()}</span> (<span class="b3c-num">${sec.instructionalMinutes()}</span> min)</span>@endif
            </p>

            <div class="b3c-filter">
                <form method="get" action="/attendance/sections/${sec.sectionId()}" class="sx-actions">
                    <label for="att-date">Date</label>
                    <input id="att-date" type="date" name="date" class="app-field__input" value="${sheet.attendanceDate().toString()}">
                    <button type="submit" class="sx-button sx-button-quiet">Load date</button>
                </form>
                @if (classHeader == null && accessibleSections != null && accessibleSections.size() > 1)
                    <form method="get" action="/attendance/sections/switch" class="sx-actions" data-section-switcher>
                        <input type="hidden" name="date" value="${sheet.attendanceDate().toString()}">
                        <label for="att-section-switch">Class</label>
                        <select id="att-section-switch" name="sectionId" class="app-field__select">
                            @for (var entry : accessibleSections)
                                !{var opt = entry.section();}
                                <option value="${opt.sectionId()}" selected="${opt.sectionId() == sec.sectionId()}">@if (opt.periodCode() != null)${opt.periodCode()} · @endif${opt.courseCode()} §${opt.sectionNumber()} · ${opt.courseTitle()}</option>
                            @endfor
                        </select>
                        <button type="submit" class="sx-button sx-button-quiet">Switch</button>
                    </form>
                @endif
                @if (sec.submitted())
                    <span class="b3c-chip b3c-chip--ok">Submitted@if (sec.submittedByName() != null) by ${sec.submittedByName()}@endif</span>
                @else
                    <span class="b3c-chip b3c-chip--warn">Not yet submitted</span>
                @endif
            </div>

            @if (notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif
            @if (error != null)
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            <section class="b3c-box" aria-labelledby="roll-call-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="roll-call-title">Class attendance</h2>
                    <span class="b3c-box__meta" data-attendance-summary aria-live="polite">Roster: <span class="b3c-num">${sheet.roster().size()}</span></span>
                </div>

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

                <p class="b3c-note sis-code-key">Marks: @for (var o : codeOptions)<b>${o.code()}</b> ${o.label()} · @endfor Other marks are recorded by the Attendance Desk.</p>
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
                        <button type="button" class="sx-button sx-button-quiet" data-mark-all-present>Mark All Unmarked Present</button>
                        <button type="submit" class="sx-button" data-attendance-submit>Submit Attendance</button>
                    </div>

                    @if (sheet.roster().isEmpty())
                        <p class="b3c-note">No students are actively scheduled in this section on ${sheet.attendanceDate().toString()}.</p>
                    @else
                        <div class="b3c-box__scroll">
                        <table class="b3c-table-wide" data-no-row-select aria-describedby="att-keys">
                            <caption class="b3c-sr-only">Roster for ${sec.courseCode()} §${sec.sectionNumber()} on ${sheet.attendanceDate().toString()}</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col" class="b3c-table-wide__actions">Mark</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : sheet.roster())
                                    <tr data-attendance-row
                                        data-student-id="${row.studentId()}"
                                        data-locked="${row.clerkLocked() ? "true" : "false"}"
                                        data-desk-set="${row.deskSet() ? "true" : "false"}"
                                        tabindex="${row.clerkLocked() ? "-1" : "0"}"
                                        aria-label="${row.displayName()}">
                                        <th scope="row">
                                            <span data-pii-blur>${row.displayName()}</span>
                                            @if (showIds || row.gradeLevel() != null || row.seatNumber() != null)
                                                <span class="b3c-sec-meta">@if (showIds) ID <span class="b3c-num" data-pii-blur>${row.sisId()}</span>@endif@if (row.gradeLevel() != null) · Grade <span class="b3c-num">${row.gradeLevel()}</span>@endif@if (row.seatNumber() != null) · Seat <span class="b3c-num">${row.seatNumber()}</span>@endif</span>
                                            @endif
                                        </th>
                                        <td class="b3c-table-wide__actions">
                                            @if (row.clerkLocked())
                                                <span class="b3c-flag b3c-flag-warn" data-locked-badge><span class="b3c-dot" aria-hidden="true"></span>Locked by Attendance Desk</span>
                                                <span class="b3c-sr-only">The Attendance Desk's mark stands and cannot be changed here.</span>
                                            @else
                                                <div class="b3c-inline-actions">
                                                    @if (row.deskSet())
                                                        <span class="b3c-flag" data-desk-set-badge><span class="b3c-dot" aria-hidden="true"></span>Set by Attendance Desk</span>
                                                        <span class="b3c-sr-only">Leave it, or choose a mark beside it to change it.</span>
                                                    @endif
                                                    <span class="b3c-inline-actions" role="radiogroup" aria-label="Mark for ${row.displayName()}">
                                                    @for (var o : codeOptions)
                                                        !{var isChecked = !row.deskSet() && o.code().equalsIgnoreCase(row.currentCode());}
                                                        <label class="sx-button@if (!isChecked) sx-button-quiet@endif" data-code-option="${o.code()}" data-code-label="${o.label()}" data-shortcut="${o.shortcut()}">
                                                            <input type="radio"
                                                                   class="visually-hidden b3c-sr-only"
                                                                   data-attendance-radio
                                                                   name="marks[${row.studentId()}]"
                                                                   value="${o.code()}"
                                                                   checked="${isChecked}">
                                                            ${o.code()}<span class="b3c-sr-only"> ${o.label()}</span>
                                                        </label>
                                                    @endfor
                                                    </span>
                                                </div>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                        </div>
                    @endif

                    <div class="sx-actions">
                        <span class="sx-hint">Students with no mark yet are saved as Present; marks already recorded stay as they are unless you change them. Rows locked by the Attendance Desk are never changed.</span>
                        <button type="submit" class="sx-button">Submit Attendance</button>
                    </div>
                </form>
            </section>
        </div>
        <script src="/js/attendance_grid.js" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
