@import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess
@import org.hydrogen.domain.cafeteria.CafeteriaModels.EligibilityDeskDashboard
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess deskAccess
@param EligibilityDeskDashboard dashboard
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Meal eligibility",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Cafeteria",
    heading = "Meal eligibility",
    stepper = @`<span class="b3c-list-meta">School year <b class="b3c-num">${dashboard.schoolYearName()}</b> · Nutrition Desk</span>`,
    headerActions = @`
        @if (deskAccess.canManageEligibility())
            <a class="app-button app-button--main" href="/cafeteria/eligibility/applications/new">@template.layout.icon(name = "add")Enter paper application</a>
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
            @template.cafeteria.subnav(current = "desk", canViewTier3 = deskAccess.canViewEligibilityConfidential(), canManageTier3 = deskAccess.canManageEligibility(), canCep = deskAccess.canCepAudit())

            <div class="caf-banner caf-banner--teal" role="note">
                <div>
                    <p class="caf-banner__title">Confidential meal eligibility</p>
                    <p class="caf-banner__text">USDA 7 CFR 245.6 · every record you open is logged</p>
                </div>
            </div>

            @if (notice != null && !notice.isBlank())
                <div class="caf-banner caf-banner--ok" role="status"><p class="caf-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="caf-banner caf-banner--danger" role="alert"><p class="caf-banner__title">${error}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="Eligibility work queue">
                <div class="${dashboard.nearMatchesToConfirm() > 0 ? "caf-fig--warn" : ""}">
                    <dt>Near-matches to confirm</dt>
                    <dd class="b3c-num">${dashboard.nearMatchesToConfirm()}</dd>
                </div>
                <div>
                    <dt>Applications to review</dt>
                    <dd class="b3c-num">${dashboard.applicationsToReview()}</dd>
                </div>
                <div class="${dashboard.carryoverExpiringSoon() > 0 ? "caf-fig--danger" : ""}">
                    <dt>Carryover ends ≤ 5 days</dt>
                    <dd class="b3c-num">${dashboard.carryoverExpiringSoon()}</dd>
                </div>
                @if (dashboard.verificationSeasonActive() || dashboard.verificationCasesOpen() > 0)
                    <div>
                        <dt>Verification cases open</dt>
                        <dd class="b3c-num">${dashboard.verificationCasesOpen()}</dd>
                    </div>
                @endif
                <div class="${dashboard.directCertCheckpointComplete() ? "caf-fig--ok" : ""}">
                    <dt>Direct cert checkpoint</dt>
                    <dd>${dashboard.directCertCheckpointLabel()}</dd>
                </div>
            </dl>

            <section class="b3c-box b3c-box--flush" aria-labelledby="next-up-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="next-up-title">Next up</h2>
                    <span class="b3c-box__meta">${dashboard.deploymentMode().equals("eligibility_only") ? "Eligibility-only mode" : "Full POS mode"}</span>
                </div>
                @if (dashboard.nextUpItems().isEmpty())
                    <p class="b3c-box__empty">No meal eligibility tasks awaiting review.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Next up tasks">
                        <table class="b3c-table-wide caf-stack">
                            <caption class="b3c-sr-only">Meal eligibility tasks awaiting review</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Type</th>
                                    <th scope="col">Household or student</th>
                                    <th scope="col" class="b3c-table-wide__num">Age (days)</th>
                                    <th scope="col" class="b3c-table-wide__actions">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var item : dashboard.nextUpItems())
                                    <tr>
                                        <td data-label="Type">${item.kind()}</td>
                                        <td data-label="Household or student" data-pii-blur="true">${item.label()}</td>
                                        <td data-label="Age (days)" class="b3c-table-wide__num b3c-num">${item.ageDays()}</td>
                                        <td data-label="Action" class="b3c-table-wide__actions">
                                            <a class="app-button app-button--text" href="${item.actionHref()}">${item.actionLabel()}</a>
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
