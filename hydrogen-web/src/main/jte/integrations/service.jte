@import org.hydrogen.web.integrations.IntegrationPageModels.ServicePageModel
@param ServicePageModel page
@template.layout.b3c_shell(
    pageTitle = page.banner().displayName() + " · Integrations",
    districtName = page.districtName(),
    schoolName = "District administration",
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.currentPath(),
    activeModule = "Integrations",
    heading = null,
    stepper = @`<span class="b3c-list-meta"><a href="/integrations">All integrations</a></span>`,
    recordHeader = @`
        @template.integrations.brand_banner(
            service = page.banner(),
            asPageHeading = true,
            canSyncRun = page.canSyncRun(),
            canManage = page.canManage()
        )
    `,
    pivots = @`
        @template.layout.pivot(label = "overview", href = "/integrations/" + page.banner().serviceKey(), current = "overview".equals(page.activePivot()))
        @template.layout.pivot(label = "configuration", href = "/integrations/" + page.banner().serviceKey() + "/config", current = "config".equals(page.activePivot()))
        @template.layout.pivot(label = "mapping & scope", href = "/integrations/" + page.banner().serviceKey() + "/mapping", current = "mapping".equals(page.activePivot()))
        @template.layout.pivot(label = "activity & logs", href = "/integrations/" + page.banner().serviceKey() + "/logs", current = "logs".equals(page.activePivot()))
        @template.layout.pivot(label = "security & trust", href = "/integrations/" + page.banner().serviceKey() + "/security", current = "security".equals(page.activePivot()))
    `,
    main = @`
        <link rel="stylesheet" href="/css/integrations.css">
        <div class="int-page">
            @if (page.error() != null)
                <div class="int-banner int-banner--danger" role="alert">
                    <div>
                        <p class="int-banner__title">${page.error()}</p>
                    </div>
                </div>
            @elseif (page.notice() != null)
                <div class="int-banner int-banner--${page.noticeLevel()}" role="status">
                    <div>
                        <p class="int-banner__title">${page.notice()}</p>
                    </div>
                </div>
            @elseif ("overview".equals(page.activePivot()) && page.banner().isPaused())
                <div class="int-banner int-banner--warn" role="status">
                    <div>
                        <p class="int-banner__title">${page.banner().displayName()} is paused</p>
                        <p class="int-banner__text">Scheduled syncs are held while building mappings and audit history remain intact.</p>
                    </div>
                    @if (page.canManage())
                        <form method="post" action="/integrations/${page.banner().serviceKey()}/resume" class="int-inline-form">
                            @template.layout.csrf()
                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "play_arrow")Resume integration</button>
                        </form>
                    @endif
                </div>
            @elseif ("overview".equals(page.activePivot()) && !page.attentionItems().isEmpty())
                !{var topIssue = page.attentionItems().getFirst();}
                <div class="int-banner ${topIssue.isCritical() ? "int-banner--danger" : "int-banner--warn"}" role="status">
                    <div>
                        <p class="int-banner__title">${topIssue.title()}</p>
                        <p class="int-banner__text">${topIssue.detail()}</p>
                    </div>
                    @if (page.canSyncRun() && page.pendingRetryableCount() > 0)
                        <form method="post" action="/integrations/${page.banner().serviceKey()}/retry-all" class="int-inline-form">
                            @template.layout.csrf()
                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "replay")Retry ${page.pendingRetryableCount()} failed ${page.pendingRetryableCount() == 1 ? "batch" : "batches"}</button>
                        </form>
                    @endif
                </div>
            @endif

            @if ("overview".equals(page.activePivot()))
                @if (page.healthCheck() != null)
                    <section class="b3c-box" role="status" aria-labelledby="int-hc-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="int-hc-title">Connection check</h2>
                            <span class="b3c-chip ${page.healthCheck().ok() ? "b3c-chip--ok" : "b3c-chip--alert"}">
                                <span class="b3c-dot" aria-hidden="true"></span>${page.healthCheck().ok() ? "Passed" : "Needs attention"}
                            </span>
                        </div>
                        <dl class="sis-kv">
                            <div><dt>Summary</dt><dd>${page.healthCheck().summary()}</dd></div>
                            <div><dt>Measured latency</dt><dd class="b3c-num">${page.healthCheck().latencyMs()} ms</dd></div>
                            <div><dt>Checked at</dt><dd class="b3c-num">${page.healthCheck().checkedAtLabel()}</dd></div>
                            @for (var entry : page.healthCheck().postureFacts().entrySet())
                                <div><dt>${entry.getKey()}</dt><dd>${entry.getValue()}</dd></div>
                            @endfor
                        </dl>
                    </section>
                @endif

                <dl class="b3c-figures" aria-label="${page.banner().displayName()} summary metrics">
                    @for (var fig : page.kpis())
                        <div class="${fig.modifierClass()}">
                            <dt>${fig.label()}</dt>
                            <dd class="b3c-num">
                                @if (fig.href() != null)
                                    <a class="int-fig__link" href="${fig.href()}">${fig.value()}</a>
                                @else
                                    ${fig.value()}
                                @endif
                            </dd>
                        </div>
                    @endfor
                </dl>

                <div class="b3c-cols">
                    <section class="b3c-box" aria-labelledby="int-flow-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="int-flow-title">Data flow &amp; sync cadence</h2>
                            <span class="b3c-box__meta">${page.banner().directionLabel()}</span>
                        </div>
                        <ul class="int-flow">
                            @for (var flow : page.dataFlows())
                                <li class="int-flow__row">
                                    @template.integrations.logo(key = "hydrogen", fallbackName = "Hydrogen SIS", size = "sm")
                                    <span class="int-flow__end">${flow.sourceLabel()}</span>
                                    <span class="int-flow__cadence">@template.layout.icon(name = "sync_alt")${flow.directionAndCadence()}</span>
                                    <span class="int-flow__end int-flow__end--right">${flow.targetLabel()}</span>
                                    @template.integrations.logo(key = page.banner().logoKey(), fallbackName = page.banner().displayName(), size = "sm")
                                </li>
                            @endfor
                        </ul>
                        @if (page.showBedrockMeter())
                            <div class="int-meter-block">
                                <div class="int-meter-block__head">
                                    <strong>Monthly Bedrock budget</strong>
                                    <span class="b3c-num">${page.bedrockMeterLabel()}</span>
                                </div>
                                <progress class="int-meter" aria-label="Monthly Bedrock budget usage" value="${page.bedrockSpentCents()}" max="${page.bedrockBudgetCents()}"></progress>
                            </div>
                        @endif
                    </section>

                    <aside class="b3c-box" aria-labelledby="int-posture-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="int-posture-title">Runtime &amp; compliance posture</h2>
                        </div>
                        <dl class="sis-kv">
                            @for (var fact : page.postureFacts().entrySet())
                                <div>
                                    <dt>${fact.getKey()}</dt>
                                    <dd>${fact.getValue()}</dd>
                                </div>
                            @endfor
                        </dl>
                        @if (page.banner().domainConsoleHref() != null)
                            <div class="int-console-foot">
                                <a class="app-button app-button--standard" href="${page.banner().domainConsoleHref()}">
                                    @template.layout.icon(name = "open_in_new")${page.banner().domainConsoleLabel() != null ? page.banner().domainConsoleLabel() : "Open workspace"}
                                </a>
                            </div>
                        @endif
                    </aside>
                </div>

                <section class="b3c-box b3c-box--flush" aria-labelledby="int-recent-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="int-recent-title">Recent sync &amp; delivery activity</h2>
                        <a class="b3c-box__meta" href="/integrations/${page.banner().serviceKey()}/logs">View all logs</a>
                    </div>
                    @if (page.recentLogs().isEmpty())
                        <p class="b3c-box__empty">No activity has been recorded for this service yet.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Recent activity table">
                            <table class="b3c-table-wide int-stack">
                                <caption class="b3c-sr-only">Recent sync and delivery activity for ${page.banner().displayName()}</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Run ID</th>
                                        <th scope="col">Time</th>
                                        <th scope="col">Operation</th>
                                        <th scope="col">Status</th>
                                        <th scope="col" class="b3c-table-wide__num">Records</th>
                                        <th scope="col">Summary</th>
                                        <th scope="col"><span class="b3c-sr-only">Action</span></th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var log : page.recentLogs())
                                        <tr>
                                            <th scope="row" class="b3c-num" data-label="Run ID">#${log.id()}</th>
                                            <td class="b3c-num" data-label="Time">${log.timeLabel()}</td>
                                            <td data-label="Operation">${log.operationLabel()}</td>
                                            <td data-label="Status">
                                                <span class="b3c-chip ${log.statusChipClass()}">
                                                    <span class="b3c-dot" aria-hidden="true"></span>${log.statusLabel()}
                                                </span>
                                            </td>
                                            <td class="b3c-table-wide__num b3c-num" data-label="Records">${log.recordCount()}</td>
                                            <td data-label="Summary">
                                                @if (log.containsMaskedPii())
                                                    <span data-pii-blur="true">${log.detailSummary()}</span>
                                                @else
                                                    ${log.detailSummary()}
                                                @endif
                                            </td>
                                            <td class="b3c-table-wide__actions" data-label="Action">
                                                @if (log.retryable() && !log.alreadyRetried() && page.canSyncRun())
                                                    <form method="post" action="/integrations/${page.banner().serviceKey()}/retry/${log.id()}" class="int-inline-form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="returnTo" value="overview">
                                                        <button type="submit" class="app-button app-button--text">Retry</button>
                                                    </form>
                                                @elseif (log.alreadyRetried())
                                                    <span class="b3c-quiet">Retried</span>
                                                @endif
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

            @elseif ("config".equals(page.activePivot()))
                <section class="b3c-box" aria-labelledby="int-cfg-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="int-cfg-title">Connection configuration</h2>
                        <span class="b3c-box__meta">Write-only encrypted credentials</span>
                    </div>

                    <form method="post" action="/integrations/${page.banner().serviceKey()}/config" class="int-form-grid">
                        @template.layout.csrf()
                        <div class="app-field int-form-grid__full">
                            <label class="app-field__label" for="int-endpoint-url">Endpoint URL</label>
                            <input class="app-field__input" id="int-endpoint-url" name="endpointUrl" type="url"
                                   value="${page.config().endpointUrl()}"
                                   placeholder="https://partner.example.org/api"
                                   disabled="${!page.canManage()}">
                            <p class="int-field-hint">HTTPS required; private network and metadata hosts are blocked unless allowlisted in deployment config.</p>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="int-transport-mode">Transport mode</label>
                            <select class="app-field__select" id="int-transport-mode" name="transportMode" disabled="${!page.canManage()}">
                                <option value="live" selected="${"live".equals(page.config().transportMode())}" disabled="${page.config().requiresPluginJar() && !page.config().pluginJarInstalled()}">Live production${page.config().requiresPluginJar() && !page.config().pluginJarInstalled() ? " (requires signed JAR)" : ""}</option>
                                <option value="simulator" selected="${"simulator".equals(page.config().transportMode())}">Simulator / dry-run</option>
                                <option value="csv_manual" selected="${"csv_manual".equals(page.config().transportMode())}">Manual CSV / XML</option>
                            </select>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="int-sync-cadence">Sync cadence</label>
                            <select class="app-field__select" id="int-sync-cadence" name="syncCadence" disabled="${!page.canManage()}">
                                <option value="every_15_min" selected="${"every_15_min".equals(page.config().syncCadence())}">Every 15 minutes</option>
                                <option value="hourly" selected="${"hourly".equals(page.config().syncCadence())}">Hourly</option>
                                <option value="nightly" selected="${"nightly".equals(page.config().syncCadence())}">Nightly</option>
                                <option value="manual" selected="${"manual".equals(page.config().syncCadence())}">Manual only</option>
                            </select>
                        </div>

                        @if ("bedrock".equals(page.banner().serviceKey()))
                            <div class="app-field">
                                <label class="app-field__label" for="int-aws-region">AWS region</label>
                                <input class="app-field__input" id="int-aws-region" name="awsRegion" type="text"
                                       value="${page.config().awsRegion()}" disabled="${!page.canManage()}">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="int-daily-cap">Daily token cap</label>
                                <input class="app-field__input" id="int-daily-cap" name="dailyTokenCap" type="number"
                                       value="${page.config().dailyTokenCap()}" disabled="${!page.canManage()}">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="int-budget-cents">Monthly budget (cents)</label>
                                <input class="app-field__input" id="int-budget-cents" name="monthlyBudgetCents" type="number"
                                       value="${page.config().monthlyBudgetCents()}" disabled="${!page.canManage()}">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="int-hourly-cap">Per-user hourly cap</label>
                                <input class="app-field__input" id="int-hourly-cap" name="perUserHourlyCap" type="number"
                                       value="${page.config().perUserHourlyCap()}" disabled="${!page.canManage()}">
                            </div>
                            <label class="app-check int-form-grid__full">
                                <input class="app-check__input" type="checkbox" name="haikuWhyEnabled" value="true" checked="${page.config().haikuWhyEnabled()}" disabled="${!page.canManage()}">
                                <span>Enable plain-language explanation summaries (ZDR enforced)</span>
                            </label>
                        @endif

                        <div class="int-secret int-form-grid__full">
                            <div class="int-secret__head">
                                <label class="app-field__label" for="int-api-secret">API access token (write-only)</label>
                                <div class="int-secret__badges">
                                    @if (page.config().hasSecret())
                                        <span class="b3c-chip b3c-chip--ok"><span class="b3c-dot" aria-hidden="true"></span>Configured · AES-256-GCM</span>
                                    @else
                                        <span class="b3c-chip"><span class="b3c-dot" aria-hidden="true"></span>Not set</span>
                                    @endif
                                    @if (page.config().inRotationGrace())
                                        <span class="b3c-chip b3c-chip--info"><span class="b3c-dot" aria-hidden="true"></span>Dual-key grace until <span class="b3c-num">${page.config().rotationGraceUntilLabel()}</span></span>
                                    @elseif (page.config().secretExpiringSoon())
                                        <span class="b3c-chip b3c-chip--warn"><span class="b3c-dot" aria-hidden="true"></span>Expires in <span class="b3c-num">${page.config().daysUntilExpiry()}</span> days</span>
                                    @endif
                                </div>
                            </div>
                            @if (page.canCredentials())
                                <input class="app-field__input" id="int-api-secret" name="secretValue" type="password"
                                       value="" autocomplete="new-password" spellcheck="false"
                                       placeholder="${page.config().hasSecret() ? "Stored encrypted — leave blank to keep current secret" : "Paste secret token"}">
                                <p class="int-field-hint">Encrypted with district and service AAD binding. Never shown again after saving; audit logs store SHA-256 digests only.</p>
                            @else
                                <p class="int-field-hint">Credential entry and rotation require the <strong>integrations.credentials</strong> permission.</p>
                            @endif
                        </div>

                        <div class="int-form-actions">
                            @if (page.canManage())
                                <button type="submit" class="app-button app-button--main">Save configuration</button>
                            @endif
                        </div>
                    </form>
                </section>

                @if (page.canCredentials() && page.config().hasSecret())
                    <section class="b3c-box" id="rotate-secret" aria-labelledby="int-rotate-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="int-rotate-title">Credential rotation</h2>
                            <span class="b3c-box__meta">Zero-downtime dual-secret grace period</span>
                        </div>
                        <details class="int-disclosure">
                            <summary class="app-button app-button--standard">Rotate secret with grace period</summary>
                            <div class="int-disclosure__panel">
                                <form method="post" action="/integrations/${page.banner().serviceKey()}/rotate" class="int-form-grid">
                                    @template.layout.csrf()
                                    <div class="app-field int-form-grid__full">
                                        <label class="app-field__label" for="int-new-secret">New secret value (write-only)</label>
                                        <input class="app-field__input" id="int-new-secret" name="newSecretValue" type="password"
                                               value="" autocomplete="new-password" spellcheck="false" required>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="int-grace-hours">Previous key grace period</label>
                                        <select class="app-field__select" id="int-grace-hours" name="graceHours">
                                            <option value="24" selected>24 hours</option>
                                            <option value="48">48 hours</option>
                                            <option value="72">72 hours</option>
                                            <option value="0">Immediate cutover</option>
                                        </select>
                                    </div>
                                    <div class="int-form-actions">
                                        <button type="submit" class="app-button app-button--main">Activate new secret</button>
                                    </div>
                                </form>
                            </div>
                        </details>
                    </section>
                @endif

            @elseif ("mapping".equals(page.activePivot()))
                <section class="b3c-box b3c-box--flush" aria-labelledby="int-scope-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="int-scope-title">Building scope</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${page.enabledSchoolCount()}</span> of <span class="b3c-num">${page.schools().size()}</span> schools enabled</span>
                    </div>
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Building scope table">
                        <table class="b3c-table-wide int-stack">
                            <caption class="b3c-sr-only">Schools enabled for ${page.banner().displayName()}</caption>
                            <thead>
                                <tr>
                                    <th scope="col">School</th>
                                    <th scope="col">External code</th>
                                    <th scope="col">Scope status</th>
                                    <th scope="col" class="b3c-table-wide__num">Linked records</th>
                                    <th scope="col">Last activity</th>
                                    @if (page.canManage())<th scope="col"><span class="b3c-sr-only">Action</span></th>@endif
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : page.schools())
                                    <tr>
                                        <th scope="row" data-label="School">${row.schoolName()}</th>
                                        <td data-label="External code">
                                            @if (row.externalCode() != null && !row.externalCode().isBlank())
                                                <span class="b3c-num">${row.externalCode()}</span>
                                            @else
                                                <span class="b3c-quiet">Not mapped</span>
                                            @endif
                                        </td>
                                        <td data-label="Scope status">
                                            <span class="b3c-chip ${row.enabled() ? "b3c-chip--ok" : ""}">
                                                <span class="b3c-dot" aria-hidden="true"></span>${row.enabled() ? "Enabled" : "Disabled"}
                                            </span>
                                        </td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Linked records">${row.linkedRecordCount()}</td>
                                        <td class="b3c-num" data-label="Last activity">${row.lastActivityLabel()}</td>
                                        @if (page.canManage())
                                            <td class="b3c-table-wide__actions" data-label="Action">
                                                <form method="post" action="/integrations/${page.banner().serviceKey()}/mapping/${row.schoolId()}/toggle" class="int-inline-form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="enabled" value="${row.enabled() ? "false" : "true"}">
                                                    <button type="submit" class="app-button app-button--text">${row.enabled() ? "Disable" : "Enable"}</button>
                                                </form>
                                            </td>
                                        @endif
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                </section>

                <div class="b3c-forms">
                    @if (page.canManage())
                        <section class="b3c-box" aria-labelledby="int-map-code-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="int-map-code-title">Map external building code</h2>
                            </div>
                            <form method="post" action="/integrations/${page.banner().serviceKey()}/mapping/school-code" class="int-form-grid">
                                @template.layout.csrf()
                                <div class="app-field int-form-grid__full">
                                    <label class="app-field__label" for="int-map-school">School</label>
                                    <select class="app-field__select" id="int-map-school" name="schoolId" required>
                                        @for (var row : page.schools())
                                            <option value="${row.schoolId()}">${row.schoolName()}</option>
                                        @endfor
                                    </select>
                                </div>
                                <div class="app-field int-form-grid__full">
                                    <label class="app-field__label" for="int-map-ext">External school code</label>
                                    <input class="app-field__input" id="int-map-ext" name="externalCode" type="text"
                                           maxlength="128" placeholder="Sub-account ID or state EEM code">
                                </div>
                                <div class="int-form-actions">
                                    <button type="submit" class="app-button app-button--main">Save school code</button>
                                </div>
                            </form>
                        </section>
                    @endif

                    <section class="b3c-box" aria-labelledby="int-id-map-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="int-id-map-title">Identifier &amp; term mapping</h2>
                        </div>
                        <dl class="sis-kv">
                            <div><dt>Primary join key</dt><dd><code class="int-spi-tag">${page.mappingRule().primaryJoinKey()}</code></dd></div>
                            <div><dt>Active school year</dt><dd>${page.mappingRule().schoolYearPolicy()}</dd></div>
                            <div><dt>Source of truth</dt><dd>${page.mappingRule().conflictRule()}</dd></div>
                        </dl>
                    </section>
                </div>

            @elseif ("logs".equals(page.activePivot()))
                <form method="get" action="/integrations/${page.banner().serviceKey()}/logs" class="b3c-filter">
                    <div class="app-field int-filter-select">
                        <label class="app-field__label" for="int-log-status">Status</label>
                        <select class="app-field__select" id="int-log-status" name="status">
                            <option value="" selected="${page.logStatusFilter().isEmpty()}">All</option>
                            <option value="succeeded" selected="${"succeeded".equals(page.logStatusFilter())}">Succeeded</option>
                            <option value="exceptions" selected="${"exceptions".equals(page.logStatusFilter())}">Exceptions</option>
                            <option value="failed" selected="${"failed".equals(page.logStatusFilter())}">Failed</option>
                        </select>
                    </div>
                    <div class="app-field int-filter-select">
                        <label class="app-field__label" for="int-log-op">Operation</label>
                        <select class="app-field__select" id="int-log-op" name="operation">
                            <option value="" selected="${page.logOperationFilter().isEmpty()}">All</option>
                            <option value="sync" selected="${"sync".equals(page.logOperationFilter())}">Sync</option>
                            <option value="grade_passback" selected="${"grade_passback".equals(page.logOperationFilter())}">Grade passback</option>
                            <option value="health_check" selected="${"health_check".equals(page.logOperationFilter())}">Health check</option>
                            <option value="webhook_delivery" selected="${"webhook_delivery".equals(page.logOperationFilter())}">Webhook delivery</option>
                            <option value="xml_export" selected="${"xml_export".equals(page.logOperationFilter())}">XML export</option>
                            <option value="csv_import" selected="${"csv_import".equals(page.logOperationFilter())}">CSV import</option>
                            <option value="secret_rotate" selected="${"secret_rotate".equals(page.logOperationFilter())}">Secret rotation</option>
                            <option value="config_update" selected="${"config_update".equals(page.logOperationFilter())}">Config update</option>
                            <option value="retry" selected="${"retry".equals(page.logOperationFilter())}">Retry</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="int-log-from">From</label>
                        <input class="app-field__input" id="int-log-from" name="from" type="date" value="${page.logFromDate()}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="int-log-to">To</label>
                        <input class="app-field__input" id="int-log-to" name="to" type="date" value="${page.logToDate()}">
                    </div>
                    <button type="submit" class="app-button app-button--standard">Apply</button>
                    <a class="app-button app-button--standard" href="/integrations/${page.banner().serviceKey()}/logs.csv?status=${page.logStatusFilter()}&amp;operation=${page.logOperationFilter()}&amp;from=${page.logFromDate()}&amp;to=${page.logToDate()}">
                        @template.layout.icon(name = "download")Export CSV
                    </a>
                </form>

                <section class="b3c-box b3c-box--flush" aria-labelledby="int-logs-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="int-logs-title">Activity &amp; audit ledger</h2>
                        <span class="b3c-box__meta">Append-only ledger · records cannot be edited or deleted</span>
                    </div>
                    @if (page.logs().isEmpty())
                        <p class="b3c-box__empty">No activity rows match the selected filters.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Integration activity logs table">
                            <table class="b3c-table-wide int-stack">
                                <caption class="b3c-sr-only">Append-only activity logs for ${page.banner().displayName()}</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Time</th>
                                        <th scope="col">Correlation ID</th>
                                        <th scope="col">Operation</th>
                                        <th scope="col">Status</th>
                                        <th scope="col" class="b3c-table-wide__num">Records</th>
                                        <th scope="col" class="b3c-table-wide__num">Duration</th>
                                        <th scope="col">Detail</th>
                                        <th scope="col"><span class="b3c-sr-only">Action</span></th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var log : page.logs())
                                        <tr>
                                            <th scope="row" class="b3c-num" data-label="Time">${log.timeLabel()}</th>
                                            <td data-label="Correlation ID"><code class="int-spi-tag">${log.correlationId()}</code></td>
                                            <td data-label="Operation">${log.operationLabel()}</td>
                                            <td data-label="Status">
                                                <span class="b3c-chip ${log.statusChipClass()}">
                                                    <span class="b3c-dot" aria-hidden="true"></span>${log.statusLabel()}
                                                </span>
                                            </td>
                                            <td class="b3c-table-wide__num b3c-num" data-label="Records">${log.recordCount()}</td>
                                            <td class="b3c-table-wide__num b3c-num" data-label="Duration">${log.durationLabel()}</td>
                                            <td data-label="Detail">
                                                @if (log.containsMaskedPii())
                                                    <span data-pii-blur="true">${log.detailSummary()}</span>
                                                @else
                                                    ${log.detailSummary()}
                                                @endif
                                            </td>
                                            <td class="b3c-table-wide__actions" data-label="Action">
                                                @if (log.retryable() && !log.alreadyRetried() && page.canSyncRun())
                                                    <form method="post" action="/integrations/${page.banner().serviceKey()}/retry/${log.id()}" class="int-inline-form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="returnTo" value="logs">
                                                        <button type="submit" class="app-button app-button--text">Retry</button>
                                                    </form>
                                                @elseif (log.alreadyRetried())
                                                    <span class="b3c-quiet">Retried</span>
                                                @endif
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

            @elseif ("security".equals(page.activePivot()))
                <div class="b3c-forms">
                    <section class="b3c-box" aria-labelledby="int-shared-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="int-shared-title">Data shared with ${page.banner().displayName()}</h2>
                            <span class="b3c-box__meta">FERPA scope boundary</span>
                        </div>
                        <ul class="int-flat-list">
                            @for (var item : page.sharedData())
                                <li>@template.layout.icon(name = "verified")<span>${item}</span></li>
                            @endfor
                        </ul>
                        @if (!page.grantedScopes().isEmpty())
                            <div class="int-console-foot">
                                <p class="app-field__label">Granted API scopes</p>
                                <ul class="int-flat-list">
                                    @for (var sc : page.grantedScopes())
                                        <li><code class="int-spi-tag">${sc}</code></li>
                                    @endfor
                                </ul>
                            </div>
                        @endif
                    </section>

                    <section class="b3c-box" aria-labelledby="int-withheld-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="int-withheld-title">Explicitly withheld (never leaves Hydrogen SIS)</h2>
                            <span class="b3c-box__meta">Enforced at boundary</span>
                        </div>
                        <ul class="int-flat-list">
                            @for (var item : page.withheldData())
                                <li class="b3c-quiet">@template.layout.icon(name = "lock")<span>${item}</span></li>
                            @endfor
                        </ul>
                    </section>
                </div>

                @if (page.canManage() || page.canCredentials())
                    <section class="b3c-box int-danger-box" aria-labelledby="int-danger-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="int-danger-title">Credential &amp; lifecycle controls</h2>
                            <span class="b3c-box__meta">Audited in record_changes</span>
                        </div>

                        @if (page.canCredentials())
                            <div class="int-danger-row">
                                <div class="int-danger-row__text">
                                    <h3 class="int-danger-row__title">Rotate credentials</h3>
                                    <p class="int-danger-row__desc">Activate a new API token or signing secret with an optional dual-key grace period.</p>
                                </div>
                                <a class="app-button app-button--standard" href="/integrations/${page.banner().serviceKey()}/config#rotate-secret">Rotate credentials</a>
                            </div>
                        @endif

                        @if (page.canManage())
                            <div class="int-danger-row">
                                <div class="int-danger-row__text">
                                    <h3 class="int-danger-row__title">${page.banner().isPaused() ? "Resume integration" : "Pause integration"}</h3>
                                    <p class="int-danger-row__desc">${page.banner().isPaused() ? "Restore scheduled syncs while keeping all current building mappings." : "Temporarily hold scheduled syncs without losing credentials or school scope."}</p>
                                </div>
                                <form method="post" action="/integrations/${page.banner().serviceKey()}/pause" class="int-inline-form">
                                    @template.layout.csrf()
                                    <input type="hidden" name="paused" value="${page.banner().isPaused() ? "false" : "true"}">
                                    <button type="submit" class="app-button app-button--standard">${page.banner().isPaused() ? "Resume integration" : "Pause integration"}</button>
                                </form>
                            </div>
                        @endif

                        @if (page.canManage() && page.canCredentials())
                            <div class="int-danger-row">
                                <div class="int-danger-row__text">
                                    <h3 class="int-danger-row__title">Disconnect ${page.banner().displayName()}</h3>
                                    <p class="int-danger-row__desc">Stops all syncs and revokes stored encrypted credentials. Append-only audit logs remain preserved.</p>
                                    <details class="int-disclosure">
                                        <summary class="app-button app-button--standard">Disconnect service</summary>
                                        <div class="int-disclosure__panel">
                                            <form method="post" action="/integrations/${page.banner().serviceKey()}/disconnect" class="int-form-grid">
                                                @template.layout.csrf()
                                                <label class="app-check int-form-grid__full">
                                                    <input class="app-check__input" type="checkbox" name="confirmDisconnect" value="true" required>
                                                    <span>I understand syncs will stop and stored credentials will be revoked; audit history stays preserved</span>
                                                </label>
                                                <div class="int-form-actions">
                                                    <button type="submit" class="app-button app-button--main app-button--danger">Disconnect ${page.banner().displayName()}</button>
                                                </div>
                                            </form>
                                        </div>
                                    </details>
                                </div>
                            </div>
                        @endif
                    </section>
                @endif
            @endif
        </div>
    `
)
