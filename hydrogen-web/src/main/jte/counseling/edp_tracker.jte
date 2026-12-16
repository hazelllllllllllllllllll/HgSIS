@import java.util.List
@import org.hydrogen.domain.counseling.CounselingModels.EdpTrackerView
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param EdpTrackerView tracker
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param String selectedGrade = ""
@param String selectedStatus = "all"
@param boolean canOpenCaseload = false
@param boolean canOpenEws = false
@param boolean canOpenMtss = false
@param boolean canOpenEdp = true
@param boolean canOpenReferrals = false
@param boolean canOpenRules = false
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Counseling · EDP tracker",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Counseling",
    heading = "Counseling",
    stepper = @`<span class="b3c-list-meta">${schoolName} · <b class="b3c-num">${tracker.schoolYearName()}</b> · Michigan 7–12 EDP compliance (<span class="b3c-num">${tracker.completionPercent()}%</span> reviewed)</span>`,
    pivots = @`
        @template.counseling.pivots(
            current = "edp",
            canOpenCaseload = canOpenCaseload,
            canOpenEws = canOpenEws,
            canOpenMtss = canOpenMtss,
            canOpenEdp = canOpenEdp,
            canOpenReferrals = canOpenReferrals,
            canOpenRules = canOpenRules
        )
    `,
    extraCss = "/css/counseling.css",
    main = @`
        <div class="cns-page cns-touch">
            @if (notice != null && !notice.isBlank())
                <div class="cns-banner cns-banner--ok" role="status"><p class="cns-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="cns-banner cns-banner--danger" role="alert"><p class="cns-banner__title">${error}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="EDP completion summary">
                <div>
                    <dt>Grades 7–12 students</dt>
                    <dd class="b3c-num">${tracker.totalRequiredStudents()}</dd>
                </div>
                <div class="cns-fig--ok">
                    <dt>Reviewed current year</dt>
                    <dd class="b3c-num">${tracker.reviewedCount()}</dd>
                </div>
                <div>
                    <dt>In progress</dt>
                    <dd class="b3c-num">${tracker.inProgressCount()}</dd>
                </div>
                <div class="${tracker.notStartedCount() > 0 ? "cns-fig--warn" : "cns-fig--ok"}">
                    <dt>Not started</dt>
                    <dd class="b3c-num">${tracker.notStartedCount()}</dd>
                </div>
                <div>
                    <dt>Personal Curriculum active</dt>
                    <dd class="b3c-num">${tracker.personalCurriculumCount()}</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/counseling/edp">
                @if (schools.size() > 1)
                    <div class="app-field">
                        <label class="app-field__label" for="edp-school">School</label>
                        <select class="app-field__select" id="edp-school" name="schoolId">
                            <option value="">All schools</option>
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @endif
                <div class="app-field">
                    <label class="app-field__label" for="edp-grade">Grade</label>
                    <select class="app-field__select" id="edp-grade" name="grade">
                        <option value="" selected="${selectedGrade.isEmpty()}">Grades 7–12</option>
                        @for (var g : new String[] {"07", "08", "09", "10", "11", "12"})
                            <option value="${g}" selected="${g.equals(selectedGrade)}">Grade ${g}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="edp-status">Status</label>
                    <select class="app-field__select" id="edp-status" name="status">
                        <option value="all" selected="${"all".equals(selectedStatus)}">All statuses</option>
                        <option value="not_started" selected="${"not_started".equals(selectedStatus)}">Not started</option>
                        <option value="in_progress" selected="${"in_progress".equals(selectedStatus)}">In progress</option>
                        <option value="reviewed_current_year" selected="${"reviewed_current_year".equals(selectedStatus)}">Reviewed current year</option>
                        <option value="personal_curriculum" selected="${"personal_curriculum".equals(selectedStatus)}">Personal Curriculum active</option>
                        <option value="missing_ack" selected="${"missing_ack".equals(selectedStatus)}">Missing portal acknowledgement</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="edp-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="edp-table-title">Educational Development Plans (MCL 380.1278b)</h2>
                    <span class="b3c-box__meta b3c-num">${tracker.rows().size()} students</span>
                </div>
                @if (tracker.rows().isEmpty())
                    <p class="b3c-box__empty">No Grade 7–12 students match the selected EDP filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="EDP tracker table">
                        <table class="b3c-table-wide cns-stack">
                            <caption class="b3c-sr-only">Grade 7-12 EDP tracker</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col" class="b3c-table-wide__num">Grade</th>
                                    <th scope="col">Career pathway</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__num">Planned cr</th>
                                    <th scope="col">Reviewed on</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : tracker.rows())
                                    <tr>
                                        <td data-label="Student">
                                            <a href="/students/${row.studentId()}/counseling/edp" data-pii-blur="true">${row.displayName()}</a>
                                            <span class="cns-subline b3c-num" data-pii-blur="true">${row.sisId()}</span>
                                        </td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Grade">${row.gradeLevel()}</td>
                                        <td data-label="Career pathway">
                                            ${row.primaryPathwayLabel() != null ? row.primaryPathwayLabel() : "—"}
                                            @if (row.personalCurriculumActive())
                                                <span class="b3c-chip">PC</span>
                                            @endif
                                        </td>
                                        <td data-label="Status">
                                            @if ("reviewed_current_year".equals(row.status()))
                                                <span class="b3c-chip b3c-chip--ok">Reviewed</span>
                                            @elseif ("in_progress".equals(row.status()))
                                                <span class="b3c-chip b3c-chip--info">In progress</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">Not started</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Planned cr">${row.plannedCreditsTotal()}</td>
                                        <td class="b3c-num" data-label="Reviewed on">${row.reviewedOn() != null ? row.reviewedOn().toString() : "—"}</td>
                                        <td class="b3c-table-wide__actions" data-label="Actions">
                                            <a href="/students/${row.studentId()}/counseling/edp">Open EDP</a>
                                        </td>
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
