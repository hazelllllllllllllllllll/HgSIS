@import java.util.List
@import org.hydrogen.domain.migration.MigrationModels.AppliedKeyEntry
@import org.hydrogen.domain.migration.MigrationModels.CutoverBatchDetail
@import org.hydrogen.domain.migration.MigrationModels.CutoverBatchSummary
@import org.hydrogen.domain.migration.MigrationModels.StagedRowView
@import org.hydrogen.web.migration.HistoricalMigrationController
@import org.hydrogen.web.migration.HistoricalMigrationController.FindingView
@import org.hydrogen.web.migration.HistoricalMigrationController.SuppressedFindingView
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param CutoverBatchDetail detail
@param List<FindingView> findings
@param List<SuppressedFindingView> suppressedFindings
@param String notice = null
@param String error = null
!{
    CutoverBatchSummary batch = detail.batch();
    List<StagedRowView> rows = detail.rows();
    List<AppliedKeyEntry> appliedKeys = detail.appliedKeys();
}

@template.layout.b3c_shell(
    pageTitle = "Migration Batch " + batch.batchCode(),
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Historical Migration",
    heading = "Historical Cutover Batch Review",
    extraCss = extraCss,
    stepper = @``,
    pivots = @``,
    headerActions = @`
        <a class="app-button app-button--standard" href="/district/migration">@template.layout.icon(name = "arrow_back")Cutover Workbench</a>
        <a class="app-button app-button--standard" href="/district/migration/batches/${batch.id()}/reconciliation.json">@template.layout.icon(name = "download")Download Reconciliation JSON</a>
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

        <dl class="b3c-figures">
            <div class="hmig-fig--accent">
                <dt>Total Rows</dt>
                <dd class="b3c-num">${batch.totalRows()}</dd>
            </div>
            <div class="hmig-fig--ok">
                <dt>Valid Rows</dt>
                <dd class="b3c-num">${batch.validRows()}</dd>
            </div>
            <div class="${batch.warningRows() > 0 ? "hmig-fig--warn" : "hmig-fig--neutral"}">
                <dt>Warnings</dt>
                <dd class="b3c-num">${batch.warningRows()}</dd>
            </div>
            <div class="${batch.errorRows() > 0 ? "hmig-fig--danger" : "hmig-fig--ok"}">
                <dt>Blocking Errors</dt>
                <dd class="b3c-num">${batch.errorRows()}</dd>
            </div>
            <div class="hmig-fig--neutral">
                <dt>Applied (Ins / Upd / Skip)</dt>
                <dd class="b3c-num">${batch.appliedInserts()} / ${batch.appliedUpdates()} / ${batch.appliedSkips()}</dd>
            </div>
        </dl>

        <section class="b3c-box" aria-labelledby="hmig-meta-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="hmig-meta-title">${HistoricalMigrationController.domainDisplayName(batch)} · <span class="hmig-code">${batch.batchCode()}</span></h2>
                <span class="b3c-chip ${HistoricalMigrationController.statusChipClass(batch.status())}">${HistoricalMigrationController.formatBatchStatus(batch.status())}</span>
            </div>

            <dl class="hmig-meta-grid">
                <div>
                    <dt>Domain Code</dt>
                    <dd><span class="hmig-code">${HistoricalMigrationController.domainCode(batch)}</span></dd>
                </div>
                <div>
                    <dt>Primary Target Table</dt>
                    <dd><span class="hmig-code">${HistoricalMigrationController.domainTargetTable(batch)}</span></dd>
                </div>
                <div>
                    <dt>Source File</dt>
                    <dd><span class="hmig-code">${batch.sourceFileName()}</span></dd>
                </div>
                <div>
                    <dt>Staged / Committed / Rolled Back</dt>
                    <dd>
                        ${HistoricalMigrationController.formatTimestamp(batch.createdAt())}
                        @if (batch.committedAt() != null) · Committed ${HistoricalMigrationController.formatTimestamp(batch.committedAt())}@endif
                        @if (batch.rolledBackAt() != null) · Rolled Back ${HistoricalMigrationController.formatTimestamp(batch.rolledBackAt())}@endif
                    </dd>
                </div>
                <div class="hmig-meta-wide">
                    <dt>Source SHA-256</dt>
                    <dd><span class="hmig-digest">${batch.sourceSha256()}</span></dd>
                </div>
                <div class="hmig-meta-wide">
                    <dt>Canonical Digest SHA-256</dt>
                    <dd><span class="hmig-digest">${batch.canonicalDigestSha256()}</span></dd>
                </div>
            </dl>

            <div class="hmig-actions hmig-actions--split">
                <div class="hmig-actions__group">
                    <a class="app-button app-button--standard" href="/district/migration/batches/${batch.id()}/reconciliation.json">@template.layout.icon(name = "download")Download Reconciliation JSON</a>
                </div>
                <div class="hmig-actions__group">
                    @if (batch.canCommit())
                        <form method="post" action="/district/migration/batches/${batch.id()}/commit" class="hmig-inline-form">
                            @template.layout.csrf()
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "check")Commit Batch Atomically</button>
                        </form>
                    @endif
                    @if (batch.canRollback())
                        <form method="post" action="/district/migration/batches/${batch.id()}/rollback" class="hmig-inline-form">
                            @template.layout.csrf()
                            <button type="submit" class="app-button app-button--danger">@template.layout.icon(name = "restore")Roll Back Batch</button>
                        </form>
                    @endif
                </div>
            </div>
        </section>

        <section class="b3c-box b3c-box--flush" aria-labelledby="hmig-findings-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="hmig-findings-title">PII-Free Validation Findings</h2>
                <span class="b3c-box__meta b3c-num">${findings.size()} finding(s)</span>
            </div>
            @if (findings.isEmpty())
                <p class="b3c-box__empty">Zero validation errors or warnings. Every row passed dry-run validation.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">PII-free dry-run validation findings</caption>
                        <thead>
                            <tr>
                                <th scope="col">Line</th>
                                <th scope="col">Severity</th>
                                <th scope="col">Code</th>
                                <th scope="col">Field</th>
                                <th scope="col">Message</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (FindingView f : findings)
                                !{
                                    boolean isWarn = "WARNING".equalsIgnoreCase(f.severity());
                                }
                                <tr>
                                    <td class="b3c-num">${f.lineNumber()}</td>
                                    <td><span class="b3c-chip ${isWarn ? "b3c-chip--warn" : "b3c-chip--alert"}">${f.severity()}</span></td>
                                    <td><span class="hmig-code">${f.code()}</span></td>
                                    <td><span class="hmig-code">${f.field().isEmpty() ? "—" : f.field()}</span></td>
                                    <td>${f.message()}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
            @if (!suppressedFindings.isEmpty())
                <div class="hmig-suppressed">
                    <p class="hmig-suppressed__title">Additional Findings Omitted by Memory Cap</p>
                    <ul class="hmig-suppressed__list">
                        @for (SuppressedFindingView s : suppressedFindings)
                            <li><span class="hmig-code">${s.severity()} ${s.code()}</span>: ${s.count()} additional occurrence(s)</li>
                        @endfor
                    </ul>
                </div>
            @endif
        </section>

        <section class="b3c-box b3c-box--flush" aria-labelledby="hmig-rows-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="hmig-rows-title">Staged Rows</h2>
                <span class="b3c-box__meta b3c-num">Showing ${rows.size()} of ${detail.totalStagedRows()} row(s)</span>
            </div>
            @if (rows.isEmpty())
                <p class="b3c-box__empty">No data rows were staged for this batch.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Staged CSV rows for cutover batch</caption>
                        <thead>
                            <tr>
                                <th scope="col">Line</th>
                                <th scope="col">Student SIS ID</th>
                                <th scope="col">Natural Key Hash</th>
                                <th scope="col">Validation</th>
                                <th scope="col">Finding</th>
                                <th scope="col">Action</th>
                                <th scope="col">Target Record</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (StagedRowView r : rows)
                                !{
                                    String valChip = "valid".equalsIgnoreCase(r.validationStatus())
                                            ? "b3c-chip--ok"
                                            : ("warning".equalsIgnoreCase(r.validationStatus()) ? "b3c-chip--warn" : "b3c-chip--alert");
                                }
                                <tr>
                                    <td class="b3c-num">${r.sourceLine()}</td>
                                    <td>
                                        @if (r.studentSisId() != null && !r.studentSisId().isBlank())
                                            <span class="hmig-code" data-pii-blur="true">${r.studentSisId()}</span>
                                        @else
                                            <span class="b3c-quiet">—</span>
                                        @endif
                                    </td>
                                    <td><span class="hmig-code">${HistoricalMigrationController.shortDigest(r.naturalKeyHash())}</span></td>
                                    <td><span class="b3c-chip ${valChip}">${r.validationStatus()}</span></td>
                                    <td>
                                        @if (r.findingCode() != null && !r.findingCode().isBlank())
                                            <span class="hmig-code">${r.findingCode()}</span>
                                            @if (r.findingMessage() != null && !r.findingMessage().isBlank())
                                                <span class="hmig-row-msg"> — ${r.findingMessage()}</span>
                                            @endif
                                        @else
                                            <span class="b3c-quiet">—</span>
                                        @endif
                                    </td>
                                    <td>${HistoricalMigrationController.formatActionTaken(r.actionTaken())}</td>
                                    <td>
                                        @if (r.targetTable() != null && r.targetRecordId() != null)
                                            <span class="hmig-code">${r.targetTable()}#${r.targetRecordId()}</span>
                                        @else
                                            <span class="b3c-quiet">—</span>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        @if (!appliedKeys.isEmpty())
            <section class="b3c-box b3c-box--flush" aria-labelledby="hmig-ledger-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="hmig-ledger-title">Rollback Ledger (Applied Keys)</h2>
                    <span class="b3c-box__meta b3c-num">${appliedKeys.size()} key(s)</span>
                </div>
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Ordered rollback ledger keys recorded during batch commit</caption>
                        <thead>
                            <tr>
                                <th scope="col">Order</th>
                                <th scope="col">Operation</th>
                                <th scope="col">Target Table</th>
                                <th scope="col">Target Record ID</th>
                                <th scope="col">Prior Snapshot</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (AppliedKeyEntry k : appliedKeys)
                                <tr>
                                    <td class="b3c-num">${k.appliedOrder()}</td>
                                    <td><span class="b3c-chip ${k.isInsert() ? "b3c-chip--ok" : "b3c-chip--info"}">${k.operation()}</span></td>
                                    <td><span class="hmig-code">${k.targetTable()}</span></td>
                                    <td class="b3c-num">${k.targetRecordId()}</td>
                                    <td>${k.priorSnapshotJson() != null && !k.priorSnapshotJson().isBlank() ? "Captured" : "New row"}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            </section>
        @endif
    </div>
    `
)
