@import org.hydrogen.web.dataworkspace.DataWorkspacePage
@param DataWorkspacePage page
@template.layout.b3c_shell(
    pageTitle = "Data Workspace",
    districtName = page.districtName(),
    schoolName = page.scopeLabel(),
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.currentPath(),
    activeModule = "Data",
    heading = "Data Workspace",
    stepper = @`
        <span class="b3c-list-meta">
            <b class="b3c-num">${page.totalViews()}</b> views ·
            <b class="b3c-num">${page.totalSavedQueries()}</b> saved
        </span>
    `,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item is-active" href="/data" aria-current="page">SQL Workspace</a></li>
            <li><a class="b3c-tree-item" href="#sis-sql-editor">SQL Editor</a></li>
            <li><a class="b3c-tree-item" href="#sis-results-region">Results</a></li>
        </ul>
    `,
    main = @`
        @if(page.notice() != null && !page.notice().isBlank())
            <div class="app-notice app-notice--success" role="status">
                <div class="app-notice__body">${page.notice()}</div>
            </div>
        @endif

        <div class="sis-workspace" data-workspace>
            <aside class="sis-workspace__catalog" aria-label="Schema catalog and saved queries" data-catalog-pane>
                <div class="sis-catalog-tabs" role="tablist" aria-label="Catalog sections">
                    <button type="button"
                            role="tab"
                            id="sis-tab-views"
                            class="sis-catalog-tab"
                            aria-selected="true"
                            aria-controls="sis-panel-views"
                            data-catalog-tab="views">
                        @template.layout.icon(name = "table_rows")Views (${page.totalViews()})
                    </button>
                    <button type="button"
                            role="tab"
                            id="sis-tab-saved"
                            class="sis-catalog-tab"
                            aria-selected="false"
                            aria-controls="sis-panel-saved"
                            data-catalog-tab="saved">
                        @template.layout.icon(name = "bookmark")Saved (${page.totalSavedQueries()})
                    </button>
                </div>

                <div id="sis-panel-views"
                     class="sis-catalog-panel"
                     role="tabpanel"
                     aria-labelledby="sis-tab-views"
                     data-catalog-panel="views">
                    <div class="sis-catalog-search app-field">
                        <label for="sis-catalog-filter" class="app-field__label visually-hidden">Filter views or columns</label>
                        <input id="sis-catalog-filter"
                               type="search"
                               class="app-field__input"
                               placeholder="Filter views or columns"
                               autocomplete="off"
                               data-catalog-filter>
                    </div>

                    @if(!page.reportingViews().isEmpty())
                        <div class="sis-catalog-group" data-catalog-group="reporting">
                            <h2 class="sis-catalog-group__heading">Reporting views</h2>
                            @for(var view : page.reportingViews())
                                <details class="sis-catalog-item"
                                         data-catalog-relation
                                         data-relation-name="${view.qualifiedName()}"
                                         data-search-text="${view.searchText()}">
                                    <summary class="sis-catalog-item__summary">
                                        <span class="app-code sis-catalog-item__name">${view.qualifiedName()}</span>
                                        <span class="sis-catalog-tag">${view.columns().size()} cols</span>
                                    </summary>
                                    <div class="sis-catalog-item__body">
                                        <p class="sis-catalog-item__desc">${view.description()}</p>
                                        <div class="sis-catalog-item__actions">
                                            <button type="button"
                                                    class="app-button app-button--outlined sis-catalog-btn"
                                                    data-insert-sql="${view.qualifiedName()}">
                                                <span class="app-button__label">Insert name</span>
                                            </button>
                                            <button type="button"
                                                    class="app-button app-button--outlined sis-catalog-btn"
                                                    data-sample-sql="${view.sampleSql()}">
                                                <span class="app-button__label">Sample query</span>
                                            </button>
                                        </div>
                                        <ul class="sis-catalog-columns">
                                            @for(var col : view.columns())
                                                <li>
                                                    <button type="button"
                                                            class="sis-catalog-col"
                                                            data-insert-sql="${col.name()}"
                                                            title="Insert ${col.name()}">
                                                        <span class="sis-catalog-col__head">
                                                            <span class="app-code sis-catalog-col__name">${col.name()}</span>
                                                            <span class="sis-catalog-col__type">${col.dataType()}</span>
                                                        </span>
                                                    </button>
                                                </li>
                                            @endfor
                                        </ul>
                                    </div>
                                </details>
                            @endfor
                        </div>
                    @endif

                    @if(!page.planViews().isEmpty())
                        <div class="sis-catalog-group" data-catalog-group="plans">
                            <h2 class="sis-catalog-group__heading">IEP &amp; 504 plan views</h2>
                            @for(var view : page.planViews())
                                <details class="sis-catalog-item"
                                         data-catalog-relation
                                         data-relation-name="${view.qualifiedName()}"
                                         data-search-text="${view.searchText()}">
                                    <summary class="sis-catalog-item__summary">
                                        <span class="app-code sis-catalog-item__name">${view.qualifiedName()}</span>
                                        <span class="sis-catalog-tag">${view.columns().size()} cols</span>
                                    </summary>
                                    <div class="sis-catalog-item__body">
                                        <p class="sis-catalog-item__desc">${view.description()}</p>
                                        <div class="sis-catalog-item__actions">
                                            <button type="button"
                                                    class="app-button app-button--outlined sis-catalog-btn"
                                                    data-insert-sql="${view.qualifiedName()}">
                                                <span class="app-button__label">Insert name</span>
                                            </button>
                                            <button type="button"
                                                    class="app-button app-button--outlined sis-catalog-btn"
                                                    data-sample-sql="${view.sampleSql()}">
                                                <span class="app-button__label">Sample query</span>
                                            </button>
                                        </div>
                                        <ul class="sis-catalog-columns">
                                            @for(var col : view.columns())
                                                <li>
                                                    <button type="button"
                                                            class="sis-catalog-col"
                                                            data-insert-sql="${col.name()}"
                                                            title="Insert ${col.name()}">
                                                        <span class="sis-catalog-col__head">
                                                            <span class="app-code sis-catalog-col__name">${col.name()}</span>
                                                            <span class="sis-catalog-col__type">${col.dataType()}</span>
                                                        </span>
                                                    </button>
                                                </li>
                                            @endfor
                                        </ul>
                                    </div>
                                </details>
                            @endfor
                        </div>
                    @endif

                    <p class="admin-list__empty sis-catalog-empty" hidden data-catalog-empty>
                        No views or columns match that filter.
                    </p>
                </div>

                <div id="sis-panel-saved"
                     class="sis-catalog-panel"
                     role="tabpanel"
                     aria-labelledby="sis-tab-saved"
                     data-catalog-panel="saved"
                     hidden>
                    <div class="sis-saved-section">
                        <h2 class="sis-catalog-group__heading">My queries</h2>
                        @if(page.myQueries().isEmpty())
                            <p class="admin-list__empty">No saved queries yet.</p>
                        @else
                            <ul class="sis-saved-list">
                                @for(var sq : page.myQueries())
                                    <li class="sis-saved-item">
                                        <div class="sis-saved-item__head">
                                            <strong class="sis-saved-item__name">${sq.title()}</strong>
                                            <span class="sis-catalog-tag">${sq.visibilityLabel()}</span>
                                        </div>
                                        @if(sq.description() != null && !sq.description().isBlank())
                                            <p class="sis-saved-item__desc">${sq.description()}</p>
                                        @endif
                                        <div class="sis-saved-item__actions">
                                            <form method="post" action="/data/run">
                                                @template.layout.csrf()
                                                <input type="hidden" name="savedQueryId" value="${sq.id()}">
                                                <button type="submit" class="app-button app-button--raised sis-catalog-btn">
                                                    <span class="app-button__label">Open &amp; run</span>
                                                </button>
                                            </form>
                                            <a href="/data?savedQueryId=${sq.id()}" class="app-button app-button--outlined sis-catalog-btn">
                                                <span class="app-button__label">Load</span>
                                            </a>
                                            <form method="post" action="/data/saved/${sq.id()}/delete">
                                                @template.layout.csrf()
                                                <button type="submit" class="app-button app-button--outlined app-button--danger sis-catalog-btn">
                                                    @template.layout.icon(name = "delete")<span class="app-button__label">Delete</span>
                                                </button>
                                            </form>
                                        </div>
                                    </li>
                                @endfor
                            </ul>
                        @endif
                    </div>

                    <div class="sis-saved-section">
                        <h2 class="sis-catalog-group__heading">Shared district queries</h2>
                        @if(page.sharedQueries().isEmpty())
                            <p class="admin-list__empty">No shared queries available yet.</p>
                        @else
                            <ul class="sis-saved-list">
                                @for(var sq : page.sharedQueries())
                                    <li class="sis-saved-item">
                                        <div class="sis-saved-item__head">
                                            <strong class="sis-saved-item__name">${sq.title()}</strong>
                                            <span class="sis-catalog-tag">${sq.visibilityLabel()}</span>
                                        </div>
                                        <p class="sis-saved-item__meta">By ${sq.authorName()}</p>
                                        @if(sq.description() != null && !sq.description().isBlank())
                                            <p class="sis-saved-item__desc">${sq.description()}</p>
                                        @endif
                                        <div class="sis-saved-item__actions">
                                            <form method="post" action="/data/run">
                                                @template.layout.csrf()
                                                <input type="hidden" name="savedQueryId" value="${sq.id()}">
                                                <button type="submit" class="app-button app-button--raised sis-catalog-btn">
                                                    <span class="app-button__label">Open &amp; run</span>
                                                </button>
                                            </form>
                                            <a href="/data?savedQueryId=${sq.id()}" class="app-button app-button--outlined sis-catalog-btn">
                                                <span class="app-button__label">Load</span>
                                            </a>
                                        </div>
                                    </li>
                                @endfor
                            </ul>
                        @endif
                    </div>
                </div>
            </aside>

            <section class="sis-workspace__main" aria-label="SQL editor and results">
                <div class="sis-workspace__toolbar">
                    <div class="sis-workspace__actions">
                        <button type="submit" form="sis-query-form" class="app-button app-button--raised" data-run-query="true">
                            @template.layout.icon(name = "play_arrow")<span class="app-button__label">Run (Ctrl+Enter)</span>
                        </button>

                        <button type="button"
                                class="app-button app-button--outlined"
                                data-save-toggle="true"
                                aria-expanded="${page.saveFormOpen() ? "true" : "false"}"
                                aria-controls="sis-save-panel">
                            @template.layout.icon(name = "save")<span class="app-button__label">Save query</span>
                        </button>

                        <button type="submit"
                                form="sis-query-form"
                                formaction="/data/export.csv"
                                formmethod="post"
                                class="app-button app-button--outlined">
                            @template.layout.icon(name = "download")<span class="app-button__label">Export CSV</span>
                        </button>

                        <button type="button"
                                class="app-button app-button--outlined"
                                data-catalog-toggle="true"
                                aria-expanded="true">
                            @template.layout.icon(name = "menu_open")<span class="app-button__label">Hide catalog</span>
                        </button>
                    </div>

                    <span class="app-chip sis-scope-badge"
                          title="Every query runs under your active SIS role scope via sis_query.">
                        ${page.scopeLabel()}
                    </span>
                </div>

                <div id="sis-save-panel" class="sis-save-panel" data-save-panel hidden="${!page.saveFormOpen()}">
                    <h2 class="sis-save-panel__heading">Save query</h2>
                    @if(page.saveForm().hasProblems())
                        <div role="alert" class="sis-form-errors">
                            <ul>
                                @for(var problem : page.saveForm().problems())
                                    <li>${problem.message()}</li>
                                @endfor
                            </ul>
                        </div>
                    @endif
                    <form method="post" action="/data/saved" class="sis-stack-form" data-saved-query-form="true">
                        @template.layout.csrf()
                        <input type="hidden" name="sql" value="${page.sql()}" data-sync-sql-input="true">
                        <div class="sis-save-form-grid">
                            <div class="app-field">
                                <label for="sis-save-title" class="app-field__label">Title (required)</label>
                                <input id="sis-save-title"
                                       type="text"
                                       name="title"
                                       class="app-field__input"
                                       maxlength="200"
                                       required
                                       value="${page.saveForm().v("title")}">
                            </div>
                            <div class="app-field">
                                <label for="sis-save-desc" class="app-field__label">Description</label>
                                <input id="sis-save-desc"
                                       type="text"
                                       name="description"
                                       class="app-field__input"
                                       maxlength="1000"
                                       value="${page.saveForm().v("description")}">
                            </div>
                        </div>
                        @if(page.canShareDistrict())
                            <label class="sis-checkbox-label">
                                <input type="checkbox"
                                       name="sharedWithDistrict"
                                       value="1"
                                       checked="${page.saveForm().is("sharedWithDistrict", "1")}">
                                <span>Share with the whole district (viewers still see only their own school scope)</span>
                            </label>
                        @endif
                        <div class="sis-save-form-actions">
                            <button type="submit" class="app-button app-button--raised">
                                <span class="app-button__label">Save</span>
                            </button>
                            <button type="button" class="app-button app-button--outlined" data-save-cancel="true">
                                <span class="app-button__label">Cancel</span>
                            </button>
                        </div>
                    </form>
                </div>

                <form id="sis-query-form" method="post" action="/data/run" class="sis-query-form" data-query-form="true">
                    @template.layout.csrf()
                    @if(page.selectedQuery() != null)
                        <input type="hidden" id="sis-saved-query-id" name="savedQueryId" value="${page.selectedQuery().id()}">
                    @else
                        <input type="hidden" id="sis-saved-query-id" name="savedQueryId" value="">
                    @endif

                    <div class="sis-editor-wrap" data-editor-wrap>
                        <div class="sis-editor-head">
                            <label for="sis-sql-editor" class="app-field__label">SQL query</label>
                            <span class="sis-editor-meta">
                                @if(page.selectedQuery() != null)
                                    Loaded: <strong>${page.selectedQuery().title()}</strong> · <a href="/data">Clear</a>
                                @else
                                    Read-only SELECT over reporting.* and reporting_plans.* · Ctrl+Enter to run
                                @endif
                            </span>
                        </div>

                        <textarea id="sis-sql-editor"
                                  name="sql"
                                  class="app-field__input app-field__input--multiline sis-sql-editor"
                                  rows="8"
                                  spellcheck="false"
                                  autocomplete="off"
                                  autocorrect="off"
                                  autocapitalize="off"
                                  placeholder="SELECT TOP 25 sis_id, last_name, first_name FROM reporting.students_v ORDER BY last_name"
                                  data-sql-editor="true">${page.sql()}</textarea>
                    </div>
                </form>

                <div id="sis-results-region" class="sis-results">
                    @if(page.result() != null)
                        @if(page.result().ok())
                            <div class="sis-results-meta" role="status">
                                <span>
                                    <strong class="b3c-num">${page.result().rowCount()}</strong>
                                    @if(page.result().rowCount() == 1) row @else rows @endif
                                </span>
                                <span>· <span class="b3c-num">${page.result().durationMs()}</span> ms</span>
                                @if(page.result().queryLogId() != null)
                                    <span>· Run #<span class="b3c-num">${page.result().queryLogId()}</span></span>
                                @endif
                            </div>

                            @if(page.result().truncated())
                                <div class="app-notice app-notice--warning sis-results-banner" role="status">
                                    <div class="app-notice__body">
                                        @template.layout.icon(name = "warning")
                                        Results capped at <strong class="b3c-num">${page.previewRowCap()}</strong> rows.
                                        Use <strong>Export CSV</strong> for up to <strong class="b3c-num">${page.exportRowCap()}</strong> rows,
                                        or add a narrower <span class="app-code">WHERE</span> / <span class="app-code">TOP</span> clause.
                                    </div>
                                </div>
                            @endif

                            @if(page.result().rows().isEmpty())
                                <p class="admin-list__empty">Query returned 0 rows.</p>
                            @else
                                <div class="sis-results-scroll">
                                    <table class="admin-list__table sis-results-table">
                                        <thead>
                                            <tr>
                                                @for(var col : page.result().columns())
                                                    <th scope="col">${col}</th>
                                                @endfor
                                            </tr>
                                        </thead>
                                        <tbody>
                                            @for(var row : page.result().rows())
                                                <tr>
                                                    @for(var col : page.result().columns())
                                                        !{var formatted = DataWorkspacePage.formatCell(row.get(col));}
                                                        <td data-pii-blur>
                                                            @if(formatted == null)
                                                                <span class="sis-null">NULL</span>
                                                            @else
                                                                ${formatted}
                                                            @endif
                                                        </td>
                                                    @endfor
                                                </tr>
                                            @endfor
                                        </tbody>
                                    </table>
                                </div>
                            @endif
                        @else
                            <div role="alert" class="app-notice app-notice--error sis-results-error">
                                <div class="app-notice__body">
                                    @template.layout.icon(name = "error")
                                    <strong>Query could not run:</strong> ${page.result().errorMessage()}
                                    @if(page.result().errorCode() != null)
                                        <span class="app-code">${page.result().errorCode()}</span>
                                    @endif
                                </div>
                            </div>
                        @endif
                    @else
                        <p class="admin-list__help sis-results-empty">
                            @if(page.selectedQuery() != null)
                                Loaded “${page.selectedQuery().title()}”. Press <strong>Run (Ctrl+Enter)</strong> to execute it under your current scope.
                            @else
                                Choose a view or saved query on the left, or write a <span class="app-code">SELECT</span> query above and press <strong>Run (Ctrl+Enter)</strong>.
                            @endif
                        </p>
                    @endif
                </div>
            </section>
        </div>

        <script src="/js/data_workspace.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
    `,
    rail = @`
        <a class="b3c-primary" href="/data">New blank query</a>
        <h2 class="b3c-act-head">Workspace limits</h2>
        <ul class="b3c-act-list">
            <li><span class="b3c-act-link">Preview cap: ${page.previewRowCap()} rows</span></li>
            <li><span class="b3c-act-link">CSV export cap: ${page.exportRowCap()} rows</span></li>
            <li><span class="b3c-act-link">Read-only sis_query views</span></li>
        </ul>
    `
)
