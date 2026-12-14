@import gg.jte.Content
@import java.util.List
@import org.hydrogen.domain.auth.AuthUser
@import org.hydrogen.web.ui.shell.ShellNavigation
@import org.hydrogen.web.ui.shell.UiShellContext
@import org.hydrogen.web.ui.shell.UiShellRepository
@param String pageTitle
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String activeModule
@param Content stepper
@param Content main
@param Content tree
@param Content rail
@param String heading
@param Content pivots
@param Content headerActions
@param Content recordHeader
@param boolean linkModuleCrumb
@param boolean focusMode
@param ShellNavigation.NavigationView nav
@param List<UiShellRepository.UserFavorite> favorites
@param boolean allowUserOverride
@param AuthUser currentUser
!{var scope = districtName + " · " + schoolName;}
!{var moduleHref = UiShellContext.moduleHref(activeModule);}
!{boolean atModuleRoot = moduleHref != null && currentPath != null && (currentPath.equals(moduleHref) || currentPath.startsWith(moduleHref + "?"));}
!{boolean moduleCrumb = activeModule != null && !activeModule.isEmpty() && !activeModule.equals(heading) && !atModuleRoot;}
!{var activeAreaId = nav.activeAreaId(activeModule);}
!{var deck2Breadcrumb = UiShellContext.breadcrumbHeading(activeModule, heading, pageTitle);}
!{var safePath = UiShellContext.normalizePathForFavorite(currentPath);}
!{boolean pinned = UiShellContext.isFavorite(safePath);}
!{var tabLabel = (heading != null && !heading.isBlank()) ? heading : (pageTitle != null && !pageTitle.isBlank() ? pageTitle : (activeModule != null ? activeModule : "Home"));}

@if (focusMode)
    <header class="frame-bar b3c-header orbit-header orbit-header--focus">
        <div class="orbit-focus-left">
            <a class="orbit-focus-exit" href="/home" title="Return to Home">
                @template.layout.icon(name = "arrow_back")
                <span>Home</span>
            </a>
            <span class="orbit-focus-scope">${scope}</span>
            <span class="orbit-focus-sep" aria-hidden="true">/</span>
            <span class="orbit-focus-title">${tabLabel}</span>
        </div>
        <div class="frame-suite b3c-tools">
            <details class="b3c-account" data-b3c-account>
                <summary class="frame-suite__item b3c-user">
                    <span class="b3c-blur-indicator" data-privacy-blur-badge hidden="${!privacyBlurred}" title="Privacy Blur is on">@template.layout.icon(name = "lock")</span>
                    <span class="b3c-user__name">${currentUser != null ? currentUser.displayName() : "Not signed in"}</span>
                    @template.layout.icon(name = "expand_more")
                </summary>
                @template.layout.skins.skin_account_panel(
                    activeShellId = "orbit",
                    privacyBlurred = privacyBlurred,
                    safePath = safePath,
                    allowUserOverride = allowUserOverride,
                    focusMode = true,
                    currentUser = currentUser
                )
            </details>
        </div>
    </header>
