@import java.math.BigDecimal
@import java.time.LocalDate
@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.pbis.PbisModels
@import org.hydrogen.domain.pbis.PbisModels.CicoCheckinRow
@import org.hydrogen.domain.pbis.PbisModels.CicoMtssPlanSummary
@import org.hydrogen.domain.pbis.PbisModels.CicoPeriodScore
@import org.hydrogen.domain.pbis.PbisModels.CicoTenDayTrend
@import org.hydrogen.domain.pbis.PbisModels.RosterStudentTile
@import org.hydrogen.domain.pbis.PbisModels.SchoolAccess
@import org.hydrogen.web.pbis.PbisCicoController
@import org.hydrogen.web.pbis.PbisController
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param SchoolAccess access
@param String schoolYearName
@param LocalDate checkinDate
@param List<CicoMtssPlanSummary> activePlans
@param List<CicoCheckinRow> dailyCheckins
@param List<RosterStudentTile> schoolStudents
@param Long selectedStudentId = null
@param CicoCheckinRow currentCheckin = null
@param CicoMtssPlanSummary selectedMtssPlan = null
@param CicoTenDayTrend tenDayTrend = null
@param List<CicoPeriodScore> editablePeriods = java.util.List.of()
@param BigDecimal activeGoalPct = PbisModels.DEFAULT_CICO_GOAL_PCT
@param String notice = null
@param String error = null
!{final String q = "?schoolId=" + selectedSchoolId;}
!{final long metTodayCount = dailyCheckins.stream().filter(CicoCheckinRow::goalMet).count();}
!{final int initialEarned = editablePeriods.stream().mapToInt(CicoPeriodScore::pointsEarned).sum();}
!{final int initialPossible = editablePeriods.stream().mapToInt(CicoPeriodScore::pointsPossible).sum();}
!{final BigDecimal initialPct = PbisModels.computeCicoPct(initialEarned, initialPossible);}
!{final boolean initialMet = PbisModels.isCicoGoalMet(initialEarned, initialPossible, activeGoalPct);}
@template.layout.b3c_shell(
    pageTitle = "PBIS Daily CICO",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "PBIS",
    heading = "Daily Check-In / Check-Out (CICO)",
    stepper = @`<span class="b3c-list-meta">${schoolYearName} · <b class="b3c-num">${checkinDate.toString()}</b> · <b class="b3c-num">${activePlans.size()}</b> active MTSS CICO plans</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/pbis/tap${q}">1-Tap Award</a>`,
    pivots = @`
        @template.layout.pivot(label = "Overview", href = "/pbis" + q, current = false)
        @template.layout.pivot(label = "1-Tap Award", href = "/pbis/tap" + q, current = false)
        @template.layout.pivot(label = "School Store", href = "/pbis/store" + q, current = false)
        @template.layout.pivot(label = "Daily CICO", href = "/pbis/cico" + q, current = true)
        @if (access.canManage())
            @template.layout.pivot(label = "Equity Ratios", href = "/pbis/equity" + q, current = false)
            @template.layout.pivot(label = "Expectations", href = "/pbis/settings" + q, current = false)
        @endif
    `,
    extraCss = "/css/students.css,/css/pbis.css",
    main = @`
        <div class="pbis-page">
            @if (notice != null && !notice.isBlank())
                <div class="pbis-banner pbis-banner--ok" role="status">
                    <div class="pbis-banner__body"><p class="pbis-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="pbis-banner pbis-banner--danger" role="alert">
                    <div class="pbis-banner__body"><p class="pbis-banner__title">${error}</p></div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Daily CICO school summary">
                <div class="pbis-fig--accent">
                    <dt>Active CICO MTSS plans</dt>
                    <dd class="b3c-num">${activePlans.size()}</dd>
                    <dd class="pbis-fig__sub">${schoolName}</dd>
                </div>
                <div class="pbis-fig--indigo">
                    <dt>Sheets logged on date</dt>
                    <dd class="b3c-num">${dailyCheckins.size()}</dd>
                    <dd class="pbis-fig__sub">${checkinDate.toString()}</dd>
                </div>
                <div class="pbis-fig--ok">
                    <dt>Daily goal met</dt>
                    <dd class="b3c-num">${metTodayCount}</dd>
                    <dd class="pbis-fig__sub">Of <span class="b3c-num">${dailyCheckins.size()}</span> recorded</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/pbis/cico">
                @if (schools.size() > 1)
                    <div class="app-field pbis-filter-field">
                        <label class="app-field__label" for="pbis-cico-school">School</label>
                        <select class="app-field__select" id="pbis-cico-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @else
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                @endif

                <div class="app-field pbis-filter-field">
                    <label class="app-field__label" for="pbis-cico-date">Check-in date</label>
                    <input class="app-field__input b3c-num" id="pbis-cico-date" type="date"
                           name="date" value="${checkinDate.toString()}">
                </div>

                <div class="app-field pbis-filter-field">
                    <label class="app-field__label" for="pbis-cico-student">Student</label>
                    <select class="app-field__select" id="pbis-cico-student" name="studentId">
                        <option value="">Choose a student…</option>
                        @for (var st : schoolStudents)
                            <option value="${st.studentId()}"
                                    selected="${selectedStudentId != null && selectedStudentId.longValue() == st.studentId()}">
                                ${st.displayName()}${st.gradeLevel() != null && !st.gradeLevel().isBlank() ? " · Gr " + st.gradeLevel() : ""}
                            </option>
                        @endfor
                    </select>
                </div>

                <div class="pbis-filter-actions">
                    <button type="submit" class="app-button app-button--main">Load point sheet</button>
                </div>
            </form>

            @if (selectedStudentId != null && tenDayTrend != null)
                <div class="pbis-columns">
                    <section class="b3c-box" aria-labelledby="pbis-cico-sheet-title" data-pbis-cico-sheet="true">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="pbis-cico-sheet-title">
                                Point sheet · <span data-pii-blur="true">${tenDayTrend.studentName()}</span>
                            </h2>
                            <span class="b3c-box__meta">
                                @if (tenDayTrend.studentSisId() != null && !tenDayTrend.studentSisId().isBlank())
                                    <span class="b3c-num" data-pii-blur="true">${tenDayTrend.studentSisId()}</span> ·
                                @endif
                                <span class="b3c-num">${checkinDate.toString()}</span>
                            </span>
                        </div>

                        @if (selectedMtssPlan != null)
                            <div class="pbis-cico-live-summary">
                                <span class="b3c-chip b3c-chip--ok">Linked MTSS CICO Plan #${selectedMtssPlan.planId()}</span>
                                @if (selectedMtssPlan.tier() != null && !selectedMtssPlan.tier().isBlank())
                                    <span class="b3c-chip">${selectedMtssPlan.tier()}</span>
                                @endif
                                @if (selectedMtssPlan.goalStatement() != null && !selectedMtssPlan.goalStatement().isBlank())
                                    <span class="b3c-quiet">${selectedMtssPlan.goalStatement()}</span>
                                @endif
                            </div>
                        @endif

                        <form method="post" action="/pbis/cico/${selectedStudentId}/checkin" class="pbis-form-grid">
                            @template.layout.csrf()
                            <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                            <input type="hidden" name="checkinDate" value="${checkinDate.toString()}">
                            @if (selectedMtssPlan != null)
                                <input type="hidden" name="mtssPlanId" value="${selectedMtssPlan.planId()}">
                            @endif

                            <div class="pbis-form-grid__full pbis-cico-live-summary" aria-label="Live CICO point totals">
                                <span>AM Check-In: <strong class="b3c-num">${currentCheckin != null ? PbisCicoController.formatClock(currentCheckin.morningCheckedInAt()) : "Not recorded"}</strong></span>
                                <span>·</span>
                                <span>PM Check-Out: <strong class="b3c-num">${currentCheckin != null ? PbisCicoController.formatClock(currentCheckin.afternoonCheckedOutAt()) : "Not recorded"}</strong></span>
                                <span>·</span>
                                <span>Score: <strong class="b3c-num"><span data-pbis-cico-earned="true">${initialEarned}</span> / <span data-pbis-cico-possible="true">${initialPossible}</span></strong> (<strong class="b3c-num" data-pbis-cico-pct="true">${initialPct.toPlainString()}%</strong>)</span>
                                <span class="b3c-chip ${initialMet ? "b3c-chip--ok" : "b3c-chip--warn"}" data-pbis-cico-status="true">
                                    ${initialPossible == 0 ? "Not scored" : (initialMet ? "Goal met" : "Below goal")}
                                </span>
                                <span class="b3c-sr-only" aria-live="polite" data-pbis-cico-live="true"></span>
                            </div>

                            <div class="app-field">
                                <label class="app-field__label" for="pbis-cico-goal">Daily goal (%)</label>
                                <input class="app-field__input b3c-num" id="pbis-cico-goal" type="number"
                                       name="dailyGoalPct" min="0" max="100" step="0.5"
                                       value="${activeGoalPct.toPlainString()}" data-pbis-cico-goal="true">
                            </div>

                            <div class="app-field">
                                <label class="app-field__label" for="pbis-cico-guardian">Guardian signature date (optional)</label>
                                <input class="app-field__input b3c-num" id="pbis-cico-guardian" type="date"
                                       name="guardianSignedOn"
                                       value="${currentCheckin != null && currentCheckin.guardianSignedOn() != null ? currentCheckin.guardianSignedOn().toString() : ""}">
                            </div>

                            <div class="pbis-form-grid__full">
                                <div class="pbis-sticky-bar__actions">
                                    <span class="app-field__label">Period scores (0 = Needs support · 1 = Partial · 2 = Met expectation)</span>
                                    <button type="button" class="app-button app-button--standard" data-pbis-cico-all-two="true">Set all to 2</button>
                                </div>
                                <div class="pbis-cico-periods">
                                    @for (int idx = 0; idx < editablePeriods.size(); idx++)
                                        !{final CicoPeriodScore p = editablePeriods.get(idx);}
                                        !{final int maxPts = p.pointsPossible() > 0 ? p.pointsPossible() : 2;}
                                        <div class="pbis-cico-period" data-pbis-cico-period="true" data-possible="${maxPts}">
                                            <input type="hidden" name="periodLabel[${idx}]" value="${p.periodLabel()}">
                                            <input type="hidden" name="periodPossible[${idx}]" value="${maxPts}">
                                            <span class="pbis-cico-period__label">${p.periodLabel()}</span>
                                            <div class="pbis-score-chips" role="radiogroup" aria-label="${p.periodLabel()} score">
                                                <label class="pbis-score-chip" data-score="0">
                                                    <input type="radio" name="periodEarned[${idx}]" value="0"
                                                           data-pbis-cico-score="true" checked="${p.pointsEarned() == 0}">
                                                    <span class="pbis-score-chip__face">0</span>
                                                </label>
                                                <label class="pbis-score-chip" data-score="1">
                                                    <input type="radio" name="periodEarned[${idx}]" value="1"
                                                           data-pbis-cico-score="true" checked="${p.pointsEarned() == 1}">
                                                    <span class="pbis-score-chip__face">1</span>
                                                </label>
                                                <label class="pbis-score-chip" data-score="2">
                                                    <input type="radio" name="periodEarned[${idx}]" value="2"
                                                           data-pbis-cico-score="true" checked="${p.pointsEarned() >= 2}">
                                                    <span class="pbis-score-chip__face">2</span>
                                                </label>
                                            </div>
                                        </div>
                                    @endfor
                                </div>
                            </div>

                            <div class="app-field pbis-form-grid__full">
                                <label class="app-field__label" for="pbis-cico-notes">Daily check-in / check-out notes (optional)</label>
                                <input class="app-field__input" id="pbis-cico-notes" type="text" name="notes"
                                       maxlength="500"
                                       value="${currentCheckin != null && currentCheckin.notes() != null ? currentCheckin.notes() : ""}"
                                       placeholder="Morning readiness, coaching feedback, or parent reflection">
                            </div>

                            <div class="pbis-form-actions">
                                <button type="submit" name="action" value="morning" class="app-button app-button--standard">Record AM Check-In</button>
                                <button type="submit" name="action" value="save" class="app-button app-button--main">Save Point Sheet</button>
                                <button type="submit" name="action" value="afternoon" class="app-button app-button--standard">Record PM Check-Out</button>
                            </div>
                        </form>
                    </section>

                    <section class="b3c-box b3c-box--flush" aria-labelledby="pbis-trend-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="pbis-trend-title">10-day CICO trend</h2>
                            <span class="b3c-box__meta">
                                Avg <strong class="b3c-num">${tenDayTrend.averagePct().toPlainString()}%</strong> ·
                                Goal met <strong class="b3c-num">${tenDayTrend.daysGoalMet()}/${tenDayTrend.daysRecorded()}</strong>
                                (<span class="b3c-num">${tenDayTrend.goalMetRatePct().toPlainString()}%</span>)
                            </span>
                        </div>

                        @if (tenDayTrend.days().isEmpty())
                            <p class="b3c-box__empty">No CICO check-ins recorded yet on or before ${checkinDate.toString()} for this student.</p>
                        @else
                            <div class="pbis-trend-strip" aria-label="Last 10 CICO days">
                                @for (var day : tenDayTrend.days())
                                    !{final int dayBucket = PbisController.pctBucket(day.achievedPct());}
                                    <article class="pbis-trend-day ${day.goalMet() ? "pbis-trend-day--met" : "pbis-trend-day--missed"}">
                                        <span class="pbis-trend-day__date">${PbisCicoController.formatShortDate(day.checkinDate())}</span>
                                        <span class="pbis-trend-day__pct">${day.achievedPct().toPlainString()}%</span>
                                        <div class="pbis-meter ${day.goalMet() ? "pbis-meter--ok" : "pbis-meter--warn"}"
                                             role="progressbar"
                                             aria-label="${day.checkinDate().toString()} score"
                                             aria-valuemin="0" aria-valuemax="100"
                                             aria-valuenow="${dayBucket}">
                                            <div class="pbis-meter__fill pbis-pct--${dayBucket}"></div>
                                        </div>
                                        <span class="pbis-trend-day__pts">${day.pointsEarned()}/${day.pointsPossible()} pts · ${day.goalMet() ? "Met" : "Miss"}</span>
                                    </article>
                                @endfor
                            </div>
                        @endif
                    </section>
                </div>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="pbis-cico-roster-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pbis-cico-roster-title">School CICO log for ${checkinDate.toString()}</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${dailyCheckins.size()}</span> recorded</span>
                </div>
                @if (dailyCheckins.isEmpty())
                    <p class="b3c-box__empty">No CICO point sheets have been recorded for ${checkinDate.toString()} yet.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Daily CICO check-ins">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Daily CICO check-ins for ${checkinDate.toString()}</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">AM Check-In</th>
                                    <th scope="col">PM Check-Out</th>
                                    <th scope="col">Points</th>
                                    <th scope="col">Achieved</th>
                                    <th scope="col">Goal</th>
                                    <th scope="col" class="b3c-table-wide__actions">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : dailyCheckins)
                                    <tr>
                                        <td>
                                            <a href="/students/${row.studentId()}/record" data-pii-blur="true"><strong>${row.studentName()}</strong></a>
                                            @if (row.studentSisId() != null && !row.studentSisId().isBlank())
                                                <span class="b3c-quiet b3c-num" data-pii-blur="true"> · ${row.studentSisId()}</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num">${PbisCicoController.formatClock(row.morningCheckedInAt())}</td>
                                        <td class="b3c-num">${PbisCicoController.formatClock(row.afternoonCheckedOutAt())}</td>
                                        <td class="b3c-num">${row.pointsEarned()} / ${row.pointsPossible()}</td>
                                        <td class="b3c-num"><strong>${row.achievedPct().toPlainString()}%</strong></td>
                                        <td>
                                            <span class="b3c-chip ${row.goalMet() ? "b3c-chip--ok" : "b3c-chip--warn"}">
                                                ${row.goalMet() ? "Goal met" : "Below " + row.dailyGoalPct().toPlainString() + "%"}
                                            </span>
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            <a class="app-button app-button--standard"
                                               href="/pbis/cico?schoolId=${selectedSchoolId}&amp;date=${checkinDate.toString()}&amp;studentId=${row.studentId()}">
                                                Open sheet
                                            </a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        </div>
        <script src="/js/pbis-tap.js" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
