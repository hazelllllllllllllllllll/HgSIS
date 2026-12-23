@import java.util.List
@import org.hydrogen.domain.crdc.CrdcModels.CrdcAccessScope
@import org.hydrogen.domain.crdc.CrdcModels.CrdcRunSummary
@import org.hydrogen.domain.crdc.CrdcModels.SchoolOption
@import org.hydrogen.domain.crdc.CrdcModels.SchoolYearOption
@import org.hydrogen.web.crdc.CrdcController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param CrdcAccessScope scope
@param List<CrdcRunSummary> runs
@param List<SchoolYearOption> schoolYears
@param List<SchoolOption> schools
@param Long selectedSchoolYearId = null
@param Long selectedSchoolId = null
@param long defaultSchoolYearId
@param String defaultCycleCode
@param int defaultThreshold
@param int totalRuns
@param long finalizedCount
@param long draftOrPreviewCount
@param long totalSuppressedAcrossRuns
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "CRDC Reporting",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "CRDC",
    heading = "Biennial CRDC Report Pack",
    stepper = @`<span class="b3c-list-meta">Federal OCR cross-tabulation · <b class="b3c-num">${totalRuns}</b> snapshot runs · <b class="b3c-num">${finalizedCount}</b> finalized</span>`,
    pivots = @`
        @template.layout.pivot(label = "Submission Runs", href = "/crdc", current = true)
    `,
    extraCss = "/css/students.css,/css/crdc.css",
    main = @`
        <div class="crdc-page">
            @if (notice != null && !notice.isBlank())
                <div class="crdc-banner crdc-banner--ok" role="status">
                    <div class="crdc-banner__body"><p class="crdc-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="crdc-banner crdc-banner--danger" role="alert">
                    <div class="crdc-banner__body"><p class="crdc-banner__title">${error}</p></div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="CRDC submission summary">
                <div class="crdc-fig--accent">
                    <dt>Total runs</dt>
                    <dd class="b3c-num">${totalRuns}</dd>
                    <dd class="crdc-fig__sub">Biennial CRDC snapshots</dd>
                </div>
                <div class="crdc-fig--ok">
                    <dt>Finalized</dt>
                    <dd class="b3c-num">${finalizedCount}</dd>
                    <dd class="crdc-fig__sub">Immutable SHA-256 verified</dd>
                </div>
                <div class="crdc-fig--neutral">
                    <dt>Draft &amp; previewed</dt>
                    <dd class="b3c-num">${draftOrPreviewCount}</dd>
                    <dd class="crdc-fig__sub">Awaiting finalization</dd>
                </div>
                <div class="${totalSuppressedAcrossRuns > 0 ? "crdc-fig--warn" : "crdc-fig--ok"}">
                    <dt>Suppressed cells</dt>
                    <dd class="b3c-num">${totalSuppressedAcrossRuns}</dd>
                    <dd class="crdc-fig__sub">Small-cell disclosure masks</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/crdc">
                <div class="app-field">
                    <label class="app-field__label" for="crdc-filter-year">School year</label>
                    <select class="app-field__select" id="crdc-filter-year" name="schoolYearId">
                        <option value="">All school years</option>
                        @for (var sy : schoolYears)
                            <option value="${sy.id()}" selected="${selectedSchoolYearId != null && selectedSchoolYearId.longValue() == sy.id()}">${sy.name()}</option>
                        @endfor
                    </select>
                </div>
                @if (schools.size() > 1 || scope.districtWideView())
                    <div class="app-field">
                        <label class="app-field__label" for="crdc-filter-school">Scope</label>
                        <select class="app-field__select" id="crdc-filter-school" name="schoolId">
                            <option value="">All permitted scopes</option>
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @endif
                <div class="crdc-action-row">
                    <button type="submit" class="app-button app-button--main">Filter runs</button>
                    <a class="app-button app-button--standard" href="/crdc">Reset</a>
                </div>
            </form>

            @if (scope.canManage())
                <section class="b3c-box" aria-labelledby="crdc-create-heading">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="crdc-create-heading">Generate Biennial CRDC Snapshot</h2>
                        <span class="b3c-box__meta">5 OCR modules · 7 race/ethnicity categories x sex x IDEA x EL x Section 504</span>
                    </div>
                    <form class="crdc-form-grid" method="post" action="/crdc/runs">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="crdc-new-year">School year</label>
                            <select class="app-field__select" id="crdc-new-year" name="schoolYearId" required>
                                @for (var sy : schoolYears)
                                    <option value="${sy.id()}" selected="${sy.id() == defaultSchoolYearId}">${sy.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="crdc-new-cycle">CRDC cycle code</label>
                            <input class="app-field__input" id="crdc-new-cycle" type="text" name="crdcCycleCode"
                                   value="${defaultCycleCode}" required maxlength="16" placeholder="e.g. 2025-26">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="crdc-new-scope">Reporting scope</label>
                            <select class="app-field__select" id="crdc-new-scope" name="schoolId">
                                @if (scope.districtWideManage())
                                    <option value="">District-Wide (all buildings)</option>
                                @endif
                                @for (var sc : schools)
                                    @if (scope.canManageScope(sc.id()))
                                        <option value="${sc.id()}">${sc.name()}</option>
                                    @endif
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="crdc-new-threshold">Suppression threshold (&lt; N)</label>
                            <input class="app-field__input b3c-num" id="crdc-new-threshold" type="number"
                                   name="suppressionThreshold" value="${defaultThreshold}" min="1" max="100" required>
                        </div>
                        <div class="crdc-form-actions">
                            <button type="submit" class="app-button app-button--main">Generate draft snapshot</button>
                            <span class="b3c-list-meta">Computes Enrollment, AP/IB/Dual, Chronic Absenteeism, Discipline, and Seclusion &amp; Restraint.</span>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box" aria-labelledby="crdc-runs-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="crdc-runs-heading">CRDC Submission Runs</h2>
                    <span class="b3c-box__meta">Aggregate counts only · zero student PII</span>
                </div>
                @if (runs.isEmpty())
                    <p class="crdc-empty">No CRDC snapshot runs match the current filter.</p>
                @else
                    <div class="crdc-table-wrap">
                        <table class="crdc-table">
                            <caption class="b3c-sr-only">CRDC biennial submission snapshot runs</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Run</th>
                                    <th scope="col">Cycle</th>
                                    <th scope="col">School Year</th>
                                    <th scope="col">Scope</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="crdc-num">Threshold</th>
                                    <th scope="col" class="crdc-num">Suppressed Cells</th>
                                    <th scope="col" class="crdc-num">Files</th>
                                    <th scope="col">Generated</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var run : runs)
                                    <tr>
                                        <td class="b3c-num"><a href="/crdc/runs/${run.id()}">#${run.id()}</a></td>
                                        <td>${run.crdcCycleCode()}</td>
                                        <td>${run.schoolYearName()}</td>
                                        <td>${run.scopeLabel()}</td>
                                        <td>
                                            <span class="crdc-badge ${CrdcController.statusBadgeClass(run.status())}">
                                                ${CrdcController.statusLabel(run.status())}
                                            </span>
                                        </td>
                                        <td class="crdc-num">&lt; ${run.suppressionThreshold()}</td>
                                        <td class="crdc-num">${run.suppressedCellCount()}</td>
                                        <td class="crdc-num">${run.fileCount()}</td>
                                        <td>${CrdcController.formatTimestamp(run.generatedAt())}</td>
                                        <td>
                                            <div class="crdc-action-row">
                                                <a class="app-button app-button--standard" href="/crdc/runs/${run.id()}">Open run</a>
                                                <a class="app-button app-button--standard" href="/crdc/runs/${run.id()}/suppression-preview">Suppression preview</a>
                                                @if (scope.canManageScope(run.schoolId()))
                                                    <a class="app-button app-button--standard" href="/crdc/runs/${run.id()}/export.zip">Export ZIP</a>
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
        </div>
    `
)
