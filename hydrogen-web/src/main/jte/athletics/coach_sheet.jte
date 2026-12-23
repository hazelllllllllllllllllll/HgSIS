@import java.util.List
@import org.hydrogen.domain.athletics.AthleticsModels.ActivityTeamRow
@import org.hydrogen.domain.athletics.AthleticsModels.CoachSheetRow
@import org.hydrogen.domain.athletics.AthleticsModels.EligibilityAuditRunRow
@import org.hydrogen.domain.athletics.AthleticsModels.SchoolAccess
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.web.athletics.AthleticsEligibilityController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param SchoolAccess access
@param List<ActivityTeamRow> teams
@param List<EligibilityAuditRunRow> runs
@param Long selectedTeamId = null
@param ActivityTeamRow selectedTeam = null
@param Long selectedRunId = null
@param EligibilityAuditRunRow selectedRun = null
@param String statusFilter
@param List<CoachSheetRow> rows
@param int totalCount
@param int eligibleCount
@param int probationCount
@param int ineligibleCount
@param String generatedOn
!{final String schoolQ = "?schoolId=" + selectedSchoolId;}
!{final String csvHref = "/athletics/coach-sheet?schoolId=" + selectedSchoolId
        + (selectedTeamId != null ? "&teamId=" + selectedTeamId : "")
        + (selectedRunId != null ? "&runId=" + selectedRunId : "")
        + (!"all".equals(statusFilter) ? "&status=" + statusFilter : "")
        + "&format=csv";}
