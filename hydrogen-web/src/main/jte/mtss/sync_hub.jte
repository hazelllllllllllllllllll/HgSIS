@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.mtss.MtssSyncModels.SyncHubDashboard
@import org.hydrogen.domain.mtss.MtssSyncModels.SyncPreviewResult
@import org.hydrogen.domain.mtss.MtssSyncModels.SyncSourceKind
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param SyncHubDashboard dashboard
@param List<SchoolOption> schools
@param List<SyncSourceKind> sisExportKinds
@param List<SyncSourceKind> screenerKinds
@param List<SyncSourceKind> csvKinds
@param SyncPreviewResult previewResult = null
@param String notice = null
@param String error = null

@template.layout.district_admin_shell(
    pageTitle = "MTSS Data Sync Hub",
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "District Settings",
    activeSection = "mtss_sync",
    heading = "MTSS data sync hub",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${dashboard.activeStudentsCount()}</b> active students · <b class="b3c-num">${dashboard.totalSyncRuns()}</b> sync runs logged · Host SIS, universal screeners, and Ed-Fi</span>`,
    headerActions = @`
        <form method="post" action="/district/mtss-sync/recalculate-ews" class="msync-inline-form">
            @template.layout.csrf()
            <button type="submit" class="app-button app-button--standard">
                @template.layout.icon(name = "sync")
                <span>Recalculate EWS now</span>
            </button>
        </form>
        <a class="app-button app-button--main" href="#msync-upload-card">
            @template.layout.icon(name = "upload_file")
            <span>Upload CSV</span>
        </a>
    `,
    extraCss = "/css/mtss_sync.css",
    main = @`
        <div class="msync-stack">
            @if (notice != null && !notice.isBlank())
                <div class="msync-banner msync-banner--ok" role="status">
                    @template.layout.icon(name = "check")
                    <span>${notice}</span>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="msync-banner msync-banner--error" role="alert">
                    @template.layout.icon(name = "warning")
                    <span>${error}</span>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="MTSS data sync summary">
                <div>
                    <dt>Synced students</dt>
                    <dd class="b3c-num">${dashboard.activeStudentsCount()}</dd>
                </div>
                <div>
                    <dt>Sync runs logged</dt>
                    <dd class="b3c-num">${dashboard.totalSyncRuns()}</dd>
                </div>
                <div>
                    <dt>Ed-Fi / MiDataHub</dt>
                    <dd>
                        @if (dashboard.edFiStatus().configured())
                            <span class="b3c-chip b3c-chip--ok">${dashboard.edFiStatus().label()}</span>
                        @else
                            <span class="b3c-chip">${dashboard.edFiStatus().label()}</span>
                        @endif
                    </dd>
                </div>
            </dl>

            @if (previewResult != null)
                <section class="b3c-box msync-result" role="status" aria-labelledby="msync-result-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="msync-result-title">
                            ${previewResult.dryRun() ? "Dry-run preview" : "Sync run completed"} — ${previewResult.sourceLabel()}
                        </h2>
                        <div class="msync-result__badges">
                            <span class="b3c-chip">${previewResult.sourceKind().label()}</span>
                            @if (previewResult.dryRun())
                                <span class="b3c-chip b3c-chip--warn">Preview only</span>
                            @else
                                <span class="b3c-chip b3c-chip--ok">Committed</span>
                            @endif
                            @if (previewResult.ewsRecalculated())
                                <span class="b3c-chip b3c-chip--ok">EWS refreshed</span>
                            @endif
                        </div>
                    </div>

                    <dl class="msync-metrics" aria-label="Import counts">
                        <div class="msync-metrics__item">
                            <dt>Total rows</dt>
                            <dd class="b3c-num">${previewResult.rowsTotal()}</dd>
                        </div>
                        <div class="msync-metrics__item">
                            <dt>Matched</dt>
                            <dd class="b3c-num">${previewResult.rowsMatched()}</dd>
                        </div>
                        <div class="msync-metrics__item">
                            <dt>Upserted</dt>
                            <dd class="b3c-num">${previewResult.rowsUpserted()}</dd>
                        </div>
                        <div class="msync-metrics__item">
                            <dt>Skipped</dt>
                            <dd class="b3c-num">${previewResult.rowsSkipped()}</dd>
                        </div>
                    </dl>

                    @if (!previewResult.issues().isEmpty())
                        <div class="b3c-box__scroll">
                            <table class="b3c-table-wide">
                                <caption class="b3c-sr-only">Row-level validation issues from the latest CSV sync run</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">CSV row</th>
                                        <th scope="col">Identifier</th>
                                        <th scope="col">Validation message</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var issue : previewResult.issues())
                                        <tr>
                                            <td class="b3c-num">${issue.rowNumber()}</td>
                                            <td><code class="msync-code">${issue.identifier().isBlank() ? "—" : issue.identifier()}</code></td>
                                            <td>${issue.message()}</td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>
            @endif

            <section class="b3c-box" id="msync-upload-card" aria-labelledby="msync-upload-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="msync-upload-title">Upload &amp; preview CSV sync</h2>
                    <span class="b3c-box__meta">RFC-4180 UTF-8 CSV · Up to 50,000 rows (10 MB)</span>
                </div>

                <form method="post" action="/district/mtss-sync/import" enctype="multipart/form-data" class="msync-form">
                    @template.layout.csrf()

                    <div class="msync-form-grid">
                        <label class="msync-field">
                            <span class="msync-field__label">Data source preset</span>
                            <select class="msync-select" name="sourceKind" required>
                                <optgroup label="Host SIS Exports">
                                    @for (var kind : sisExportKinds)
                                        <option value="${kind.dbValue()}">${kind.label()}</option>
                                    @endfor
                                </optgroup>
                                <optgroup label="Universal Screeners &amp; Assessment Warehouses">
                                    @for (var kind : screenerKinds)
                                        <option value="${kind.dbValue()}">${kind.label()}</option>
                                    @endfor
                                </optgroup>
                            </select>
                        </label>

                        <label class="msync-field">
                            <span class="msync-field__label">Default building (optional)</span>
                            <select class="msync-select" name="schoolId">
                                <option value="">Match from CSV or existing student record</option>
                                @for (var sc : schools)
                                    <option value="${sc.id()}">${sc.name()}</option>
                                @endfor
                            </select>
                        </label>

                        <label class="msync-field msync-form-grid--full">
                            <span class="msync-field__label">CSV file</span>
                            <input class="msync-file" type="file" name="file" accept=".csv,text/csv" required>
                        </label>
                    </div>

                    <div class="msync-checks">
                        <label class="msync-check">
                            <input type="checkbox" name="dryRun" value="true" checked>
                            <span class="msync-check__text">
                                <strong>Dry-run preview only</strong>
                                <span class="msync-hint">Validate every row and inspect warnings before saving student records.</span>
                            </span>
                        </label>
                        <label class="msync-check">
                            <input type="checkbox" name="recalculateEws" value="true" checked>
                            <span class="msync-check__text">
                                <strong>Recalculate Early Warning (EWS) after import</strong>
                                <span class="msync-hint">Refresh attendance, behavior, and course risk tiers for affected buildings.</span>
                            </span>
                        </label>
                    </div>

                    <div class="msync-actions">
                        <button type="submit" class="app-button app-button--main">
                            @template.layout.icon(name = "upload_file")
                            <span>Run CSV sync</span>
                        </button>
                    </div>
                </form>

                <div class="msync-templates" aria-labelledby="msync-templates-title">
                    <p class="msync-templates__heading" id="msync-templates-title">Download sample CSV templates</p>
                    <ul class="msync-template-list">
                        @for (var kind : csvKinds)
                            <li>
                                <a class="msync-template-link" href="/district/mtss-sync/templates/${kind.dbValue()}.csv">
                                    @template.layout.icon(name = "download")
                                    <span>${kind.label()}</span>
                                </a>
                            </li>
                        @endfor
                    </ul>
                </div>
            </section>

            <section class="b3c-box" aria-labelledby="msync-connectors-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="msync-connectors-title">Automated connectors &amp; EWS refresh</h2>
                    <span class="b3c-box__meta">Keep rosters, single sign-on, and risk tiers in lockstep</span>
                </div>

                <div class="msync-connector-grid">
                    <article class="msync-connector-card">
                        <div class="msync-connector-card__top">
                            <h3 class="msync-connector-card__title">
                                @template.layout.icon(name = "cloud")
                                <span>MiDataHub (Ed-Fi)</span>
                            </h3>
                            @if (dashboard.edFiStatus().configured())
                                <span class="b3c-chip b3c-chip--ok">${dashboard.edFiStatus().label()}</span>
                            @else
                                <span class="b3c-chip">${dashboard.edFiStatus().label()}</span>
                            @endif
                        </div>
                        <p class="msync-hint">${dashboard.edFiStatus().endpointSummary()}</p>
                        <div class="msync-connector-card__foot">
                            <a class="app-button app-button--standard" href="/integrations/midatahub">
                                @template.layout.icon(name = "open_in_new")
                                <span>Open MiDataHub</span>
                            </a>
                        </div>
                    </article>

                    <article class="msync-connector-card">
                        <div class="msync-connector-card__top">
                            <h3 class="msync-connector-card__title">
                                @template.layout.icon(name = "group")
                                <span>OneRoster + Clever</span>
                            </h3>
                            <span class="b3c-chip">Rostering</span>
                        </div>
                        <p class="msync-hint">Sync district schools, students, staff, and sections from your rostering hub.</p>
                        <div class="msync-connector-card__foot">
                            <a class="app-button app-button--standard" href="/integrations/rostering">
                                @template.layout.icon(name = "open_in_new")
                                <span>Open Rostering</span>
                            </a>
                        </div>
                    </article>

                    <article class="msync-connector-card">
                        <div class="msync-connector-card__top">
                            <h3 class="msync-connector-card__title">
                                @template.layout.icon(name = "lock")
                                <span>OIDC / SAML SSO</span>
                            </h3>
                            <span class="b3c-chip">Identity</span>
                        </div>
                        <p class="msync-hint">Let teachers and interventionists sign in with their district identity provider.</p>
                        <div class="msync-connector-card__foot">
                            <a class="app-button app-button--standard" href="/district/security/sso">
                                @template.layout.icon(name = "open_in_new")
                                <span>Open SSO</span>
                            </a>
                        </div>
                    </article>

                    <article class="msync-connector-card">
                        <div class="msync-connector-card__top">
                            <h3 class="msync-connector-card__title">
                                @template.layout.icon(name = "insights")
                                <span>Early Warning (EWS)</span>
                            </h3>
                            <span class="b3c-chip">ABC Tiers</span>
                        </div>
                        <p class="msync-hint">Recompute district-wide attendance, behavior, and course risk tiers immediately.</p>
                        <div class="msync-connector-card__foot">
                            <form method="post" action="/district/mtss-sync/recalculate-ews" class="msync-inline-form">
                                @template.layout.csrf()
                                <button type="submit" class="app-button app-button--main">
                                    @template.layout.icon(name = "sync")
                                    <span>Recalculate EWS now</span>
                                </button>
                            </form>
                        </div>
                    </article>
                </div>
            </section>

            <section class="b3c-box" aria-labelledby="msync-profiles-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="msync-profiles-title">Saved mapping profiles</h2>
                    <span class="b3c-box__meta">Reusable column mappings for recurring SFTP &amp; CSV exports</span>
                </div>

                @if (!dashboard.profiles().isEmpty())
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Saved MTSS inbound CSV mapping profiles</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Profile name</th>
                                    <th scope="col">Source preset</th>
                                    <th scope="col">Mapping JSON</th>
                                    <th scope="col">Updated</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var profile : dashboard.profiles())
                                    <tr>
                                        <td><strong>${profile.profileName()}</strong></td>
                                        <td><span class="b3c-chip">${profile.sourceKind().label()}</span></td>
                                        <td><code class="msync-code">${profile.mappingJson()}</code></td>
                                        <td>${profile.updatedAtFormatted()}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif

                <form method="post" action="/district/mtss-sync/profiles" class="msync-form msync-form--spaced">
                    @template.layout.csrf()
                    <div class="msync-form-grid">
                        <label class="msync-field">
                            <span class="msync-field__label">Profile name</span>
                            <input class="msync-input" type="text" name="profileName" required maxlength="120"
                                   placeholder="e.g. Nightly Host SIS Attendance">
                        </label>
                        <label class="msync-field">
                            <span class="msync-field__label">Source preset</span>
                            <select class="msync-select" name="sourceKind" required>
                                <optgroup label="Host SIS Exports">
                                    @for (var kind : sisExportKinds)
                                        <option value="${kind.dbValue()}">${kind.label()}</option>
                                    @endfor
                                </optgroup>
                                <optgroup label="Universal Screeners &amp; Assessment Warehouses">
                                    @for (var kind : screenerKinds)
                                        <option value="${kind.dbValue()}">${kind.label()}</option>
                                    @endfor
                                </optgroup>
                            </select>
                        </label>
                        <label class="msync-field msync-form-grid--full">
                            <span class="msync-field__label">Column mapping JSON (optional)</span>
                            <input class="msync-input msync-code" type="text" name="mappingJson"
                                   placeholder="{&quot;sis_id&quot;:&quot;StudentNumber&quot;,&quot;attendance_date&quot;:&quot;Date&quot;,&quot;status_code&quot;:&quot;Code&quot;}">
                        </label>
                    </div>
                    <div class="msync-actions">
                        <button type="submit" class="app-button app-button--standard">
                            @template.layout.icon(name = "save")
                            <span>Save mapping profile</span>
                        </button>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="msync-runs-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="msync-runs-title">Recent sync runs</h2>
                    <span class="b3c-box__meta">Latest 20 dry-run previews and committed imports</span>
                </div>

                @if (dashboard.recentRuns().isEmpty())
                    <p class="b3c-box__empty">No inbound sync runs have been logged yet. Upload a CSV above with dry-run enabled to validate your first file.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Recent MTSS inbound data sync runs</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Started</th>
                                    <th scope="col">Source preset</th>
                                    <th scope="col">File / label</th>
                                    <th scope="col">Mode</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Matched / saved / skipped</th>
                                    <th scope="col">Run by</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var run : dashboard.recentRuns())
                                    <tr>
                                        <td>${run.startedAtFormatted()}</td>
                                        <td><span class="b3c-chip">${run.sourceKind().label()}</span></td>
                                        <td><strong>${run.sourceLabel()}</strong></td>
                                        <td>
                                            @if (run.dryRun())
                                                <span class="b3c-chip b3c-chip--warn">${run.modeLabel()}</span>
                                            @else
                                                <span class="b3c-chip">${run.modeLabel()}</span>
                                            @endif
                                        </td>
                                        <td>
                                            @if ("completed".equals(run.status()))
                                                <span class="b3c-chip b3c-chip--ok">${run.statusLabel()}</span>
                                            @elseif ("failed".equals(run.status()))
                                                <span class="b3c-chip b3c-chip--alert">${run.statusLabel()}</span>
                                            @else
                                                <span class="b3c-chip">${run.statusLabel()}</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num">
                                            ${run.rowsMatched()} / ${run.rowsUpserted()} / ${run.rowsSkipped()}
                                            <span class="msync-hint">(${run.rowsTotal()} total)</span>
                                        </td>
                                        <td>${run.startedByName()}</td>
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
