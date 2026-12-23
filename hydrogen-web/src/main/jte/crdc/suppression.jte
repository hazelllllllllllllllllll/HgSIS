@import java.util.List
@import org.hydrogen.domain.crdc.CrdcModels.CrdcCrossTabPack
@import org.hydrogen.domain.crdc.CrdcModels.CrdcModule
@import org.hydrogen.domain.crdc.CrdcModels.CrdcModuleTable
@import org.hydrogen.domain.crdc.CrdcModels.CrdcRunSummary
@import org.hydrogen.domain.crdc.CrdcModels.FederalRaceEthnicity
@import org.hydrogen.web.crdc.CrdcController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param CrdcRunSummary run
@param CrdcCrossTabPack pack
@param boolean canManageRun
@param boolean rawCountsVisible
@param List<CrdcModule> allModules
@param CrdcModule activeModule
@param CrdcModuleTable activeModuleTable
@param List<FederalRaceEthnicity> races
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "CRDC Suppression Preview · Run #" + run.id(),
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "CRDC",
    heading = "CRDC Suppression Preview · Run #" + run.id(),
    stepper = @`<span class="b3c-list-meta">${run.crdcCycleCode()} · ${run.scopeLabel()} · Threshold &lt; <b class="b3c-num">${run.suppressionThreshold()}</b></span>`,
    headerActions = @`
        @if (canManageRun)
            @if (rawCountsVisible)
                <a class="app-button app-button--standard" href="/crdc/runs/${run.id()}/suppression-preview?module=${activeModule.code()}&amp;raw=false">View suppressed only</a>
            @else
                <a class="app-button app-button--standard" href="/crdc/runs/${run.id()}/suppression-preview?module=${activeModule.code()}&amp;raw=true">Compare raw vs suppressed</a>
            @endif
            <a class="app-button app-button--main" href="/crdc/runs/${run.id()}/export.zip">Export CSV ZIP</a>
        @endif
    `,
    pivots = @`
        @template.layout.pivot(label = "All Runs", href = "/crdc", current = false)
        @template.layout.pivot(label = "Run Summary & Cross-Tabs", href = "/crdc/runs/" + run.id() + "?module=" + activeModule.code(), current = false)
        @template.layout.pivot(label = "Suppression Preview", href = "/crdc/runs/" + run.id() + "/suppression-preview?module=" + activeModule.code(), current = true)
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

            @if (rawCountsVisible)
                <div class="crdc-banner crdc-banner--warn" role="status">
                    <div class="crdc-banner__body">
                        <p class="crdc-banner__title">Authorized Side-by-Side Raw vs. Suppressed Preview (crdc.manage)</p>
                        <p class="crdc-banner__text">Raw sub-threshold counts are shown solely for disclosure-avoidance verification. Exported CSV files always emit masked values (*).</p>
                    </div>
                </div>
            @else
                <div class="crdc-banner crdc-banner--neutral" role="status">
                    <div class="crdc-banner__body">
                        <p class="crdc-banner__title">Suppressed Preview Only</p>
                        <p class="crdc-banner__text">Raw cell counts are hidden. Viewing raw sub-threshold counts requires crdc.manage permission.</p>
                    </div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Suppression breakdown">
                <div class="crdc-fig--accent">
                    <dt>Threshold</dt>
                    <dd class="b3c-num">&lt; ${run.suppressionThreshold()}</dd>
                    <dd class="crdc-fig__sub">Non-zero cells masked</dd>
                </div>
                <div class="crdc-fig--danger">
                    <dt>Primary suppressed</dt>
                    <dd class="b3c-num">${pack.primarySuppressedCells()}</dd>
                    <dd class="crdc-fig__sub">Direct small cells (1 to ${run.suppressionThreshold() - 1})</dd>
                </div>
                <div class="crdc-fig--warn">
                    <dt>Secondary suppressed</dt>
                    <dd class="b3c-num">${pack.secondarySuppressedCells()}</dd>
                    <dd class="crdc-fig__sub">Complementary marginal guards</dd>
                </div>
                <div class="crdc-fig--neutral">
                    <dt>Total suppressed</dt>
                    <dd class="b3c-num">${pack.totalSuppressedCells()}</dd>
                    <dd class="crdc-fig__sub">Across all 5 CRDC modules</dd>
                </div>
            </dl>

            <section class="b3c-box" aria-labelledby="crdc-sup-mod-tabs">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="crdc-sup-mod-tabs">Module Selection</h2>
                    <span class="b3c-box__meta">Inspect small-cell masks per OCR module</span>
                </div>
                <div class="crdc-meta-bar">
                    <div class="crdc-action-row">
                        @for (var mod : allModules)
                            <a class="app-button ${mod == activeModule ? "app-button--main" : "app-button--standard"}"
                               href="/crdc/runs/${run.id()}/suppression-preview?module=${mod.code()}${rawCountsVisible ? "&raw=true" : "&raw=false"}">
                                ${mod.title()}
                            </a>
                        @endfor
                    </div>
                </div>
            </section>

            <section class="b3c-box" aria-labelledby="crdc-sup-detail-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="crdc-sup-detail-heading">${activeModule.title()} — Side-by-Side Suppression Verification</h2>
                    <span class="b3c-box__meta">Primary: <b class="b3c-num">${activeModuleTable.primarySuppressedCells()}</b> · Secondary: <b class="b3c-num">${activeModuleTable.secondarySuppressedCells()}</b></span>
                </div>
                @for (var metric : activeModuleTable.metrics())
                    <div class="b3c-box__head">
                        <h3 class="b3c-box__title">${metric.metricLabel()}</h3>
                        <span class="b3c-box__meta">
                            @if (rawCountsVisible)
                                Raw total: <b class="b3c-num">${metric.rawGrandTotal()}</b> ·
                            @endif
                            Suppressed total: <b class="b3c-num">${metric.suppressedGrandTotalDisplay()}</b>
                        </span>
                    </div>
                    <div class="crdc-table-wrap">
                        <table class="crdc-table">
                            <caption class="b3c-sr-only">${metric.metricLabel()} suppression audit detail</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Stratum</th>
                                    <th scope="col">Race / Ethnicity</th>
                                    @if (rawCountsVisible)
                                        <th scope="col" class="crdc-num">Raw Count</th>
                                    @endif
                                    <th scope="col" class="crdc-num">Suppressed Export</th>
                                    <th scope="col">Mask Classification</th>
                                </tr>
                            </thead>
                            <tbody>
                                @if (metric.nonZeroRows().isEmpty())
                                    <tr>
                                        <td colspan="${rawCountsVisible ? 5 : 4}" class="crdc-empty">No non-zero cells in this metric.</td>
                                    </tr>
                                @else
                                    @for (var row : metric.nonZeroRows())
                                        @for (var race : races)
                                            !{var cell = row.cellFor(race);}
                                            @if (cell.suppressed() || (rawCountsVisible && cell.rawCount() > 0) || (!rawCountsVisible && !"0".equals(cell.suppressedDisplay())))
                                                <tr>
                                                    <td>${row.stratum().label()}</td>
                                                    <td>${race.code()} — ${race.label()}</td>
                                                    @if (rawCountsVisible)
                                                        <td class="crdc-num ${cell.suppressed() ? "crdc-cell--raw-diff" : ""}">${cell.rawCount()}</td>
                                                    @endif
                                                    <td class="crdc-num ${CrdcController.cellSuppressionClass(cell.suppressionStatus())}">${cell.suppressedDisplay()}</td>
                                                    <td>
                                                        <span class="crdc-badge ${CrdcController.suppressionBadgeClass(cell.suppressionStatus())}">
                                                            ${CrdcController.suppressionLabel(cell.suppressionStatus())}
                                                        </span>
                                                    </td>
                                                </tr>
                                            @endif
                                        @endfor
                                    @endfor
                                @endif
                            </tbody>
                        </table>
                    </div>
                @endfor
            </section>
        </div>
    `
)
