@import java.util.List
@import org.hydrogen.domain.attendance.AttendanceQueryService.AbsenceExcuseView
@import org.hydrogen.domain.attendance.AttendanceQueryService.StudentDailyRollupRow
@import org.hydrogen.domain.attendance.AttendanceQueryService.StudentPeriodMarkRow
@import org.hydrogen.domain.attendance.ReviewAbsenceExcuseService.HouseholdSibling
@import org.hydrogen.domain.enrollment.Student
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param List<StudentDailyRollupRow> dailyRollups
@param List<StudentPeriodMarkRow> periodMarks
@param List<AbsenceExcuseView> excuses
@param List<HouseholdSibling> siblings
@param boolean canRecordClerk
@template.layout.b3c_shell(
    pageTitle = "Student Attendance · " + student.displayName(),
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    stepper = @`<a class="b3c-step" href="/students/${student.id()}/record">‹ Student Record</a>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item" href="/students/${student.id()}/record">General / Summary</a></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/guardians">Family &amp; Contacts</a></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/enrollments">Enrollment &amp; FTE</a></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/schedule">Schedule</a></li>
            <li><a class="b3c-tree-item is-active" href="/students/${student.id()}/attendance" aria-current="page">Attendance</a></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Current Grades</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Transcript</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">IEP / 504 Plan</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Outreach Log</span></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/history">Change History</a></li>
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

            <div class="b3c-sec-head">
                <span>Daily Attendance Rollups</span>
                <span class="b3c-sec-meta">Instructional minutes across home and host buildings</span>
            </div>
            @if (dailyRollups.isEmpty())
                <p class="b3c-note">No daily attendance rollups recorded yet.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <thead>
                            <tr>
                                <th scope="col">Date</th>
                                <th scope="col">Home School</th>
                                <th scope="col">Minutes</th>
                                <th scope="col">Ratio</th>
                                <th scope="col">Status</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var day : dailyRollups)
                                <tr>
                                    <td class="b3c-num">${day.attendanceDate().toString()}</td>
                                    <td>${day.homeSchoolName()}</td>
                                    <td class="b3c-num">${day.minutesPresent()} / ${day.minutesScheduled()}</td>
                                    <td class="b3c-num">${day.attendanceRatio().toPlainString()}</td>
                                    <td>
                                        <span class="b3c-flag@if (day.dailyStatus().startsWith("absent")) b3c-flag-warn@endif">${day.dailyStatus()}</span>
                                        @if (day.clerkOverride()) <span class="b3c-flag">Clerk Override (${day.overrideCode()})</span>@endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif

            <div class="b3c-sec-head">
                <span>Period Attendance Marks</span>
                <span class="b3c-sec-meta">${periodMarks.size()} most recent mark(s)</span>
            </div>
            @if (periodMarks.isEmpty())
                <p class="b3c-note">No period attendance marks recorded yet.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <thead>
                            <tr>
                                <th scope="col">Date</th>
                                <th scope="col">Period / Section</th>
                                <th scope="col">Building</th>
                                <th scope="col">Mark</th>
                                <th scope="col">Minutes</th>
                                <th scope="col">Source &amp; Lock</th>
                                <th scope="col">Note</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var mark : periodMarks)
                                <tr>
                                    <td class="b3c-num">${mark.attendanceDate().toString()}</td>
                                    <td>
                                        @if (mark.periodCode() != null)<span class="b3c-num">${mark.periodCode()}</span> · @endif
                                        ${mark.courseCode()} §${mark.sectionNumber()}
                                    </td>
                                    <td>
                                        ${mark.buildingName()}
                                        @if (mark.crossCampus()) <span class="b3c-flag">Cross-Campus</span>@endif
                                    </td>
                                    <td><strong>${mark.code()}</strong> · ${mark.codeLabel()}</td>
                                    <td class="b3c-num">
                                        @if (mark.minutesPresent() != null && mark.minutesPossible() != null)
                                            ${mark.minutesPresent()} / ${mark.minutesPossible()}
                                        @else
                                            —
                                        @endif
                                    </td>
                                    <td>
                                        ${mark.source()}
                                        @if (mark.clerkLocked())
                                            <span class="b3c-flag b3c-flag-warn">Locked by Attendance Desk</span>
                                        @endif
                                    </td>
                                    <td>${mark.comment() != null ? mark.comment() : "—"}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif

            <div class="b3c-sec-head">
                <span>Absence Excuse History</span>
                <span class="b3c-sec-meta">${excuses.size()} record(s)</span>
            </div>
            @if (excuses.isEmpty())
                <p class="b3c-note">No absence excuses on file for this student.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <thead>
                            <tr>
                                <th scope="col">Dates</th>
                                <th scope="col">Reason</th>
                                <th scope="col">Batch</th>
                                <th scope="col">Status</th>
                                <th scope="col">Applied Code</th>
                                <th scope="col">Reviewed By</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var ex : excuses)
                                <tr>
                                    <td class="b3c-num">${ex.startDate().toString()}@if (!ex.startDate().equals(ex.endDate())) – ${ex.endDate().toString()}@endif</td>
                                    <td>${ex.reasonCategoryLabel()}</td>
                                    <td>@if (ex.batchSize() > 1)<span class="b3c-flag">Sibling Batch (${ex.batchSize()})</span>@else Single@endif</td>
                                    <td><span class="b3c-flag@if ("pending".equals(ex.status())) b3c-flag-warn@endif">${ex.status()}</span></td>
                                    <td>${ex.appliedCode() != null ? ex.appliedCode() : "—"}</td>
                                    <td>${ex.reviewedByName() != null ? ex.reviewedByName() : "—"}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </div>
    `,
    rail = @`
        <a class="b3c-primary sx-rail-primary" href="/students/${student.id()}/record">Back to Record</a>
        @if (canRecordClerk)
            <h2 class="b3c-act-head">Attendance Desk</h2>
            <ul class="b3c-act-list">
                <li><a class="b3c-act-link" href="/attendance/excuses?studentId=${student.id()}">Submit Excuse@if (!siblings.isEmpty()) (+ ${siblings.size()} Siblings)@endif</a></li>
                <li><a class="b3c-act-link" href="/attendance/clerk">Open Attendance Desk</a></li>
            </ul>
        @endif
    `
)
