@import java.math.BigDecimal
@import java.time.LocalDate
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
@param List<GlSummaryRow> summaryRows
@param List<GlExportBatchSummary> batches
@param LocalDate periodStart
@param LocalDate periodEnd
@param BigDecimal fund11Total
@param BigDecimal fund29Total
@param int unexportedLines
@template.layout.b3c_shell(
    pageTitle = "GL and reports",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "GL and reports",
    stepper = @`<span class="b3c-list-meta">Michigan MPSAM (Bulletin 1022) · Fund 11 and Fund 29 · <b>${schoolName}</b></span>`,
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

            <dl class="b3c-figures" aria-label="MPSAM totals">
                <div>
                    <dt>Fund 11 debits</dt>
                    <dd class="b3c-num">${FeeModels.formatUsd(fund11Total)}</dd>
                </div>
                <div>
                    <dt>Fund 29 debits</dt>
                    <dd class="b3c-num">${FeeModels.formatUsd(fund29Total)}</dd>
                </div>
                <div class="${unexportedLines > 0 ? "fee-fig--warn" : "fee-fig--ok"}">
                    <dt>Unexported lines</dt>
                    <dd class="b3c-num">${unexportedLines}</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/fees/gl">
                <div class="app-field">
                    <label class="app-field__label" for="gl-school">School</label>
                    <select class="app-field__select" id="gl-school" name="schoolId">
                        <option value="">All schools</option>
                        @for (var sc : schools)
                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="gl-start">Period start</label>
                    <input class="app-field__input b3c-num" id="gl-start" name="periodStart" type="date" value="${periodStart.toString()}">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="gl-end">Period end</label>
                    <input class="app-field__input b3c-num" id="gl-end" name="periodEnd" type="date" value="${periodEnd.toString()}">
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            <div class="b3c-cols">
                <div class="fee-page">
                    <section class="b3c-box b3c-box--flush">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title">MPSAM journal summary</h2>
                            <span class="b3c-box__meta">PII-free balanced summary</span>
                        </div>
                        @if (summaryRows.isEmpty())
                            <p class="b3c-box__empty">No GL journal lines posted in this date range.</p>
                        @else
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="GL summary">
                                <table class="b3c-table-wide fee-stack">
                                    <caption class="b3c-sr-only">General ledger journal summary</caption>
                                    <thead>
                                    <tr>
                                        <th scope="col">Fund</th>
                                        <th scope="col">GL account</th>
                                        <th scope="col">Lines</th>
                                        <th scope="col">Debits</th>
                                        <th scope="col">Credits</th>
                                        <th scope="col">Exported</th>
                                    </tr>
                                    </thead>
                                    <tbody>
                                    @for (var r : summaryRows)
                                        <tr>
                                            <td data-label="Fund" class="b3c-num">Fund ${r.fundCode()}</td>
                                            <td data-label="GL account" class="b3c-num">${r.glAccountString()}</td>
                                            <td data-label="Lines" class="b3c-table-wide__num b3c-num">${r.lineCount()}</td>
                                            <td data-label="Debits" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(r.totalDebits())}</td>
                                            <td data-label="Credits" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(r.totalCredits())}</td>
                                            <td data-label="Exported">
                                                @if (r.exported())
                                                    <span class="b3c-chip b3c-chip--ok">Exported</span>
                                                @else
                                                    <span class="b3c-chip b3c-chip--warn">Unexported</span>
                                                @endif
                                            </td>
                                        </tr>
                                    @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>

                    <section class="b3c-box b3c-box--flush">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title">Export batch history</h2>
                            <span class="b3c-box__meta"><span class="b3c-num">${batches.size()}</span> batch(es)</span>
                        </div>
                        @if (batches.isEmpty())
                            <p class="b3c-box__empty">No GL export batches created yet.</p>
                        @else
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="GL export batches">
                                <table class="b3c-table-wide fee-stack">
                                    <caption class="b3c-sr-only">General ledger export batches</caption>
                                    <thead>
                                    <tr>
                                        <th scope="col">Batch</th>
                                        <th scope="col">Format</th>
                                        <th scope="col">Period</th>
                                        <th scope="col">Lines</th>
                                        <th scope="col">Balanced total</th>
                                    </tr>
                                    </thead>
                                    <tbody>
                                    @for (var b : batches)
                                        <tr>
                                            <td data-label="Batch" class="b3c-num">${b.batchNumber()}</td>
                                            <td data-label="Format">${b.exportFormat()}</td>
                                            <td data-label="Period" class="b3c-num">${b.periodStart().toString()} to ${b.periodEnd().toString()}</td>
                                            <td data-label="Lines" class="b3c-table-wide__num b3c-num">${b.lineCount()}</td>
                                            <td data-label="Balanced total" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(b.totalDebits())}</td>
                                        </tr>
                                    @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>
                </div>

                <section class="b3c-box">
                    <div class="b3c-box__head"><h2 class="b3c-box__title">Export watermarked batch</h2></div>
                    <form method="post" action="/fees/gl/export">
                        @template.layout.csrf()
                        @if (selectedSchoolId != null)
                            <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                        @endif
                        <input type="hidden" name="periodStart" value="${periodStart.toString()}">
                        <input type="hidden" name="periodEnd" value="${periodEnd.toString()}">
                        <div class="app-field">
                            <label class="app-field__label" for="gl-fmt">ERP CSV format</label>
                            <select class="app-field__select" id="gl-fmt" name="exportFormat">
                                <option value="mpsam-standard-v1">MPSAM Balanced CSV</option>
                                <option value="munis-v1">Munis ERP CSV</option>
                                <option value="bsa-v1">BS&amp;A ERP CSV</option>
                                <option value="smart-v1">SMART ERP CSV</option>
                                <option value="sds-v1">SDS ERP CSV</option>
                            </select>
                        </div>
                        <p class="b3c-quiet">Every exported journal line is watermarked in the batch bridge so lines never double-post.</p>
                        <div class="fee-form-actions">
                            <button type="submit" class="app-button app-button--main">Generate GL CSV batch</button>
                        </div>
                    </form>
                </section>
            </div>
        </div>
    `
)
