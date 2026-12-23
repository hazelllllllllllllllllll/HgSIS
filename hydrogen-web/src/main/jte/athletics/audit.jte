@import java.util.List
@import org.hydrogen.domain.athletics.AthleticsModels.ActivityTeamRow
@import org.hydrogen.domain.athletics.AthleticsModels.EligibilityAuditRunRow
@import org.hydrogen.domain.athletics.AthleticsModels.EligibilityAuditStudentRow
@import org.hydrogen.domain.athletics.AthleticsModels.SchoolAccess
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.web.athletics.AthleticsEligibilityController
@import org.hydrogen.web.athletics.AthleticsEligibilityController.SchoolYearChoice
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param SchoolAccess access
@param List<SchoolYearChoice> schoolYears
@param long selectedSchoolYearId
@param String schoolYearName
@param List<EligibilityAuditRunRow> runs
@param List<ActivityTeamRow> teams
@param EligibilityAuditRunRow selectedRun = null
@param List<EligibilityAuditStudentRow> auditRows
@param Long selectedTeamId = null
@param String eligibilityFilter
@param String defaultAuditWeekOf
@param String notice = null
@param String error = null
!{final String q = "?schoolId=" + selectedSchoolId + "&schoolYearId=" + selectedSchoolYearId;}
!{final String schoolQ = "?schoolId=" + selectedSchoolId;}
@template.layout.b3c_shell(
    pageTitle = "MHSAA Eligibility Audit",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Athletics",
    heading = "MHSAA Weekly Eligibility Audits",
    stepper = @`<span class="b3c-list-meta">${schoolYearName} · Append-only weekly snapshots · <b class="b3c-num">${runs.size()}</b> recorded runs</span>`,
    headerActions = @`
        @if (access.canViewCoachSheet() || access.canManage())
            @if (selectedRun != null)
                <a class="app-button app-button--main" href="/athletics/coach-sheet?schoolId=${selectedSchoolId}&amp;runId=${selectedRun.id()}">Coach Sheet for Snapshot</a>
            @else
                <a class="app-button app-button--main" href="/athletics/coach-sheet${schoolQ}">Coach Eligibility Sheet</a>
            @endif
        @endif
    `,
    pivots = @`
        @template.layout.pivot(label = "Teams & Clubs", href = "/athletics" + q, current = false)
        @template.layout.pivot(label = "Clearances", href = "/athletics/clearances" + q, current = false)
        @template.layout.pivot(label = "MHSAA Audits", href = "/athletics/audit" + q, current = true)
        @if (access.canViewCoachSheet() || access.canManage())
            @template.layout.pivot(label = "Coach Sheet", href = "/athletics/coach-sheet" + schoolQ, current = false)
        @endif
    `,
    extraCss = "/css/students.css,/css/athletics.css",
    main = @`
        <div class="ath-page">
            @if (notice != null && !notice.isBlank())
                <div class="ath-banner ath-banner--ok" role="status">
                    <div class="ath-banner__body"><p class="ath-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="ath-banner ath-banner--danger" role="alert">
                    <div class="ath-banner__body"><p class="ath-banner__title">${error}</p></div>
                </div>
            @endif

            @if (access.canManage())
                <section class="b3c-box" aria-labelledby="ath-run-audit-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ath-run-audit-title">Run manual MHSAA eligibility audit</h2>
                        <span class="b3c-box__meta">Evaluates live gradebook scores, posted marks, clearances, and boolean fee status into an immutable snapshot</span>
                    </div>
                    <form class="ath-inline-form" method="post" action="/athletics/audit/run">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                        <input type="hidden" name="schoolYearId" value="${selectedSchoolYearId}">
                        <label class="app-field__label" for="ath-audit-week">Audit week of</label>
                        <input class="app-field__input b3c-num" id="ath-audit-week" type="date" name="auditWeekOf" value="${defaultAuditWeekOf}" required>
                        <button type="submit" class="app-button app-button--main">Run manual audit now</button>
                    </form>
                </section>
            @endif

            <form class="b3c-filter" method="get" action="/athletics/audit">
                @if (schools.size() > 1)
                    <div class="app-field ath-filter-field">
                        <label class="app-field__label" for="ath-aud-school">School</label>
                        <select class="app-field__select" id="ath-aud-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @else
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                @endif
                <div class="app-field ath-filter-field">
                    <label class="app-field__label" for="ath-aud-year">School year</label>
                    <select class="app-field__select" id="ath-aud-year" name="schoolYearId">
                        @for (var sy : schoolYears)
                            <option value="${sy.id()}" selected="${sy.id() == selectedSchoolYearId}">${sy.name()}</option>
                        @endfor
                    </select>
                </div>
                @if (!runs.isEmpty())
                    <div class="app-field ath-filter-field">
                        <label class="app-field__label" for="ath-aud-run">Audit snapshot</label>
                        <select class="app-field__select" id="ath-aud-run" name="runId">
                            @for (var r : runs)
                                <option value="${r.id()}" selected="${selectedRun != null && r.id() == selectedRun.id()}">
                                    Week of ${AthleticsEligibilityController.formatDate(r.auditWeekOf())} (${AthleticsEligibilityController.triggerSourceLabel(r.triggerSource())})
                                </option>
                            @endfor
                        </select>
                    </div>
                @endif
                <div class="app-field ath-filter-field">
                    <label class="app-field__label" for="ath-aud-team">Team</label>
                    <select class="app-field__select" id="ath-aud-team" name="teamId">
                        <option value="" selected="${selectedTeamId == null}">All teams</option>
                        @for (var t : teams)
                            <option value="${t.id()}" selected="${selectedTeamId != null && selectedTeamId.longValue() == t.id()}">${t.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field ath-filter-field">
                    <label class="app-field__label" for="ath-aud-status">Eligibility</label>
                    <select class="app-field__select" id="ath-aud-status" name="eligibilityStatus">
                        <option value="all" selected="${"all".equals(eligibilityFilter)}">All statuses</option>
                        @for (var st : AthleticsEligibilityController.UI_ELIGIBILITY_STATUSES)
                            <option value="${st[0]}" selected="${st[0].equals(eligibilityFilter)}">${st[1]}</option>
                        @endfor
                    </select>
                </div>
                <div class="ath-filter-actions">
                    <button type="submit" class="app-button app-button--standard">Apply</button>
                </div>
            </form>

            @if (selectedRun != null)
                <dl class="b3c-figures" aria-label="Selected MHSAA audit snapshot totals">
                    <div class="ath-fig--accent">
                        <dt>Evaluated entries</dt>
                        <dd class="b3c-num">${selectedRun.totalStudents()}</dd>
                        <dd class="ath-fig__sub">Week of ${AthleticsEligibilityController.formatDate(selectedRun.auditWeekOf())}</dd>
                    </div>
                    <div class="ath-fig--ok">
                        <dt>Eligible</dt>
                        <dd class="b3c-num">${selectedRun.eligibleCount()}</dd>
                        <dd class="ath-fig__sub">Cleared for competition</dd>
                    </div>
                    <div class="ath-fig--warn">
                        <dt>Probation</dt>
                        <dd class="b3c-num">${selectedRun.probationCount()}</dd>
                        <dd class="ath-fig__sub">Expiring physical, fee, or roster warning</dd>
                    </div>
                    <div class="ath-fig--danger">
                        <dt>Ineligible</dt>
                        <dd class="b3c-num">${selectedRun.ineligibleCount()}</dd>
                        <dd class="ath-fig__sub">Credit load, GPA, clearance, or suspension</dd>
                    </div>
                </dl>

                <section class="b3c-box b3c-box--flush" aria-labelledby="ath-audit-rows-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ath-audit-rows-title">Immutable audit snapshot results</h2>
                        <span class="b3c-box__meta">
                            <span class="b3c-num">${auditRows.size()}</span> row(s) ·
                            ${selectedRun.gradingPeriodName() != null ? selectedRun.gradingPeriodName() : "School Year"} ·
                            ${AthleticsEligibilityController.formatTimestamp(selectedRun.createdAt())}
                        </span>
                    </div>
                    @if (auditRows.isEmpty())
                        <p class="b3c-box__empty">No evaluated students match the selected team or eligibility filter.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="MHSAA eligibility audit snapshot rows">
                            <table class="b3c-table-wide">
                                <caption class="b3c-sr-only">MHSAA eligibility audit evaluation rows</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Team</th>
                                        <th scope="col">Student</th>
                                        <th scope="col">Grade</th>
                                        <th scope="col">Credits Passing</th>
                                        <th scope="col">Credit Pass %</th>
                                        <th scope="col">Term GPA</th>
                                        <th scope="col">Clearance</th>
                                        <th scope="col">Fee Cleared</th>
                                        <th scope="col">Eligibility</th>
                                        <th scope="col">Reason Flags</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var row : auditRows)
                                        <tr class="${AthleticsEligibilityController.eligibilityRowClass(row.eligibilityStatus())}">
                                            <td>
                                                <a href="/athletics/teams/${row.teamId()}"><strong>${row.teamName()}</strong></a>
                                                <div class="b3c-quiet">${AthleticsEligibilityController.levelLabel(row.levelCode())} · ${AthleticsEligibilityController.seasonLabel(row.seasonCode())}</div>
                                            </td>
                                            <td>
                                                <strong data-pii-blur="true">${row.studentName()}</strong>
                                                @if (row.studentSisId() != null && !row.studentSisId().isBlank())
                                                    <div class="b3c-quiet b3c-num" data-pii-blur="true">${row.studentSisId()}</div>
                                                @endif
                                            </td>
                                            <td class="b3c-num">${row.gradeLevel() != null ? row.gradeLevel() : "—"}</td>
                                            <td class="b3c-num">${AthleticsEligibilityController.formatCredits(row.creditsPassing())} / ${AthleticsEligibilityController.formatCredits(row.creditsAttempted())}</td>
                                            <td class="b3c-num"><strong>${AthleticsEligibilityController.formatPercent(row.creditPassPct())}</strong></td>
                                            <td class="b3c-num">${AthleticsEligibilityController.formatGpa(row.termGpa())}</td>
                                            <td>
                                                <span class="ath-chip ${AthleticsEligibilityController.clearanceChipClass(row.clearanceStatus())}">
                                                    ${AthleticsEligibilityController.clearanceLabel(row.clearanceStatus())}
                                                </span>
                                            </td>
                                            <td>
                                                <span class="ath-chip ${row.feeCleared() ? "ath-chip--ok" : "ath-chip--warn"}">
                                                    ${row.feeCleared() ? "Cleared" : "Pending"}
                                                </span>
                                            </td>
                                            <td>
                                                <span class="ath-chip ${AthleticsEligibilityController.eligibilityChipClass(row.eligibilityStatus())}">
                                                    ${AthleticsEligibilityController.eligibilityLabel(row.eligibilityStatus())}
                                                </span>
                                            </td>
                                            <td>
                                                @if (row.reasonCodes().isEmpty())
                                                    <span class="b3c-quiet">None</span>
                                                @else
                                                    <div class="ath-reasons">
                                                        @for (var code : row.reasonCodes())
                                                            <span class="ath-reason-tag">${AthleticsEligibilityController.reasonCodeLabel(code)}</span>
                                                        @endfor
                                                    </div>
                                                @endif
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>
            @else
                <section class="b3c-box" aria-labelledby="ath-no-audit-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ath-no-audit-title">No eligibility audits recorded yet</h2>
                    </div>
                    <p class="b3c-box__empty">Run a manual MHSAA eligibility audit above to generate the first immutable eligibility snapshot for ${schoolName}.</p>
                </section>
            @endif

            @if (!runs.isEmpty())
                <section class="b3c-box b3c-box--flush" aria-labelledby="ath-run-history-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ath-run-history-title">Recent audit snapshot history</h2>
                        <span class="b3c-box__meta">Append-only compliance archive</span>
                    </div>
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="MHSAA eligibility audit run history">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Historical MHSAA eligibility audit runs</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Week Of</th>
                                    <th scope="col">Source</th>
                                    <th scope="col">Grading Period</th>
                                    <th scope="col">Total</th>
                                    <th scope="col">Eligible</th>
                                    <th scope="col">Probation</th>
                                    <th scope="col">Ineligible</th>
                                    <th scope="col">Recorded</th>
                                    <th scope="col" class="b3c-table-wide__actions">View</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var run : runs)
                                    <tr>
                                        <td class="b3c-num"><strong>${AthleticsEligibilityController.formatDate(run.auditWeekOf())}</strong></td>
                                        <td>${AthleticsEligibilityController.triggerSourceLabel(run.triggerSource())}</td>
                                        <td>${run.gradingPeriodName() != null ? run.gradingPeriodName() : "—"}</td>
                                        <td class="b3c-num">${run.totalStudents()}</td>
                                        <td class="b3c-num">${run.eligibleCount()}</td>
                                        <td class="b3c-num">${run.probationCount()}</td>
                                        <td class="b3c-num">${run.ineligibleCount()}</td>
                                        <td class="b3c-num">${AthleticsEligibilityController.formatTimestamp(run.createdAt())}</td>
                                        <td class="b3c-table-wide__actions">
                                            <a class="app-button app-button--standard" href="/athletics/audit?schoolId=${selectedSchoolId}&amp;schoolYearId=${selectedSchoolYearId}&amp;runId=${run.id()}">Open</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                </section>
            @endif
        </div>
    `
)
