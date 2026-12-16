@import java.util.List
@import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess
@import org.hydrogen.domain.cafeteria.CafeteriaModels.DistrictSettings
@import org.hydrogen.domain.cafeteria.CafeteriaModels.GlMappingRow
@import org.hydrogen.domain.cafeteria.CafeteriaModels.SchoolSettings
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess deskAccess
@param DistrictSettings settings
@param List<SchoolSettings> schools
@param List<GlMappingRow> glMappings
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Cafeteria settings",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Cafeteria",
    heading = "Cafeteria settings",
    stepper = @`<span class="b3c-list-meta">Fund <b class="b3c-num">${settings.fund25Code()}</b> · ${"eligibility_only".equals(settings.deploymentMode()) ? "Eligibility-only mode" : "Full POS mode"}</span>`,
    pivots = @`
        @template.cafeteria.subnav(
            current = "settings",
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
            @if (notice != null && !notice.isBlank())
                <div class="caf-banner caf-banner--ok" role="status"><p class="caf-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="caf-banner caf-banner--danger" role="alert"><p class="caf-banner__title">${error}</p></div>
            @endif

            <section class="b3c-box" aria-labelledby="dist-settings-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="dist-settings-title">District mode and Fund 25 settings</h2>
                </div>
                <form method="post" action="/cafeteria/settings/district" class="caf-form-grid">
                    @template.layout.csrf()
                    <div class="app-field">
                        <label class="app-field__label" for="set-mode">Deployment mode</label>
                        <select class="app-field__select" id="set-mode" name="posEnabled">
                            <option value="true" selected="${settings.posEnabled()}">Full POS and Child Nutrition</option>
                            <option value="false" selected="${!settings.posEnabled()}">Eligibility only (external serving-line POS)</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="set-fund25">Food service fund code</label>
                        <input class="app-field__input b3c-num" id="set-fund25" name="fund25Code" type="text" value="${settings.fund25Code()}" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="set-pin-scope">PIN uniqueness scope</label>
                        <select class="app-field__select" id="set-pin-scope" name="pinScope">
                            <option value="school" selected="${"school".equals(settings.pinScope())}">Per school</option>
                            <option value="district" selected="${"district".equals(settings.pinScope())}">District-wide</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="set-retention">Audit retention (fiscal years after current)</label>
                        <input class="app-field__input b3c-num" id="set-retention" name="retentionFiscalYears" type="number" min="3" max="10" value="${settings.retentionFiscalYears()}" required>
                    </div>
                    <div class="caf-form-grid__full">
                        <fieldset class="app-check-boxes">
                            <legend class="app-field__label">Program policies</legend>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="stateUniversalFreeMeals" value="true" checked="${settings.stateUniversalFreeMeals()}">
                                <span>State universal free meals (Michigan School Meals first reimbursable meal at $0.00)</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="allowReimbursableNegative" value="true" checked="${settings.allowReimbursableNegative()}">
                                <span>Never deny a reimbursable breakfast or lunch for negative balance</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" name="autoAddReimbursableOnScan" value="true" checked="${settings.autoAddReimbursableOnScan()}">
                                <span>Auto-queue default reimbursable meal on student badge scan</span>
                            </label>
                        </fieldset>
                    </div>
                    <div class="caf-form-actions caf-form-grid__full">
                        <button type="submit" class="app-button app-button--main">Save district settings</button>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="gl-map-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="gl-map-title">Michigan Bulletin 1022 Fund 25 GL mappings</h2>
                </div>
                <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Fund 25 GL mappings">
                    <table class="b3c-table-wide caf-stack">
                        <caption class="b3c-sr-only">Michigan Bulletin 1022 Fund 25 GL mappings</caption>
                        <thead>
                            <tr>
                                <th scope="col">Category</th>
                                <th scope="col">Debit account</th>
                                <th scope="col">Credit account</th>
                                <th scope="col">Description</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var gl : glMappings)
                                <tr>
                                    <td data-label="Category">${gl.categoryCode()}</td>
                                    <td data-label="Debit account" class="b3c-num">${gl.debitAccountCode()}</td>
                                    <td data-label="Credit account" class="b3c-num">${gl.creditAccountCode()}</td>
                                    <td data-label="Description">${gl.description()}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            </section>
        </div>
    `
)
