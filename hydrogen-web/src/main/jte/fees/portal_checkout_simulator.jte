@import org.hydrogen.domain.fees.FeeModels
@import org.hydrogen.domain.fees.FeePhase2Models.SimulatorCheckoutView
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param SimulatorCheckoutView sim
@template.layout.b3c_shell(
    pageTitle = "Hosted checkout simulator",
    districtName = districtName,
    schoolName = "Online checkout",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Home",
    heading = "Hosted checkout simulator",
    stepper = @`<span class="b3c-list-meta"><b>${sim.gatewayDisplayName()}</b> · ${sim.mode()} mode · Session <span class="b3c-num">${sim.intentUuid()}</span></span>`,
    pivots = @`
        @template.layout.pivot(label = "Fees", href = "/portal/fees")
    `,
    main = @`
        <link rel="stylesheet" href="/css/portals.css">
        <link rel="stylesheet" href="/css/fees.css">
        <div class="pt-page fee-page fee-touch">
            <div class="fee-banner" role="status">
                <div>
                    <p class="fee-banner__title">Simulated hosted payment page (${sim.gatewayDisplayName()})</p>
                    <p class="fee-banner__text">No card or bank numbers are collected here. Confirming submits a signed webhook settlement.</p>
                </div>
            </div>

            <section class="b3c-box fee-waiver-sheet">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title">Checkout summary</h2>
                    <span class="b3c-chip">${sim.status()}</span>
                </div>

                <ul class="fee-list">
                    @for (var item : sim.items())
                        <li>
                            <span><b data-pii-blur="true">${item.studentDisplayName()}</b> · ${item.description()} (Fund <span class="b3c-num">${item.fundCode()}</span>)</span>
                            <span class="b3c-num">${FeeModels.formatUsd(item.amount())}</span>
                        </li>
                    @endfor
                </ul>

                <dl class="fee-checkout-summary">
                    <dt>Fee subtotal</dt>
                    <dd class="b3c-num">${FeeModels.formatUsd(sim.subtotalAmount())}</dd>
                    <dt>Processing fee</dt>
                    <dd class="b3c-num">${FeeModels.formatUsd(sim.convenienceFeeAmount())}</dd>
                    <dt class="fee-checkout-summary__total">Total charged</dt>
                    <dd class="b3c-num fee-checkout-summary__total">${FeeModels.formatUsd(sim.totalChargedAmount())}</dd>
                </dl>

                @if ("pending".equals(sim.status()))
                    <div class="fee-form-actions">
                        <form class="fee-inline-form" method="post" action="/portal/fees/checkout/simulator/${sim.intentUuid()}/complete">
                            @template.layout.csrf()
                            <input type="hidden" name="outcome" value="cancel">
                            <button type="submit" class="app-button app-button--standard">Cancel checkout</button>
                        </form>
                        <form class="fee-inline-form" method="post" action="/portal/fees/checkout/simulator/${sim.intentUuid()}/complete">
                            @template.layout.csrf()
                            <input type="hidden" name="outcome" value="succeed">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "check")Complete simulated payment</button>
                        </form>
                    </div>
                @else
                    <div class="fee-form-actions">
                        <a class="app-button app-button--standard" href="/portal/fees">Return to fees and accounts</a>
                    </div>
                @endif
            </section>
        </div>
    `
)
