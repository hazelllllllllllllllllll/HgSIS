@import java.time.LocalDate
@import java.util.List
@import org.hydrogen.domain.attendance.AttendanceCode
@import org.hydrogen.domain.attendance.AttendanceQueryService.AbsenceExcuseView
@import org.hydrogen.domain.attendance.AttendanceQueryService.ClerkDailyRow
@import org.hydrogen.domain.attendance.AttendanceQueryService.ClerkStudentOption
@import org.hydrogen.domain.attendance.AttendanceQueryService.SchoolSummary
@import org.hydrogen.domain.attendance.AttendanceQueryService.UnsubmittedSectionRow
@param String districtName
@param String schoolScopeName
@param boolean privacyBlurred
@param String currentPath
@param LocalDate date
@param Long schoolFilter
@param List<SchoolSummary> schools
@param boolean canWrite
@param List<AttendanceCode> allCodes
@param List<UnsubmittedSectionRow> unsubmitted
@param List<ClerkDailyRow> dailyRows
@param List<AbsenceExcuseView> pendingExcuses
@param List<ClerkStudentOption> students
@param String notice
@param String error
@template.layout.b3c_shell(
    pageTitle = "Attendance Desk",
    districtName = districtName,
    schoolName = schoolScopeName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Attendance",
    stepper = @`
        <span class="b3c-list-meta">
            Date <b class="b3c-num">${date.toString()}</b>
            · Unsubmitted: <b class="b3c-num">${unsubmitted.size()}</b>
            · Pending Excuses: <b class="b3c-num">${pendingExcuses.size()}</b>
        </span>
    `,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item is-active" href="/attendance/clerk?date=${date.toString()}" aria-current="page">Attendance Desk</a></li>
            <li><a class="b3c-tree-item" href="/attendance/excuses">Absence Excuses</a></li>
            <li><a class="b3c-tree-item" href="#barcode-checkin">Barcode Check-In</a></li>
            <li><a class="b3c-tree-item" href="#barcode-checkout">Barcode Check-Out</a></li>
            <li><a class="b3c-tree-item" href="#unsubmitted-sections">Missing Classes</a></li>
            <li><a class="b3c-tree-item" href="#clerk-override">Clerk Override</a></li>
            <li><a class="b3c-tree-item" href="#daily-rollup">Daily Rollup</a></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
            <h1 class="b3c-name">Attendance Desk</h1>

            <form method="get" action="/attendance/clerk" class="sx-form">
                <div class="sx-field">
                    <label for="desk-date">Attendance Date</label>
                    <input id="desk-date" type="date" name="date" value="${date.toString()}">
                </div>
                @if (schools.size() > 1)
                    <div class="sx-field">
                        <label for="desk-school">School</label>
                        <select id="desk-school" name="schoolId">
                            <option value="">All Accessible Schools</option>
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${schoolFilter != null && schoolFilter == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @endif
                <div class="sx-actions">
                    <button type="submit" class="sx-button">Apply Filter</button>
                </div>
            </form>

            @if (notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif
            @if (error != null)
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            @if (canWrite)
                <div class="b3c-sec-head" id="barcode-checkin">
                    <span>@template.layout.icon(name = "qr_code_scanner")Barcode Check-In / Tardy Scan</span>
                    <span class="b3c-sec-meta">Locks current period with source = barcode and updates daily rollup</span>
                </div>
                <form method="post" action="/attendance/barcode" class="sx-form">
                    @template.layout.csrf()
                    <input type="hidden" name="date" value="${date.toString()}">
                    @if (schoolFilter != null)
                        <input type="hidden" name="schoolId" value="${schoolFilter}">
                    @endif
                    <div class="sx-field">
                        <label for="barcode-sis">Student ID Scan <span class="sx-req">(required)</span></label>
                        <input id="barcode-sis" name="sisId" type="text" required autocomplete="off" placeholder="Scan badge or type SIS ID">
                    </div>
                    <div class="sx-field">
                        <label for="barcode-time">Arrival Time</label>
                        <input id="barcode-time" name="scanTime" type="time">
                    </div>
                    <div class="sx-field">
                        <label for="barcode-reason">Reason Code (blank = auto T/P)</label>
                        <select id="barcode-reason" name="reasonCode">
                            <option value="">Auto (Tardy after bell / Present)</option>
                            @for (var code : allCodes)
                                <option value="${code.code()}">${code.code()} · ${code.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="sx-field">
                        <label for="barcode-comment">Note</label>
                        <input id="barcode-comment" name="comment" type="text" maxlength="400" autocomplete="off">
                    </div>
                    <div class="sx-actions">
                        <button type="submit" class="sx-button">Record Barcode Check-In</button>
                    </div>
                </form>

                <div class="b3c-sec-head" id="barcode-checkout">
                    <span>Barcode Check-Out / Early Dismissal</span>
                    <span class="b3c-sec-meta">Ends the current period at the scan time and marks the rest of the day</span>
                </div>
                <form method="post" action="/attendance/barcode/checkout" class="sx-form">
                    @template.layout.csrf()
                    <input type="hidden" name="date" value="${date.toString()}">
                    @if (schoolFilter != null)
                        <input type="hidden" name="schoolId" value="${schoolFilter}">
                    @endif
                    <div class="sx-field">
                        <label for="checkout-sis">Student ID Scan <span class="sx-req">(required)</span></label>
                        <input id="checkout-sis" name="sisId" type="text" required autocomplete="off" placeholder="Scan badge or type SIS ID">
                    </div>
                    <div class="sx-field">
                        <label for="checkout-time">Departure Time</label>
                        <input id="checkout-time" name="scanTime" type="time">
                    </div>
                    <div class="sx-field">
                        <label for="checkout-reason">Code for the Rest of the Day (blank = excused)</label>
                        <select id="checkout-reason" name="reasonCode">
                            <option value="">Excused absence</option>
                            @for (var code : allCodes)
                                @if (!code.countsAsPresent())
                                    <option value="${code.code()}">${code.code()} · ${code.label()}</option>
                                @endif
                            @endfor
                        </select>
                    </div>
                    <div class="sx-field">
                        <label for="checkout-comment">Note</label>
                        <input id="checkout-comment" name="comment" type="text" maxlength="400" autocomplete="off">
                    </div>
                    <div class="sx-actions">
                        <button type="submit" class="sx-button">Record Barcode Check-Out</button>
                    </div>
                </form>

                <div class="b3c-sec-head" id="clerk-override">
                    <span>Record Clerk Mark / Lock Override</span>
                    <span class="b3c-sec-meta">All active codes available; locked rows cannot be overwritten by teachers</span>
                </div>
                <form method="post" action="/attendance/clerk/mark" class="sx-form">
                    @template.layout.csrf()
                    <input type="hidden" name="date" value="${date.toString()}">
                    @if (schoolFilter != null)
                        <input type="hidden" name="schoolId" value="${schoolFilter}">
                    @endif
                    <div class="sx-field">
                        <label for="cm-student">Student <span class="sx-req">(required)</span></label>
                        <select id="cm-student" name="studentId" required>
                            <option value="">Select student</option>
                            @for (var st : students)
                                <option value="${st.studentId()}">${st.displayName()} (${st.sisId()})</option>
                            @endfor
                        </select>
                    </div>
                    <div class="sx-field">
                        <label for="cm-code">Attendance Code <span class="sx-req">(required)</span></label>
                        <select id="cm-code" name="attendanceCode" required>
                            @for (var code : allCodes)
                                <option value="${code.code()}">${code.code()} · ${code.label()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="sx-field">
                        <label for="cm-comment">Note</label>
                        <input id="cm-comment" name="comment" type="text" maxlength="400" autocomplete="off">
                    </div>
                    <div class="sx-field">
                        <label for="cm-lock">Lock Against Teacher Overwrite</label>
                        <%-- An unticked box sends nothing, so the hidden field says "false" and the box adds "true". --%>
                        <input type="hidden" name="lock" value="false">
                        <input id="cm-lock" type="checkbox" name="lock" value="true" checked>
                    </div>
                    <div class="sx-actions">
                        <button type="submit" class="sx-button">Save Clerk Mark</button>
                    </div>
                </form>
            @endif

            <div class="b3c-sec-head" id="unsubmitted-sections">
                <span>Unsubmitted Sections</span>
                <span class="b3c-sec-meta">${unsubmitted.size()} section(s) not yet submitted for ${date.toString()}</span>
            </div>
            @if (unsubmitted.isEmpty())
                <p class="b3c-note">All scheduled sections have submitted attendance for ${date.toString()}.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <thead>
                            <tr>
                                <th scope="col">School</th>
                                <th scope="col">Period</th>
                                <th scope="col">Section</th>
                                <th scope="col">Teacher</th>
                                <th scope="col">Roster</th>
                                <th scope="col">Action</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var sec : unsubmitted)
                                <tr>
                                    <td>${sec.schoolName()}</td>
                                    <td class="b3c-num">${sec.periodCode() != null ? sec.periodCode() : "—"}</td>
                                    <td>${sec.courseCode()} · ${sec.courseTitle()} (§${sec.sectionNumber()})</td>
                                    <td>${sec.teacherName() != null ? sec.teacherName() : "Unassigned"}</td>
                                    <td class="b3c-num">${sec.rosterCount()}</td>
                                    <td><a href="/attendance/sections/${sec.sectionId()}?date=${date.toString()}">Take Attendance</a></td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif

            <div class="b3c-sec-head" id="pending-excuses">
                <span>Pending Absence Excuses</span>
                <span class="b3c-sec-meta"><a href="/attendance/excuses">Manage &amp; Submit Sibling Excuses</a></span>
            </div>
            @if (pendingExcuses.isEmpty())
                <p class="b3c-note">No pending absence excuses in your school scope.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">Dates</th>
                                <th scope="col">Reason</th>
                                <th scope="col">Batch</th>
                                <th scope="col">Actions</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var ex : pendingExcuses)
                                <tr>
                                    <td>
                                        <a href="/students/${ex.studentId()}/attendance" data-pii-blur>${ex.studentName()}</a>
                                        (<span class="b3c-num" data-pii-blur>${ex.sisId()}</span>)
                                    </td>
                                    <td class="b3c-num">${ex.startDate().toString()}@if (!ex.startDate().equals(ex.endDate())) – ${ex.endDate().toString()}@endif</td>
                                    <td>${ex.reasonCategoryLabel()}</td>
                                    <td>
                                        @if (ex.batchSize() > 1)
                                            <span class="b3c-flag">Sibling Batch (${ex.batchSize()})</span>
                                        @else
                                            Single
                                        @endif
                                    </td>
                                    <td>
                                        @if (canWrite)
                                            <form method="post" action="/attendance/excuses/${ex.id()}/approve" class="sx-inline">
                                                @template.layout.csrf()
                                                <input type="hidden" name="returnTo" value="clerk">
                                                <input type="hidden" name="applyBatch" value="${ex.batchSize() > 1 ? "true" : "false"}">
                                                <button type="submit" class="sx-button">${ex.batchSize() > 1 ? "Approve Batch" : "Approve"}</button>
                                            </form>
                                            <form method="post" action="/attendance/excuses/${ex.id()}/deny" class="sx-inline">
                                                @template.layout.csrf()
                                                <input type="hidden" name="returnTo" value="clerk">
                                                <button type="submit" class="sx-button sx-button-quiet">Deny</button>
                                            </form>
                                        @else
                                            <span class="sx-hint">Read-only</span>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif

            <div class="b3c-sec-head" id="daily-rollup">
                <span>Daily Instructional-Minutes Rollup</span>
                <span class="b3c-sec-meta">${dailyRows.size()} student(s) on ${date.toString()}</span>
            </div>
            @if (dailyRows.isEmpty())
                <p class="b3c-note">No daily rollups computed yet for ${date.toString()}.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">Home School</th>
                                <th scope="col">Minutes</th>
                                <th scope="col">Ratio</th>
                                <th scope="col">Daily Status</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var row : dailyRows)
                                <tr>
                                    <td>
                                        <a href="/students/${row.studentId()}/attendance" data-pii-blur>${row.displayName()}</a>
                                        (<span class="b3c-num" data-pii-blur>${row.sisId()}</span>)
                                        @if (row.crossCampus()) <span class="b3c-flag">Cross-Campus</span>@endif
                                    </td>
                                    <td>${row.homeSchoolName()}</td>
                                    <td class="b3c-num">${row.minutesPresent()} / ${row.minutesScheduled()}</td>
                                    <td class="b3c-num">${row.attendanceRatio().toPlainString()}</td>
                                    <td>
                                        <span class="b3c-flag@if (row.dailyStatus().startsWith("absent")) b3c-flag-warn@endif">${row.dailyStatus()}</span>
                                        @if (row.clerkOverride()) <span class="b3c-flag">Clerk Override (${row.overrideCode()})</span>@endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </div>
    `,
    rail = @`
        <a class="b3c-primary sx-rail-primary" href="/attendance/excuses">Absence Excuses</a>
        <h2 class="b3c-act-head">Desk Sections</h2>
        <ul class="b3c-act-list">
            <li><a class="b3c-act-link" href="#barcode-checkin">Barcode Check-In</a></li>
            <li><a class="b3c-act-link" href="#unsubmitted-sections">Missing Classes</a></li>
            <li><a class="b3c-act-link" href="#daily-rollup">Daily Rollup</a></li>
        </ul>
    `
)
