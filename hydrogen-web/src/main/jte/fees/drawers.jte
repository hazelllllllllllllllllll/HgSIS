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
@param List<DrawerCloseoutDetail> drawers
@param long actorUserId
@param BigDecimal defaultOpeningFloat
@template.layout.b3c_shell(
    pageTitle = "Cash drawers",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "Cash drawers",
    stepper = @`<span class="b3c-list-meta">Blind closeout and dual-control verification · <b>${schoolName}</b></span>`,
    pivots = @`@template.fees.pivots(desk = desk, activePivot = activePivot)`,
    extraCss = "/css/fees.css",
    main = @`
        <div class="fee-page">
            @if (notice != null && !notice.isBlank())
                <div class="fee-banner fee-banner--ok" role="status"><p class="fee-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="fee-banner fee-banner--danger" role="alert"><p class="fee-banner__title">${error}</p></div>
            @endif

            @if (desk.canCollectDesk() && !schools.isEmpty())
                <section class="b3c-box">
                    <div class="b3c-box__head"><h2 class="b3c-box__title">Open a cash drawer</h2></div>
                    <form method="post" action="/fees/drawers/open" class="fee-form-grid">
                        @template.layout.csrf()
                        <input type="hidden" name="returnTo" value="drawers">
                        <div class="app-field">
                            <label class="app-field__label" for="drw-school">School</label>
                            <select class="app-field__select" id="drw-school" name="schoolId" required>
                                @for (var sc : schools)
                                    <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="drw-label">Terminal label</label>
                            <input class="app-field__input" id="drw-label" name="terminalLabel" required value="Main Desk #1">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="drw-float">Opening float</label>
                            <input class="app-field__input b3c-num" id="drw-float" name="openingFloat" inputmode="decimal" value="${defaultOpeningFloat.toPlainString()}">
                        </div>
                        <div class="fee-form-actions">
                            <button type="submit" class="app-button app-button--main">Open drawer</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title">Cash drawers</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${drawers.size()}</span> drawer(s)</span>
                </div>
                @if (drawers.isEmpty())
                    <p class="b3c-box__empty">No cash drawers recorded yet.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Cash drawers table">
                        <table class="b3c-table-wide fee-stack">
                            <caption class="b3c-sr-only">Cash drawers</caption>
                            <thead>
                            <tr>
                                <th scope="col">Drawer</th>
                                <th scope="col">Cashier</th>
                                <th scope="col">Opened</th>
                                <th scope="col">Status</th>
                                <th scope="col">Actions</th>
                            </tr>
                            </thead>
                            <tbody>
                            @for (var d : drawers)
                                <tr>
                                    <td data-label="Drawer">${d.terminalLabel()} <span class="b3c-quiet">· ${d.schoolName()}</span></td>
                                    <td data-label="Cashier"><span data-pii-blur="true">${d.cashierName()}</span></td>
                                    <td data-label="Opened" class="b3c-num">${d.businessDate().toString()}</td>
                                    <td data-label="Status">
                                        @if ("open".equals(d.status()))
                                            <span class="b3c-chip">Open</span>
                                        @elseif ("submitted".equals(d.status()))
                                            <span class="b3c-chip b3c-chip--info">Submitted</span>
                                        @elseif ("submitted_variance".equals(d.status()))
                                            <span class="b3c-chip b3c-chip--warn">Variance</span>
                                        @else
                                            <span class="b3c-chip b3c-chip--ok">Verified</span>
                                        @endif
                                    </td>
                                    <td data-label="Actions" class="b3c-table-wide__actions">
                                        @if ("open".equals(d.status()) && desk.canCloseDrawer())
                                            <a class="app-button app-button--text" href="/fees/drawers/${d.id()}/close">Close blind</a>
                                        @elseif (!"open".equals(d.status()))
                                            @if (desk.canVerifyDrawers() && actorUserId != d.cashierUserId() && !"verified".equals(d.status()))
                                                <a class="app-button app-button--text" href="/fees/drawers/${d.id()}/verify">Verify</a>
                                            @else
                                                <a class="app-button app-button--text" href="/fees/drawers/${d.id()}/verify">View closeout</a>
                                            @endif
                                            <a class="app-button app-button--text" href="/fees/drawers/${d.id()}/deposit-slip.pdf">Deposit slip (PDF)</a>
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
