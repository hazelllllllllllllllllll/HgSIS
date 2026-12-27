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
@param String bundleLabel = "Full SIS Suite"
@param boolean crossoverMode = false
!{var terms = UiShellContext.terminology();
  boolean mtssOnly = UiShellContext.isMtssStandalone();
  var mtssModuleKeys = java.util.Set.of("mtss", "counseling", "outreach", "integrations", "data_workspace", "special_ed");
  var visibleModules = mtssOnly
      ? modules.stream().filter(m -> mtssModuleKeys.contains(m.moduleKey())).toList()
      : modules;
  String effectiveBundleLabel = (bundleLabel != null && !bundleLabel.isBlank()) ? bundleLabel : "Full SIS Suite";
  long enabledVisibleCount = visibleModules.stream().filter(ModuleSwitchRow::enabled).count();}

@template.layout.district_admin_shell(
    pageTitle = "Enabled Features",
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "District Settings",
    activeSection = "modules",
    heading = "Enabled features",
    extraCss = extraCss,
    stepper = @``,
    headerActions = @``,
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

        @if (mtssOnly)
            <div class="ds-banner ds-banner--ok" role="status">
                @template.layout.icon(name = "info")
                <span>You're in MTSS Standalone mode, so we only show MTSS, family communication, and sync features here. Switch Product edition in Profile + branding anytime to enable full SIS modules.</span>
            </div>
        @endif

        <section class="b3c-box" aria-label="Active license package">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title">Active package: ${effectiveBundleLabel}</h2>
                @if (crossoverMode)
                    <span class="ds-pill ds-pill--accent">Crossover Mode</span>
                @else
                    <span class="ds-pill ds-pill--active">Full SIS</span>
                @endif
            </div>
            <p class="ds-meta-line">
                Pause or resume any module in your active package without deleting historical data.
                Modules outside your active package remain hidden until added to your subscription.
            </p>
        </section>

        <dl class="b3c-figures">
            <div>
                <dt>Features enabled</dt>
                <dd>${enabledVisibleCount}</dd>
            </div>
            <div>
                <dt>Features paused</dt>
                <dd>${visibleModules.size() - enabledVisibleCount}</dd>
            </div>
            <div>
                <dt>Licensed features</dt>
                <dd>${visibleModules.size()}</dd>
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
                        @if (visibleModules.isEmpty())
                            <tr>
                                <td colspan="5">No licensed modules are active in this package yet.</td>
                            </tr>
                        @else
                            @for (var mod : visibleModules)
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
                                            <span class="ds-pill ds-pill--inactive">Paused</span>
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
                                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "power_settings_new")Pause</button>
                                            @else
                                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "check")Enable</button>
                                            @endif
                                        </form>
                                    </td>
                                </tr>
                            @endfor
                        @endif
                    </tbody>
                </table>
            </div>
        </section>
    </div>
    `
)