@else
    <header class="frame-bar b3c-header orbit-header">
        <div class="orbit-deck1">
            <div class="orbit-deck1__left">
                <button type="button" class="frame-menu-button" aria-expanded="false" aria-controls="frame-phone-menu" aria-label="Menu" data-frame-menu-button>
                    @template.layout.icon(name = "menu")
                </button>
                <a class="frame-bar__name b3c-brand orbit-brand" href="/home" title="${scope}">
                    <span class="orbit-emblem" aria-hidden="true"></span>
                    <span class="orbit-brand__text">
                        <span class="orbit-brand__district">${districtName}</span>
                        @if (schoolName != null && !schoolName.isBlank())
                            <span class="orbit-brand__school">${schoolName}</span>
                        @endif
                    </span>
                </a>
            </div>
            <div class="frame-suite b3c-tools">
                <div class="b3c-quick" role="search">
                    <label class="visually-hidden b3c-sr-only" for="b3c-quick-jump">Jump to a student, class or screen</label>
                    @template.layout.icon(name = "search", extraClass = "b3c-quick-icon")
                    <input id="b3c-quick-jump" class="b3c-quick-input" type="search" data-quick-jump
                           placeholder="Jump to a student, class or screen" autocomplete="off"
                           aria-keyshortcuts="Control+K Meta+K /">
                    <kbd class="b3c-kbd" data-quick-jump-hint aria-hidden="true">Ctrl K</kbd>
                    <button type="button" class="b3c-quick-close" data-quick-jump-close aria-label="Close Quick Jump">@template.layout.icon(name = "close")</button>
                </div>
                <a class="frame-suite__item b3c-quick-open" href="/students" data-quick-jump-open aria-label="Jump to a student, class or screen">@template.layout.icon(name = "search")</a>
                @if (nav.canViewOutreach())
                    <a class="frame-suite__item orbit-deck1__link" href="/outreach" title="Outreach &amp; Alerts" aria-label="Outreach &amp; Alerts">@template.layout.icon(name = "notifications")</a>
                @endif
                <details class="b3c-account" data-b3c-account>
                    <summary class="frame-suite__item b3c-user">
                        <span class="b3c-blur-indicator" data-privacy-blur-badge hidden="${!privacyBlurred}" title="Privacy Blur is on">@template.layout.icon(name = "lock")</span>
                        <span class="b3c-user__name">${currentUser != null ? currentUser.displayName() : "Not signed in"}</span>
                        @template.layout.icon(name = "expand_more")
                    </summary>
                    @template.layout.skins.skin_account_panel(
                        activeShellId = "orbit",
                        privacyBlurred = privacyBlurred,
                        safePath = safePath,
                        allowUserOverride = allowUserOverride,
                        focusMode = false,
                        currentUser = currentUser
                    )
                </details>
            </div>
        </div>

        <div class="orbit-deck2">
            <div class="orbit-nav-controls">
                <button type="button" class="orbit-nav-btn orbit-nav-btn--menu"
                        data-orbit-popover-trigger="megamenu"
                        aria-expanded="false"
                        aria-controls="orbit-megamenu"
                        aria-keyshortcuts="Alt+M"
                        title="Open all modules menu (Alt+M)">
                    @template.layout.icon(name = "menu")
                    <span class="orbit-nav-btn__label">Menu</span>
                    @template.layout.icon(name = "expand_more", extraClass = "orbit-nav-btn__caret")
                </button>
                <button type="button" class="orbit-nav-btn orbit-nav-btn--favorites"
                        data-orbit-popover-trigger="favorites"
                        aria-expanded="false"
                        aria-controls="orbit-favorites-popover"
                        title="Pinned favorites">
                    @template.layout.icon(name = "grade")
                    <span class="orbit-nav-btn__label">Favorites</span>
                    @if (!favorites.isEmpty())
                        <span class="orbit-nav-btn__count b3c-num">${favorites.size()}</span>
                    @endif
                </button>
                <button type="button" class="orbit-nav-btn orbit-nav-btn--workspaces"
                        data-orbit-popover-trigger="workspaces"
                        aria-expanded="false"
                        aria-controls="orbit-workspaces-popover"
                        title="Switch workspace">
                    @template.layout.icon(name = "view_module")
                    <span class="orbit-nav-btn__label">Workspaces</span>
                </button>
            </div>

            <div class="orbit-deck2__identity">
                <a class="orbit-home-link" href="/home" title="Go to Smart Home">Home</a>
                <span class="orbit-crumb-sep" aria-hidden="true">/</span>
                <button type="button" class="orbit-crumb-btn" data-orbit-open-area="${activeAreaId}" title="Open ${activeModule != null ? activeModule : "Administrative"} menu">
                    ${deck2Breadcrumb}
                </button>
                @if (currentUser != null)
                    <form method="post" action="/ui/favorites/toggle" class="orbit-fav-toggle">
                        @template.layout.csrf()
                        <input type="hidden" name="href" value="${safePath}">
                        <input type="hidden" name="label" value="${tabLabel}">
                        <input type="hidden" name="area" value="${activeModule != null ? activeModule : "Home"}">
                        <input type="hidden" name="next" value="${safePath}">
                        <button type="submit" class="orbit-fav-star${pinned ? " is-pinned" : ""}"
                                aria-pressed="${pinned ? "true" : "false"}"
                                aria-label="${pinned ? "Unpin favorite" : "Pin favorite"}"
                                title="${pinned ? "Remove from Favorites" : "Pin to Favorites"}">
                            @template.layout.icon(name = "grade")
                        </button>
                    </form>
                @endif
            </div>

            <div class="orbit-deck2__utils">
                @if (nav.canViewReports())
                    <a class="orbit-util-btn" href="/reports" title="Reports">
                        @template.layout.icon(name = "analytics")
                        <span class="orbit-util-btn__label">Reports</span>
                    </a>
                @endif
                <button type="button" class="orbit-util-btn" data-orbit-print title="Print Screen">
                    @template.layout.icon(name = "article")
                    <span class="orbit-util-btn__label">Print</span>
                </button>
                <button type="button" class="orbit-util-btn" data-orbit-compress aria-pressed="false" title="Toggle compact density">
                    @template.layout.icon(name = "table_rows")
                    <span class="orbit-util-btn__label">Compact</span>
                </button>
                <button type="button" class="orbit-util-btn orbit-util-btn--dock" data-orbit-dock aria-pressed="false" title="Dock left quick-launch rail">
                    @template.layout.icon(name = "push_pin")
                    <span class="orbit-util-btn__label">Dock Rail</span>
                </button>
                <a class="orbit-util-btn" href="${safePath}" target="_blank" rel="noopener" title="Open screen in a new browser tab">
                    @template.layout.icon(name = "open_in_new")
                    <span class="orbit-util-btn__label">New Tab</span>
                </a>
            </div>
        </div>

        <div id="orbit-megamenu" class="orbit-megamenu" data-orbit-popover="megamenu" data-orbit-active-area="${activeAreaId}" role="region" aria-label="Administrative menu" hidden>
            <div class="orbit-megamenu__bar">
                <span class="orbit-megamenu__title">Administrative Access</span>
                <button type="button" class="orbit-megamenu__close" data-orbit-popover-close aria-label="Close menu">
                    @template.layout.icon(name = "close")
                </button>
            </div>
            <div class="orbit-megamenu__grid">
                <div class="orbit-mm-col1" role="tablist" aria-label="Functional areas" aria-orientation="vertical">
                    @for (var area : nav.areas())
                        !{boolean selected = area.id().equals(activeAreaId);}
                        <button type="button"
                                class="orbit-mm-area${selected ? " is-active" : ""}"
                                role="tab"
                                id="orbit-area-tab-${area.id()}"
                                aria-selected="${selected ? "true" : "false"}"
                                aria-controls="orbit-area-pane-${area.id()}"
                                data-orbit-area-tab="${area.id()}">
                            @template.layout.icon(name = area.icon(), extraClass = "orbit-mm-area__icon")
                            <span class="orbit-mm-area__label">${area.label()}</span>
                            @template.layout.icon(name = "chevron_right", extraClass = "orbit-mm-area__arrow")
                        </button>
                    @endfor
                </div>
                <div class="orbit-mm-panes">
                    @for (var area : nav.areas())
                        !{boolean selected = area.id().equals(activeAreaId);}
                        !{var areaFeatures = area.features();}
                        !{var areaReports = area.reports();}
                        !{var areaCodes = area.codes();}
                        !{var areaSettings = area.settings();}
                        !{var areaUtilities = area.utilities();}
                        <div class="orbit-mm-pane${area.hasColumn3() ? "" : " orbit-mm-pane--two-col"}"
                             id="orbit-area-pane-${area.id()}"
                             role="tabpanel"
                             aria-labelledby="orbit-area-tab-${area.id()}"
                             data-orbit-area-pane="${area.id()}"
                             hidden="${!selected}">
                            <div class="orbit-mm-col2">
                                @if (!areaFeatures.isEmpty())
                                    <div class="orbit-mm-section">
                                        <p class="orbit-mm-heading">FEATURES</p>
                                        <ul class="orbit-mm-list">
                                            @for (var link : areaFeatures)
                                                <li class="orbit-mm-row">
                                                    <a class="orbit-mm-link" href="${link.href()}">${link.label()}</a>
                                                    <a class="orbit-mm-popout" href="${link.href()}" target="_blank" rel="noopener" aria-label="Open ${link.label()} in new tab" title="Open in new tab">@template.layout.icon(name = "open_in_new")</a>
                                                </li>
                                            @endfor
                                        </ul>
                                    </div>
                                @endif
                                @if (!areaReports.isEmpty())
                                    <div class="orbit-mm-section">
                                        <p class="orbit-mm-heading">REPORTS</p>
                                        <ul class="orbit-mm-list">
                                            @for (var link : areaReports)
                                                <li class="orbit-mm-row">
                                                    <a class="orbit-mm-link" href="${link.href()}">${link.label()}</a>
                                                    <a class="orbit-mm-popout" href="${link.href()}" target="_blank" rel="noopener" aria-label="Open ${link.label()} in new tab" title="Open in new tab">@template.layout.icon(name = "open_in_new")</a>
                                                </li>
                                            @endfor
                                        </ul>
                                    </div>
                                @endif
                            </div>
                            @if (area.hasColumn3())
                                <div class="orbit-mm-col3">
                                    @if (!areaCodes.isEmpty())
                                        <div class="orbit-mm-section">
                                            <p class="orbit-mm-heading orbit-mm-heading--dark">CODES</p>
                                            <ul class="orbit-mm-list">
                                                @for (var link : areaCodes)
                                                    <li class="orbit-mm-row">
                                                        <a class="orbit-mm-link orbit-mm-link--dark" href="${link.href()}">${link.label()}</a>
                                                        <a class="orbit-mm-popout orbit-mm-popout--dark" href="${link.href()}" target="_blank" rel="noopener" aria-label="Open ${link.label()} in new tab" title="Open in new tab">@template.layout.icon(name = "open_in_new")</a>
                                                    </li>
                                                @endfor
                                            </ul>
                                        </div>
                                    @endif
                                    @if (!areaSettings.isEmpty())
                                        <div class="orbit-mm-section">
                                            <p class="orbit-mm-heading orbit-mm-heading--dark">SETTINGS</p>
                                            <ul class="orbit-mm-list">
                                                @for (var link : areaSettings)
                                                    <li class="orbit-mm-row">
                                                        <a class="orbit-mm-link orbit-mm-link--dark" href="${link.href()}">${link.label()}</a>
                                                        <a class="orbit-mm-popout orbit-mm-popout--dark" href="${link.href()}" target="_blank" rel="noopener" aria-label="Open ${link.label()} in new tab" title="Open in new tab">@template.layout.icon(name = "open_in_new")</a>
                                                    </li>
                                                @endfor
                                            </ul>
                                        </div>
                                    @endif
                                    @if (!areaUtilities.isEmpty())
                                        <div class="orbit-mm-section">
                                            <p class="orbit-mm-heading orbit-mm-heading--dark">UTILITIES</p>
                                            <ul class="orbit-mm-list">
                                                @for (var link : areaUtilities)
                                                    <li class="orbit-mm-row">
                                                        <a class="orbit-mm-link orbit-mm-link--dark" href="${link.href()}">${link.label()}</a>
                                                        <a class="orbit-mm-popout orbit-mm-popout--dark" href="${link.href()}" target="_blank" rel="noopener" aria-label="Open ${link.label()} in new tab" title="Open in new tab">@template.layout.icon(name = "open_in_new")</a>
                                                    </li>
                                                @endfor
                                            </ul>
                                        </div>
                                    @endif
                                </div>
                            @endif
                        </div>
                    @endfor
                </div>
            </div>
        </div>

        <div id="orbit-favorites-popover" class="orbit-popover orbit-popover--favorites" data-orbit-popover="favorites" role="region" aria-label="Pinned favorites" hidden>
            <div class="orbit-popover__head">Pinned Favorites</div>
            @if (favorites.isEmpty())
                <p class="orbit-popover__empty">Click the star beside any screen title to pin it here.</p>
            @else
                <ul class="orbit-popover__list">
                    @for (var fav : favorites)
                        <li class="orbit-popover__item">
                            <a class="orbit-popover__link" href="${fav.href()}">
                                <span class="orbit-popover__label">${fav.label()}</span>
                                @if (fav.area() != null && !fav.area().isBlank())
                                    <span class="orbit-popover__meta">${fav.area()}</span>
                                @endif
                            </a>
                            <form method="post" action="/ui/favorites/toggle" class="orbit-popover__unpin-form">
                                @template.layout.csrf()
                                <input type="hidden" name="href" value="${fav.href()}">
                                <input type="hidden" name="label" value="${fav.label()}">
                                <input type="hidden" name="area" value="${fav.area() != null ? fav.area() : ""}">
                                <input type="hidden" name="next" value="${safePath}">
                                <button type="submit" class="orbit-popover__unpin" aria-label="Remove ${fav.label()} from favorites" title="Remove">@template.layout.icon(name = "close")</button>
                            </form>
                        </li>
                    @endfor
                </ul>
            @endif
        </div>

        <div id="orbit-workspaces-popover" class="orbit-popover orbit-popover--workspaces" data-orbit-popover="workspaces" role="region" aria-label="Workspaces" hidden>
            <div class="orbit-popover__head">Workspaces</div>
            <ul class="orbit-popover__list">
                @for (var ws : nav.workspaces())
                    <li class="orbit-popover__item">
                        <a class="orbit-popover__ws-link" href="${ws.href()}">
                            @template.layout.icon(name = ws.icon())
                            <span>${ws.label()}</span>
                        </a>
                    </li>
                @endfor
            </ul>
        </div>
    </header>
