@param org.hydrogen.web.ui.shell.AppearancePage page
@template.layout.district_admin_shell(
    pageTitle = "Account Settings · Appearance & Display",
    districtName = page.districtName(),
    schoolName = "Display preferences",
    privacyBlurred = page.privacyBlurred(),
    currentPath = "/ui/appearance",
    activeModule = "Home",
    activeSection = "appearance",
    heading = "Account Settings",
    extraCss = "/css/skins/appearance.css",
    stepper = @`<span class="b3c-list-meta">Active layout: <b>${page.activeShell().displayName()}</b></span>`,
    pivots = @`@template.account.settings_pivots(activeTab = "appearance")`,
    main = @`
        <div class="ui-appearance">
            @if (page.notice() != null && !page.notice().isBlank())
                <div class="ui-appearance__banner ui-appearance__banner--${page.noticeTone()}" role="status">
                    @template.layout.icon(name = "ok".equals(page.noticeTone()) ? "check" : "danger".equals(page.noticeTone()) ? "error" : "info")
                    <span>${page.notice()}</span>
                </div>
            @endif

            <section class="b3c-box" aria-labelledby="ui-shell-gallery-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ui-shell-gallery-heading">Navigation layout</h2>
                    <span class="b3c-box__meta">
                        @if (page.allowUserOverride())
                            Switch navigation layout without changing module data or workflows
                        @else
                            Enforced by district policy: ${page.districtDefaultShell().displayName()}
                        @endif
                    </span>
                </div>

                <div class="ui-shell-grid">
                    @for (var shell : page.shells())
                        !{boolean isActive = shell.id().equals(page.activeShell().id());}
                        !{boolean isDistrictDefault = shell.id().equals(page.districtDefaultShell().id());}
                        <article class="ui-shell-card${isActive ? " ui-shell-card--active" : ""}" data-shell-card="${shell.id()}">
                            <div class="ui-shell-card__preview ui-shell-card__preview--${shell.id()}" aria-hidden="true">
                                <div class="ui-shell-preview__bar"></div>
                                @if ("orbit".equals(shell.id()))
                                    <div class="ui-shell-preview__deck2">
                                        <span class="ui-shell-preview__sq ui-shell-preview__sq--green"></span>
                                        <span class="ui-shell-preview__sq ui-shell-preview__sq--fav"></span>
                                        <span class="ui-shell-preview__sq ui-shell-preview__sq--slate"></span>
                                    </div>
                                    <div class="ui-shell-preview__canvas">
                                        <span class="ui-shell-preview__card"></span>
                                        <span class="ui-shell-preview__card"></span>
                                    </div>
                                @else
                                    <div class="ui-shell-preview__split">
                                        <div class="ui-shell-preview__rail"></div>
                                        <div class="ui-shell-preview__canvas">
                                            <span class="ui-shell-preview__card"></span>
                                            <span class="ui-shell-preview__card"></span>
                                        </div>
                                    </div>
                                @endif
                            </div>

                            <div class="ui-shell-card__body">
                                <div class="ui-shell-card__header">
                                    <h3 class="ui-shell-card__title">${shell.displayName()}</h3>
                                    <div class="ui-shell-card__badges">
                                        @if (isActive)
                                            <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Active</span>
                                        @endif
                                        @if (isDistrictDefault)
                                            <span class="b3c-chip">District default</span>
                                        @endif
                                    </div>
                                </div>
                                <p class="ui-shell-card__tagline">${shell.tagline()}</p>
                                <div class="ui-shell-card__actions">
                                    @if (isActive)
                                        <span class="ui-shell-card__status">Currently active in this browser</span>
                                    @elseif (page.allowUserOverride())
                                        <form method="post" action="/ui/skin" class="ui-shell-card__form">
                                            @template.layout.csrf()
                                            <input type="hidden" name="shell" value="${shell.id()}">
                                            <input type="hidden" name="next" value="/ui/appearance">
                                            <button type="submit" class="app-button app-button--main">Use ${shell.displayName()}</button>
                                        </form>
                                    @else
                                        <span class="ui-shell-card__status">Locked to district default</span>
                                    @endif
                                </div>
                            </div>
                        </article>
                    @endfor
                </div>
            </section>

            <section class="b3c-box" aria-labelledby="ui-display-accessibility-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ui-display-accessibility-heading">Display &amp; accessibility</h2>
                    <span class="b3c-box__meta">Saved in this browser and applied immediately across screens</span>
                </div>

                <div class="ui-shell-grid">
                    <div class="ui-shell-card">
                        <div class="ui-shell-card__body">
                            <div class="ui-shell-card__header">
                                <h3 class="ui-shell-card__title">Theme</h3>
                            </div>
                            <p class="ui-shell-card__tagline">Choose a light, dark, or high-contrast reading palette for long shifts.</p>
                            <div class="ui-shell-card__actions">
                                <div class="b3c-actions-row" role="group" aria-label="Color theme">
                                    <button type="button" class="app-button app-button--main" data-ui-theme="light" aria-pressed="true">Light</button>
                                    <button type="button" class="app-button app-button--standard" data-ui-theme="dark" aria-pressed="false">Dark</button>
                                    <button type="button" class="app-button app-button--standard" data-ui-theme="contrast" aria-pressed="false">High contrast</button>
                                </div>
                            </div>
                        </div>
                    </div>

                    <div class="ui-shell-card">
                        <div class="ui-shell-card__body">
                            <div class="ui-shell-card__header">
                                <h3 class="ui-shell-card__title">Density</h3>
                            </div>
                            <p class="ui-shell-card__tagline">Switch between standard workstation spacing and compact rows for dense rosters.</p>
                            <div class="ui-shell-card__actions">
                                <div class="b3c-actions-row" role="group" aria-label="Interface density">
                                    <button type="button" class="app-button app-button--main" data-ui-density="standard" aria-pressed="true">Standard</button>
                                    <button type="button" class="app-button app-button--standard" data-ui-density="compact" aria-pressed="false">Compact</button>
                                </div>
                            </div>
                        </div>
                    </div>
                </div>
            </section>

            @if (page.canManageDistrict())
                <section class="b3c-box" aria-labelledby="ui-district-policy-heading">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ui-district-policy-heading">District default layout &amp; override policy</h2>
                        <span class="b3c-box__meta">Applies across all schools in ${page.districtName()}</span>
                    </div>

                    <form method="post" action="/ui/appearance/district" class="ui-district-form">
                        @template.layout.csrf()
                        <div class="app-field ui-district-form__field">
                            <label class="app-field__label" for="districtShellSelect">Default navigation layout</label>
                            <select class="app-field__select" id="districtShellSelect" name="shellId">
                                @for (var shell : page.shells())
                                    <option value="${shell.id()}" selected="${shell.id().equals(page.districtDefaultShell().id())}">${shell.displayName()}</option>
                                @endfor
                            </select>
                        </div>

                        <label class="app-check ui-district-form__check">
                            <input class="app-check__input" type="checkbox" name="allowUserOverride" value="true" checked="${page.allowUserOverride()}">
                            <span>Allow staff members to choose a different layout for their own browser</span>
                        </label>

                        <div class="ui-district-form__actions">
                            <button type="submit" class="app-button app-button--main">Save district layout policy</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
