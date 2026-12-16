@import java.math.BigDecimal
@import org.hydrogen.domain.fees.FeeGatewayConfigService
@import org.hydrogen.domain.fees.FeeModels
@import org.hydrogen.domain.fees.FeePhase2Models.PortalFeesWorkspace
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalFeesWorkspace workspace
@param String paymentStatus
@param String notice
@param String error
@param PortalChromeModel portalChrome = null
!{boolean isStudent = "STUDENT".equals(workspace.viewerRole());
  String portalLabel = isStudent ? "Student Portal" : "Family Portal";}
@template.layout.portal_shell(
    pageTitle = portalLabel + " · Fees and accounts",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = portalLabel,
    studentViewer = isStudent,
    extraCss = "/css/fees.css",
    main = @`
        !{var navChild = (portalChrome != null && workspace.children().size() == 1) ? workspace.children().getFirst() : null;
          boolean anyReceipts = workspace.children().stream().anyMatch(c -> !c.receipts().isEmpty());}
        @if (navChild != null)
            @template.portals.nav(
                studentId = navChild.studentId(),
                studentDisplayName = navChild.studentDisplayName(),
                gradeLevel = navChild.gradeLevel(),
                schoolName = navChild.schoolName(),
                activeTab = "household",
                portalChrome = portalChrome
            )
            <div class="pt-context">
                <div class="pt-context__identity">
                    <h2 class="pt-title">Fees &amp; accounts</h2>
                    <p class="pt-ids">View open items, pay online, or request a confidential adjustment</p>
                </div>
                <div class="pt-quick-links">
                    <a class="app-button app-button--standard" href="/portal/fees/waiver-request">Request fee adjustment</a>
                </div>
            </div>
        @else
            <div class="pt-context">
                <div class="pt-context__identity">
                    <h1 class="pt-title">Fees &amp; accounts</h1>
                    <p class="pt-ids">View open items, pay online, or request a confidential adjustment</p>
                </div>
                <div class="pt-quick-links">
                    <a class="app-button app-button--text" href="/portal">@template.layout.icon(name = "arrow_back")All children</a>
                    <a class="app-button app-button--standard" href="/portal/fees/waiver-request">Request fee adjustment</a>
                </div>
            </div>
            @if (portalChrome != null)
                <nav class="pt-tabs" aria-label="Portal sections">
                    <a class="pt-tab" href="/portal">@template.layout.icon(name = "grid_view")All children</a>
                    <a class="pt-tab" href="/portal/fees" aria-current="page">@template.layout.icon(name = "payments")Fees &amp; accounts</a>
                </nav>
            @endif
        @endif

        <div class="fee-page fee-touch">
            @if (error != null && !error.isBlank())
                <div class="fee-banner fee-banner--danger" role="alert"><p class="fee-banner__title">${error}</p></div>
            @elseif (notice != null && !notice.isBlank())
                <div class="fee-banner fee-banner--ok" role="status"><p class="fee-banner__title">${notice}</p></div>
            @elseif ("settled".equals(paymentStatus))
                <div class="fee-banner fee-banner--ok" role="status"><p class="fee-banner__title">Payment received · receipt available below</p></div>
            @elseif ("returned".equals(paymentStatus))
                <div class="fee-banner" role="status"><p class="fee-banner__title">Payment submitted · waiting for processor confirmation</p></div>
            @elseif ("cancelled".equals(paymentStatus))
                <div class="fee-banner fee-banner--warn" role="status"><p class="fee-banner__title">Online checkout was cancelled · no payment was charged</p></div>
            @endif

            <dl class="b3c-figures" aria-label="Account summary">
                <div class="${workspace.totalBalanceDue().signum() > 0 ? "fee-fig--warn" : "fee-fig--ok"}">
                    <dt>Total balance due</dt>
                    <dd class="b3c-num">${FeeModels.formatUsd(workspace.totalBalanceDue())}</dd>
                </div>
                <div>
                    <dt>Children with open items</dt>
                    <dd class="b3c-num">${workspace.childrenWithOpenItems()}</dd>
                </div>
                <div>
                    <dt>Paid this school year</dt>
                    <dd class="b3c-num">${FeeModels.formatUsd(workspace.totalPaidThisYear())}</dd>
                </div>
            </dl>

            @if (workspace.children().isEmpty())
                <section class="b3c-box">
                    <p class="b3c-box__empty">No accessible student fee accounts are currently available on this login.</p>
                </section>
            @else
                @if (workspace.activeGateways().isEmpty())
                    <section class="b3c-box">
                        <div class="b3c-box__head"><h2 class="b3c-box__title">Open fee items</h2></div>
                        <p class="b3c-quiet">Online checkout is currently unavailable. Please pay at the school Front Desk.</p>
                        @for (var child : workspace.children())
                            <fieldset class="fee-portal-group">
                                <legend data-pii-blur>${child.studentDisplayName()} · Grade ${child.gradeLevel() != null ? child.gradeLevel() : "—"} · ${child.schoolName()}</legend>
                                @if (child.openObligations().isEmpty())
                                    <p class="b3c-quiet">All school fees are paid ($0.00 balance).</p>
                                @else
                                    @for (var ob : child.openObligations())
                                        <div class="fee-ob">
                                            <b>${ob.description()}</b>
                                            <p class="fee-ob__meta">Open <span class="b3c-num">${FeeModels.formatUsd(ob.remainingBalance())}</span></p>
                                        </div>
                                    @endfor
                                @endif
                            </fieldset>
                        @endfor
                    </section>
                @else
                    @for (var gw : workspace.activeGateways())
                        @if (workspace.hasAnyOpenObligationsForGateway(gw))
                            !{
                                BigDecimal defaultSubtotal = FeeModels.ZERO;
                                for (var c : workspace.children()) {
                                    for (var o : c.openObligationsForFund(gw.fundScope())) {
                                        defaultSubtotal = FeeModels.money(defaultSubtotal.add(o.remainingBalance()));
                                    }
                                }
                                BigDecimal defaultConvFee = FeeGatewayConfigService.computeConvenienceFee(gw, defaultSubtotal);
                                BigDecimal defaultTotal = FeeModels.money(defaultSubtotal.add(defaultConvFee));
                            }
                            <section class="b3c-box">
                                <div class="b3c-box__head">
                                    <h2 class="b3c-box__title">
                                        @if ("fund_11".equals(gw.fundScope()))
                                            School fees
                                        @elseif ("fund_29".equals(gw.fundScope()))
                                            Activity &amp; club fees
                                        @else
                                            Online multi-child checkout
                                        @endif
                                    </h2>
                                    <span class="b3c-box__meta">${gw.displayName()}</span>
                                </div>
                                @if (workspace.hasSplitFundGateways())
                                    <p class="b3c-quiet">School activity fees settle to a separate district merchant account and check out separately.</p>
                                @endif
                                <form method="post" action="/portal/fees/checkout">
                                    @template.layout.csrf()
                                    <input type="hidden" name="gatewayId" value="${gw.id()}">
                                    @for (var child : workspace.children())
                                        !{var childObs = child.openObligationsForFund(gw.fundScope());}
                                        @if (!childObs.isEmpty())
                                            <fieldset class="fee-portal-group">
                                                <legend data-pii-blur>${child.studentDisplayName()} · Grade ${child.gradeLevel() != null ? child.gradeLevel() : "—"} · ${child.schoolName()}</legend>
                                                @for (var ob : childObs)
                                                    <div class="fee-ob">
                                                        <label class="app-check">
                                                            <input class="app-check__input" type="checkbox" name="ob" value="${ob.obligationId()}" checked>
                                                            <span><b>${ob.description()}</b></span>
                                                        </label>
                                                        <p class="fee-ob__meta">
                                                            Open <span class="b3c-num">${FeeModels.formatUsd(ob.remainingBalance())}</span>
                                                            @if (ob.dueOn() != null)
                                                                · Due <span class="b3c-num">${ob.dueOn().toString()}</span>
                                                            @endif
                                                        </p>
                                                        @if (workspace.allowPartialPayments())
                                                            <div class="app-field">
                                                                <label class="app-field__label" for="amt-${ob.obligationId()}">Amount to pay</label>
                                                                <input class="app-field__input b3c-num" id="amt-${ob.obligationId()}"
                                                                       name="amt-${ob.obligationId()}" inputmode="decimal"
                                                                       value="${ob.remainingBalance().toPlainString()}" required>
                                                            </div>
                                                        @else
                                                            <input type="hidden" name="amt-${ob.obligationId()}" value="${ob.remainingBalance().toPlainString()}">
                                                        @endif
                                                    </div>
                                                @endfor
                                            </fieldset>
                                        @endif
                                    @endfor

                                    <dl class="fee-checkout-summary" aria-live="polite">
                                        <dt>Selected fee subtotal</dt>
                                        <dd class="b3c-num">${FeeModels.formatUsd(defaultSubtotal)}</dd>
                                        @if ("guardian".equals(gw.feePaidBy()))
                                            <dt>Payment processing fee (<span class="b3c-num">${gw.convenienceFeeSummary()}</span>)</dt>
                                            <dd class="b3c-num">${FeeModels.formatUsd(defaultConvFee)}</dd>
                                            <dt class="fee-checkout-summary__total">Total charged by ${gw.providerLabel()}</dt>
                                            <dd class="b3c-num fee-checkout-summary__total">${FeeModels.formatUsd(defaultTotal)}</dd>
                                        @else
                                            <dt>Processing fee</dt>
                                            <dd class="b3c-num">$0.00</dd>
                                            <dt class="fee-checkout-summary__total">Total charged</dt>
                                            <dd class="b3c-num fee-checkout-summary__total">${FeeModels.formatUsd(defaultSubtotal)}</dd>
                                        @endif
                                    </dl>
                                    @if ("guardian".equals(gw.feePaidBy()))
                                        <p class="b3c-quiet">The processing fee is collected by ${gw.providerLabel()}. You will be redirected to ${gw.providerLabel()}'s secure payment site to finish checkout.</p>
                                    @endif

                                    <div class="fee-form-actions">
                                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "payments")Pay online</button>
                                    </div>
                                </form>
                            </section>
                        @endif
                    @endfor
                @endif

                <section class="b3c-box b3c-box--flush">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">Fee adjustment request status</h2>
                        <a class="app-button app-button--text" href="/portal/fees/waiver-request">New confidential request</a>
                    </div>
                    @if (workspace.waiverRequests().isEmpty())
                        <p class="b3c-box__empty">No confidential fee adjustment requests have been submitted.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Fee adjustment request status">
                            <table class="b3c-table-wide fee-stack">
                                <caption class="b3c-sr-only">Fee adjustment request status</caption>
                                <thead>
                                <tr>
                                    <th scope="col">Request #</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Submitted</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Reviewer note</th>
                                </tr>
                                </thead>
                                <tbody>
                                @for (var req : workspace.waiverRequests())
                                    <tr>
                                        <td data-label="Request #" class="b3c-num">${req.requestNumber()}</td>
                                        <td data-label="Student"><span data-pii-blur>${req.studentDisplayName()}</span></td>
                                        <td data-label="Submitted" class="b3c-num">${req.submittedAt().toString().substring(0, 10)}</td>
                                        <td data-label="Status">
                                            <span class="b3c-chip ${"approved_full".equals(req.status()) || "approved_partial".equals(req.status()) ? "b3c-chip--ok" : ("pending".equals(req.status()) ? "b3c-chip--info" : "")}">
                                                ${req.statusLabel()}
                                            </span>
                                        </td>
                                        <td data-label="Reviewer note">${req.guardianResponseNote() != null ? req.guardianResponseNote() : "—"}</td>
                                    </tr>
                                @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

                <section class="b3c-box b3c-box--flush">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">Recent receipts and account activity</h2>
                    </div>
                    @if (!anyReceipts)
                        <p class="b3c-box__empty">No receipts or payments have been recorded yet.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Recent receipts and account activity">
                            <table class="b3c-table-wide fee-stack">
                                <caption class="b3c-sr-only">Recent receipts and account activity</caption>
                                <thead>
                                <tr>
                                    <th scope="col">Receipt #</th>
                                    <th scope="col">Student</th>
                                    <th scope="col" class="b3c-table-wide__num">Total</th>
                                    <th scope="col">Status</th>
                                    <th scope="col"><span class="b3c-sr-only">Actions</span></th>
                                </tr>
                                </thead>
                                <tbody>
                                @for (var child : workspace.children())
                                    @for (var rcpt : child.receipts())
                                        !{var rcptStatus = rcpt.status() == null ? "" : rcpt.status();
                                          var rcptStatusLabel = switch (rcptStatus) {
                                              case "active" -> "Paid";
                                              case "voided" -> "Voided";
                                              case "nsf_reversed" -> "Returned";
                                              default -> rcptStatus.isBlank() ? "—" : Character.toUpperCase(rcptStatus.charAt(0)) + rcptStatus.substring(1).replace('_', ' ');
                                          };}
                                        <tr>
                                            <td data-label="Receipt #" class="b3c-num">${rcpt.receiptNumber()}</td>
                                            <td data-label="Student"><span data-pii-blur>${child.studentDisplayName()}</span></td>
                                            <td data-label="Total" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(rcpt.totalAmount())}</td>
                                            <td data-label="Status"><span class="b3c-chip ${"active".equals(rcptStatus) ? "b3c-chip--ok" : "b3c-chip--warn"}">${rcptStatusLabel}</span></td>
                                            <td data-label="Actions" class="b3c-table-wide__actions">
                                                <a class="app-button app-button--text" href="/portal/fees/receipts/${rcpt.id()}/pdf">@template.layout.icon(name = "download")Download PDF</a>
                                            </td>
                                        </tr>
                                    @endfor
                                @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>
            @endif
        </div>
    `
)
