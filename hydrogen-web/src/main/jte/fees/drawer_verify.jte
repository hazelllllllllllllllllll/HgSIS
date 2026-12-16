@import java.math.BigDecimal
@import java.time.LocalDate
@import org.hydrogen.domain.fees.FeeAccessService.DeskAccess
@import org.hydrogen.domain.fees.FeeModels
@import org.hydrogen.domain.fees.FeeModels.DrawerCloseoutDetail
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess desk
@param String activePivot
@param String notice
@param String error
@param DrawerCloseoutDetail drawer
@param boolean canDualControlVerify
@param LocalDate today
!{BigDecimal fund11 = drawer.fundSplit().getOrDefault("11", FeeModels.ZERO);}
!{BigDecimal fund29 = drawer.fundSplit().getOrDefault("29", FeeModels.ZERO);}
@template.layout.b3c_shell(
    pageTitle = "Drawer closeout and verification",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "Cash drawers",
    stepper = @`<span class="b3c-list-meta">${drawer.terminalLabel()} · <span class="b3c-num">${drawer.businessDate().toString()}</span> · ${drawer.status()}</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/fees/drawers/${drawer.id()}/deposit-slip.pdf">Download deposit slip (PDF)</a>
    `,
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

            @if ("verified".equals(drawer.status()))
                <div class="fee-banner fee-banner--ok">
                    <div>
                        <p class="fee-banner__title">Verified and locked</p>
                        <p class="fee-banner__text">Verified by <span data-pii-blur="true">${drawer.verifiedByName()}</span> · Deposit bag <span class="b3c-num">${drawer.bankDepositBagRef()}</span></p>
                    </div>
                </div>
            @elseif (drawer.hasCheckOrCardMismatch())
                <div class="fee-banner fee-banner--danger">
                    <div>
                        <p class="fee-banner__title">Check or terminal total does not match</p>
                        <p class="fee-banner__text">Record an explanation before supervisor verification.</p>
                    </div>
                </div>
            @elseif ("submitted_variance".equals(drawer.status()))
                <div class="fee-banner fee-banner--warn">
                    <div>
                        <p class="fee-banner__title">
                            @if (drawer.cashVariance() != null && drawer.cashVariance().signum() < 0)
                                Short <span class="b3c-num">${FeeModels.formatUsd(drawer.cashVariance().abs())}</span>
                            @else
                                Over <span class="b3c-num">${FeeModels.formatUsd(drawer.cashVariance())}</span>
                            @endif
                        </p>
                        <p class="fee-banner__text">Explain the variance before supervisor verification.</p>
                    </div>
                </div>
            @else
                <div class="fee-banner fee-banner--ok">
                    <div>
                        <p class="fee-banner__title">Balanced</p>
                        <p class="fee-banner__text">Counted totals match expected drawer receipts. Ready for second-person verification.</p>
                    </div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Deposit fund split">
                <div class="fee-fig--ok">
                    <dt>Deposit total</dt>
                    <dd class="b3c-num">${FeeModels.formatUsd(drawer.depositTotal())}</dd>
                </div>
                <div>
                    <dt>Fund 11</dt>
                    <dd class="b3c-num">${FeeModels.formatUsd(fund11)}</dd>
                </div>
                <div>
                    <dt>Fund 29</dt>
                    <dd class="b3c-num">${FeeModels.formatUsd(fund29)}</dd>
                </div>
            </dl>

            <div class="b3c-cols">
                <section class="b3c-box b3c-box--flush">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">Expected vs counted reconciliation</h2>
                        <span class="b3c-box__meta">Cashier: <span data-pii-blur="true">${drawer.cashierName()}</span></span>
                    </div>
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Reconciliation table">
                        <table class="b3c-table-wide fee-stack">
                            <caption class="b3c-sr-only">Expected versus counted cash drawer reconciliation</caption>
                            <thead>
                            <tr>
                                <th scope="col">Tender</th>
                                <th scope="col">Expected</th>
                                <th scope="col">Counted</th>
                                <th scope="col">Variance</th>
                            </tr>
                            </thead>
                            <tbody>
                            <tr>
                                <td data-label="Tender">Cash (incl. float <span class="b3c-num">${FeeModels.formatUsd(drawer.openingFloat())}</span>)</td>
                                <td data-label="Expected" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(drawer.expectedCash())}</td>
                                <td data-label="Counted" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(drawer.countedCash())}</td>
                                <td data-label="Variance" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(drawer.cashVariance())}</td>
                            </tr>
                            <tr>
                                <td data-label="Tender">Checks (<span class="b3c-num">${drawer.countedCheckQty() != null ? drawer.countedCheckQty() : 0}</span> items)</td>
                                <td data-label="Expected" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(drawer.expectedCheck())}</td>
                                <td data-label="Counted" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(drawer.countedCheck())}</td>
                                <td data-label="Variance" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(drawer.checkVariance())}</td>
                            </tr>
                            <tr>
                                <td data-label="Tender">Card terminal batch</td>
                                <td data-label="Expected" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(drawer.expectedCardTerminal())}</td>
                                <td data-label="Counted" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(drawer.countedCardTerminal())}</td>
                                <td data-label="Variance" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(drawer.cardTerminalVariance())}</td>
                            </tr>
                            </tbody>
                        </table>
                    </div>
                </section>

                <div class="fee-page">
                    @if ("submitted_variance".equals(drawer.status()))
                        <section class="b3c-box">
                            <div class="b3c-box__head"><h2 class="b3c-box__title">Variance explanation</h2></div>
                            <form method="post" action="/fees/drawers/${drawer.id()}/variance-note">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="var-exp">Variance explanation</label>
                                    <textarea class="app-field__input app-field__input--multiline" id="var-exp" name="varianceExplanation" rows="3" required>${drawer.varianceExplanation() != null ? drawer.varianceExplanation() : ""}</textarea>
                                </div>
                                <div class="fee-form-actions">
                                    <button type="submit" class="app-button app-button--standard">Submit explanation</button>
                                </div>
                            </form>
                        </section>
                    @elseif (drawer.varianceExplanation() != null && !drawer.varianceExplanation().isBlank())
                        <section class="b3c-box">
                            <div class="b3c-box__head"><h2 class="b3c-box__title">Variance explanation</h2></div>
                            <p class="fee-note-box">${drawer.varianceExplanation()}</p>
                        </section>
                    @endif

                    @if (canDualControlVerify)
                        <section class="b3c-box">
                            <div class="b3c-box__head"><h2 class="b3c-box__title">Dual-control verification</h2></div>
                            <form method="post" action="/fees/drawers/${drawer.id()}/verify">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="bag-ref">Deposit bag reference</label>
                                    <input class="app-field__input b3c-num" id="bag-ref" name="bankDepositBagRef" required>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="dep-on">Deposited on</label>
                                    <input class="app-field__input b3c-num" id="dep-on" name="depositedOn" type="date" value="${today.toString()}" required>
                                </div>
                                <div class="fee-form-actions">
                                    <button type="submit" class="app-button app-button--main">Verify and lock drawer</button>
                                </div>
                            </form>
                        </section>
                    @elseif (!"verified".equals(drawer.status()))
                        <section class="b3c-box">
                            <div class="b3c-box__head"><h2 class="b3c-box__title">Dual-control verification</h2></div>
                            <p class="b3c-box__empty">A second authorized staff member must verify and lock this drawer.</p>
                        </section>
                    @endif
                </div>
            </div>
        </div>
    `
)
