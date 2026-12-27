@import java.util.List
@import org.hydrogen.domain.district.ModuleCatalog.LicenseBundle
@import org.hydrogen.web.operator.OperatorLicensingController.DistrictCardView
@import org.hydrogen.web.operator.OperatorLicensingController.ModuleCategoryGroup
@param List<DistrictCardView> districts
@param DistrictCardView selectedDistrict = null
@param List<LicenseBundle> bundles
@param List<ModuleCategoryGroup> categoryGroups
@param int totalModuleCount
@param boolean multiTenant = false
@param String notice = null
@param String error = null
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="robots" content="noindex, nofollow">
    <meta name="referrer" content="no-referrer">
    <title>Global Vendor Licensing Console</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/operator.css">
</head>
<body class="op-body school-color--blue">
<a class="b3c-skip" href="#main-content">Skip to main content</a>

<header class="op-bar">
    <div class="op-bar__brand">
        <span class="op-bar__title">Global Vendor Licensing Console</span>
        @if (multiTenant)
            <span class="op-pill op-pill--bar">Multi-Tenant Control</span>
        @else
            <span class="op-pill op-pill--bar">Single-District Mode</span>
        @endif
    </div>
    <div class="op-bar__actions">
        <form method="post" action="/operator/sign-out" class="op-inline-form">
            @template.layout.csrf()
            <button type="submit" class="op-bar__btn">
                @template.layout.icon(name = "logout")
                <span>Sign out</span>
            </button>
        </form>
    </div>
</header>

