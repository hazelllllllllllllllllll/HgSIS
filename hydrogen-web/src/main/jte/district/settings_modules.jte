@import java.util.List
@import org.hydrogen.domain.district.DistrictSettingsModels.ModuleSwitchRow
@import org.hydrogen.domain.district.DistrictSettingsModels.SettingsOverviewMetrics
@import org.hydrogen.domain.enrollment.Problem
@import org.hydrogen.web.district.DistrictSettingsController
@import org.hydrogen.web.ui.shell.UiShellContext
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param SettingsOverviewMetrics metrics
@param List<ModuleSwitchRow> modules
@param List<Problem> problems
@param String notice = null
!{var terms = UiShellContext.terminology();}

@template.layout.b3c_shell(
    pageTitle = "Enabled Features",
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "District Settings",
    heading = "District Settings",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.district.settings_pivots(activeTab = "modules")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/integrations">@template.layout.icon(name = "extension")Integration Hub</a>
    `,
    main = @`
    <div class="ds-stack">
        @if (notice != null && !notice.isBlank())
            <div class="ds-banner ds-banner--ok" role="status">
                @template.layout.icon(name = "check")
                <span>${notice}</span>
            </div>
        @endif

        @if (problems != null && !problems.isEmpty())
            <div class="ds-banner ds-banner--error" role="alert">
                @template.layout.icon(name = "warning")
                <div>
                    <div>Could not update module switch:</div>
                    <ul class="ds-errors-list">
                        @for (var problem : problems)
                            <li>${problem.message()}</li>
                        @endfor
                    </ul>
                </div>
            </div>
        @endif

        <dl class="b3c-figures">
            <div>
                <dt>Features enabled</dt>
                <dd>${metrics.enabledModules()}</dd>
            </div>
            <div>
                <dt>Features disabled</dt>
                <dd>${metrics.totalModules() - metrics.enabledModules()}</dd>
            </div>
            <div>
                <dt>Total features</dt>
                <dd>${metrics.totalModules()}</dd>
            </div>
            <div>
                <dt>Active ${terms.buildingPlural()}</dt>
                <dd>${metrics.activeSchools()}</dd>
            </div>
        </dl>

        <section class="b3c-box b3c-box--flush">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title">Enabled District Features</h2>
                <span class="b3c-box__meta">Disabling a feature hides it from staff navigation without deleting historical data</span>
            </div>
            <div class="b3c-box__scroll">
                <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Enabled district features</caption>
                        <thead>
                            <tr>
                                <th scope="col">Module</th>
                                <th scope="col">Area</th>
                                <th scope="col">Status</th>
                                <th scope="col">Last changed</th>
                                <th scope="col">Action</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var mod : modules)
                                <tr>
                                    <td>
                                        <strong>${mod.label()}</strong>
                                        <p class="ds-meta-line">${mod.description()}</p>
                                    </td>
                                    <td>${mod.category()}</td>
                                    <td>
                                        @if (mod.enabled())
                                            <span class="ds-pill ds-pill--active">Enabled</span>
                                        @else
                                            <span class="ds-pill ds-pill--inactive">Disabled</span>
                                        @endif
                                    </td>
                                    <td>
                                        <span>${DistrictSettingsController.formatTimestamp(mod.updatedAt())}</span>
                                        @if (mod.updatedByName() != null && !mod.updatedByName().isBlank())
                                            <p class="ds-meta-line">by ${mod.updatedByName()}</p>
                                        @endif
                                    </td>
                                    <td>
                                        <form method="post" action="/district/settings/modules/${mod.moduleKey()}/toggle" class="ds-inline-form">
                                            @template.layout.csrf()
                                            <input type="hidden" name="enabled" value="${!mod.enabled()}">
                                            @if (mod.enabled())
                                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "power_settings_new")Disable</button>
                                            @else
                                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "check")Enable</button>
                                            @endif
                                        </form>
                                    </td>
                                </tr>
                            @endfor
                    </tbody>
                </table>
            </div>
        </section>
    </div>
    `
)
