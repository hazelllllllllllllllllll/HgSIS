@import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess
@import org.hydrogen.domain.cafeteria.CafeteriaModels.CarryoverDashboard
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess deskAccess
@param CarryoverDashboard dashboard
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "30-day carryover",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Cafeteria",
    heading = "Meal eligibility",
    stepper = @`<span class="b3c-list-meta">School year <b class="b3c-num">${dashboard.schoolYearName()}</b> · Nutrition Desk</span>`,
    headerActions = @`
        @if (deskAccess.canManageEligibility())
            <form class="caf-inline-form" method="post" action="/cafeteria/eligibility/carryover/expire">
                @template.layout.csrf()
                <button type="submit" class="app-button app-button--standard">Expire elapsed carryovers</button>
            </form>
        @endif
    `,
    pivots = @`
        @template.cafeteria.subnav(
            current = "eligibility",
            section = "pivots",
            posEnabled = deskAccess.posEnabled(),
            canOperatePos = deskAccess.canOperatePos(),
            canAccounts = deskAccess.canViewAccounts(),
            canVoidAdjust = deskAccess.canVoidAdjust(),
            canMenus = deskAccess.canManageMenus(),
            canViewTier3 = deskAccess.canViewEligibilityConfidential(),
            canManageTier3 = deskAccess.canManageEligibility(),
            canCep = deskAccess.canCepAudit(),
            canClaims = deskAccess.canClaimsAndGl(),
            canSettings = deskAccess.canManageSettings())
    `,
    extraCss = "/css/cafeteria.css",
    main = @`
        <div class="caf-page">
            @template.cafeteria.subnav(current = "carryover", canViewTier3 = deskAccess.canViewEligibilityConfidential(), canManageTier3 = deskAccess.canManageEligibility(), canCep = deskAccess.canCepAudit())

            <div class="caf-banner caf-banner--teal" role="note">
                <div>
                    <p class="caf-banner__title">Confidential meal eligibility</p>
                    <p class="caf-banner__text">USDA 7 CFR 245.6 · 30-operating-day prior-year carryover monitor</p>
                </div>
            </div>

            @if (notice != null && !notice.isBlank())
                <div class="caf-banner caf-banner--ok" role="status"><p class="caf-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="caf-banner caf-banner--danger" role="alert"><p class="caf-banner__title">${error}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="Carryover counts">
                <div>
                    <dt>On carryover</dt>
                    <dd class="b3c-num">${dashboard.onCarryoverCount()}</dd>
                </div>
                <div class="${dashboard.expiringWithin5DaysCount() > 0 ? "caf-fig--danger" : ""}">
                    <dt>Ends ≤ 5 days</dt>
                    <dd class="b3c-num">${dashboard.expiringWithin5DaysCount()}</dd>
                </div>
                <div class="caf-fig--ok">
                    <dt>Renewed this year</dt>
                    <dd class="b3c-num">${dashboard.renewedThisYearCount()}</dd>
                </div>
            </dl>

            <section class="b3c-box b3c-box--flush" aria-labelledby="carry-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="carry-table-title">Students on prior-year carryover</h2>
                </div>
                @if (dashboard.rows().isEmpty())
                    <p class="b3c-box__empty">No students are currently on prior-year carryover.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Carryover roster">
                        <table class="b3c-table-wide caf-stack">
                            <caption class="b3c-sr-only">Prior-year carryover roster</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">School</th>
                                    <th scope="col" class="b3c-table-wide__num">Operating day</th>
                                    <th scope="col">Ends on</th>
                                    <th scope="col" class="b3c-table-wide__actions">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : dashboard.rows())
                                    <tr>
                                        <td data-label="Student">
                                            <span data-pii-blur="true">${row.displayName()}</span>
                                            @if (row.currentOperatingDay() >= 25)
                                                <span class="b3c-chip b3c-chip--warn">Day 25+</span>
                                            @endif
                                        </td>
                                        <td data-label="School">${row.schoolName()}</td>
                                        <td data-label="Operating day" class="b3c-table-wide__num b3c-num">${row.currentOperatingDay()} / ${row.operatingDaysLimit()}</td>
                                        <td data-label="Ends on" class="b3c-num">${row.expiresOn().toString()}</td>
                                        <td data-label="Action" class="b3c-table-wide__actions">
                                            <a class="app-button app-button--text" href="/students/${row.studentId()}/cafeteria">Open</a>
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