@template.layout.b3c_shell(
    pageTitle = "Coach & AD Eligibility Sheet",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Athletics",
    heading = "Coach & AD Eligibility Sheet",
    stepper = @`<span class="b3c-list-meta">${selectedTeam != null ? selectedTeam.name() : "All Active Teams"} · <b class="b3c-num">${eligibleCount}</b> eligible · <b class="b3c-num">${probationCount}</b> probation · <b class="b3c-num">${ineligibleCount}</b> ineligible</span>`,
    headerActions = @`
        <a class="app-button app-button--main ath-no-print" href="${csvHref}">Download CSV</a>
        <a class="app-button app-button--standard ath-no-print" href="/athletics${schoolQ}">Back to Athletics</a>
    `,
    pivots = @`
        @template.layout.pivot(label = "Teams & Clubs", href = "/athletics" + schoolQ, current = false)
        @template.layout.pivot(label = "Clearances", href = "/athletics/clearances" + schoolQ, current = false)
        @template.layout.pivot(label = "MHSAA Audits", href = "/athletics/audit" + schoolQ, current = false)
        @template.layout.pivot(label = "Coach Sheet", href = "/athletics/coach-sheet" + schoolQ, current = true)
    `,
    extraCss = "/css/students.css,/css/athletics.css",
    main = @`
        <div class="ath-page">
            <div class="ath-notice-strip ath-no-print">
                <span><strong>Printable Coach &amp; AD Roster:</strong> Use your browser Print command for a clean bench copy, or download CSV. Shows participation readiness, clearance status badges, and boolean fee clearance.</span>
            </div>

            <form class="b3c-filter ath-no-print" method="get" action="/athletics/coach-sheet">
                @if (schools.size() > 1)
                    <div class="app-field ath-filter-field">
                        <label class="app-field__label" for="ath-cs-school">School</label>
                        <select class="app-field__select" id="ath-cs-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @else
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                @endif
                <div class="app-field ath-filter-field">
                    <label class="app-field__label" for="ath-cs-team">Team</label>
                    <select class="app-field__select" id="ath-cs-team" name="teamId">
                        <option value="" selected="${selectedTeamId == null}">All active teams</option>
                        @for (var t : teams)
                            <option value="${t.id()}" selected="${selectedTeamId != null && selectedTeamId.longValue() == t.id()}">${t.name()} (${AthleticsEligibilityController.levelLabel(t.levelCode())})</option>
                        @endfor
                    </select>
                </div>
                @if (!runs.isEmpty())
                    <div class="app-field ath-filter-field">
                        <label class="app-field__label" for="ath-cs-run">Audit snapshot</label>
                        <select class="app-field__select" id="ath-cs-run" name="runId">
                            <option value="" selected="${selectedRunId == null}">Latest audit snapshot</option>
                            @for (var r : runs)
                                <option value="${r.id()}" selected="${selectedRunId != null && selectedRunId.longValue() == r.id()}">Week of ${AthleticsEligibilityController.formatDate(r.auditWeekOf())}</option>
                            @endfor
                        </select>
                    </div>
                @endif
                <div class="app-field ath-filter-field">
                    <label class="app-field__label" for="ath-cs-status">Eligibility</label>
                    <select class="app-field__select" id="ath-cs-status" name="status">
                        <option value="all" selected="${"all".equals(statusFilter)}">All statuses</option>
                        @for (var st : AthleticsEligibilityController.UI_ELIGIBILITY_STATUSES)
                            <option value="${st[0]}" selected="${st[0].equals(statusFilter)}">${st[1]}</option>
                        @endfor
                    </select>
                </div>
                <div class="ath-filter-actions">
                    <button type="submit" class="app-button app-button--standard">Update sheet</button>
                    <a class="app-button app-button--standard" href="${csvHref}">CSV</a>
                </div>
            </form>

            <dl class="b3c-figures ath-no-print" aria-label="Coach eligibility sheet totals">
                <div class="ath-fig--accent">
                    <dt>Total rostered</dt>
                    <dd class="b3c-num">${totalCount}</dd>
                    <dd class="ath-fig__sub">${selectedTeam != null ? selectedTeam.name() : schoolName}</dd>
                </div>
                <div class="ath-fig--ok">
                    <dt>Eligible</dt>
                    <dd class="b3c-num">${eligibleCount}</dd>
                    <dd class="ath-fig__sub">Cleared to play</dd>
                </div>
                <div class="ath-fig--warn">
                    <dt>Probation</dt>
                    <dd class="b3c-num">${probationCount}</dd>
                    <dd class="ath-fig__sub">Monitor clearance or fee</dd>
                </div>
                <div class="ath-fig--danger">
                    <dt>Ineligible</dt>
                    <dd class="b3c-num">${ineligibleCount}</dd>
                    <dd class="ath-fig__sub">Hold from competition</dd>
                </div>
            </dl>

            <section class="b3c-box b3c-box--flush" aria-labelledby="ath-sheet-title">
                <div class="ath-print-header">
                    <h2 class="ath-print-header__title" id="ath-sheet-title">
                        ${schoolName} · ${selectedTeam != null ? selectedTeam.name() : "Coach & AD Eligibility Sheet"}
                    </h2>
                    <p class="ath-print-header__meta">
                        Generated ${generatedOn}
                        @if (selectedRun != null)
                            · Audit week of ${AthleticsEligibilityController.formatDate(selectedRun.auditWeekOf())}
                        @endif
                    </p>
                </div>
                <div class="ath-sheet-legend">
                    <span><strong>Legend:</strong></span>
                    <span class="ath-chip ath-chip--ok">Eligible / Cleared</span>
                    <span class="ath-chip ath-chip--warn">Probation / Expiring Soon / Pending</span>
                    <span class="ath-chip ath-chip--danger">Ineligible / Expired / Missing</span>
                </div>

                @if (rows.isEmpty())
                    <p class="b3c-box__empty">No active rostered students match the selected team or eligibility filters.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Printable coach eligibility sheet">
                        <table class="b3c-table-wide ath-sheet-table">
                            <caption class="b3c-sr-only">Coach and athletic director student eligibility sheet</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Team</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Grade</th>
                                    <th scope="col">Roster</th>
                                    <th scope="col">Clearance</th>
                                    <th scope="col">Physical Expires</th>
                                    <th scope="col">Fee Cleared</th>
                                    <th scope="col">Eligibility</th>
                                    <th scope="col">Credit %</th>
                                    <th scope="col">Term GPA</th>
                                    <th scope="col">Flags</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : rows)
                                    <tr class="${AthleticsEligibilityController.eligibilityRowClass(row.eligibilityStatus())}">
                                        <td>
                                            <strong>${row.teamName()}</strong>
                                            <div class="b3c-quiet">${AthleticsEligibilityController.levelLabel(row.levelCode())} · ${AthleticsEligibilityController.seasonLabel(row.seasonCode())}</div>
                                        </td>
                                        <td>
                                            <strong data-pii-blur="true">${row.studentName()}</strong>
                                            @if (row.studentSisId() != null && !row.studentSisId().isBlank())
                                                <div class="b3c-quiet b3c-num" data-pii-blur="true">${row.studentSisId()}</div>
                                            @endif
                                        </td>
                                        <td class="b3c-num">${row.gradeLevel() != null ? row.gradeLevel() : "—"}</td>
                                        <td>
                                            <span class="ath-chip ${AthleticsEligibilityController.rosterStatusChipClass(row.rosterStatus())}">
                                                ${AthleticsEligibilityController.rosterStatusLabel(row.rosterStatus())}
                                            </span>
                                        </td>
                                        <td>
                                            <span class="ath-chip ${AthleticsEligibilityController.clearanceChipClass(row.clearanceStatus())}">
                                                ${AthleticsEligibilityController.clearanceLabel(row.clearanceStatus())}
                                            </span>
                                        </td>
                                        <td class="b3c-num">${AthleticsEligibilityController.formatDate(row.physicalExpiresOn())}</td>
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
                                        <td class="b3c-num">${AthleticsEligibilityController.formatPercent(row.creditPassPct())}</td>
                                        <td class="b3c-num">${AthleticsEligibilityController.formatGpa(row.termGpa())}</td>
                                        <td>
                                            @if (row.reasonCodes().isEmpty())
                                                <span class="b3c-quiet">—</span>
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
        </div>
    `
)
