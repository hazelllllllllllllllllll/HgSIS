@import java.util.List
@import org.hydrogen.domain.academics.AcademicsModels.CourseDemandSummaryRow
@import org.hydrogen.domain.academics.AcademicsModels.CourseRequestWindowView
@import org.hydrogen.domain.academics.AcademicsModels.CourseRequestsDashboard
@import org.hydrogen.domain.academics.AcademicsModels.SchoolOption
@import org.hydrogen.domain.academics.AcademicsModels.SchoolYearOption
@import org.hydrogen.domain.academics.AcademicsModels.StudentCourseRequestRow
@import org.hydrogen.web.academics.AcademicsController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param CourseRequestsDashboard dashboard
@param List<CourseRequestWindowView> requestPeriods
@param int openPeriodCount = 0
@param Long filterSchoolId = null
@param Long filterTargetYearId = null
@param String defaultOpensOn = ""
@param String defaultClosesOn = ""
@param String notice = null
@param String error = null
!{
    boolean isFiltered = filterSchoolId != null || filterTargetYearId != null;
    int periodCount = requestPeriods != null ? requestPeriods.size() : 0;
    int demandCount = dashboard.demandSummary() != null ? dashboard.demandSummary().size() : 0;
    int recentCount = dashboard.recentRequests() != null ? dashboard.recentRequests().size() : 0;
}
@template.layout.b3c_shell(
    pageTitle = "Course Requests",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Academics",
    heading = "Course Requests",
    extraCss = extraCss,
    stepper = @`<span class="b3c-list-meta">Online Course Selection · <b>${dashboard.totalActiveRequests()}</b> Active Requests</span>`,
    pivots = @`@template.academics.pivots(activeTab = "course_requests")`,
    headerActions = @`
        @if (dashboard.canManage())
            <a class="app-button app-button--main" href="#configure-request-window">@template.layout.icon(name = "event_note")Configure Portal Window</a>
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

        <dl class="b3c-figures" aria-label="Course request demand metrics">
            <div class="ac-fig--accent">
                <dt>Active Requests</dt>
                <dd class="b3c-num">${dashboard.totalActiveRequests()} <small>Primary &amp; alternate requests submitted</small></dd>
            </div>
            <div class="ac-fig--indigo">
                <dt>Students Requesting</dt>
                <dd class="b3c-num">${dashboard.uniqueStudentsRequested()} <small>Unique students with active selections</small></dd>
            </div>
            <div class="ac-fig--ok">
                <dt>Open Request Periods</dt>
                <dd class="b3c-num">${openPeriodCount} <small>${periodCount} configured submission period(s)</small></dd>
            </div>
        </dl>

        @if (dashboard.canManage())
            <section class="b3c-box" id="configure-request-window" aria-labelledby="ac-cr-window-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ac-cr-window-title">@template.layout.icon(name = "event_note")Portal Course Request Window</h2>
                    <span class="b3c-box__meta">Controls student and family online self-selection dates and credit request caps</span>
                </div>
                <form method="post" action="/academics/course-requests/window" class="ac-stack">
                    @template.layout.csrf()
                    <input type="hidden" name="portalEnabledSubmitted" value="true">
                    <div class="ac-form-grid ac-form-grid--3">
                        <label class="ac-field">
                            <span class="ac-field__label">School</span>
                            <select class="ac-select" name="schoolId" required>
                                <option value="">Choose school</option>
                                @if (dashboard.schools() != null)
                                    @for (SchoolOption sc : dashboard.schools())
                                        <option value="${sc.id()}" selected="${filterSchoolId != null && filterSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                                    @endfor
                                @endif
                            </select>
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Target School Year</span>
                            <select class="ac-select" name="targetSchoolYearId" required>
                                <option value="">Choose target year</option>
                                @if (dashboard.schoolYears() != null)
                                    @for (SchoolYearOption yr : dashboard.schoolYears())
                                        <option value="${yr.id()}" selected="${filterTargetYearId != null && filterTargetYearId.longValue() == yr.id()}">${yr.name()}</option>
                                    @endfor
                                @endif
                            </select>
                        </label>
                        <div class="ac-field">
                            <span class="ac-field__label">Portal Self-Selection</span>
                            <div class="ac-check-box">
                                <label class="ac-check-label">
                                    <input type="checkbox" name="portalEnabled" value="true" checked>
                                    <span>Allow student &amp; family portal requests</span>
                                </label>
                            </div>
                        </div>
                        <label class="ac-field">
                            <span class="ac-field__label">Opens On</span>
                            <input class="ac-input b3c-num" type="date" name="opensOn" value="${defaultOpensOn}" required>
                        </label>
                        <label class="ac-field">
                            <span class="ac-field__label">Closes On</span>
                            <input class="ac-input b3c-num" type="date" name="closesOn" value="${defaultClosesOn}" required>
                        </label>
                        <div class="ac-form-grid">
                            <label class="ac-field">
                                <span class="ac-field__label">Min Requests</span>
                                <input class="ac-input b3c-num" type="number" name="minRequests" min="0" max="20" value="6" required>
                            </label>
                            <label class="ac-field">
                                <span class="ac-field__label">Max Requests</span>
                                <input class="ac-input b3c-num" type="number" name="maxRequests" min="0" max="20" value="8" required>
                            </label>
                        </div>
                        <label class="ac-field ac-form-grid__full">
                            <span class="ac-field__label">Portal Instructions (optional)</span>
                            <textarea class="ac-textarea" name="instructions" maxlength="1000" placeholder="e.g. Choose 6 primary courses and 2 alternates for next school year. Counselors review all selections before master schedule loading."></textarea>
                        </label>
                    </div>
                    <div class="ac-form-actions">
                        <span class="ac-field__hint">Saving a school and target year updates any existing portal submission window for that pair.</span>
                        <div class="ac-form-actions__group">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save Request Window</button>
                        </div>
                    </div>
                </form>
            </section>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="ac-cr-periods-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="ac-cr-periods-title">@template.layout.icon(name = "schedule")Configured Submission Periods</h2>
                <span class="b3c-box__meta b3c-num">${periodCount} period(s)</span>
            </div>

            @if (requestPeriods == null || requestPeriods.isEmpty())
                <p class="b3c-box__empty">No portal course request submission periods have been configured yet.</p>
            @else
                <div class="ac-table-scroll">
                    <table class="b3c-table ac-table" data-no-row-select>
                        <caption class="b3c-sr-only">Configured school course request submission periods</caption>
                        <thead>
                            <tr>
                                <th scope="col">School</th>
                                <th scope="col">Target Year</th>
                                <th scope="col">Submission Dates</th>
                                <th scope="col">Request Limits</th>
                                <th scope="col">Portal Status</th>
                                <th scope="col">Instructions</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (CourseRequestWindowView period : requestPeriods)
                                !{
                                    String opensText = period.opensOn() != null ? period.opensOn().toString() : "—";
                                    String closesText = period.closesOn() != null ? period.closesOn().toString() : "—";
                                }
                                <tr>
                                    <th scope="row"><span class="ac-cell-primary">${period.schoolName()}</span></th>
                                    <td class="b3c-num">${period.targetSchoolYearName()}</td>
                                    <td class="b3c-num">${opensText} to ${closesText}</td>
                                    <td class="b3c-num">${period.minRequests()} – ${period.maxRequests()} courses</td>
                                    <td>
                                        @if (period.currentlyOpen())
                                            <span class="b3c-chip b3c-chip--ok">Open Now</span>
                                        @elseif (period.portalEnabled())
                                            <span class="b3c-chip b3c-chip--info">Scheduled</span>
                                        @else
                                            <span class="b3c-chip">Portal Off</span>
                                        @endif
                                    </td>
                                    <td>
                                        <span class="ac-cell-meta">${period.instructions() != null && !period.instructions().isBlank() ? period.instructions() : "—"}</span>
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        <section class="b3c-box b3c-box--flush" aria-labelledby="ac-cr-demand-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="ac-cr-demand-title">@template.layout.icon(name = "analytics")Course Demand Summary</h2>
                <span class="b3c-box__meta b3c-num">${demandCount} course(s) requested</span>
            </div>

            <form method="get" action="/academics/course-requests" class="b3c-filter ac-filter" aria-label="Filter course request demand">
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
                    <span class="ac-field__label">Target School Year</span>
                    <select class="ac-select" name="targetYearId">
                        <option value="" selected="${filterTargetYearId == null}">All school years</option>
                        @if (dashboard.schoolYears() != null)
                            @for (SchoolYearOption yr : dashboard.schoolYears())
                                <option value="${yr.id()}" selected="${filterTargetYearId != null && filterTargetYearId.longValue() == yr.id()}">${yr.name()}</option>
                            @endfor
                        @endif
                    </select>
                </label>
                <div class="ac-filter__actions">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Filter</button>
                    @if (isFiltered)
                        <a class="app-button app-button--standard" href="/academics/course-requests">Clear</a>
                    @endif
                </div>
            </form>

            @if (dashboard.demandSummary() == null || dashboard.demandSummary().isEmpty())
                <p class="b3c-box__empty">No course requests have been submitted for the selected school and year.</p>
            @else
                <div class="ac-table-scroll">
                    <table class="b3c-table ac-table" data-no-row-select>
                        <caption class="b3c-sr-only">Next-year course request demand totals by course</caption>
                        <thead>
                            <tr>
                                <th scope="col">Course</th>
                                <th scope="col">Department</th>
                                <th scope="col">Credits</th>
                                <th scope="col">Primary</th>
                                <th scope="col">Alternate</th>
                                <th scope="col">Total Requests</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (CourseDemandSummaryRow row : dashboard.demandSummary())
                                <tr>
                                    <th scope="row">
                                        <div class="ac-cell-stack">
                                            <span class="ac-cell-primary">${row.title()}</span>
                                            <span class="ac-cell-meta"><code class="ac-code b3c-num">${row.courseCode()}</code></span>
                                        </div>
                                    </th>
                                    <td>${row.department() != null && !row.department().isBlank() ? row.department() : "—"}</td>
                                    <td class="b3c-num">${AcademicsController.formatCredits(row.credits())}</td>
                                    <td class="b3c-num">${row.primaryRequests()}</td>
                                    <td class="b3c-num">${row.alternateRequests()}</td>
                                    <td class="b3c-num"><span class="ac-cell-primary">${row.totalRequests()}</span></td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        <section class="b3c-box b3c-box--flush" aria-labelledby="ac-cr-recent-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="ac-cr-recent-title">@template.layout.icon(name = "playlist_add")Recent Student Requests</h2>
                <span class="b3c-box__meta b3c-num">${recentCount} shown</span>
            </div>

            @if (dashboard.recentRequests() == null || dashboard.recentRequests().isEmpty())
                <p class="b3c-box__empty">No recent student course requests match the current filter.</p>
            @else
                <div class="ac-table-scroll">
                    <table class="b3c-table ac-table" data-no-row-select>
                        <caption class="b3c-sr-only">Recent student course requests</caption>
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">Course</th>
                                <th scope="col">Priority</th>
                                <th scope="col">Notes</th>
                                <th scope="col">Submitted</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (StudentCourseRequestRow row : dashboard.recentRequests())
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
                                            <span class="ac-cell-primary">${row.courseTitle()}</span>
                                            <span class="ac-cell-meta"><code class="ac-code b3c-num">${row.courseCode()}</code></span>
                                        </div>
                                    </td>
                                    <td>
                                        <span class="b3c-chip ${AcademicsController.priorityChipClass(row.priority())}">${AcademicsController.priorityLabel(row.priority())}</span>
                                    </td>
                                    <td>
                                        <span class="ac-cell-meta">${row.notes() != null && !row.notes().isBlank() ? row.notes() : "—"}</span>
                                    </td>
                                    <td class="b3c-num">${AcademicsController.formatTimestamp(row.createdAt())}</td>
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
