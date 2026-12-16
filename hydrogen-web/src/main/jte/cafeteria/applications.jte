@import java.util.List
@import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess
@import org.hydrogen.domain.cafeteria.CafeteriaModels.ApplicationSummary
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess deskAccess
@param String schoolYearName
@param List<ApplicationSummary> applications
@param String statusFilter = ""
@param String formTypeFilter = ""
@param String searchQuery = ""
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Meal applications",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Cafeteria",
    heading = "Meal eligibility",
    stepper = @`<span class="b3c-list-meta">School year <b class="b3c-num">${schoolYearName}</b> · Nutrition Desk</span>`,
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
            @template.cafeteria.subnav(current = "applications", canViewTier3 = deskAccess.canViewEligibilityConfidential(), canManageTier3 = deskAccess.canManageEligibility(), canCep = deskAccess.canCepAudit())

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

            <form class="b3c-filter" method="get" action="/cafeteria/eligibility/applications">
                <div class="app-field">
                    <label class="app-field__label" for="app-status">Status</label>
                    <select class="app-field__select" id="app-status" name="status">
                        <option value="" selected="${statusFilter.isEmpty()}">All statuses</option>
                        <option value="incomplete" selected="${"incomplete".equals(statusFilter)}">Incomplete</option>
                        <option value="pending" selected="${"pending".equals(statusFilter)}">Ready to review</option>
                        <option value="approved_free" selected="${"approved_free".equals(statusFilter)}">Approved</option>
                        <option value="denied_paid" selected="${"denied_paid".equals(statusFilter)}">Denied</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="app-form">Form</label>
                    <select class="app-field__select" id="app-form" name="formType">
                        <option value="" selected="${formTypeFilter.isEmpty()}">All forms</option>
                        <option value="nslp_frl" selected="${"nslp_frl".equals(formTypeFilter)}">Meal application</option>
                        <option value="michigan_ebf" selected="${"michigan_ebf".equals(formTypeFilter)}">Education Benefits Form</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="app-q">Search household or number</label>
                    <input class="app-field__input" id="app-q" name="q" type="search" value="${searchQuery}" data-pii-blur="true">
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="apps-queue-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="apps-queue-title">Applications queue</h2>
                    <span class="b3c-box__meta b3c-num">${applications.size()} application(s)</span>
                </div>
                @if (applications.isEmpty())
                    <p class="b3c-box__empty">No meal benefits applications match the current filters.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Applications queue">
                        <table class="b3c-table-wide caf-stack">
                            <caption class="b3c-sr-only">Meal benefits applications</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Received</th>
                                    <th scope="col">Household</th>
                                    <th scope="col" class="b3c-table-wide__num">Children</th>
                                    <th scope="col">Form</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__actions">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var app : applications)
                                    <tr>
                                        <td data-label="Received" class="b3c-num">${app.submittedAt().toString().substring(0, 10)}</td>
                                        <td data-label="Household">
                                            <span data-pii-blur="true">${app.householdDisplayLabel()}</span>
                                            <span class="b3c-quiet"> · <span class="b3c-num">${app.applicationNumber()}</span></span>
                                        </td>
                                        <td data-label="Children" class="b3c-table-wide__num b3c-num">${app.childCount()}</td>
                                        <td data-label="Form">${"michigan_ebf".equals(app.formType()) ? "Education Benefits Form" : "Meal application"}</td>
                                        <td data-label="Status">
                                            @if ("incomplete".equals(app.finalStatus()))
                                                <span class="b3c-chip b3c-chip--warn">Incomplete</span>
                                            @elseif ("pending".equals(app.finalStatus()))
                                                <span class="b3c-chip b3c-chip--info">Ready</span>
                                            @elseif ("approved_free".equals(app.finalStatus()) || "approved_reduced".equals(app.finalStatus()))
                                                <span class="b3c-chip">Approved</span>
                                            @elseif ("denied_paid".equals(app.finalStatus()))
                                                <span class="b3c-chip">Denied</span>
                                            @else
                                                <span class="b3c-chip">${app.finalStatus()}</span>
                                            @endif
                                        </td>
                                        <td data-label="Action" class="b3c-table-wide__actions">
                                            <a class="app-button app-button--text" href="/cafeteria/eligibility/applications/${app.id()}">Review</a>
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
