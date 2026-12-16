@import java.math.BigDecimal
@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.fees.FeeAccessService.DeskAccess
@import org.hydrogen.domain.fees.FeeModels
@import org.hydrogen.domain.fees.FeeModels.*
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess desk
@param List<SchoolOption> schools
@param Long selectedSchoolId
@param String activePivot
@param String notice
@param String error
@param List<StudentAccountSummary> accounts
@param BigDecimal totalOpen
@param long withBalanceCount
@param String query
@param boolean openOnly
@template.layout.b3c_shell(
    pageTitle = "Student accounts",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "Student accounts",
    stepper = @`<span class="b3c-list-meta"><b>${schoolName}</b></span>`,
    pivots = @`@template.fees.pivots(desk = desk, activePivot = activePivot)`,
    extraCss = "/css/fees.css",
    main = @`
        <div class="fee-page">
            <nav class="fee-subnav" aria-label="Account sections">
                <a class="app-button app-button--main" href="/fees/accounts" aria-current="page">Student accounts</a>
                @if (desk.canSendReminders())
                    <a class="app-button app-button--standard" href="/fees/accounts/reminders">Balance reminders</a>
                @endif
            </nav>

            @if (notice != null && !notice.isBlank())
                <div class="fee-banner fee-banner--ok" role="status"><p class="fee-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="fee-banner fee-banner--danger" role="alert"><p class="fee-banner__title">${error}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="Account totals">
                <div>
                    <dt>Students listed</dt>
                    <dd class="b3c-num">${accounts.size()}</dd>
                </div>
                <div class="${withBalanceCount > 0 ? "fee-fig--warn" : "fee-fig--ok"}">
                    <dt>With open balance</dt>
                    <dd class="b3c-num">${withBalanceCount}</dd>
                </div>
                <div>
                    <dt>Total open balance</dt>
                    <dd class="b3c-num">${FeeModels.formatUsd(totalOpen)}</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/fees/accounts">
                <div class="app-field">
                    <label class="app-field__label" for="acct-school">School</label>
                    <select class="app-field__select" id="acct-school" name="schoolId">
                        <option value="">All schools</option>
                        @for (var sc : schools)
                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="acct-q">Search name or ID</label>
                    <input class="app-field__input" id="acct-q" name="q" type="search" value="${query}" data-pii-blur="true">
                </div>
                <label class="app-check">
                    <input class="app-check__input" type="checkbox" name="openOnly" value="true" checked="${openOnly}">
                    <span>Open balances only</span>
                </label>
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            <section class="b3c-box b3c-box--flush">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title">Student fee accounts</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${accounts.size()}</span> accounts</span>
                </div>
                @if (accounts.isEmpty())
                    <p class="b3c-box__empty">No student accounts match these filters.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Student accounts table">
                        <table class="b3c-table-wide fee-stack">
                            <caption class="b3c-sr-only">Student fee accounts</caption>
                            <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">Grade</th>
                                <th scope="col">School</th>
                                <th scope="col" class="b3c-table-wide__num">Balance</th>
                                <th scope="col" class="b3c-table-wide__num">Charged</th>
                                <th scope="col" class="b3c-table-wide__num">Paid</th>
                                <th scope="col" class="b3c-table-wide__num">Adjustments</th>
                                <th scope="col">Actions</th>
                            </tr>
                            </thead>
                            <tbody>
                            @for (var a : accounts)
                                <tr>
                                    <td data-label="Student">
                                        <a href="/students/${a.studentId()}/fees" data-pii-blur="true">${a.displayName()}</a>
                                        <span class="b3c-quiet"> · <span class="b3c-num" data-pii-blur="true">${a.sisId()}</span></span>
                                    </td>
                                    <td data-label="Grade" class="b3c-num">${a.gradeLevel() != null ? a.gradeLevel() : "—"}</td>
                                    <td data-label="School">${a.schoolName()}</td>
                                    <td data-label="Balance" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(a.currentBalance())}</td>
                                    <td data-label="Charged" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(a.chargedThisYear())}</td>
                                    <td data-label="Paid" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(a.paidThisYear())}</td>
                                    <td data-label="Adjustments" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(a.adjustmentsThisYear())}</td>
                                    <td data-label="Actions" class="b3c-table-wide__actions">
                                        <a class="app-button app-button--text" href="/students/${a.studentId()}/fees">Account</a>
                                        @if (desk.canCollectDesk())
                                            <a class="app-button app-button--text" href="/fees/desk?student=${a.studentId()}">Desk</a>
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
