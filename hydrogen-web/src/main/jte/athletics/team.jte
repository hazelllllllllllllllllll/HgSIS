@import java.util.List
@import org.hydrogen.domain.athletics.AthleticsModels.ActivityTeamRow
@import org.hydrogen.domain.athletics.AthleticsModels.RosterMemberRow
@import org.hydrogen.domain.athletics.AthleticsModels.SchoolAccess
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.web.athletics.AthleticsEligibilityController
@import org.hydrogen.web.athletics.AthleticsEligibilityController.FeeProgramChoice
@import org.hydrogen.web.athletics.AthleticsEligibilityController.StaffChoice
@import org.hydrogen.web.athletics.AthleticsEligibilityController.StudentChoice
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param SchoolAccess access
@param ActivityTeamRow team
@param List<RosterMemberRow> roster
@param int rosterTotalCount
@param int activeCount
@param int clearedPhysicalCount
@param int feeClearedCount
@param int attentionCount
@param String rosterStatusFilter
@param List<StudentChoice> students
@param List<StaffChoice> coaches
@param List<FeeProgramChoice> feePrograms
@param String todayIso
@param String notice = null
@param String error = null
!{final String q = "?schoolId=" + selectedSchoolId + "&schoolYearId=" + team.schoolYearId();}
!{final String schoolQ = "?schoolId=" + selectedSchoolId;}
@template.layout.b3c_shell(
    pageTitle = "Team Roster & Eligibility",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Athletics",
    heading = team.name(),
    stepper = @`<span class="b3c-list-meta">${team.schoolYearName()} · ${AthleticsEligibilityController.teamTypeLabel(team.teamType())} · ${AthleticsEligibilityController.seasonLabel(team.seasonCode())} · ${AthleticsEligibilityController.levelLabel(team.levelCode())} · Min <b class="b3c-num">${AthleticsEligibilityController.formatPercent(team.mhsaaCreditPctMin())}</b> / <b class="b3c-num">${AthleticsEligibilityController.formatGpa(team.minGpa())}</b> GPA</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/athletics${q}">All Teams</a>
        @if (access.canViewCoachSheet() || access.canManage())
            <a class="app-button app-button--main" href="/athletics/coach-sheet?schoolId=${selectedSchoolId}&amp;teamId=${team.id()}">Coach Sheet</a>
            <a class="app-button app-button--standard" href="/athletics/coach-sheet?schoolId=${selectedSchoolId}&amp;teamId=${team.id()}&amp;format=csv">Export CSV</a>
        @endif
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

            <dl class="b3c-figures" aria-label="Team roster summary">
                <div class="ath-fig--accent">
                    <dt>Total on roster</dt>
                    <dd class="b3c-num">${rosterTotalCount}</dd>
                    <dd class="ath-fig__sub"><span class="b3c-num">${activeCount}</span> active participants</dd>
                </div>
                <div class="ath-fig--ok">
                    <dt>Physical &amp; consents cleared</dt>
                    <dd class="b3c-num">${clearedPhysicalCount}</dd>
                    <dd class="ath-fig__sub">${team.requiresPhysical() ? "Required for participation" : "Optional for this activity"}</dd>
                </div>
                <div class="ath-fig--indigo">
                    <dt>Fee cleared</dt>
                    <dd class="b3c-num">${feeClearedCount}</dd>
                    <dd class="ath-fig__sub">Stigma-free boolean status</dd>
                </div>
                <div class="ath-fig--warn">
                    <dt>Needs attention</dt>
                    <dd class="b3c-num">${attentionCount}</dd>
                    <dd class="ath-fig__sub">Clearance, fee, or audit flag</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/athletics/teams/${team.id()}">
                <div class="app-field ath-filter-field">
                    <label class="app-field__label" for="ath-roster-status-sel">Roster status</label>
                    <select class="app-field__select" id="ath-roster-status-sel" name="rosterStatus">
                        <option value="all" selected="${"all".equals(rosterStatusFilter)}">All statuses</option>
                        @for (var st : AthleticsEligibilityController.UI_ROSTER_STATUSES)
                            <option value="${st[0]}" selected="${st[0].equals(rosterStatusFilter)}">${st[1]}</option>
                        @endfor
                    </select>
                </div>
                <div class="ath-filter-actions">
                    <button type="submit" class="app-button app-button--standard">Filter roster</button>
                </div>
            </form>

            @if (access.canManage())
                <section class="b3c-box" aria-labelledby="ath-add-roster-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ath-add-roster-title">Add student to roster</h2>
                        <span class="b3c-box__meta">Coach: ${team.coachName() != null ? team.coachName() : "Unassigned"}</span>
                    </div>
                    <form class="ath-form-grid ath-form-grid--four" method="post" action="/athletics/teams/${team.id()}/roster">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="ath-add-stu">Student</label>
                            <select class="app-field__select" id="ath-add-stu" name="studentId" required>
                                <option value="">Select student</option>
                                @for (var s : students)
                                    <option value="${s.id()}">${s.displayName()} (${s.gradeLevel() != null ? "Gr " + s.gradeLevel() : "—"})</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-add-status">Initial status</label>
                            <select class="app-field__select" id="ath-add-status" name="rosterStatus">
                                @for (var st : AthleticsEligibilityController.UI_ROSTER_STATUSES)
                                    <option value="${st[0]}">${st[1]}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-add-joined">Joined date</label>
                            <input class="app-field__input b3c-num" id="ath-add-joined" type="date" name="joinedOn" value="${todayIso}">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-add-jersey">Jersey # (optional)</label>
                            <input class="app-field__input b3c-num" id="ath-add-jersey" type="text" name="jerseyNumber" maxlength="16" placeholder="e.g. 24">
                        </div>
                        <div class="app-field ath-form-grid__full">
                            <label class="app-field__label" for="ath-add-notes">Roster note (optional)</label>
                            <input class="app-field__input" id="ath-add-notes" type="text" name="notes" maxlength="500" placeholder="Position, instrument, or participation note">
                        </div>
                        <div class="ath-form-actions">
                            <button type="submit" class="app-button app-button--main">Add to roster</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="ath-roster-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ath-roster-table-title">Roster &amp; eligibility badges</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${roster.size()}</span> student(s) shown</span>
                </div>
                @if (roster.isEmpty())
                    <p class="b3c-box__empty">No students match the selected roster filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Team roster eligibility table">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Team roster members with clearance and eligibility badges</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Grade</th>
                                    <th scope="col">Jersey</th>
                                    <th scope="col">Roster Status</th>
                                    <th scope="col">Clearance</th>
                                    <th scope="col">Physical Expires</th>
                                    <th scope="col">Fee Cleared</th>
                                    <th scope="col">Latest Audit</th>
                                    @if (access.canManage())
                                        <th scope="col" class="b3c-table-wide__actions">Update Status</th>
                                    @endif
                                </tr>
                            </thead>
                            <tbody>
                                @for (var m : roster)
                                    <tr class="${AthleticsEligibilityController.eligibilityRowClass(m.latestEligibilityStatus())}">
                                        <td>
                                            <strong data-pii-blur="true">${m.studentName()}</strong>
                                            @if (m.studentSisId() != null && !m.studentSisId().isBlank())
                                                <div class="b3c-quiet b3c-num" data-pii-blur="true">${m.studentSisId()}</div>
                                            @endif
                                        </td>
                                        <td class="b3c-num">${m.gradeLevel() != null ? m.gradeLevel() : "—"}</td>
                                        <td class="b3c-num">${m.jerseyNumber() != null ? m.jerseyNumber() : "—"}</td>
                                        <td>
                                            <span class="ath-chip ${AthleticsEligibilityController.rosterStatusChipClass(m.rosterStatus())}">
                                                ${AthleticsEligibilityController.rosterStatusLabel(m.rosterStatus())}
                                            </span>
                                            <div class="b3c-quiet b3c-num">Joined ${AthleticsEligibilityController.formatDate(m.joinedOn())}</div>
                                        </td>
                                        <td>
                                            <span class="ath-chip ${AthleticsEligibilityController.clearanceChipClass(m.clearanceStatus())}">
                                                ${AthleticsEligibilityController.clearanceLabel(m.clearanceStatus())}
                                            </span>
                                        </td>
                                        <td class="b3c-num">${AthleticsEligibilityController.formatDate(m.physicalExpiresOn())}</td>
                                        <td>
                                            <span class="ath-chip ${m.feeCleared() ? "ath-chip--ok" : "ath-chip--warn"}">
                                                ${m.feeCleared() ? "Cleared" : "Pending"}
                                            </span>
                                        </td>
                                        <td>
                                            <span class="ath-chip ${AthleticsEligibilityController.eligibilityChipClass(m.latestEligibilityStatus())}">
                                                ${AthleticsEligibilityController.eligibilityLabel(m.latestEligibilityStatus())}
                                            </span>
                                        </td>
                                        @if (access.canManage())
                                            <td class="b3c-table-wide__actions">
                                                <form class="ath-inline-form" method="post" action="/athletics/teams/${team.id()}/roster/${m.id()}/status">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="jerseyNumber" value="${m.jerseyNumber() != null ? m.jerseyNumber() : ""}">
                                                    <input type="hidden" name="notes" value="${m.notes() != null ? m.notes() : ""}">
                                                    <label class="b3c-sr-only" for="ath-rs-${m.id()}">Roster status</label>
                                                    <select class="app-field__select ath-inline-select" id="ath-rs-${m.id()}" name="rosterStatus">
                                                        @for (var st : AthleticsEligibilityController.UI_ROSTER_STATUSES)
                                                            <option value="${st[0]}" selected="${st[0].equals(m.rosterStatus())}">${st[1]}</option>
                                                        @endfor
                                                    </select>
                                                    <button type="submit" class="app-button app-button--standard">Save</button>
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

            @if (access.canManage())
                <section class="b3c-box" aria-labelledby="ath-edit-team-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ath-edit-team-title">Team settings &amp; MHSAA thresholds</h2>
                        <span class="b3c-box__meta">${team.active() ? "Active" : "Inactive"}</span>
                    </div>
                    <form class="ath-form-grid ath-form-grid--three" method="post" action="/athletics/teams">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                        <input type="hidden" name="schoolYearId" value="${team.schoolYearId()}">
                        <input type="hidden" name="teamId" value="${team.id()}">
                        <input type="hidden" name="returnTo" value="team">
                        <input type="hidden" name="active" value="${team.active()}">
                        <div class="app-field">
                            <label class="app-field__label" for="ath-edit-name">Team name</label>
                            <input class="app-field__input" id="ath-edit-name" type="text" name="name" required maxlength="120" value="${team.name()}">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-edit-type">Activity type</label>
                            <select class="app-field__select" id="ath-edit-type" name="teamType">
                                @for (var t : AthleticsEligibilityController.UI_TEAM_TYPES)
                                    <option value="${t[0]}" selected="${t[0].equals(team.teamType())}">${t[1]}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-edit-season">Season</label>
                            <select class="app-field__select" id="ath-edit-season" name="seasonCode">
                                @for (var s : AthleticsEligibilityController.UI_SEASONS)
                                    <option value="${s[0]}" selected="${s[0].equals(team.seasonCode())}">${s[1]}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-edit-level">Level</label>
                            <select class="app-field__select" id="ath-edit-level" name="levelCode">
                                @for (var l : AthleticsEligibilityController.UI_LEVELS)
                                    <option value="${l[0]}" selected="${l[0].equals(team.levelCode())}">${l[1]}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-edit-coach">Head coach / advisor</label>
                            <select class="app-field__select" id="ath-edit-coach" name="coachUserId">
                                <option value="">Unassigned</option>
                                @for (var st : coaches)
                                    <option value="${st.id()}" selected="${team.coachUserId() != null && team.coachUserId().longValue() == st.id()}">${st.displayName()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-edit-fee-prog">Linked fee program</label>
                            <select class="app-field__select" id="ath-edit-fee-prog" name="feeAthleticProgramId">
                                <option value="">None (school-wide athletic fee check)</option>
                                @for (var fp : feePrograms)
                                    <option value="${fp.id()}" selected="${team.feeAthleticProgramId() != null && team.feeAthleticProgramId().longValue() == fp.id()}">${fp.label()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-edit-credit-min">MHSAA min credit pass %</label>
                            <input class="app-field__input b3c-num" id="ath-edit-credit-min" type="number" step="0.01" min="0" max="100" name="mhsaaCreditPctMin" value="${team.mhsaaCreditPctMin().toPlainString()}" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-edit-gpa-min">Minimum term GPA</label>
                            <input class="app-field__input b3c-num" id="ath-edit-gpa-min" type="number" step="0.001" min="0" max="5" name="minGpa" value="${team.minGpa().toPlainString()}" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ath-edit-physical">
                                <input id="ath-edit-physical" type="checkbox" name="requiresPhysical" value="true" checked="${team.requiresPhysical()}">
                                Requires MHSAA physical &amp; consents
                            </label>
                        </div>
                        <div class="ath-form-actions">
                            <button type="submit" class="app-button app-button--standard">Save team settings</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
