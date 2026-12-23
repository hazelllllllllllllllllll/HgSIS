@import org.hydrogen.domain.rollover.FinancialRolloverModels
@import org.hydrogen.domain.rollover.FinancialRolloverModels.*
@import org.hydrogen.web.fees.FinancialRolloverController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String notice = null
@param String error = null
@param RolloverDashboard dashboard
!{
    Long defaultSourceId = null;
    Long defaultTargetId = null;
    for (SchoolYearOption sy : dashboard.schoolYears()) {
        if (sy.current() && defaultSourceId == null) {
            defaultSourceId = sy.id();
        } else if (!sy.current() && defaultTargetId == null) {
            defaultTargetId = sy.id();
        }
    }
    if (defaultSourceId == null && !dashboard.schoolYears().isEmpty()) {
        defaultSourceId = dashboard.schoolYears().getFirst().id();
    }
    if (defaultTargetId == null && dashboard.schoolYears().size() > 1) {
        for (SchoolYearOption sy : dashboard.schoolYears()) {
            if (defaultSourceId == null || sy.id() != defaultSourceId.longValue()) {
                defaultTargetId = sy.id();
                break;
            }
        }
    }
    final Long finalDefaultSourceId = defaultSourceId;
    final Long finalDefaultTargetId = defaultTargetId;

    int executedCount = 0;
    int previewCount = 0;
    int latestGradQueue = 0;
    if (!dashboard.recentRuns().isEmpty()) {
        latestGradQueue = dashboard.recentRuns().getFirst().graduatingQueueCount();
        for (RolloverRunSummary r : dashboard.recentRuns()) {
            if (r.isExecuted()) {
                executedCount++;
            } else {
                previewCount++;
            }
        }
    }
    final int finalExecutedCount = executedCount;
    final int finalPreviewCount = previewCount;
    final int finalLatestGradQueue = latestGradQueue;
}
@template.layout.b3c_shell(
    pageTitle = "Financial Rollover",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "Bulk Fee and Cafeteria Rollover",
    stepper = @`<span class="b3c-list-meta">Fund 11/29 Fees and Fund 25 Cafeteria · <b>${schoolName}</b></span>`,
    pivots = @`
        @template.layout.pivot(label = "Rollover runs", href = "/fees/rollover", current = true)
        @if (!dashboard.recentRuns().isEmpty())
            @template.layout.pivot(label = "Latest run", href = "/fees/rollover/" + dashboard.recentRuns().getFirst().id(), current = false)
            @template.layout.pivot(label = "Graduating queue", href = "/fees/rollover/" + dashboard.recentRuns().getFirst().id() + "/graduating", current = false)
        @endif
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

            <dl class="b3c-figures" aria-label="Financial rollover overview">
                <div class="fr-fig--accent">
                    <dt>Total runs</dt>
                    <dd class="b3c-num">${dashboard.recentRuns().size()}</dd>
                </div>
                <div class="fr-fig--ok">
                    <dt>Executed runs</dt>
                    <dd class="b3c-num">${finalExecutedCount}</dd>
                </div>
                <div class="fr-fig--indigo">
                    <dt>Pending previews</dt>
                    <dd class="b3c-num">${finalPreviewCount}</dd>
                </div>
                <div class="${finalLatestGradQueue > 0 ? "fr-fig--warn" : "fr-fig--slate"}">
                    <dt>Latest graduating queue</dt>
                    <dd class="b3c-num">${finalLatestGradQueue}</dd>
                </div>
            </dl>

            <section class="b3c-box">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title">Start Dry-Run Balance Rollover Preview</h2>
                    <span class="b3c-box__meta">Read-only calculation · Strict Fund 11/29 vs. Fund 25 isolation</span>
                </div>
                <form class="fr-form-grid" method="post" action="/fees/rollover/preview">
                    @template.layout.csrf()
                    <div class="app-field">
                        <label class="app-field__label" for="fr-source-year">Source school year</label>
                        <select class="app-field__select" id="fr-source-year" name="sourceSchoolYearId" required>
                            <option value="">Select source year</option>
                            @for (SchoolYearOption sy : dashboard.schoolYears())
                                <option value="${sy.id()}" selected="${finalDefaultSourceId != null && finalDefaultSourceId.longValue() == sy.id()}">${sy.name()}@if (sy.current()) (Current)@endif</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="fr-target-year">Target school year</label>
                        <select class="app-field__select" id="fr-target-year" name="targetSchoolYearId" required>
                            <option value="">Select target year</option>
                            @for (SchoolYearOption sy : dashboard.schoolYears())
                                <option value="${sy.id()}" selected="${finalDefaultTargetId != null && finalDefaultTargetId.longValue() == sy.id()}">${sy.name()}@if (sy.current()) (Current)@endif</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="fr-scope">Ledger scope</label>
                        <select class="app-field__select" id="fr-scope" name="scope">
                            <option value="both">Both — Fees (Fund 11/29) and Cafeteria (Fund 25)</option>
                            <option value="fees">Fees only (Fund 11 / Fund 29)</option>
                            <option value="cafeteria">Cafeteria only (Fund 25)</option>
                        </select>
                        <p class="fr-hint">Fee and cafeteria balances remain strictly isolated in separate funds and ledgers.</p>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="fr-enr-run">Linked enrollment rollover run (optional)</label>
                        <select class="app-field__select" id="fr-enr-run" name="enrollmentRolloverRunId">
                            <option value="">Auto-detect from grade 12 and enrollment status</option>
                            @for (EnrollmentRolloverRunOption er : dashboard.enrollmentRuns())
                                <option value="${er.id()}">Run #${er.id()} · ${er.sourceYearName()} to ${er.targetYearName()} (${er.status()}, ${er.totalStudents()} students)</option>
                            @endfor
                        </select>
                        <p class="fr-hint">Uses registrar promote, retain, graduate, and transfer-out decisions when linked.</p>
                    </div>
                    <div class="fr-form-actions">
                        <button type="submit" class="app-button app-button--main">Calculate Dry-Run Preview</button>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title">Rollover Run History</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${dashboard.recentRuns().size()}</span> run(s)</span>
                </div>
                @if (dashboard.recentRuns().isEmpty())
                    <p class="b3c-box__empty">No financial rollover runs have been created yet. Start a dry-run preview above.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Financial rollover run history">
                        <table class="b3c-table-wide fr-stack">
                            <caption class="b3c-sr-only">Financial rollover runs</caption>
                            <thead>
                            <tr>
                                <th scope="col">Run</th>
                                <th scope="col">Years</th>
                                <th scope="col">Scope</th>
                                <th scope="col">Status</th>
                                <th scope="col" class="b3c-table-wide__num">Carry-Forward</th>
                                <th scope="col" class="b3c-table-wide__num">Fund 11/29 Net</th>
                                <th scope="col" class="b3c-table-wide__num">Fund 25 Net</th>
                                <th scope="col" class="b3c-table-wide__num">Graduating Queue</th>
                                <th scope="col">Created</th>
                                <th scope="col">Actions</th>
                            </tr>
                            </thead>
                            <tbody>
                            @for (RolloverRunSummary r : dashboard.recentRuns())
                                <tr>
                                    <td data-label="Run" class="b3c-num"><a href="/fees/rollover/${r.id()}">#${r.id()}</a></td>
                                    <td data-label="Years">${r.sourceYearName()} to ${r.targetYearName()}</td>
                                    <td data-label="Scope">${FinancialRolloverController.scopeLabel(r.scope())}</td>
                                    <td data-label="Status">
                                        <span class="fr-chip ${FinancialRolloverController.statusChipClass(r.status())}">${FinancialRolloverController.statusLabel(r.status())}</span>
                                    </td>
                                    <td data-label="Carry-Forward" class="b3c-table-wide__num b3c-num">${r.carryForwardCount()}</td>
                                    <td data-label="Fund 11/29 Net" class="b3c-table-wide__num b3c-num">${FinancialRolloverModels.formatCentsUsd(r.feeCarryForwardCents())}</td>
                                    <td data-label="Fund 25 Net" class="b3c-table-wide__num b3c-num">${FinancialRolloverModels.formatCentsUsd(r.cafeteriaCarryForwardCents())}</td>
                                    <td data-label="Graduating Queue" class="b3c-table-wide__num b3c-num">${r.graduatingQueueCount()}</td>
                                    <td data-label="Created" class="b3c-num">${FinancialRolloverController.formatInstantUtc(r.createdAt())}</td>
                                    <td data-label="Actions" class="b3c-table-wide__actions">
                                        <a class="app-button app-button--text" href="/fees/rollover/${r.id()}">Open</a>
                                        <a class="app-button app-button--text" href="/fees/rollover/${r.id()}/graduating">Graduating</a>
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
