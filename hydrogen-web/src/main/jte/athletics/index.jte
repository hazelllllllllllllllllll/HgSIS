@import java.util.List
@import org.hydrogen.domain.athletics.AthleticsModels.ActivityTeamRow
@import org.hydrogen.domain.athletics.AthleticsModels.EligibilityAuditRunRow
@import org.hydrogen.domain.athletics.AthleticsModels.SchoolAccess
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.web.athletics.AthleticsEligibilityController
@import org.hydrogen.web.athletics.AthleticsEligibilityController.ClearanceSummary
@import org.hydrogen.web.athletics.AthleticsEligibilityController.FeeProgramChoice
@import org.hydrogen.web.athletics.AthleticsEligibilityController.SchoolYearChoice
@import org.hydrogen.web.athletics.AthleticsEligibilityController.StaffChoice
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
@param String teamTypeFilter
@param String seasonFilter
@param boolean showInactive
@param List<ActivityTeamRow> teams
@param int activeTeamsCount
@param int totalActiveRoster
@param ClearanceSummary clearanceSummary
@param EligibilityAuditRunRow latestAuditRun = null
@param List<StaffChoice> coaches
@param List<FeeProgramChoice> feePrograms
@param String defaultAuditWeekOf
@param String notice = null
@param String error = null
!{final String q = "?schoolId=" + selectedSchoolId + "&schoolYearId=" + selectedSchoolYearId;}
!{final String schoolQ = "?schoolId=" + selectedSchoolId;}
@template.layout.b3c_shell(
    pageTitle = "Athletics & Eligibility",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Athletics",
    heading = "Athletics & MHSAA Eligibility",
    stepper = @`<span class="b3c-list-meta">${schoolYearName} · <b class="b3c-num">${activeTeamsCount}</b> active teams &amp; clubs · <b class="b3c-num">${totalActiveRoster}</b> rostered</span>`,
    headerActions = @`
        @if (access.canViewCoachSheet() || access.canManage())
            <a class="app-button app-button--main" href="/athletics/coach-sheet${schoolQ}">Coach Eligibility Sheet</a>
        @endif
        <a class="app-button app-button--standard" href="/athletics/audit${q}">MHSAA Audits</a>
    `,
    pivots = @`
        @template.layout.pivot(label = "Teams & Clubs", href = "/athletics" + q, current = true)
        @template.layout.pivot(label = "Clearances", href = "/athletics/clearances" + q, current = false)
        @template.layout.pivot(label = "MHSAA Audits", href = "/athletics/audit" + q, current = false)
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

            <div class="ath-notice-strip">
                <span><strong>MHSAA Eligibility Summary:</strong> Displays physical, concussion acknowledgment, and parent consent status badges alongside boolean fee clearance for rostered students.</span>
            </div>

            <form class="b3c-filter" method="get" action="/athletics">
                @if (schools.size() > 1)
                    <div class="app-field ath-filter-field">
                        <label class="app-field__label" for="ath-school-sel">School</label>
                        <select class="app-field__select" id="ath-school-sel" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @else
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                @endif
                <div class="app-field ath-filter-field">
                    <label class="app-field__label" for="ath-year-sel">School year</label>
                    <select class="app-field__select" id="ath-year-sel" name="schoolYearId">
                        @for (var sy : schoolYears)
                            <option value="${sy.id()}" selected="${sy.id() == selectedSchoolYearId}">${sy.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field ath-filter-field">
                    <label class="app-field__label" for="ath-type-sel">Activity type</label>
                    <select class="app-field__select" id="ath-type-sel" name="teamType">
                        <option value="all" selected="${"all".equals(teamTypeFilter)}">All types</option>
                        @for (var t : AthleticsEligibilityController.UI_TEAM_TYPES)
                            <option value="${t[0]}" selected="${t[0].equals(teamTypeFilter)}">${t[1]}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field ath-filter-field">
                    <label class="app-field__label" for="ath-season-sel">Season</label>
                    <select class="app-field__select" id="ath-season-sel" name="season">
                        <option value="all" selected="${"all".equals(seasonFilter)}">All seasons</option>
                        @for (var s : AthleticsEligibilityController.UI_SEASONS)
                            <option value="${s[0]}" selected="${s[0].equals(seasonFilter)}">${s[1]}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ath-inactive-chk">
                        <input id="ath-inactive-chk" type="checkbox" name="showInactive" value="true" checked="${showInactive}">
                        Include inactive
                    </label>
                </div>
                <div class="ath-filter-actions">
                    <button type="submit" class="app-button app-button--standard">Apply filters</button>
                </div>
            </form>

            <dl class="b3c-figures" aria-label="Athletics and eligibility summary">
                <div class="ath-fig--accent">
                    <dt>Active teams &amp; clubs</dt>
                    <dd class="b3c-num">${activeTeamsCount}</dd>
                    <dd class="ath-fig__sub"><span class="b3c-num">${totalActiveRoster}</span> active/probation rostered</dd>
                </div>
                <div class="ath-fig--ok">
                    <dt>Clearances valid</dt>
                    <dd class="b3c-num">${clearanceSummary.cleared()}</dd>
                    <dd class="ath-fig__sub">of <span class="b3c-num">${clearanceSummary.total()}</span> tracked in ${schoolYearName}</dd>
                </div>
                <div class="ath-fig--warn">
                    <dt>Expiring within 30 days</dt>
                    <dd class="b3c-num">${clearanceSummary.expiringSoon()}</dd>
                    <dd class="ath-fig__sub">Action needed before lapse</dd>
                </div>
                <div class="ath-fig--danger">
                    <dt>Expired or missing</dt>
                    <dd class="b3c-num">${clearanceSummary.expired() + clearanceSummary.missing()}</dd>
                    <dd class="ath-fig__sub"><span class="b3c-num">${clearanceSummary.expired()}</span> expired · <span class="b3c-num">${clearanceSummary.missing()}</span> missing</dd>
                </div>
            </dl>

            <section class="b3c-box" aria-labelledby="ath-latest-audit-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ath-latest-audit-title">Latest MHSAA weekly eligibility audit</h2>
                    @if (latestAuditRun != null)
                        <span class="b3c-box__meta">Week of ${AthleticsEligibilityController.formatDate(latestAuditRun.auditWeekOf())} · ${AthleticsEligibilityController.triggerSourceLabel(latestAuditRun.triggerSource())}</span>
                    @else
                        <span class="b3c-box__meta">No snapshot recorded yet</span>
                    @endif
                </div>
                @if (latestAuditRun != null)
                    <div class="ath-form-actions">
                        <span class="ath-chip ath-chip--ok">Eligible: ${latestAuditRun.eligibleCount()}</span>
                        <span class="ath-chip ath-chip--warn">Probation: ${latestAuditRun.probationCount()}</span>
                        <span class="ath-chip ath-chip--danger">Ineligible: ${latestAuditRun.ineligibleCount()}</span>
                        <span class="b3c-quiet">Evaluated ${latestAuditRun.totalStudents()} roster entries on ${AthleticsEligibilityController.formatTimestamp(latestAuditRun.createdAt())}</span>
                        <a class="app-button app-button--standard" href="/athletics/audit?schoolId=${selectedSchoolId}&amp;schoolYearId=${selectedSchoolYearId}&amp;runId=${latestAuditRun.id()}">Inspect audit snapshot</a>
                    </div>
                @else
                    <p class="b3c-quiet">No weekly or manual MHSAA eligibility audit has been run for ${schoolName} yet.</p>
                @endif
                @if (access.canManage())
                    <form class="ath-inline-form" method="post" action="/athletics/audit/run">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                        <input type="hidden" name="schoolYearId" value="${selectedSchoolYearId}">
                        <label class="app-field__label" for="ath-quick-audit-week">Audit week of</label>
                        <input class="app-field__input b3c-num" id="ath-quick-audit-week" type="date" name="auditWeekOf" value="${defaultAuditWeekOf}" required>
                        <button type="submit" class="app-button app-button--main">Run manual MHSAA audit</button>
                    </form>
                @endif
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="ath-teams-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ath-teams-title">Teams, clubs &amp; performing arts</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${teams.size()}</span> listed for ${schoolYearName}</span>
                </div>
                @if (teams.isEmpty())
                    <p class="b3c-box__empty">No athletic teams, clubs, or performing arts groups match the current filters.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Teams and clubs roster directory">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Athletic teams, clubs, and performing arts activities</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Team / Activity</th>
                                    <th scope="col">Type</th>
                                    <th scope="col">Season</th>
                                    <th scope="col">Level</th>
                                    <th scope="col">Coach / Advisor</th>
                                    <th scope="col">MHSAA Thresholds</th>
                                    <th scope="col">Roster</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var team : teams)
                                    <tr>
                                        <td>
                                            <a href="/athletics/teams/${team.id()}"><strong>${team.name()}</strong></a>
                                            @if (team.requiresPhysical())
                                                <div class="b3c-quiet">Physical required</div>
                                            @else
                                                <div class="b3c-quiet">No physical required</div>
                                            @endif
                                        </td>
                                        <td>${AthleticsEligibilityController.teamTypeLabel(team.teamType())}</td>
                                        <td>${AthleticsEligibilityController.seasonLabel(team.seasonCode())}</td>
                                        <td>${AthleticsEligibilityController.levelLabel(team.levelCode())}</td>
                                        <td>${team.coachName() != null ? team.coachName() : "Unassigned"}</td>
                                        <td class="b3c-num">
                                            ${AthleticsEligibilityController.formatPercent(team.mhsaaCreditPctMin())} credits · ${AthleticsEligibilityController.formatGpa(team.minGpa())} GPA
                                        </td>
                                        <td class="b3c-num"><strong>${team.activeRosterCount()}</strong></td>
                                        <td>
                                            <span class="ath-chip ${team.active() ? "ath-chip--ok" : "ath-chip--neutral"}">
                                                ${team.active() ? "Active" : "Inactive"}
                                            </span>
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            <a class="app-button app-button--standard" href="/athletics/teams/${team.id()}">Roster</a>
                                            @if (access.canViewCoachSheet() || access.canManage())
                                                <a class="app-button app-button--standard" href="/athletics/coach-sheet?schoolId=${selectedSchoolId}&amp;teamId=${team.id()}">Coach Sheet</a>
                                            @endif
                                            @if (access.canManage())
                                                <form class="ath-inline-form" method="post" action="/athletics/teams">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                    <input type="hidden" name="schoolYearId" value="${selectedSchoolYearId}">
                                                    <input type="hidden" name="teamId" value="${team.id()}">
                                                    <input type="hidden" name="toggleActive" value="${!team.active()}">
                                                    <button type="submit" class="app-button app-button--standard">
                                                        ${team.active() ? "Deactivate" : "Activate"}
                                                    </button>
                                                </form>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (access.canManage())
                <section class="b3c-box" aria-labelledby="ath-create-team-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ath-create-team-title">Create team, club, or activity</h2>
                        <span class="b3c-box__meta">MHSAA defaults: 66.00% credit load &amp; 2.000 GPA</span>
                    </div>
                    <form class="ath-form-grid ath-form-grid--three" method="post" action="/athletics/teams">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                        <input type="hidden" name="schoolYearId" value="${selectedSchoolYearId}">
                        <div class="app-field">
                            <label class="app-field__label" for="ath-new-name">Team or activity name</label>
                            <input class="app-field__input" id="ath-new-name" type="text" name="name" required maxlength="120" placeholder="e.g. Varsity Boys Basketball">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-new-type">Activity type</label>
                            <select class="app-field__select" id="ath-new-type" name="teamType">
                                @for (var t : AthleticsEligibilityController.UI_TEAM_TYPES)
                                    <option value="${t[0]}">${t[1]}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-new-season">Season</label>
                            <select class="app-field__select" id="ath-new-season" name="seasonCode">
                                @for (var s : AthleticsEligibilityController.UI_SEASONS)
                                    <option value="${s[0]}">${s[1]}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-new-level">Level</label>
                            <select class="app-field__select" id="ath-new-level" name="levelCode">
                                @for (var l : AthleticsEligibilityController.UI_LEVELS)
                                    <option value="${l[0]}">${l[1]}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-new-coach">Head coach / advisor (optional)</label>
                            <select class="app-field__select" id="ath-new-coach" name="coachUserId">
                                <option value="">Unassigned</option>
                                @for (var st : coaches)
                                    <option value="${st.id()}">${st.displayName()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-new-fee-prog">Linked fee program (optional)</label>
                            <select class="app-field__select" id="ath-new-fee-prog" name="feeAthleticProgramId">
                                <option value="">None (school-wide athletic fee check)</option>
                                @for (var fp : feePrograms)
                                    <option value="${fp.id()}">${fp.label()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-new-credit-min">MHSAA min credit pass %</label>
                            <input class="app-field__input b3c-num" id="ath-new-credit-min" type="number" step="0.01" min="0" max="100" name="mhsaaCreditPctMin" value="66.00" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-new-gpa-min">Minimum term GPA</label>
                            <input class="app-field__input b3c-num" id="ath-new-gpa-min" type="number" step="0.001" min="0" max="5" name="minGpa" value="2.000" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-new-physical">
                                <input id="ath-new-physical" type="checkbox" name="requiresPhysical" value="true" checked>
                                Requires MHSAA sports physical &amp; consents
                            </label>
                        </div>
                        <div class="ath-form-actions">
                            <button type="submit" class="app-button app-button--main">Create team</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
