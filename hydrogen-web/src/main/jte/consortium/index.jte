@import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumBlueprintView
@import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumConsoleSnapshot
@import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumSettingsView
@import org.hydrogen.domain.consortium.ConsortiumModels.DistrictLifecycleStatus
@import org.hydrogen.domain.consortium.ConsortiumModels.EntityKind
@import org.hydrogen.domain.consortium.ConsortiumModels.FleetSummary
@import org.hydrogen.domain.consortium.ConsortiumModels.HealthStatus
@import org.hydrogen.domain.consortium.ConsortiumModels.HostedDistrictView
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param ConsortiumConsoleSnapshot snapshot
@param String statusFilter = ""
@param String searchQuery = ""
@param String notice = null
@param String error = null
!{
    ConsortiumSettingsView settings = snapshot.settings();
    FleetSummary summary = snapshot.summary();
    String activeStatus = statusFilter == null ? "" : statusFilter.trim();
    String activeQuery = searchQuery == null ? "" : searchQuery.trim();
    boolean isFiltered = !activeStatus.isEmpty() || !activeQuery.isEmpty();
    String healthTileClass = summary.totalDistricts() > 0 && summary.healthyDistricts() == summary.totalDistricts()
            ? "con-fig--ok"
            : (summary.healthyDistricts() > 0 ? "con-fig--warn" : "con-fig--neutral");
}