<main class="op-main" id="main-content">
    <div class="op-page-head">
        <div>
            <p class="op-eyebrow">Global Entitlement Control Plane</p>
            <h1 class="op-page-title">District module licensing</h1>
            <p class="op-page-sub">
                Provision 1-click starter bundles or granular module entitlements across all active districts.
                Changes apply immediately across navigation, home screens, and route guards with zero restart.
            </p>
        </div>
        <dl class="op-summary-strip" aria-label="Console totals">
            <div>
                <dt>Active districts</dt>
                <dd>${districts.size()}</dd>
            </div>
            <div>
                <dt>Catalog modules</dt>
                <dd>${totalModuleCount}</dd>
            </div>
            <div>
                <dt>Starter bundles</dt>
                <dd>${bundles.size()}</dd>
            </div>
        </dl>
    </div>

    @if (notice != null && !notice.isBlank())
        <div class="op-banner op-banner--ok" role="status">
            @template.layout.icon(name = "check")
            <span>${notice}</span>
        </div>
    @endif

    @if (error != null && !error.isBlank())
        <div class="op-banner op-banner--error" role="alert">
            @template.layout.icon(name = "warning")
            <span>${error}</span>
        </div>
    @endif

    @if (districts.isEmpty())
        <section class="op-panel">
            <h2 class="op-panel__title">No active districts found</h2>
            <p class="op-muted">No active districts are registered in this environment yet.</p>
        </section>
    @else
        <section class="op-section" aria-label="Active districts">
            <div class="op-section__head">
                <h2 class="op-section__title">Active districts (${districts.size()})</h2>
                <span class="op-muted">Select a district to apply a starter bundle or customize licensed modules</span>
            </div>
            <div class="op-district-grid">
                @for (var d : districts)
                    !{boolean isSelected = selectedDistrict != null && selectedDistrict.slug().equals(d.slug());}
                    <a
                        class="op-district-card${isSelected ? " op-district-card--selected" : ""}"
                        href="/operator/licenses?district=${d.slug()}"
                        aria-current="${isSelected ? "page" : "false"}">
                        <div class="op-district-card__top">
                            <span class="op-district-card__name">${d.displayName()}</span>
                            @if (d.crossoverMode())
                                <span class="op-pill op-pill--crossover">Crossover Mode</span>
                            @else
                                <span class="op-pill op-pill--full">Full SIS</span>
                            @endif
                        </div>
                        <div class="op-district-card__slug"><code class="op-code">${d.slug()}</code></div>
                        <div class="op-district-card__meta">
                            <span class="op-pill op-pill--bundle">${d.bundleLabel()}</span>
                            <span class="op-district-card__count">${d.licensedCount()} / ${d.totalModules()} modules licensed</span>
                        </div>
                    </a>
                @endfor
            </div>
        </section>

        @if (selectedDistrict != null)
            <section class="op-panel op-selected-head" aria-label="Selected district status">
                <div class="op-selected-head__info">
                    <div class="op-selected-head__title-row">
                        <h2 class="op-selected-head__title">${selectedDistrict.displayName()}</h2>
                        <code class="op-code">${selectedDistrict.slug()}</code>
                        @if (selectedDistrict.crossoverMode())
                            <span class="op-pill op-pill--crossover">Crossover Mode</span>
                        @else
                            <span class="op-pill op-pill--full">Full SIS</span>
                        @endif
                    </div>
                    <p class="op-muted">
                        Active package: <strong>${selectedDistrict.bundleLabel()}</strong>
                        · ${selectedDistrict.licensedCount()} of ${selectedDistrict.totalModules()} modules licensed
                        · ${selectedDistrict.activeCount()} currently active in district navigation
                    </p>
                </div>
                <div class="op-selected-head__audit">
                    <span class="op-muted">Last control update: ${selectedDistrict.updatedAtDisplay()}</span>
                </div>
            </section>

            <section class="op-panel" aria-labelledby="op-bundles-heading">
                <div class="op-panel__head">
                    <div>
                        <h2 class="op-panel__title" id="op-bundles-heading">1-Click starter bundles</h2>
                        <p class="op-muted">Apply a curated package to ${selectedDistrict.displayName()}. Newly granted modules enable immediately; revoked modules are disabled cleanly without deleting data.</p>
                    </div>
                </div>
                <div class="op-bundle-grid">
                    @for (var bundle : bundles)
                        !{boolean currentBundle = bundle.key().equalsIgnoreCase(selectedDistrict.bundleKey());}
                        <article class="op-bundle-card${currentBundle ? " op-bundle-card--active" : ""}">
                            <div class="op-bundle-card__head">
                                <h3 class="op-bundle-card__title">${bundle.label()}</h3>
                                @if (currentBundle)
                                    <span class="op-pill op-pill--full">Active</span>
                                @else
                                    <span class="op-pill op-pill--neutral">${bundle.moduleKeys().size()} modules</span>
                                @endif
                            </div>
                            <p class="op-bundle-card__tagline">${bundle.tagline()}</p>
                            <div class="op-bundle-card__foot">
                                <span class="op-muted">${bundle.moduleKeys().size()} / ${totalModuleCount} modules</span>
                                <form method="post" action="/operator/licenses/${selectedDistrict.slug()}/bundle" class="op-inline-form">
                                    @template.layout.csrf()
                                    <input type="hidden" name="bundleKey" value="${bundle.key()}">
                                    <button type="submit" class="op-btn ${currentBundle ? "op-btn--secondary" : "op-btn--primary"}">
                                        @if (currentBundle)
                                            Re-apply bundle
                                        @else
                                            Apply bundle
                                        @endif
                                    </button>
                                </form>
                            </div>
                        </article>
                    @endfor
                </div>
            </section>

            <section class="op-panel" aria-labelledby="op-granular-heading">
                <div class="op-panel__head">
                    <div>
                        <h2 class="op-panel__title" id="op-granular-heading">Granular module entitlements</h2>
                        <p class="op-muted">
                            Check any combination of the ${totalModuleCount} catalog modules for ${selectedDistrict.displayName()}.
                            Unchecking Core SIS automatically runs the district in Crossover Mode alongside its external host SIS.
                        </p>
                    </div>
                </div>

                <form method="post" action="/operator/licenses/${selectedDistrict.slug()}" class="op-entitlement-form">
                    @template.layout.csrf()

                    <div class="op-category-list">
                        @for (var group : categoryGroups)
                            <fieldset class="op-cat-group">
                                <legend class="op-cat-group__title">${group.category()}</legend>
                                <div class="op-module-grid">
                                    @for (var mod : group.modules())
                                        !{boolean isLic = selectedDistrict.isLicensed(mod.key());
                                          boolean isAct = selectedDistrict.isActive(mod.key());}
                                        <label class="op-module-tile${isLic ? " op-module-tile--licensed" : ""}">
                                            <span class="op-module-tile__check">
                                                <input
                                                    type="checkbox"
                                                    name="modules"
                                                    value="${mod.key()}"
                                                    checked="${isLic}">
                                            </span>
                                            <span class="op-module-tile__body">
                                                <span class="op-module-tile__head">
                                                    <span class="op-module-tile__name">${mod.label()}</span>
                                                    <code class="op-code op-module-tile__key">${mod.key()}</code>
                                                </span>
                                                <span class="op-module-tile__desc">${mod.description()}</span>
                                                <span class="op-module-tile__status">
                                                    @if (isLic && isAct)
                                                        <span class="op-status-tag op-status-tag--on">Licensed · Active</span>
                                                    @elseif (isLic)
                                                        <span class="op-status-tag op-status-tag--paused">Licensed · Paused by district</span>
                                                    @else
                                                        <span class="op-status-tag op-status-tag--off">Not licensed</span>
                                                    @endif
                                                </span>
                                            </span>
                                        </label>
                                    @endfor
                                </div>
                            </fieldset>
                        @endfor
                    </div>

                    <div class="op-notes-row">
                        <label class="op-field" for="operatorNotesInput">
                            <span class="op-field__label">License notes (optional, up to 300 characters)</span>
                            <input
                                class="op-input"
                                id="operatorNotesInput"
                                name="notes"
                                type="text"
                                maxlength="300"
                                value="${selectedDistrict.notes() != null ? selectedDistrict.notes() : ""}"
                                placeholder="Contract reference, pilot window, or rollout note">
                        </label>
                    </div>

                    <div class="op-save-bar">
                        <p class="op-muted">
                            Saving updates control-plane entitlements, mirrors them to the district database, and immediately refreshes cached navigation.
                        </p>
                        <button type="submit" class="op-btn op-btn--primary">
                            @template.layout.icon(name = "check")
                            <span>Save entitlements</span>
                        </button>
                    </div>
                </form>
            </section>
        @endif
    @endif
</main>
</body>
</html>
