@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.ai.AiAvailability
@import org.hydrogen.domain.dataworkspace.CatalogView
@import org.hydrogen.domain.reports.VisualReportBuilderService.AiNarrativeResult
@import org.hydrogen.domain.reports.VisualReportBuilderService.CompiledQueryPreview
@import org.hydrogen.domain.reports.VisualReportBuilderService.SavedVisualReport
@import org.hydrogen.web.reports.VisualReportBuilderController.SaveForm
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param List<CatalogView> catalogViews
@param String catalogJson
@param List<SavedVisualReport> savedReports
@param SaveForm saveForm
@param String specJson
@param CompiledQueryPreview preview
@param AiNarrativeResult narrative
@param AiAvailability aiAvailability
@param boolean mayShareDistrict
@param Long loadedReportId
@param String error
@param String notice
!{var cspNonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();}
@template.layout.b3c_shell(
    pageTitle = "Visual Report Builder",
    heading = "Visual Report Builder",
    districtName = districtName,
    schoolName = "Data workspace",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Data",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${catalogViews.size()}</b> reporting views</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/reports">Saved reports</a>`,
    pivots = @`@template.data.pivots(current = "reports")`,
    extraCss = "/css/students.css,/css/ai.css,/css/visual_report_builder.css",
    main = @`
        <div class="vrb-workbench" data-vrb-root data-island="visual-report-builder" data-catalog="${catalogJson}" data-initial-spec="${specJson}">
            @if (error != null)
                <p class="sx-problems" role="alert">${error}</p>
            @endif
            @if (notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            <div class="vrb-grid">
                <aside class="vrb-rail" aria-label="Reporting schema browser">
                    <section class="b3c-box" aria-labelledby="vrb-views-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="vrb-views-title">Reporting views</h2>
                            <span class="b3c-box__meta">Allowlisted read-only</span>
                        </div>
                        <div data-vrb-schema-slot>
                            <div class="vrb-field">
                                <label for="vrb-view-search">Filter views</label>
                                <input id="vrb-view-search" type="search" placeholder="Search reporting views" data-vrb-view-search>
                            </div>
                            <div class="vrb-field">
                                <label for="vrb-view-select">Active view</label>
                                <select id="vrb-view-select" data-vrb-view-select>
                                    @for (CatalogView view : catalogViews)
                                        <option value="${view.qualifiedName()}">${view.qualifiedName()}</option>
                                    @endfor
                                </select>
                            </div>
                            <p class="vrb-view-desc" data-vrb-view-desc></p>
                            <div class="vrb-col-picker">
                                <h3 class="vrb-subhead">Columns</h3>
                                <div class="vrb-col-list" data-vrb-column-list></div>
                            </div>
                        </div>
                    </section>

                    <section class="b3c-box b3c-box--flush" aria-labelledby="vrb-saved-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="vrb-saved-title">Saved visual reports</h2>
                            <span class="b3c-box__meta b3c-num">${savedReports.size()}</span>
                        </div>
                        @if (savedReports.isEmpty())
                            <p class="b3c-box__empty">No visual reports saved yet.</p>
                        @else
                            <ul class="vrb-saved-list">
                                @for (SavedVisualReport item : savedReports)
                                    <li>
                                        <a href="/reports/builder?reportId=${item.report().id()}"
                                           class="${loadedReportId != null && loadedReportId.equals(item.report().id()) ? "is-active" : ""}">
                                            ${item.report().title()}
                                        </a>
                                    </li>
                                @endfor
                            </ul>
                        @endif
                    </section>
                </aside>

                <div class="vrb-canvas">
                    <section class="b3c-box" aria-labelledby="vrb-query-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="vrb-query-title">Visual query definition</h2>
                            <span class="b3c-box__meta">Compiles to validated T-SQL over reporting views</span>
                        </div>

                        <div data-vrb-query-slot>
                            <div class="vrb-section">
                                <h3 class="vrb-subhead">Selected columns</h3>
                                <div class="vrb-pill-row" data-vrb-selected-pills></div>
                            </div>

                            <div class="vrb-section">
                                <div class="vrb-section-head">
                                    <h3 class="vrb-subhead">Filter pills</h3>
                                    <button type="button" class="app-button app-button--standard" data-vrb-add-filter>Add filter</button>
                                </div>
                                <div class="vrb-rows" data-vrb-filters></div>
                            </div>

                            <div class="vrb-section">
                                <div class="vrb-section-head">
                                    <h3 class="vrb-subhead">Group by and aggregates</h3>
                                    <button type="button" class="app-button app-button--standard" data-vrb-add-aggregate>Add aggregate</button>
                                </div>
                                <div class="vrb-groupby-row" data-vrb-groupby></div>
                                <div class="vrb-rows" data-vrb-aggregates></div>
                            </div>

                            <div class="vrb-section">
                                <div class="vrb-section-head">
                                    <h3 class="vrb-subhead">Sort and row limit</h3>
                                    <button type="button" class="app-button app-button--standard" data-vrb-add-sort>Add sort</button>
                                </div>
                                <div class="vrb-rows" data-vrb-sorts></div>
                                <div class="vrb-limit-row">
                                    <label for="vrb-limit">Maximum rows (TOP N, 1-500)</label>
                                    <input id="vrb-limit" type="number" min="1" max="500" value="50" data-vrb-limit>
                                </div>
                            </div>
                        </div>

                        <div class="vrb-actions">
                            <form method="post" action="/reports/builder/preview" class="vrb-action-form">
                                @template.layout.csrf()
                                <input type="hidden" name="specJson" value="${specJson}" data-vrb-spec-input>
                                <input type="hidden" name="title" value="${saveForm.title()}" data-vrb-sync="title">
                                <input type="hidden" name="description" value="${saveForm.description()}" data-vrb-sync="description">
                                <input type="hidden" name="blockKind" value="${saveForm.blockKind()}" data-vrb-sync="blockKind">
                                <input type="hidden" name="blockTitle" value="${saveForm.blockTitle()}" data-vrb-sync="blockTitle">
                                @if (loadedReportId != null)
                                    <input type="hidden" name="reportId" value="${loadedReportId}">
                                @endif
                                <button type="submit" class="app-button app-button--main">Run live preview</button>
                            </form>

                            <form method="post" action="/reports/builder/narrative" class="vrb-action-form">
                                @template.layout.csrf()
                                <input type="hidden" name="specJson" value="${specJson}" data-vrb-spec-input>
                                <input type="hidden" name="title" value="${saveForm.title()}" data-vrb-sync="title">
                                <input type="hidden" name="description" value="${saveForm.description()}" data-vrb-sync="description">
                                <input type="hidden" name="blockKind" value="${saveForm.blockKind()}" data-vrb-sync="blockKind">
                                <input type="hidden" name="blockTitle" value="${saveForm.blockTitle()}" data-vrb-sync="blockTitle">
                                @if (loadedReportId != null)
                                    <input type="hidden" name="reportId" value="${loadedReportId}">
                                @endif
                                <button type="submit" class="app-button app-button--standard">Generate verified AI summary</button>
                            </form>
                        </div>

                        <p class="vrb-ai-posture">
                            <strong>AI verification posture:</strong>
                            @if (aiAvailability.available())
                                ZDR verified (${aiAvailability.detectedProviderId()}). Every cited number is checked deterministically before display.
                            @else
                                ${aiAvailability.reason()}
                            @endif
                        </p>
                    </section>

                    @if (narrative != null)
                        <section class="b3c-box vrb-narrative-box" aria-labelledby="vrb-narrative-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="vrb-narrative-title">AI commentary verification</h2>
                                <span class="b3c-chip ${"verified".equals(narrative.status()) ? "b3c-chip--ok" : ("blocked".equals(narrative.status()) ? "b3c-chip--bad" : "b3c-chip--info")}">
                                    ${narrative.status()}
                                </span>
                            </div>
                            @if (narrative.generated())
                                <p class="vrb-narrative-text">${narrative.narrativeText()}</p>
                                <p class="vrb-narrative-meta">
                                    Verified claims: <strong class="b3c-num">${narrative.verifiedClaims()}</strong> /
                                    <strong class="b3c-num">${narrative.totalClaims()}</strong>
                                    (unverified: <strong class="b3c-num">${narrative.unverifiedClaims()}</strong>)
                                </p>
                            @else
                                <p class="vrb-narrative-text">${narrative.unavailableReason()}</p>
                            @endif
                        </section>
                    @endif

                    @if (preview != null)
                        <section class="b3c-box b3c-box--flush" aria-labelledby="vrb-preview-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="vrb-preview-title">Live sis_query preview</h2>
                                <span class="b3c-box__meta">
                                    <span class="b3c-num">${preview.rows().size()}${preview.truncated() ? "+" : ""}</span> rows ·
                                    <span class="b3c-num">${preview.elapsedMs()}</span> ms
                                </span>
                            </div>
                            <details class="vrb-sql-details">
                                <summary>Compiled read-only T-SQL</summary>
                                <pre class="vrb-sql-code"><code>${preview.compiledSql()}</code></pre>
                            </details>
                            @if (preview.rows().isEmpty())
                                <p class="b3c-box__empty">No rows in your role scope matched this visual query.</p>
                            @else
                                <div class="b3c-box__scroll">
                                    <table class="b3c-table-wide">
                                        <caption class="b3c-sr-only">Live visual report preview rows</caption>
                                        <thead>
                                            <tr>
                                                @for (String col : preview.columns())
                                                    <th scope="col">${col}</th>
                                                @endfor
                                            </tr>
                                        </thead>
                                        <tbody>
                                            @for (Map<String, Object> row : preview.rows())
                                                <tr>
                                                    @for (String col : preview.columns())
                                                        !{var cell = row.get(col);}
                                                        <td data-pii-blur>${cell == null ? "Not on file" : cell.toString()}</td>
                                                    @endfor
                                                </tr>
                                            @endfor
                                        </tbody>
                                    </table>
                                </div>
                            @endif
                        </section>
                    @endif

                    <section class="b3c-box" aria-labelledby="vrb-save-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="vrb-save-title">Save visual report</h2>
                            <span class="b3c-box__meta">Stores compiled block report and visual spec</span>
                        </div>
                        <form method="post" action="/reports/builder/save">
                            @template.layout.csrf()
                            <input type="hidden" name="specJson" value="${specJson}" data-vrb-spec-input>
                            <div class="ai-config">
                                <label for="vrb-title">Report title</label>
                                <div><input id="vrb-title" name="title" type="text" maxlength="200" required value="${saveForm.title()}" data-vrb-source="title"></div>

                                <label for="vrb-description">Description</label>
                                <div><input id="vrb-description" name="description" type="text" maxlength="1000" value="${saveForm.description()}" data-vrb-source="description"></div>

                                <label for="vrb-block-kind">Block kind</label>
                                <div>
                                    <select id="vrb-block-kind" name="blockKind" data-vrb-source="blockKind">
                                        <option value="table" selected="${"table".equals(saveForm.blockKind())}">Table</option>
                                        <option value="metric" selected="${"metric".equals(saveForm.blockKind())}">Metric</option>
                                        <option value="chart" selected="${"chart".equals(saveForm.blockKind())}">Chart</option>
                                    </select>
                                </div>

                                <label for="vrb-block-title">Block title</label>
                                <div><input id="vrb-block-title" name="blockTitle" type="text" maxlength="160" value="${saveForm.blockTitle()}" data-vrb-source="blockTitle"></div>

                                @if (mayShareDistrict)
                                    <label for="vrb-shared">Share district-wide</label>
                                    <div><input id="vrb-shared" name="sharedWithDistrict" type="checkbox" value="true" checked="${saveForm.sharedWithDistrict()}"></div>
                                @endif
                            </div>
                            <div class="ai-form-actions">
                                <button type="submit" class="app-button app-button--main">Save visual report</button>
                                @if (loadedReportId != null)
                                    <a class="app-button app-button--standard" href="/reports/${loadedReportId}">Open saved report</a>
                                @endif
                            </div>
                        </form>
                    </section>
                </div>
            </div>
        </div>
        <script src="${org.hydrogen.web.ui.AssetManifest.url("/js/islands/visual_report_builder.js")}" defer nonce="${cspNonce}"></script>
    `
)
