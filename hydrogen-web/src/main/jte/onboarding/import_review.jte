@import org.hydrogen.domain.onboarding.LegacyImportModels.ImportErrorRow
@import org.hydrogen.domain.onboarding.LegacyImportModels.ImportJobDetail
@import org.hydrogen.domain.onboarding.LegacyImportModels.ImportJobSummary
@import org.hydrogen.web.onboarding.LegacyImportController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param ImportJobDetail job
@param String notice = null
@param String error = null
!{
    ImportJobSummary summary = job.summary();
    String statusLower = summary.status() == null ? "" : summary.status().toLowerCase(java.util.Locale.ROOT);
    boolean isStaged = "staged".equals(statusLower);
    boolean isCommitted = "committed".equals(statusLower);
    boolean isDiscarded = "discarded".equals(statusLower);
    boolean canAdjustMapping = summary.kind().isCsvKind() && !isCommitted && !isDiscarded;
    String statusChipClass = isCommitted ? "b3c-chip--ok" : (isStaged ? "b3c-chip--info" : ("mapping".equals(statusLower) ? "b3c-chip--warn" : ""));
}

@template.layout.b3c_shell(
    pageTitle = "Import Dry-Run Review",
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Legacy Data Import",
    heading = "Dry-Run Diff Preview & Commit",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.onboarding.pivots(activeTab = "import")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/district/onboarding/import">@template.layout.icon(name = "arrow_back")Import Hub</a>
        <a class="app-button app-button--standard" href="/district/onboarding">@template.layout.icon(name = "task_alt")Launch Checklist</a>
    `,
    main = @`
    <div class="onb-page">
        @if (notice != null && !notice.isBlank())
            <div class="onb-banner onb-banner--ok" role="status">
                <div class="onb-banner__body">
                    @template.layout.icon(name = "check")
                    <div><p class="onb-banner__title">${notice}</p></div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="onb-banner onb-banner--danger" role="alert">
                <div class="onb-banner__body">
                    @template.layout.icon(name = "warning")
                    <div><p class="onb-banner__title">${error}</p></div>
                </div>
            </div>
        @endif

        <dl class="b3c-figures">
            <div class="onb-fig--ok">
                <dt>Will Create</dt>
                <dd class="b3c-num">${summary.createCount()}</dd>
            </div>
            <div class="onb-fig--accent">
                <dt>Will Update</dt>
                <dd class="b3c-num">${summary.updateCount()}</dd>
            </div>
            <div class="onb-fig--neutral">
                <dt>Unchanged / Skipped</dt>
                <dd class="b3c-num">${summary.skipCount()}</dd>
            </div>
            <div class="${summary.errorCount() > 0 ? "onb-fig--danger" : "onb-fig--ok"}">
                <dt>Errors / Warnings</dt>
                <dd class="b3c-num">${summary.errorCount()}</dd>
            </div>
        </dl>

        <section class="b3c-box" aria-labelledby="onb-review-summary-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="onb-review-summary-title">${summary.kind().displayLabel()} · <span class="onb-code">${summary.fileName()}</span></h2>
                <div class="onb-stage-head__right">
                    <span class="b3c-box__meta b3c-num">Job #${summary.id()} · ${summary.totalRows()} total row(s)</span>
                    <span class="b3c-chip ${statusChipClass}">${LegacyImportController.formatJobStatus(summary.status())}</span>
                </div>
            </div>

            <div class="onb-stack">
                @if (!job.entityBreakdown().isEmpty())
                    <div class="onb-breakdown" aria-label="Entity breakdown">
                        @for (var entry : job.entityBreakdown().entrySet())
                            <span class="onb-pill onb-pill--accent">${entry.getKey()}: ${entry.getValue()}</span>
                        @endfor
                    </div>
                @endif

                <p class="onb-field__hint">
                    Staged ${LegacyImportController.formatTimestamp(summary.createdAt())}
                    @if (summary.committedAt() != null) · Committed ${LegacyImportController.formatTimestamp(summary.committedAt())}@endif
                </p>

                <div class="onb-actions">
                    <div class="onb-actions__group">
                        @if (canAdjustMapping)
                            <a class="app-button app-button--standard" href="/district/onboarding/import/${summary.id()}/map">@template.layout.icon(name = "tune")Adjust Mapping</a>
                        @endif
                        @if (summary.errorCount() > 0 || !job.errors().isEmpty())
                            <a class="app-button app-button--standard" href="/district/onboarding/import/${summary.id()}/errors.csv">@template.layout.icon(name = "download")Download Error CSV</a>
                        @endif
                    </div>

                    <div class="onb-actions__group">
                        @if (isStaged)
                            <form method="post" action="/district/onboarding/import/${summary.id()}/discard" class="onb-inline-form">
                                @template.layout.csrf()
                                <button type="submit" class="app-button app-button--danger">@template.layout.icon(name = "delete")Discard Staging</button>
                            </form>
                            <form method="post" action="/district/onboarding/import/${summary.id()}/commit" class="onb-inline-form">
                                @template.layout.csrf()
                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "check")Commit Valid Rows</button>
                            </form>
                        @endif
                    </div>
                </div>
            </div>
        </section>

        <section class="b3c-box b3c-box--flush" aria-labelledby="onb-errors-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="onb-errors-title">Row-Level Validation Findings</h2>
                <span class="b3c-box__meta b3c-num">${job.errors().size()} finding(s)</span>
            </div>
            @if (job.errors().isEmpty())
                <p class="b3c-box__empty">No validation errors or warnings found. Every staged row passed validation.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Import validation findings</caption>
                        <thead>
                            <tr>
                                <th scope="col">Source File</th>
                                <th scope="col">Row</th>
                                <th scope="col">Severity</th>
                                <th scope="col">Field</th>
                                <th scope="col">Message</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (ImportErrorRow err : job.errors())
                                !{
                                    boolean isWarn = "warning".equalsIgnoreCase(err.severity()) || "warn".equalsIgnoreCase(err.severity());
                                }
                                <tr>
                                    <td><span class="onb-code">${err.sourceFile() != null && !err.sourceFile().isBlank() ? err.sourceFile() : summary.fileName()}</span></td>
                                    <td class="b3c-num">${err.rowNumber() > 0 ? String.valueOf(err.rowNumber()) : "—"}</td>
                                    <td>
                                        <span class="b3c-chip ${isWarn ? "b3c-chip--warn" : "b3c-chip--alert"}">${err.severity() != null && !err.severity().isBlank() ? err.severity() : "error"}</span>
                                    </td>
                                    <td><span class="onb-code">${err.fieldName() != null && !err.fieldName().isBlank() ? err.fieldName() : "—"}</span></td>
                                    <td>${err.message()}</td>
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
