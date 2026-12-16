@import java.util.List
@import org.hydrogen.domain.academics.AcademicsModels.CteDualCourseOption
@import org.hydrogen.domain.academics.AcademicsModels.CteVirtualDashboard
@import org.hydrogen.domain.academics.AcademicsModels.SchoolOption
@import org.hydrogen.domain.academics.AcademicsModels.SchoolYearOption
@import org.hydrogen.domain.academics.AcademicsModels.StudentCteDualRow
@import org.hydrogen.web.academics.AcademicsController
@import org.hydrogen.web.academics.AcademicsController.StudentPickerOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param CteVirtualDashboard dashboard
@param List<StudentPickerOption> studentOptions
@param Long filterSchoolId = null
@param String filterProgramType = ""
@param String notice = null
@param String error = null
!{
    String cleanProgramType = filterProgramType == null ? "" : filterProgramType.trim();
    boolean isFiltered = filterSchoolId != null || !cleanProgramType.isEmpty();
    int courseCount = dashboard.taggedCourses() != null ? dashboard.taggedCourses().size() : 0;
    int enrollmentCount = dashboard.enrollments() != null ? dashboard.enrollments().size() : 0;
    String cspNonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();
}
@template.layout.b3c_shell(
    pageTitle = "CTE & Virtual",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Academics",
    heading = "CTE & Virtual",
    extraCss = extraCss,
    stepper = @`<span class="b3c-list-meta">CIP / PSN · Dual Enrollment · <b>Section 21f</b></span>`,
    pivots = @`@template.academics.pivots(activeTab = "cte_virtual")`,
    headerActions = @`
        @if (dashboard.canManage())
            <a class="app-button app-button--main" href="#record-program-enrollment">@template.layout.icon(name = "add")Record Program Enrollment</a>
        @endif
    `,
    main = @`
    <div class="ac-page">
        @if (notice != null && !notice.isBlank())
            <div class="ac-banner ac-banner--ok" role="status" data-toast>
                <div class="ac-banner__body">
                    @template.layout.icon(name = "check_circle")
                    <div>
                        <p class="ac-banner__title">${notice}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="ac-banner ac-banner--danger" role="alert">
                <div class="ac-banner__body">
                    @template.layout.icon(name = "error")
                    <div>
                        <p class="ac-banner__title">${error}</p>
                    </div>
                </div>
            </div>
        @endif

        <dl class="b3c-figures" aria-label="CTE, dual enrollment, and Section 21f metrics">
            <div class="ac-fig--accent">
                <dt>CTE Students</dt>
                <dd class="b3c-num">${dashboard.cteCount()} <small>CIP / PSN career pathway enrollments</small></dd>
            </div>
            <div class="ac-fig--indigo">
                <dt>Dual Enrollment / EMC</dt>
                <dd class="b3c-num">${dashboard.dualEnrollmentCount()} <small>Postsecondary &amp; Early Middle College</small></dd>
            </div>
            <div class="ac-fig--warn">
                <dt>Section 21f Virtual</dt>
                <dd class="b3c-num">${dashboard.virtual21fCount()} <small>Online courses with assigned mentor</small></dd>
            </div>
        </dl>

        <section class="b3c-box b3c-box--flush" aria-labelledby="ac-cte-courses-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="ac-cte-courses-title">@template.layout.icon(name = "tune")Course Catalog Tagging (CIP / PSN &amp; Delivery Mode)</h2>
                <span class="b3c-box__meta b3c-num">${courseCount} course(s)</span>
            </div>

            @if (dashboard.taggedCourses() == null || dashboard.taggedCourses().isEmpty())
                <p class="b3c-box__empty">No active catalog courses are available for tagging.</p>
            @else
                <div class="ac-table-scroll">
                    <table class="b3c-table ac-table" data-no-row-select>
                        <caption class="b3c-sr-only">Course catalog CTE CIP, PSN, delivery mode, and virtual provider metadata</caption>
                        <thead>
                            <tr>
                                <th scope="col">Course</th>
                                <th scope="col">Delivery Mode</th>
                                <th scope="col">CTE CIP / PSN</th>
                                <th scope="col">Provider / College</th>
                                <th scope="col">Credits</th>
                                @if (dashboard.canManage())
                                    <th scope="col">Actions</th>
                                @endif
                            </tr>
                        </thead>
                        <tbody>
                            @for (CteDualCourseOption course : dashboard.taggedCourses())
                                !{
                                    String currentMode = course.deliveryMode() != null && !course.deliveryMode().isBlank()
                                            ? course.deliveryMode().trim()
                                            : "in_person";
                                }
                                <tr>
                                    <th scope="row">
                                        <div class="ac-cell-stack">
                                            <span class="ac-cell-primary">${course.title()}</span>
                                            <span class="ac-cell-meta"><code class="ac-code b3c-num">${course.courseCode()}</code></span>
                                        </div>
                                    </th>
                                    <td>
                                        <span class="b3c-chip ${AcademicsController.deliveryModeChipClass(currentMode)}">${AcademicsController.deliveryModeLabel(currentMode)}</span>
                                    </td>
                                    <td class="b3c-num">
                                        <div class="ac-cell-stack">
                                            @if (course.cteCipCode() != null && !course.cteCipCode().isBlank())
                                                <span>CIP <code class="ac-code">${course.cteCipCode()}</code></span>
                                            @else
                                                <span class="ac-cell-meta">No CIP code</span>
                                            @endif
                                            @if (course.ctePsn() != null && !course.ctePsn().isBlank())
                                                <span class="ac-cell-meta">PSN ${course.ctePsn()}</span>
                                            @endif
                                        </div>
                                    </td>
                                    <td>${course.providerName() != null && !course.providerName().isBlank() ? course.providerName() : "—"}</td>
                                    <td class="b3c-num">${AcademicsController.formatCredits(course.credits())}</td>
                                    @if (dashboard.canManage())
                                        <td>
                                            <div class="ac-row-actions">
                                                <details class="ac-actions">
                                                    <summary class="app-button app-button--standard ac-actions__trigger">Tag Course @template.layout.icon(name = "expand_more")</summary>
                                                    <div class="ac-actions__menu">
                                                        <form method="post" action="/academics/cte-virtual/courses/${course.id()}" class="ac-actions__form">
                                                            @template.layout.csrf()
                                                            <label class="ac-field">
                                                                <span class="ac-field__label">Delivery Mode</span>
                                                                <select class="ac-select ac-select--cell" name="deliveryMode" required>
                                                                    <option value="in_person" selected="${"in_person".equalsIgnoreCase(currentMode)}">In Person</option>
                                                                    <option value="section_21f_virtual" selected="${"section_21f_virtual".equalsIgnoreCase(currentMode)}">Section 21f Virtual</option>
                                                                    <option value="dual_enrollment" selected="${"dual_enrollment".equalsIgnoreCase(currentMode)}">Dual Enrollment</option>
                                                                    <option value="early_middle_college" selected="${"early_middle_college".equalsIgnoreCase(currentMode)}">Early Middle College</option>
                                                                    <option value="blended" selected="${"blended".equalsIgnoreCase(currentMode)}">Blended</option>
                                                                </select>
                                                            </label>
                                                            <label class="ac-field">
                                                                <span class="ac-field__label">CTE CIP Code (optional)</span>
                                                                <input class="ac-input ac-input--cell b3c-num" type="text" name="cteCipCode" maxlength="16" value="${course.cteCipCode() != null ? course.cteCipCode() : ""}" placeholder="e.g. 11.0201">
                                                            </label>
                                                            <label class="ac-field">
                                                                <span class="ac-field__label">CTE Program Serial Number / PSN (optional)</span>
                                                                <input class="ac-input ac-input--cell b3c-num" type="text" name="ctePsn" maxlength="24" value="${course.ctePsn() != null ? course.ctePsn() : ""}" placeholder="e.g. 12345">
                                                            </label>
                                                            <label class="ac-field">
                                                                <span class="ac-field__label">Virtual Provider or College (optional)</span>
                                                                <input class="ac-input ac-input--cell" type="text" name="providerName" maxlength="160" value="${course.providerName() != null ? course.providerName() : ""}" placeholder="e.g. Michigan Virtual or Community College">
                                                            </label>
                                                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save Metadata</button>
                                                        </form>
                                                    </div>
                                                </details>
                                            </div>
                                        </td>
                                    @endif
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        @if (dashboard.canManage())
            <section class="b3c-box" id="record-program-enrollment" aria-labelledby="ac-cte-add-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ac-cte-add-title">@template.layout.icon(name = "add")Record Student CTE / Dual Enrollment / Section 21f Enrollment</h2>
                    <span class="b3c-box__meta">Tracks CEPI CTE status, postsecondary credits, and Section 21f teacher mentors</span>
                </div>
                <form method="post" action="/academics/cte-virtual/enrollments" class="ac-stack">
                    @template.layout.csrf()
                    <div class="ac-form-grid ac-form-grid--3">
                        <div class="ac-field" data-student-picker data-picker-placeholder="Search by student name or Local ID">
                            <label class="ac-field__label" for="ac-cte-student">Student</label>
                            <select class="ac-select" id="ac-cte-student" name="studentId" required data-pii-blur>
                                <option value="">Choose a student</option>
                                @if (studentOptions != null)
                                    @for (StudentPickerOption st : studentOptions)
                                        <option value="${st.studentId()}" data-school-id="${st.schoolId()}">${st.displayName()} · ${st.localId() != null ? st.localId() : "No ID"}@if (st.gradeLevel() != null && !st.gradeLevel().isBlank()) · Gr ${st.gradeLevel()}@endif</option>
                                    @endfor
                                @endif
                            </select>
                        </div>
                        <label class="ac-field">
                            <span class="ac-field__label">School</span>
                            <select class="ac-select" name="schoolId">
                                <option value="">Use student home school</option>
                                @if (dashboard.schools() != null)
                                    @for (SchoolOption sc : dashboard.schools())
                                        <option value="${sc.id()}">${sc.name()}</option>
                                    @endfor
                                @endif
                            </select>
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">School Year</span>
                            <select class="ac-select" name="schoolYearId" required>
                                @if (dashboard.schoolYears() != null)
                                    @for (SchoolYearOption yr : dashboard.schoolYears())
                                        <option value="${yr.id()}" selected="${yr.active()}">${yr.name()}</option>
                                    @endfor
                                @endif
                            </select>
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Program Type</span>
                            <select class="ac-select" name="programType" required>
                                <option value="cte">CTE Career Pathway</option>
                                <option value="dual_enrollment">Dual Enrollment</option>
                                <option value="early_middle_college">Early Middle College (EMC)</option>
                                <option value="section_21f_virtual">Section 21f Virtual</option>
                            </select>
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Linked Catalog Course (optional)</span>
                            <select class="ac-select" name="courseId">
                                <option value="">No catalog link</option>
                                @if (dashboard.taggedCourses() != null)
                                    @for (CteDualCourseOption course : dashboard.taggedCourses())
                                        <option value="${course.id()}">${course.courseCode()} — ${course.title()}</option>
                                    @endfor
                                @endif
                            </select>
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">CTE Status (optional)</span>
                            <select class="ac-select" name="cteStatus">
                                <option value="">Not applicable</option>
                                <option value="participant">Participant</option>
                                <option value="concentrator">Concentrator</option>
                                <option value="completer">Completer</option>
                            </select>
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">CTE CIP Code (optional)</span>
                            <input class="ac-input b3c-num" type="text" name="cteCipCode" maxlength="16" placeholder="e.g. 51.0000">
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">CTE PSN (optional)</span>
                            <input class="ac-input b3c-num" type="text" name="ctePsn" maxlength="24" placeholder="e.g. 24011">
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">College Credits (optional)</span>
                            <input class="ac-input b3c-num" type="number" name="collegeCredits" min="0" max="120" step="0.5" placeholder="e.g. 3.0">
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Provider or College Name (optional)</span>
                            <input class="ac-input" type="text" name="providerOrCollegeName" maxlength="160" placeholder="e.g. Washtenaw Community College or Michigan Virtual">
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Mentor Teacher (Section 21f, optional)</span>
                            <input class="ac-input" type="text" name="mentorName" maxlength="120" placeholder="e.g. Jordan Ellis">
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Notes (optional)</span>
                            <input class="ac-input" type="text" name="notes" maxlength="500" placeholder="e.g. Fall term dual enrollment approval on file">
                        </label>
                    </div>
                    <div class="ac-form-actions">
                        <span class="ac-field__hint">Supports Michigan CTEIS participant/concentrator/completer tracking, dual enrollment college credits, and Section 21f mentor assignments.</span>
                        <div class="ac-form-actions__group">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save Enrollment</button>
                        </div>
                    </div>
                </form>
            </section>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="ac-cte-enrollments-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="ac-cte-enrollments-title">@template.layout.icon(name = "devices")Student CTE, Dual Enrollment &amp; Section 21f Roster</h2>
                <span class="b3c-box__meta b3c-num">${enrollmentCount} record(s)</span>
            </div>

            <form method="get" action="/academics/cte-virtual" class="b3c-filter ac-filter" aria-label="Filter student CTE and virtual enrollments">
                <label class="ac-field ac-field--compact">
                    <span class="ac-field__label">School</span>
                    <select class="ac-select" name="schoolId">
                        <option value="" selected="${filterSchoolId == null}">All schools</option>
                        @if (dashboard.schools() != null)
                            @for (SchoolOption sc : dashboard.schools())
                                <option value="${sc.id()}" selected="${filterSchoolId != null && filterSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                            @endfor
                        @endif
                    </select>
                </label>
                <label class="ac-field ac-field--compact">
                    <span class="ac-field__label">Program Type</span>
                    <select class="ac-select" name="programType">
                        <option value="" selected="${cleanProgramType.isEmpty()}">All programs</option>
                        <option value="cte" selected="${"cte".equalsIgnoreCase(cleanProgramType)}">CTE</option>
                        <option value="dual_enrollment" selected="${"dual_enrollment".equalsIgnoreCase(cleanProgramType)}">Dual Enrollment</option>
                        <option value="early_middle_college" selected="${"early_middle_college".equalsIgnoreCase(cleanProgramType)}">Early Middle College</option>
                        <option value="section_21f_virtual" selected="${"section_21f_virtual".equalsIgnoreCase(cleanProgramType)}">Section 21f Virtual</option>
                    </select>
                </label>
                <div class="ac-filter__actions">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Filter</button>
                    @if (isFiltered)
                        <a class="app-button app-button--standard" href="/academics/cte-virtual">Clear</a>
                    @endif
                </div>
            </form>

            @if (dashboard.enrollments() == null || dashboard.enrollments().isEmpty())
                <p class="b3c-box__empty">No student CTE, dual enrollment, or Section 21f virtual records match the selected filters.</p>
            @else
                <div class="ac-table-scroll">
                    <table class="b3c-table ac-table" data-no-row-select>
                        <caption class="b3c-sr-only">Student CTE, dual enrollment, early middle college, and Section 21f enrollments</caption>
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">School / Year</th>
                                <th scope="col">Program</th>
                                <th scope="col">Course / CIP &amp; PSN</th>
                                <th scope="col">Provider / College</th>
                                <th scope="col">Mentor &amp; Notes</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (StudentCteDualRow row : dashboard.enrollments())
                                <tr>
                                    <th scope="row">
                                        <div class="ac-cell-stack">
                                            <a class="ac-link" href="/students/${row.studentId()}/record" data-pii-blur>${row.studentName()}</a>
                                            <span class="ac-cell-meta b3c-num">
                                                @if (row.localId() != null && !row.localId().isBlank())
                                                    <span data-pii-blur>${row.localId()}</span>
                                                @endif
                                                @if (row.gradeLevel() != null && !row.gradeLevel().isBlank())
                                                    <span>Gr ${row.gradeLevel()}</span>
                                                @endif
                                            </span>
                                        </div>
                                    </th>
                                    <td>
                                        <div class="ac-cell-stack">
                                            <span>${row.schoolName()}</span>
                                            <span class="ac-cell-meta b3c-num">${row.schoolYearName()}</span>
                                        </div>
                                    </td>
                                    <td>
                                        <div class="ac-cell-stack">
                                            <span><span class="b3c-chip ${AcademicsController.programTypeChipClass(row.programType())}">${AcademicsController.programTypeLabel(row.programType())}</span></span>
                                            @if (row.cteStatus() != null && !row.cteStatus().isBlank())
                                                <span class="ac-cell-meta">CTE: ${AcademicsController.cteStatusLabel(row.cteStatus())}</span>
                                            @endif
                                        </div>
                                    </td>
                                    <td>
                                        <div class="ac-cell-stack">
                                            @if (row.courseLabel() != null && !row.courseLabel().isBlank())
                                                <span class="ac-cell-primary">${row.courseLabel()}</span>
                                            @else
                                                <span class="ac-cell-meta">External / Program-level</span>
                                            @endif
                                            @if ((row.cteCipCode() != null && !row.cteCipCode().isBlank()) || (row.ctePsn() != null && !row.ctePsn().isBlank()))
                                                <span class="ac-cell-meta b3c-num">
                                                    @if (row.cteCipCode() != null && !row.cteCipCode().isBlank())
                                                        <span>CIP ${row.cteCipCode()}</span>
                                                    @endif
                                                    @if (row.ctePsn() != null && !row.ctePsn().isBlank())
                                                        <span>PSN ${row.ctePsn()}</span>
                                                    @endif
                                                </span>
                                            @endif
                                        </div>
                                    </td>
                                    <td>
                                        <div class="ac-cell-stack">
                                            <span>${row.providerOrCollegeName() != null && !row.providerOrCollegeName().isBlank() ? row.providerOrCollegeName() : "—"}</span>
                                            @if (row.collegeCredits() != null)
                                                <span class="ac-cell-meta b3c-num">${AcademicsController.formatCredits(row.collegeCredits())} college cr</span>
                                            @endif
                                        </div>
                                    </td>
                                    <td>
                                        <div class="ac-cell-stack">
                                            @if (row.mentorName() != null && !row.mentorName().isBlank())
                                                <span class="ac-cell-primary">Mentor: ${row.mentorName()}</span>
                                            @endif
                                            @if (row.notes() != null && !row.notes().isBlank())
                                                <span class="ac-cell-meta">${row.notes()}</span>
                                            @endif
                                            @if ((row.mentorName() == null || row.mentorName().isBlank()) && (row.notes() == null || row.notes().isBlank()))
                                                <span class="ac-cell-meta">—</span>
                                            @endif
                                        </div>
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>
    </div>
    <script src="/js/student_picker.js" defer nonce="${cspNonce}"></script>
    `
)
