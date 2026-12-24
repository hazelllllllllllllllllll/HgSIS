@import org.hydrogen.web.integrations.IntegrationPageModels.HubPageModel
@import org.hydrogen.web.ui.shell.UiShellContext
@param HubPageModel page
!{boolean mtssOnly = UiShellContext.isMtssStandalone();
  var mtssIntCategories = java.util.Set.of("IDENTITY", "FEEDS", "COMMS", "PLATFORM", "STATE");
  var shownConnected = mtssOnly ? page.connectedCards().stream().filter(c -> mtssIntCategories.contains(c.categoryCode())).toList() : page.connectedCards();
  var shownAvailable = mtssOnly ? page.availableCards().stream().filter(c -> mtssIntCategories.contains(c.categoryCode())).toList() : page.availableCards();
  var shownFiltered = mtssOnly ? page.filteredCards().stream().filter(c -> mtssIntCategories.contains(c.categoryCode())).toList() : page.filteredCards();}
@template.layout.district_admin_shell(
    pageTitle = "Integrations",
    districtName = page.districtName(),
    schoolName = "District administration",
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.currentPath(),
    activeModule = "Integrations",
    activeSection = "integrations_hub",
    heading = "Integrations",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${page.connectedCount()}</b> of <b class="b3c-num">${page.totalCount()}</b> connected · <b class="b3c-num">${page.attentionCount()}</b> need attention</span>`,
    headerActions = @`
        @if (page.canSyncRun())
            <form method="post" action="/integrations/health-check" class="int-inline-form">
                @template.layout.csrf()
                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "sync")Run health check</button>
            </form>
        @endif
        @if (page.canManage())
            <a class="app-button app-button--main" href="/integrations?tab=available">@template.layout.icon(name = "add")Connect a service</a>
        @endif
    `,
    extraCss = "/css/integrations.css",
    main = @`
        <div class="int-page">
            @if (page.notice() != null)
                <div class="int-banner int-banner--${page.noticeLevel()}" role="status">
                    <div>
                        <p class="int-banner__title">${page.notice()}</p>
                    </div>
                </div>
            @endif

            @if (mtssOnly)
                <div class="int-banner int-banner--ok" role="status">
                    <div>
                        <p class="int-banner__title">Running in Hydrogen MTSS Standalone mode</p>
                        <p>Only identity, rostering, Ed-Fi/MiDataHub, and family communication connectors are shown here. For nightly host-SIS CSV exports and universal screeners, open <a href="/district/mtss-sync">Data Sync Hub</a>.</p>
                    </div>
                </div>
            @endif

            <nav class="int-sub-tabs" aria-label="Filter integrations">
                <a class="int-sub-tab" href="/integrations?tab=all" aria-current="${"all".equals(page.activeTab()) ? "page" : null}">All services (${page.totalCount()})</a>
                <a class="int-sub-tab" href="/integrations?tab=connected" aria-current="${"connected".equals(page.activeTab()) ? "page" : null}">Connected (${page.connectedCount()})</a>
                <a class="int-sub-tab" href="/integrations?tab=attention" aria-current="${"attention".equals(page.activeTab()) ? "page" : null}">Needs attention (${page.attentionCount()})</a>
                <a class="int-sub-tab" href="/integrations?tab=available" aria-current="${"available".equals(page.activeTab()) ? "page" : null}">Available (${page.availableCount()})</a>
                <a class="int-sub-tab" href="/integrations?tab=webhooks" aria-current="${"webhooks".equals(page.activeTab()) ? "page" : null}">Webhooks &amp; feeds</a>
            </nav>

            <dl class="b3c-figures" aria-label="Integration summary">
                <div>
                    <dt>Connected services</dt>
                    <dd class="b3c-num"><a class="int-fig__link" href="/integrations?tab=connected">${page.connectedCount()}</a></dd>
                </div>
                <div class="${page.attentionCount() > 0 ? "int-fig--warn" : "int-fig--ok"}">
                    <dt>Needs attention</dt>
                    <dd class="b3c-num"><a class="int-fig__link" href="/integrations?tab=attention">${page.attentionCount()}</a></dd>
                </div>
                <div>
                    <dt>Records synced (24h)</dt>
                    <dd class="b3c-num">${page.syncedLast24hLabel()}</dd>
                </div>
                <div>
                    <dt>Available to connect</dt>
                    <dd class="b3c-num"><a class="int-fig__link" href="/integrations?tab=available">${page.availableCount()}</a></dd>
                </div>
            </dl>

            <section class="b3c-box b3c-box--flush int-attention" aria-labelledby="int-attention-title">
                <div class="int-attention__head${page.attentionItems().isEmpty() ? " int-attention__head--ok" : ""}">
                    <h2 class="int-attention__title" id="int-attention-title">Needs attention</h2>
                    <span class="int-attention__count b3c-num">${page.attentionItems().size()} open</span>
                </div>
                @if (page.attentionItems().isEmpty())
                    <p class="b3c-box__empty int-attention__empty">Every connected integration passed its latest health check.</p>
                @else
                    <ul class="int-attention__list">
                        @for (var item : page.attentionItems())
                            <li class="int-attention__row">
                                @template.integrations.logo(key = item.logoKey(), fallbackName = item.serviceName(), size = "sm")
                                <div class="int-attention__body">
                                    <div class="int-attention__lead">
                                        <strong class="int-attention__name">${item.serviceName()}</strong>
                                        <span class="b3c-chip ${item.isCritical() ? "b3c-chip--alert" : "b3c-chip--warn"}">
                                            <span class="b3c-dot" aria-hidden="true"></span>${item.severityLabel()}
                                        </span>
                                    </div>
                                    <p class="int-attention__detail">${item.title()} · ${item.detail()}</p>
                                </div>
                                <div class="int-attention__action">
                                    <a class="app-button app-button--standard" href="${item.actionHref()}">Open</a>
                                </div>
                            </li>
                        @endfor
                    </ul>
                @endif
            </section>

            <form method="get" action="/integrations" class="b3c-filter" data-int-filter>
                <input type="hidden" name="tab" value="${page.activeTab()}">
                <div class="app-field int-filter-search">
                    <label class="app-field__label" for="int-q">Search services</label>
                    <input class="app-field__input" id="int-q" name="q" type="search"
                           value="${page.query()}" placeholder="Service, vendor, or connector"
                           autocomplete="off" data-int-filter-q>
                </div>
                <div class="app-field int-filter-select">
                    <label class="app-field__label" for="int-cat">Category</label>
                    <select class="app-field__select" id="int-cat" name="category" data-int-filter-cat>
                        <option value="" selected="${page.categoryFilter().isEmpty()}">All categories</option>
                        @if (!mtssOnly)
                            <option value="LMS" selected="${"LMS".equals(page.categoryFilter())}">Instruction &amp; LMS</option>
                            <option value="AI" selected="${"AI".equals(page.categoryFilter())}">AI &amp; analytics</option>
                        @endif
                        <option value="COMMS" selected="${"COMMS".equals(page.categoryFilter())}">Communications</option>
                        <option value="IDENTITY" selected="${"IDENTITY".equals(page.categoryFilter())}">Identity &amp; SSO</option>
                        <option value="STATE" selected="${"STATE".equals(page.categoryFilter())}">Ed-Fi &amp; state feeds</option>
                        <option value="FEEDS" selected="${"FEEDS".equals(page.categoryFilter())}">District feeds</option>
                        @if (!mtssOnly)
                            <option value="FINANCE" selected="${"FINANCE".equals(page.categoryFilter())}">Finance</option>
                            <option value="OPERATIONS" selected="${"OPERATIONS".equals(page.categoryFilter())}">Operations</option>
                        @endif
                        <option value="PLATFORM" selected="${"PLATFORM".equals(page.categoryFilter())}">Platform &amp; API</option>
                    </select>
                </div>
                <div class="app-field int-filter-select">
                    <label class="app-field__label" for="int-status">Posture</label>
                    <select class="app-field__select" id="int-status" name="status" data-int-filter-status>
                        <option value="" selected="${page.statusFilter().isEmpty()}">All statuses</option>
                        <option value="connected" selected="${"connected".equals(page.statusFilter())}">Connected</option>
                        <option value="attention" selected="${"attention".equals(page.statusFilter())}">Needs attention</option>
                        <option value="paused" selected="${"paused".equals(page.statusFilter())}">Paused</option>
                        <option value="available" selected="${"available".equals(page.statusFilter())}">Not configured</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
                @if (page.hasActiveFilters())
                    <a class="app-button app-button--text" href="/integrations?tab=${page.activeTab()}">Reset</a>
                @endif
            </form>

            @if ("all".equals(page.activeTab()))
                @if (!shownConnected.isEmpty())
                    <section class="int-section" data-int-section aria-labelledby="int-sec-connected">
                        <h2 class="b3c-sec-head" id="int-sec-connected"><span>Connected services</span><span class="b3c-sec-meta b3c-num">${shownConnected.size()} connected</span></h2>
                        <div class="int-card-grid">
                            @for (var card : shownConnected)
                                <article class="int-card ${card.brandClass()}"
                                         data-int-card
                                         data-int-search="${card.searchIndex()}"
                                         data-int-category="${card.categoryCode()}"
                                         data-int-status="${card.statusCode()}">
                                    <div class="int-card__head">
                                        @template.integrations.logo(key = card.logoKey(), fallbackName = card.displayName(), size = "md")
                                        <div class="int-card__identity">
                                            <div class="int-card__title-row">
                                                <h3 class="int-card__title"><a href="/integrations/${card.serviceKey()}">${card.displayName()}</a></h3>
                                                <span class="b3c-chip ${card.statusChipClass()}">
                                                    <span class="b3c-dot" aria-hidden="true"></span>${card.statusLabel()}
                                                </span>
                                            </div>
                                            <p class="int-card__meta">${card.categoryLabel()} · ${card.directionLabel()}</p>
                                        </div>
                                    </div>
                                    <p class="int-card__desc">${card.summary()}</p>
                                    <dl class="int-card__metrics" aria-label="${card.displayName()} status metrics">
                                        @for (var metric : card.metrics())
                                            <div>
                                                <dt>${metric.label()}</dt>
                                                <dd class="b3c-num">${metric.value()}</dd>
                                            </div>
                                        @endfor
                                    </dl>
                                    <div class="int-card__foot">
                                        <code class="int-spi-tag">${card.spiModuleName()}</code>
                                        @if (card.needsAttention())
                                            <a class="app-button app-button--main" href="/integrations/${card.serviceKey()}">Review issues</a>
                                        @else
                                            <a class="app-button app-button--standard" href="/integrations/${card.serviceKey()}">Manage</a>
                                        @endif
                                    </div>
                                </article>
                            @endfor
                        </div>
                    </section>
                @endif

                @if (!shownAvailable.isEmpty())
                    <section class="int-section" data-int-section aria-labelledby="int-sec-available">
                        <h2 class="b3c-sec-head" id="int-sec-available"><span>Available to connect</span><span class="b3c-sec-meta b3c-num">${shownAvailable.size()} available</span></h2>
                        <div class="int-card-grid">
                            @for (var card : shownAvailable)
                                <article class="int-card ${card.brandClass()} int-card--available"
                                         data-int-card
                                         data-int-search="${card.searchIndex()}"
                                         data-int-category="${card.categoryCode()}"
                                         data-int-status="${card.statusCode()}">
                                    <div class="int-card__head">
                                        @template.integrations.logo(key = card.logoKey(), fallbackName = card.displayName(), size = "md")
                                        <div class="int-card__identity">
                                            <div class="int-card__title-row">
                                                <h3 class="int-card__title"><a href="/integrations/${card.serviceKey()}">${card.displayName()}</a></h3>
                                                <span class="b3c-chip ${card.statusChipClass()}">
                                                    <span class="b3c-dot" aria-hidden="true"></span>${card.statusLabel()}
                                                </span>
                                            </div>
                                            <p class="int-card__meta">${card.categoryLabel()} · ${card.directionLabel()}</p>
                                        </div>
                                    </div>
                                    <p class="int-card__desc">${card.summary()}</p>
                                    <dl class="int-card__metrics" aria-label="${card.displayName()} status metrics">
                                        @for (var metric : card.metrics())
                                            <div>
                                                <dt>${metric.label()}</dt>
                                                <dd class="b3c-num">${metric.value()}</dd>
                                            </div>
                                        @endfor
                                    </dl>
                                    <div class="int-card__foot">
                                        <code class="int-spi-tag">${card.spiModuleName()}</code>
                                        <a class="app-button app-button--standard" href="/integrations/${card.serviceKey()}">Set up</a>
                                    </div>
                                </article>
                            @endfor
                        </div>
                    </section>
                @endif
            @else
                <section class="int-section" data-int-section aria-label="Filtered services">
                    @if (shownFiltered.isEmpty())
                        <p class="int-filter-empty">No integrations match the selected view and filter criteria.</p>
                    @else
                        <div class="int-card-grid">
                            @for (var card : shownFiltered)
                                <article class="int-card ${card.brandClass()}${card.isAvailable() ? " int-card--available" : ""}"
                                         data-int-card
                                         data-int-search="${card.searchIndex()}"
                                         data-int-category="${card.categoryCode()}"
                                         data-int-status="${card.statusCode()}">
                                    <div class="int-card__head">
                                        @template.integrations.logo(key = card.logoKey(), fallbackName = card.displayName(), size = "md")
                                        <div class="int-card__identity">
                                            <div class="int-card__title-row">
                                                <h3 class="int-card__title"><a href="/integrations/${card.serviceKey()}">${card.displayName()}</a></h3>
                                                <span class="b3c-chip ${card.statusChipClass()}">
                                                    <span class="b3c-dot" aria-hidden="true"></span>${card.statusLabel()}
                                                </span>
                                            </div>
                                            <p class="int-card__meta">${card.categoryLabel()} · ${card.directionLabel()}</p>
                                        </div>
                                    </div>
                                    <p class="int-card__desc">${card.summary()}</p>
                                    <dl class="int-card__metrics" aria-label="${card.displayName()} status metrics">
                                        @for (var metric : card.metrics())
                                            <div>
                                                <dt>${metric.label()}</dt>
                                                <dd class="b3c-num">${metric.value()}</dd>
                                            </div>
                                        @endfor
                                    </dl>
                                    <div class="int-card__foot">
                                        <code class="int-spi-tag">${card.spiModuleName()}</code>
                                        @if (card.needsAttention())
                                            <a class="app-button app-button--main" href="/integrations/${card.serviceKey()}">Review issues</a>
                                        @elseif (card.isAvailable())
                                            <a class="app-button app-button--standard" href="/integrations/${card.serviceKey()}">Set up</a>
                                        @else
                                            <a class="app-button app-button--standard" href="/integrations/${card.serviceKey()}">Manage</a>
                                        @endif
                                    </div>
                                </article>
                            @endfor
                        </div>
                    @endif
                </section>
            @endif

            <p class="int-filter-empty" role="status" aria-live="polite" data-int-filter-empty hidden>No integrations match your current filter.</p>

            @if ("webhooks".equals(page.activeTab()))
                @if (page.canWebhooks())
                    <section class="b3c-box b3c-box--flush" aria-labelledby="int-wh-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="int-wh-title">Active outbound webhooks</h2>
                            <span class="b3c-box__meta b3c-num">${page.webhookEndpoints().size()} configured</span>
                        </div>
                        @if (page.webhookEndpoints().isEmpty())
                            <p class="b3c-box__empty">No outbound webhook subscriptions are registered for this district.</p>
                        @else
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Outbound webhooks table">
                                <table class="b3c-table-wide int-stack">
                                    <caption class="b3c-sr-only">District outbound webhook subscriptions</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col">Name</th>
                                            <th scope="col">Target host</th>
                                            <th scope="col">Subscribed events</th>
                                            <th scope="col">Status</th>
                                            <th scope="col" class="b3c-table-wide__num">Failures</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (var wh : page.webhookEndpoints())
                                            <tr>
                                                <th scope="row" data-label="Name">${wh.name()}</th>
                                                <td data-label="Target host"><code class="int-spi-tag">${wh.targetHost()}</code></td>
                                                <td data-label="Subscribed events">${String.join(", ", wh.events())}</td>
                                                <td data-label="Status">
                                                    <span class="b3c-chip ${wh.active() ? "b3c-chip--ok" : ""}">
                                                        <span class="b3c-dot" aria-hidden="true"></span>${wh.active() ? "Active" : "Disabled"}
                                                    </span>
                                                </td>
                                                <td class="b3c-table-wide__num b3c-num" data-label="Failures">${wh.consecutiveFailures()}</td>
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>
                @endif

                @if (page.canOAuthApps())
                    <section class="b3c-box b3c-box--flush" aria-labelledby="int-oauth-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="int-oauth-title">Registered OAuth 2.0 applications</h2>
                            <span class="b3c-box__meta b3c-num">${page.oauthClients().size()} applications</span>
                        </div>
                        @if (page.oauthClients().isEmpty())
                            <p class="b3c-box__empty">No third-party OAuth 2.0 applications are registered for this district.</p>
                        @else
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="OAuth 2.0 applications table">
                                <table class="b3c-table-wide int-stack">
                                    <caption class="b3c-sr-only">District registered OAuth 2.0 applications</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col">Application</th>
                                            <th scope="col">Publisher</th>
                                            <th scope="col">Redirect host</th>
                                            <th scope="col">Granted scopes</th>
                                            <th scope="col">Status</th>
                                            <th scope="col"><span class="b3c-sr-only">Action</span></th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (var client : page.oauthClients())
                                            <tr>
                                                <th scope="row" data-label="Application">
                                                    <span class="int-client-cell">
                                                        @template.integrations.logo(key = client.logoKey(), fallbackName = client.name(), size = "sm")
                                                        <span>${client.name()}</span>
                                                    </span>
                                                </th>
                                                <td data-label="Publisher">${client.publisherName() != null ? client.publisherName() : "District registered"}</td>
                                                <td data-label="Redirect host"><code class="int-spi-tag">${client.redirectHost() != null ? client.redirectHost() : "—"}</code></td>
                                                <td data-label="Granted scopes">${String.join(", ", client.scopes())}</td>
                                                <td data-label="Status">
                                                    <span class="b3c-chip ${client.active() ? "b3c-chip--ok" : ""}">
                                                        <span class="b3c-dot" aria-hidden="true"></span>${client.active() ? "Active" : "Revoked"}
                                                    </span>
                                                </td>
                                                <td class="b3c-table-wide__actions" data-label="Action">
                                                    @if (client.active())
                                                        <form method="post" action="/integrations/oauth-clients/${client.clientId()}/revoke" class="int-inline-form">
                                                            @template.layout.csrf()
                                                            <button type="submit" class="app-button app-button--text">Revoke</button>
                                                        </form>
                                                    @else
                                                        <span class="b3c-quiet">Revoked</span>
                                                    @endif
                                                </td>
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>
                @endif
            @endif
        </div>
        <script src="/js/integrations.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
    `
)
