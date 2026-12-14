@import java.util.Map
@import org.hydrogen.domain.portals.PortalAccessService.StudentPortalView
@import org.hydrogen.domain.portals.PortalAccessService.ViewerRole
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param StudentPortalView view
@param Map<String, String> hypotheticalInputs
@param String errorMessage = null
!{var portalLabel = view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal";}
!{var selectedCourseOpt = view.selectedCourse();}
@template.layout.b3c_shell(
    pageTitle = portalLabel,
    districtName = districtName,
    schoolName = view.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Home",
    stepper = @`<a class="b3c-step" href="/portal">‹ ${portalLabel}</a>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item" href="/portal">All Students</a></li>
            <li><a class="b3c-tree-item is-active" href="/portal/students/${view.studentId()}" aria-current="page">Academic Summary</a></li>
            @if (view.access().canViewGrades())
                @for (var c : view.courses())
                    <li>
                        <a class="b3c-tree-item${selectedCourseOpt.isPresent() && selectedCourseOpt.get().sectionId() == c.sectionId() ? " is-active" : ""}"
                           href="/portal/students/${view.studentId()}?sectionId=${c.sectionId()}">
                            ${c.courseCode()} · ${c.courseTitle()}
                        </a>
                    </li>
                @endfor
            @endif
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
            <h1 class="app-header-title" data-pii-blur>${view.studentDisplayName()}</h1>
            <div class="b3c-sec-head">
                <span>@template.layout.icon(name = "person")Student Summary</span>
                <span class="b3c-sec-meta">
                    ID <span data-pii-blur>${view.sisId()}</span> · Grade ${view.gradeLevel() != null ? view.gradeLevel() : "Not on file"} · ${view.schoolName()}
                </span>
            </div>
            @if (view.safeHouseholdAddress() != null)
                <p class="b3c-note">Address on file: <span data-pii-blur>${view.safeHouseholdAddress()}</span></p>
            @endif

            @if (errorMessage != null && !errorMessage.isBlank())
                <div class="b3c-flag b3c-flag-warn" role="alert">@template.layout.icon(name = "error_outline")${errorMessage}</div>
            @endif

            @if (view.access().canViewGrades())
                <div class="b3c-sec-head">
                    <span>@template.layout.icon(name = "grade")Current Course Standing</span>
                    <span class="b3c-sec-meta">Computed strictly from published assignments</span>
                </div>
                @if (view.courses().isEmpty())
                    <p class="b3c-note">No active course sections scheduled.</p>
                @else
                    <div class="sx-table-wrap">
                        <table class="b3c-table">
                            <thead>
                                <tr>
                                    <th scope="col">Course</th>
                                    <th scope="col">Teacher</th>
                                    <th scope="col">Grading Period</th>
                                    <th scope="col">Current Grade</th>
                                    <th scope="col">Missing</th>
                                    <th scope="col">What-If Sandbox</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var course : view.courses())
                                    <tr id="course-section-${course.sectionId()}">
                                        <td><strong>${course.courseCode()}</strong> · ${course.courseTitle()} (§${course.sectionNumber()})</td>
                                        <td>${course.teacherNames()}</td>
                                        <td>${course.gradingPeriodName() != null ? course.gradingPeriodName() : "Current"}</td>
                                        <td class="b3c-num">
                                            @if (course.displayCurrentPercentage() != null)
                                                <strong>${course.displayCurrentLetter() != null ? course.displayCurrentLetter() : ""}</strong>
                                                (${course.displayCurrentPercentage().toPlainString()}%)
                                            @else
                                                No grades yet
                                            @endif
                                        </td>
                                        <td class="b3c-num">${course.projection().current().missingCount()}</td>
                                        <td>
                                            <a class="b3c-act-link" href="/portal/students/${view.studentId()}?sectionId=${course.sectionId()}">
                                                Select Course
                                            </a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>

                    @if (selectedCourseOpt.isPresent())
                        !{var selected = selectedCourseOpt.get();}
                        !{var proj = selected.projection();}
                        <div class="b3c-sec-head">
                            <span>@template.layout.icon(name = "functions")What-If Grade Calculator · ${selected.courseCode()} ${selected.courseTitle()}</span>
                            <span class="b3c-sec-meta">Read-only projection sandbox — never alters official gradebook scores</span>
                        </div>

                        <div class="sx-table-wrap">
                            <table class="b3c-table">
                                <thead>
                                    <tr>
                                        <th scope="col">Standing</th>
                                        <th scope="col">Letter</th>
                                        <th scope="col">Percentage</th>
                                        <th scope="col">Points</th>
                                        <th scope="col">Difference</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    <tr>
                                        <td>Current Published Standing</td>
                                        <td><strong>${proj.current().letterGrade() != null ? proj.current().letterGrade() : "—"}</strong></td>
                                        <td class="b3c-num">${proj.current().percentage() != null ? proj.current().percentage().toPlainString() + "%" : "—"}</td>
                                        <td class="b3c-num">${proj.current().pointsEarned().toPlainString()} / ${proj.current().pointsPossible().toPlainString()}</td>
                                        <td class="b3c-num">—</td>
                                    </tr>
                                    <tr data-what-if-projected>
                                        <td><strong>Projected What-If Standing</strong></td>
                                        <td><strong>${proj.projected().letterGrade() != null ? proj.projected().letterGrade() : "—"}</strong></td>
                                        <td class="b3c-num"><strong>${proj.projected().percentage() != null ? proj.projected().percentage().toPlainString() + "%" : "—"}</strong></td>
                                        <td class="b3c-num">${proj.projected().pointsEarned().toPlainString()} / ${proj.projected().pointsPossible().toPlainString()}</td>
                                        <td class="b3c-num">
                                            @if (proj.deltaPercentage() != null)
                                                ${proj.deltaPercentage().signum() >= 0 ? "+" : ""}${proj.deltaPercentage().toPlainString()}%
                                            @else
                                                —
                                            @endif
                                        </td>
                                    </tr>
                                </tbody>
                            </table>
                        </div>

                        @if (!proj.projected().categories().isEmpty())
                            <div class="sx-table-wrap">
                                <table class="b3c-table">
                                    <thead>
                                        <tr>
                                            <th scope="col">Category</th>
                                            <th scope="col">Weight</th>
                                            <th scope="col">Projected Points</th>
                                            <th scope="col">Projected Category %</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (var cat : proj.projected().categories())
                                            <tr>
                                                <td>${cat.name()}</td>
                                                <td class="b3c-num">${cat.weightPercent().toPlainString()}%</td>
                                                <td class="b3c-num">${cat.pointsEarned().toPlainString()} / ${cat.pointsPossible().toPlainString()}</td>
                                                <td class="b3c-num">${cat.percentage() != null ? cat.percentage().toPlainString() + "%" : "—"}</td>
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif

                        <form method="post" action="/portal/students/${view.studentId()}/what-if" data-what-if-form>
                            @template.layout.csrf()
                            <input type="hidden" name="sectionId" value="${selected.sectionId()}">
                            @if (proj.assignments().isEmpty())
                                <p class="b3c-note">No published assignments in this section yet.</p>
                            @else
                                <div class="sx-table-wrap">
                                    <table class="b3c-table">
                                        <thead>
                                            <tr>
                                                <th scope="col">Published Assignment</th>
                                                <th scope="col">Category</th>
                                                <th scope="col">Due Date</th>
                                                <th scope="col">Recorded Score</th>
                                                <th scope="col">Status</th>
                                                <th scope="col">Hypothetical Score</th>
                                            </tr>
                                        </thead>
                                        <tbody>
                                            @for (var item : proj.assignments())
                                                !{var a = item.assignment();}
                                                !{var inputKey = Long.toString(a.assignmentId());}
                                                !{var inputVal = hypotheticalInputs != null && hypotheticalInputs.containsKey(inputKey) ? hypotheticalInputs.get(inputKey) : "";}
                                                <tr>
                                                    <td>
                                                        ${a.title()}
                                                        @if (a.extraCredit()) <span class="b3c-flag">Extra Credit</span>@endif
                                                        @if (item.dropped()) <span class="b3c-flag">Dropped Lowest</span>@endif
                                                    </td>
                                                    <td>${a.categoryName() != null ? a.categoryName() : "Uncategorized"}</td>
                                                    <td class="b3c-num">${a.dueDate() != null ? a.dueDate().toString() : "—"}</td>
                                                    <td class="b3c-num">
                                                        ${a.actualScore() != null ? a.actualScore().toPlainString() : "—"} / ${a.pointsPossible().toPlainString()}
                                                    </td>
                                                    <td>
                                                        <span class="b3c-flag${"missing".equals(a.statusCode()) ? " b3c-flag-warn" : ""}">${a.statusCode()}</span>
                                                        @if (item.hypothetical()) <span class="b3c-flag">What-If: ${item.effectiveScore().toPlainString()}</span>@endif
                                                    </td>
                                                    <td>
                                                        <label class="visually-hidden" for="hypothetical_${a.assignmentId()}">Hypothetical points for ${a.title()}</label>
                                                        <input id="hypothetical_${a.assignmentId()}"
                                                               name="hypothetical_${a.assignmentId()}"
                                                               type="text"
                                                               inputmode="decimal"
                                                               value="${inputVal}"
                                                               placeholder="${a.actualScore() != null ? a.actualScore().toPlainString() : "0.00"}">
                                                    </td>
                                                </tr>
                                            @endfor
                                        </tbody>
                                    </table>
                                </div>
                                <p>
                                    <button type="submit" class="b3c-primary">@template.layout.icon(name = "insights")Calculate What-If Projection</button>
                                    <a class="b3c-act-link" href="/portal/students/${view.studentId()}?sectionId=${selected.sectionId()}">Reset Sandbox</a>
                                </p>
                            @endif
                        </form>
                    @endif
                @endif
            @else
                <p class="b3c-note">Gradebook visibility is not enabled on this guardian portal link.</p>
            @endif

            @if (view.access().canViewAttendance() && view.attendance() != null)
                !{var att = view.attendance();}
                <div class="b3c-sec-head">
                    <span>@template.layout.icon(name = "calendar_month")Attendance Summary</span>
                    <span class="b3c-sec-meta">
                        Rate ${att.attendanceRatePercent().toPlainString()}% across ${att.daysRecorded()} instructional day(s)
                    </span>
                </div>
                <p class="b3c-note">
                    Present: <strong class="b3c-num">${att.daysPresent()}</strong> ·
                    Tardy: <strong class="b3c-num">${att.daysTardy()}</strong> ·
                    Half-day: <strong class="b3c-num">${att.daysHalfDay()}</strong> ·
                    Absent (Excused): <strong class="b3c-num">${att.daysAbsentExcused()}</strong> ·
                    Absent (Unexcused): <strong class="b3c-num">${att.daysAbsentUnexcused()}</strong>
                </p>
                @if (!att.recentDays().isEmpty())
                    <div class="sx-table-wrap">
                        <table class="b3c-table">
                            <thead>
                                <tr>
                                    <th scope="col">Date</th>
                                    <th scope="col">Daily Status</th>
                                    <th scope="col">Instructional Minutes</th>
                                    <th scope="col">Ratio</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var day : att.recentDays())
                                    <tr>
                                        <td class="b3c-num">${day.date().toString()}</td>
                                        <td><span class="b3c-flag${day.dailyStatus().startsWith("absent") ? " b3c-flag-warn" : ""}">${day.dailyStatus()}</span></td>
                                        <td class="b3c-num">${day.minutesPresent()} / ${day.minutesScheduled()}</td>
                                        <td class="b3c-num">${day.attendanceRatio().toPlainString()}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            @elseif (!view.access().canViewAttendance())
                <p class="b3c-note">Attendance visibility is not enabled on this guardian portal link.</p>
            @endif

            @if (view.access().viewerRole() == ViewerRole.STUDENT && !view.guardianConsents().isEmpty())
                <div class="b3c-sec-head">
                    <span>@template.layout.icon(name = "lock")FERPA Age-18 Guardian Sharing</span>
                    <span class="b3c-sec-meta">
                        ${view.access().adultStudent() ? "Adult student rights active — manage guardian portal consent" : "Automatic guardian access until age 18"}
                    </span>
                </div>
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <thead>
                            <tr>
                                <th scope="col">Guardian</th>
                                <th scope="col">Relationship</th>
                                <th scope="col">Contact</th>
                                <th scope="col">Adult Consent</th>
                                <th scope="col">Action</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var gc : view.guardianConsents())
                                <tr>
                                    <td><strong data-pii-blur>${gc.displayName()}</strong></td>
                                    <td>${gc.relationship() != null ? gc.relationship() : "Guardian"}</td>
                                    <td>
                                        @if (gc.custodyRestricted())
                                            <span class="b3c-sec-meta">Restricted</span>
                                        @elseif (gc.safeEmail() != null)
                                            <span data-pii-blur>${gc.safeEmail()}</span>
                                        @else
                                            Not on file
                                        @endif
                                    </td>
                                    <td>
                                        @if (gc.adultConsentGranted())
                                            <span class="b3c-flag">Consent Granted</span>
                                        @else
                                            <span class="b3c-flag b3c-flag-warn">No Adult Waiver</span>
                                        @endif
                                    </td>
                                    <td>
                                        @if (view.access().adultStudent())
                                            <form method="post" action="/portal/students/${view.studentId()}/ferpa-consent">
                                                @template.layout.csrf()
                                                <input type="hidden" name="guardianId" value="${gc.guardianId()}">
                                                <input type="hidden" name="decision" value="${gc.adultConsentGranted() ? "revoke" : "grant"}">
                                                <button type="submit" class="b3c-act-link">
                                                    ${gc.adultConsentGranted() ? "Revoke Consent" : "Grant Adult Consent"}
                                                </button>
                                            </form>
                                        @else
                                            <span class="b3c-sec-meta">Available at age 18</span>
                                        @endif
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
        <a class="b3c-primary sx-rail-primary" href="/portal">Back to ${portalLabel}</a>
    `
)
