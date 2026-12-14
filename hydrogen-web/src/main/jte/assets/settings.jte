@import org.hydrogen.domain.assets.AssetAccessService.DeskAccess
@import org.hydrogen.domain.assets.AssetModels
@import org.hydrogen.domain.assets.AssetModels.AssetDistrictSettings
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess access
@param AssetDistrictSettings settings
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Assets · Settings",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Assets",
    heading = "Asset settings",
    stepper = @`<span class="b3c-list-meta">District policy · <b>${districtName}</b></span>`,
    pivots = @`@template.assets.pivots(access = access, current = "settings")`,
    main = @`
        <link rel="stylesheet" href="/css/assets.css">
        <div class="ast-page">
            @if (notice != null && !notice.isBlank())
                <div class="ast-banner ast-banner--ok" role="status"><p class="ast-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="ast-banner ast-banner--danger" role="alert"><p class="ast-banner__title">${error}</p></div>
            @endif

            <section class="b3c-box" aria-labelledby="ast-settings-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ast-settings-title">Program policies</h2>
                    <span class="b3c-box__meta">Applies across all buildings</span>
                </div>
                <form method="post" action="/assets/settings" class="ast-form-grid">
                    @template.layout.csrf()
                    <div class="app-field">
                        <label class="app-field__label" for="set-wg">Withdrawal equipment guard</label>
                        <select class="app-field__select" id="set-wg" name="withdrawalGuardMode">
                            <option value="require_ack" selected="${"require_ack".equals(settings.withdrawalGuardMode())}">Warn and require registrar acknowledgment (non-blocking)</option>
                            <option value="warn_only" selected="${"warn_only".equals(settings.withdrawalGuardMode())}">Passive warning banner only (non-blocking)</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="set-tdp">Intra-district transfer policy</label>
                        <select class="app-field__select" id="set-tdp" name="transferDevicePolicy">
                            <option value="category_aware" selected="${"category_aware".equals(settings.transferDevicePolicy())}">Category-aware (1:1 devices follow student; textbooks return)</option>
                            <option value="return_all_to_origin" selected="${"return_all_to_origin".equals(settings.transferDevicePolicy())}">Return all items to origin school</option>
                            <option value="all_follow_student" selected="${"all_follow_student".equals(settings.transferDevicePolicy())}">All items follow student</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="set-loaner">Default loaner period (days)</label>
                        <input class="app-field__input b3c-num" id="set-loaner" name="defaultLoanerDays" type="number" min="1" max="90" value="${settings.defaultLoanerDays()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="set-sla">Repair backlog SLA (days)</label>
                        <input class="app-field__input b3c-num" id="set-sla" name="repairSlaDays" type="number" min="1" max="60" value="${settings.repairSlaDays()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="set-adp-inc">ADP covered incidents per year</label>
                        <input class="app-field__input b3c-num" id="set-adp-inc" name="adpAnnualIncidentsCovered" type="number" min="0" max="20" value="${settings.adpAnnualIncidentsCovered()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="set-adp-ded">ADP deductible ($)</label>
                        <input class="app-field__input b3c-num" id="set-adp-ded" name="adpDeductibleDollars" type="text" inputmode="decimal" value="${AssetModels.formatCents(settings.adpDeductibleCents()).replace("$", "")}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="set-adp-fee">ADP annual enrollment fee ($)</label>
                        <input class="app-field__input b3c-num" id="set-adp-fee" name="adpAnnualFeeDollars" type="text" inputmode="decimal" value="${AssetModels.formatCents(settings.adpAnnualFeeCents()).replace("$", "")}">
                    </div>

                    <div class="ast-form-grid__full ast-kiosk-options">
                        <label class="app-check">
                            <input class="app-check__input" type="checkbox" name="adpEnabled" value="true" checked="${settings.adpEnabled()}">
                            <span>Enable Accidental Damage Plan (ADP)</span>
                        </label>
                        <label class="app-check">
                            <input class="app-check__input" type="checkbox" name="requireAgreementBeforeCheckout" value="true" checked="${settings.requireAgreementBeforeCheckout()}">
                            <span>Warn in kiosk when annual device agreement is pending</span>
                        </label>
                        <label class="app-check">
                            <input class="app-check__input" type="checkbox" name="feesBridgeEnabled" value="true" checked="${settings.feesBridgeEnabled()}">
                            <span>Sync billable damage assessments to Fees module when active</span>
                        </label>
                        <label class="app-check">
                            <input class="app-check__input" type="checkbox" name="webhookIncludeSisId" value="true" checked="${settings.webhookIncludeSisId()}">
                            <span>Include opaque student SIS ID in outbound asset webhooks</span>
                        </label>
                    </div>

                    <div class="ast-form-actions">
                        <button type="submit" class="app-button app-button--main">Save settings</button>
                    </div>
                </form>
            </section>
        </div>
    `
)
