@import java.util.List
@import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess
@import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.OpenShiftView
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess deskAccess
@param List<SchoolOption> visibleSchools
@param long activeSchoolId
@param List<OpenShiftView> shifts
@param long openCount
@param long varianceCount
@param long actorUserId
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Cashier shifts",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Cafeteria",
    heading = "Cashier shifts and blind closeout",
    stepper = @`<span class="b3c-list-meta">Expected cash and check totals remain hidden until physical counts are submitted</span>`,
    pivots = @`
        @template.cafeteria.subnav(
            current = "accounts",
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
            @template.cafeteria.subnav(
                current = "shifts",
                section = "accounts",
                canOperatePos = deskAccess.canOperatePos(),
                canAccounts = deskAccess.canViewAccounts(),
                canVoidAdjust = deskAccess.canVoidAdjust())

            @if (notice != null && !notice.isBlank())
                <div class="caf-banner caf-banner--ok" role="status"><p class="caf-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="caf-banner caf-banner--danger" role="alert"><p class="caf-banner__title">${error}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="Shift closeout overview">
                <div class="${openCount > 0 ? "caf-fig--warn" : "caf-fig--ok"}">
                    <dt>Open shifts</dt>
                    <dd class="b3c-num">${openCount}</dd>
                </div>
                <div class="${varianceCount > 0 ? "caf-fig--danger" : "caf-fig--ok"}">
                    <dt>Flagged variances</dt>
                    <dd class="b3c-num">${varianceCount}</dd>
                </div>
                <div>
                    <dt>Total shifts shown</dt>
                    <dd class="b3c-num">${shifts.size()}</dd>
                </div>
            </dl>

            @if (deskAccess.canOperatePos())
                <section class="b3c-box" aria-labelledby="shift-open-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="shift-open-title">Open a cashier shift</h2>
                    </div>
                    <form method="post" action="/cafeteria/shifts/open" class="caf-form-grid">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="sh-school">School</label>
                            <select class="app-field__select" id="sh-school" name="schoolId">
                                @for (var sc : visibleSchools)
                                    <option value="${sc.id()}" selected="${sc.id() == activeSchoolId}">${sc.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="sh-terminal">Line label</label>
                            <input class="app-field__input" id="sh-terminal" name="terminalLabel" type="text" value="Line 1" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="sh-period">Meal period</label>
                            <select class="app-field__select" id="sh-period" name="mealPeriod">
                                <option value="breakfast">Breakfast</option>
                                <option value="lunch" selected>Lunch</option>
                                <option value="all_day">All day</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="sh-float">Opening float ($)</label>
                            <input class="app-field__input b3c-num" id="sh-float" name="openingFloatDollars" type="text" inputmode="decimal" value="50.00" required>
                        </div>
                        <div class="caf-form-actions caf-form-grid__full">
                            <button type="submit" class="app-button app-button--main">Open shift</button>
                        </div>
                    </form>
                </section>
            @endif

            @for (var sh : shifts)
                @if ("open".equals(sh.status()))
                    <section class="b3c-box" aria-labelledby="blind-close-${sh.shiftId()}">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="blind-close-${sh.shiftId()}">Blind closeout · ${sh.schoolName()} · ${sh.terminalLabel()}</h2>
                            <span class="b3c-chip b3c-chip--warn">Open · blind count</span>
                        </div>
                        <p class="b3c-quiet">Cashier ${sh.cashierName()} · Service date <span class="b3c-num">${sh.serviceDate().toString()}</span> · Opening float <span class="b3c-num">$${sh.openingFloatDollars().toPlainString()}</span>. Expected totals are hidden until submitted.</p>
                        <form method="post" action="/cafeteria/shifts/${sh.shiftId()}/close" class="caf-form-grid">
                            @template.layout.csrf()
                            <div class="app-field">
                                <label class="app-field__label" for="cnt-cash-${sh.shiftId()}">Counted cash in drawer ($)</label>
                                <input class="app-field__input b3c-num" id="cnt-cash-${sh.shiftId()}" name="countedCashDollars" type="text" inputmode="decimal" placeholder="0.00" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="cnt-chk-${sh.shiftId()}">Counted checks ($)</label>
                                <input class="app-field__input b3c-num" id="cnt-chk-${sh.shiftId()}" name="countedCheckDollars" type="text" inputmode="decimal" value="0.00" required>
                            </div>
                            <div class="app-field caf-form-grid__full">
                                <label class="app-field__label" for="cnt-notes-${sh.shiftId()}">Closeout notes</label>
                                <input class="app-field__input" id="cnt-notes-${sh.shiftId()}" name="notes" type="text">
                            </div>
                            <div class="caf-form-actions caf-form-grid__full">
                                <button type="submit" class="app-button app-button--main">Submit blind closeout</button>
                            </div>
                        </form>
                    </section>
                @endif
            @endfor

            <section class="b3c-box b3c-box--flush" aria-labelledby="shift-history-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="shift-history-title">Submitted and verified shifts</h2>
                    <span class="b3c-box__meta">Dual-control verification requires a second user</span>
                </div>
                <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Shift closeout history">
                    <table class="b3c-table-wide caf-stack">
                        <caption class="b3c-sr-only">Submitted and verified cashier shifts</caption>
                        <thead>
                            <tr>
                                <th scope="col">Date and line</th>
                                <th scope="col">Cashier</th>
                                <th scope="col" class="b3c-table-wide__num">Expected cash</th>
                                <th scope="col" class="b3c-table-wide__num">Counted cash</th>
                                <th scope="col" class="b3c-table-wide__num">Variance</th>
                                <th scope="col">Status</th>
                                <th scope="col" class="b3c-table-wide__actions">Action</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var sh : shifts)
                                @if (!"open".equals(sh.status()))
                                    <tr>
                                        <td data-label="Date and line"><span class="b3c-num">${sh.serviceDate().toString()}</span> · ${sh.schoolName()} · ${sh.terminalLabel()}</td>
                                        <td data-label="Cashier">${sh.cashierName()}</td>
                                        <td data-label="Expected cash" class="b3c-table-wide__num b3c-num">${sh.expectedCashDollars() != null ? "$" + sh.expectedCashDollars().toPlainString() : "—"}</td>
                                        <td data-label="Counted cash" class="b3c-table-wide__num b3c-num">${sh.countedCashDollars() != null ? "$" + sh.countedCashDollars().toPlainString() : "—"}</td>
                                        <td data-label="Variance" class="b3c-table-wide__num b3c-num">${sh.varianceDollars() != null ? "$" + sh.varianceDollars().toPlainString() : "—"}</td>
                                        <td data-label="Status">
                                            @if ("verified".equals(sh.status()))
                                                <span class="b3c-chip b3c-chip--ok">Verified</span>
                                            @elseif (sh.varianceFlagged())
                                                <span class="b3c-chip b3c-chip--alert">Variance flagged</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--ok">Submitted</span>
                                            @endif
                                        </td>
                                        <td data-label="Action" class="b3c-table-wide__actions">
                                            @if ("submitted".equals(sh.status()) && deskAccess.canVoidAdjust() && sh.cashierUserId() != actorUserId)
                                                <form method="post" action="/cafeteria/shifts/${sh.shiftId()}/verify" class="caf-inline-form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--text">Verify shift</button>
                                                </form>
                                            @endif
                                        </td>
                                    </tr>
                                @endif
                            @endfor
                        </tbody>
                    </table>
                </div>
            </section>
        </div>
    `
)