@endif

<div class="frame-body">
    @if (!focusMode)
        <nav class="frame-quick-launch b3c-modules" aria-label="Modules" data-frame-menu="desktop" data-b3c-tabstrip>
            <p class="b3c-launch-scope"><strong>${schoolName}</strong>${districtName}</p>
            @for (var area : nav.areas())
                <div class="b3c-nav-group">
                    <p class="b3c-nav-group__label">${area.label()}</p>
                    <ul class="frame-group">
                        @for (var mod : area.modules())
                            @template.layout.module_item(module = mod.label(), activeModule = activeModule, currentPath = currentPath)
                        @endfor
                    </ul>
                </div>
            @endfor
        </nav>
    @endif
    <main id="main-content" class="b3c-main" tabindex="-1">
        <div class="orbit-print-header" aria-hidden="true">
            <strong>${districtName}</strong>
            @if (schoolName != null && !schoolName.isBlank()) · <span>${schoolName}</span>@endif
            <span> — ${tabLabel}</span>
        </div>
        <div class="frame-page-header">
            <div class="frame-page-header__text">
                <div class="frame-page-header__line">
                    <nav class="frame-breadcrumb" aria-label="Breadcrumb">
                        <ol>
                            <li><span id="header-back" class="app-contents">${scope}</span></li>
                            @if (moduleCrumb)
                                <li>@if (linkModuleCrumb && moduleHref != null)<a href="${moduleHref}" class="app-header-back">${activeModule}</a>@else${activeModule}@endif</li>
                            @endif
                        </ol>
                    </nav>
                </div>
                @if (heading != null)
                    <h1 class="app-header-title">${heading}</h1>
                @endif
            </div>
            <div class="b3c-head__actions">
                <section class="app-header-actions b3c-stepper" aria-label="Working list">${stepper}</section>
                @if (headerActions != null)<div class="b3c-actions-row">${headerActions}</div>@endif
            </div>
        </div>
        @if (recordHeader != null)${recordHeader}@endif
        @if (pivots != null)
            <nav class="app-pivots app-pivots--small b3c-pivots" aria-label="Sections of this page" data-b3c-tree>${pivots}</nav>
        @endif
        <div id="page-content" class="b3c-body">
            @if (pivots == null)<aside class="b3c-tree" aria-label="Record sections" data-b3c-tree>@if (tree != null)${tree}@endif</aside>@endif
            <div class="b3c-sheet">${main}</div>
            <aside class="b3c-actions" aria-label="Actions" data-b3c-actions>@if (rail != null)${rail}@endif</aside>
        </div>
    </main>
