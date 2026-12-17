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
!{long absentToday = dailyRows.stream().filter(r -> r.dailyStatus().startsWith("absent")).count();
  String schoolAmp = schoolFilter != null ? "&schoolId=" + schoolFilter : "";
  String schoolOnly = schoolFilter != null ? "?schoolId=" + schoolFilter : "";
  var dayFmt = java.time.format.DateTimeFormatter.ofPattern("MMM d, yyyy", java.util.Locale.US);
  String dateLabel = dayFmt.format(date);}
<%-- The Attendance Desk. The clerk's question is "who has not taken attendance, and who is out?", so the figures and
     the list of classes that have not submitted come first, then the scan and mark forms, then the excuses and the
     rollup. One filled button on the page (Review excuses, when any are waiting); every other button is the
     standard one, so the scan and mark buttons no longer compete with it. --%>
@template.layout.b3c_shell(
    pageTitle = "Attendance Desk",
    districtName = districtName,
    schoolName = schoolScopeName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Attendance",
    heading = "Daily attendance",
    stepper = @`<span class="b3c-list-meta">Date <b class="b3c-num">${dateLabel}</b></span>`,
    headerActions = @`
        @if (pendingExcuses.isEmpty())
            <a class="app-button app-button--standard" href="/attendance/excuses${schoolOnly}">Absence excuses</a>
        @else
            <a class="app-button app-button--main" href="/attendance/excuses${schoolOnly}">Review excuses <span class="b3c-num">(${pendingExcuses.size()})</span></a>
        @endif
    `,
    pivots = @`
        @template.layout.pivot(label = "Today", href = "/attendance/clerk?date=" + date.toString() + schoolAmp, current = true)
        @template.layout.pivot(label = "Bulk entry", href = "/attendance/clerk/bulk?date=" + date.toString() + schoolAmp)
        @template.layout.pivot(label = "Excuses", href = "/attendance/excuses" + schoolOnly)
        @template.layout.pivot(label = "Truancy", href = "/attendance/truancy" + schoolOnly)
    `,
    extraCss = "/css/students.css",
    main = @`
        <div class="sx-page">
            <form method="get" action="/attendance/clerk" class="b3c-filter">
                <div class="sx-field">
                    <label for="desk-date">Attendance date</label>
                    <input id="desk-date" type="date" name="date" value="${date.toString()}">
                </div>
                @if (schools.size() > 1)
                    <div class="sx-field">
                        <label for="desk-school">School</label>
                        <select id="desk-school" name="schoolId">
                            <option value="">All accessible schools</option>
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${schoolFilter != null && schoolFilter == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @endif
                <button type="submit" class="app-button app-button--standard">Apply</button>
                <a class="app-button app-button--quiet" href="/attendance/clerk">Reset</a>
            </form>

            @if (notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif
            @if (error != null)
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            <dl class="b3c-figures" aria-label="Today at the desk">
                <div><dt>Missing attendance</dt><dd class="b3c-num">${unsubmitted.size()}</dd></div>
                <div><dt>Excuses waiting</dt><dd class="b3c-num">${pendingExcuses.size()}</dd></div>
                <div><dt>Students tracked today</dt><dd class="b3c-num">${dailyRows.size()}</dd></div>
                <div><dt>Absent</dt><dd class="b3c-num">${absentToday}</dd></div>
            </dl>

            <section class="b3c-box b3c-box--flush" id="unsubmitted-sections" aria-labelledby="unsubmitted-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="unsubmitted-title">Missing attendance</h2><span class="b3c-box__meta"><span class="b3c-num">${unsubmitted.size()}</span> ${unsubmitted.size() == 1 ? "class" : "classes"} not yet submitted for <span class="b3c-num">${dateLabel}</span></span></div>
                @if (unsubmitted.isEmpty())
                    <p class="b3c-box__empty">All scheduled sections have submitted attendance for ${dateLabel}.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide" data-no-row-select>
                            <caption class="b3c-sr-only">Unsubmitted sections</caption>
                            <thead>
                                <tr>
                                    <th scope="col">School</th>
                                    <th scope="col">Period</th>
                                    <th scope="col">Section</th>
                                    <th scope="col">Teacher</th>
                                    <th scope="col" class="b3c-table-wide__num">Roster</th>
                                    <th scope="col"><span class="b3c-sr-only">Action</span></th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var sec : unsubmitted)
                                    <tr>
                                        <td>${sec.schoolName()}</td>
                                        <td class="b3c-num">${sec.periodCode() != null ? sec.periodCode() : "—"}</td>
                                        <td><strong>${sec.courseCode()}</strong> · ${sec.courseTitle()} <span class="b3c-quiet b3c-num">(§${sec.sectionNumber()})</span></td>
                                        <td>${sec.teacherName() != null ? sec.teacherName() : "Unassigned"}</td>
                                        <td class="b3c-table-wide__num b3c-num">${sec.rosterCount()}</td>
                                        <td class="b3c-table-wide__actions"><a href="/attendance/sections/${sec.sectionId()}?date=${date.toString()}">Open roll</a></td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (canWrite)
                <div class="b3c-forms">
                    <section class="b3c-box" id="barcode-checkin" aria-labelledby="checkin-title">
                        <div class="b3c-box__head"><h2 class="b3c-box__title" id="checkin-title">Check in or tardy scan</h2></div>
                        <p class="sx-hint">Marks the current period and updates the daily rollup.</p>
                        <form method="post" action="/attendance/barcode" class="sx-form">
                            @template.layout.csrf()
                            <input type="hidden" name="date" value="${date.toString()}">
                            @if (schoolFilter != null)
                                <input type="hidden" name="schoolId" value="${schoolFilter}">
                            @endif
                            <div class="sx-field">
                                <label for="barcode-sis">Student ID scan <span class="sx-req">(required)</span></label>
                                <input id="barcode-sis" name="sisId" type="text" required autocomplete="off" placeholder="Scan badge or type Student ID">
                            </div>
                            <div class="sx-field">
                                <label for="barcode-time">Arrival time</label>
                                <input id="barcode-time" name="scanTime" type="time">
                            </div>
                            <div class="sx-field">
                                <label for="barcode-reason">Reason code</label>
                                <select id="barcode-reason" name="reasonCode">
                                    <option value="">Automatic (tardy after the bell, otherwise present)</option>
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
                                <button type="submit" class="app-button app-button--standard">Record check-in</button>
                            </div>
                        </form>
                    </section>

                    <section class="b3c-box" id="barcode-checkout" aria-labelledby="checkout-title">
                        <div class="b3c-box__head"><h2 class="b3c-box__title" id="checkout-title">Check out or early dismissal</h2></div>
                        <p class="sx-hint">Ends the current period at the scan time and marks the rest of the day.</p>
                        <form method="post" action="/attendance/barcode/checkout" class="sx-form">
                            @template.layout.csrf()
                            <input type="hidden" name="date" value="${date.toString()}">
                            @if (schoolFilter != null)
                                <input type="hidden" name="schoolId" value="${schoolFilter}">
                            @endif
                            <div class="sx-field">
                                <label for="checkout-sis">Student ID scan <span class="sx-req">(required)</span></label>
                                <input id="checkout-sis" name="sisId" type="text" required autocomplete="off" placeholder="Scan badge or type Student ID">
                            </div>
                            <div class="sx-field">
                                <label for="checkout-time">Departure time</label>
                                <input id="checkout-time" name="scanTime" type="time">
                            </div>
                            <div class="sx-field">
                                <label for="checkout-reason">Code for the rest of the day</label>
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
                                <button type="submit" class="app-button app-button--standard">Record check-out</button>
                            </div>
                        </form>
                    </section>

                    <section class="b3c-box" id="clerk-override" aria-labelledby="mark-title">
                        <div class="b3c-box__head"><h2 class="b3c-box__title" id="mark-title">Mark a student</h2></div>
                        <p class="sx-hint">Every active code is available. A locked mark cannot be overwritten by a teacher.</p>
                        <form method="post" action="/attendance/clerk/mark" class="sx-form">
                            @template.layout.csrf()
                            <input type="hidden" name="date" value="${date.toString()}">
                            @if (schoolFilter != null)
                                <input type="hidden" name="schoolId" value="${schoolFilter}">
                            @endif
                            <div class="sx-field" data-student-picker data-picker-placeholder="Search by student name or Local ID">
                                <label for="cm-student">Student <span class="sx-req">(required)</span></label>
                                <select id="cm-student" name="studentId" required data-pii-blur="true">
                                    <option value="">Choose a student</option>
                                    @for (var st : students)
                                        <option value="${st.studentId()}" data-school-id="${st.schoolId()}">${st.displayName()} · ${st.sisId()}@if (st.gradeLevel() != null) · Gr ${st.gradeLevel()}@endif</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="sx-field">
                                <label for="cm-code">Attendance code <span class="sx-req">(required)</span></label>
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
                            <div class="app-check">
                                <%-- An unticked box sends nothing, so the hidden field says "false" and the box adds "true". --%>
                                <input type="hidden" name="lock" value="false">
                                <input id="cm-lock" class="app-check__input" type="checkbox" name="lock" value="true" checked>
                                <label for="cm-lock">Lock against teacher overwrite</label>
                            </div>
                            <div class="sx-actions">
                                <button type="submit" class="app-button app-button--standard">Save mark</button>
                            </div>
                        </form>
                    </section>
                </div>
            @endif

            <section class="b3c-box b3c-box--flush" id="pending-excuses" aria-labelledby="pending-title">
                <div class="b3c-box__head b3c-box__head--warn"><h2 class="b3c-box__title" id="pending-title">Pending absence excuses</h2><span class="b3c-box__meta"><a href="/attendance/excuses${schoolOnly}">Manage and submit sibling excuses</a></span></div>
                @if (pendingExcuses.isEmpty())
                    <p class="b3c-box__empty">No pending absence excuses in your school scope.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide" data-no-row-select>
                            <caption class="b3c-sr-only">Pending absence excuses</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Dates</th>
                                    <th scope="col">Reason</th>
                                    <th scope="col">Batch</th>
                                    <th scope="col"><span class="b3c-sr-only">Actions</span></th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var ex : pendingExcuses)
                                    <tr>
                                        <td class="admin-list__name">
                                            <a href="/students/${ex.studentId()}/attendance" data-pii-blur>${ex.studentName()}</a>
                                            <span class="b3c-num b3c-quiet" data-pii-blur>${ex.sisId()}</span>
                                        </td>
                                        <td class="b3c-num">${dayFmt.format(ex.startDate())}@if (!ex.startDate().equals(ex.endDate())) – ${dayFmt.format(ex.endDate())}@endif</td>
                                        <td>${ex.reasonCategoryLabel()}</td>
                                        <td>
                                            @if (ex.batchSize() > 1)
                                                <span class="b3c-chip b3c-chip--info">Sibling Batch (${ex.batchSize()})</span>
                                            @else
                                                Single
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            @if (canWrite)
                                                <form method="post" action="/attendance/excuses/${ex.id()}/approve" class="sx-inline">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="returnTo" value="clerk">
                                                    <input type="hidden" name="date" value="${date.toString()}">
                                                    @if (schoolFilter != null)
                                                        <input type="hidden" name="schoolId" value="${schoolFilter}">
                                                    @endif
                                                    <input type="hidden" name="applyBatch" value="${ex.batchSize() > 1 ? "true" : "false"}">
                                                    <button type="submit" class="app-button app-button--standard">${ex.batchSize() > 1 ? "Approve batch" : "Approve"}</button>
                                                </form>
                                                <form method="post" action="/attendance/excuses/${ex.id()}/deny" class="sx-inline">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="returnTo" value="clerk">
                                                    <input type="hidden" name="date" value="${date.toString()}">
                                                    @if (schoolFilter != null)
                                                        <input type="hidden" name="schoolId" value="${schoolFilter}">
                                                    @endif
                                                    <button type="submit" class="app-button app-button--quiet">Deny</button>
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
            </section>

            <section class="b3c-box b3c-box--flush" id="daily-rollup" aria-labelledby="rollup-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="rollup-title">Daily attendance summary</h2><span class="b3c-box__meta"><span class="b3c-num">${dailyRows.size()}</span> ${dailyRows.size() == 1 ? "student" : "students"} on <span class="b3c-num">${dateLabel}</span></span></div>
                @if (dailyRows.isEmpty())
                    <p class="b3c-box__empty">No daily attendance summary recorded yet for ${dateLabel}.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Daily attendance summary</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Home school</th>
                                    <th scope="col" class="b3c-table-wide__num">Minutes</th>
                                    <th scope="col" class="b3c-table-wide__num">Ratio</th>
                                    <th scope="col">Daily status</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : dailyRows)
                                    <tr>
                                        <td class="admin-list__name">
                                            <a href="/students/${row.studentId()}/attendance" data-pii-blur>${row.displayName()}</a>
                                            <span class="b3c-num b3c-quiet" data-pii-blur>${row.sisId()}</span>
                                            @if (row.crossCampus()) <span class="b3c-chip">Cross-Campus</span>@endif
                                        </td>
                                        <td>${row.homeSchoolName()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${row.minutesPresent()} / ${row.minutesScheduled()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${row.attendanceRatio().toPlainString()}</td>
                                        <td>
                                            !{var rawStatus = row.dailyStatus() == null ? "" : row.dailyStatus();
                                              var statusLabel = switch (rawStatus) {
                                                  case "present" -> "Present";
                                                  case "tardy" -> "Tardy";
                                                  case "absent_unexcused" -> "Unexcused absence";
                                                  case "absent_excused" -> "Excused absence";
                                                  case "absent" -> "Absent";
                                                  case "half_day" -> "Half day";
                                                  case "unmarked" -> "Unmarked";
                                                  default -> rawStatus.isBlank() ? "—" : Character.toUpperCase(rawStatus.charAt(0)) + rawStatus.substring(1).replace('_', ' ');
                                              };}
                                            <span class="b3c-chip ${rawStatus.startsWith("absent") ? "b3c-chip--warn" : "b3c-chip--ok"}">${statusLabel}</span>
                                            @if (row.clerkOverride()) <span class="b3c-chip">Clerk override (${row.overrideCode()})</span>@endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        </div>
        <script src="/js/student_picker.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
    `
)
