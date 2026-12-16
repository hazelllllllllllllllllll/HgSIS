@import java.math.BigDecimal
@import org.hydrogen.domain.fees.FeeAccessService.DeskAccess
@import org.hydrogen.domain.fees.FeeModels
@import org.hydrogen.domain.fees.FeeModels.*
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess desk
@param String activePivot
@param String notice
@param String error
@param ReceiptDetail receipt
@param BigDecimal nsfFeeAmount
@template.layout.b3c_shell(
    pageTitle = "Fee receipt",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "Receipt " + receipt.header().receiptNumber(),
    stepper = @`<span class="b3c-list-meta">${receipt.header().schoolName()} · ${receipt.header().status()}</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/fees/desk">Back to desk</a>
        <a class="app-button app-button--main" href="/fees/receipts/${receipt.header().id()}/pdf">Download receipt (PDF)</a>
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

            <dl class="b3c-figures" aria-label="Receipt summary">
                <div class="${"active".equals(receipt.header().status()) ? "fee-fig--ok" : "fee-fig--warn"}">
                    <dt>Total paid</dt>
                    <dd class="b3c-num">${FeeModels.formatUsd(receipt.header().totalAmount())}</dd>
                </div>
                <div>
                    <dt>Status</dt>
                    <dd>${receipt.header().status()}</dd>
                </div>
                <div>
                    <dt>Reprints</dt>
                    <dd class="b3c-num">${receipt.header().reprintCount()}</dd>
                </div>
            </dl>

            <div class="b3c-cols">
                <section class="b3c-box b3c-box--flush">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">Items paid</h2>
                        <span class="b3c-box__meta">Payer: <span data-pii-blur="true">${receipt.header().payerName()}</span></span>
                    </div>
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Receipt items">
                        <table class="b3c-table-wide fee-stack">
                            <caption class="b3c-sr-only">Receipt line items</caption>
                            <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">Description</th>
                                <th scope="col">Fund</th>
                                <th scope="col">Paid</th>
                                <th scope="col">Remaining</th>
                            </tr>
                            </thead>
                            <tbody>
                            @for (var line : receipt.lines())
                                <tr>
                                    <td data-label="Student"><a href="/students/${line.studentId()}/fees" data-pii-blur="true">${line.studentDisplayName()}</a></td>
                                    <td data-label="Description">${line.description()}</td>
                                    <td data-label="Fund" class="b3c-num">Fund ${line.fundCode()}</td>
                                    <td data-label="Paid" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(line.paidAmount())}</td>
                                    <td data-label="Remaining" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(line.remainingAfter())}</td>
                                </tr>
                            @endfor
                            </tbody>
                        </table>
                    </div>
                </section>

                <div>
                    <section class="b3c-box">
                        <div class="b3c-box__head"><h2 class="b3c-box__title">Payment tenders</h2></div>
                        <ul class="fee-list">
                            @for (var t : receipt.tenders())
                                <li>
                                    <span>${t.tenderType()}</span>
                                    <span class="b3c-num">${FeeModels.formatUsd(t.amount())}</span>
                                    @if (t.checkNumber() != null)
                                        <p class="fee-list__sub b3c-quiet">Check #<span class="b3c-num" data-pii-blur="true">${t.checkNumber()}</span></p>
                                    @endif
                                    @if (t.terminalAuthRef() != null)
                                        <p class="fee-list__sub b3c-quiet">Terminal ref <span class="b3c-num">${t.terminalAuthRef()}</span></p>
                                    @endif
                                    @if (t.cashTendered() != null)
                                        <p class="fee-list__sub b3c-quiet">Tendered <span class="b3c-num">${FeeModels.formatUsd(t.cashTendered())}</span> · Change <span class="b3c-num">${FeeModels.formatUsd(t.changeDue())}</span></p>
                                    @endif
                                </li>
                            @endfor
                        </ul>
                    </section>

                    @if (desk.canVoidRefundAdjust() && "active".equals(receipt.header().status()))
                        <section class="b3c-box">
                            <div class="b3c-box__head"><h2 class="b3c-box__title">Void or NSF reversal</h2></div>
                            <form method="post" action="/fees/receipts/${receipt.header().id()}/void">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="void-reason">Void reason</label>
                                    <input class="app-field__input" id="void-reason" name="reason" placeholder="Entered wrong amount or tender">
                                </div>
                                <div class="fee-form-actions">
                                    <button type="submit" class="app-button app-button--danger">Void receipt</button>
                                </div>
                            </form>

                            @if (receipt.hasCheckTender())
                                <details class="fee-disclosure">
                                    <summary class="app-button app-button--text">Mark check NSF</summary>
                                    <div class="fee-disclosure__panel">
                                        <form method="post" action="/fees/receipts/${receipt.header().id()}/nsf">
                                            @template.layout.csrf()
                                            <div class="app-field">
                                                <label class="app-field__label" for="nsf-note">Returned check note</label>
                                                <input class="app-field__input" id="nsf-note" name="note" value="Returned check (NSF)">
                                            </div>
                                            @if (nsfFeeAmount.signum() > 0)
                                                <label class="app-check">
                                                    <input class="app-check__input" type="checkbox" name="assessNsfFee" value="true" checked>
                                                    <span>Assess returned check fee (<span class="b3c-num">${FeeModels.formatUsd(nsfFeeAmount)}</span>)</span>
                                                </label>
                                            @endif
                                            <label class="app-check">
                                                <input class="app-check__input" type="checkbox" name="blockFutureChecks" value="true">
                                                <span>Flag account to block future checks</span>
                                            </label>
                                            <div class="fee-form-actions">
                                                <button type="submit" class="app-button app-button--danger">Mark check NSF</button>
                                            </div>
                                        </form>
                                    </div>
                                </details>
                            @endif
                        </section>
                    @endif
                </div>
            </div>
        </div>
    `
)