@template.layout.district_admin_shell(
    pageTitle = "Consortium Console",
    districtName = districtName,
    schoolName = settings.consortiumName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Consortium Console",
    activeSection = "consortium",
    heading = "Consortium Console",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.consortium.pivots(activeTab = "fleet")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/consortium/scripts/fleet-upgrade.ps1">@template.layout.icon(name = "download")Fleet Upgrade Script</a>
        <a class="app-button app-button--main" href="#register-district">@template.layout.icon(name = "add")Register District</a>
    `,
    main = @`
    <div class="con-page">
        @if (notice != null && !notice.isBlank())
            <div class="con-banner con-banner--ok" role="status" data-toast>
                <div class="con-banner__body">
                    @template.layout.icon(name = "check")
                    <div>
                        <p class="con-banner__title">${notice}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="con-banner con-banner--danger" role="alert">
                <div class="con-banner__body">
                    @template.layout.icon(name = "warning")
                    <div>
                        <p class="con-banner__title">${error}</p>
                    </div>
                </div>
            </div>
        @endif

        <dl class="b3c-figures">
            <div class="con-fig--accent">
                <dt>Hosted Districts</dt>
                <dd class="b3c-num">${summary.totalDistricts()} <small>${summary.plannedDistricts()} planned · ${summary.suspendedDistricts()} suspended</small></dd>
            </div>
            <div class="con-fig--indigo">
                <dt>Live / Onboarding</dt>
                <dd class="b3c-num">${summary.liveDistricts()} / ${summary.onboardingDistricts()} <small>${summary.liveDistricts()} live · ${summary.onboardingDistricts()} onboarding</small></dd>
            </div>
            <div class="con-fig--neutral">
                <dt>Students Across Fleet</dt>
                <dd class="b3c-num">${summary.totalStudents()} <small>${summary.totalStaff()} staff across consortium</small></dd>
            </div>
            <div class="${healthTileClass}">
                <dt>Healthy Connections</dt>
                <dd class="b3c-num">${summary.healthyDistricts()} <small>of ${summary.totalDistricts()} hosted databases</small></dd>
            </div>
        </dl>

        <section class="b3c-box b3c-box--flush" aria-labelledby="con-fleet-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="con-fleet-title">Hosted Districts Fleet</h2>
                <span class="b3c-box__meta b3c-num">${snapshot.districts().size()} shown · ${settings.consortiumName()}</span>
            </div>

            <form method="get" action="/consortium" class="b3c-filter con-filter" aria-label="Filter hosted districts">
                <label class="con-filter__field">
                    <span class="con-filter__label">Lifecycle Status</span>
                    <select class="con-select" name="status">
                        <option value="" selected="${activeStatus.isEmpty()}">All statuses</option>
                        @for (DistrictLifecycleStatus st : DistrictLifecycleStatus.values())
                            <option value="${st.dbValue()}" selected="${st.dbValue().equalsIgnoreCase(activeStatus)}">${st.displayLabel()}</option>
                        @endfor
                    </select>
                </label>
                <label class="con-filter__field con-filter__field--wide">
                    <span class="con-filter__label">Search Fleet</span>
                    <input class="con-input" type="search" name="q" value="${activeQuery}" placeholder="Search by district name, slug, or 5-digit code">
                </label>
                <div class="con-filter__actions">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Filter</button>
                    @if (isFiltered)
                        <a class="app-button app-button--standard" href="/consortium">Clear</a>
                    @endif
                </div>
            </form>

            @if (snapshot.districts().isEmpty())
                <p class="b3c-box__empty">No hosted districts match the current filter. Register a member district below to stage provisioning scripts and health tracking.</p>
            @else
                <div class="con-table-scroll">
                    <table class="b3c-table-wide con-fleet-table" data-no-row-select>
                        <caption class="b3c-sr-only">Hosted consortium districts</caption>
                        <thead>
                            <tr>
                                <th scope="col">District</th>
                                <th scope="col">Host &amp; Database</th>
                                <th scope="col">Lifecycle &amp; Onboarding</th>
                                <th scope="col">Schema &amp; Health</th>
                                <th scope="col">Integrations</th>
                                <th scope="col" class="b3c-table-wide__actions">Actions</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (HostedDistrictView d : snapshot.districts())
                                !{
                                    String statusChipClass = switch (d.status()) {
                                        case LIVE -> "b3c-chip--ok";
                                        case ONBOARDING -> "b3c-chip--info";
                                        case PROVISIONING -> "b3c-chip--warn";
                                        case PLANNED -> "";
                                        case SUSPENDED -> "b3c-chip--alert";
                                    };
                                    String statusIcon = switch (d.status()) {
                                        case LIVE -> "check";
                                        case ONBOARDING -> "schedule";
                                        case PROVISIONING -> "sync";
                                        case PLANNED -> "event";
                                        case SUSPENDED -> "block";
                                    };
                                    String healthChipClass = switch (d.lastHealthStatus()) {
                                        case HEALTHY -> "b3c-chip--ok";
                                        case DEGRADED -> "b3c-chip--warn";
                                        case OFFLINE -> "b3c-chip--alert";
                                        case NOT_PROVISIONED -> "";
                                    };
                                    String healthIcon = switch (d.lastHealthStatus()) {
                                        case HEALTHY -> "check";
                                        case DEGRADED -> "warning";
                                        case OFFLINE -> "cloud_off";
                                        case NOT_PROVISIONED -> "hourglass_empty";
                                    };
                                    int pct = Math.max(0, Math.min(100, d.onboardingPct()));
                                }
                                <tr>
                                    <th scope="row">
                                        <div class="con-cell-stack">
                                            <span class="con-cell-primary">${d.displayName()}</span>
                                            <div class="con-cell-meta">
                                                @if (d.stateDistrictCode() != null && !d.stateDistrictCode().isBlank())
                                                    <code class="con-code b3c-num">${d.stateDistrictCode()}</code>
                                                @endif
                                                <span class="b3c-chip">${d.entityKind().displayLabel()}</span>
                                                @if (d.blueprintName() != null && !d.blueprintName().isBlank())
                                                    <span>${d.blueprintName()}</span>
                                                @endif
                                            </div>
                                        </div>
                                    </th>
                                    <td>
                                        <div class="con-cell-stack">
                                            <code class="con-code">${d.hostname()}</code>
                                            <code class="con-code">${d.databaseName()}</code>
                                        </div>
                                    </td>
                                    <td>
                                        <div class="con-cell-stack">
                                            <div>
                                                <span class="b3c-chip ${statusChipClass}">@template.layout.icon(name = statusIcon)${d.status().displayLabel()}</span>
                                            </div>
                                            <div class="con-progress-row">
                                                <progress class="con-progress" value="${pct}" max="100" aria-label="Onboarding progress for ${d.displayName()}"></progress>
                                                <span class="con-progress-pct">${pct}%</span>
                                            </div>
                                        </div>
                                    </td>
                                    <td>
                                        <div class="con-cell-stack">
                                            <div class="con-cell-meta">
                                                <code class="con-code b3c-num">${d.schemaVersion() != null && !d.schemaVersion().isBlank() ? d.schemaVersion() : "Unmigrated"}</code>
                                                <span class="b3c-chip ${healthChipClass}">@template.layout.icon(name = healthIcon)${d.lastHealthStatus().displayLabel()}</span>
                                            </div>
                                            @if (d.lastHealthDetail() != null && !d.lastHealthDetail().isBlank())
                                                <span class="con-cell-meta">${d.lastHealthDetail()}</span>
                                            @endif
                                        </div>
                                    </td>
                                    <td>
                                        <div class="con-badges">
                                            <span class="con-tag ${d.countyHubConnected() ? "con-tag--on" : "con-tag--off"}">County Hub</span>
                                            <span class="con-tag ${d.ssoConfigured() ? "con-tag--on" : "con-tag--off"}">SSO</span>
                                            <span class="con-tag ${d.midatahubConfigured() ? "con-tag--on" : "con-tag--off"}">MiDataHub</span>
                                        </div>
                                    </td>
                                    <td class="b3c-table-wide__actions">
                                        <details class="con-actions">
                                            <summary class="app-button app-button--standard con-actions__trigger">Actions @template.layout.icon(name = "expand_more")</summary>
                                            <div class="con-actions__menu">
                                                <form method="post" action="/consortium/districts/${d.id()}/provision" class="con-actions__form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="liveApply" value="false">
                                                    <button type="submit" class="con-actions__item con-actions__item--main">@template.layout.icon(name = "play_arrow")Stage / Dry-Run Provision</button>
                                                </form>
                                                <form method="post" action="/consortium/districts/${d.id()}/provision" class="con-actions__form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="liveApply" value="true">
                                                    <button type="submit" class="con-actions__item">@template.layout.icon(name = "bolt")Run Live Provision</button>
                                                </form>
                                                <form method="post" action="/consortium/districts/${d.id()}/health" class="con-actions__form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="con-actions__item">@template.layout.icon(name = "sync")Refresh Health</button>
                                                </form>
                                                <div class="con-actions__sep" role="separator"></div>
                                                <a class="con-actions__item" href="/consortium/districts/${d.id()}/provision.sql">@template.layout.icon(name = "download")Download SQL Script</a>
                                                <a class="con-actions__item" href="/consortium/districts/${d.id()}/provision.ps1">@template.layout.icon(name = "download")Download PowerShell Script</a>
                                                <div class="con-actions__sep" role="separator"></div>
                                                @if (d.status() == DistrictLifecycleStatus.SUSPENDED)
                                                    <form method="post" action="/consortium/districts/${d.id()}/status" class="con-actions__form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="status" value="live">
                                                        <button type="submit" class="con-actions__item con-actions__item--main">@template.layout.icon(name = "check")Resume</button>
                                                    </form>
                                                @else
                                                    @if (d.status() != DistrictLifecycleStatus.LIVE)
                                                        <form method="post" action="/consortium/districts/${d.id()}/status" class="con-actions__form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="status" value="live">
                                                            <button type="submit" class="con-actions__item con-actions__item--main">@template.layout.icon(name = "verified")Mark Live</button>
                                                        </form>
                                                    @endif
                                                    <form method="post" action="/consortium/districts/${d.id()}/status" class="con-actions__form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="status" value="suspended">
                                                        <button type="submit" class="con-actions__item con-actions__item--danger">@template.layout.icon(name = "pause")Suspend</button>
                                                    </form>
                                                @endif
                                            </div>
                                        </details>
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        <section class="b3c-box" id="register-district" aria-labelledby="con-register-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="con-register-title">Register &amp; Stage New Hosted District</h2>
                <span class="b3c-box__meta">Defaults: ${settings.baseDomain()} · ${settings.dbNamePrefix()}&lt;slug&gt;</span>
            </div>
            <form method="post" action="/consortium/districts" class="con-stack">
                @template.layout.csrf()
                <div class="con-form-grid con-form-grid--3">
                    <label class="con-field">
                        <span class="con-field__label">Display Name</span>
                        <input class="con-input" type="text" name="displayName" required maxlength="160" placeholder="e.g. Riverbend Public Schools">
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">Slug (lowercase)</span>
                        <input class="con-input" type="text" name="slug" required maxlength="64" placeholder="e.g. riverbend">
                        <span class="con-field__hint">Lowercase letters, digits, and hyphens only.</span>
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">State District Code (5-digit)</span>
                        <input class="con-input" type="text" name="stateDistrictCode" maxlength="16" placeholder="e.g. 82140">
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">Entity Kind</span>
                        <select class="con-select" name="entityKind" required>
                            @for (EntityKind kind : EntityKind.values())
                                <option value="${kind.dbValue()}">${kind.displayLabel()}</option>
                            @endfor
                        </select>
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">Regional Blueprint</span>
                        <select class="con-select" name="blueprintId">
                            <option value="">Use Consortium Defaults</option>
                            @for (ConsortiumBlueprintView bp : snapshot.blueprints())
                                <option value="${bp.id()}">${bp.displayName()} (${bp.entityKind().displayLabel()})</option>
                            @endfor
                        </select>
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">Initial Admin Name</span>
                        <input class="con-input" type="text" name="initialAdminName" maxlength="140" placeholder="e.g. Jordan Rivera">
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">Initial Admin Email</span>
                        <input class="con-input" type="email" name="initialAdminEmail" maxlength="200" placeholder="e.g. jrivera@riverbend.k12.mi.us">
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">Hostname Override (optional)</span>
                        <input class="con-input" type="text" name="hostname" maxlength="200" placeholder="Auto: &lt;slug&gt;.${settings.baseDomain()}">
                        <span class="con-field__hint">Leave blank to auto-generate from consortium base domain.</span>
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">Database Name Override (optional)</span>
                        <input class="con-input" type="text" name="databaseName" maxlength="128" placeholder="Auto: ${settings.dbNamePrefix()}&lt;slug&gt;">
                        <span class="con-field__hint">Leave blank to auto-generate using SQL Server database prefix.</span>
                    </label>
                </div>

                <div class="con-checks-row" role="group" aria-label="Default district integrations">
                    <label class="con-check-label">
                        <input type="checkbox" name="countyHubConnected" value="true" checked>
                        <span>Connect to County Hub</span>
                    </label>
                    <label class="con-check-label">
                        <input type="checkbox" name="ssoConfigured" value="true" checked>
                        <span>Configure Regional SSO</span>
                    </label>
                    <label class="con-check-label">
                        <input type="checkbox" name="midatahubConfigured" value="true" checked="${settings.defaultMidatahubEnabled()}">
                        <span>Enable MiDataHub</span>
                    </label>
                </div>

                <div class="con-form-actions">
                    <span class="con-field__hint">Staging a district creates its fleet record and generates ready-to-run SQL Server &amp; PowerShell provisioning scripts.</span>
                    <div class="con-form-actions__group">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Register &amp; Stage District</button>
                    </div>
                </div>
            </form>
        </section>
    </div>
    `
)
