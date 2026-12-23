@import java.util.List
@import org.hydrogen.domain.migration.MigrationModels.CutoverBatchSummary
@import org.hydrogen.web.migration.HistoricalMigrationController
@import org.hydrogen.web.migration.HistoricalMigrationController.DomainOption
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param List<DomainOption> allDomains
@param List<DomainOption> enabledDomains
@param String selectedDomainFilter
@param List<CutoverBatchSummary> recentBatches
@param String notice = null
@param String error = null

@template.layout.district_admin_shell(
    pageTitle = "Historical Migration Cutover",
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Historical Migration",
    activeSection = "migration",
    heading = "Historical Migration Cutover Workbench",
    extraCss = extraCss,
    stepper = @``,
    headerActions = @`
        <a class="app-button app-button--standard" href="/district/migration">@template.layout.icon(name = "history")Refresh Batches</a>
    `,
    main = @`
    <div class="hmig-page">
        @if (notice != null && !notice.isBlank())
            <div class="hmig-banner hmig-banner--ok" role="status">
                <div class="hmig-banner__body">
                    @template.layout.icon(name = "check")
                    <div><p class="hmig-banner__title">${notice}</p></div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="hmig-banner hmig-banner--danger" role="alert">
                <div class="hmig-banner__body">
                    @template.layout.icon(name = "warning")
                    <div><p class="hmig-banner__title">${error}</p></div>
                </div>
            </div>
        @endif

        <div class="hmig-grid">
            <section class="b3c-box" aria-labelledby="hmig-upload-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="hmig-upload-title">Stage &amp; Dry-Run Historical CSV</h2>
                    <span class="b3c-chip b3c-chip--info">SHA-256 Verified</span>
                </div>
                <p class="hmig-lead">Upload a prior SIS CSV export to run fail-closed structural, vocabulary, decimal precision, and Tier-3 clinical-note refusal checks before committing. Re-uploading an identical committed file is an idempotent no-op.</p>
                <form method="post" action="/district/migration/stage" enctype="multipart/form-data" class="hmig-form">
                    @template.layout.csrf()
                    <label class="hmig-field" for="hmig-domain-select">
                        <span class="hmig-field__label">Historical Domain</span>
                        <select id="hmig-domain-select" class="hmig-select" name="domain" required>
                            @for (DomainOption opt : enabledDomains)
                                <option value="${opt.code()}" selected="${opt.code().equals(selectedDomainFilter)}">${opt.displayName()} (${opt.code()})</option>
                            @endfor
                        </select>
                    </label>
                    <label class="hmig-field" for="hmig-csv-file">
                        <span class="hmig-field__label">Historical CSV File</span>
                        <input id="hmig-csv-file" class="hmig-file-input" type="file" name="file" accept=".csv,text/csv" required>
                    </label>
                    <div class="hmig-actions">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "upload_file")Stage &amp; Dry-Run Validate</button>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="hmig-domains-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="hmig-domains-title">Supported Historical Domains</h2>
                    <span class="b3c-box__meta b3c-num">${enabledDomains.size()} active / ${allDomains.size()} total</span>
                </div>
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Historical migration domains and destination tables</caption>
                        <thead>
                            <tr>
                                <th scope="col">Domain</th>
                                <th scope="col">Code</th>
                                <th scope="col">Primary Target Table</th>
                                <th scope="col">Loader</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (DomainOption d : allDomains)
                                <tr>
                                    <td>${d.displayName()}</td>
                                    <td><span class="hmig-code">${d.code()}</span></td>
                                    <td><span class="hmig-code">${d.primaryTargetTable()}</span></td>
                                    <td>
                                        @if (d.enabled())
                                            <span class="b3c-chip b3c-chip--ok">Active</span>
                                        @else
                                            <span class="b3c-chip">Pending</span>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            </section>
        </div>

        <section class="b3c-box b3c-box--flush" aria-labelledby="hmig-batches-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="hmig-batches-title">Recent Cutover Batches</h2>
                <span class="b3c-box__meta b3c-num">${recentBatches.size()} batch(es)</span>
            </div>
            @if (recentBatches.isEmpty())
                <p class="b3c-box__empty">No historical migration batches have been staged yet. Upload a CSV export above to start a dry-run.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Recent historical migration cutover batches</caption>
                        <thead>
                            <tr>
                                <th scope="col">Batch Code</th>
                                <th scope="col">Domain</th>
                                <th scope="col">Source File</th>
                                <th scope="col">Status</th>
                                <th scope="col">Rows (Total / Valid / Warn / Err)</th>
                                <th scope="col">Applied (Ins / Upd / Skip)</th>
                                <th scope="col">Staged</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (CutoverBatchSummary b : recentBatches)
                                <tr>
                                    <td><a class="hmig-link hmig-code" href="/district/migration/batches/${b.id()}">${b.batchCode()}</a></td>
                                    <td>${HistoricalMigrationController.domainDisplayName(b)}</td>
                                    <td><span class="hmig-code">${b.sourceFileName()}</span></td>
                                    <td><span class="b3c-chip ${HistoricalMigrationController.statusChipClass(b.status())}">${HistoricalMigrationController.formatBatchStatus(b.status())}</span></td>
                                    <td class="b3c-num">${b.totalRows()} / ${b.validRows()} / ${b.warningRows()} / ${b.errorRows()}</td>
                                    <td class="b3c-num">${b.appliedInserts()} / ${b.appliedUpdates()} / ${b.appliedSkips()}</td>
                                    <td>${HistoricalMigrationController.formatTimestamp(b.createdAt())}</td>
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
