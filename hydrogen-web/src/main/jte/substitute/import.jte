@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.substitute.SubstitutePhase2Models.AbsenceImportResult
@import org.hydrogen.domain.substitute.SubstitutePhase2Models.CsvColumnMapping
@import org.hydrogen.domain.substitute.SubstitutePhase2Models.ImportRunSummary
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long schoolId
@param String preset
@param Map<String, String> presets
@param CsvColumnMapping defaultMapping
@param String csvText
@param AbsenceImportResult result = null
@param List<ImportRunSummary> recentRuns
@param boolean canDesk
@param boolean canImport
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Absence import and vendor sync",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Substitutes",
    heading = "Absence import and vendor sync",
    stepper = @`<span class="b3c-list-meta">Dry-run preview and idempotent commit for Frontline / Aesop, Red Rover, EDUStaff, and Generic CSV</span>`,
    pivots = @`
        @if (canDesk)@template.layout.pivot(label = "today", href = "/substitutes?schoolId=" + schoolId)@endif
        @template.layout.pivot(label = "feedback", href = "/substitutes/feedback?schoolId=" + schoolId)
        @if (canDesk)@template.layout.pivot(label = "payroll", href = "/substitutes/payroll?schoolId=" + schoolId)@endif
        @if (canImport)@template.layout.pivot(label = "import", href = "/substitutes/import?schoolId=" + schoolId, current = true)@endif
        @if (canImport)@template.layout.pivot(label = "webhooks", href = "/substitutes/webhooks?schoolId=" + schoolId)@endif
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/substitute.css">
        <div class="sub-page sub-touch">
            <nav class="sub-subnav" aria-label="Import and sync views">
                <a class="app-button app-button--main" href="/substitutes/import?schoolId=${schoolId}" aria-current="page">CSV import</a>
                <a class="app-button app-button--standard" href="/substitutes/webhooks?schoolId=${schoolId}">Inbound webhooks</a>
                @if (canDesk)
                    <a class="app-button app-button--standard" href="/substitutes/payroll?schoolId=${schoolId}">Payroll export</a>
                @endif
            </nav>

            @if (notice != null && !notice.isBlank())
                <div class="sx-notice" role="status">${notice}</div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            @if (result != null)
                <dl class="b3c-figures" aria-label="Import summary">
                    <div class="sub-fig--ok">
                        <dt>${result.committed() ? "Created" : "Ready to create"}</dt>
                        <dd class="b3c-num">${result.createdCount()}</dd>
                    </div>
                    <div>
                        <dt>${result.committed() ? "Updated" : "Ready to update"}</dt>
                        <dd class="b3c-num">${result.updatedCount()}</dd>
                    </div>
                    <div>
                        <dt>Unchanged</dt>
                        <dd class="b3c-num">${result.unchangedCount()}</dd>
                    </div>
                    <div class="${result.errorCount() > 0 ? "sub-fig--danger" : "sub-fig--ok"}">
                        <dt>Errors</dt>
                        <dd class="b3c-num">${result.errorCount()}</dd>
                    </div>
                </dl>

                <section class="b3c-box b3c-box--flush" aria-labelledby="sub-preview-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="sub-preview-title">
                            ${result.committed() ? "Committed absence rows" : "Dry-run preview"}
                        </h2>
                        <span class="b3c-box__meta b3c-num">${result.totalRows()} row(s)</span>
                    </div>
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Absence import diff">
                        <table class="b3c-table-wide sub-stack">
                            <caption class="b3c-sr-only">Parsed absence rows and planned reconciliation actions</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Row</th>
                                    <th scope="col">Job ID</th>
                                    <th scope="col">Absent teacher</th>
                                    <th scope="col">Dates and span</th>
                                    <th scope="col">Covering substitute</th>
                                    <th scope="col">Action</th>
                                    <th scope="col">Detail</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var r : result.rows())
                                    <tr>
                                        <td data-label="Row" class="b3c-num">${r.rowNumber()}</td>
                                        <td data-label="Job ID" class="b3c-num">${r.externalJobId()}</td>
                                        <td data-label="Absent teacher">
                                            <span data-pii-blur="true">${r.resolvedTeacherName().isBlank() ? r.teacherLookup() : r.resolvedTeacherName()}</span>
                                        </td>
                                        <td data-label="Dates and span" class="b3c-num">
                                            @if (r.startsOn() != null)
                                                ${r.startsOn().toString()}@if (r.endsOn() != null && !r.endsOn().equals(r.startsOn())) to ${r.endsOn().toString()}@endif
                                                <span class="b3c-quiet"> · ${r.coverageSpan()}</span>
                                            @else
                                                —
                                            @endif
                                        </td>
                                        <td data-label="Covering substitute">
                                            <span data-pii-blur="true">${r.substituteName().isBlank() ? "—" : r.substituteName()}</span>
                                            @if (!r.coverageTier().isBlank())
                                                <span class="b3c-quiet"> · ${r.coverageTier()}</span>
                                            @endif
                                        </td>
                                        <td data-label="Action">
                                            @if ("create".equals(r.action()))
                                                <span class="b3c-chip b3c-chip--ok">Insert</span>
                                            @elseif ("update".equals(r.action()))
                                                <span class="b3c-chip b3c-chip--info">Update</span>
                                            @elseif ("cancel".equals(r.action()))
                                                <span class="b3c-chip b3c-chip--warn">Cancel</span>
                                            @elseif ("error".equals(r.action()))
                                                <span class="b3c-chip b3c-chip--alert">Error</span>
                                            @else
                                                <span class="b3c-chip">Unchanged</span>
                                            @endif
                                        </td>
                                        <td data-label="Detail">${r.detail()}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                    @if (!result.committed() && (result.createdCount() > 0 || result.updatedCount() > 0 || result.cancelledCount() > 0))
                        <div class="sub-submit-row">
                            <form method="post" action="/substitutes/import/commit" class="sub-inline-form">
                                @template.layout.csrf()
                                <input type="hidden" name="schoolId" value="${schoolId}">
                                <input type="hidden" name="preset" value="${preset}">
                                <input type="hidden" name="csvText" value="${csvText}">
                                <button type="submit" class="app-button app-button--main">Commit coverage import</button>
                                <a class="app-button app-button--text" href="/substitutes/import?schoolId=${schoolId}">Cancel preview</a>
                            </form>
                        </div>
                    @endif
                </section>
            @endif

            <div class="b3c-cols">
                <section class="b3c-box" aria-labelledby="sub-csv-form-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="sub-csv-form-title">Upload or paste absence CSV</h2>
                    </div>
                    <form method="post" action="/substitutes/import/preview" enctype="multipart/form-data" class="sub-assign-form">
                        @template.layout.csrf()
                        <div class="sub-form-grid">
                            <div class="app-field">
                                <label class="app-field__label" for="sub-import-school">School</label>
                                <select class="app-field__select" id="sub-import-school" name="schoolId">
                                    @for (var sc : schools)
                                        <option value="${sc.id()}" selected="${sc.id() == schoolId}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="sub-import-preset">Vendor preset</label>
                                <select class="app-field__select" id="sub-import-preset" name="preset">
                                    @for (var p : presets.entrySet())
                                        <option value="${p.getKey()}" selected="${p.getKey().equals(preset)}">${p.getValue()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field sub-form-grid__full">
                                <label class="app-field__label" for="sub-import-file">Absence CSV file</label>
                                <input class="app-field__input" id="sub-import-file" type="file" name="csvFile" accept=".csv,text/csv">
                            </div>
                            <div class="app-field sub-form-grid__full">
                                <label class="app-field__label" for="sub-import-text">Or paste CSV rows</label>
                                <textarea class="app-field__input app-field__input--multiline" id="sub-import-text" name="csvText" rows="6">${csvText}</textarea>
                            </div>
                        </div>

                        <details class="sub-sections" open="${"generic_csv".equals(preset)}">
                            <summary>Column header overrides (optional for presets)</summary>
                            <div class="sub-map-grid">
                                <div class="app-field">
                                    <label class="app-field__label" for="map-job">External job ID column</label>
                                    <input class="app-field__input" id="map-job" type="text" name="jobIdCol" placeholder="${defaultMapping.jobIdCol()}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="map-temail">Absent teacher email column</label>
                                    <input class="app-field__input" id="map-temail" type="text" name="teacherEmailCol" placeholder="${defaultMapping.teacherEmailCol()}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="map-tstaff">Teacher staff ID / PIC column</label>
                                    <input class="app-field__input" id="map-tstaff" type="text" name="teacherStaffIdCol" placeholder="${defaultMapping.teacherStaffIdCol()}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="map-start">Start date column</label>
                                    <input class="app-field__input" id="map-start" type="text" name="startsOnCol" placeholder="${defaultMapping.startsOnCol()}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="map-end">End date column</label>
                                    <input class="app-field__input" id="map-end" type="text" name="endsOnCol" placeholder="${defaultMapping.endsOnCol()}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="map-span">Span / day type column</label>
                                    <input class="app-field__input" id="map-span" type="text" name="spanCol" placeholder="${defaultMapping.spanCol()}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="map-sfirst">Substitute first name column</label>
                                    <input class="app-field__input" id="map-sfirst" type="text" name="subFirstCol" placeholder="${defaultMapping.subFirstCol()}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="map-slast">Substitute last name column</label>
                                    <input class="app-field__input" id="map-slast" type="text" name="subLastCol" placeholder="${defaultMapping.subLastCol()}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="map-semail">Substitute email column</label>
                                    <input class="app-field__input" id="map-semail" type="text" name="subEmailCol" placeholder="${defaultMapping.subEmailCol()}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="map-status">Status column</label>
                                    <input class="app-field__input" id="map-status" type="text" name="statusCol" placeholder="${defaultMapping.statusCol()}">
                                </div>
                            </div>
                        </details>

                        <div class="sub-assign-actions">
                            <button type="submit" class="app-button app-button--main">Upload and preview</button>
                        </div>
                    </form>
                </section>

                <aside class="b3c-box b3c-box--flush" aria-labelledby="sub-runs-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="sub-runs-title">Recent import runs</h2>
                    </div>
                    @if (recentRuns.isEmpty())
                        <p class="b3c-box__empty">No absence imports have been committed yet.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Import run history">
                            <table class="b3c-table-wide sub-stack">
                                <caption class="b3c-sr-only">Recent substitute import runs</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Started</th>
                                        <th scope="col">Vendor</th>
                                        <th scope="col">Status</th>
                                        <th scope="col">Counts</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var run : recentRuns)
                                        <tr>
                                            <td data-label="Started" class="b3c-num">${run.startedAtLabel()}</td>
                                            <td data-label="Vendor">${run.vendor()} · ${run.sourceKind()}</td>
                                            <td data-label="Status">
                                                @if ("succeeded".equals(run.status()))
                                                    <span class="b3c-chip b3c-chip--ok">Succeeded</span>
                                                @elseif ("partial".equals(run.status()))
                                                    <span class="b3c-chip b3c-chip--warn">Partial</span>
                                                @else
                                                    <span class="b3c-chip b3c-chip--alert">Failed</span>
                                                @endif
                                            </td>
                                            <td data-label="Counts" class="b3c-num">
                                                +${run.createdCount()} · ~${run.updatedCount()} · ${run.errorCount()} err
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </aside>
            </div>
        </div>
    `
)