</div>

@if (!focusMode)
    <nav id="frame-phone-menu" class="frame-phone-menu" aria-label="Modules on a phone" data-frame-menu="phone" hidden>
        @for (var area : nav.areas())
            <p class="b3c-nav-group__label">${area.label()}</p>
            <ul class="frame-group">
                @for (var mod : area.modules())
                    @template.layout.module_item(module = mod.label(), activeModule = activeModule, currentPath = currentPath)
                @endfor
            </ul>
        @endfor
        <ul class="frame-phone-menu__account">
            @if (currentUser != null)
                <li><strong>${currentUser.displayName()}</strong></li>
            @endif
            <li>
                <form method="post" action="/ui/privacy-blur" data-privacy-blur-toggle>
                    @template.layout.csrf()
                    <input type="hidden" name="blur" value="${privacyBlurred ? "off" : "on"}">
                    <input type="hidden" name="next" value="${safePath}">
                    <button type="submit" class="frame-phone-menu__item" aria-pressed="${privacyBlurred ? "true" : "false"}" aria-label="Privacy Blur: ${privacyBlurred ? "On" : "Off"}">@template.layout.icon(name = privacyBlurred ? "lock" : "visibility")Privacy Blur <b data-privacy-blur-state>${privacyBlurred ? "On" : "Off"}</b></button>
                </form>
            </li>
            <li><a class="frame-phone-menu__item" href="/ui/appearance">@template.layout.icon(name = "tune")Appearance &amp; Skins</a></li>
            @if (currentUser != null)
                <li><a class="frame-phone-menu__item" href="/account/security">@template.layout.icon(name = "verified")Account security</a></li>
                <li>
                    <form method="post" action="/sign-out">
                        @template.layout.csrf()
                        <button type="submit" class="frame-phone-menu__item">@template.layout.icon(name = "logout")Sign out</button>
                    </form>
                </li>
            @endif
        </ul>
    </nav>
@endif
