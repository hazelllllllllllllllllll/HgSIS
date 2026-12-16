@import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumConsoleSnapshot
@import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumSettingsView
@import org.hydrogen.domain.consortium.ConsortiumModels.ProvisioningRunView
@import org.hydrogen.web.consortium.ConsortiumConsoleController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param ConsortiumConsoleSnapshot snapshot
@param String notice = null
@param String error = null
!{
    ConsortiumSettingsView settings = snapshot.settings();
}

@template.layout.b3c_shell(
    pageTitle = "Consortium Settings",
    districtName = districtName,
    schoolName = settings.consortiumName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Consortium Console",
    heading = "Consortium Settings",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.consortium.pivots(activeTab = "settings")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/consortium">@template.layout.icon(name = "arrow_back")Hosted Districts</a>
        <a class="app-button app-button--main" href="/consortium/scripts/fleet-upgrade.ps1">@template.layout.icon(name = "download")Fleet Upgrade Script</a>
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

        <section class="b3c-box" aria-labelledby="con-settings-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="con-settings-title">Regional Consortium Settings &amp; Hosting Defaults</h2>
                <span class="b3c-box__meta">Last updated ${ConsortiumConsoleController.formatTimestamp(settings.updatedAt())}</span>
            </div>
            <form method="post" action="/consortium/settings" class="con-stack">
                @template.layout.csrf()
                <div class="con-form-grid">
                    <label class="con-field">
                        <span class="con-field__label">Consortium Name</span>
                        <input class="con-input" type="text" name="consortiumName" required maxlength="160" value="${settings.consortiumName()}">
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">ISD / ESA Code (5-digit)</span>
                        <input class="con-input" type="text" name="isdCode" maxlength="16" value="${settings.isdCode() != null ? settings.isdCode() : ""}" placeholder="e.g. 82000">
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">Base Domain</span>
                        <input class="con-input" type="text" name="baseDomain" required maxlength="160" value="${settings.baseDomain()}" placeholder="e.g. sis.countyisd.org">
                        <span class="con-field__hint">Used to auto-generate district hostnames (&lt;slug&gt;.&lt;base-domain&gt;).</span>
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">SQL Server Host</span>
                        <input class="con-input" type="text" name="sqlServerHost" required maxlength="200" value="${settings.sqlServerHost()}" placeholder="e.g. sql-prod.countyisd.local:1433">
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">Database Name Prefix</span>
                        <input class="con-input" type="text" name="dbNamePrefix" required maxlength="40" value="${settings.dbNamePrefix()}" placeholder="e.g. hydrogen_lea_">
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">County Hub URL</span>
                        <input class="con-input" type="url" name="countyHubUrl" maxlength="300" value="${settings.countyHubUrl() != null ? settings.countyHubUrl() : ""}" placeholder="https://hub.countyisd.org">
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">Default SSO Provider</span>
                        <select class="con-select" name="defaultSsoProvider" required>
                            <option value="oidc_entra" selected="${"oidc_entra".equals(settings.defaultSsoProvider())}">Microsoft Entra ID (OIDC)</option>
                            <option value="oidc_google" selected="${"oidc_google".equals(settings.defaultSsoProvider())}">Google Workspace (OIDC)</option>
                            <option value="oidc_adfs" selected="${"oidc_adfs".equals(settings.defaultSsoProvider())}">ADFS / On-Premises OIDC</option>
                            <option value="passwordless_only" selected="${"passwordless_only".equals(settings.defaultSsoProvider())}">Email Passcode / Passkeys Only</option>
                        </select>
                    </label>
                    <label class="con-field">
                        <span class="con-field__label">Default SSO Issuer URL</span>
                        <input class="con-input" type="url" name="defaultSsoIssuerUrl" maxlength="300" value="${settings.defaultSsoIssuerUrl() != null ? settings.defaultSsoIssuerUrl() : ""}" placeholder="https://login.microsoftonline.com/&lt;tenant-id&gt;/v2.0">
                    </label>
                </div>

                <div class="con-checks-row">
                    <label class="con-check-label">
                        <input type="checkbox" name="defaultMidatahubEnabled" value="true" checked="${settings.defaultMidatahubEnabled()}">
                        <span>Enable MiDataHub by default for newly registered member districts</span>
                    </label>
                </div>

                <div class="con-form-actions">
                    <span class="con-field__hint">These defaults populate generated SQL Server provisioning scripts, IIS / Self-Hosted Server PowerShell automation, and new district registrations.</span>
                    <div class="con-form-actions__group">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save Consortium Settings</button>
                    </div>
                </div>
            </form>
        </section>

        <section class="con-script-card" aria-labelledby="con-scripts-title">
            <div class="con-script-card__copy">
                <h2 class="con-script-card__title" id="con-scripts-title">@template.layout.icon(name = "build")Fleet Automation Scripts</h2>
                <p class="con-script-card__text">Download an idempotent PowerShell rolling upgrade script targeting SQL Server and IIS / Self-Hosted Server deployments across every active member district in the consortium.</p>
            </div>
            <div class="con-script-card__actions">
                <a class="app-button app-button--main" href="/consortium/scripts/fleet-upgrade.ps1">@template.layout.icon(name = "download")Download Rolling Fleet Upgrade PowerShell Script</a>
            </div>
        </section>

        <section class="b3c-box b3c-box--flush" aria-labelledby="con-audit-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="con-audit-title">Recent Provisioning &amp; Fleet Activity Log</h2>
                <span class="b3c-box__meta b3c-num">${snapshot.recentRuns().size()} recent entries</span>
            </div>

            @if (snapshot.recentRuns().isEmpty())
                <p class="b3c-box__empty">No provisioning runs or script exports recorded yet.</p>
            @else
                <div class="con-table-scroll">
                    <table class="b3c-table-wide con-fleet-table" data-no-row-select>
                        <caption class="b3c-sr-only">Provisioning runs and script exports</caption>
                        <thead>
                            <tr>
                                <th scope="col">Run Kind</th>
                                <th scope="col">District</th>
                                <th scope="col">Status</th>
                                <th scope="col">Schema</th>
                                <th scope="col">Summary</th>
                                <th scope="col">Timestamp</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (ProvisioningRunView run : snapshot.recentRuns())
                                !{
                                    String runStatus = run.status() == null ? "" : run.status().trim().toLowerCase(java.util.Locale.ROOT);
                                    String runChipClass = switch (runStatus) {
                                        case "succeeded", "completed", "ok" -> "b3c-chip--ok";
                                        case "failed", "error" -> "b3c-chip--alert";
                                        case "dry_run", "dry_run_ok", "running", "in_progress", "staged" -> "b3c-chip--info";
                                        default -> "b3c-chip--warn";
                                    };
                                }
                                <tr>
                                    <th scope="row"><code class="con-code">${run.runKind()}</code></th>
                                    <td>${run.districtName() != null && !run.districtName().isBlank() ? run.districtName() : "Fleet-wide"}</td>
                                    <td><span class="b3c-chip ${runChipClass}">${ConsortiumConsoleController.formatRunStatus(run.status())}</span></td>
                                    <td>
                                        @if (run.schemaVersionAfter() != null && !run.schemaVersionAfter().isBlank())
                                            <code class="con-code b3c-num">${run.schemaVersionAfter()}</code>
                                        @else
                                            <span class="b3c-quiet">—</span>
                                        @endif
                                    </td>
                                    <td>${run.summaryText() != null && !run.summaryText().isBlank() ? run.summaryText() : "—"}</td>
                                    <td class="b3c-num">${ConsortiumConsoleController.formatTimestamp(run.startedAt())}</td>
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
