@import org.hydrogen.domain.fees.FeeAccessService.DeskAccess
@import org.hydrogen.domain.fees.FeeModels
@import org.hydrogen.domain.fees.FeeModels.BlindOpenDrawer
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess desk
@param String activePivot
@param String error
@param BlindOpenDrawer openDrawer
!{var nonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();}
@template.layout.b3c_shell(
    pageTitle = "Blind drawer closeout",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "Cash drawers",
    stepper = @`<span class="b3c-list-meta">Blind count · <b>${openDrawer.terminalLabel()}</b></span>`,
    pivots = @`@template.fees.pivots(desk = desk, activePivot = activePivot)`,
    main = @`
        <link rel="stylesheet" href="/css/fees.css">
        <div class="fee-page fee-touch">
            @if (error != null && !error.isBlank())
                <div class="fee-banner fee-banner--danger" role="alert"><p class="fee-banner__title">${error}</p></div>
            @endif

            <div class="fee-banner">
                <div>
                    <p class="fee-banner__title">Blind count · ${openDrawer.terminalLabel()}</p>
                    <p class="fee-banner__text">Count what is physically in the drawer. Expected totals are shown after you submit.</p>
                </div>
            </div>

            <form method="post" action="/fees/drawers/${openDrawer.id()}/close" class="fee-page">
                @template.layout.csrf()
                <div class="b3c-forms">
                    <section class="b3c-box">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title">Cash denominations</h2>
                            <span class="b3c-box__meta">Opening float <span class="b3c-num">${FeeModels.formatUsd(openDrawer.openingFloat())}</span></span>
                        </div>
                        <div class="fee-denoms">
                            <div class="app-field"><label class="app-field__label" for="c100">$100 bills</label><input class="app-field__input b3c-num" id="c100" name="c100" inputmode="numeric" value="0" data-denom="100.00"><output class="b3c-num b3c-quiet" id="out-c100">$0.00</output></div>
                            <div class="app-field"><label class="app-field__label" for="c50">$50 bills</label><input class="app-field__input b3c-num" id="c50" name="c50" inputmode="numeric" value="0" data-denom="50.00"><output class="b3c-num b3c-quiet" id="out-c50">$0.00</output></div>
                            <div class="app-field"><label class="app-field__label" for="c20">$20 bills</label><input class="app-field__input b3c-num" id="c20" name="c20" inputmode="numeric" value="0" data-denom="20.00"><output class="b3c-num b3c-quiet" id="out-c20">$0.00</output></div>
                            <div class="app-field"><label class="app-field__label" for="c10">$10 bills</label><input class="app-field__input b3c-num" id="c10" name="c10" inputmode="numeric" value="0" data-denom="10.00"><output class="b3c-num b3c-quiet" id="out-c10">$0.00</output></div>
                            <div class="app-field"><label class="app-field__label" for="c5">$5 bills</label><input class="app-field__input b3c-num" id="c5" name="c5" inputmode="numeric" value="0" data-denom="5.00"><output class="b3c-num b3c-quiet" id="out-c5">$0.00</output></div>
                            <div class="app-field"><label class="app-field__label" for="c1">$1 bills</label><input class="app-field__input b3c-num" id="c1" name="c1" inputmode="numeric" value="0" data-denom="1.00"><output class="b3c-num b3c-quiet" id="out-c1">$0.00</output></div>
                            <div class="app-field"><label class="app-field__label" for="c025">$0.25 quarters</label><input class="app-field__input b3c-num" id="c025" name="c025" inputmode="numeric" value="0" data-denom="0.25"><output class="b3c-num b3c-quiet" id="out-c025">$0.00</output></div>
                            <div class="app-field"><label class="app-field__label" for="c010">$0.10 dimes</label><input class="app-field__input b3c-num" id="c010" name="c010" inputmode="numeric" value="0" data-denom="0.10"><output class="b3c-num b3c-quiet" id="out-c010">$0.00</output></div>
                            <div class="app-field"><label class="app-field__label" for="c005">$0.05 nickels</label><input class="app-field__input b3c-num" id="c005" name="c005" inputmode="numeric" value="0" data-denom="0.05"><output class="b3c-num b3c-quiet" id="out-c005">$0.00</output></div>
                            <div class="app-field"><label class="app-field__label" for="c001">$0.01 pennies</label><input class="app-field__input b3c-num" id="c001" name="c001" inputmode="numeric" value="0" data-denom="0.01"><output class="b3c-num b3c-quiet" id="out-c001">$0.00</output></div>
                        </div>
                        <div class="fee-total-row">
                            <span>Counted cash</span>
                            <output class="b3c-num fee-total-fig" id="fee-counted-cash">$0.00</output>
                        </div>
                    </section>

                    <div class="fee-page">
                        <section class="b3c-box">
                            <div class="b3c-box__head"><h2 class="b3c-box__title">Checks and money orders</h2></div>
                            <div class="app-field">
                                <label class="app-field__label" for="chk-qty">Number of checks</label>
                                <input class="app-field__input b3c-num" id="chk-qty" name="countedCheckQty" inputmode="numeric" value="0">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="chk-total">Check total</label>
                                <input class="app-field__input b3c-num" id="chk-total" name="countedCheck" inputmode="decimal" value="0.00">
                            </div>
                        </section>

                        <section class="b3c-box">
                            <div class="b3c-box__head"><h2 class="b3c-box__title">Card terminal</h2></div>
                            <div class="app-field">
                                <label class="app-field__label" for="card-total">Terminal batch total (from the Z-tape)</label>
                                <input class="app-field__input b3c-num" id="card-total" name="countedCardTerminal" inputmode="decimal" value="0.00">
                            </div>
                        </section>
                    </div>
                </div>

                <div class="fee-form-actions">
                    <a class="app-button app-button--standard" href="/fees/drawers">Cancel</a>
                    <button type="submit" class="app-button app-button--main">Submit blind count</button>
                </div>
            </form>
        </div>
        <script nonce="${nonce}">
            (function () {
                var totalOut = document.getElementById('fee-counted-cash');
                function recompute() {
                    var sum = 0;
                    document.querySelectorAll('[data-denom]').forEach(function (inp) {
                        var qty = parseInt(inp.value, 10);
                        if (isNaN(qty) || qty < 0) qty = 0;
                        var val = parseFloat(inp.getAttribute('data-denom')) * qty;
                        sum += val;
                        var out = document.getElementById('out-' + inp.id);
                        if (out) out.textContent = '$' + val.toFixed(2);
                    });
                    if (totalOut) totalOut.textContent = '$' + sum.toFixed(2);
                }
                document.querySelectorAll('[data-denom]').forEach(function (inp) {
                    inp.addEventListener('input', recompute);
                });
            })();
        </script>
    `
)
