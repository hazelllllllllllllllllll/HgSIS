@import java.util.List
@import org.hydrogen.domain.counseling.CounselingModels.CaseloadDryRunPreview
@import org.hydrogen.domain.counseling.CounselingModels.CaseloadOverride
@import org.hydrogen.domain.counseling.CounselingModels.CaseloadRule
@import org.hydrogen.domain.counseling.CounselingModels.StaffOption
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param CaseloadDryRunPreview preview
@param List<CaseloadRule> rules
@param List<CaseloadOverride> overrides
@param List<StaffOption> counselors
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param String overrideQuery = ""
@param boolean canOpenCaseload = false
@param boolean canOpenEws = false
@param boolean canOpenMtss = false
@param boolean canOpenEdp = false
@param boolean canOpenReferrals = false
@param boolean canOpenRules = true
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Counseling · Caseload rules",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Counseling",
    heading = "Counseling",
    stepper = @`<span class="b3c-list-meta">${schoolName} · <b class="b3c-num">${preview.schoolYearName()}</b> · Caseload rule builder</span>`,
    headerActions = @`
        <form class="cns-inline-form" method="post" action="/counseling/rules/copy-prior-year">
            @template.layout.csrf()
            <input type="hidden" name="schoolId" value="${preview.schoolId()}">
            <button type="submit" class="app-button app-button--standard">Copy rules from last year</button>
        </form>
        <a class="app-button app-button--main" href="#add-rule-form">Add rule</a>
    `,
    pivots = @`
        @template.counseling.pivots(
            current = "rules",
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

            @if (schools.size() > 1)
                <form class="b3c-filter" method="get" action="/counseling/rules">
                    <div class="app-field">
                        <label class="app-field__label" for="rule-school">School</label>
                        <select class="app-field__select" id="rule-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <button type="submit" class="app-button app-button--standard">Apply</button>
                </form>
            @endif

            @if (preview.unassignedCount() > 0)
                <div class="cns-banner cns-banner--danger" role="status">
                    <div>
                        <p class="cns-banner__title">Unassigned students (<span class="b3c-num">${preview.unassignedCount()}</span>)</p>
                        <p class="cns-banner__text">These students match no rule and have no override.</p>
                    </div>
                    <a class="app-button app-button--standard" href="#unassigned-list">View list</a>
                </div>
            @else
                <div class="cns-banner cns-banner--ok" role="status">
                    <div>
                        <p class="cns-banner__title">Every enrolled student has a counselor</p>
                        <p class="cns-banner__text">All <span class="b3c-num">${preview.totalEnrolled()}</span> active primary enrollments match a rule or override.</p>
                    </div>
                </div>
            @endif

            @if (preview.headcounts().size() <= 4)
                <dl class="b3c-figures" aria-label="Projected counselor headcounts">
                    @for (var hc : preview.headcounts())
                        <div>
                            <dt>${hc.counselorName()}</dt>
                            <dd class="b3c-num">${hc.totalCount()}</dd>
                        </div>
                    @endfor
                    @if (preview.unassignedCount() > 0)
                        <div class="cns-fig--danger">
                            <dt>Unassigned</dt>
                            <dd class="b3c-num">${preview.unassignedCount()}</dd>
                        </div>
                    @endif
                </dl>
            @endif

            <div class="b3c-cols">
                <section class="b3c-box b3c-box--flush" aria-labelledby="rules-table-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="rules-table-title">Building caseload rules</h2>
                        <span class="b3c-box__meta">Evaluated in priority order when no primary override exists</span>
                    </div>
                    @if (rules.isEmpty())
                        <p class="b3c-box__empty">No active caseload rules configured for this school year.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Caseload rules table">
                            <table class="b3c-table-wide cns-stack">
                                <caption class="b3c-sr-only">Caseload assignment rules</caption>
                                <thead>
                                    <tr>
                                        <th scope="col" class="b3c-table-wide__num">Priority</th>
                                        <th scope="col">Counselor</th>
                                        <th scope="col">Last name range</th>
                                        <th scope="col">Grades</th>
                                        <th scope="col">Cohort</th>
                                        <th scope="col">Custom field</th>
                                        <th scope="col" class="b3c-table-wide__num">Projected</th>
                                        <th scope="col">Actions</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var r : rules)
                                        <tr>
                                            <td class="b3c-table-wide__num b3c-num" data-label="Priority">${r.priority()}</td>
                                            <td data-label="Counselor">
                                                ${r.counselorName()}
                                                <span class="cns-subline">${r.ruleName()}</span>
                                            </td>
                                            <td class="b3c-num" data-label="Last name range">${r.lastNameRangeLabel()}</td>
                                            <td class="b3c-num" data-label="Grades">${r.gradeSummaryLabel()}</td>
                                            <td class="b3c-num" data-label="Cohort">${r.graduationCohortYear() != null ? r.graduationCohortYear().toString() : "—"}</td>
                                            <td data-label="Custom field">${r.customFieldKey() != null ? r.customFieldKey() + " = " + r.customFieldValue() : "—"}</td>
                                            <td class="b3c-table-wide__num b3c-num" data-label="Projected">${r.projectedStudentCount()}</td>
                                            <td class="b3c-table-wide__actions" data-label="Actions">
                                                <form class="cns-inline-form" method="post" action="/counseling/rules/${r.id()}/deactivate">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="schoolId" value="${preview.schoolId()}">
                                                    <button type="submit" class="app-button app-button--text">Deactivate</button>
                                                </form>
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

                <section class="b3c-box" id="add-rule-form" aria-labelledby="add-rule-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="add-rule-title">Add rule</h2>
                    </div>
                    <form method="post" action="/counseling/rules">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolId" value="${preview.schoolId()}">
                        <div class="app-field">
                            <label class="app-field__label" for="r-counselor">Counselor</label>
                            <select class="app-field__select" id="r-counselor" name="counselorUserId" required>
                                @for (var c : counselors)
                                    <option value="${c.userId()}">${c.displayName()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="r-name">Rule label</label>
                            <input class="app-field__input" id="r-name" name="ruleName" type="text" required placeholder="Last name A–G">
                        </div>
                        <div class="cns-form-grid">
                            <div class="app-field">
                                <label class="app-field__label" for="r-start">Last name from</label>
                                <input class="app-field__input" id="r-start" name="lastNameStart" type="text" placeholder="A">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="r-end">Last name to</label>
                                <input class="app-field__input" id="r-end" name="lastNameEnd" type="text" placeholder="G">
                            </div>
                        </div>
                        <fieldset>
                            <legend>Grades (optional)</legend>
                            <div class="app-check-boxes">
                                @for (var g : new String[] {"07", "08", "09", "10", "11", "12"})
                                    <label class="app-check"><input class="app-check__input" type="checkbox" name="grades" value="${g}"><span>${g}</span></label>
                                @endfor
                            </div>
                        </fieldset>
                        <div class="cns-form-grid">
                            <div class="app-field">
                                <label class="app-field__label" for="r-cohort">Graduation cohort</label>
                                <input class="app-field__input b3c-num" id="r-cohort" name="graduationCohortYear" type="number" min="2020" max="2045">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="r-priority">Priority</label>
                                <input class="app-field__input b3c-num" id="r-priority" name="priority" type="number" min="1" value="10" required>
                            </div>
                        </div>
                        <div class="cns-form-grid">
                            <div class="app-field">
                                <label class="app-field__label" for="r-cfkey">Custom field key</label>
                                <input class="app-field__input" id="r-cfkey" name="customFieldKey" type="text" placeholder="academy">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="r-cfval">Custom field value</label>
                                <input class="app-field__input" id="r-cfval" name="customFieldValue" type="text" placeholder="stem">
                            </div>
                        </div>
                        <div class="cns-actions-row">
                            <button type="submit" class="app-button app-button--main">Save rule</button>
                        </div>
                    </form>
                </section>
            </div>

            @if (!preview.unassignedStudents().isEmpty())
                <section class="b3c-box b3c-box--flush" id="unassigned-list" aria-labelledby="unassigned-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="unassigned-title">Unassigned students</h2>
                        <span class="b3c-box__meta b3c-num">${preview.unassignedStudents().size()} students</span>
                    </div>
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Unassigned students">
                        <table class="b3c-table-wide cns-stack">
                            <caption class="b3c-sr-only">Unassigned students</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Student ID</th>
                                    <th scope="col" class="b3c-table-wide__num">Grade</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var u : preview.unassignedStudents())
                                    <tr>
                                        <td data-label="Student" data-pii-blur="true">${u.displayName()}</td>
                                        <td class="b3c-num" data-label="Student ID" data-pii-blur="true">${u.sisId()}</td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Grade">${u.gradeLevel()}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="overrides-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="overrides-title">Explicit counselor overrides</h2>
                    <span class="b3c-box__meta">Primary overrides replace rule matches immediately</span>
                </div>
                <div class="cns-box-pad">
                    <form class="b3c-filter" method="get" action="/counseling/rules">
                        <input type="hidden" name="schoolId" value="${preview.schoolId()}">
                        <div class="app-field">
                            <label class="app-field__label" for="ov-search">Search overrides</label>
                            <input class="app-field__input" id="ov-search" name="overrideQuery" type="search" value="${overrideQuery}" placeholder="Student or counselor name">
                        </div>
                        <button type="submit" class="app-button app-button--standard">Apply</button>
                    </form>
                </div>
                @if (overrides.isEmpty())
                    <p class="b3c-box__empty">No active explicit overrides for this school year.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Explicit overrides table">
                        <table class="b3c-table-wide cns-stack">
                            <caption class="b3c-sr-only">Explicit caseload overrides</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Type</th>
                                    <th scope="col">Counselor</th>
                                    <th scope="col">Effective dates</th>
                                    <th scope="col">Reason</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var ov : overrides)
                                    <tr>
                                        <td data-label="Student">
                                            <span data-pii-blur="true">${ov.studentDisplayName()}</span>
                                            <span class="cns-subline b3c-num" data-pii-blur="true">${ov.sisId()}</span>
                                        </td>
                                        <td data-label="Type">
                                            @if (ov.primary())
                                                <span class="b3c-chip b3c-chip--info">Primary</span>
                                            @else
                                                <span class="b3c-chip">Secondary</span>
                                            @endif
                                        </td>
                                        <td data-label="Counselor">${ov.counselorName()}</td>
                                        <td class="b3c-num" data-label="Effective dates">
                                            ${ov.effectiveFrom() != null ? ov.effectiveFrom().toString() : "—"}
                                            – ${ov.effectiveTo() != null ? ov.effectiveTo().toString() : "open"}
                                        </td>
                                        <td data-label="Reason">${ov.assignmentReason()}</td>
                                        <td class="b3c-table-wide__actions" data-label="Actions">
                                            <form class="cns-inline-form" method="post" action="/counseling/overrides/${ov.id()}/end">
                                                @template.layout.csrf()
                                                <input type="hidden" name="schoolId" value="${preview.schoolId()}">
                                                <button type="submit" class="app-button app-button--text">End assignment</button>
                                            </form>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
                <div class="cns-box-pad">
                    <details class="cns-disclosure">
                        <summary class="app-button app-button--standard">Add override</summary>
                        <div class="cns-disclosure__panel">
                            <form class="cns-form-grid" method="post" action="/counseling/overrides">
                                @template.layout.csrf()
                                <input type="hidden" name="schoolId" value="${preview.schoolId()}">
                                <div class="app-field">
                                    <label class="app-field__label" for="ov-student">Student ID</label>
                                    <input class="app-field__input b3c-num" id="ov-student" name="studentId" type="number" required>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="ov-counselor">Counselor</label>
                                    <select class="app-field__select" id="ov-counselor" name="counselorUserId" required>
                                        @for (var c : counselors)
                                            <option value="${c.userId()}">${c.displayName()}</option>
                                        @endfor
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="ov-primary">Assignment type</label>
                                    <select class="app-field__select" id="ov-primary" name="primary">
                                        <option value="true">Primary override (replaces rule)</option>
                                        <option value="false">Secondary co-assigned specialist</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="ov-reason">Reason</label>
                                    <select class="app-field__select" id="ov-reason" name="assignmentReason">
                                        <option value="manual_override">Manual override</option>
                                        <option value="sibling_alignment">Sibling alignment</option>
                                        <option value="academy_cohort">Academy cohort</option>
                                        <option value="special_program">Special program</option>
                                        <option value="temporary_coverage">Temporary coverage</option>
                                        <option value="secondary_specialist">Secondary specialist</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="ov-from">Effective from</label>
                                    <input class="app-field__input b3c-num" id="ov-from" name="effectiveFrom" type="date">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="ov-to">Effective to (optional)</label>
                                    <input class="app-field__input b3c-num" id="ov-to" name="effectiveTo" type="date">
                                </div>
                                <div class="app-field cns-form-grid__full">
                                    <label class="app-field__label" for="ov-notes">Notes (optional)</label>
                                    <input class="app-field__input" id="ov-notes" name="notes" type="text" maxlength="500">
                                </div>
                                <div class="cns-form-grid__full">
                                    <button type="submit" class="app-button app-button--main">Save override</button>
                                </div>
                            </form>
                        </div>
                    </details>
                </div>
            </section>
        </div>
    `
)
