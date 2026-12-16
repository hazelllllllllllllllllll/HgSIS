@import java.util.List
@import org.hydrogen.domain.sped.SpecialProgramsModels.SpedDistrictSettings
@import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.DisabilityCategorySpec
@import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.LreSettingSpec
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param SpedDistrictSettings settings
@param List<DisabilityCategorySpec> disabilityCategories
@param List<LreSettingSpec> lreSettings
@param String notice
@param boolean canViewCaseload = true
@param boolean canViewCompliance = true
@param boolean canViewReferrals = true
@param boolean canViewMdr = true
@param boolean canViewServices = false
@param boolean canViewProgress = false
@param boolean canViewMedicaid = false
@param boolean canViewEl = false
@param boolean canViewPrograms = false
@param boolean canViewStability = false
@param boolean canViewMyReceipts = false
@param boolean canViewReceiptAudit = false
@param boolean canManageSettings = true
<%-- Singleton Special Programs district compliance settings and MARSE code reference. --%>
@template.layout.b3c_shell(
    pageTitle = "Special Ed · Settings",
    districtName = districtName,
    schoolName = "Special Education",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    heading = "Special Education settings",
    stepper = @`<span class="b3c-list-meta">District compliance configuration</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/sped/deadlines">@template.layout.icon(name = "timer")Compliance deadlines</a>`,
    pivots = @`
        @template.sped.pivots(
            current = "settings",
            canViewCaseload = canViewCaseload,
            canViewCompliance = canViewCompliance,
            canViewReferrals = canViewReferrals,
            canViewMdr = canViewMdr,
            canViewServices = canViewServices,
            canViewProgress = canViewProgress,
            canViewMedicaid = canViewMedicaid,
            canViewEl = canViewEl,
            canViewPrograms = canViewPrograms,
            canViewStability = canViewStability,
            canViewMyReceipts = canViewMyReceipts,
            canViewReceiptAudit = canViewReceiptAudit,
            canManageSettings = canManageSettings
        )
    `,
    extraCss = "/css/students.css,/css/sped.css",
    main = @`
        <div class="tier-page">
            @if (notice != null && !notice.isBlank())
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            <section class="b3c-box" aria-labelledby="sped-settings-form-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="sped-settings-form-title">Statutory clocks, MDR thresholds, portal e-signature &amp; program toggles</h2>
                    <span class="b3c-box__meta">All changes are logged</span>
                </div>
                <form method="post" action="/sped/settings" class="sped-form-grid">
                    @template.layout.csrf()
                    <div class="app-field">
                        <label class="app-field__label" for="st-ref-days">Referral response clock (school days)</label>
                        <input id="st-ref-days" class="app-field__input b3c-num" type="number" min="1" max="30" name="referralResponseSchoolDays" value="${settings.referralResponseSchoolDays()}" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-eval-school-days">Evaluation consent clock (MARSE school days)</label>
                        <input id="st-eval-school-days" class="app-field__input b3c-num" type="number" min="10" max="90" name="evalConsentSchoolDays" value="${settings.evalConsentSchoolDays()}" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-eval-cal-days">Federal ceiling clock (calendar days)</label>
                        <input id="st-eval-cal-days" class="app-field__input b3c-num" type="number" min="30" max="120" name="evalFederalCalendarDays" value="${settings.evalFederalCalendarDays()}" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-trans-age">Secondary transition minimum age (14–16)</label>
                        <input id="st-trans-age" class="app-field__input b3c-num" type="number" min="14" max="16" name="transitionMinAge" value="${settings.transitionMinAge()}" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-ann-warn">Annual review warning (days)</label>
                        <input id="st-ann-warn" class="app-field__input b3c-num" type="number" min="1" max="180" name="annualReviewWarnDays" value="${settings.annualReviewWarnDays()}" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-ann-early">Annual review early warning (days)</label>
                        <input id="st-ann-early" class="app-field__input b3c-num" type="number" min="1" max="255" name="annualReviewEarlyWarnDays" value="${settings.annualReviewEarlyWarnDays()}" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-tri-warn">Triennial re-evaluation warning (days)</label>
                        <input id="st-tri-warn" class="app-field__input b3c-num" type="number" min="1" max="365" name="triennialWarnDays" value="${settings.triennialWarnDays()}" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-mdr-app">MDR approaching removal threshold (days)</label>
                        <input id="st-mdr-app" class="app-field__input b3c-num" type="number" step="0.50" min="0.50" name="mdrApproachingRemovalDays" value="${settings.mdrApproachingRemovalDays().toPlainString()}" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-mdr-trig">MDR required removal threshold (days)</label>
                        <input id="st-mdr-trig" class="app-field__input b3c-num" type="number" step="0.50" min="1.00" name="mdrTriggerRemovalDays" value="${settings.mdrTriggerRemovalDays().toPlainString()}" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-isd">District / ISD code (optional)</label>
                        <input id="st-isd" class="app-field__input b3c-num" type="text" maxlength="10" name="districtIsdCode" value="${settings.districtIsdCode() != null ? settings.districtIsdCode() : ""}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-npi">District Medicaid NPI (10-digit Luhn, optional)</label>
                        <input id="st-npi" class="app-field__input b3c-num" type="text" maxlength="16" name="districtMedicaidNpi" value="${settings.districtMedicaidNpi() != null ? settings.districtMedicaidNpi() : ""}">
                    </div>

                    <label class="app-check sped-form-grid__full">
                        <input class="app-check__input" type="checkbox" name="allowPortalEsignature" value="true" checked="${settings.allowPortalEsignature()}">
                        <span>Allow Parent and Adult-Student Portal electronic consent signatures</span>
                    </label>
                    <label class="app-check">
                        <input class="app-check__input" type="checkbox" name="medicaidSbsEnabled" value="true" checked="${settings.medicaidSbsEnabled()}">
                        <span>Enable Michigan SBS / Medicaid billing staging</span>
                    </label>
                    <label class="app-check">
                        <input class="app-check__input" type="checkbox" name="elProgramEnabled" value="true" checked="${settings.elProgramEnabled()}">
                        <span>Enable English Learners (EL / WIDA) program</span>
                    </label>
                    <label class="app-check">
                        <input class="app-check__input" type="checkbox" name="stabilityLiaisonEnabled" value="true" checked="${settings.stabilityLiaisonEnabled()}">
                        <span>Enable sealed McKinney-Vento &amp; Foster Care liaison module</span>
                    </label>
                    <label class="app-check">
                        <input class="app-check__input" type="checkbox" name="giftedTitleIEnabled" value="true" checked="${settings.giftedTitleIEnabled()}">
                        <span>Enable Gifted ALP &amp; Title I Targeted Assistance tracking</span>
                    </label>

                    <div class="sped-actions-row sped-form-grid__full">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save district settings</button>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="marse-codes-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="marse-codes-title">MARSE disability categories &amp; LRE settings</h2>
                    <span class="b3c-box__meta b3c-num">${disabilityCategories.size()} categories · ${lreSettings.size()} LRE settings</span>
                </div>
                <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="marse-codes-title">
                    <table class="b3c-table-wide sped-stack">
                        <caption class="b3c-sr-only">MARSE disability categories</caption>
                        <thead>
                            <tr>
                                <th scope="col">Code</th>
                                <th scope="col">Disability category</th>
                                <th scope="col">State MSDS code</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var cat : disabilityCategories)
                                <tr>
                                    <td class="b3c-num" data-label="Code">${cat.code()}</td>
                                    <td data-label="Category">${cat.label()}</td>
                                    <td class="b3c-num" data-label="MSDS code">${cat.stateMsdsCode()}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            </section>
        </div>
    `
)
