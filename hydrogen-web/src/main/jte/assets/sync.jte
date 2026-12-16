@import java.util.List
@import org.hydrogen.domain.assets.AssetAccessService.DeskAccess
@import org.hydrogen.domain.assets.AssetPhase2Models
@import org.hydrogen.domain.assets.AssetPhase2Models.LostStolenWebhookRow
@import org.hydrogen.domain.assets.AssetPhase2Models.MdmSyncPreview
@import org.hydrogen.domain.assets.AssetPhase2Models.SyncBatchHistoryRow
@import org.hydrogen.domain.assets.AssetPhase2Models.SyncConsoleKpis
@import org.hydrogen.domain.assets.AssetPhase2Models.SyncProfileView
@import org.hydrogen.domain.assets.AssetPhase2Models.WebhookAuditKpis
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess access
@param String tab = "profiles"
@param SyncConsoleKpis kpis
@param List<SyncProfileView> profiles
@param List<SyncBatchHistoryRow> batches
@param MdmSyncPreview preview = null
@param String actionFilter = "all"
@param List<LostStolenWebhookRow> webhooks
@param WebhookAuditKpis webhookKpis
@param String eventType = ""
@param String webhookStatus = ""
@param String query = ""
@param List<SchoolOption> schools
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "MDM sync",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Assets",
    heading = "MDM sync",
    focusMode = access.reachNoneOnly(),
    stepper = @`<span class="b3c-list-meta">Directory sync &amp; webhook audit · <b>${schoolName}</b></span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/assets/sync/export.csv">@template.layout.icon(name = "download")Download GAM CSV</a>`,
    pivots = @`@template.assets.pivots(access = access, current = "sync")`,
    extraCss = "/css/assets.css",
    main = @`
        <div class="ast-page">
            <nav class="ast-subnav" aria-label="MDM sync sections">
                <a class="app-button ${"profiles".equals(tab) ? "app-button--main" : "app-button--standard"}"
                   href="/assets/sync?tab=profiles"
                   aria-current="${"profiles".equals(tab) ? "page" : null}">Profiles and CSV</a>
                <a class="app-button ${"batches".equals(tab) ? "app-button--main" : "app-button--standard"}"
                   href="/assets/sync?tab=batches"
                   aria-current="${"batches".equals(tab) ? "page" : null}">Batches</a>
                <a class="app-button ${"webhooks".equals(tab) ? "app-button--main" : "app-button--standard"}"
                   href="/assets/sync?tab=webhooks"
                   aria-current="${"webhooks".equals(tab) ? "page" : null}">Webhook audit</a>
            </nav>

            @if (notice != null && !notice.isBlank())
                <div class="ast-banner ast-banner--ok" role="status"><p class="ast-banner__title">${notice}</p></div>
            @elseif (error != null && !error.isBlank())
                <div class="ast-banner ast-banner--danger" role="alert"><p class="ast-banner__title">${error}</p></div>
            @elseif ("batches".equals(tab) && preview != null && "preview".equals(preview.status()))
                <div class="ast-banner ${preview.discrepancyCount() > 0 ? "ast-banner--warn" : ""}" role="status">
                    <div>
                        <p class="ast-banner__title">Dry-run preview · @if (preview.discrepancyCount() > 0)<span class="b3c-num">${preview.discrepancyCount()}</span> custody discrepancies require review@else zero assets changed yet@endif</p>
                        <p class="ast-banner__text">Batch <span class="b3c-num">#${preview.batchId()}</span> · ${preview.profileDisplayName()} · SHA-256 <span class="b3c-num">${preview.sha256Hex().substring(0, 12)}</span></p>
                    </div>
                    <div class="ast-banner__actions">
                        <form method="post" action="/assets/sync/commit" class="ast-inline-form">
                            @template.layout.csrf()
                            <input type="hidden" name="batchId" value="${preview.batchId()}">
                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "check")Commit sync</button>
                        </form>
                    </div>
                </div>
            @elseif ("webhooks".equals(tab))
                @if (webhookKpis.failedCount() > 0)
                    <div class="ast-banner ast-banner--danger" role="alert">
                        <p class="ast-banner__title"><span class="b3c-num">${webhookKpis.failedCount()}</span> failed outbound asset webhooks · retry below</p>
                    </div>
                @else
                    <div class="ast-banner" role="status">
                        <p class="ast-banner__title">FERPA-minimized outbound payloads · device identifiers only, zero student PII</p>
                    </div>
                @endif
            @endif

            @if ("profiles".equals(tab))
                <dl class="b3c-figures" aria-label="MDM sync summary">
                    <div>
                        <dt>Active profiles</dt>
                        <dd class="b3c-num">${kpis.activeProfiles()}</dd>
                    </div>
                    <div class="ast-fig--ok">
                        <dt>Devices synced (30d)</dt>
                        <dd class="b3c-num">${kpis.devicesSynced30d()}</dd>
                    </div>
                    <div class="${kpis.hasActiveLostStolenDiscrepancy() ? "ast-fig--danger" : (kpis.openDiscrepancies() > 0 ? "ast-fig--warn" : "ast-fig--ok")}">
                        <dt>Open discrepancies</dt>
                        <dd class="b3c-num">${kpis.openDiscrepancies()}</dd>
                    </div>
                    <div class="${kpis.failedBatches() > 0 ? "ast-fig--danger" : "ast-fig--ok"}">
                        <dt>Failed batches</dt>
                        <dd class="b3c-num">${kpis.failedBatches()}</dd>
                    </div>
                </dl>

                <div class="b3c-forms">
                    <section class="b3c-box" aria-labelledby="ast-upload-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ast-upload-title">Upload MDM CSV (dry-run preview)</h2>
                            <span class="b3c-box__meta">Google Admin, Apple School Manager / Jamf, Microsoft Intune, or Generic CSV</span>
                        </div>
                        <form method="post" action="/assets/sync/preview" enctype="multipart/form-data" class="ast-form-grid">
                            @template.layout.csrf()
                            <div class="app-field">
                                <label class="app-field__label" for="sync-profile">Sync profile</label>
                                <select class="app-field__select" id="sync-profile" name="profileId" required>
                                    @for (var p : profiles)
                                        <option value="${p.id()}">${p.displayName()} (${AssetPhase2Models.platformLabel(p.mdmPlatform())})</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="sync-school">Default school (for new devices)</label>
                                <select class="app-field__select" id="sync-school" name="schoolId">
                                    @for (var sc : schools)
                                        <option value="${sc.id()}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field ast-form-grid__full">
                                <label class="app-field__label" for="sync-file">CSV file</label>
                                <input class="app-field__input" id="sync-file" name="file" type="file" accept=".csv" required>
                            </div>
                            <div class="ast-form-actions">
                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "upload_file")Upload and preview diff</button>
                            </div>
                        </form>
                    </section>

                    <section class="b3c-box" aria-labelledby="ast-export-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ast-export-title">Export custody annotations</h2>
                            <span class="b3c-box__meta">Formula-safe CSV ready for Google Admin / GAM or Intune upload</span>
                        </div>
                        <form method="get" action="/assets/sync/export.csv" class="ast-form-grid">
                            <div class="app-field">
                                <label class="app-field__label" for="exp-profile">Target profile format</label>
                                <select class="app-field__select" id="exp-profile" name="profileId">
                                    @for (var p : profiles)
                                        <option value="${p.id()}">${p.displayName()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="exp-school">School scope</label>
                                <select class="app-field__select" id="exp-school" name="schoolId">
                                    <option value="">All accessible schools</option>
                                    @for (var sc : schools)
                                        <option value="${sc.id()}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="ast-form-actions">
                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "download")Download GAM CSV</button>
                            </div>
                        </form>
                    </section>
                </div>

                <section class="b3c-box b3c-box--flush" aria-labelledby="ast-profiles-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ast-profiles-title">Configured sync profiles</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${profiles.size()}</span> profiles</span>
                    </div>
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Configured sync profiles">
                        <table class="b3c-table-wide ast-stack">
                            <caption class="b3c-sr-only">Configured sync profiles</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Profile</th>
                                    <th scope="col">Platform</th>
                                    <th scope="col">Transport</th>
                                    <th scope="col">Credentials</th>
                                    <th scope="col">Auto-create</th>
                                    <th scope="col">Lost/stolen disable</th>
                                    <th scope="col">Last sync</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var p : profiles)
                                    <tr>
                                        <td data-label="Profile"><strong>${p.displayName()}</strong> <span class="b3c-quiet b3c-num">${p.profileKey()}</span></td>
                                        <td data-label="Platform"><span class="b3c-chip">${AssetPhase2Models.platformLabel(p.mdmPlatform())}</span></td>
                                        <td data-label="Transport">${p.transportProviderId() != null ? "SPI · " + p.transportProviderId() : "CSV only"}</td>
                                        <td data-label="Credentials">
                                            @if (p.hasCredentials())
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "lock")Sealed via AuthSecrets</span>
                                            @else
                                                <span class="b3c-chip">Not configured</span>
                                            @endif
                                        </td>
                                        <td data-label="Auto-create">${p.autoCreateMissingAssets() ? "Yes" : "No"}</td>
                                        <td data-label="Lost/stolen disable">
                                            <span class="b3c-chip ${p.enableDisableOnLostStolen() ? "b3c-chip--info" : ""}">${p.enableDisableOnLostStolen() ? "Enabled" : "Off"}</span>
                                        </td>
                                        <td data-label="Last sync" class="b3c-num">${p.lastSyncedAt() != null ? p.lastSyncedAt().toString().substring(0, 16).replace('T', ' ') + " UTC" : "-"}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                </section>

                @for (var p : profiles)
                    <section class="b3c-box" aria-labelledby="ast-prof-cfg-${p.id()}">
                        <details>
                            <summary id="ast-prof-cfg-${p.id()}">Configure ${p.displayName()} (${AssetPhase2Models.platformLabel(p.mdmPlatform())})</summary>
                            <form method="post" action="/assets/sync/profiles/${p.id()}" class="ast-form-grid ast-disclosure">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="p-name-${p.id()}">Display name</label>
                                    <input class="app-field__input" id="p-name-${p.id()}" name="displayName" type="text" value="${p.displayName()}" required>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="p-plat-${p.id()}">Platform</label>
                                    <select class="app-field__select" id="p-plat-${p.id()}" name="mdmPlatform">
                                        <option value="google_admin" selected="${"google_admin".equals(p.mdmPlatform())}">Google Admin</option>
                                        <option value="apple_school_manager" selected="${"apple_school_manager".equals(p.mdmPlatform())}">Apple School Manager</option>
                                        <option value="jamf_pro" selected="${"jamf_pro".equals(p.mdmPlatform())}">Jamf Pro</option>
                                        <option value="microsoft_intune" selected="${"microsoft_intune".equals(p.mdmPlatform())}">Microsoft Intune</option>
                                        <option value="generic_csv" selected="${"generic_csv".equals(p.mdmPlatform())}">Generic CSV</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="p-spi-${p.id()}">SPI provider ID (optional)</label>
                                    <input class="app-field__input" id="p-spi-${p.id()}" name="transportProviderId" type="text"
                                           value="${p.transportProviderId() != null ? p.transportProviderId() : ""}" placeholder="Leave blank for CSV only">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="p-cron-${p.id()}">Sync schedule (cron)</label>
                                    <input class="app-field__input b3c-num" id="p-cron-${p.id()}" name="scheduleCron" type="text"
                                           value="${p.scheduleCron() != null ? p.scheduleCron() : ""}" placeholder="0 2 * * *">
                                </div>
                                <div class="app-field ast-form-grid__full">
                                    <label class="app-field__label" for="p-creds-${p.id()}">Credentials (write-only JSON or API token)</label>
                                    <textarea class="app-field__input app-field__input--multiline" id="p-creds-${p.id()}" name="credentialsPlaintext" rows="2"
                                              autocomplete="off" placeholder="Leave blank to keep existing sealed credentials"></textarea>
                                    @if (p.hasCredentials())
                                        <span class="b3c-quiet">Sealed via AuthSecrets · SHA-256 audited · never displayed after save</span>
                                    @endif
                                </div>
                                <label class="app-check">
                                    <input class="app-check__input" type="checkbox" name="autoCreateMissingAssets" value="true" checked="${p.autoCreateMissingAssets()}">
                                    <span>Auto-create missing assets</span>
                                </label>
                                <label class="app-check">
                                    <input class="app-check__input" type="checkbox" name="enableDisableOnLostStolen" value="true" checked="${p.enableDisableOnLostStolen()}">
                                    <span>Trigger disable on lost or stolen</span>
                                </label>
                                <label class="app-check">
                                    <input class="app-check__input" type="checkbox" name="active" value="true" checked="${p.active()}">
                                    <span>Profile active</span>
                                </label>
                                <label class="app-check">
                                    <input class="app-check__input" type="checkbox" name="clearCredentials" value="true">
                                    <span>Clear saved credentials</span>
                                </label>
                                <div class="ast-form-actions">
                                    <button type="submit" class="app-button app-button--main">Save profile</button>
                                </div>
                            </form>
                        </details>
                    </section>
                @endfor

            @elseif ("batches".equals(tab))
                @if (preview != null)
                    <dl class="b3c-figures" aria-label="Dry-run preview breakdown">
                        <div class="ast-fig--ok">
                            <dt>Matched and updated</dt>
                            <dd class="b3c-num">${preview.updatedCount()}</dd>
                        </div>
                        <div>
                            <dt>New devices</dt>
                            <dd class="b3c-num">${preview.createdCount()}</dd>
                        </div>
                        <div>
                            <dt>Skipped (manual lock)</dt>
                            <dd class="b3c-num">${preview.skippedLockedCount()}</dd>
                        </div>
                        <div class="${preview.discrepancyCount() > 0 ? "ast-fig--danger" : "ast-fig--ok"}">
                            <dt>Discrepancies</dt>
                            <dd class="b3c-num">${preview.discrepancyCount()}</dd>
                        </div>
                        <div class="${preview.errorCount() > 0 ? "ast-fig--danger" : "ast-fig--ok"}">
                            <dt>Parse errors</dt>
                            <dd class="b3c-num">${preview.errorCount()}</dd>
                        </div>
                    </dl>

                    <form class="b3c-filter" method="get" action="/assets/sync">
                        <input type="hidden" name="tab" value="batches">
                        <input type="hidden" name="batchId" value="${preview.batchId()}">
                        <div class="app-field ast-filter-field">
                            <label class="app-field__label" for="batch-act">Action filter</label>
                            <select class="app-field__select" id="batch-act" name="actionFilter">
                                <option value="all" selected="${"all".equals(actionFilter)}">All rows</option>
                                <option value="discrepancy" selected="${"discrepancy".equals(actionFilter)}">Discrepancy</option>
                                <option value="error" selected="${"error".equals(actionFilter)}">Error</option>
                                <option value="create" selected="${"create".equals(actionFilter)}">Create</option>
                                <option value="update" selected="${"update".equals(actionFilter)}">Update</option>
                                <option value="skipped_locked" selected="${"skipped_locked".equals(actionFilter)}">Skipped locked</option>
                                <option value="unmatched" selected="${"unmatched".equals(actionFilter)}">Unmatched</option>
                                <option value="unchanged" selected="${"unchanged".equals(actionFilter)}">Unchanged</option>
                            </select>
                        </div>
                        <button type="submit" class="app-button app-button--standard">Apply</button>
                    </form>

                    <section class="b3c-box b3c-box--flush" aria-labelledby="ast-diff-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ast-diff-title">Batch <span class="b3c-num">#${preview.batchId()}</span> diff preview</h2>
                            <span class="b3c-box__meta">${preview.fileName()} · ${preview.status()}</span>
                        </div>
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Sync diff preview rows">
                            <table class="b3c-table-wide ast-stack">
                                <caption class="b3c-sr-only">Sync diff preview rows</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Row</th>
                                        <th scope="col">Asset tag</th>
                                        <th scope="col">Serial</th>
                                        <th scope="col">Action</th>
                                        <th scope="col">Field diff or message</th>
                                        <th scope="col">Actions</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var r : preview.rows())
                                        <tr>
                                            <td data-label="Row" class="b3c-table-wide__num b3c-num">${r.rowNumber()}</td>
                                            <td data-label="Asset tag" class="b3c-num">${r.assetTag() != null ? r.assetTag() : "-"}</td>
                                            <td data-label="Serial" class="b3c-num">${r.serialNumber() != null ? r.serialNumber() : "-"}</td>
                                            <td data-label="Action">
                                                <span class="b3c-chip ${("discrepancy".equals(r.action()) || "error".equals(r.action())) ? "b3c-chip--alert" : ("create".equals(r.action()) ? "b3c-chip--info" : ("update".equals(r.action()) ? "b3c-chip--ok" : ""))}">${AssetPhase2Models.syncActionLabel(r.action())}</span>
                                            </td>
                                            <td data-label="Field diff or message">${r.errorMessage() != null ? r.errorMessage() : r.diffSummary()}</td>
                                            <td data-label="Actions" class="b3c-table-wide__actions">
                                                @if (r.assetId() != null)
                                                    <a class="app-button app-button--text" href="/assets/items/${r.assetId()}">Open asset</a>
                                                @else
                                                    <span class="b3c-quiet">-</span>
                                                @endif
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                        @if ("preview".equals(preview.status()))
                            <div class="ast-box-foot">
                                <form method="post" action="/assets/sync/batches/${preview.batchId()}/cancel" class="ast-inline-form">
                                    @template.layout.csrf()
                                    <button type="submit" class="app-button app-button--text">Cancel preview</button>
                                </form>
                                <form method="post" action="/assets/sync/commit" class="ast-inline-form">
                                    @template.layout.csrf()
                                    <input type="hidden" name="batchId" value="${preview.batchId()}">
                                    <button type="submit" class="app-button app-button--main">Commit sync</button>
                                </form>
                            </div>
                        @endif
                    </section>
                @endif

                <section class="b3c-box b3c-box--flush" aria-labelledby="ast-batches-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ast-batches-title">Sync batch history</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${batches.size()}</span> recent runs</span>
                    </div>
                    @if (batches.isEmpty())
                        <p class="b3c-box__empty">No MDM sync batches recorded yet.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Sync batch history table">
                            <table class="b3c-table-wide ast-stack">
                                <caption class="b3c-sr-only">Sync batch history</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Batch</th>
                                        <th scope="col">Profile</th>
                                        <th scope="col">Direction</th>
                                        <th scope="col">Status</th>
                                        <th scope="col">Rows</th>
                                        <th scope="col">Updated / Created</th>
                                        <th scope="col">Discrepancies</th>
                                        <th scope="col">Created (UTC)</th>
                                        <th scope="col">Actions</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var b : batches)
                                        <tr>
                                            <td data-label="Batch" class="b3c-num">#${b.batchId()}</td>
                                            <td data-label="Profile">${b.profileDisplayName()}</td>
                                            <td data-label="Direction">${b.direction()}</td>
                                            <td data-label="Status">
                                                <span class="b3c-chip ${"committed".equals(b.status()) ? "b3c-chip--ok" : ("preview".equals(b.status()) ? "b3c-chip--info" : ("failed".equals(b.status()) ? "b3c-chip--alert" : ""))}">${b.status()}</span>
                                            </td>
                                            <td data-label="Rows" class="b3c-table-wide__num b3c-num">${b.rowCount()}</td>
                                            <td data-label="Updated / Created" class="b3c-table-wide__num b3c-num">${b.updatedCount()} / ${b.createdCount()}</td>
                                            <td data-label="Discrepancies" class="b3c-table-wide__num b3c-num">${b.discrepancyCount()}</td>
                                            <td data-label="Created (UTC)" class="b3c-num">${b.createdAt() != null ? b.createdAt().toString().substring(0, 16).replace('T', ' ') : "-"}</td>
                                            <td data-label="Actions" class="b3c-table-wide__actions">
                                                @if (!"export".equals(b.direction()))
                                                    <a class="app-button app-button--text" href="/assets/sync?tab=batches&batchId=${b.batchId()}">Inspect</a>
                                                @else
                                                    <span class="b3c-quiet">Export</span>
                                                @endif
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

            @else
                <dl class="b3c-figures" aria-label="Webhook delivery audit summary">
                    <div class="ast-fig--ok">
                        <dt>Delivered (30d)</dt>
                        <dd class="b3c-num">${webhookKpis.delivered30d()}</dd>
                    </div>
                    <div class="${webhookKpis.pendingOrRetrying() > 0 ? "ast-fig--warn" : "ast-fig--ok"}">
                        <dt>Pending or retrying</dt>
                        <dd class="b3c-num">${webhookKpis.pendingOrRetrying()}</dd>
                    </div>
                    <div class="${webhookKpis.failedCount() > 0 ? "ast-fig--danger" : "ast-fig--ok"}">
                        <dt>Failed</dt>
                        <dd class="b3c-num">${webhookKpis.failedCount()}</dd>
                    </div>
                    <div>
                        <dt>Lost/stolen disables (30d)</dt>
                        <dd class="b3c-num">${webhookKpis.lostStolenDisables30d()}</dd>
                    </div>
                </dl>

                <form class="b3c-filter" method="get" action="/assets/sync">
                    <input type="hidden" name="tab" value="webhooks">
                    <div class="app-field ast-filter-field">
                        <label class="app-field__label" for="wh-event">Event type</label>
                        <select class="app-field__select" id="wh-event" name="eventType">
                            <option value="">All asset events</option>
                            <option value="asset.marked_lost_or_stolen" selected="${"asset.marked_lost_or_stolen".equals(eventType)}">asset.marked_lost_or_stolen</option>
                            <option value="asset.recovered" selected="${"asset.recovered".equals(eventType)}">asset.recovered</option>
                            <option value="asset.withdrawn_unreturned" selected="${"asset.withdrawn_unreturned".equals(eventType)}">asset.withdrawn_unreturned</option>
                            <option value="asset.repair_opened" selected="${"asset.repair_opened".equals(eventType)}">asset.repair_opened</option>
                            <option value="asset.repair_closed" selected="${"asset.repair_closed".equals(eventType)}">asset.repair_closed</option>
                        </select>
                    </div>
                    <div class="app-field ast-filter-field">
                        <label class="app-field__label" for="wh-status">Status</label>
                        <select class="app-field__select" id="wh-status" name="webhookStatus">
                            <option value="">All statuses</option>
                            <option value="delivered" selected="${"delivered".equals(webhookStatus)}">Delivered</option>
                            <option value="pending" selected="${"pending".equals(webhookStatus)}">Pending or retrying</option>
                            <option value="failed" selected="${"failed".equals(webhookStatus)}">Failed</option>
                        </select>
                    </div>
                    <div class="app-field ast-filter-field">
                        <label class="app-field__label" for="wh-q">Search tag or endpoint</label>
                        <input class="app-field__input" id="wh-q" name="q" type="search" value="${query}" placeholder="CB-04193">
                    </div>
                    <button type="submit" class="app-button app-button--standard">Apply</button>
                </form>

                <section class="b3c-box b3c-box--flush" aria-labelledby="ast-wh-table-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ast-wh-table-title">Outbound asset webhook deliveries</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${webhooks.size()}</span> deliveries</span>
                    </div>
                    @if (webhooks.isEmpty())
                        <p class="b3c-box__empty">No outbound asset webhook deliveries match the current filters.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Asset webhook audit table">
                            <table class="b3c-table-wide ast-stack">
                                <caption class="b3c-sr-only">Asset webhook deliveries</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Sent (UTC)</th>
                                        <th scope="col">Event</th>
                                        <th scope="col">Asset tag / serial</th>
                                        <th scope="col">Endpoint</th>
                                        <th scope="col">Status</th>
                                        <th scope="col">Attempts</th>
                                        <th scope="col">Actions</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var w : webhooks)
                                        <tr>
                                            <td data-label="Sent (UTC)" class="b3c-num">${w.createdAt() != null ? w.createdAt().toString().substring(0, 19).replace('T', ' ') : "-"}</td>
                                            <td data-label="Event">
                                                <span class="b3c-chip ${"asset.marked_lost_or_stolen".equals(w.eventType()) ? "b3c-chip--alert" : ("asset.recovered".equals(w.eventType()) ? "b3c-chip--ok" : "")}">${w.eventType()}</span>
                                            </td>
                                            <td data-label="Asset tag / serial" class="b3c-num">${w.assetTag() != null ? w.assetTag() : "-"}${w.serialNumber() != null ? " · " + w.serialNumber() : ""}</td>
                                            <td data-label="Endpoint">${w.endpointName()}</td>
                                            <td data-label="Status">
                                                <span class="b3c-chip ${"delivered".equals(w.status()) ? "b3c-chip--ok" : ("dead_letter".equals(w.status()) ? "b3c-chip--alert" : "b3c-chip--warn")}">${w.status()}</span>
                                                @if (w.lastHttpStatus() != null)
                                                    <span class="b3c-quiet b3c-num">${w.lastHttpStatus()}</span>
                                                @endif
                                            </td>
                                            <td data-label="Attempts" class="b3c-table-wide__num b3c-num">${w.attemptCount()}</td>
                                            <td data-label="Actions" class="b3c-table-wide__actions">
                                                @if ("dead_letter".equals(w.status()) || "retrying".equals(w.status()))
                                                    <form method="post" action="/assets/sync/webhooks/${w.deliveryId()}/retry" class="ast-inline-form">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--text">Retry</button>
                                                    </form>
                                                @else
                                                    <span class="b3c-quiet">-</span>
                                                @endif
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

                @if (!webhooks.isEmpty())
                    !{var sample = webhooks.getFirst();}
                    <section class="b3c-box" aria-labelledby="ast-payload-verify-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="ast-payload-verify-title">Latest sanitized outbound payload</h2>
                            <span class="b3c-box__meta">Device identifiers only · zero student PII</span>
                        </div>
                        <pre class="ast-payload">${sample.payloadJson()}</pre>
                    </section>
                @endif
            @endif
        </div>
    `
)
