@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.lottery.LotteryModels.LotteryCycleSummary
@import org.hydrogen.web.lottery.LotteryAdminController
@import org.hydrogen.web.lottery.LotteryAdminController.DashboardKpis
@import org.hydrogen.web.lottery.LotteryAdminController.SchoolYearOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<LotteryCycleSummary> cycles
@param DashboardKpis kpis
@param List<SchoolOption> schools
@param List<SchoolOption> manageSchools
@param List<SchoolYearOption> schoolYears
@param List<String> grades
@param Long selectedSchoolId
@param String selectedStatus
@param boolean canManage
@param String defaultOpensDate
@param String defaultClosesDate
@param String notice
@param String error
!{var cspNonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();}
@template.layout.b3c_shell(
    pageTitle = "Admissions Lottery",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Admissions Lottery",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${cycles.size()}</b> cycles</span>`,
    heading = "Admissions Lottery",
    headerActions = @`
        <a class="app-button app-button--standard" href="/lottery/status">@template.layout.icon(name = "search")Public Status Lookup</a>
        <a class="app-button app-button--standard" href="/pre-enrollment">@template.layout.icon(name = "how_to_reg")Pre-Enrollment Queue</a>
    `,
    pivots = @`
        @template.layout.pivot(label = "All cycles", href = "/admissions/lottery", current = selectedStatus == null || selectedStatus.isEmpty())
        @template.layout.pivot(label = "Draft", href = "/admissions/lottery?status=draft", current = "draft".equals(selectedStatus))
        @template.layout.pivot(label = "Open", href = "/admissions/lottery?status=open", current = "open".equals(selectedStatus))
        @template.layout.pivot(label = "Seed Committed", href = "/admissions/lottery?status=committed", current = "committed".equals(selectedStatus))
        @template.layout.pivot(label = "Drawn", href = "/admissions/lottery?status=drawn", current = "drawn".equals(selectedStatus))
        @template.layout.pivot(label = "Closed", href = "/admissions/lottery?status=closed", current = "closed".equals(selectedStatus))
    `,
    extraCss = "/css/lottery.css",
    main = @`
        <div class="lot-live-region" data-lottery-live aria-live="polite" aria-atomic="true"></div>

        @if(notice != null && !notice.isBlank())
            <div class="lot-banner lot-banner--ok" role="status">
                @template.layout.icon(name = "check_circle")
                <div class="lot-banner__body"><p class="lot-banner__text">${notice}</p></div>
            </div>
        @endif
        @if(error != null && !error.isBlank())
            <div class="lot-banner lot-banner--danger" role="alert">
                @template.layout.icon(name = "error")
                <div class="lot-banner__body"><p class="lot-banner__text">${error}</p></div>
            </div>
        @endif

        <div class="lot-kpi-row" aria-label="Admissions lottery summary metrics">
            <div class="lot-kpi">
                <div class="lot-kpi__label">Lottery Cycles</div>
                <div class="lot-kpi__value b3c-num">${kpis.totalCycles()}</div>
                <div class="lot-kpi__sub">${kpis.activeCycles()} active intake · ${kpis.drawnCycles()} drawn</div>
            </div>
            <div class="lot-kpi lot-kpi--indigo">
                <div class="lot-kpi__label">Applications</div>
                <div class="lot-kpi__value b3c-num">${kpis.totalApplications()}</div>
                <div class="lot-kpi__sub">Across filtered cycles</div>
            </div>
            <div class="lot-kpi lot-kpi--ok">
                <div class="lot-kpi__label">Seats Offered / Accepted</div>
                <div class="lot-kpi__value b3c-num">${kpis.seatsFilled()}</div>
                <div class="lot-kpi__sub">Offered, accepted &amp; enrolled</div>
            </div>
            <div class="lot-kpi lot-kpi--warn">
                <div class="lot-kpi__label">Waitlisted</div>
                <div class="lot-kpi__value b3c-num">${kpis.totalWaitlisted()}</div>
                <div class="lot-kpi__sub">Ranked for automatic promotion</div>
            </div>
        </div>

        @if(schools.size() > 1)
            <form class="b3c-filter" method="get" action="/admissions/lottery" role="search" aria-label="Filter lottery cycles">
                <input type="hidden" name="status" value="${selectedStatus}">
                <div class="lot-field">
                    <label for="lot-filter-school">School</label>
                    <select id="lot-filter-school" name="schoolId">
                        <option value="">All accessible schools</option>
                        @for(var s : schools)
                            <option value="${s.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == s.id()}">${s.name()}</option>
                        @endfor
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Filter</button>
            </form>
        @endif

        <section class="b3c-box b3c-box--flush lot-section-gap" aria-labelledby="lot-cycles-heading">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="lot-cycles-heading">School-of-Choice &amp; Charter Lottery Cycles</h2>
                <span class="b3c-box__meta">${schoolName}</span>
            </div>
            @if(cycles.isEmpty())
                <div class="b3c-box__body">
                    <p class="b3c-note">No lottery cycles match the selected filter.</p>
                </div>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Admissions lottery cycles and seat capacity status</caption>
                        <thead>
                            <tr>
                                <th scope="col">Cycle Code</th>
                                <th scope="col">Title</th>
                                <th scope="col">School</th>
                                <th scope="col">Year</th>
                                <th scope="col">Grade</th>
                                <th scope="col">Seats</th>
                                <th scope="col">Applicants</th>
                                <th scope="col">Waitlist</th>
                                <th scope="col">Status</th>
                                <th scope="col">Audit</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for(var c : cycles)
                                <tr>
                                    <td class="b3c-num"><a href="/admissions/lottery/cycles/${c.id()}">${c.cycleCode()}</a></td>
                                    <td><a href="/admissions/lottery/cycles/${c.id()}">${c.title()}</a></td>
                                    <td>${c.schoolName()}</td>
                                    <td class="b3c-num">${c.schoolYearName()}</td>
                                    <td class="b3c-num">${c.gradeLevel()}</td>
                                    <td class="b3c-num">${c.seatsFilled()} / ${c.seatCapacity()}</td>
                                    <td class="b3c-num">${c.totalApplications()}</td>
                                    <td class="b3c-num">${c.waitlistedCount()}</td>
                                    <td><span class="lot-badge lot-badge--${c.status()}">${LotteryAdminController.cycleStatusLabel(c.status())}</span></td>
                                    <td>
                                        <a class="app-button app-button--text" href="/admissions/lottery/cycles/${c.id()}/audit">Audit Chain</a>
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        @if(canManage)
            <section class="b3c-box" aria-labelledby="lot-create-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="lot-create-heading">Create New Lottery Cycle</h2>
                    <span class="b3c-box__meta">Starts in draft until opened for intake</span>
                </div>
                <div class="b3c-box__body">
                    <form method="post" action="/admissions/lottery/cycles" class="lot-form-grid lot-form-grid--3">
                        @template.layout.csrf()
                        <div class="lot-field">
                            <label for="lot-school">School</label>
                            <select id="lot-school" name="schoolId" required>
                                @for(var s : manageSchools)
                                    <option value="${s.id()}">${s.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="lot-field">
                            <label for="lot-year">School Year</label>
                            <select id="lot-year" name="schoolYearId" required>
                                @for(var sy : schoolYears)
                                    <option value="${sy.id()}" selected="${sy.current()}">${sy.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="lot-field">
                            <label for="lot-grade">Grade Level</label>
                            <select id="lot-grade" name="gradeLevel" required>
                                @for(var g : grades)
                                    <option value="${g}">${g}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="lot-field">
                            <label for="lot-code">Cycle Code</label>
                            <input id="lot-code" name="cycleCode" type="text" required maxlength="40" placeholder="e.g., FALL26-KG-01" data-lottery-code-input>
                        </div>
                        <div class="lot-field">
                            <label for="lot-title">Cycle Title</label>
                            <input id="lot-title" name="title" type="text" required maxlength="160" placeholder="Fall 2026 Kindergarten Charter Lottery">
                        </div>
                        <div class="lot-field">
                            <label for="lot-capacity">Seat Capacity</label>
                            <input id="lot-capacity" name="seatCapacity" type="number" min="0" max="10000" value="25" required>
                        </div>
                        <div class="lot-field">
                            <label for="lot-opens">Application Period Opens (UTC)</label>
                            <input id="lot-opens" name="opensAt" type="date" value="${defaultOpensDate}" required>
                        </div>
                        <div class="lot-field">
                            <label for="lot-closes">Application Period Closes (UTC)</label>
                            <input id="lot-closes" name="closesAt" type="date" value="${defaultClosesDate}" required>
                        </div>
                        <div class="lot-field">
                            <label for="lot-expiry">Offer Response Deadline (Hours)</label>
                            <input id="lot-expiry" name="offerExpiryHours" type="number" min="1" max="720" value="72" required>
                        </div>
                        <div class="lot-field lot-field--full">
                            <div class="lot-actions-row">
                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Create Lottery Cycle</button>
                            </div>
                        </div>
                    </form>
                </div>
            </section>
        @endif

        <script src="/js/lottery.js" defer nonce="${cspNonce}"></script>
    `
)
