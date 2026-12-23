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
@param String progressionFilter = ""
@param String dispositionFilter = ""
!{
    final RolloverRunSummary run = detail.run();
    final FundBreakdownSummary breakdown = run.breakdown();
    final boolean isPreview = run.isPreview();
    final String cleanDomain = domainFilter == null ? "" : domainFilter;
    final String cleanProgression = progressionFilter == null ? "" : progressionFilter;
    final String cleanDisposition = dispositionFilter == null ? "" : dispositionFilter;
}
@template.layout.b3c_shell(
    pageTitle = "Financial Rollover Preview",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "Financial Rollover Run #" + run.id(),
    stepper = @`<span class="b3c-list-meta"><b>${run.sourceYearName()} to ${run.targetYearName()}</b> · ${FinancialRolloverController.scopeLabel(run.scope())}</span>`,
    pivots = @`
        @template.layout.pivot(label = "Rollover runs", href = "/fees/rollover", current = false)
        @template.layout.pivot(label = "Run #" + run.id() + " summary", href = "/fees/rollover/" + run.id(), current = true)
        @template.layout.pivot(label = "Graduating queue (" + run.graduatingQueueCount() + ")", href = "/fees/rollover/" + run.id() + "/graduating", current = false)
    `,
    headerActions = @`
        <span class="fr-chip ${FinancialRolloverController.statusChipClass(run.status())}">${FinancialRolloverController.statusLabel(run.status())}</span>
        <a class="app-button app-button--standard" href="/fees/rollover/${run.id()}/graduating">Graduating Queue</a>
        <a class="app-button app-button--standard" href="/fees/rollover/${run.id()}/graduating.csv">Export Graduating CSV</a>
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

            <dl class="b3c-figures" aria-label="Rollover run metrics">
                <div class="fr-fig--accent">
                    <dt>Total items</dt>
                    <dd class="b3c-num">${run.totalItems()}</dd>
                </div>
                <div class="fr-fig--ok">
                    <dt>Carry-forward accounts</dt>
                    <dd class="b3c-num">${run.carryForwardCount()}</dd>
                </div>
                <div class="${run.graduatingQueueCount() > 0 ? "fr-fig--warn" : "fr-fig--slate"}">
                    <dt>Graduating / exited queue</dt>
                    <dd class="b3c-num">${run.graduatingQueueCount()}</dd>
                </div>
                <div class="fr-fig--indigo">
                    <dt>Graduating credits / owed</dt>
                    <dd class="b3c-num">${FinancialRolloverModels.formatCentsUsd(run.graduatingCreditCents())} / ${FinancialRolloverModels.formatCentsUsd(run.graduatingDebitCents())}</dd>
                </div>
            </dl>

            <section class="fr-fund-grid" aria-label="Fund isolation summary">
                <article class="fr-fund-panel">
                    <div class="fr-fund-panel__head">
                        <h2 class="fr-fund-panel__title">Fees Ledger — Fund 11 &amp; Fund 29</h2>
                        <span class="fr-chip fr-chip--fund-fees">MPSAM Fund 11 / 29</span>
                    </div>
                    <dl class="fr-kv">
                        <div>
                            <dt>Fee accounts in run</dt>
                            <dd class="b3c-num">${breakdown.feesItemCount()}</dd>
                        </div>
                        <div>
                            <dt>Fund 11 (General) carry-forward net</dt>
                            <dd class="b3c-num">${FinancialRolloverModels.formatCentsUsd(breakdown.fund11CarryForwardCents())}</dd>
                        </div>
                        <div>
                            <dt>Fund 29 (Student Activity) carry-forward net</dt>
                            <dd class="b3c-num">${FinancialRolloverModels.formatCentsUsd(breakdown.fund29CarryForwardCents())}</dd>
                        </div>
                        <div>
                            <dt>Total fee carry-forward net</dt>
                            <dd class="b3c-num">${FinancialRolloverModels.formatCentsUsd(run.feeCarryForwardCents())}</dd>
                        </div>
                    </dl>
                </article>

                <article class="fr-fund-panel">
                    <div class="fr-fund-panel__head">
                        <h2 class="fr-fund-panel__title">Cafeteria Ledger — Fund 25</h2>
                        <span class="fr-chip fr-chip--fund-caf">USDA Fund 25</span>
                    </div>
                    <dl class="fr-kv">
                        <div>
                            <dt>Cafeteria accounts in run</dt>
                            <dd class="b3c-num">${breakdown.cafeteriaItemCount()}</dd>
                        </div>
                        <div>
                            <dt>Fund 25 (Food Service) carry-forward net</dt>
                            <dd class="b3c-num">${FinancialRolloverModels.formatCentsUsd(run.cafeteriaCarryForwardCents())}</dd>
                        </div>
                        <div>
                            <dt>Returning / Graduating / Withdrawn items</dt>
                            <dd class="b3c-num">${breakdown.returningCount()} / ${breakdown.graduatingCount()} / ${breakdown.withdrawnCount()}</dd>
                        </div>
                        <div>
                            <dt>Executed timestamp</dt>
                            <dd class="b3c-num">${FinancialRolloverController.formatInstantUtc(run.executedAt())}</dd>
                        </div>
                    </dl>
                </article>
            </section>

            @if (isPreview)
                <section class="fr-confirm-box" aria-label="Execute rollover confirmation">
                    <div>
                        <h2 class="b3c-box__title">Confirm Atomic Rollover Execution</h2>
                        <p class="fr-confirm-box__text">
                            Executing run #${run.id()} acquires lock <code>financial-rollover:${run.sourceSchoolYearId()}:${run.targetSchoolYearId()}</code>,
                            posts immutable carry-forward entries for returning students (preserving Fund 11/29 vs. Fund 25 separation),
                            sets graduating cafeteria accounts to <code>graduated_pending_closeout</code>, and opens the graduating closeout queue.
                        </p>
                    </div>
                    <form class="fr-inline-form" method="post" action="/fees/rollover/${run.id()}/execute">
                        @template.layout.csrf()
                        <label class="app-check">
                            <input class="app-check__input" type="checkbox" name="confirmExecute" value="true" required>
                            <span>I verified Fund 11/29 and Fund 25 preview totals</span>
                        </label>
                        <button type="submit" class="app-button app-button--main">Execute Financial Rollover</button>
                    </form>
                </section>
            @endif

            <form class="b3c-filter" method="get" action="/fees/rollover/${run.id()}">
                <div class="app-field">
                    <label class="app-field__label" for="flt-domain">Ledger domain</label>
                    <select class="app-field__select" id="flt-domain" name="domain">
                        <option value="">All domains</option>
                        <option value="fees" selected="${"fees".equalsIgnoreCase(cleanDomain)}">Fees (Fund 11/29)</option>
                        <option value="cafeteria" selected="${"cafeteria".equalsIgnoreCase(cleanDomain)}">Cafeteria (Fund 25)</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="flt-prog">Progression</label>
                    <select class="app-field__select" id="flt-prog" name="progression">
                        <option value="">All students</option>
                        <option value="returning" selected="${"returning".equalsIgnoreCase(cleanProgression)}">Returning</option>
                        <option value="graduating" selected="${"graduating".equalsIgnoreCase(cleanProgression)}">Graduating</option>
                        <option value="withdrawn" selected="${"withdrawn".equalsIgnoreCase(cleanProgression)}">Withdrawn</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="flt-disp">Disposition</label>
                    <select class="app-field__select" id="flt-disp" name="disposition">
                        <option value="">All dispositions</option>
                        <option value="carry_forward" selected="${"carry_forward".equalsIgnoreCase(cleanDisposition)}">Carry forward</option>
                        <option value="pending_refund" selected="${"pending_refund".equalsIgnoreCase(cleanDisposition)}">Pending refund</option>
                        <option value="sibling_transfer" selected="${"sibling_transfer".equalsIgnoreCase(cleanDisposition)}">Sibling transfer</option>
                        <option value="write_off" selected="${"write_off".equalsIgnoreCase(cleanDisposition)}">Write off</option>
                        <option value="settled" selected="${"settled".equalsIgnoreCase(cleanDisposition)}">Settled</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Filter</button>
            </form>

            <section class="b3c-box b3c-box--flush">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title">Student Account Rollover Items</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${detail.items().size()}</span> row(s)</span>
                </div>
                @if (detail.items().isEmpty())
                    <p class="b3c-box__empty">No financial rollover items match these filters.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Financial rollover items">
                        <table class="b3c-table-wide fr-stack">
                            <caption class="b3c-sr-only">Student financial rollover items</caption>
                            <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">Grade</th>
                                <th scope="col">School</th>
                                <th scope="col">Fund</th>
                                <th scope="col" class="b3c-table-wide__num">Opening Balance</th>
                                <th scope="col">Progression</th>
                                <th scope="col">Disposition</th>
                                <th scope="col">Ledger Ref</th>
                            </tr>
                            </thead>
                            <tbody>
                            @for (RolloverItemView item : detail.items())
                                <tr>
                                    <td data-label="Student">
                                        <span data-pii-blur="true">${item.studentName()}</span>
                                        <span class="b3c-quiet"> · <span class="b3c-num" data-pii-blur="true">${item.sisId()}</span></span>
                                    </td>
                                    <td data-label="Grade" class="b3c-num">${item.gradeLevel() != null ? item.gradeLevel() : "—"}</td>
                                    <td data-label="School">${item.schoolName() != null ? item.schoolName() : "—"}</td>
                                    <td data-label="Fund">
                                        <span class="fr-chip ${"cafeteria".equals(item.ledgerDomain()) ? "fr-chip--fund-caf" : "fr-chip--fund-fees"}">${item.fundLabel()}</span>
                                    </td>
                                    <td data-label="Opening Balance" class="b3c-table-wide__num b3c-num">
                                        ${FinancialRolloverModels.formatCentsUsd(item.absBalanceCents())} ${item.balanceDirectionLabel()}
                                    </td>
                                    <td data-label="Progression">
                                        <span class="fr-chip ${FinancialRolloverController.progressionChipClass(item.studentProgression())}">${FinancialRolloverController.progressionLabel(item.studentProgression())}</span>
                                    </td>
                                    <td data-label="Disposition">
                                        <span class="fr-chip ${FinancialRolloverController.dispositionChipClass(item.disposition())}">${FinancialRolloverController.dispositionLabel(item.disposition())}</span>
                                    </td>
                                    <td data-label="Ledger Ref" class="b3c-num">
                                        @if (item.feeLedgerTxnId() != null)
                                            Fee #${item.feeLedgerTxnId()}
                                        @elseif (item.cafeteriaLedgerTxnId() != null)
                                            Caf #${item.cafeteriaLedgerTxnId()}
                                        @else
                                            Pending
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
