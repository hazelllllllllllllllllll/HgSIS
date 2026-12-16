@import java.util.List
@import org.hydrogen.domain.attendance.AttendanceQueryService.AbsenceExcuseView
@import org.hydrogen.domain.attendance.AttendanceQueryService.StudentDailyRollupRow
@import org.hydrogen.domain.attendance.AttendanceQueryService.StudentPeriodMarkRow
@import org.hydrogen.domain.attendance.ReviewAbsenceExcuseService.HouseholdSibling
@import org.hydrogen.domain.enrollment.Neighbors
@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.web.students.StudentFrame
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param List<StudentDailyRollupRow> dailyRollups
@param List<StudentPeriodMarkRow> periodMarks
@param List<AbsenceExcuseView> excuses
@param List<HouseholdSibling> siblings
@param boolean canRecordClerk
@param String q = ""
@param String qSuffix = ""
@param Neighbors neighbors = Neighbors.none()
!{String effectiveQSuffix = (qSuffix != null && !qSuffix.isEmpty()) ? qSuffix : StudentFrame.encodeQSuffix(q);
  boolean hasSteps = neighbors != null && neighbors.position() > 0;}
@template.layout.b3c_shell(
    pageTitle = "Student record · Attendance",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    extraCss = "/css/students.css",
    stepper = @`
        @if (hasSteps)
            <span class="b3c-list-meta b3c-num">Student <b>${neighbors.position()}</b> of <b>${neighbors.total()}</b></span>
            @if (neighbors.previousId() != null)
                <a class="b3c-step" href="/students/${neighbors.previousId()}/attendance${effectiveQSuffix}" rel="prev">‹ Prev</a>
            @else
                <span class="b3c-step" aria-disabled="true">‹ Prev</span>
            @endif
            @if (neighbors.nextId() != null)
                <a class="b3c-step" href="/students/${neighbors.nextId()}/attendance${effectiveQSuffix}" rel="next">Next ›</a>
            @else
                <span class="b3c-step" aria-disabled="true">Next ›</span>
            @endif
        @else
            <a class="b3c-step" href="/students/${student.id()}/record${effectiveQSuffix}">‹ Student Record</a>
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
                @for (var chip : StudentFrame.safetyChipsFor(student.id(), effectiveQSuffix))
                    <a class="b3c-chip ${chip.chipClass()}" href="${chip.href()}">@template.layout.icon(name = chip.icon())${chip.label()}</a>
                @endfor
            `,
            actions = @`@template.layout.student_actions(studentId = student.id(), qSuffix = effectiveQSuffix, showAbsence = canRecordClerk, absenceLabel = !siblings.isEmpty() ? "Submit excuse (+ " + siblings.size() + " siblings)" : "Log absence")`
        )
    `,
    pivots = @`@template.layout.student_pivots(studentId = student.id(), qSuffix = effectiveQSuffix, current = "attendance")`,
    main = @`
        <div class="sx-page">

            <section class="b3c-box b3c-box--flush" aria-labelledby="stu-att-rollups-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stu-att-rollups-title">Daily attendance summary</h2>
                    <span class="b3c-box__meta">Instructional minutes across home and host buildings</span>
                </div>
                @if (dailyRollups.isEmpty())
                    <p class="b3c-box__empty">No daily attendance summary recorded yet.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Daily attendance summary</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Date</th>
                                    <th scope="col">Home School</th>
                                    <th scope="col" class="b3c-table-wide__num">Minutes</th>
                                    <th scope="col" class="b3c-table-wide__num">Ratio</th>
                                    <th scope="col">Status</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var day : dailyRollups)
                                    !{String dailyStatusLabel = switch (day.dailyStatus() != null ? day.dailyStatus() : "") {
                                        case "absent_unexcused" -> "Unexcused absence";
                                        case "absent_excused" -> "Excused absence";
                                        case "present" -> "Present";
                                        case "tardy" -> "Tardy";
                                        case "partial" -> "Partial day";
                                        default -> day.dailyStatus() == null || day.dailyStatus().isBlank() ? "" : Character.toUpperCase(day.dailyStatus().charAt(0)) + day.dailyStatus().substring(1).replace('_', ' ');
                                    };}
                                    <tr>
                                        <td class="b3c-num">${day.attendanceDate().toString()}</td>
                                        <td>${day.homeSchoolName()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${day.minutesPresent()} / ${day.minutesScheduled()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${day.attendanceRatio().toPlainString()}</td>
                                        <td>
                                            <span class="b3c-chip ${day.dailyStatus().startsWith("absent") ? "b3c-chip--warn" : "b3c-chip--ok"}">${dailyStatusLabel}</span>
                                            @if (day.clerkOverride()) <span class="b3c-chip">Clerk Override (${day.overrideCode()})</span>@endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="stu-att-marks-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stu-att-marks-title">Period Attendance Marks</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${periodMarks.size()}</span> most recent ${periodMarks.size() == 1 ? "mark" : "marks"}</span>
                </div>
                @if (periodMarks.isEmpty())
                    <p class="b3c-box__empty">No period attendance marks recorded yet.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Period attendance marks</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Date</th>
                                    <th scope="col">Period / Section</th>
                                    <th scope="col">Building</th>
                                    <th scope="col">Mark</th>
                                    <th scope="col" class="b3c-table-wide__num">Minutes</th>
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
                                            ${mark.courseCode()} <span class="b3c-num">§${mark.sectionNumber()}</span>
                                        </td>
                                        <td>
                                            ${mark.buildingName()}
                                            @if (mark.crossCampus()) <span class="b3c-chip">Cross-Campus</span>@endif
                                        </td>
                                        <td><strong>${mark.code()}</strong> · ${mark.codeLabel()}</td>
                                        <td class="b3c-table-wide__num b3c-num">
                                            @if (mark.minutesPresent() != null && mark.minutesPossible() != null)
                                                ${mark.minutesPresent()} / ${mark.minutesPossible()}
                                            @else
                                                —
                                            @endif
                                        </td>
                                        <td>
                                            ${mark.source() == null || mark.source().isBlank() ? "" : Character.toUpperCase(mark.source().charAt(0)) + mark.source().substring(1).replace('_', ' ')}
                                            @if (mark.clerkLocked())
                                                <span class="b3c-chip b3c-chip--warn">Locked by Attendance Desk</span>
                                            @endif
                                        </td>
                                        <td>${mark.comment() != null ? mark.comment() : "—"}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="stu-att-excuses-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stu-att-excuses-title">Absence Excuse History</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${excuses.size()}</span> ${excuses.size() == 1 ? "record" : "records"}</span>
                </div>
                @if (excuses.isEmpty())
                    <p class="b3c-box__empty">No absence excuses on file for this student.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Absence excuse history</caption>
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
                                        <td>@if (ex.batchSize() > 1)<span class="b3c-chip b3c-chip--info">Sibling Batch (<span class="b3c-num">${ex.batchSize()}</span>)</span>@else Single@endif</td>
                                        <td><span class="b3c-chip ${"pending".equals(ex.status()) ? "b3c-chip--warn" : "approved".equals(ex.status()) ? "b3c-chip--ok" : ""}">${ex.status() == null || ex.status().isBlank() ? "" : Character.toUpperCase(ex.status().charAt(0)) + ex.status().substring(1).replace('_', ' ')}</span></td>
                                        <td>${ex.appliedCode() != null ? ex.appliedCode() : "—"}</td>
                                        <td>${ex.reviewedByName() != null ? ex.reviewedByName() : "—"}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        </div>
    `
)
