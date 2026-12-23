@import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiDashboardSnapshot
@import org.hydrogen.domain.cepi.CepiWorkbenchModels.CollectionRunDetail
@import org.hydrogen.domain.cepi.CepiWorkbenchModels.CollectionRunSummary
@import org.hydrogen.domain.cepi.CepiWorkbenchModels.PriorRunDiffSummary
@import org.hydrogen.domain.cepi.CepiWorkbenchModels.ValidationIssueView
@import org.hydrogen.web.cepi.CepiWorkbenchController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param CepiDashboardSnapshot snapshot
@param String notice = null
@param String error = null
!{
    CollectionRunDetail selected = snapshot.selectedRun();
    CollectionRunSummary selectedRun = selected != null ? selected.run() : null;
    String errorTileClass = snapshot.openErrorsLatest() > 0 ? "cepi-fig--danger" : "cepi-fig--ok";
    String queueTileClass = (snapshot.missingUicCount() > 0 || snapshot.activeSection25eCount() > 0)
            ? "cepi-fig--warn"
            : "cepi-fig--neutral";
}

@template.layout.b3c_shell(
    pageTitle = "CEPI State Reporting",
    districtName = districtName,
    schoolName = CepiWorkbenchController.schoolContextLabel(snapshot),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "CEPI State Reporting",
    heading = "Michigan CEPI State Reporting Workbench",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.cepi.pivots(activeTab = "collections")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/state-reporting/cepi/uic">@template.layout.icon(name = "badge")UIC Resolution</a>
        @if (snapshot.canManage())
            <a class="app-button app-button--main" href="#generate-collection">@template.layout.icon(name = "play_arrow")Generate Collection</a>
        @endif
    `,
    main = @`
    <div class="cepi-page">
        @if (notice != null && !notice.isBlank())
            <div class="cepi-banner cepi-banner--ok" role="status" data-toast>
                <div class="cepi-banner__body">
                    @template.layout.icon(name = "check")
                    <div>
                        <p class="cepi-banner__title">${notice}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="cepi-banner cepi-banner--danger" role="alert">
                <div class="cepi-banner__body">
                    @template.layout.icon(name = "warning")
                    <div>
                        <p class="cepi-banner__title">${error}</p>
                    </div>
                </div>
            </div>
        @endif

        <dl class="b3c-figures">
            <div class="cepi-fig--accent">
                <dt>Collection Runs</dt>
                <dd class="b3c-num">${snapshot.totalRuns()} <small>SY ${snapshot.currentSchoolYearName() != null ? snapshot.currentSchoolYearName() : "Current"}</small></dd>
            </div>
            <div class="cepi-fig--indigo">
                <dt>Certified Runs</dt>
                <dd class="b3c-num">${snapshot.certifiedRuns()} <small>Locked for state upload</small></dd>
            </div>
            <div class="${errorTileClass}">
                <dt>Open Validation Errors</dt>
                <dd class="b3c-num">${snapshot.openErrorsLatest()} <small>Latest inspected run</small></dd>
            </div>
            <div class="${queueTileClass}">
                <dt>Missing UICs / Sec 25e</dt>
                <dd class="b3c-num">${snapshot.missingUicCount()} / ${snapshot.activeSection25eCount()} <small>${snapshot.missingUicCount()} UIC · ${snapshot.activeSection25eCount()} Sec 25e</small></dd>
            </div>
        </dl>

        @if (snapshot.canManage())
            <section class="b3c-box" id="generate-collection" aria-labelledby="cepi-generate-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cepi-generate-title">Generate &amp; Validate CEPI Collection</h2>
                    <span class="b3c-box__meta">District EEM: ${snapshot.districtEemCode() != null && !snapshot.districtEemCode().isBlank() ? snapshot.districtEemCode() : "Not configured"}</span>
                </div>
                <form method="post" action="/state-reporting/cepi/runs" class="cepi-stack">
                    @template.layout.csrf()
                    <div class="cepi-form-grid">
                        <label class="cepi-field">
                            <span class="cepi-field__label">CEPI Collection</span>
                            <select class="cepi-select" name="collectionType" required>
                                <option value="fall_general">Fall General (MSDS)</option>
                                <option value="spring_general">Spring General (MSDS)</option>
                                <option value="eoy_general">End-of-Year General (MSDS)</option>
                                <option value="early_roster">Early Roster (MSDS)</option>
                                <option value="srm">Student Record Maintenance (SRM)</option>
                                <option value="tsdl">Teacher-Student Data Link (TSDL)</option>
                                <option value="early_childhood">Early Childhood</option>
                                <option value="gad">Graduation &amp; Dropout (GAD)</option>
                                <option value="rep">Registry of Educational Personnel (REP)</option>
                                <option value="rep_fall">REP Fall Collection</option>
                                <option value="rep_eoy">REP End-of-Year Collection</option>
                                <option value="cteis">CTEIS (Career &amp; Technical Education)</option>
                            </select>
                            <span class="cepi-field__hint">Builds SY 2026-27 Michigan CEPI XML, runs pre-flight XSD validation, and computes a SHA-256 fingerprint.</span>
                        </label>
                        <label class="cepi-field">
                            <span class="cepi-field__label">Run Notes (optional)</span>
                            <input class="cepi-input" type="text" name="notes" maxlength="300" placeholder="e.g. Pre-count audit pass before district certification">
                            <span class="cepi-field__hint">Recorded on the submission audit log for pupil accounting review.</span>
                        </label>
                    </div>
                    <div class="cepi-form-actions">
                        <span class="cepi-field__hint">Pre-flight errors block certification until fixed in source records; warnings may be resolved with an audit reason.</span>
                        <div class="cepi-form-actions__group">
                            <a class="app-button app-button--standard" href="/state-reporting/cepi/exports/rep-tab?collectionType=rep_fall">@template.layout.icon(name = "download")REP Fall Tab</a>
                            <a class="app-button app-button--standard" href="/state-reporting/cepi/exports/rep-tab?collectionType=rep_eoy">@template.layout.icon(name = "download")REP EOY Tab</a>
                            <a class="app-button app-button--standard" href="/state-reporting/cepi/exports/cteis.csv">@template.layout.icon(name = "download")CTEIS CSV</a>
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "play_arrow")Generate &amp; Validate Collection</button>
                        </div>
                    </div>
                </form>
            </section>
        @endif

        @if (selected != null && selectedRun != null)
            !{
                boolean isCertified = "certified".equalsIgnoreCase(selectedRun.status()) || selectedRun.certifiedAt() != null;
                String runStatusChip = isCertified
                        ? "b3c-chip--ok"
                        : (selectedRun.openErrorCount() > 0 ? "b3c-chip--alert" : "b3c-chip--info");
                String runStatusIcon = isCertified
                        ? "verified"
                        : (selectedRun.openErrorCount() > 0 ? "error" : "fact_check");
                PriorRunDiffSummary diff = selected.diffAgainstPrior();
            }
            <section class="b3c-box b3c-box--flush" aria-labelledby="cepi-inspector-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cepi-inspector-title">Run #${selectedRun.id()} · ${selectedRun.collectionLabel() != null && !selectedRun.collectionLabel().isBlank() ? selectedRun.collectionLabel() : selectedRun.collectionType()}</h2>
                    <span class="b3c-box__meta b3c-num">${selectedRun.recordCount()} ${selectedRun.recordCount() == 1 ? "record" : "records"} · ${selectedRun.openErrorCount()} open ${selectedRun.openErrorCount() == 1 ? "error" : "errors"} · ${selectedRun.openWarningCount()} open ${selectedRun.openWarningCount() == 1 ? "warning" : "warnings"}</span>
                </div>

                <div class="cepi-inspector-bar">
                    <div class="cepi-inspector-meta">
                        <span class="b3c-chip ${runStatusChip}">@template.layout.icon(name = runStatusIcon)${CepiWorkbenchController.formatStatusLabel(selectedRun.status())}</span>
                        @if (selectedRun.xmlVerified())
                            <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "verified")XML Verified</span>
                        @else
                            <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "warning")XML Unverified</span>
                        @endif
                        <span class="cepi-sha" title="${selectedRun.xmlSha256Hex() != null ? selectedRun.xmlSha256Hex() : ""}">
                            <span class="cepi-sha__label">SHA-256</span>
                            <span>${CepiWorkbenchController.shortSha256(selectedRun.xmlSha256Hex())}</span>
                        </span>
                        @if (isCertified)
                            <span class="cepi-cell-meta">@template.layout.icon(name = "lock")Certified by ${selectedRun.certifiedByName() != null ? selectedRun.certifiedByName() : "District Certifier"} · ${CepiWorkbenchController.formatTimestamp(selectedRun.certifiedAt())}</span>
                        @else
                            <span class="cepi-cell-meta">Generated ${CepiWorkbenchController.formatTimestamp(selectedRun.generatedAt())}@if (selectedRun.generatedByName() != null && !selectedRun.generatedByName().isBlank()) by ${selectedRun.generatedByName()}@endif</span>
                        @endif
                    </div>

                    <div class="cepi-inspector-actions">
                        <a class="app-button app-button--standard" href="/state-reporting/cepi/runs/${selectedRun.id()}/xml">@template.layout.icon(name = "download")Download XML</a>
                        @if (snapshot.canCertify() && selectedRun.openErrorCount() == 0 && !isCertified)
                            <form method="post" action="/state-reporting/cepi/runs/${selectedRun.id()}/certify" class="cepi-inline-form">
                                @template.layout.csrf()
                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "verified")Certify Submission</button>
                            </form>
                        @endif
                    </div>
                </div>

                @if (diff != null)
                    <div class="cepi-diff-strip">
                        <div class="cepi-diff-strip__row">
                            <span class="cepi-diff-strip__heading">
                                @template.layout.icon(name = "compare_arrows")
                                @if (diff.priorRunId() != null)
                                    Diff vs Prior Certified Run #${diff.priorRunId()} (${CepiWorkbenchController.formatTimestamp(diff.priorCertifiedAt())})
                                @else
                                    Diff vs Prior Certified Run (Initial Baseline)
                                @endif
                            </span>
                            <div class="cepi-diff-counts">
                                <span class="cepi-diff-pill cepi-diff-pill--add">+${diff.addedCount()} Added</span>
                                <span class="cepi-diff-pill cepi-diff-pill--rem">-${diff.removedCount()} Removed</span>
                                <span class="cepi-diff-pill cepi-diff-pill--chg">~${diff.changedCount()} Changed</span>
                            </div>
                        </div>
                        @if (diff.sampleChanges() != null && !diff.sampleChanges().isEmpty())
                            <ul class="cepi-diff-samples">
                                @for (String sample : diff.sampleChanges())
                                    <li data-pii-blur>${sample}</li>
                                @endfor
                            </ul>
                        @endif
                    </div>
                @endif

                @if (selected.issues() == null || selected.issues().isEmpty())
                    <p class="b3c-box__empty">Zero pre-flight validation findings. This collection passed all Michigan CEPI checks and is ready for XML download and certification.</p>
                @else
                    <div class="cepi-table-scroll">
                        <table class="b3c-table-wide cepi-table" data-no-row-select>
                            <caption class="b3c-sr-only">CEPI pre-flight validation findings</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Severity</th>
                                    <th scope="col">Rule Code</th>
                                    <th scope="col">Record</th>
                                    <th scope="col">Validation Finding</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (ValidationIssueView issue : selected.issues())
                                    !{
                                        boolean isError = "error".equalsIgnoreCase(issue.severity());
                                        String sevChipClass = isError ? "b3c-chip--alert" : "b3c-chip--warn";
                                        String sevIcon = isError ? "error" : "warning";
                                        String fixHref = CepiWorkbenchController.safeFixHref(issue.fixHref());
                                    }
                                    <tr>
                                        <td>
                                            <span class="b3c-chip ${sevChipClass}">@template.layout.icon(name = sevIcon)${isError ? "Error" : "Warning"}</span>
                                        </td>
                                        <td><code class="cepi-code">${issue.ruleCode()}</code></td>
                                        <th scope="row">
                                            <div class="cepi-cell-stack">
                                                <span class="cepi-cell-primary" data-pii-blur>${issue.entityLabel() != null && !issue.entityLabel().isBlank() ? issue.entityLabel() : "Record"}</span>
                                                <span class="cepi-cell-meta cepi-cell-meta--kind">${issue.entityKind() != null ? issue.entityKind() : "record"}</span>
                                            </div>
                                        </th>
                                        <td>
                                            <div class="cepi-cell-stack">
                                                <span>${issue.message()}</span>
                                                @if (issue.resolved() && issue.suppressionReason() != null && !issue.suppressionReason().isBlank())
                                                    <span class="cepi-cell-meta">Resolution: ${issue.suppressionReason()} · ${CepiWorkbenchController.formatTimestamp(issue.resolvedAt())}</span>
                                                @endif
                                            </div>
                                        </td>
                                        <td>
                                            @if (issue.resolved())
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Resolved</span>
                                            @else
                                                <span class="b3c-chip ${isError ? "b3c-chip--alert" : "b3c-chip--warn"}">Open</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            <div class="cepi-row-actions">
                                                @if (fixHref != null)
                                                    <a class="app-button app-button--standard" href="${fixHref}">@template.layout.icon(name = "open_in_new")Fix Record</a>
                                                @endif
                                                @if (!issue.resolved() && snapshot.canManage())
                                                    <details class="cepi-actions">
                                                        <summary class="app-button app-button--standard cepi-actions__trigger">Resolve @template.layout.icon(name = "expand_more")</summary>
                                                        <div class="cepi-actions__menu">
                                                            <form method="post" action="/state-reporting/cepi/runs/${selectedRun.id()}/issues/${issue.id()}/resolve" class="cepi-actions__form">
                                                                @template.layout.csrf()
                                                                <input type="hidden" name="reason" value="Verified in district SIS record">
                                                                <button type="submit" class="cepi-actions__item cepi-actions__item--main">@template.layout.icon(name = "check")Verify &amp; Resolve</button>
                                                            </form>
                                                            <form method="post" action="/state-reporting/cepi/runs/${selectedRun.id()}/issues/${issue.id()}/resolve" class="cepi-actions__form">
                                                                @template.layout.csrf()
                                                                <input type="hidden" name="reason" value="Approved pupil accounting exception on file">
                                                                <button type="submit" class="cepi-actions__item">@template.layout.icon(name = "rule")Suppress: Approved Exception</button>
                                                            </form>
                                                            <form method="post" action="/state-reporting/cepi/runs/${selectedRun.id()}/issues/${issue.id()}/resolve" class="cepi-actions__form">
                                                                @template.layout.csrf()
                                                                <input type="hidden" name="reason" value="Pending CEPI registry confirmation">
                                                                <button type="submit" class="cepi-actions__item">@template.layout.icon(name = "schedule")Suppress: Pending State Sync</button>
                                                            </form>
                                                        </div>
                                                    </details>
                                                @endif
                                            </div>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="cepi-history-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="cepi-history-title">Submission History</h2>
                !{int historyCount = snapshot.recentRuns() != null ? snapshot.recentRuns().size() : 0;}
                <span class="b3c-box__meta b3c-num">${historyCount} ${historyCount == 1 ? "run" : "runs"}</span>
            </div>

            @if (snapshot.recentRuns() == null || snapshot.recentRuns().isEmpty())
                <p class="b3c-box__empty">No CEPI collection runs generated yet. Generate a Fall General, Spring General, TSDL, or REP submission above to inspect validation diagnostics and XML.</p>
            @else
                <div class="cepi-table-scroll">
                    <table class="b3c-table-wide cepi-table" data-no-row-select>
                        <caption class="b3c-sr-only">Recent CEPI collection runs</caption>
                        <thead>
                            <tr>
                                <th scope="col">Run</th>
                                <th scope="col">Collection</th>
                                <th scope="col">School Year</th>
                                <th scope="col">Records</th>
                                <th scope="col">Open Findings</th>
                                <th scope="col">Status</th>
                                <th scope="col">Generated</th>
                                <th scope="col" class="b3c-table-wide__actions">Actions</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (CollectionRunSummary run : snapshot.recentRuns())
                                !{
                                    boolean isSelectedRow = selectedRun != null && selectedRun.id() == run.id();
                                    boolean rowCertified = "certified".equalsIgnoreCase(run.status()) || run.certifiedAt() != null;
                                    String rowChip = rowCertified
                                            ? "b3c-chip--ok"
                                            : (run.openErrorCount() > 0 ? "b3c-chip--alert" : "b3c-chip--info");
                                }
                                <tr class="${isSelectedRow ? "cepi-row--selected" : ""}">
                                    <th scope="row" class="b3c-num">#${run.id()}</th>
                                    <td>
                                        <div class="cepi-cell-stack">
                                            <span class="cepi-cell-primary">${run.collectionLabel() != null && !run.collectionLabel().isBlank() ? run.collectionLabel() : run.collectionType()}</span>
                                            @if (run.notes() != null && !run.notes().isBlank())
                                                <span class="cepi-cell-meta">${run.notes()}</span>
                                            @endif
                                        </div>
                                    </td>
                                    <td class="b3c-num">${run.schoolYearName() != null ? run.schoolYearName() : "—"}</td>
                                    <td class="b3c-num">${run.recordCount()}</td>
                                    <td class="b3c-num">${run.openErrorCount()} ${run.openErrorCount() == 1 ? "error" : "errors"} · ${run.openWarningCount()} ${run.openWarningCount() == 1 ? "warning" : "warnings"}</td>
                                    <td>
                                        <span class="b3c-chip ${rowChip}">${CepiWorkbenchController.formatStatusLabel(run.status())}</span>
                                    </td>
                                    <td class="b3c-num">${CepiWorkbenchController.formatTimestamp(run.generatedAt())}</td>
                                    <td class="b3c-table-wide__actions">
                                        <div class="cepi-row-actions">
                                            <a class="app-button ${isSelectedRow ? "app-button--main" : "app-button--standard"}" href="/state-reporting/cepi?runId=${run.id()}">@template.layout.icon(name = "visibility")${isSelectedRow ? "Inspecting" : "Inspect"}</a>
                                            <a class="app-button app-button--standard" href="/state-reporting/cepi/runs/${run.id()}/xml">@template.layout.icon(name = "download")XML</a>
                                        </div>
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
