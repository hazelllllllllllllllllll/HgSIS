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
@param BlindOpenDrawer activeDrawer
@param String searchQuery
@param List<StudentAccountSummary> searchResults
@param HouseholdCheckoutContext checkout
@param List<ReceiptSummary> recentReceipts
@param List<CatalogItem> activeCatalog
@param BigDecimal defaultOpeningFloat
!{var nonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();}
@template.layout.b3c_shell(
    pageTitle = "Fee desk",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "Fee desk",
    focusMode = true,
    stepper = @`<span class="b3c-list-meta">Front Desk · <b>${schoolName}</b></span>`,
    pivots = @`@template.fees.pivots(desk = desk, activePivot = activePivot)`,
    main = @`
        <link rel="stylesheet" href="/css/fees.css">
        <div class="fee-page">
            @if (notice != null && !notice.isBlank())
                <div class="fee-banner fee-banner--ok" role="status">
                    <div><p class="fee-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="fee-banner fee-banner--danger" role="alert">
                    <div><p class="fee-banner__title">${error}</p></div>
                </div>
            @endif

            @if (activeDrawer != null)
                <div class="fee-banner">
                    <div>
                        <p class="fee-banner__title">${activeDrawer.terminalLabel()} · open since <span class="b3c-num">${activeDrawer.businessDate().toString()}</span></p>
                        <p class="fee-banner__text">Float <span class="b3c-num">${FeeModels.formatUsd(activeDrawer.openingFloat())}</span></p>
                    </div>
                    @if (desk.canCloseDrawer())
                        <a class="app-button app-button--standard" href="/fees/drawers/${activeDrawer.id()}/close">Close drawer</a>
                    @endif
                </div>
            @else
                <div class="fee-banner fee-banner--warn">
                    <div>
                        <p class="fee-banner__title">No drawer open</p>
                        <p class="fee-banner__text">Open a drawer to take desk payments.</p>
                    </div>
                    <a class="app-button app-button--standard" href="/fees/drawers">Open drawer</a>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Desk activity">
                <div>
                    <dt>Receipts today</dt>
                    <dd class="b3c-num">${activeDrawer != null ? activeDrawer.receiptsToday() : 0}</dd>
                </div>
                <div class="fee-fig--warn">
                    <dt>Voids today</dt>
                    <dd class="b3c-num">${activeDrawer != null ? activeDrawer.voidsToday() : 0}</dd>
                </div>
                <div>
                    <dt>Households served</dt>
                    <dd class="b3c-num">${activeDrawer != null ? activeDrawer.householdsServedToday() : 0}</dd>
                </div>
            </dl>

            <div class="fee-desk">
                <section class="b3c-box fee-touch" aria-label="Student and household lookup">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">Student and household</h2>
                    </div>
                    <form method="get" action="/fees/desk">
                        <div class="app-field">
                            <label class="app-field__label" for="fee-desk-q">Scan ID or search name</label>
                            <input class="app-field__input" id="fee-desk-q" name="q" type="search" value="${searchQuery}" autofocus autocomplete="off" data-pii-blur="true">
                        </div>
                        <div class="fee-form-actions">
                            <button type="submit" class="app-button app-button--standard">Find student</button>
                        </div>
                    </form>

                    @if (!searchResults.isEmpty())
                        <ul class="fee-list" aria-label="Matching students">
                            @for (var s : searchResults)
                                <li>
                                    <a href="/fees/desk?student=${s.studentId()}" data-pii-blur="true">${s.displayName()}</a>
                                    <span class="b3c-num">${FeeModels.formatUsd(s.currentBalance())}</span>
                                    <p class="fee-list__sub b3c-quiet">ID <span class="b3c-num" data-pii-blur="true">${s.sisId()}</span> · Grade ${s.gradeLevel() != null ? s.gradeLevel() : "—"} · ${s.schoolName()}</p>
                                </li>
                            @endfor
                        </ul>
                    @endif

                    @if (checkout != null)
                        <h3 class="b3c-box__title">Household members</h3>
                        <ul class="fee-list" aria-label="Household siblings">
                            @for (var m : checkout.members())
                                <li>
                                    <a href="/fees/desk?student=${m.studentId()}" data-pii-blur="true">${m.displayName()}</a>
                                    <span class="b3c-num">${FeeModels.formatUsd(m.openBalance())}</span>
                                    <p class="fee-list__sub b3c-quiet">Grade ${m.gradeLevel() != null ? m.gradeLevel() : "—"} · ${m.schoolName()}</p>
                                </li>
                            @endfor
                            <li class="fee-list__total">
                                <span>Household total</span>
                                <span class="b3c-num">${FeeModels.formatUsd(checkout.householdOpenTotal())}</span>
                            </li>
                        </ul>
                    @endif

                    <h3 class="b3c-box__title">Recent receipts</h3>
                    @if (recentReceipts.isEmpty())
                        <p class="b3c-box__empty">No desk receipts issued yet.</p>
                    @else
                        <ul class="fee-list" aria-label="Recent receipts">
                            @for (var r : recentReceipts)
                                <li>
                                    <a class="b3c-num" href="/fees/receipts/${r.id()}">${r.receiptNumber()}</a>
                                    <span class="b3c-num">${FeeModels.formatUsd(r.totalAmount())}</span>
                                    <p class="fee-list__sub b3c-quiet">
                                        <span data-pii-blur="true">${r.payerName()}</span> · ${r.status()}
                                        · <a class="app-button app-button--text" href="/fees/receipts/${r.id()}/pdf">PDF</a>
                                        · <a class="app-button app-button--text" href="/fees/receipts/${r.id()}">Detail</a>
                                    </p>
                                </li>
                            @endfor
                        </ul>
                    @endif
                </section>

                <section class="b3c-box fee-touch" aria-label="Open obligations">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">Open obligations</h2>
                        @if (checkout != null && checkout.anyCheckPaymentBlocked())
                            <span class="b3c-chip b3c-chip--alert">Check payments blocked</span>
                        @endif
                    </div>

                    @if (checkout == null)
                        <p class="b3c-box__empty">Search for a student to load household obligations.</p>
                    @else
                        @if (checkout.openObligations().isEmpty())
                            <p class="b3c-box__empty">No open obligations for this household.</p>
                        @else
                            <form id="fee-collect-form" method="post" action="/fees/desk/collect">
                                @template.layout.csrf()
                                <input type="hidden" name="drawerId" value="${activeDrawer != null ? activeDrawer.id() : 0}">
                                <input type="hidden" name="primaryStudentId" value="${checkout.primaryStudentId()}">
                                <fieldset class="fee-fieldset">
                                    <legend>Household: <span data-pii-blur="true">${checkout.householdLabel()}</span></legend>
                                    @for (var ob : checkout.openObligations())
                                        <div class="fee-ob">
                                            <label class="app-check">
                                                <input class="app-check__input" type="checkbox" name="ob" value="${ob.id()}" checked data-fee-ob-check data-fee-ob-id="${ob.id()}">
                                                <span><span data-pii-blur="true">${ob.studentDisplayName()}</span> · ${ob.description()}</span>
                                            </label>
                                            <p class="fee-ob__meta b3c-quiet">
                                                Open <span class="b3c-num">${FeeModels.formatUsd(ob.remainingBalance())}</span> · Fund <span class="b3c-num">${ob.fundCode()}</span>
                                                @if (ob.waivedAmount().signum() > 0)
                                                    · District fee adjustment <span class="b3c-num">-${ob.waivedAmount().toPlainString()}</span>
                                                @endif
                                            </p>
                                            <div class="app-field app-field--compact">
                                                <label class="app-field__label" for="amt-${ob.id()}">Amount to pay</label>
                                                <input class="app-field__input b3c-num" id="amt-${ob.id()}" name="amt-${ob.id()}"
                                                       inputmode="decimal" value="${ob.remainingBalance().toPlainString()}" data-fee-ob-amt>
                                            </div>
                                        </div>
                                    @endfor
                                </fieldset>
                                <div class="app-field">
                                    <label class="app-field__label" for="fee-receipt-note">Receipt note</label>
                                    <textarea class="app-field__input app-field__input--multiline" id="fee-receipt-note" name="receiptNote" rows="2"></textarea>
                                </div>
                            </form>
                        @endif

                        @if (desk.canAssessCharges() && !activeCatalog.isEmpty())
                            <details class="fee-disclosure">
                                <summary class="app-button app-button--text">Add a quick fee or fine</summary>
                                <div class="fee-disclosure__panel">
                                    <form method="post" action="/fees/desk/quick-assess" class="fee-form-grid">
                                        @template.layout.csrf()
                                        <input type="hidden" name="returnTo" value="desk">
                                        <div class="app-field">
                                            <label class="app-field__label" for="qa-student">Student</label>
                                            <select class="app-field__select" id="qa-student" name="studentId" required data-pii-blur="true">
                                                @for (var m : checkout.members())
                                                    <option value="${m.studentId()}">${m.displayName()}</option>
                                                @endfor
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="qa-cat">Catalog item</label>
                                            <select class="app-field__select" id="qa-cat" name="feeCatalogId" required>
                                                @for (var c : activeCatalog)
                                                    <option value="${c.id()}">${c.title()} (${FeeModels.formatUsd(c.defaultAmount())} · Fund ${c.fundCode()})</option>
                                                @endfor
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="qa-amt">Amount override (optional)</label>
                                            <input class="app-field__input b3c-num" id="qa-amt" name="overrideAmount" inputmode="decimal">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="qa-tag">Asset tag or ISBN (optional)</label>
                                            <input class="app-field__input" id="qa-tag" name="assetTag">
                                        </div>
                                        <div class="fee-form-actions">
                                            <button type="submit" class="app-button app-button--standard">Assess fee</button>
                                        </div>
                                    </form>
                                </div>
                            </details>
                        @endif
                    @endif
                </section>

                <section class="b3c-box fee-desk__tender fee-touch" aria-label="Tender and checkout">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">Tender and checkout</h2>
                    </div>
                    <div class="fee-total-row">
                        <span>Selected total</span>
                        <output class="b3c-num fee-total-fig" id="fee-selected-total">${checkout != null ? FeeModels.formatUsd(checkout.householdOpenTotal()) : "$0.00"}</output>
                    </div>

                    @if (checkout != null && !checkout.openObligations().isEmpty())
                        <fieldset class="fee-fieldset">
                            <legend>Payment method</legend>
                            <div class="fee-radio-stack">
                                <label class="app-radio-row"><input class="app-check__input" type="radio" form="fee-collect-form" name="paymentMethod" value="cash" checked data-fee-method> Cash</label>
                                <label class="app-radio-row"><input class="app-check__input" type="radio" form="fee-collect-form" name="paymentMethod" value="check" data-fee-method> Check</label>
                                <label class="app-radio-row"><input class="app-check__input" type="radio" form="fee-collect-form" name="paymentMethod" value="card_terminal" data-fee-method> Card terminal</label>
                                <label class="app-radio-row"><input class="app-check__input" type="radio" form="fee-collect-form" name="paymentMethod" value="money_order" data-fee-method> Money order</label>
                                <label class="app-radio-row"><input class="app-check__input" type="radio" form="fee-collect-form" name="paymentMethod" value="split" data-fee-method> Split tender</label>
                            </div>
                        </fieldset>

                        <div class="app-field" data-fee-panel="cash">
                            <label class="app-field__label" for="fee-cash-tendered">Cash tendered</label>
                            <input class="app-field__input b3c-num" id="fee-cash-tendered" form="fee-collect-form" name="cashTendered" inputmode="decimal"
                                   value="${checkout.householdOpenTotal().toPlainString()}">
                            <p class="b3c-quiet">Change due: <output class="b3c-num" id="fee-change-due">$0.00</output></p>
                        </div>

                        <div class="app-field" data-fee-panel="check" hidden>
                            <label class="app-field__label" for="fee-check-no">Check number</label>
                            <input class="app-field__input b3c-num" id="fee-check-no" form="fee-collect-form" name="checkNumber" data-pii-blur="true">
                        </div>

                        <div class="app-field" data-fee-panel="card_terminal" hidden>
                            <label class="app-field__label" for="fee-auth-ref">Card terminal reference</label>
                            <input class="app-field__input b3c-num" id="fee-auth-ref" form="fee-collect-form" name="terminalAuthRef">
                        </div>

                        <div data-fee-panel="split" hidden>
                            <div class="app-field">
                                <label class="app-field__label" for="fee-sp-m1">First tender method</label>
                                <select class="app-field__select" id="fee-sp-m1" form="fee-collect-form" name="splitMethod1">
                                    <option value="cash">Cash</option>
                                    <option value="check">Check</option>
                                    <option value="card_terminal">Card terminal</option>
                                    <option value="money_order">Money order</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="fee-sp-a1">First tender amount</label>
                                <input class="app-field__input b3c-num" id="fee-sp-a1" form="fee-collect-form" name="splitAmount1" inputmode="decimal">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="fee-sp-m2">Second tender method</label>
                                <select class="app-field__select" id="fee-sp-m2" form="fee-collect-form" name="splitMethod2">
                                    <option value="check">Check</option>
                                    <option value="cash">Cash</option>
                                    <option value="card_terminal">Card terminal</option>
                                    <option value="money_order">Money order</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="fee-sp-a2">Second tender amount</label>
                                <input class="app-field__input b3c-num" id="fee-sp-a2" form="fee-collect-form" name="splitAmount2" inputmode="decimal">
                            </div>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="fee-payer-name">Payer name</label>
                            <input class="app-field__input" id="fee-payer-name" form="fee-collect-form" name="payerName" required
                                   value="${checkout.householdLabel()} family" data-pii-blur="true">
                        </div>

                        <div class="fee-sticky-collect">
                            @if (activeDrawer != null && desk.canCollectDesk())
                                <button type="submit" form="fee-collect-form" class="app-button app-button--main fee-full-btn" id="fee-collect-btn">
                                    Collect <span class="b3c-num">${FeeModels.formatUsd(checkout.householdOpenTotal())}</span> and print
                                </button>
                            @else
                                <button type="button" class="app-button app-button--main fee-full-btn" disabled>
                                    Collect and print
                                </button>
                                <p class="b3c-quiet">Open a cash drawer before collecting payments.</p>
                            @endif
                        </div>
                    @else
                        <p class="b3c-box__empty">Select a student with open obligations to collect payment.</p>
                    @endif
                </section>
            </div>
        </div>
        <script nonce="${nonce}">
            (function () {
                var totalEl = document.getElementById('fee-selected-total');
                var cashEl = document.getElementById('fee-cash-tendered');
                var changeEl = document.getElementById('fee-change-due');
                var btnEl = document.getElementById('fee-collect-btn');
                function recompute() {
                    var sum = 0;
                    document.querySelectorAll('[data-fee-ob-check]').forEach(function (chk) {
                        if (chk.checked) {
                            var inp = document.getElementById('amt-' + chk.getAttribute('data-fee-ob-id'));
                            var v = inp ? parseFloat(inp.value) : 0;
                            if (!isNaN(v) && v > 0) sum += v;
                        }
                    });
                    var txt = '$' + sum.toFixed(2);
                    if (totalEl) totalEl.textContent = txt;
                    if (btnEl) btnEl.textContent = 'Collect ' + txt + ' and print';
                    if (cashEl && changeEl) {
                        var tendered = parseFloat(cashEl.value);
                        var chg = (!isNaN(tendered) && tendered > sum) ? (tendered - sum) : 0;
                        changeEl.textContent = '$' + chg.toFixed(2);
                    }
                }
                function syncPanels() {
                    var sel = document.querySelector('[data-fee-method]:checked');
                    var mode = sel ? sel.value : 'cash';
                    document.querySelectorAll('[data-fee-panel]').forEach(function (p) {
                        var kind = p.getAttribute('data-fee-panel');
                        var show = (kind === mode) || (mode === 'split' && (kind === 'check' || kind === 'card_terminal' || kind === 'cash' || kind === 'split'));
                        p.hidden = !show;
                    });
                }
                document.querySelectorAll('[data-fee-ob-check], [data-fee-ob-amt]').forEach(function (el) {
                    el.addEventListener('input', recompute);
                    el.addEventListener('change', recompute);
                });
                if (cashEl) cashEl.addEventListener('input', recompute);
                document.querySelectorAll('[data-fee-method]').forEach(function (r) {
                    r.addEventListener('change', syncPanels);
                });
                syncPanels();
            })();
        </script>
    `
)
