@import java.util.List
@import org.hydrogen.domain.counseling.CounselingModels.CaseloadWorkbenchView
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param CaseloadWorkbenchView workbench
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param String selectedFocus = "all"
@param String selectedGrade = ""
@param String searchQuery = ""
@param boolean canOpenCaseload = true
@param boolean canOpenEws = false
@param boolean canOpenMtss = false
@param boolean canOpenEdp = false
@param boolean canOpenReferrals = false
@param boolean canOpenRules = false
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Counseling · Caseload",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Counseling",
    heading = "Counseling",
    stepper = @`<span class="b3c-list-meta">${schoolName} · <b class="b3c-num">${workbench.scopeHeadline()}</b></span>`,
    headerActions = @`
        @if (canOpenEdp)
            <a class="app-button app-button--standard" href="/counseling/edp">EDP tracker</a>
        @endif
        @if (!workbench.rows().isEmpty())
            <a class="app-button app-button--main" href="/students/${workbench.rows().getFirst().studentId()}/counseling/conferences">Log conference</a>
        @endif
    `,
    pivots = @`
        @template.counseling.pivots(
            current = "caseload",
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

            <dl class="b3c-figures" aria-label="Caseload summary">
                <div>
                    <dt>On my caseload</dt>
                    <dd class="b3c-num">${workbench.onCaseloadCount()}</dd>
                </div>
                <div class="${workbench.edpNeededCount() > 0 ? "cns-fig--warn" : "cns-fig--ok"}">
                    <dt>EDP needed (7–12)</dt>
                    <dd class="b3c-num">${workbench.edpNeededCount()}</dd>
                </div>
                <div class="${workbench.mmcActionNeededCount() > 0 ? "cns-fig--danger" : "cns-fig--ok"}">
                    <dt>MMC action needed</dt>
                    <dd class="b3c-num">${workbench.mmcActionNeededCount()}</dd>
                </div>
                <div>
                    <dt>Referrals awaiting review</dt>
                    <dd class="b3c-num">${workbench.referralsAwaitingReview()}</dd>
                </div>
                <div>
                    <dt>Conferences this month</dt>
                    <dd class="b3c-num">${workbench.conferencesThisMonth()}</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/counseling">
                @if (schools.size() > 1)
                    <div class="app-field">
                        <label class="app-field__label" for="cns-school">School</label>
                        <select class="app-field__select" id="cns-school" name="schoolId">
                            <option value="">All schools</option>
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @endif
                <div class="app-field">
                    <label class="app-field__label" for="cns-q">Search name or ID</label>
                    <input class="app-field__input" id="cns-q" name="q" type="search" value="${searchQuery}" placeholder="Last name or Student ID">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="cns-focus">Focus</label>
                    <select class="app-field__select" id="cns-focus" name="focus">
                        <option value="all" selected="${"all".equals(selectedFocus)}">All students</option>
                        <option value="edp_needed" selected="${"edp_needed".equals(selectedFocus)}">EDP needed</option>
                        <option value="mmc_action" selected="${"mmc_action".equals(selectedFocus)}">MMC action needed</option>
                        <option value="active_mtss" selected="${"active_mtss".equals(selectedFocus)}">Active MTSS</option>
                        <option value="overrides" selected="${"overrides".equals(selectedFocus)}">Overrides</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="cns-grade">Grade</label>
                    <select class="app-field__select" id="cns-grade" name="grade">
                        <option value="" selected="${selectedGrade.isEmpty()}">All grades</option>
                        @for (var g : new String[] {"07", "08", "09", "10", "11", "12"})
                            <option value="${g}" selected="${g.equals(selectedGrade)}">Grade ${g}</option>
                        @endfor
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="caseload-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="caseload-list-title">Caseload students</h2>
                    <span class="b3c-box__meta b3c-num">${workbench.rows().size()} shown</span>
                </div>
                @if (workbench.rows().isEmpty())
                    <p class="b3c-box__empty">No students match the current caseload filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Caseload students table">
                        <table class="b3c-table-wide cns-stack">
                            <caption class="b3c-sr-only">Caseload students</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col" class="b3c-table-wide__num">Grade</th>
                                    <th scope="col">7–12 EDP</th>
                                    <th scope="col">MMC pace</th>
                                    <th scope="col">Next step</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : workbench.rows())
                                    <tr>
                                        <td data-label="Student">
                                            <a href="/students/${row.studentId()}/counseling" data-pii-blur="true">${row.displayName()}</a>
                                            <span class="cns-subline">
                                                ID <span class="b3c-num" data-pii-blur="true">${row.sisId()}</span>
                                                · ${"override".equals(row.assignmentSource()) ? "Override" : "Rule"}
                                            </span>
                                        </td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Grade">${row.gradeLevel()}</td>
                                        <td data-label="7–12 EDP">
                                            @if (!row.edpRequired())
                                                <span class="b3c-quiet">—</span>
                                            @elseif ("reviewed_current_year".equals(row.edpStatus()))
                                                <span class="b3c-chip b3c-chip--ok">Reviewed</span>
                                            @elseif ("in_progress".equals(row.edpStatus()))
                                                <span class="b3c-chip b3c-chip--info">In progress</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">Needed</span>
                                            @endif
                                            @if (row.primaryPathwayLabel() != null)
                                                <span class="cns-subline">${row.primaryPathwayLabel()}</span>
                                            @endif
                                        </td>
                                        <td data-label="MMC pace">
                                            @if (row.mmcStatus() == null)
                                                <span class="b3c-quiet">—</span>
                                            @elseif ("action_needed".equals(row.mmcStatus()))
                                                <span class="b3c-chip b3c-chip--alert">Action needed</span>
                                            @elseif ("behind".equals(row.mmcStatus()))
                                                <span class="b3c-chip b3c-chip--warn">Behind</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--ok">On track</span>
                                            @endif
                                            @if (row.mmcSummaryNote() != null && !row.mmcSummaryNote().isEmpty())
                                                <span class="cns-subline b3c-num">${row.mmcSummaryNote()}</span>
                                            @endif
                                        </td>
                                        <td data-label="Next step">${row.nextStep()}</td>
                                        <td class="b3c-table-wide__actions" data-label="Actions">
                                            <a href="/students/${row.studentId()}/counseling">Open</a>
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
