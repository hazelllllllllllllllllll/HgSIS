@import org.hydrogen.domain.rollover.FinancialRolloverModels
@import org.hydrogen.domain.rollover.FinancialRolloverModels.*
@import org.hydrogen.web.fees.FinancialRolloverController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String notice = null
@param String error = null
@param RolloverRunDetail detail
@param String domainFilter = ""
!{
    final RolloverRunSummary run = detail.run();
    final boolean isExecuted = run.isExecuted();
    final String cleanDomain = domainFilter == null ? "" : domainFilter;
    int pendingCount = 0;
    int resolvedCount = 0;
    long pendingCreditCents = 0L;
    long pendingDebitCents = 0L;
    for (RolloverItemView item : detail.items()) {
        if (item.isResolved()) {
            resolvedCount++;
        } else {
            pendingCount++;
            if (item.isStudentCredit()) {
                pendingCreditCents += item.absBalanceCents();
            } else if (item.isStudentDebt()) {
                pendingDebitCents += item.absBalanceCents();
            }
        }
    }
    final int finalPendingCount = pendingCount;
    final int finalResolvedCount = resolvedCount;
    final long finalPendingCreditCents = pendingCreditCents;
    final long finalPendingDebitCents = pendingDebitCents;
}
@template.layout.b3c_shell(
    pageTitle = "Graduating Balance Closeout Queue",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "Graduating & Exited Balance Closeout Queue",
    stepper = @`<span class="b3c-list-meta">Run <b class="b3c-num">#${run.id()}</b> · ${run.sourceYearName()} to ${run.targetYearName()}</span>`,
    pivots = @`
        @template.layout.pivot(label = "Rollover runs", href = "/fees/rollover", current = false)
        @template.layout.pivot(label = "Run #" + run.id() + " summary", href = "/fees/rollover/" + run.id(), current = false)
        @template.layout.pivot(label = "Graduating queue (" + run.graduatingQueueCount() + ")", href = "/fees/rollover/" + run.id() + "/graduating", current = true)
    `,
    headerActions = @`
        <span class="fr-chip ${FinancialRolloverController.statusChipClass(run.status())}">${FinancialRolloverController.statusLabel(run.status())}</span>
        <a class="app-button app-button--standard" href="/fees/rollover/${run.id()}/graduating.csv">Export CSV</a>
    `,
    extraCss = "/css/financial_rollover.css",
    main = @`
        <div class="fr-page">
            @if (notice != null && !notice.isBlank())
                <div class="fr-banner fr-banner--ok" role="status">
                    <p class="fr-banner__title">${notice}</p>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="fr-banner fr-banner--danger" role="alert">
                    <p class="fr-banner__title">${error}</p>
                </div>
            @endif
            @if (!isExecuted)
                <div class="fr-banner fr-banner--warn" role="status">
                    <div>
                        <p class="fr-banner__title">Run #${run.id()} is still a dry-run preview.</p>
                        <p class="fr-banner__text">Execute the rollover run before issuing refunds, same-fund sibling transfers, or write-offs.</p>
                    </div>
                    <a class="app-button app-button--standard" href="/fees/rollover/${run.id()}">Return to Run Summary</a>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Graduating closeout queue totals">
                <div class="${finalPendingCount > 0 ? "fr-fig--warn" : "fr-fig--ok"}">
                    <dt>Awaiting closeout</dt>
                    <dd class="b3c-num">${finalPendingCount}</dd>
                </div>
                <div class="fr-fig--ok">
                    <dt>Resolved</dt>
                    <dd class="b3c-num">${finalResolvedCount}</dd>
                </div>
                <div class="fr-fig--indigo">
                    <dt>Pending refund credits</dt>
                    <dd class="b3c-num">${FinancialRolloverModels.formatCentsUsd(finalPendingCreditCents)}</dd>
                </div>
                <div class="fr-fig--danger">
                    <dt>Pending unpaid balances</dt>
                    <dd class="b3c-num">${FinancialRolloverModels.formatCentsUsd(finalPendingDebitCents)}</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/fees/rollover/${run.id()}/graduating">
                <div class="app-field">
                    <label class="app-field__label" for="gq-domain">Filter by fund domain</label>
                    <select class="app-field__select" id="gq-domain" name="domain">
                        <option value="">All domains (Fund 11/29 &amp; Fund 25)</option>
                        <option value="fees" selected="${"fees".equalsIgnoreCase(cleanDomain)}">Fees only (Fund 11/29)</option>
                        <option value="cafeteria" selected="${"cafeteria".equalsIgnoreCase(cleanDomain)}">Cafeteria only (Fund 25)</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Filter</button>
            </form>

            <section class="b3c-box b3c-box--flush">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title">Closeout Queue</h2>
                    <span class="b3c-box__meta">Sibling transfers post strictly within the same fund (Fund 11/29 or Fund 25)</span>
                </div>
                @if (detail.items().isEmpty())
                    <p class="b3c-box__empty">No graduating or withdrawn student balances require closeout in this run.</p>
                @else
                    @for (RolloverItemView item : detail.items())
                        <article class="fr-resolve-card">
                            <div class="fr-resolve-card__head">
                                <div>
                                    <strong><span data-pii-blur="true">${item.studentName()}</span></strong>
                                    <span class="b3c-quiet"> · <span class="b3c-num" data-pii-blur="true">${item.sisId()}</span></span>
                                    <span class="b3c-quiet"> · Grade <span class="b3c-num">${item.gradeLevel() != null ? item.gradeLevel() : "—"}</span></span>
                                    @if (item.schoolName() != null)
                                        <span class="b3c-quiet"> · ${item.schoolName()}</span>
                                    @endif
                                </div>
                                <div class="fr-resolve-card__meta">
                                    <span class="fr-chip ${"cafeteria".equals(item.ledgerDomain()) ? "fr-chip--fund-caf" : "fr-chip--fund-fees"}">${item.fundLabel()}</span>
                                    <span class="fr-chip ${FinancialRolloverController.progressionChipClass(item.studentProgression())}">${FinancialRolloverController.progressionLabel(item.studentProgression())}</span>
                                    <span class="fr-chip ${FinancialRolloverController.dispositionChipClass(item.disposition())}">${FinancialRolloverController.dispositionLabel(item.disposition())}</span>
                                    <strong class="b3c-num">${FinancialRolloverModels.formatCentsUsd(item.absBalanceCents())} ${item.balanceDirectionLabel()}</strong>
                                </div>
                            </div>

                            @if (item.isResolved())
                                <p class="fr-hint">
                                    Resolved ${FinancialRolloverController.formatInstantUtc(item.resolvedAt())}
                                    @if (item.targetSiblingName() != null)
                                        · Transferred to <span data-pii-blur="true">${item.targetSiblingName()}</span> (same fund)
                                    @endif
                                    @if (item.feeLedgerTxnId() != null)
                                        · Fee Ledger #${item.feeLedgerTxnId()}
                                    @endif
                                    @if (item.cafeteriaLedgerTxnId() != null)
                                        · Cafeteria Ledger #${item.cafeteriaLedgerTxnId()}
                                    @endif
                                    @if (item.resolutionNote() != null && !item.resolutionNote().isBlank())
                                        · Note: ${item.resolutionNote()}
                                    @endif
                                </p>
                            @elseif (isExecuted)
                                <form class="fr-resolve-form" method="post" action="/fees/rollover/items/${item.id()}/resolve">
                                    @template.layout.csrf()
                                    <input type="hidden" name="runId" value="${run.id()}">
                                    <div class="app-field">
                                        <label class="app-field__label" for="disp-${item.id()}">Closeout action</label>
                                        <select class="app-field__select" id="disp-${item.id()}" name="disposition" required>
                                            @if (item.isStudentCredit())
                                                <option value="settled">Issue refund &amp; mark settled</option>
                                                @if (!item.eligibleSiblings().isEmpty())
                                                    <option value="sibling_transfer">Transfer credit to sibling (same fund)</option>
                                                @endif
                                                <option value="write_off">Write off credit balance</option>
                                            @else
                                                <option value="write_off">Post year-end write-off</option>
                                                <option value="settled">Mark settled (if paid to $0.00)</option>
                                            @endif
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="sib-${item.id()}">Target sibling (same fund only)</label>
                                        <select class="app-field__select" id="sib-${item.id()}" name="targetSiblingStudentId" data-pii-blur="true">
                                            <option value="">None / Not a sibling transfer</option>
                                            @for (EligibleSiblingOption sib : item.eligibleSiblings())
                                                <option value="${sib.studentId()}">${sib.displayName()} (Gr ${sib.gradeLevel() != null ? sib.gradeLevel() : "—"} · ${sib.schoolName()})</option>
                                            @endfor
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="note-${item.id()}">Resolution note</label>
                                        <input class="app-field__input" id="note-${item.id()}" name="resolutionNote" type="text" maxlength="500" placeholder="Check #, board approval, or transfer note">
                                    </div>
                                    <div>
                                        <button type="submit" class="app-button app-button--main">Post Resolution</button>
                                    </div>
                                </form>
                            @else
                                <p class="fr-hint">Pending rollover execution before closeout postings can be submitted.</p>
                            @endif
                        </article>
                    @endfor
                @endif
            </section>
        </div>
    `
)
