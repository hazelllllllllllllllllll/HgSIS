@import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess
@import org.hydrogen.domain.cafeteria.CafeteriaModels.VerificationDashboard
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess deskAccess
@param VerificationDashboard dashboard
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Federal verification",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Cafeteria",
    heading = "Meal eligibility",
    stepper = @`<span class="b3c-list-meta">School year <b class="b3c-num">${dashboard.schoolYearName()}</b> · Nutrition Desk</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/cafeteria/eligibility/verification/fns742.csv">FNS-742 summary</a>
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
            @template.cafeteria.subnav(current = "verification", canViewTier3 = deskAccess.canViewEligibilityConfidential(), canManageTier3 = deskAccess.canManageEligibility(), canCep = deskAccess.canCepAudit())

            <div class="caf-banner caf-banner--teal" role="note">
                <div>
                    <p class="caf-banner__title">Confidential meal eligibility</p>
                    <p class="caf-banner__text">USDA 7 CFR 245.6a · annual 3% Federal Verification workbench (Oct 1 – Nov 15)</p>
                </div>
            </div>

            <div class="caf-banner ${dashboard.urgentBanner() ? "caf-banner--warn" : ""}" role="note">
                <div>
                    <p class="caf-banner__title">Verification review period ends <span class="b3c-num">${dashboard.deadlineDate().toString()}</span> · <span class="b3c-num">${dashboard.cases().size()}</span> cases in pool</p>
                </div>
            </div>

            @if (notice != null && !notice.isBlank())
                <div class="caf-banner caf-banner--ok" role="status"><p class="caf-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="caf-banner caf-banner--danger" role="alert"><p class="caf-banner__title">${error}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="Verification status">
                <div>
                    <dt>Sample size</dt>
                    <dd class="b3c-num">${dashboard.sampleSize()}</dd>
                </div>
                <div>
                    <dt>Responses in</dt>
                    <dd class="b3c-num">${dashboard.responsesInCount()}</dd>
                </div>
                <div class="${dashboard.noResponseCount() > 0 ? "caf-fig--warn" : ""}">
                    <dt>No response</dt>
                    <dd class="b3c-num">${dashboard.noResponseCount()}</dd>
                </div>
                <div class="${dashboard.adverseNoticesDueCount() > 0 ? "caf-fig--danger" : ""}">
                    <dt>Adverse notices due</dt>
                    <dd class="b3c-num">${dashboard.adverseNoticesDueCount()}</dd>
                </div>
            </dl>

            @if (deskAccess.canManageEligibility())
                <section class="b3c-box" aria-labelledby="ver-draw-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ver-draw-title">Draw 3% verification sample</h2>
                    </div>
                    <form method="post" action="/cafeteria/eligibility/verification/draw" class="caf-form-grid">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="ver-method">Sampling method</label>
                            <select class="app-field__select" id="ver-method" name="samplingMethod">
                                <option value="standard_3pct_error_prone">Standard 3% error-prone</option>
                                <option value="alternate_3pct_random">Alternate 3% random</option>
                                <option value="alternate_1pct_plus_half">Alternate 1% error-prone + 0.5% categorical</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="ver-seed">Audit seed (integer)</label>
                            <input class="app-field__input b3c-num" id="ver-seed" name="seed" type="number" value="20261001" required>
                        </div>
                        <div class="caf-form-actions caf-form-grid__full">
                            <button type="submit" class="app-button app-button--main">Draw sample</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="ver-cases-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ver-cases-title">Verification cases</h2>
                </div>
                @if (dashboard.cases().isEmpty())
                    <p class="b3c-box__empty">No verification cases drawn for this school year.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Verification cases">
                        <table class="b3c-table-wide caf-stack">
                            <thead>
                                <tr>
                                    <th scope="col">Case</th>
                                    <th scope="col">Household</th>
                                    <th scope="col">Stage</th>
                                    <th scope="col">Adverse date</th>
                                    <th scope="col" class="b3c-table-wide__actions">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var vc : dashboard.cases())
                                    <tr>
                                        <td data-label="Case" class="b3c-num">${vc.caseCode()}</td>
                                        <td data-label="Household" data-pii-blur="true">${vc.householdDisplayLabel()}</td>
                                        <td data-label="Stage"><span class="b3c-chip">${vc.stage()}</span></td>
                                        <td data-label="Adverse date" class="b3c-num">${vc.adverseEffectiveOn() != null ? vc.adverseEffectiveOn().toString() : "—"}</td>
                                        <td data-label="Action" class="b3c-table-wide__actions">
                                            <a class="app-button app-button--text" href="/cafeteria/eligibility/applications/${vc.applicationId()}">Open</a>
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
