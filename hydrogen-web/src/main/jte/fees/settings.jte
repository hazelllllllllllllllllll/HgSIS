@import org.hydrogen.domain.fees.FeeAccessService.DeskAccess
@import org.hydrogen.domain.fees.FeeModels.DistrictSettings
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess desk
@param String activePivot
@param String notice
@param String error
@param DistrictSettings settings
@template.layout.b3c_shell(
    pageTitle = "Fees settings",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "Fees settings",
    stepper = @`<span class="b3c-list-meta">District accounting basis, MPSAM defaults, and athletic caps</span>`,
    pivots = @`@template.fees.pivots(desk = desk, activePivot = activePivot)`,
    main = @`
        <link rel="stylesheet" href="/css/fees.css">
        <div class="fee-page">
            <nav class="fee-subnav" aria-label="Settings sections">
                <a class="app-button app-button--main" href="/fees/settings" aria-current="page">District defaults</a>
                @if (desk.canManageGateways())
                    <a class="app-button app-button--standard" href="/fees/settings/gateways">Payment gateways</a>
                @endif
            </nav>

            @if (notice != null && !notice.isBlank())
                <div class="fee-banner fee-banner--ok" role="status"><p class="fee-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="fee-banner fee-banner--danger" role="alert"><p class="fee-banner__title">${error}</p></div>
            @endif

            <section class="b3c-box">
                <div class="b3c-box__head"><h2 class="b3c-box__title">District configuration</h2></div>
                <form method="post" action="/fees/settings" class="fee-form-grid">
                    @template.layout.csrf()
                    <div class="app-field">
                        <label class="app-field__label" for="st-basis">MPSAM GL accounting basis</label>
                        <select class="app-field__select" id="st-basis" name="glAccountingBasis">
                            <option value="cash" selected="${"cash".equals(settings.glAccountingBasis())}">Cash basis (recommended)</option>
                            <option value="modified_accrual" selected="${"modified_accrual".equals(settings.glAccountingBasis())}">Modified accrual (posts AR 0121)</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-wlabel">Neutral adjustment label</label>
                        <input class="app-field__input" id="st-wlabel" name="neutralWaiverLabel" required value="${settings.neutralWaiverLabel()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-cash11">Fund 11 cash GL account</label>
                        <input class="app-field__input b3c-num" id="st-cash11" name="defaultCashGlFund11" required value="${settings.defaultCashGlFund11()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-cash29">Fund 29 cash GL account</label>
                        <input class="app-field__input b3c-num" id="st-cash29" name="defaultCashGlFund29" required value="${settings.defaultCashGlFund29()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-ar11">Fund 11 AR GL account</label>
                        <input class="app-field__input b3c-num" id="st-ar11" name="defaultArGlFund11" value="${settings.defaultArGlFund11() != null ? settings.defaultArGlFund11() : ""}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-ar29">Fund 29 AR GL account</label>
                        <input class="app-field__input b3c-num" id="st-ar29" name="defaultArGlFund29" value="${settings.defaultArGlFund29() != null ? settings.defaultArGlFund29() : ""}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-gwfee">Gateway fee GL account</label>
                        <input class="app-field__input b3c-num" id="st-gwfee" name="defaultGatewayFeeGl" value="${settings.defaultGatewayFeeGl() != null ? settings.defaultGatewayFeeGl() : ""}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-float">Default drawer opening float</label>
                        <input class="app-field__input b3c-num" id="st-float" name="defaultOpeningFloat" inputmode="decimal" required value="${settings.defaultOpeningFloat().toPlainString()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-tol">Drawer variance tolerance</label>
                        <input class="app-field__input b3c-num" id="st-tol" name="drawerVarianceTolerance" inputmode="decimal" required value="${settings.drawerVarianceTolerance().toPlainString()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-nsf">Returned check (NSF) fee</label>
                        <input class="app-field__input b3c-num" id="st-nsf" name="nsfFeeAmount" inputmode="decimal" required value="${settings.nsfFeeAmount().toPlainString()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-high">High balance alert threshold</label>
                        <input class="app-field__input b3c-num" id="st-high" name="highBalanceThreshold" inputmode="decimal" required value="${settings.highBalanceThreshold().toPlainString()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-ovd">Overdue alert days</label>
                        <input class="app-field__input b3c-num" id="st-ovd" name="overdueDaysThreshold" inputmode="numeric" required value="${settings.overdueDaysThreshold()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-cap-stu">Athletic cap · per student per year</label>
                        <input class="app-field__input b3c-num" id="st-cap-stu" name="studentAthleticAnnualCap" inputmode="decimal" value="${settings.studentAthleticAnnualCap() != null ? settings.studentAthleticAnnualCap().toPlainString() : ""}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-cap-hhs">Athletic cap · per household per season</label>
                        <input class="app-field__input b3c-num" id="st-cap-hhs" name="householdAthleticSeasonCap" inputmode="decimal" value="${settings.householdAthleticSeasonCap() != null ? settings.householdAthleticSeasonCap().toPlainString() : ""}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-cap-hhy">Athletic cap · per household per year</label>
                        <input class="app-field__input b3c-num" id="st-cap-hhy" name="householdAthleticAnnualCap" inputmode="decimal" value="${settings.householdAthleticAnnualCap() != null ? settings.householdAthleticAnnualCap().toPlainString() : ""}">
                    </div>
                    <label class="app-check fee-form-grid__full">
                        <input class="app-check__input" type="checkbox" name="allowPortalPartialPayments" value="true" checked="${settings.allowPortalPartialPayments()}">
                        <span>Allow partial payments on parent and student portal</span>
                    </label>
                    <div class="fee-form-actions">
                        <button type="submit" class="app-button app-button--main">Save settings</button>
                    </div>
                </form>
            </section>
        </div>
    `
)
