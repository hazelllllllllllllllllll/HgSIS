@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.CourseOption
@import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.CourseRequestRow
@import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.StudentOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<CourseRequestRow> requests
@param List<SchoolOption> viewableSchools
@param List<SchoolOption> editableSchools
@param Long selectedSchoolId
@param List<CourseOption> courses
@param List<StudentOption> students
@param boolean canEdit
@param String notice
@param String error
@template.layout.b3c_shell(
    pageTitle = "Course Requests · Schedule Builder",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Scheduling",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${requests.size()}</b> active requests</span>`,
    heading = "Student course requests",
    headerActions = @`
        <a class="app-button app-button--standard" href="/scheduling/builder">Back to scenarios</a>
    `,
    pivots = @`
        @template.layout.pivot(label = "Scenarios", href = "/scheduling/builder", current = false)
        @template.layout.pivot(label = "Course requests", href = "/scheduling/builder/requests", current = true)
        @template.layout.pivot(label = "Live sections", href = "/scheduling", current = false)
    `,
    main = @`
        <link rel="stylesheet" href="/css/schedulebuilder.css">
        @if(notice != null && !notice.isBlank())
            <div class="sb-banner sb-banner--ok" role="status">${notice}</div>
        @endif
        @if(error != null && !error.isBlank())
            <div class="sb-banner sb-banner--danger" role="alert">${error}</div>
        @endif

        @if(canEdit && !editableSchools.isEmpty())
            <section class="b3c-box" aria-labelledby="sb-add-req">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="sb-add-req">Add course request</h2></div>
                <div class="b3c-box__body">
                    <form method="post" action="/scheduling/builder/requests" class="sb-form-grid">
                        @template.layout.csrf()
                        <div class="sb-field">
                            <label for="req-school">School</label>
                            <select id="req-school" name="schoolId" required>
                                @for(var s : editableSchools)
                                    <option value="${s.id()}">${s.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sb-field">
                            <label for="req-student">Student</label>
                            <select id="req-student" name="studentId" required>
                                @for(var st : students)
                                    <option value="${st.id()}">${st.displayName()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sb-field">
                            <label for="req-course">Course</label>
                            <select id="req-course" name="courseId" required>
                                @for(var c : courses)
                                    <option value="${c.id()}">${c.courseCode()} · ${c.title()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sb-field">
                            <label for="req-priority">Priority</label>
                            <select id="req-priority" name="priority">
                                <option value="primary">Primary</option>
                                <option value="alternate">Alternate</option>
                            </select>
                        </div>
                        <div class="sb-field">
                            <label for="req-notes">Notes (optional)</label>
                            <input id="req-notes" name="notes" type="text" maxlength="400">
                        </div>
                        <div class="sb-field sb-field--end">
                            <button type="submit" class="app-button app-button--main">Add request</button>
                        </div>
                    </form>
                </div>
            </section>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="sb-req-table">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="sb-req-table">Active course requests</h2>
                <span class="b3c-box__meta">${schoolName}</span>
            </div>
            @if(requests.isEmpty())
                <p class="b3c-box__empty">No active course requests recorded for the current school year.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Student course requests</caption>
                        <thead>
                            <tr>
                                <th scope="col">Course</th>
                                <th scope="col">Student</th>
                                <th scope="col">Grade</th>
                                <th scope="col">School</th>
                                <th scope="col">Priority</th>
                                @if(canEdit)<th scope="col" class="b3c-table-wide__actions">Action</th>@endif
                            </tr>
                        </thead>
                        <tbody>
                            @for(var r : requests)
                                <tr>
                                    <td class="admin-list__name">${r.courseCode()} <span class="b3c-quiet">· ${r.courseTitle()}</span></td>
                                    <td><span data-pii-blur>${r.studentDisplayName()}</span> (<span class="b3c-num" data-pii-blur>${r.studentSisId()}</span>)</td>
                                    <td class="b3c-num">${r.gradeLevel()}</td>
                                    <td>${r.schoolName()}</td>
                                    <td><span class="sb-badge">${r.priority()}</span></td>
                                    @if(canEdit)
                                        <td class="b3c-table-wide__actions">
                                            <form method="post" action="/scheduling/builder/requests/${r.id()}/withdraw" class="sb-inline-form">
                                                @template.layout.csrf()
                                                <button type="submit" class="app-button app-button--standard">Withdraw</button>
                                            </form>
                                        </td>
                                    @endif
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>
    `
)
