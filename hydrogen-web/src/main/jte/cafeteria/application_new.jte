@import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess deskAccess
@param String schoolYearName
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Enter paper application",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Cafeteria",
    heading = "Meal eligibility",
    stepper = @`<span class="b3c-list-meta">School year <b class="b3c-num">${schoolYearName}</b> · Nutrition Desk</span>`,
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
            @template.cafeteria.subnav(current = "applications", canViewTier3 = deskAccess.canViewEligibilityConfidential(), canManageTier3 = deskAccess.canManageEligibility(), canCep = deskAccess.canCepAudit())

            <div class="caf-banner caf-banner--teal" role="note">
                <div>
                    <p class="caf-banner__title">Confidential meal eligibility</p>
                    <p class="caf-banner__text">USDA 7 CFR 245.6 · income and case details are encrypted before storage</p>
                </div>
            </div>

            @if (error != null && !error.isBlank())
                <div class="caf-banner caf-banner--danger" role="alert"><p class="caf-banner__title">${error}</p></div>
            @endif

            <section class="b3c-box" aria-labelledby="new-app-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="new-app-title">Enter paper application</h2>
                </div>
                <form method="post" action="/cafeteria/eligibility/applications" class="caf-form-grid">
                    @template.layout.csrf()
                    <div class="app-field">
                        <label class="app-field__label" for="form-type">Form type</label>
                        <select class="app-field__select" id="form-type" name="formType">
                            <option value="nslp_frl">Meal Benefits Application</option>
                            <option value="michigan_ebf">Education Benefits Form</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="hh-size">Household size</label>
                        <input class="app-field__input b3c-num" id="hh-size" name="householdSize" type="number" min="1" max="30" value="4" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="hh-label">Household name</label>
                        <input class="app-field__input" id="hh-label" name="householdDisplayLabel" type="text" required data-pii-blur="true">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="stu-ids">Student IDs (comma-separated)</label>
                        <input class="app-field__input b3c-num" id="stu-ids" name="studentIds" type="text" placeholder="e.g. 12, 13" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="signer-name">Adult signer name</label>
                        <input class="app-field__input" id="signer-name" name="signerName" type="text" data-pii-blur="true">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="last4-ssn">Last 4 digits of SSN (optional)</label>
                        <input class="app-field__input b3c-num" id="last4-ssn" name="lastFourSsn" type="text" maxlength="4" data-pii-blur="true">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="cat-prog">Categorical program (optional)</label>
                        <select class="app-field__select" id="cat-prog" name="categoricalProgram">
                            <option value="">None (income-based)</option>
                            <option value="snap">SNAP</option>
                            <option value="tanf">TANF</option>
                            <option value="fdpir">FDPIR</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="cat-case">Case number (optional)</label>
                        <input class="app-field__input" id="cat-case" name="categoricalCaseNumber" type="text" data-pii-blur="true">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="income-dollars">Household income amount ($)</label>
                        <input class="app-field__input b3c-num" id="income-dollars" name="incomeDollars" type="text" inputmode="decimal" value="0.00">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="income-freq">Income frequency</label>
                        <select class="app-field__select" id="income-freq" name="incomeFrequency">
                            <option value="monthly">Monthly</option>
                            <option value="biweekly">Biweekly</option>
                            <option value="twice_monthly">Twice monthly</option>
                            <option value="weekly">Weekly</option>
                            <option value="annual">Annual</option>
                        </select>
                    </div>
                    <div class="app-field caf-form-grid__full">
                        <label class="app-field__label" for="hh-notes">Household notes</label>
                        <textarea class="app-field__input app-field__input--multiline" id="hh-notes" name="householdNotes" rows="3"></textarea>
                    </div>
                    <div class="caf-form-actions caf-form-grid__full">
                        <a class="app-button app-button--standard" href="/cafeteria/eligibility/applications">Cancel</a>
                        <button type="submit" class="app-button app-button--main">Encrypt and save application</button>
                    </div>
                </form>
            </section>
        </div>
    `
)
