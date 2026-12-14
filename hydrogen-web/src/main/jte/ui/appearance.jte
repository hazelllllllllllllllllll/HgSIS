@param org.hydrogen.web.ui.shell.AppearancePage page
@template.layout.b3c_shell(
    pageTitle = "Appearance & Skins",
    districtName = page.districtName(),
    schoolName = "Interface preferences",
    privacyBlurred = page.privacyBlurred(),
    currentPath = "/ui/appearance",
    activeModule = "Home",
    heading = "Appearance & Skins",
    stepper = @`<span class="b3c-list-meta">Active shell: <b>${page.activeShell().displayName()}</b></span>`,
    main = @`
        <link rel="stylesheet" href="/css/skins/appearance.css">
        <div class="ui-appearance">
            @if (page.notice() != null && !page.notice().isBlank())
                <div class="ui-appearance__banner ui-appearance__banner--${page.noticeTone()}" role="status">
                    @template.layout.icon(name = "ok".equals(page.noticeTone()) ? "check" : "danger".equals(page.noticeTone()) ? "error" : "info")
                    <span>${page.notice()}</span>
                </div>
            @endif

            <section class="b3c-box" aria-labelledby="ui-shell-gallery-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ui-shell-gallery-heading">Interface shell gallery</h2>
                    <span class="b3c-box__meta">
                        @if (page.allowUserOverride())
                            Switch navigation chrome without changing module data or workflows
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
                                @if ("orbit".equals(shell.id()))
                                    <div class="ui-shell-preview__bar"></div>
                                    <div class="ui-shell-preview__deck2">
                                        <span class="ui-shell-preview__sq ui-shell-preview__sq--green"></span>
                                        <span class="ui-shell-preview__sq ui-shell-preview__sq--fav"></span>
                                        <span class="ui-shell-preview__sq ui-shell-preview__sq--slate"></span>
                                    </div>
                                    <div class="ui-shell-preview__tabs"></div>
                                    <div class="ui-shell-preview__canvas">
                                        <span class="ui-shell-preview__card"></span>
                                        <span class="ui-shell-preview__card"></span>
                                    </div>
                                @elseif ("orbital".equals(shell.id()))
                                    <div class="ui-shell-preview__orbital">
                                        <div class="ui-shell-preview__capsule">
                                            <span class="ui-shell-preview__crest"></span>
                                            <span class="ui-shell-preview__lens"></span>
                                        </div>
                                        <div class="ui-shell-preview__canvas ui-shell-preview__canvas--rounded">
                                            <span class="ui-shell-preview__card ui-shell-preview__card--rounded"></span>
                                            <span class="ui-shell-preview__card ui-shell-preview__card--rounded"></span>
                                        </div>
                                        <div class="ui-shell-preview__dock">
                                            <span class="ui-shell-preview__pill ui-shell-preview__pill--active"></span>
                                            <span class="ui-shell-preview__pill"></span>
                                            <span class="ui-shell-preview__pill"></span>
                                            <span class="ui-shell-preview__pill"></span>
                                        </div>
                                    </div>
                                @elseif ("broadsheet".equals(shell.id()))
                                    <div class="ui-shell-preview__masthead">
                                        <span class="ui-shell-preview__flag"></span>
                                    </div>
                                    <div class="ui-shell-preview__track-a">
                                        <span class="ui-shell-preview__idx ui-shell-preview__idx--active"></span>
                                        <span class="ui-shell-preview__idx"></span>
                                        <span class="ui-shell-preview__idx"></span>
                                        <span class="ui-shell-preview__idx"></span>
                                    </div>
                                    <div class="ui-shell-preview__track-b"></div>
                                    <div class="ui-shell-preview__canvas ui-shell-preview__canvas--dots">
                                        <span class="ui-shell-preview__card"></span>
                                        <span class="ui-shell-preview__card"></span>
                                    </div>
                                @elseif ("atlas".equals(shell.id()))
                                    <div class="ui-shell-preview__atlas">
                                        <div class="ui-shell-preview__spine">
                                            <span class="ui-shell-preview__dot ui-shell-preview__dot--active"></span>
                                            <span class="ui-shell-preview__dot"></span>
                                            <span class="ui-shell-preview__dot"></span>
                                        </div>
                                        <div class="ui-shell-preview__shelf">
                                            <span class="ui-shell-preview__shelf-card"></span>
                                            <span class="ui-shell-preview__shelf-line"></span>
                                            <span class="ui-shell-preview__shelf-line"></span>
                                        </div>
                                        <div class="ui-shell-preview__inset">
                                            <div class="ui-shell-preview__sheet">
                                                <div class="ui-shell-preview__sheet-bar"></div>
                                                <div class="ui-shell-preview__canvas ui-shell-preview__canvas--inset">
                                                    <span class="ui-shell-preview__card ui-shell-preview__card--rounded"></span>
                                                    <span class="ui-shell-preview__card ui-shell-preview__card--rounded"></span>
                                                </div>
                                            </div>
                                        </div>
                                    </div>
                                @else
                                    <div class="ui-shell-preview__bar"></div>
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

            @if (page.canManageDistrict())
                <section class="b3c-box" aria-labelledby="ui-district-policy-heading">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ui-district-policy-heading">District default shell &amp; override policy</h2>
                        <span class="b3c-box__meta">Applies across all schools in ${page.districtName()}</span>
                    </div>

                    <form method="post" action="/ui/appearance/district" class="ui-district-form">
                        @template.layout.csrf()
                        <div class="app-field ui-district-form__field">
                            <label class="app-field__label" for="districtShellSelect">Default interface shell</label>
                            <select class="app-field__select" id="districtShellSelect" name="shellId">
                                @for (var shell : page.shells())
                                    <option value="${shell.id()}" selected="${shell.id().equals(page.districtDefaultShell().id())}">${shell.displayName()}</option>
                                @endfor
                            </select>
                        </div>

                        <label class="app-check ui-district-form__check">
                            <input class="app-check__input" type="checkbox" name="allowUserOverride" value="true" checked="${page.allowUserOverride()}">
                            <span>Allow staff members to choose a different shell for their own browser</span>
                        </label>

                        <div class="ui-district-form__actions">
                            <button type="submit" class="app-button app-button--main">Save district shell policy</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
